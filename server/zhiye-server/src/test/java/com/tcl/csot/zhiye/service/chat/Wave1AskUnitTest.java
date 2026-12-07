package com.tcl.csot.zhiye.service.chat;

import com.tcl.csot.zhiye.client.UpstreamClient;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.service.app.AppService;
import com.tcl.csot.zhiye.service.dev.FaultState;
import com.tcl.csot.zhiye.service.llm.LlmRoute;
import com.tcl.csot.zhiye.service.llm.LlmRouter;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.service.skillhub.SkillRefs;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class Wave1AskUnitTest {

    @Test
    void isSourceFileSupportsBackendLanguagesAndConfigs() {
        assertThat(AskService.isSourceFile("backend/src/main/java/com/demo/ClaimController.java")).isTrue();
        assertThat(AskService.isSourceFile("backend/pom.xml")).isTrue();
        assertThat(AskService.isSourceFile("backend/src/main/resources/application.properties")).isTrue();
        assertThat(AskService.isSourceFile("cmd/server/main.go")).isTrue();
        assertThat(AskService.isSourceFile("Dockerfile")).isTrue();
        assertThat(AskService.isSourceFile("backend/Dockerfile.prod")).isTrue();
        assertThat(AskService.isSourceFile("Makefile")).isTrue();
        assertThat(AskService.isSourceFile("frontend/src/styles/main.scss")).isTrue();
        assertThat(AskService.isSourceFile("cloud/schema.sql")).isTrue();
        assertThat(AskService.isSourceFile(".git/config")).isFalse();
        assertThat(AskService.isSourceFile("node_modules/vue/index.js")).isFalse();
        assertThat(AskService.isSourceFile("public/assets/logo.png")).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void appRuntimeErrorsToolQueriesCloudSchemaAndServiceRuntimeCategories() {
        AskService svc = new AskService(mock(UpstreamClient.class), mock(ZhiyeProperties.class),
                mock(AppRepository.class), mock(VersionRepository.class),
                mock(GitService.class), mock(FaultState.class), mock(SkillRefs.class));
        JdbcClient jdbc = mock(JdbcClient.class);
        JdbcClient.StatementSpec spec = mock(JdbcClient.StatementSpec.class);
        JdbcClient.MappedQuerySpec<String> mapped = mock(JdbcClient.MappedQuerySpec.class);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);

        when(jdbc.sql(sqlCaptor.capture())).thenReturn(spec);
        when(spec.param("app_1")).thenReturn(spec);
        when(spec.query(any(RowMapper.class))).thenReturn(mapped);
        when(mapped.list()).thenReturn(List.of("- [2026-12-07 07:00:00Z] [ERROR] service_runtime/START_FAILED：uvicorn missing"));
        ReflectionTestUtils.setField(svc, "jdbc", jdbc);

        String result = svc.appRuntimeErrorsTool("app_1");
        assertThat(result).contains("service_runtime/START_FAILED");
        assertThat(sqlCaptor.getValue())
                .contains("'app_ai'")
                .contains("'cloud_fn'")
                .contains("'cloud_schema'")
                .contains("'service_runtime'")
                .contains("'llm_gateway'");
    }

    @Test
    @SuppressWarnings("unchecked")
    void startModifyInvokesDoneCallbackBeforeSseDeltaAndTaskStarted() throws Exception {
        UpstreamClient upstream = mock(UpstreamClient.class);
        when(upstream.hasKey()).thenReturn(true);
        AppRepository apps = mock(AppRepository.class);
        VersionRepository versions = mock(VersionRepository.class);
        GitService git = mock(GitService.class);
        FaultState faults = mock(FaultState.class);
        SkillRefs skillRefs = mock(SkillRefs.class);
        when(skillRefs.builtinCatalog()).thenReturn(List.of());
        LlmRouter router = mock(LlmRouter.class);
        AppService appService = mock(AppService.class);

        AppRow app = new AppRow("app_1", "ws_1", "Demo", false, "web", "", "p", "", null, false,
                "fast", "auto", false, "ready", "create", "React", "template", true, "demo",
                List.of(), "ver_1", null, Instant.now(), Instant.now(), null);
        when(apps.findById("app_1")).thenReturn(Optional.of(app));
        when(versions.find("ver_1")).thenReturn(Optional.empty());

        LlmRoute route = new LlmRoute("https://gw/v1", "k", "m1", "local", Map.of(), null, "m1", true, true);
        when(router.forWorkspace("ws_1", "", "")).thenReturn(route);

        String ssePayload = """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"start_modify","arguments":"{\\"instruction\\":\\"把按钮改为蓝色\\",\\"summary\\":\\"好的，马上修改按钮颜色。\\"}"}}]},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """;
        HttpResponse<InputStream> resp = mock(HttpResponse.class);
        when(resp.statusCode()).thenReturn(200);
        when(resp.body()).thenReturn(new ByteArrayInputStream(ssePayload.getBytes(StandardCharsets.UTF_8)));
        when(upstream.send(eq(route), eq("POST"), eq("/chat/completions"), any(byte[].class))).thenReturn(resp);
        when(appService.startAutonomousModify(eq("ws_1"), eq("app_1"), eq("把按钮改为蓝色"), eq("好的，马上修改按钮颜色。"),
                eq("把按钮改成蓝色"), eq(List.of()), eq(List.of()), eq(""), eq(""), eq("msg_u1")))
                .thenReturn(Map.of("id", "tsk_1", "status", "QUEUED"));

        AskService svc = new AskService(upstream, mock(ZhiyeProperties.class), apps, versions, git, faults, skillRefs);
        ReflectionTestUtils.setField(svc, "router", router);
        ReflectionTestUtils.setField(svc, "appService", appService);

        List<String> order = new ArrayList<>();
        svc.answer("ws_1", "把按钮改成蓝色", List.of(), "app_1", List.of(), null, List.of(), List.of(),
                "", "", "", "msg_u1", () -> false,
                reply -> order.add("done:" + reply.content()),
                (name, data) -> {
                    order.add("sse:" + name);
                    if ("delta".equals(name)) {
                        // 即使客户端在 delta 阶段突然断开，done 回调已经完成落盘
                        throw new java.io.IOException("client disconnected");
                    }
                });

        assertThat(order).contains("done:好的，马上修改按钮颜色。", "sse:delta");
        assertThat(order.indexOf("done:好的，马上修改按钮颜色。")).isLessThan(order.indexOf("sse:delta"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void upstream403AttributesWorkspaceAppEvictsRouteAndScrubsRawRequest() throws Exception {
        UpstreamClient upstream = mock(UpstreamClient.class);
        when(upstream.hasKey()).thenReturn(true);
        AppRepository apps = mock(AppRepository.class);
        VersionRepository versions = mock(VersionRepository.class);
        GitService git = mock(GitService.class);
        FaultState faults = mock(FaultState.class);
        SkillRefs skillRefs = mock(SkillRefs.class);
        when(skillRefs.builtinCatalog()).thenReturn(List.of());
        LlmRouter router = mock(LlmRouter.class);
        var platformLogs = mock(com.tcl.csot.zhiye.service.ops.PlatformLogService.class);

        AppRow app = new AppRow("app_1", "ws_1", "报表工作台", false, "web", "", "p", "", null, false,
                "fast", "auto", false, "ready", "create", "React", "template", true, "demo",
                List.of(), "ver_1", null, Instant.now(), Instant.now(), null);
        when(apps.findById("app_1")).thenReturn(Optional.of(app));
        when(versions.find("ver_1")).thenReturn(Optional.empty());

        LlmRoute route = new LlmRoute("https://gw/v1", "k", "qwen3-max", "bailian", Map.of(), "acct_x", "bailian/qwen3-max", false, true);
        when(router.forWorkspace("ws_1", "", "")).thenReturn(route);

        String err403 = "{\"error\":{\"code\":\"AccessDenied.Unpurchased\",\"message\":\"Access to model denied\"},"
                + "\"extra_fields\":{\"raw_request\":{\"messages\":[{\"role\":\"system\",\"content\":\"ASK_SECRET_SYSTEM_PROMPT\"}]}}}";
        HttpResponse<InputStream> resp = mock(HttpResponse.class);
        when(resp.statusCode()).thenReturn(403);
        when(resp.body()).thenReturn(new ByteArrayInputStream(err403.getBytes(StandardCharsets.UTF_8)));
        when(upstream.send(eq(route), eq("POST"), eq("/chat/completions"), any(byte[].class))).thenReturn(resp);

        AskService svc = new AskService(upstream, mock(ZhiyeProperties.class), apps, versions, git, faults, skillRefs);
        ReflectionTestUtils.setField(svc, "router", router);
        ReflectionTestUtils.setField(svc, "platformLogs", platformLogs);

        List<String> errors = new ArrayList<>();
        svc.answer("ws_1", "帮我看看代码", List.of(), "app_1", List.of(), null, List.of(), List.of(),
                "", "", "", "msg_u1", () -> false,
                reply -> {},
                (name, data) -> {
                    if ("error".equals(name)) errors.add(com.tcl.csot.zhiye.util.Json.M.valueToTree(data).path("message").asText(""));
                });

        assertThat(errors).hasSize(1);
        assertThat(errors.get(0)).contains("暂未开通").contains("qwen3-max");
        verify(router).evict("acct_x");
        ArgumentCaptor<String> detailCap = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, Object>> metaCap = ArgumentCaptor.forClass(Map.class);
        verify(platformLogs).error(
                eq("llm_gateway"), eq("ASK_UPSTREAM_ERROR"),
                eq("ws_1"), isNull(), eq("app_1"), isNull(),
                eq(403), isNull(), contains("qwen3-max"), detailCap.capture(), metaCap.capture());
        assertThat(detailCap.getValue())
                .contains("AccessDenied.Unpurchased")
                .doesNotContain("ASK_SECRET_SYSTEM_PROMPT")
                .doesNotContain("raw_request");
        assertThat(metaCap.getValue()).containsEntry("model", "qwen3-max").containsEntry("provider", "bailian");
    }

    @Test
    @SuppressWarnings("unchecked")
    void emptyAnswerAfterToolCallsTriggersNoToolWrapUpRetry() throws Exception {
        UpstreamClient upstream = mock(UpstreamClient.class);
        when(upstream.hasKey()).thenReturn(true);
        AppRepository apps = mock(AppRepository.class);
        VersionRepository versions = mock(VersionRepository.class);
        GitService git = mock(GitService.class);
        FaultState faults = mock(FaultState.class);
        SkillRefs skillRefs = mock(SkillRefs.class);
        when(skillRefs.builtinCatalog()).thenReturn(List.of());
        LlmRouter router = mock(LlmRouter.class);

        AppRow app = new AppRow("app_1", "ws_1", "报表查询工作台", false, "web", "", "p", "", null, false,
                "fast", "auto", false, "ready", "create", "React", "template", true, "demo",
                List.of(), "ver_1", null, Instant.now(), Instant.now(), null);
        when(apps.findById("app_1")).thenReturn(Optional.of(app));
        when(versions.find("ver_1")).thenReturn(Optional.empty());

        LlmRoute route = new LlmRoute("https://gw/v1", "k", "deepseek-v4", "csot", Map.of(), null, "deepseek-v4", true, true);
        when(router.forWorkspace("ws_1", "", "")).thenReturn(route);

        String round0 = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"tool_search\",\"arguments\":\"{\\\"query\\\":\\\"runtime\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n";
        // 复现 prod L478：工具调用后返回空正文 + stop
        String round1 = "data: {\"choices\":[{\"delta\":{\"content\":\"   \\n\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
        String round2 = "data: {\"choices\":[{\"delta\":{\"content\":[{\"type\":\"text\",\"text\":\"已核查完成，共找到 2 个文件。\"}]},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";

        List<com.fasterxml.jackson.databind.JsonNode> reqs = new ArrayList<>();
        java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger();
        when(upstream.send(eq(route), eq("POST"), eq("/chat/completions"), any(byte[].class))).thenAnswer(inv -> {
            byte[] bytes = inv.getArgument(3);
            reqs.add(com.tcl.csot.zhiye.util.Json.read(new String(bytes, StandardCharsets.UTF_8)));
            String sse = switch (seq.getAndIncrement()) {
                case 0 -> round0;
                case 1 -> round1;
                default -> round2;
            };
            HttpResponse<InputStream> r = mock(HttpResponse.class);
            when(r.statusCode()).thenReturn(200);
            when(r.body()).thenReturn(new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)));
            return r;
        });

        AskService svc = new AskService(upstream, mock(ZhiyeProperties.class), apps, versions, git, faults, skillRefs);
        ReflectionTestUtils.setField(svc, "router", router);

        List<String> replies = new ArrayList<>();
        svc.answer("ws_1", "检查一下运行状态", List.of(), "app_1", List.of(), null, List.of(), List.of(),
                "", "", "", "msg_u2", () -> false,
                reply -> replies.add(reply.content()),
                (name, data) -> {});

        assertThat(reqs).hasSize(3);
        assertThat(reqs.get(2).has("tools")).isFalse();
        assertThat(reqs.get(2).path("max_tokens").asInt()).isGreaterThanOrEqualTo(6144);
        assertThat(replies).containsExactly("已核查完成，共找到 2 个文件。");
    }
}
