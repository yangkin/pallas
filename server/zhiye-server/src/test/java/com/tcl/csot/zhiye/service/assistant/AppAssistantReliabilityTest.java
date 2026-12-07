package com.tcl.csot.zhiye.service.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.client.UpstreamClient;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.service.cloud.CloudPolicy;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.service.llm.LlmRoute;
import com.tcl.csot.zhiye.service.llm.LlmRouter;
import com.tcl.csot.zhiye.service.llm.UsageHook;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.service.source.DataSourceService;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLSession;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 应用内 AI 助手可靠性与回答模式单元测试：
 * 覆盖 5 类验收行为 + 生产日志 L544（DeepSeek-V4-Flash-0731 round=4 finish_reason=length thinkingLen=0）。
 */
class AppAssistantReliabilityTest {

    private record RecordedEvent(String name, JsonNode data) {}

    private static HttpResponse<InputStream> fakeResp(int status, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return new HttpResponse<>() {
            @Override public int statusCode() { return status; }
            @Override public HttpRequest request() { return null; }
            @Override public Optional<HttpResponse<InputStream>> previousResponse() { return Optional.empty(); }
            @Override public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (a, b) -> true); }
            @Override public InputStream body() { return new ByteArrayInputStream(bytes); }
            @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
            @Override public URI uri() { return URI.create("http://mock.local/v1/chat/completions"); }
            @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
        };
    }

    private static String sseChunk(Map<String, Object> delta, String finishReason, Map<String, Object> usage) {
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", finishReason);
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("choices", List.of(choice));
        if (usage != null) root.put("usage", usage);
        return "data: " + Json.write(root) + "\n\n";
    }

    private static String toolCallSse(String table) {
        Map<String, Object> fn = Map.of("name", "cloud_query", "arguments", "{\"table\":\"" + table + "\",\"limit\":100}");
        Map<String, Object> tc = Map.of("index", 0, "id", "call_1", "type", "function", "function", fn);
        return sseChunk(Map.of("tool_calls", List.of(tc)), null, null)
                + sseChunk(Map.of(), "tool_calls", Map.of("prompt_tokens", 120, "completion_tokens", 20))
                + "data: [DONE]\n\n";
    }

    private static class Fixture {
        final List<JsonNode> requests = new ArrayList<>();
        final List<RecordedEvent> events = new ArrayList<>();
        final StringBuilder deltas = new StringBuilder();
        final LlmRouter router;
        final com.tcl.csot.zhiye.service.ops.PlatformLogService platformLogs;
        final AppAssistantService service;

        Fixture(LlmRoute route, java.util.function.Function<Integer, HttpResponse<InputStream>> responder) throws Exception {
            AppAssistantConfigService configs = mock(AppAssistantConfigService.class);
            AppRepository apps = mock(AppRepository.class);
            VersionRepository versions = mock(VersionRepository.class);
            GitService git = mock(GitService.class);
            CloudService cloud = mock(CloudService.class);
            DataSourceService sources = mock(DataSourceService.class);
            UpstreamClient upstream = mock(UpstreamClient.class);
            this.router = mock(LlmRouter.class);
            this.platformLogs = mock(com.tcl.csot.zhiye.service.ops.PlatformLogService.class);
            UsageHook usage = mock(UsageHook.class);

            AppRow row = new AppRow(
                    "app_test", "ws_test", "产线工单看板", true, "日常开发", "产线异常工单台账",
                    "", "", "", false, "", "", false, "ready", "create", null, "template",
                    true, "s123", List.of(), null, null, Instant.now(), Instant.now(), null);
            when(apps.findById("app_test")).thenReturn(Optional.of(row));
            when(configs.runtimeConfig("app_test")).thenReturn(new AppAssistantConfigService.AppConfig(
                    "app_test", true, "builtin-default", "Pallas 应用助手",
                    "", "", "", List.of(), List.of(), null,
                    AppAssistantConfigService.Capabilities.ALL, Instant.now().toString()));
            when(router.forWorkspace(eq("ws_test"), any())).thenReturn(route);
            when(cloud.isOn("app_test")).thenReturn(true);
            when(cloud.tables("app_test")).thenReturn(List.of(Map.of(
                    "name", "shift_tickets",
                    "columns", Map.of("report_date", "text", "shift_team", "text", "status", "text"))));
            when(cloud.forSite("app_test")).thenReturn(null);
            when(cloud.list(any(), eq("shift_tickets"), anyMap(), any())).thenReturn(Map.of(
                    "items", List.of(
                            Map.of("id", 1, "report_date", "2026-12-07", "shift_team", "甲班", "status", "未处理"),
                            Map.of("id", 2, "report_date", "2026-12-07", "shift_team", "乙班", "status", "未处理"))));
            when(sources.boundSources("app_test")).thenReturn(List.of());

            AtomicInteger seq = new AtomicInteger();
            when(upstream.send(any(LlmRoute.class), eq("POST"), eq("/chat/completions"), any(byte[].class)))
                    .thenAnswer(inv -> {
                        byte[] body = inv.getArgument(3);
                        requests.add(Json.read(new String(body, StandardCharsets.UTF_8)));
                        return responder.apply(seq.getAndIncrement());
                    });

            service = new AppAssistantService(configs, apps, versions, git, cloud, sources, upstream, router, usage);
            var plField = AppAssistantService.class.getDeclaredField("platformLogs");
            plField.setAccessible(true);
            plField.set(service, platformLogs);
        }

        void run(String message) {
            service.chatStream("app_test", new CloudPolicy.Who("u1", "tester", "测试员", true, "preview"),
                    "preview_assistant", Json.obj().put("message", message), () -> false,
                    (ev, data) -> {
                        JsonNode node = Json.M.valueToTree(data);
                        if ("reset_delta".equals(ev)) deltas.setLength(0);
                        else if ("delta".equals(ev)) deltas.append(node.path("text").asText(""));
                        events.add(new RecordedEvent(ev, node));
                    });
        }

        RecordedEvent lastTerminal() {
            for (int i = events.size() - 1; i >= 0; i--) {
                String n = events.get(i).name();
                if ("done".equals(n) || "error".equals(n)) return events.get(i);
            }
            return null;
        }
    }

    private static LlmRoute deepSeekRoute() {
        return new LlmRoute("http://mock.local/v1", "k",
                "Coding-Infra-pd-router/csot-sz-cloud/DeepSeek-V4-Flash-0731",
                "Coding-Infra-pd-router", Map.of(), null,
                "Coding-Infra-pd-router/csot-sz-cloud/DeepSeek-V4-Flash-0731", true, false);
    }

    @Test
    void classifiesResponseModesAccurately() {
        assertThat(AppAssistantService.classifyResponseMode("只告诉我今天还有几条未处理。"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("今天还有几条未处理？"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("只告诉我报告有几条"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("为什么比昨天多？"))
                .isEqualTo(AppAssistantService.ResponseMode.CAUSAL_COMPARE);
        assertThat(AppAssistantService.classifyResponseMode("按班组汇总，给我一份可以转发的报告。"))
                .isEqualTo(AppAssistantService.ResponseMode.REPORT);
        assertThat(AppAssistantService.classifyResponseMode("帮我整理一份日报可以直接转发"))
                .isEqualTo(AppAssistantService.ResponseMode.REPORT);
        assertThat(AppAssistantService.classifyResponseMode("帮我统计今年总效益并按厂区对比 [assistant_agg:benefits]"))
                .isEqualTo(AppAssistantService.ResponseMode.GENERAL);
    }

    @Test
    void tailorsSystemPromptAndAppliesDeepSeekFastModeWith400Fallback() throws Exception {
        String today = LocalDate.now().toString();
        String yesterday = LocalDate.now().minusDays(1).toString();

        // DIRECT_LOOKUP + DeepSeek HTTP 400 on thinking -> automatic fallback stripping thinking
        Fixture direct = new Fixture(deepSeekRoute(), idx -> {
            if (idx == 0) return fakeResp(400, "{\"error\":\"unknown field thinking\"}");
            return fakeResp(200, sseChunk(Map.of("content", "\n\n今天还有 **7** 条未处理。"), "stop",
                    Map.of("prompt_tokens", 100, "completion_tokens", 15)) + "data: [DONE]\n\n");
        });
        direct.run("只告诉我今天还有几条未处理。");
        assertThat(direct.requests).hasSize(2);
        assertThat(direct.requests.get(0).path("thinking").path("type").asText()).isEqualTo("disabled");
        assertThat(direct.requests.get(1).has("thinking")).isFalse();
        assertThat(direct.requests.get(0).path("max_tokens").asInt()).isEqualTo(1200);
        String directSys = direct.requests.get(0).path("messages").get(0).path("content").asText();
        assertThat(directSys).contains(today).contains(yesterday).contains("第 1 行直接给出核实后的数字")
                .doesNotContain("每次末尾 2～3 个");
        assertThat(direct.deltas.toString()).startsWith("今天还有 **7** 条未处理。"); // 前导空行已裁剪

        // CAUSAL_COMPARE
        Fixture causal = new Fixture(deepSeekRoute(), idx ->
                fakeResp(200, sseChunk(Map.of("content", "今日比昨日多 3 条。"), "stop", null) + "data: [DONE]\n\n"));
        causal.run("为什么比昨天多？");
        String causalSys = causal.requests.get(0).path("messages").get(0).path("content").asText();
        assertThat(causalSys).contains("先说能由数据直接验证的主要变化").contains("还缺什么数据");

        // REPORT
        Fixture report = new Fixture(deepSeekRoute(), idx ->
                fakeResp(200, sseChunk(Map.of("content", "报告摘要"), "stop", null) + "data: [DONE]\n\n"));
        report.run("按班组汇总，给我一份可以转发的报告。");
        assertThat(report.requests.get(0).path("max_tokens").asInt()).isEqualTo(8192);
        String repSys = report.requests.get(0).path("messages").get(0).path("content").asText();
        assertThat(repSys).contains("完整、可直接转发").contains(":::report");
    }

    @Test
    void thinkingOnlyAfterToolsTriggersControlledWrapUpAndRecovers() throws Exception {
        Fixture f = new Fixture(deepSeekRoute(), idx -> {
            if (idx == 0) return fakeResp(200, toolCallSse("shift_tickets"));
            if (idx == 1) {
                return fakeResp(200,
                        sseChunk(Map.of("reasoning_content", "先反复核对字段..."), null, null)
                                + sseChunk(Map.of(), "length", Map.of("prompt_tokens", 200, "completion_tokens", 1200))
                                + "data: [DONE]\n\n");
            }
            // 受控收尾轮：必须已移除 tools、提升 max_tokens 到 6144、末尾为 role=user
            return fakeResp(200,
                    sseChunk(Map.of("content", "今天还有 **2** 条未处理。"), "stop",
                            Map.of("prompt_tokens", 260, "completion_tokens", 18))
                            + "data: [DONE]\n\n");
        });
        f.run("只告诉我今天还有几条未处理。");

        assertThat(f.requests).hasSize(3);
        JsonNode wrapReq = f.requests.get(2);
        assertThat(wrapReq.has("tools")).isFalse();
        assertThat(wrapReq.path("max_tokens").asInt()).isEqualTo(6144);
        JsonNode wrapMsgs = wrapReq.path("messages");
        assertThat(wrapMsgs.get(wrapMsgs.size() - 1).path("role").asText()).isEqualTo("user");
        assertThat(f.deltas.toString()).isEqualTo("今天还有 **2** 条未处理。");
        RecordedEvent end = f.lastTerminal();
        assertThat(end).isNotNull();
        assertThat(end.name()).isEqualTo("done");
        assertThat(end.data().path("incomplete").asBoolean(false)).isFalse();
    }

    @Test
    void unrecoverableLengthEmptyAfterToolsReportsCompletedAndMissingStepsLikeProdL544() throws Exception {
        // 精准复现生产日志 L544：工具已查到数据，模型最后一轮 finish_reason=length 且正文/思考全空
        Fixture f = new Fixture(deepSeekRoute(), idx -> {
            if (idx == 0) return fakeResp(200, toolCallSse("shift_tickets"));
            return fakeResp(200,
                    sseChunk(Map.of(), "length", Map.of(
                            "prompt_tokens", 300,
                            "completion_tokens", 2400,
                            "completion_tokens_details", Map.of("reasoning_tokens", 2400)))
                            + "data: [DONE]\n\n");
        });
        f.run("只告诉我今天还有几条未处理。");

        assertThat(f.requests).hasSize(3); // round0 tool + round1 empty + 1 controlled wrap-up
        assertThat(f.deltas.toString())
                .contains("已查到哪一步")
                .contains("shift_tickets")
                .contains("读取 2 行")
                .contains("未完成的步骤")
                .doesNotContain("有效数据不足");
        RecordedEvent end = f.lastTerminal();
        assertThat(end).isNotNull();
        assertThat(end.name()).isEqualTo("done");
        assertThat(end.data().path("incomplete").asBoolean()).isTrue();
        assertThat(end.data().path("reason").asText()).isEqualTo("EMPTY_AFTER_TOOLS");
        assertThat(end.data().path("retryable").asBoolean()).isTrue();
        assertThat(end.data().path("completedSteps").get(0).asText()).contains("shift_tickets");
        assertThat(end.data().path("uncompletedStep").asText()).isNotBlank();
    }

    @Test
    void whitespaceOnlyAfterToolsDoesNotEmitBlankDone() throws Exception {
        Fixture f = new Fixture(deepSeekRoute(), idx -> {
            if (idx == 0) return fakeResp(200, toolCallSse("shift_tickets"));
            if (idx == 1) return fakeResp(200, sseChunk(Map.of("content", "   \n\n  "), "stop", null) + "data: [DONE]\n\n");
            return fakeResp(200, sseChunk(Map.of("content", "今天还有 **2** 条未处理。"), "stop", null) + "data: [DONE]\n\n");
        });
        f.run("只告诉我今天还有几条未处理。");
        assertThat(f.deltas.toString()).isEqualTo("今天还有 **2** 条未处理。");
        assertThat(f.lastTerminal().data().path("incomplete").asBoolean(false)).isFalse();
    }

    @Test
    void extractsAlternateReasoningAndMultipartContentFields() throws Exception {
        assertThat(AppAssistantService.extractDeltaThinking(Json.read("{\"reasoning\":\"思考A\"}"))).isEqualTo("思考A");
        assertThat(AppAssistantService.extractDeltaThinking(Json.read("{\"reasoning_details\":[{\"summary\":\"思考B\"}]}"))).isEqualTo("思考B");
        assertThat(AppAssistantService.extractDeltaText(Json.read("[{\"type\":\"text\",\"text\":\"答案\"},{\"type\":\"output_text\",\"text\":\"7条\"}]")))
                .isEqualTo("答案7条");

        Fixture f = new Fixture(deepSeekRoute(), idx -> {
            if (idx == 0) return fakeResp(200, toolCallSse("shift_tickets"));
            String sse = sseChunk(Map.of("reasoning", "正在核对"), null, null)
                    + sseChunk(Map.of("content", List.of(Map.of("type", "text", "text", "今天还有 **2** 条未处理。"))), "stop", null)
                    + "data: [DONE]\n\n";
            return fakeResp(200, sse);
        });
        f.run("只告诉我今天还有几条未处理。");
        assertThat(f.deltas.toString()).isEqualTo("今天还有 **2** 条未处理。");
        assertThat(f.lastTerminal().data().path("incomplete").asBoolean(false)).isFalse();
    }

    @Test
    void midstreamErrorAndPrematureEofMarkIncompleteInsteadOfSuccess() throws Exception {
        // 5a: 流内 error（已输出部分正文）
        Fixture fErr = new Fixture(deepSeekRoute(), idx ->
                fakeResp(200, sseChunk(Map.of("content", "半份报告：甲班 4 条"), null, null)
                        + "data: {\"error\":{\"message\":\"gateway reset\"}}\n\n"));
        fErr.run("按班组汇总，给我一份可以转发的报告。");
        assertThat(fErr.deltas.toString()).isEqualTo("半份报告：甲班 4 条");
        assertThat(fErr.lastTerminal().name()).isEqualTo("done");
        assertThat(fErr.lastTerminal().data().path("incomplete").asBoolean()).isTrue();
        assertThat(fErr.lastTerminal().data().path("reason").asText()).isEqualTo("STREAM_ERROR");

        // 5b: 无 finish_reason 且无 [DONE] 的提前断流
        Fixture fEof = new Fixture(deepSeekRoute(), idx ->
                fakeResp(200, sseChunk(Map.of("content", "半份报告：乙班 "), null, null)));
        fEof.run("按班组汇总，给我一份可以转发的报告。");
        assertThat(fEof.deltas.toString()).isEqualTo("半份报告：乙班 ");
        assertThat(fEof.lastTerminal().name()).isEqualTo("done");
        assertThat(fEof.lastTerminal().data().path("incomplete").asBoolean()).isTrue();
        assertThat(fEof.lastTerminal().data().path("reason").asText()).isEqualTo("STREAM_INTERRUPTED");
    }

    @Test
    void unclosedReportAutoContinueMarksIncompleteOnFailureAndCompleteWhenClosed() throws Exception {
        String half = ":::report\n{\"title\":\"班组报告\",\"markdown\":\"## 一、概览";
        // 续写 502 失败 -> UNCLOSED_BLOCK incomplete=true
        Fixture fFail = new Fixture(deepSeekRoute(), idx -> {
            if (idx == 0) return fakeResp(200, sseChunk(Map.of("content", half), "length", null) + "data: [DONE]\n\n");
            return fakeResp(502, "{\"error\":\"timeout\"}");
        });
        fFail.run("按班组汇总，给我一份可以转发的报告。");
        assertThat(fFail.lastTerminal().name()).isEqualTo("done");
        assertThat(fFail.lastTerminal().data().path("incomplete").asBoolean()).isTrue();
        assertThat(fFail.lastTerminal().data().path("reason").asText()).isEqualTo("UNCLOSED_BLOCK");

        // 续写成功闭合 -> incomplete=false
        Fixture fOk = new Fixture(deepSeekRoute(), idx -> {
            if (idx == 0) return fakeResp(200, sseChunk(Map.of("content", half), "length", null) + "data: [DONE]\n\n");
            return fakeResp(200, sseChunk(Map.of("content", "\\n完整正文\"}\n:::"), "stop", null) + "data: [DONE]\n\n");
        });
        fOk.run("按班组汇总，给我一份可以转发的报告。");
        assertThat(fOk.lastTerminal().name()).isEqualTo("done");
        assertThat(fOk.lastTerminal().data().path("incomplete").asBoolean(false)).isFalse();
        assertThat(AppAssistantService.hasUnclosedVisualBlock(fOk.deltas.toString())).isFalse();

        // 嵌套未闭合块检测
        assertThat(AppAssistantService.hasUnclosedVisualBlock(
                ":::report\n{\"title\":\"A\"\n:::kpi\n{\"items\":[]}\n:::")).isTrue();
    }

    @Test
    void recordsNonPiiDoneEventScrubsRawRequestAndClassifies403QuotaRateLimit() throws Exception {
        // 1) 成功路径写入轻量非 PII ASSISTANT_CHAT_DONE 埋点
        Fixture fOk = new Fixture(deepSeekRoute(), idx ->
                fakeResp(200, sseChunk(Map.of("content", "今天还有 **2** 条未处理。"), "stop",
                        Map.of("prompt_tokens", 100, "completion_tokens", 20)) + "data: [DONE]\n\n"));
        fOk.run("机密提问：只告诉我今天还有几条未处理。");
        var summaryCap = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(fOk.platformLogs).record(
                eq("app_assistant"), eq("INFO"), eq("ASSISTANT_CHAT_DONE"),
                eq("ws_test"), eq("u1"), eq("app_test"), isNull(),
                eq(true), eq(200), anyInt(), summaryCap.capture(), isNull(), anyMap());
        assertThat(summaryCap.getValue()).contains("mode=DIRECT_LOOKUP").doesNotContain("机密提问");

        // 2) 403 模型未开通：剥离 raw_request 并驱逐缓存路由（仅非 local）
        LlmRoute remoteRoute = new LlmRoute("https://gw.local/v1", "k", "qwen-max", "bailian", Map.of(), "acct_1", "bailian/qwen-max", false, false);
        Fixture f403 = new Fixture(remoteRoute, idx ->
                fakeResp(403, "{\"error\":{\"code\":\"AccessDenied.Unpurchased\",\"message\":\"Access to model denied\"},\"extra_fields\":{\"raw_request\":{\"messages\":[{\"role\":\"system\",\"content\":\"SECRET_ASSISTANT_PROMPT\"}]}}}"));
        f403.run("查一下工单");
        assertThat(f403.lastTerminal().name()).isEqualTo("error");
        assertThat(f403.lastTerminal().data().path("code").asText()).isEqualTo("AI_MODEL_UNAVAILABLE");
        verify(f403.router).evict("acct_1");
        var detailCap = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(f403.platformLogs).error(
                eq("app_assistant"), eq("ASSISTANT_STREAM_ERROR"),
                eq("ws_test"), isNull(), eq("app_test"), isNull(),
                eq(403), isNull(), anyString(), detailCap.capture(), anyMap());
        assertThat(detailCap.getValue()).contains("AccessDenied.Unpurchased").doesNotContain("SECRET_ASSISTANT_PROMPT");

        // 3) 429 周配额 token_limited vs 瞬时 QPS 限流区分错误码并带窗口提示
        Fixture fQuota = new Fixture(deepSeekRoute(), idx ->
                fakeResp(429, "{\"error\":{\"type\":\"token_limited\",\"message\":\"user token limit exceeded (60036472/60000000, resets every 1w)\"}}"));
        fQuota.run("查一下工单");
        assertThat(fQuota.lastTerminal().data().path("code").asText()).isEqualTo("AI_QUOTA_EXCEEDED");
        assertThat(fQuota.lastTerminal().data().path("message").asText()).contains("60.0M/60.0M，每周重置");

        Fixture fRate = new Fixture(deepSeekRoute(), idx ->
                fakeResp(429, "{\"error\":{\"message\":\"Too many requests per second (QPS limit)\"}}"));
        fRate.run("查一下工单");
        assertThat(fRate.lastTerminal().data().path("code").asText()).isEqualTo("AI_RATE_LIMITED");
    }
}
