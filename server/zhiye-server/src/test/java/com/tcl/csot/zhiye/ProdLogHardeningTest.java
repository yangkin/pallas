package com.tcl.csot.zhiye;

import com.sun.net.httpserver.HttpServer;
import com.tcl.csot.zhiye.client.UpstreamClient;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.controller.GatewayController;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.sandbox.RunnerSession;
import com.tcl.csot.zhiye.sandbox.http.HttpRunnerBackend;
import com.tcl.csot.zhiye.sandbox.http.HttpRunnerSession;
import com.tcl.csot.zhiye.service.cloud.AppAiService;
import com.tcl.csot.zhiye.service.llm.LlmRoute;
import com.tcl.csot.zhiye.service.llm.LlmRouter;
import com.tcl.csot.zhiye.service.llm.UsageHook;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.storage.ObjectStore;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 生产集群日志反向优化回归测试：
 * 1. GatewayController 长周期周配额 429 精准识别（放行短时 TPM/RPM 限流）；
 * 2. AppAiService 带图调用自动切换多模态视觉路由，无视觉模型时清晰返回 400 AI_VISION_UNAVAILABLE；
 * 3. HttpRunnerSession 仅在 waitReady 之后拉起 SSE，关闭时零「事件流断开（null）」与「收到无法匹配的回复：shutdown」噪音；
 * 4. GitService.deleteRecursively 清理只读 .git/objects/pack 文件。
 */
class ProdLogHardeningTest {

