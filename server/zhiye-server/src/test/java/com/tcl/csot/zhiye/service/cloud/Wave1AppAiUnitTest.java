package com.tcl.csot.zhiye.service.cloud;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.client.UpstreamClient;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.service.llm.LlmRoute;
import com.tcl.csot.zhiye.service.llm.LlmRouter;
import com.tcl.csot.zhiye.service.llm.UsageHook;
import com.tcl.csot.zhiye.storage.ObjectStore;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class Wave1AppAiUnitTest {

    @Test
    void extractMessageTextHandlesStringAndMultipartArray() {
        assertThat(AppAiService.extractMessageText(Json.read("{\"content\":\"hello\"}"))).isEqualTo("hello");
        assertThat(AppAiService.extractMessageText(Json.read(
                "{\"content\":[{\"type\":\"text\",\"text\":\"第一段\"},{\"type\":\"text\",\"text\":\"第二段\"}]}")))
                .isEqualTo("第一段第二段");
        assertThat(AppAiService.extractMessageText(Json.read("{\"content\":null}"))).isEmpty();
    }

    @Test
    void extractSafeUpstreamErrorParsesAndRedactsSecrets() {
        String raw = "{\"error\":{\"message\":\"invalid model input, Authorization: Bearer sk-1234567890abcdef\"}}";
        String safe = AppAiService.extractSafeUpstreamError(raw);
        assertThat(safe).contains("invalid model input").doesNotContain("sk-1234567890abcdef");
    }

    @Test
    void isVisionUnsupportedErrorDoesNotMisclassifyCorruptOrFormatErrors() {
        // Kimi 线上真实报错：损坏/非法格式图片绝不能误报为「当前模型不支持图片识别」
        assertThat(AppAiService.isVisionUnsupportedError(
                "{\"error\":{\"message\":\"Invalid request: unsupported image format: application/octet-stream\"}}")).isFalse();
        assertThat(AppAiService.isVisionUnsupportedError("unsupported image type")).isFalse();
        assertThat(AppAiService.isVisionUnsupportedError("failed to decode image bytes")).isFalse();
        assertThat(AppAiService.isVisionUnsupportedError("corrupt image payload")).isFalse();
        assertThat(AppAiService.isVisionUnsupportedError("invalid image content")).isFalse();
        assertThat(AppAiService.isVisionUnsupportedError("unsupported image")).isFalse();

        // 真正的多模态能力缺失仍能准确识别
        assertThat(AppAiService.isVisionUnsupportedError("model is not a multimodal model")).isTrue();
        assertThat(AppAiService.isVisionUnsupportedError("this model does not support image input")).isTrue();
        assertThat(AppAiService.isVisionUnsupportedError("model does not support vision")).isTrue();
        assertThat(AppAiService.isVisionUnsupportedError("image_url is not supported by this model")).isTrue();
        assertThat(AppAiService.isVisionUnsupportedError("unknown variant `image_url`, expected `text`")).isTrue();
        assertThat(AppAiService.isVisionUnsupportedError("image_url is not allowed for text-only model")).isTrue();
    }

    @SuppressWarnings("unchecked")
    private static AppAiService newService(UpstreamClient upstream, LlmRouter router) {
        JdbcClient jdbc = mock(JdbcClient.class);
        JdbcClient.StatementSpec spec = mock(JdbcClient.StatementSpec.class);
        JdbcClient.MappedQuerySpec<String> mapped = mock(JdbcClient.MappedQuerySpec.class);
        when(jdbc.sql(anyString())).thenReturn(spec);
        when(spec.param(any())).thenReturn(spec);
        when(spec.query(String.class)).thenReturn(mapped);
        when(mapped.optional()).thenReturn(Optional.of("ws_1"));

        AppAiService svc = new AppAiService(upstream, mock(ZhiyeProperties.class), mock(UsageHook.class), mock(ObjectStore.class));
        ReflectionTestUtils.setField(svc, "router", router);
        ReflectionTestUtils.setField(svc, "jdbc", jdbc);
        return svc;
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<InputStream> resp(int status, String body) {
        HttpResponse<InputStream> r = mock(HttpResponse.class);
        when(r.statusCode()).thenReturn(status);
        when(r.body()).thenAnswer(inv -> new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        return r;
    }

    @Test
    void visionFallbackExcludesFailedModelAndDoesNotMisclassifyImageFormatError() throws Exception {
        UpstreamClient upstream = mock(UpstreamClient.class);
        LlmRouter router = mock(LlmRouter.class);
        LlmRoute initial = new LlmRoute("https://gw/v1", "k1", "csot/unknown-text", "fs", Map.of(), "u1", "unknown-text", false, true);
        LlmRoute fallback = new LlmRoute("https://gw/v1", "k2", "csot/qwen-vl", "fs", Map.of(), "u1", "qwen-vl", false, true);
        when(router.forWorkspace("ws_1", LlmRouter.AUTO)).thenReturn(initial);
        when(router.visionFor("u1", Set.of("csot/unknown-text"))).thenReturn(fallback);

        HttpResponse<InputStream> errResp = resp(400, "{\"error\":{\"message\":\"this model does not support vision\"}}");
        HttpResponse<InputStream> okResp = resp(200, "{\"choices\":[{\"message\":{\"content\":\"看图结果OK\"}}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":3}}");
        when(upstream.send(eq(initial), eq("POST"), eq("/chat/completions"), any(), any(Duration.class), eq(1)))
                .thenReturn(errResp);
        when(upstream.send(eq(fallback), eq("POST"), eq("/chat/completions"), any(), any(Duration.class), eq(1)))
                .thenReturn(okResp);

        AppAiService svc = newService(upstream, router);
        JsonNode req = Json.read("""
                {
                  "messages": [{"role":"user","content":"看图"}],
                  "images": ["data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="]
                }
                """);
        Map<String, Object> out = svc.chat("app_1", null, req);
        assertThat(out.get("content")).isEqualTo("看图结果OK");
        verify(router).visionFor("u1", Set.of("csot/unknown-text"));

        // 坏图格式错误返回普通 400 AI_UNAVAILABLE，不触发 visionFor 也不误报 AI_VISION_UNAVAILABLE
        reset(upstream, router);
        when(router.forWorkspace("ws_1", LlmRouter.AUTO)).thenReturn(initial);
        HttpResponse<InputStream> badFmtResp = resp(400, "{\"error\":{\"message\":\"Invalid request: unsupported image format: application/octet-stream\"}}");
        when(upstream.send(eq(initial), eq("POST"), eq("/chat/completions"), any(), any(Duration.class), eq(1)))
                .thenReturn(badFmtResp);
        assertThatThrownBy(() -> svc.chat("app_1", null, req))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException ae = (ApiException) ex;
                    assertThat(ae.code()).isEqualTo("AI_UNAVAILABLE");
                    assertThat(ae.getMessage()).contains("unsupported image format");
                });
        verify(router, never()).visionFor(anyString(), anySet());
    }

    @Test
    void emptyContentRetryOnlyUsesReasoningEffortWhenReasoningPresentAndRecoversOn400() throws Exception {
        UpstreamClient upstream = mock(UpstreamClient.class);
        LlmRouter router = mock(LlmRouter.class);
        LlmRoute route = new LlmRoute("https://gw/v1", "k1", "csot/non-reasoning", "fs", Map.of(), "u1", "nr", false, true);
        when(router.forWorkspace("ws_1", LlmRouter.AUTO)).thenReturn(route);

        List<JsonNode> sentBodies = new ArrayList<>();
        when(upstream.send(eq(route), eq("POST"), eq("/chat/completions"), any(), any(Duration.class), eq(1)))
                .thenAnswer(inv -> {
                    sentBodies.add(Json.read(new String(inv.getArgument(3, byte[].class), StandardCharsets.UTF_8)));
                    if (sentBodies.size() == 1) {
                        return resp(200, "{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"content\":\"\"}}]}");
                    }
                    return resp(200, "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"已补救\"}}],\"usage\":{\"prompt_tokens\":4,\"completion_tokens\":6}}");
                });

        AppAiService svc = newService(upstream, router);
        JsonNode req = Json.read("{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"maxTokens\":100}");
        Map<String, Object> out1 = svc.chat("app_1", null, req);
        assertThat(out1.get("content")).isEqualTo("已补救");
        assertThat(sentBodies).hasSize(2);
        // 无 reasoning 输出时绝不传 reasoning_effort
        assertThat(sentBodies.get(1).has("reasoning_effort")).isFalse();
        assertThat(sentBodies.get(1).path("max_tokens").asInt()).isEqualTo(2048);

        // 有 reasoning 输出时先传 reasoning_effort=low；若网关 400/422 拒收，则去掉该字段再重试一次并成功恢复
        sentBodies.clear();
        reset(upstream);
        when(upstream.send(eq(route), eq("POST"), eq("/chat/completions"), any(), any(Duration.class), eq(1)))
                .thenAnswer(inv -> {
                    sentBodies.add(Json.read(new String(inv.getArgument(3, byte[].class), StandardCharsets.UTF_8)));
                    return switch (sentBodies.size()) {
                        case 1 -> resp(200, "{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"content\":\"\",\"reasoning_content\":\"thinking...\"}}]}");
                        case 2 -> resp(422, "{\"error\":{\"message\":\"unknown field reasoning_effort\"}}");
                        default -> resp(200, "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"降级重试成功\"}}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":5}}");
                    };
                });

        Map<String, Object> out2 = svc.chat("app_1", null, req);
        assertThat(out2.get("content")).isEqualTo("降级重试成功");
        assertThat(sentBodies).hasSize(3);
        assertThat(sentBodies.get(1).path("reasoning_effort").asText()).isEqualTo("low");
        assertThat(sentBodies.get(2).has("reasoning_effort")).isFalse();
        assertThat(sentBodies.get(2).path("max_tokens").asInt()).isEqualTo(2048);
    }
}
