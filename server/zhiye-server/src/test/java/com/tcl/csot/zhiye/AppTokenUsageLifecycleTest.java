package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.client.UpstreamClient;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.service.cloud.AppAiService;
import com.tcl.csot.zhiye.service.llm.LlmRoute;
import com.tcl.csot.zhiye.service.llm.LlmRouter;
import com.tcl.csot.zhiye.service.llm.TaskTokenService;
import com.tcl.csot.zhiye.service.llm.UsageHook;
import com.tcl.csot.zhiye.service.llm.UsageService;
import com.tcl.csot.zhiye.storage.ObjectStore;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 平台管理侧「单应用从头到尾全生命周期 Token 消耗统计」端到端集成测试：
 * 覆盖 pre_chat 回填、plan、plan_chat、generate/modify 网关、workbench_ask、workbench_intent、
 * app_ai（含空内容重试双轮累计）、help/polish 非应用隔离、排序/搜索/明细及非管理员 403 Fail-Closed。
 */
class AppTokenUsageLifecycleTest extends IntegrationTest {
    static { System.setProperty("KIMI_API_KEY", System.getenv().getOrDefault("KIMI_API_KEY", "test-key")); }

    @Autowired JdbcClient jdbc;
    @Autowired UsageService usageService;
    @Autowired TaskTokenService taskTokens;
    @Autowired ZhiyeProperties props;
    @Autowired ObjectStore store;

