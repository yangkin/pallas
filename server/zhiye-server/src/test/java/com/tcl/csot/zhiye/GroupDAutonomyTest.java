package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.service.app.Catalog;
import com.tcl.csot.zhiye.service.chat.AskService;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.FakeUpstreamController;
import com.tcl.csot.zhiye.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Group D 回归测试：
 * 1) 咨询问答（「设备报修流程应该从哪里开始梳理？」）不误判为立即开工；
 * 2) 会话 waiting_materials 持久化：暂缓 → 补字段 → 上传附件/追问 → 显式「材料齐了，开始做」迁移与单次创建保护；
 * 3) 纯静态应用快速路径识别（「直接生成一个静态点检计数器。」）；
 * 4) steer 真实投递状态（applied_current_turn / pending_steer / queued_next_round / 409 NOT_STEERABLE）与只读 progress-summary；
 * 5) AskService.appContext 包含最新中断/失败任务的 status / errorCode / errorMessage / phaseLabel / progress。
 */
class GroupDAutonomyTest extends IntegrationTest {
    static { System.setProperty("KIMI_API_KEY", System.getenv().getOrDefault("KIMI_API_KEY", "test-key")); }

    @Autowired AskService askService;
    @Autowired AppRepository appRepo;
    @Autowired JdbcClient jdbc;

    private static JsonNode latestConversationAskBody() {
        var it = FakeUpstreamController.BODIES.descendingIterator();
        while (it.hasNext()) {
            JsonNode b = it.next();
            if (b.toString().contains("先判断要交付什么")) return b;
        }
        throw new AssertionError("未找到会话问答上游请求");
    }

    @Test
    void advisoryQuestionsNeverForceStartBuild() {
        assertThat(AskService.isAdvisoryQuestion("设备报修流程应该从哪里开始梳理？")).isTrue();
        assertThat(AskService.shouldForceStartBuild("设备报修流程应该从哪里开始梳理？")).isFalse();

        for (String advisory : List.of(
                "怎么开始梳理旧表？",
                "如何开始学习这个流程？",
                "应该从何开始准备材料？",
                "先梳理一下报修节点",
                "要不要加审批流？",
                "应该按你的默认方案吗？",
                "应该怎么开始做报修流程？"
        )) {
            assertThat(AskService.shouldForceStartBuild(advisory))
                    .as("咨询/疑问句不应触发强制开工：%s", advisory)
                    .isFalse();
        }

        for (String start : List.of(
                "材料齐了，开始做",
                "材料齐了，开始",
                "直接生成一个静态点检计数器。",
                "好的，开始做吧",
                "立即执行",
                "立刻生成"
        )) {
            assertThat(AskService.shouldForceStartBuild(start))
                    .as("明确开工指令应识别为立即开工：%s", start)
                    .isTrue();
        }
    }

