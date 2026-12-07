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
import com.tcl.csot.zhiye.service.llm.UsageService;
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
import static org.mockito.Mockito.times;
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
        final CloudService cloud;
        final com.tcl.csot.zhiye.service.ops.PlatformLogService platformLogs;
        final UsageService usageService;
        final AppAssistantService service;

        Fixture(LlmRoute route, java.util.function.Function<Integer, HttpResponse<InputStream>> responder) throws Exception {
            AppAssistantConfigService configs = mock(AppAssistantConfigService.class);
            AppRepository apps = mock(AppRepository.class);
            VersionRepository versions = mock(VersionRepository.class);
            GitService git = mock(GitService.class);
            this.cloud = mock(CloudService.class);
            DataSourceService sources = mock(DataSourceService.class);
            UpstreamClient upstream = mock(UpstreamClient.class);
            this.router = mock(LlmRouter.class);
            this.platformLogs = mock(com.tcl.csot.zhiye.service.ops.PlatformLogService.class);
            this.usageService = mock(UsageService.class);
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
            var usField = AppAssistantService.class.getDeclaredField("usageService");
            usField.setAccessible(true);
            usField.set(service, usageService);
        }

        void run(String message) {
            run(message, null);
        }

        void run(String message, JsonNode pageContext) {
            var body = Json.obj().put("message", message);
            if (pageContext != null) body.set("pageContext", pageContext);
            service.chatStream("app_test", new CloudPolicy.Who("u1", "tester", "测试员", true, "preview"),
                    "preview_assistant", body, () -> false,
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
        assertThat(AppAssistantService.classifyResponseMode("10月比9月增长多少，总结一下原因"))
                .isEqualTo(AppAssistantService.ResponseMode.CAUSAL_COMPARE);
        assertThat(AppAssistantService.classifyResponseMode("10月比9月增长多少，给我一份可转发的月报"))
                .isEqualTo(AppAssistantService.ResponseMode.REPORT);
        assertThat(AppAssistantService.classifyResponseMode("只告诉我10月总额是多少"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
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

    @Test
    void comparePeriodsComputesExactBigDecimalDeltaGrowthContributionAndNaturalPeriodSorting() {
        AssistantDataAggregator agg = new AssistantDataAggregator();
        // 1) YYYY-MM-DD 日期 + dateGrain="month" + 跨区正负归因（贡献度精确合计 100%）
        JsonNode salesRows = Json.read("""
                [
                  {"order_date": "2026-09-05", "region": "华东", "revenue": "400.10", "orders": 4},
                  {"order_date": "2026-09-18", "region": "华南", "revenue": "300.20", "orders": 3},
                  {"order_date": "2026-09-25", "region": "华北", "revenue": "300.00", "orders": 3},
                  {"order_date": "2026-10-03", "region": "华东", "revenue": "600.10", "orders": 6},
                  {"order_date": "2026-10-12", "region": "华南", "revenue": "400.20", "orders": 5},
                  {"order_date": "2026-10-20", "region": "华北", "revenue": "250.00", "orders": 2}
                ]
                """);
        // 9月总计 = 1000.30 (10单)，10月总计 = 1250.30 (13单) -> delta = +250.00，growth_pct = 24.99%
        // 华东 delta = +200 (+80.0%)，华南 delta = +100 (+40.0%)，华北 delta = -50 (-20.0%) -> 合计 100.0%
        String dsId = agg.store("月度销售台账", salesRows).path("datasetId").asText();

        var cmp = agg.comparePeriods(dsId, Json.read("""
                {
                  "periodField": "order_date",
                  "dateGrain": "month",
                  "basePeriod": "2026-09",
                  "targetPeriod": "2026-10",
                  "groupBy": ["region"],
                  "metrics": [
                    {"field": "revenue", "op": "sum", "alias": "revenue"},
                    {"field": "orders", "op": "sum", "alias": "orders"}
                  ]
                }
                """));
        JsonNode overall = cmp.path("overall");
        assertThat(overall.path("baseRows").asInt()).isEqualTo(3);
        assertThat(overall.path("targetRows").asInt()).isEqualTo(3);
        assertThat(overall.path("totalMatchedRows").asInt()).isEqualTo(6);
        assertThat(overall.path("metrics").path("revenue").path("base").asDouble()).isEqualTo(1000.3);
        assertThat(overall.path("metrics").path("revenue").path("current").asDouble()).isEqualTo(1250.3);
        assertThat(overall.path("metrics").path("revenue").path("delta").asDouble()).isEqualTo(250.0);
        assertThat(overall.path("metrics").path("revenue").path("growth_pct").asDouble()).isEqualTo(24.99);

        JsonNode bd = cmp.path("breakdown");
        assertThat(bd.size()).isEqualTo(3);
        // 按 |delta| 倒序：华东(+200) -> 华南(+100) -> 华北(-50)
        assertThat(bd.get(0).path("region").asText()).isEqualTo("华东");
        assertThat(bd.get(0).path("metrics").path("revenue").path("delta").asDouble()).isEqualTo(200.0);
        assertThat(bd.get(0).path("metrics").path("revenue").path("contribution_pct").asDouble()).isEqualTo(80.0);
        assertThat(bd.get(1).path("region").asText()).isEqualTo("华南");
        assertThat(bd.get(1).path("metrics").path("revenue").path("contribution_pct").asDouble()).isEqualTo(40.0);
        assertThat(bd.get(2).path("region").asText()).isEqualTo("华北");
        assertThat(bd.get(2).path("metrics").path("revenue").path("delta").asDouble()).isEqualTo(-50.0);
        assertThat(bd.get(2).path("metrics").path("revenue").path("contribution_pct").asDouble()).isEqualTo(-20.0);
        double contribSum = bd.get(0).path("metrics").path("revenue").path("contribution_pct").asDouble()
                + bd.get(1).path("metrics").path("revenue").path("contribution_pct").asDouble()
                + bd.get(2).path("metrics").path("revenue").path("contribution_pct").asDouble();
        assertThat(contribSum).isEqualTo(100.0);

        // limit 截断时自动输出 other 汇总
        var cmpLimited = agg.comparePeriods(dsId, Json.read("""
                {
                  "periodField": "order_date",
                  "dateGrain": "month",
                  "basePeriod": "2026-09",
                  "targetPeriod": "2026-10",
                  "groupBy": ["region"],
                  "metrics": [{"field": "revenue", "op": "sum", "alias": "revenue"}],
                  "limit": 1
                }
                """));
        assertThat(cmpLimited.path("truncatedBreakdown").asBoolean()).isTrue();
        assertThat(cmpLimited.path("breakdown").size()).isEqualTo(1);
        assertThat(cmpLimited.path("other").path("groupCount").asInt()).isEqualTo(2);
        assertThat(cmpLimited.path("other").path("metrics").path("revenue").path("delta").asDouble()).isEqualTo(50.0);
        assertThat(cmpLimited.path("other").path("metrics").path("revenue").path("contribution_pct").asDouble()).isEqualTo(20.0);

        // 2) 中文月份 "9月" / "10月" 字符串对比 + compareSeries 自然排序（9月 < 10月）与全指标 _mom_delta/_mom_pct
        JsonNode cnMonths = Json.read("""
                [
                  {"month": "10月", "category": "面板", "amount": 150, "qty": 15},
                  {"month": "9月",  "category": "面板", "amount": 100, "qty": 10},
                  {"month": "8月",  "category": "面板", "amount": 80,  "qty": 8}
                ]
                """);
        String cnDsId = agg.store("中文月报", cnMonths).path("datasetId").asText();

        var cnCmp = agg.comparePeriods(cnDsId, Json.read("""
                {
                  "periodField": "month",
                  "basePeriod": "9月",
                  "targetPeriod": "10月",
                  "metrics": [{"field": "amount", "op": "sum", "alias": "amount"}]
                }
                """));
        assertThat(cnCmp.path("overall").path("metrics").path("amount").path("delta").asDouble()).isEqualTo(50.0);
        assertThat(cnCmp.path("overall").path("metrics").path("amount").path("growth_pct").asDouble()).isEqualTo(50.0);

        // 不存在的周期返回按时间正序排列的 availablePeriods（8月 < 9月 < 10月）
        var missingPeriod = agg.comparePeriods(cnDsId, Json.read("""
                {
                  "periodField": "month",
                  "basePeriod": "9月",
                  "targetPeriod": "11月"
                }
                """));
        assertThat(missingPeriod.path("availablePeriods")).hasSize(3);
        assertThat(missingPeriod.path("availablePeriods").get(0).asText()).isEqualTo("8月");
        assertThat(missingPeriod.path("availablePeriods").get(1).asText()).isEqualTo("9月");
        assertThat(missingPeriod.path("availablePeriods").get(2).asText()).isEqualTo("10月");

        // compareSeries 强制按自然时间升序排列（8月 -> 9月 -> 10月），并同时为全部数值指标输出 _mom_delta 与 _mom_pct
        var series = agg.aggregate(cnDsId, Json.read("""
                {
                  "groupBy": ["month"],
                  "metrics": [
                    {"field": "amount", "op": "sum", "alias": "amount"},
                    {"field": "qty", "op": "sum", "alias": "qty"}
                  ],
                  "compareSeries": true
                }
                """));
        JsonNode sRows = series.path("rows");
        assertThat(sRows.get(0).path("month").asText()).isEqualTo("8月");
        assertThat(sRows.get(1).path("month").asText()).isEqualTo("9月");
        assertThat(sRows.get(2).path("month").asText()).isEqualTo("10月");
        assertThat(sRows.get(2).path("amount_mom_delta").asDouble()).isEqualTo(50.0);
        assertThat(sRows.get(2).path("amount_mom_pct").asDouble()).isEqualTo(50.0);
        assertThat(sRows.get(2).path("qty_mom_delta").asDouble()).isEqualTo(5.0);
        assertThat(sRows.get(2).path("qty_mom_pct").asDouble()).isEqualTo(50.0);

        // 其他周期自然序校验
        assertThat(AssistantDataAggregator.compareValues("2026-9", "2026-10")).isNegative();
        assertThat(AssistantDataAggregator.compareValues("9月", "10月")).isNegative();
        assertThat(AssistantDataAggregator.compareValues("2026Q2", "2026Q4")).isNegative();
        assertThat(AssistantDataAggregator.compareValues("第2周", "第10周")).isNegative();
    }

    @Test
    void ingestsPageContextDatasetsWhenCloudIsOffAndAllowsComparePeriodsTool() throws Exception {
        Fixture f = new Fixture(deepSeekRoute(), idx -> {
            if (idx == 0) {
                Map<String, Object> fn = Map.of(
                        "name", "compare_periods",
                        "arguments", "{\"datasetId\":\"ds_1\",\"periodField\":\"月份\",\"basePeriod\":\"9月\",\"targetPeriod\":\"10月\",\"groupBy\":[\"区域\"],\"metrics\":[{\"field\":\"销售额\",\"op\":\"sum\",\"alias\":\"sales\"}]}");
                Map<String, Object> tc = Map.of("index", 0, "id", "call_cmp", "type", "function", "function", fn);
                return fakeResp(200, sseChunk(Map.of("tool_calls", List.of(tc)), null, null)
                        + sseChunk(Map.of(), "tool_calls", Map.of("prompt_tokens", 180, "completion_tokens", 30))
                        + "data: [DONE]\n\n");
            }
            return fakeResp(200, sseChunk(Map.of("content", "10月销售额 1,500 万元，比9月（1,000 万元）增长 **500 万元（+50%）**，华东贡献 80%。"), "stop",
                    Map.of("prompt_tokens", 240, "completion_tokens", 40)) + "data: [DONE]\n\n");
        });
        when(f.cloud.isOn("app_test")).thenReturn(false);

        JsonNode pageCtx = Json.read("""
                {
                  "title": "区域经营看板",
                  "path": "/",
                  "tables": [
                    {
                      "caption": "月度区域销售",
                      "headers": ["月份", "区域", "销售额"],
                      "rows": [
                        ["9月",  "华东", "600"],
                        ["9月",  "华南", "400"],
                        ["10月", "华东", "1,000"],
                        ["10月", "华南", "500"]
                      ]
                    }
                  ],
                  "custom": [
                    {
                      "filters": {"year": "2026"},
                      "monthlySummary": [
                        {"month": "9月", "revenue": 1000},
                        {"month": "10月", "revenue": 1500}
                      ]
                    }
                  ]
                }
                """);
        f.run("10月比9月增长多少，总结一下原因", pageCtx);

        // 即使 cloudOn=false，也要向模型暴露 compare_periods 和 aggregate_dataset，并在用户消息中告知已注册的 datasetId
        assertThat(f.requests).hasSize(2);
        String toolsJson = Json.write(f.requests.get(0).path("tools"));
        assertThat(toolsJson).contains("compare_periods").contains("aggregate_dataset").doesNotContain("cloud_query");
        String userPrompt = f.requests.get(0).path("messages").get(1).path("content").asText();
        assertThat(userPrompt).contains("ds_1").contains("ds_2");

        // 第 2 轮工具结果包含服务端 BigDecimal 算出的精确 delta=500、growth_pct=50.0、华东 contribution_pct=80.0
        JsonNode toolMsg = f.requests.get(1).path("messages").get(3);
        assertThat(toolMsg.path("role").asText()).isEqualTo("tool");
        JsonNode cmpOut = Json.read(toolMsg.path("content").asText());
        assertThat(cmpOut.path("overall").path("metrics").path("sales").path("delta").asDouble()).isEqualTo(500.0);
        assertThat(cmpOut.path("overall").path("metrics").path("sales").path("growth_pct").asDouble()).isEqualTo(50.0);
        assertThat(cmpOut.path("breakdown").get(0).path("区域").asText()).isEqualTo("华东");
        assertThat(cmpOut.path("breakdown").get(0).path("metrics").path("sales").path("contribution_pct").asDouble()).isEqualTo(80.0);

        // 步骤文案符合规范
        var stepDone = f.events.stream().filter(e -> "step_done".equals(e.name())).findFirst().orElseThrow();
        assertThat(stepDone.data().path("label").asText()).isEqualTo("用精确统计引擎执行跨期对比与归因拆解");
    }

    @Test
    void accumulatesMultiRoundTokensRecordsUsageServiceAndSplitsCompatFallback() throws Exception {
        // 1) 多轮累计 token（140 + 250 = 390，而非 Math.max=250），且每轮在 finally 写入 UsageService
        Fixture f = new Fixture(deepSeekRoute(), idx -> {
            if (idx == 0) return fakeResp(200, toolCallSse("shift_tickets")); // prompt=120, completion=20 -> 140
            return fakeResp(200, sseChunk(Map.of("content", "共 2 条。"), "stop",
                    Map.of("prompt_tokens", 200, "completion_tokens", 50)) + "data: [DONE]\n\n"); // 250
        });
        f.run("今天还有几条未处理？");
        assertThat(f.lastTerminal().name()).isEqualTo("done");
        assertThat(f.lastTerminal().data().path("tokens").asLong()).isEqualTo(390L);
        verify(f.usageService, times(2)).record(
                eq("app_test"), eq("ws_test"), isNull(), isNull(), eq("u1"),
                eq("app_assistant"), eq("Coding-Infra-pd-router"),
                eq("Coding-Infra-pd-router/csot-sz-cloud/DeepSeek-V4-Flash-0731"), any(JsonNode.class));

        // 2) 兼容性降级：禁用 reasoning_effort 时必须保留 stream_options.include_usage=true
        Fixture compatFix = new Fixture(deepSeekRoute(), idx -> {
            if (idx == 0) return fakeResp(400, "{\"error\":\"unknown thinking\"}");
            if (idx == 1) return fakeResp(400, "{\"error\":\"unknown reasoning_effort\"}");
            return fakeResp(200, sseChunk(Map.of("content", "兼容成功"), "stop",
                    Map.of("prompt_tokens", 80, "completion_tokens", 10)) + "data: [DONE]\n\n");
        });
        compatFix.run("今天还有几条未处理？");
        assertThat(compatFix.requests).hasSize(3);
        assertThat(compatFix.requests.get(0).has("thinking")).isTrue();
        assertThat(compatFix.requests.get(1).has("thinking")).isFalse();
        assertThat(compatFix.requests.get(1).has("reasoning_effort")).isTrue();
        assertThat(compatFix.requests.get(2).has("reasoning_effort")).isFalse();
        assertThat(compatFix.requests.get(2).path("stream_options").path("include_usage").asBoolean()).isTrue();
        assertThat(compatFix.lastTerminal().data().path("tokens").asLong()).isEqualTo(90L);
    }

    @Test
    void cloudQueryPaginatesBeyondSinglePageAndReportsTruthfulSourceTotalAndTruncated() throws Exception {
        // 构造 650 行源表数据，校验自动翻页拉齐（limit=1000）与超限如实截断（limit=100）
        List<Map<String, Object>> page1 = new ArrayList<>();
        for (int i = 1; i <= 500; i++) page1.add(Map.of("id", i, "month", i <= 300 ? "9月" : "10月", "val", 1));
        List<Map<String, Object>> page2 = new ArrayList<>();
        for (int i = 501; i <= 650; i++) page2.add(Map.of("id", i, "month", "10月", "val", 1));

        // 场景 A：limit=1000 自动翻 2 页拉齐全部 650 行，truncated=false
        Fixture fFull = new Fixture(deepSeekRoute(), idx -> {
            if (idx == 0) {
                Map<String, Object> fn = Map.of("name", "cloud_query", "arguments", "{\"table\":\"metrics\",\"limit\":1000}");
                Map<String, Object> tc = Map.of("index", 0, "id", "call_q1", "type", "function", "function", fn);
                return fakeResp(200, sseChunk(Map.of("tool_calls", List.of(tc)), null, null)
                        + sseChunk(Map.of(), "tool_calls", Map.of("prompt_tokens", 100, "completion_tokens", 20))
                        + "data: [DONE]\n\n");
            }
            return fakeResp(200, sseChunk(Map.of("content", "已拉齐 650 行。"), "stop", null) + "data: [DONE]\n\n");
        });
        when(fFull.cloud.list(any(), eq("metrics"), anyMap(), any())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Map<String, String> q = inv.getArgument(2);
            int off = Integer.parseInt(q.getOrDefault("offset", "0"));
            int lim = Integer.parseInt(q.getOrDefault("limit", "500"));
            List<Map<String, Object>> src = off == 0 ? page1 : page2;
            List<Map<String, Object>> slice = src.subList(0, Math.min(lim, src.size()));
            return Map.of("rows", slice, "total", 650L);
        });
        fFull.run("统计 metrics 表行数");
        JsonNode toolOutFull = Json.read(fFull.requests.get(1).path("messages").get(3).path("content").asText());
        assertThat(toolOutFull.path("rowCount").asInt()).isEqualTo(650);
        assertThat(toolOutFull.path("sourceTotal").asInt()).isEqualTo(650);
        assertThat(toolOutFull.path("truncated").asBoolean()).isFalse();

        // 场景 B：limit=100 但源表有 650 行 -> sourceTotal=650, rowCount=100, truncated=true
        Fixture fTrunc = new Fixture(deepSeekRoute(), idx -> {
            if (idx == 0) {
                Map<String, Object> fn = Map.of("name", "cloud_query", "arguments", "{\"table\":\"metrics\",\"limit\":100}");
                Map<String, Object> tc = Map.of("index", 0, "id", "call_q2", "type", "function", "function", fn);
                return fakeResp(200, sseChunk(Map.of("tool_calls", List.of(tc)), null, null)
                        + sseChunk(Map.of(), "tool_calls", Map.of("prompt_tokens", 100, "completion_tokens", 20))
                        + "data: [DONE]\n\n");
            }
            return fakeResp(200, sseChunk(Map.of("content", "当前仅读取前 100/650 行。"), "stop", null) + "data: [DONE]\n\n");
        });
        when(fTrunc.cloud.list(any(), eq("metrics"), anyMap(), any())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Map<String, String> q = inv.getArgument(2);
            int lim = Integer.parseInt(q.getOrDefault("limit", "500"));
            return Map.of("rows", page1.subList(0, Math.min(lim, page1.size())), "total", 650L);
        });
        fTrunc.run("预览 metrics 表");
        JsonNode toolOutTrunc = Json.read(fTrunc.requests.get(1).path("messages").get(3).path("content").asText());
        assertThat(toolOutTrunc.path("rowCount").asInt()).isEqualTo(100);
        assertThat(toolOutTrunc.path("sourceTotal").asInt()).isEqualTo(650);
        assertThat(toolOutTrunc.path("truncated").asBoolean()).isTrue();
    }
}