    @Test
    void hardQuotaDetectionDistinguishesWeeklyQuotaFromPerMinuteThrottle() {
        String weekly429 = """
                {"type":"token_limited","status_code":429,"error":{"message":"User-level rate limit exceeded: user rate limit violated: user token limit exceeded (60030818/60000000, resets every 1w)"}}
                """;
        assertThat(GatewayController.isHardQuotaExhausted(429, weekly429)).isTrue();
        assertThat(GatewayController.isHardQuotaExhausted(402, "Insufficient Balance")).isTrue();
        assertThat(GatewayController.isHardQuotaExhausted(429, "{\"error\":{\"message\":\"Rate limit reached for requests per minute (RPM)\"}}")).isFalse();
        assertThat(GatewayController.isHardQuotaExhausted(429, "{\"error\":{\"message\":\"TPM limit reached, retry after 2s\"}}")).isFalse();
        assertThat(GatewayController.isHardQuotaExhausted(502, "Bad Gateway")).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void appAiServiceRoutesImageRequestsToVisionModelAndFailsFastWithoutVision() throws Exception {
        UpstreamClient upstream = mock(UpstreamClient.class);
        ZhiyeProperties props = mock(ZhiyeProperties.class);
        UsageHook usage = mock(UsageHook.class);
        ObjectStore store = mock(ObjectStore.class);
        LlmRouter router = mock(LlmRouter.class);
        JdbcClient jdbc = mock(JdbcClient.class);
        JdbcClient.StatementSpec spec = mock(JdbcClient.StatementSpec.class);
        JdbcClient.MappedQuerySpec<String> mapped = mock(JdbcClient.MappedQuerySpec.class);

        when(jdbc.sql(anyString())).thenReturn(spec);
        when(spec.param(any())).thenReturn(spec);
        when(spec.query(String.class)).thenReturn(mapped);
        when(mapped.optional()).thenReturn(Optional.of("ws_demo"));

        LlmRoute textOnly = new LlmRoute("https://gw.test/v1", "k1", "csot-sz-cloud/DeepSeek-V4-Flash-0731",
                "fivestar", Map.of(), "u001", "DeepSeek-V4-Flash", false, false);
        LlmRoute visionRoute = new LlmRoute("https://gw.test/v1", "k2", "csot-sz-cloud/Qwen-VL-Max",
                "fivestar", Map.of(), "u001", "Qwen-VL-Max", false, true);

        when(router.forWorkspace("ws_demo", LlmRouter.AUTO)).thenReturn(textOnly);
        when(router.visionFor("u001")).thenReturn(visionRoute);

        HttpResponse<java.io.InputStream> fakeResp = mock(HttpResponse.class);
        when(fakeResp.statusCode()).thenReturn(200);
        String okJson = "{\"choices\":[{\"message\":{\"content\":\"OCR结果：正常\"}}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5}}";
        when(fakeResp.body()).thenReturn(new ByteArrayInputStream(okJson.getBytes(StandardCharsets.UTF_8)));
        when(upstream.send(eq(visionRoute), eq("POST"), eq("/chat/completions"), any(byte[].class), any(Duration.class), eq(1)))
                .thenReturn(fakeResp);

        AppAiService svc = new AppAiService(upstream, props, usage, store);
        ReflectionTestUtils.setField(svc, "router", router);
        ReflectionTestUtils.setField(svc, "jdbc", jdbc);

        var req = Json.read("""
                {
                  "messages": [{"role":"user","content":"识别图中文字"}],
                  "images": ["data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="]
                }
                """);
        Map<String, Object> out = svc.chat("app_1", null, req);
        assertThat(out.get("content")).isEqualTo("OCR结果：正常");
        verify(upstream).send(eq(visionRoute), eq("POST"), eq("/chat/completions"), any(byte[].class), any(Duration.class), eq(1));

        // 无多模态模型可切时直接抛出 400 AI_VISION_UNAVAILABLE，不再打上游引发 400 风暴
        when(router.visionFor("u001")).thenReturn(null);
        assertThatThrownBy(() -> svc.chat("app_1", null, req))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException ae = (ApiException) ex;
                    assertThat(ae.code()).isEqualTo("AI_VISION_UNAVAILABLE");
                    assertThat(ae.status().value()).isEqualTo(400);
                });
    }

    @Test
    void httpRunnerSessionStartsSseOnlyAfterHealthzReadyAndClosesQuietly() throws Exception {
        AtomicInteger eventsHitsBeforeHealth = new AtomicInteger();
        AtomicInteger healthReady = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/healthz", ex -> {
            int status = healthReady.get() == 1 ? 200 : 503;
            ex.sendResponseHeaders(status, 0);
            ex.close();
        });
        server.createContext("/v1/events", ex -> {
            if (healthReady.get() == 0) eventsHitsBeforeHealth.incrementAndGet();
            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, 0);
            var out = ex.getResponseBody();
            out.write("id: 1\ndata: {\"type\":\"reply\",\"id\":\"shutdown\",\"ok\":true}\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            try { Thread.sleep(150); } catch (InterruptedException ignored) {}
            ex.close();
        });
        server.createContext("/v1/commands", ex -> {
            ex.sendResponseHeaders(202, -1);
            ex.close();
        });
        server.start();
        try {
            StringWriter logs = new StringWriter();
            HttpRunnerBackend backend = new HttpRunnerBackend() {
                @Override public boolean alive() { return true; }
                @Override public void awaitExit(Duration timeout) {}
                @Override public void kill() {}
                @Override public void close() {}
                @Override public RunnerSession.SandboxDescriptor descriptor() { return null; }
            };
            HttpRunnerSession session = new HttpRunnerSession(
                    "http://127.0.0.1:" + server.getAddress().getPort(),
                    Map.of(), "tok", backend, ev -> {}, new PrintWriter(logs, true));

            // 构造后未调 waitReady 前不得提前拉起 SSE
            Thread.sleep(120);
            assertThat(eventsHitsBeforeHealth.get()).isEqualTo(0);

            healthReady.set(1);
            session.waitReady(Duration.ofSeconds(3));
            Thread.sleep(80);
            session.close();

            String logText = logs.toString();
            assertThat(logText).contains("[java] runner 已就绪");
            assertThat(logText).doesNotContain("事件流断开（null）");
            assertThat(logText).doesNotContain("收到无法匹配的回复：shutdown");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void gitServiceDeleteRecursivelyRemovesReadOnlyPackFiles(@TempDir Path tempDir) throws Exception {
        Path packDir = tempDir.resolve(".git/objects/pack");
        Files.createDirectories(packDir);
        Path packFile = packDir.resolve("pack-demo.pack");
        Files.writeString(packFile, "pack-bytes", StandardCharsets.UTF_8);
        packFile.toFile().setReadOnly();

        GitService.deleteRecursively(tempDir);
        assertThat(Files.exists(tempDir)).isFalse();
    }

    @Test
    void kimiClientCodeForRecognizesTokenLimitedQuota() {
        assertThat(com.tcl.csot.zhiye.client.KimiClient.codeFor(429, "{\"type\":\"token_limited\"}")).isEqualTo("PROVIDER_QUOTA");
        assertThat(com.tcl.csot.zhiye.client.KimiClient.codeFor(429, "{\"message\":\"TPM limit per minute\"}")).isEqualTo("PROVIDER_RATE_LIMIT");
    }
}