    @Test
    void waitingMaterialsStatePersistsAcrossTurnsStripsBuildMarkerAndGuardsSingleBuild() {
        Client c = client();
        JsonNode created = c.ok(c.post("/api/conversations", Map.of()));
        String convId = created.path("id").asText();
        assertThat(created.path("buildWaitState").asText()).isEqualTo("idle");

        // 第 1 轮：暂缓指令 → 持久化 waiting_materials
        Client.Res turn1 = c.send("POST", "/api/conversations/" + convId + "/ask",
                Map.of("content", "我先发旧表，流程稍后给你，先别开始。"),
                Map.of("Accept", "text/event-stream"));
        assertThat(turn1.status()).isEqualTo(200);
        JsonNode detail1 = c.ok(c.get("/api/conversations/" + convId));
        assertThat(detail1.path("buildWaitState").asText()).isEqualTo("waiting_materials");
        assertThat(detail1.path("buildWaitReason").asText()).contains("先别开始");
        assertThat(c.ok(c.get("/api/apps")).size()).isZero();

        // 第 2 轮：补充字段 → 必须保持 waiting_materials，且上游收到严禁 [[build]] 提示
        Client.Res turn2 = c.send("POST", "/api/conversations/" + convId + "/ask",
                Map.of("content", "再补一个紧急程度字段"),
                Map.of("Accept", "text/event-stream"));
        assertThat(turn2.status()).isEqualTo(200);
        assertThat(c.ok(c.get("/api/conversations/" + convId)).path("buildWaitState").asText())
                .isEqualTo("waiting_materials");
        assertThat(latestConversationAskBody().toString())
                .contains("waiting_materials")
                .contains("严禁输出 [[build...]]");

        // 第 3 轮：上传附件 + 追问（即使上游吐出 [[build:日常开发]] 也必须在流与落库中被剥离）
        JsonNode asset = c.ok(c.upload("/api/assets", "旧报修表.txt", "text/plain",
                "设备编号,故障现象,紧急程度\nEQ-01,异响,高".getBytes(StandardCharsets.UTF_8), Map.of()));
        String assetId = asset.path("id").asText();
        Client.Res turn3 = c.send("POST", "/api/conversations/" + convId + "/ask",
                Map.of("content", "[slowstream] 要不要加审批流？", "assetIds", List.of(assetId)),
                Map.of("Accept", "text/event-stream"));
        assertThat(turn3.status()).isEqualTo(200);
        assertThat(turn3.body())
                .doesNotContain("[[build")
                .contains("第一段，")
                .contains("第二段。");
        JsonNode detail3 = c.ok(c.get("/api/conversations/" + convId));
        assertThat(detail3.path("buildWaitState").asText()).isEqualTo("waiting_materials");
        JsonNode msgs3 = detail3.path("messages");
        assertThat(msgs3.get(msgs3.size() - 1).path("content").asText())
                .doesNotContain("[[build")
                .contains("第一段，");
        assertThat(c.ok(c.get("/api/apps")).size()).isZero();

        // 第 4 轮：明确开工 → 迁移到 ready_to_build
        Client.Res turn4 = c.send("POST", "/api/conversations/" + convId + "/ask",
                Map.of("content", "材料齐了，开始做"),
                Map.of("Accept", "text/event-stream"));
        assertThat(turn4.status()).isEqualTo(200);
        assertThat(c.ok(c.get("/api/conversations/" + convId)).path("buildWaitState").asText())
                .isEqualTo("ready_to_build");

        // 发起 build：仅创建一次；同幂等键返回同一应用，新幂等键返回 409 BUILD_ALREADY_STARTED
        String idemKey = "groupd-build-" + UUID.randomUUID();
        JsonNode built1 = c.ok(c.post("/api/conversations/" + convId + "/build", Map.of(), idemKey));
        String appId = built1.path("id").asText();
        assertThat(appId).isNotBlank();
        assertThat(c.ok(c.get("/api/conversations/" + convId)).path("buildWaitState").asText())
                .isEqualTo("building");

        JsonNode builtSame = c.ok(c.post("/api/conversations/" + convId + "/build", Map.of(), idemKey));
        assertThat(builtSame.path("id").asText()).isEqualTo(appId);

        Client.Res builtDup = c.post("/api/conversations/" + convId + "/build", Map.of(), "groupd-dup-" + UUID.randomUUID());
        assertThat(builtDup.status()).isEqualTo(409);
        assertThat(builtDup.code()).isEqualTo("BUILD_ALREADY_STARTED");
        assertThat(c.ok(c.get("/api/apps")).size()).isEqualTo(1);

        String activeTid = built1.path("activeTask").path("id").asText("");
        if (!activeTid.isBlank()) {
            c.waitTask(activeTid);
        }
    }

    @Test
    void catalogDetectsPureStaticCounterAndRejectsNonStaticRequests() {
        assertThat(Catalog.looksLikePureStaticHtml("直接生成一个静态点检计数器。")).isTrue();
        assertThat(Catalog.looksLikePureStaticHtml("帮我做一个静态工时计算器")).isTrue();
        assertThat(Catalog.looksLikePureStaticHtml("生成一个静态班组排班台账")).isTrue();
        assertThat(Catalog.looksLikePureStaticHtml("做一个静态设备点检看板")).isTrue();

        assertThat(Catalog.looksLikePureStaticHtml("生成一个带数据库的静态点检计数器")).isFalse();
        assertThat(Catalog.looksLikePureStaticHtml("用云服务做一个静态点检台账")).isFalse();
        assertThat(Catalog.looksLikePureStaticHtml("用 React 做一个静态点检计数器")).isFalse();
        assertThat(Catalog.looksLikePureStaticHtml("用 Vue 3 做一个静态点检表单")).isFalse();
        assertThat(Catalog.looksLikePureStaticHtml("用 Spring Boot 做一个静态看板")).isFalse();
        assertThat(Catalog.looksLikePureStaticHtml("帮我做一个极简番茄钟计算小工具")).isFalse();
    }