    @Test
    @SuppressWarnings("unchecked")
    void endToEndAppTokenLifecycleStatisticsAndSecurity() throws Exception {
        Client c = client();
        String wsId = c.ok(c.get("/api/workspace")).path("id").asText();
        // 关闭后台异步自动记忆提炼，保证本用例中每次 LLM 调用的精确 Token 算术完全确定
        jdbc.sql("update workspace set auto_memory_enabled = false where id = ?").param(wsId).update();
        Client admin = c.asAdmin();

        // 0. 非管理员访问管理侧 Token 统计接口必须 Fail-Closed 返回 403
        assertThat(c.get("/api/admin/token-usage/apps").status()).isEqualTo(403);
        assertThat(c.get("/api/admin/token-usage/apps/app_any").status()).isEqualTo(403);

        // 1. 建前澄清对话（chat）→ 创建应用自动回填为 pre_chat + 初始计划（plan）
        String convId = c.ok(c.post("/api/conversations", Map.of("title", "全生命周期统计会话"))).path("id").asText();
        Client.Res convAsk = c.send("POST", "/api/conversations/" + convId + "/ask",
                Map.of("content", "我想做一个设备点检统计看板"), Map.of("Accept", "text/event-stream"));
        assertThat(convAsk.status()).isEqualTo(200);
        assertThat(convAsk.body()).contains("event:done");

        // 回填前：归属 conversation_id 且 app_id 为空、stage = chat（FakeUpstream 流式返回 10+5=15）
        long preBackfillChatTokens = jdbc.sql("""
                select coalesce(sum(input_tokens + output_tokens), 0)
                from model_usage
                where conversation_id = ? and app_id is null and stage = 'chat'
                """).param(convId).query(Long.class).single();
        assertThat(preBackfillChatTokens).isEqualTo(15L);

        // 从会话创建应用（会触发 backfillConversationApp + 初始 plan 任务）
        JsonNode builtApp = c.ok(c.post("/api/conversations/" + convId + "/build", Map.of()));
        String appA = builtApp.path("id").asText();
        String planTaskId = builtApp.path("activeTask").path("id").asText("");
        if (!planTaskId.isBlank()) {
            c.waitTask(planTaskId);
        }

        // 回填后：会话 token 归属到 appA 且 stage 自动转为 pre_chat
        long afterBackfillPreChat = jdbc.sql("""
                select coalesce(sum(input_tokens + output_tokens), 0)
                from model_usage
                where app_id = ? and conversation_id = ? and stage = 'pre_chat'
                """).params(appA, convId).query(Long.class).single();
        assertThat(afterBackfillPreChat).isEqualTo(15L);

        // 初始 plan 阶段由 KimiClient 记录（FakeUpstream 非流式返回 100+20=120）
        long planGenTokens = jdbc.sql("""
                select coalesce(sum(input_tokens + output_tokens), 0)
                from model_usage
                where app_id = ? and stage = 'plan'
                """).param(appA).query(Long.class).single();
        assertThat(planGenTokens).isGreaterThanOrEqualTo(120L);

        // 2. 计划阶段交互打磨（plan_chat）：流式 10+5=15
        Client.Res planChat = c.send("POST", "/api/apps/" + appA + "/plan-chat",
                Map.of("content", "帮我把异常告警条件写更清晰一些"), Map.of("Accept", "text/event-stream"));
        assertThat(planChat.status()).isEqualTo(200);
        assertThat(planChat.body()).contains("event:done");

        long planChatTokens = jdbc.sql("""
                select coalesce(sum(input_tokens + output_tokens), 0)
                from model_usage
                where app_id = ? and stage = 'plan_chat'
                """).param(appA).query(Long.class).single();
        assertThat(planChatTokens).isEqualTo(15L);

        // 3. 网关调用：模拟 generate 与 modify 两个任务通过 /llm/v1/chat/completions 消耗 token
        String genTaskId = Ids.newId("task");
        jdbc.sql("""
                insert into task (id, workspace_id, app_id, type, status, lease_owner, lease_until)
                values (?, ?, ?, 'generate', 'RUNNING', 'tok-test', now() + interval '1 hour')
                """).params(genTaskId, wsId, appA).update();
        String genTok = taskTokens.issue(genTaskId, Duration.ofMinutes(5));
        assertThat(c.send("POST", "/llm/v1/chat/completions",
                Map.of("model", "kimi-for-coding", "stream", false, "messages", List.of(Map.of("role", "user", "content", "gen"))),
                Map.of("Authorization", "Bearer " + genTok)).status()).isEqualTo(200); // 100+20=120
        taskTokens.revoke(genTaskId);
        jdbc.sql("update task set status = 'SUCCEEDED', finished_at = now() where id = ?").param(genTaskId).update();

        String modTaskId = Ids.newId("task");
        jdbc.sql("""
                insert into task (id, workspace_id, app_id, type, status, lease_owner, lease_until)
                values (?, ?, ?, 'modify', 'RUNNING', 'tok-test', now() + interval '1 hour')
                """).params(modTaskId, wsId, appA).update();
        String modTok = taskTokens.issue(modTaskId, Duration.ofMinutes(5));
        assertThat(c.send("POST", "/llm/v1/chat/completions",
                Map.of("model", "kimi-for-coding", "stream", true, "messages", List.of(Map.of("role", "user", "content", "mod"))),
                Map.of("Authorization", "Bearer " + modTok)).status()).isEqualTo(200); // 10+5=15
        taskTokens.revoke(modTaskId);
        jdbc.sql("update task set status = 'SUCCEEDED', finished_at = now() where id = ?").param(modTaskId).update();

        // 4. 工作台问答（workbench_ask）+ 意图判断（workbench_intent）
        Client.Res wbAsk = c.send("POST", "/api/chat/ask",
                Map.of("appId", appA, "content", "这个应用的布局是怎么组织的？"), Map.of("Accept", "text/event-stream"));
        assertThat(wbAsk.status()).isEqualTo(200);
        assertThat(wbAsk.body()).contains("event:done");

        Client.Res intentRes = c.post("/api/chat/intent",
                Map.of("appId", appA, "appName", "点击计数器", "content", "解释一下当前统计逻辑"));
        assertThat(intentRes.status()).isEqualTo(200);

        // 5. 应用内 AI（app_ai）含空正文 length 重试：验证首轮 200 与补救轮 200 的 token 全部入账不丢弃
        UpstreamClient mockUp = mock(UpstreamClient.class);
        LlmRouter mockRouter = mock(LlmRouter.class);
        UsageHook mockHook = mock(UsageHook.class);
        LlmRoute route = new LlmRoute("https://gw/v1", "k", "deepseek-v4", "csot", Map.of(), null, "deepseek-v4", true, true);
        when(mockRouter.forWorkspace(wsId, LlmRouter.AUTO)).thenReturn(route);
        AtomicInteger aiRound = new AtomicInteger();
        when(mockUp.send(eq(route), eq("POST"), eq("/chat/completions"), any(), any(Duration.class), eq(1))).thenAnswer(inv -> {
            HttpResponse<InputStream> r = mock(HttpResponse.class);
            when(r.statusCode()).thenReturn(200);
            String payload = aiRound.getAndIncrement() == 0
                    ? "{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"content\":\"\"}}],\"usage\":{\"prompt_tokens\":200,\"completion_tokens\":100}}"
                    : "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"重试成功结果\"}}],\"usage\":{\"prompt_tokens\":210,\"completion_tokens\":90}}";
            when(r.body()).thenReturn(new ByteArrayInputStream(payload.getBytes(StandardCharsets.UTF_8)));
            return r;
        });
        AppAiService retryAiSvc = new AppAiService(mockUp, props, mockHook, store);
        ReflectionTestUtils.setField(retryAiSvc, "router", mockRouter);
        ReflectionTestUtils.setField(retryAiSvc, "jdbc", jdbc);
        ReflectionTestUtils.setField(retryAiSvc, "usageService", usageService);

        Map<String, Object> aiOut = retryAiSvc.chat(appA, null, Json.read("{\"messages\":[{\"role\":\"user\",\"content\":\"分析异常\"}],\"maxTokens\":120}"));
        assertThat(aiOut.get("content")).isEqualTo("重试成功结果");
        @SuppressWarnings("unchecked")
        Map<String, Object> aiUsageOut = (Map<String, Object>) aiOut.get("usage");
        assertThat(aiUsageOut.get("promptTokens")).isEqualTo(410L);
        assertThat(aiUsageOut.get("completionTokens")).isEqualTo(190L);
        verify(mockHook).after(eq(appA), isNull(), eq("ai"), eq(600L));

        // 6. 非应用公共消耗（help & polish）：必须计入 nonAppTokens，绝不串入任何应用的统计
        assertThat(c.post("/api/chat/polish", Map.of("content", "做一个简易巡检表")).status()).isEqualTo(200); // 120 tokens
        usageService.record(null, wsId, null, "help_conv_iso", null, "help", "local", "kimi-help",
                Json.read("{\"prompt_tokens\":380,\"completion_tokens\":120}")); // 500 tokens

        // 7. 创建 B 应用（90M Token 标杆应用）用于校验排序、占比、搜索与缓存/推理统计
        JsonNode appBNode = c.createApp("A应用-高消耗标杆");
        String appB = appBNode.path("id").asText();
        String appBPlanTask = appBNode.path("activeTask").path("id").asText("");
        if (!appBPlanTask.isBlank()) {
            c.waitTask(appBPlanTask);
        }
        jdbc.sql("update app set name = 'A应用-高消耗标杆' where id = ?").param(appB).update();
        long appBPlanTokens = jdbc.sql("select coalesce(sum(input_tokens + output_tokens), 0) from model_usage where app_id = ?")
                .param(appB).query(Long.class).single();
        assertThat(appBPlanTokens).isEqualTo(120L);
        long genPromptB = 50_000_000L - appBPlanTokens; // 凑整全生命周期精确 90,000,000 tokens
        usageService.record(appB, wsId, null, null, null, "generate", "csot", "kimi-k2",
                Json.read("{\"prompt_tokens\":" + genPromptB + ",\"completion_tokens\":20000000,\"prompt_tokens_details\":{\"cached_tokens\":20000000},\"completion_tokens_details\":{\"reasoning_tokens\":4000000}}"));
        usageService.record(appB, wsId, null, null, null, "app_assistant", "csot", "deepseek-v4",
                Json.read("{\"prompt_tokens\":15000000,\"completion_tokens\":5000000,\"completion_tokens_details\":{\"reasoning_tokens\":1000000}}"));

        // 8. 校验管理侧列表接口 GET /api/admin/token-usage/apps
        JsonNode listRes = admin.ok(admin.get("/api/admin/token-usage/apps?range=all&workspaceId=" + wsId));
        JsonNode summary = listRes.path("summary");
        JsonNode items = listRes.path("items");
        assertThat(items.size()).isEqualTo(2);

        // 排行第 1 必须是 90M 标杆应用 appB
        JsonNode first = items.get(0);
        assertThat(first.path("rank").asInt()).isEqualTo(1);
        assertThat(first.path("appId").asText()).isEqualTo(appB);
        assertThat(first.path("totalTokens").asLong()).isEqualTo(90_000_000L);
        assertThat(first.path("cachedTokens").asLong()).isEqualTo(20_000_000L);
        assertThat(first.path("reasoningTokens").asLong()).isEqualTo(5_000_000L);
        assertThat(first.path("planningTotal").asLong()).isEqualTo(appBPlanTokens);
        assertThat(first.path("buildingTotal").asLong()).isEqualTo(70_000_000L - appBPlanTokens);
        assertThat(first.path("runtimeTotal").asLong()).isEqualTo(20_000_000L);
        assertThat(first.path("stages").path("generate").asLong()).isEqualTo(70_000_000L - appBPlanTokens);
        assertThat(first.path("stages").path("appAssistant").asLong()).isEqualTo(20_000_000L);

        // 排行第 2 是完整全生命周期应用 appA：严格验证每一阶段与守恒定律
        JsonNode second = items.get(1);
        assertThat(second.path("rank").asInt()).isEqualTo(2);
        assertThat(second.path("appId").asText()).isEqualTo(appA);
        long appATotal = second.path("totalTokens").asLong();
        JsonNode aStages = second.path("stages");
        assertThat(aStages.path("preChat").asLong()).isEqualTo(15L);
        assertThat(aStages.path("planGen").asLong()).isEqualTo(planGenTokens);
        assertThat(aStages.path("planChat").asLong()).isEqualTo(15L);
        assertThat(aStages.path("plan").asLong()).isEqualTo(planGenTokens + 15L);
        assertThat(aStages.path("generate").asLong()).isEqualTo(120L);
        assertThat(aStages.path("modify").asLong()).isEqualTo(15L);
        assertThat(aStages.path("workbenchAsk").asLong()).isEqualTo(15L);
        assertThat(aStages.path("otherBuild").asLong()).isEqualTo(120L); // workbench_intent
        assertThat(aStages.path("appAi").asLong()).isEqualTo(600L); // retry both rounds!
        long expectedAppA = 15L + planGenTokens + 15L + 120L + 15L + 15L + 120L + 600L;
        assertThat(appATotal).isEqualTo(expectedAppA);
        assertThat(second.path("planningTotal").asLong() + second.path("buildingTotal").asLong() + second.path("runtimeTotal").asLong())
                .isEqualTo(appATotal);

        // 摘要校验：应用总计严格等于 appA + appB；help(500) + polish(120) 严格归入 nonAppTokens
        assertThat(summary.path("appCountWithUsage").asInt()).isEqualTo(2);
        assertThat(summary.path("topAppId").asText()).isEqualTo(appB);
        assertThat(summary.path("topAppTokens").asLong()).isEqualTo(90_000_000L);
        assertThat(summary.path("totalTokens").asLong()).isEqualTo(90_000_000L + expectedAppA);
        assertThat(summary.path("nonAppTokens").asLong()).isEqualTo(620L);

        // 搜索与升序排序校验
        JsonNode searched = admin.ok(admin.get("/api/admin/token-usage/apps?range=all&workspaceId=" + wsId + "&q=" + java.net.URLEncoder.encode("高消耗标杆", StandardCharsets.UTF_8)));
        assertThat(searched.path("items").size()).isEqualTo(1);
        assertThat(searched.path("items").get(0).path("appId").asText()).isEqualTo(appB);

        JsonNode ascSorted = admin.ok(admin.get("/api/admin/token-usage/apps?range=all&workspaceId=" + wsId + "&sortBy=totalTokens&sortDir=asc"));
        assertThat(ascSorted.path("items").get(0).path("appId").asText()).isEqualTo(appA);
        assertThat(ascSorted.path("items").get(1).path("appId").asText()).isEqualTo(appB);

        // 9. 单应用分项明细接口 GET /api/admin/token-usage/apps/{appA}
        JsonNode detail = admin.ok(admin.get("/api/admin/token-usage/apps/" + appA + "?range=all"));
        assertThat(detail.path("app").path("id").asText()).isEqualTo(appA);
        assertThat(detail.path("summary").path("totalTokens").asLong()).isEqualTo(expectedAppA);
        assertThat(detail.path("byStage").size()).isGreaterThanOrEqualTo(7);
        assertThat(detail.path("byStage").toString()).contains("pre_chat", "plan", "plan_chat", "generate", "modify", "workbench_ask", "workbench_intent", "app_ai");
        assertThat(detail.path("byModel").size()).isGreaterThanOrEqualTo(1);
        assertThat(detail.path("daily").size()).isGreaterThanOrEqualTo(1);
        assertThat(detail.path("recentTasks").size()).isGreaterThanOrEqualTo(2);
        assertThat(detail.path("recentCalls").size()).isGreaterThanOrEqualTo(8);

        // 10. 同步校验 AdminOverview.allApps 与 DashboardService 覆盖非任务阶段
        JsonNode adminOv = admin.ok(admin.get("/api/admin/overview"));
        long overviewAppBTokens = -1;
        for (JsonNode row : adminOv.path("allApps")) {
            if (appB.equals(row.path("id").asText())) {
                overviewAppBTokens = row.path("totalTokens").asLong(-1);
                break;
            }
        }
        assertThat(overviewAppBTokens).isEqualTo(90_000_000L);

        JsonNode wsDash = c.ok(c.get("/api/dashboard?range=all&scope=workspace"));
        assertThat(wsDash.path("overview").path("tokensTotal").asLong()).isEqualTo(90_000_000L + expectedAppA + 620L);
    }
}