    @Test
    void steerReturnsRealDeliveryStatusAndProgressSummaryIsReadOnly() {
        Client c = client();
        JsonNode app = c.createApp("做一个设备报修看板 [slow]");
        String appId = app.path("id").asText();
        String ws = appRepo.findById(appId).orElseThrow().workspaceId();
        String tid = c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText();

        c.waitUntil(tid, x -> x.path("todos").size() > 0);

        // 只读进度查询：不产生 steer 消息或排队项
        JsonNode summary = c.ok(c.get("/api/tasks/" + tid + "/progress-summary"));
        assertThat(summary.path("taskId").asText()).isEqualTo(tid);
        assertThat(summary.path("status").asText()).isEqualTo("RUNNING");
        assertThat(summary.path("summary").asText()).contains("当前状态：");
        assertThat(c.ok(c.get("/api/apps/" + appId + "/queued")).size()).isZero();

        // 本地运行中任务 steer → applied_current_turn
        JsonNode applied = c.ok(c.post("/api/tasks/" + tid + "/steer", Map.of("text", "签收先别做")));
        assertThat(applied.path("deliveryStatus").asText()).isEqualTo("applied_current_turn");
        assertThat(applied.path("deliveryLabel").asText()).isEqualTo("已用于本轮");
        assertThat(applied.path("message").path("steer").asBoolean()).isTrue();

        JsonNode done = c.waitTask(tid);
        assertThat(done.path("status").asText()).isEqualTo("SUCCEEDED");
        List<JsonNode> evs = c.events(tid, 0, Map.of());
        assertThat(evs).anyMatch(e ->
                "steer".equals(e.path("type").asText())
                        && "签收先别做".equals(e.path("payload").path("text").asText())
                        && "applied_current_turn".equals(e.path("payload").path("deliveryStatus").asText()));

        // 任务终态后再 steer → 409 NOT_STEERABLE
        Client.Res afterDone = c.post("/api/tasks/" + tid + "/steer", Map.of("text", "补一个字段"));
        assertThat(afterDone.status()).isEqualTo(409);
        assertThat(afterDone.code()).isEqualTo("NOT_STEERABLE");

        // 模拟跨实例（非本机 signals）RUNNING 任务 → pending_steer；切换为 VERIFYING → queued_next_round
        String remoteTid = "tsk_remote_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        jdbc.sql("""
                insert into task (id, workspace_id, app_id, type, status, input, attempt,
                                  phase_label, progress, lease_owner, lease_until, created_at, started_at)
                values (?, ?, ?, 'modify', 'RUNNING', '{"content":"调整页面"}'::jsonb, 1,
                        'AI 正在编写', 45, 'remote-worker-sim', now() + interval '10 minutes', clock_timestamp(), clock_timestamp())
                """).params(remoteTid, ws, appId).update();
        try {
            JsonNode pending = c.ok(c.post("/api/tasks/" + remoteTid + "/steer", Map.of("text", "签收先别做")));
            assertThat(pending.path("deliveryStatus").asText()).isEqualTo("pending_steer");
            assertThat(pending.path("deliveryLabel").asText()).isEqualTo("等待本轮处理");
            long sigCount = jdbc.sql("select count(*) from task_signal where task_id = ? and kind = 'steer' and consumed_at is null")
                    .param(remoteTid).query(Long.class).single();
            assertThat(sigCount).isEqualTo(1L);

            jdbc.sql("update task set status = 'VERIFYING', phase_label = '正在校验构建', progress = 85 where id = ?")
                    .param(remoteTid).update();
            JsonNode queued = c.ok(c.post("/api/tasks/" + remoteTid + "/steer", Map.of("text", "导出按钮放右侧")));
            assertThat(queued.path("deliveryStatus").asText()).isEqualTo("queued_next_round");
            assertThat(queued.path("deliveryLabel").asText()).isEqualTo("已安排到下一轮");
            assertThat(queued.path("queued").path("id").asText()).isNotBlank();
        } finally {
            jdbc.sql("update task set status = 'CANCELLED', finished_at = clock_timestamp() where id = ?")
                    .param(remoteTid).update();
        }
    }

    @Test
    void askServiceContextIncludesStoppedTaskMetadataAndGuardsStopReasonQuery() {
        assertThat(AskService.isStopReasonQuery("刚才为什么停了？")).isTrue();
        assertThat(AskService.isStopReasonQuery("停在哪一步了")).isTrue();
        assertThat(AskService.isStopReasonQuery("继续刚才的任务")).isFalse();

        Client c = client();
        JsonNode app = c.createApp("做一个设备巡检应用");
        String appId = app.path("id").asText();
        String ws = appRepo.findById(appId).orElseThrow().workspaceId();
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");

        String failedTid = "tsk_fail_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        jdbc.sql("""
                insert into task (id, workspace_id, app_id, type, status, input, attempt,
                                  phase_label, progress, error_code, error_message, created_at, started_at, finished_at)
                values (?, ?, ?, 'modify', 'FAILED', '{"content":"补全审批流"}'::jsonb, 1,
                        'AI 正在编写', 68, 'TURN_LIMIT', '超过最大轮数 60，已停止',
                        clock_timestamp(), clock_timestamp(), clock_timestamp())
                """).params(failedTid, ws, appId).update();

        String ctx = askService.appContext(ws, appId);
        assertThat(ctx)
                .contains(failedTid)
                .contains("status=FAILED")
                .contains("phaseLabel=AI 正在编写")
                .contains("progress=68%")
                .contains("errorCode=TURN_LIMIT")
                .contains("errorMessage=超过最大轮数 60，已停止")
                .contains("严禁");
    }
}
