package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.service.app.Catalog;
import com.tcl.csot.zhiye.service.chat.AskService;
import com.tcl.csot.zhiye.service.task.TaskExecutor;
import com.tcl.csot.zhiye.service.task.TaskSignals;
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
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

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
    @Autowired TaskExecutor taskExecutor;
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

        // 第 3 轮：上传附件 + 追问（即使上游吐出 [[build:日常开发]] 也必须在流与落库中被剥离，且 done 携带 buildAuthorized=false）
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
                .contains("第二段。")
                .contains("\"buildAuthorized\":false")
                .contains("\"buildBlockedReason\":\"waiting_materials\"");
        JsonNode detail3 = c.ok(c.get("/api/conversations/" + convId));
        assertThat(detail3.path("buildWaitState").asText()).isEqualTo("waiting_materials");
        JsonNode msgs3 = detail3.path("messages");
        assertThat(msgs3.get(msgs3.size() - 1).path("content").asText())
                .doesNotContain("[[build")
                .contains("第一段，");
        assertThat(c.ok(c.get("/api/apps")).size()).isZero();

        // 第 3.5 轮：真实回归用例「开始做之前，能把字段列出来让我确认吗？」+ 宽松词「按你的」均不得清除 waiting_materials
        Client.Res turnBeforeStart = c.send("POST", "/api/conversations/" + convId + "/ask",
                Map.of("content", "[slowstream] 开始做之前，能把字段列出来让我确认吗？"),
                Map.of("Accept", "text/event-stream"));
        assertThat(turnBeforeStart.status()).isEqualTo(200);
        assertThat(turnBeforeStart.body())
                .doesNotContain("[[build")
                .contains("\"buildAuthorized\":false")
                .contains("\"buildBlockedReason\":\"waiting_materials\"");
        assertThat(c.ok(c.get("/api/conversations/" + convId)).path("buildWaitState").asText())
                .isEqualTo("waiting_materials");

        Client.Res turnLoose = c.send("POST", "/api/conversations/" + convId + "/ask",
                Map.of("content", "按你的"),
                Map.of("Accept", "text/event-stream"));
        assertThat(turnLoose.status()).isEqualTo(200);
        assertThat(c.ok(c.get("/api/conversations/" + convId)).path("buildWaitState").asText())
                .isEqualTo("waiting_materials");
        assertThat(c.ok(c.get("/api/apps")).size()).isZero();

        // 第 4 轮：明确开工 → 迁移到 ready_to_build
        Client.Res turn4 = c.send("POST", "/api/conversations/" + convId + "/ask",
                Map.of("content", "材料齐了，开始做"),
                Map.of("Accept", "text/event-stream"));
        assertThat(turn4.status()).isEqualTo(200);
        assertThat(turn4.body()).contains("\"buildAuthorized\":true");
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
    void independentBuildAuthorizationGateBlocksPreconditionsQuotesAndRogueAdvisoryBuildMarker() {
        // 1) 「先别开始做，我会分两次给你材料」→ waiting_materials；「开始做之前，能把字段列出来让我确认吗？」→ 绝不授权
        assertThat(AskService.isDeferredBuildRequest("先别开始做，我会分两次给你材料")).isTrue();
        assertThat(AskService.isDeferredBuildRequest("我会分两次给你材料")).isTrue();
        assertThat(AskService.isDeferredBuildRequest("分批给你发资料")).isTrue();
        assertThat(AskService.isDeferredBuildRequest("先列出来让我确认")).isTrue();

        assertThat(AskService.hasExplicitBuildAuthorization("开始做之前，能把字段列出来让我确认吗？", true)).isFalse();
        assertThat(AskService.hasExplicitBuildAuthorization("开始做之前，能把字段列出来让我确认吗？", false)).isFalse();
        assertThat(AskService.shouldForceStartBuild("开始做之前，能把字段列出来让我确认吗？")).isFalse();
        assertThat(AskService.canEmitBuildDirective("开始做之前，能把字段列出来让我确认吗？", true)).isFalse();
        assertThat(AskService.canEmitBuildDirective("开始做之前，能把字段列出来让我确认吗？", false)).isFalse();

        // 2) 引号提及「开始做」绝不视为祈使命令
        for (String quoted : List.of(
                "说完“开始做”才会生成吗？",
                "你说完“开始做”就会建应用吗？",
                "你说完「开始做」就会建应用",
                "如果我发 `直接生成` 会怎样？"
        )) {
            assertThat(AskService.hasExplicitBuildAuthorization(quoted, false)).as(quoted).isFalse();
            assertThat(AskService.hasExplicitBuildAuthorization(quoted, true)).as(quoted).isFalse();
            assertThat(AskService.canEmitBuildDirective(quoted, false)).as(quoted).isFalse();
        }

        // 3) waitingForMaterials=true 时仅接受严格放行开工指令；独立末尾祈使句放行
        for (String loose : List.of("按你的", "好的", "没问题", "可以", "如果没问题就开始做", "等会儿开始做", "确认后再开始做")) {
            assertThat(AskService.hasExplicitBuildAuthorization(loose, true)).as(loose).isFalse();
        }
        for (String release : List.of(
                "材料齐了，开始做",
                "材料都发完了，开始吧",
                "资料齐了，开始生成",
                "现在开始做",
                "可以开始做了",
                "直接开始生成",
                "开始生成吧",
                "动手做吧",
                "不用等了，开始做",
                "字段没问题。材料齐了，开始做！"
        )) {
            assertThat(AskService.hasExplicitBuildAuthorization(release, true)).as(release).isTrue();
        }

        // 4) 非 waiting 状态下直接祈使构建放行，咨询问答拒绝
        assertThat(AskService.hasExplicitBuildAuthorization("直接生成一个静态计数器", false)).isTrue();
        assertThat(AskService.hasExplicitBuildAuthorization("直接生成一个静态点检计数器。", false)).isTrue();
        assertThat(AskService.hasExplicitBuildAuthorization("帮我做一个设备报修台账", false)).isTrue();
        assertThat(AskService.hasExplicitBuildAuthorization("设备报修流程应该从哪里开始梳理？", false)).isFalse();

        // 5) 端到端回归：模型违规在咨询问答上吐出 [[build:日常开发]] → 流与落库均剥离，buildAuthorized=false，0 应用创建
        Client c = client();
        String convId = c.ok(c.post("/api/conversations", Map.of())).path("id").asText();
        Client.Res advRes = c.send("POST", "/api/conversations/" + convId + "/ask",
                Map.of("content", "[slowstream] 设备报修流程应该从哪里开始梳理？"),
                Map.of("Accept", "text/event-stream"));
        assertThat(advRes.status()).isEqualTo(200);
        assertThat(advRes.body())
                .doesNotContain("[[build")
                .contains("第一段，")
                .contains("\"buildAuthorized\":false")
                .contains("\"buildBlockedReason\":\"advisory_question\"");
        JsonNode msgs = c.ok(c.get("/api/conversations/" + convId)).path("messages");
        assertThat(msgs.get(msgs.size() - 1).path("content").asText()).doesNotContain("[[build");
        assertThat(c.ok(c.get("/api/apps")).size()).isZero();

        // 6) 端到端回归：用户复现的两轮对话（「先别开始做，我会分两次给你材料」→「开始做之前，能把字段列出来让我确认吗？」）
        String conv2 = c.ok(c.post("/api/conversations", Map.of())).path("id").asText();
        Client.Res t1 = c.send("POST", "/api/conversations/" + conv2 + "/ask",
                Map.of("content", "先别开始做，我会分两次给你材料"),
                Map.of("Accept", "text/event-stream"));
        assertThat(t1.status()).isEqualTo(200);
        assertThat(t1.body()).contains("\"buildAuthorized\":false");
        assertThat(c.ok(c.get("/api/conversations/" + conv2)).path("buildWaitState").asText())
                .isEqualTo("waiting_materials");
        Client.Res t2 = c.send("POST", "/api/conversations/" + conv2 + "/ask",
                Map.of("content", "[slowstream] 开始做之前，能把字段列出来让我确认吗？"),
                Map.of("Accept", "text/event-stream"));
        assertThat(t2.status()).isEqualTo(200);
        assertThat(t2.body()).doesNotContain("[[build").contains("\"buildAuthorized\":false");
        assertThat(c.ok(c.get("/api/conversations/" + conv2)).path("buildWaitState").asText())
                .isEqualTo("waiting_materials");
        assertThat(c.ok(c.get("/api/apps")).size()).isZero();
    }

    @Test
    void planExecutionShortAffirmativeIsContextAwareAndReadOnlyAnalysisIsGuarded() {
        // 追问细节后回复「没问题」不得触发 startGenerate（即使模型违规输出 [[execute]]）
        assertThat(AskService.shouldAuthorizePlanExecution("没问题", "要不要加优先级字段？")).isFalse();
        assertThat(AskService.shouldAuthorizePlanExecution("好的", "角色权限方面，普通员工能否查看他人报修单？")).isFalse();
        assertThat(AskService.shouldAuthorizePlanExecution("可以", "你更倾向方案 A 还是方案 B？")).isFalse();
        assertThat(AskService.shouldAuthorizePlanExecution("没问题", "开始生成之前，先确认是否需要导出 Excel？")).isFalse();
        assertThat(AskService.shouldAuthorizePlanExecution("没问题", null)).isFalse();

        var rogueParsed = AskService.parsePlanReply("好的，马上开始。\n[[execute]]", "");
        assertThat(rogueParsed.startGenerate()).isTrue();
        assertThat(AskService.shouldAuthorizePlanExecution("没问题", "要不要加优先级字段？")).isFalse();
        assertThat(rogueParsed.reply()).doesNotContain("[[execute]]");

        // 助手明确询问确认执行当前计划时，回复「没问题 / 同意 / 可以 / 开始吧」才放行
        assertThat(AskService.shouldAuthorizePlanExecution("没问题", "确认按以上计划开始生成吗？")).isTrue();
        assertThat(AskService.shouldAuthorizePlanExecution("同意", "确认执行当前计划吗？")).isTrue();
        assertThat(AskService.shouldAuthorizePlanExecution("可以", "可以开始生成了吗？")).isTrue();
        assertThat(AskService.shouldAuthorizePlanExecution("没问题", "如无异议请回复确认开始开发。")).isTrue();
        assertThat(AskService.shouldAuthorizePlanExecution("开始吧", "点击开始开发或回复没问题即开始。")).isTrue();

        // 显式计划执行命令始终放行
        for (String cmd : List.of("按这个计划开始做", "开始生成", "确认执行计划", "同意并开始开发")) {
            assertThat(AskService.shouldAuthorizePlanExecution(cmd, "要不要加优先级字段？")).as(cmd).isTrue();
        }

        // 只读利弊/风险/代价提问识别（绝不误触 start_modify / resume / discard）
        assertThat(AskService.isReadOnlyAnalysisQuestion("改成每页 20 条有什么好处")).isTrue();
        assertThat(AskService.isReadOnlyAnalysisQuestion("这样做有什么风险")).isTrue();
        assertThat(AskService.isReadOnlyAnalysisQuestion("A 和 B 各有什么代价")).isTrue();
        assertThat(AskService.isReadOnlyAnalysisQuestion("继续")).isFalse();
        assertThat(AskService.isReadOnlyAnalysisQuestion("同意继续")).isFalse();
    }

    @Test
    void catalogDetectsPureStaticCounterAndRejectsNonStaticRequests() {
        assertThat(Catalog.looksLikePureStaticHtml("直接生成一个静态计数器")).isTrue();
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

        // 本地运行中任务 steer → 严格两阶段：HTTP 立即返回 received（已收到）+ steerId，绝不提前宣称 applied_current_turn
        JsonNode received = c.ok(c.post("/api/tasks/" + tid + "/steer", Map.of("text", "签收先别做")));
        String steerId = received.path("steerId").asText();
        assertThat(steerId).startsWith("str_");
        assertThat(received.path("deliveryStatus").asText()).isEqualTo(TaskSignals.STEER_RECEIVED);
        assertThat(received.path("deliveryLabel").asText()).isEqualTo("已收到");
        assertThat(received.path("deliveryDetail").asText()).contains("已收到");
        assertThat(received.path("message").path("steer").asBoolean()).isTrue();

        // 紧接着发送第二条 steer 且不发送 steer_applied 回执 → 任务离开 RUNNING 进入 VERIFYING 时真实写入 task_message_queue 并降级为 steer_deferred（已加入下一轮 + queuedId）
        JsonNode unacked = c.ok(c.post("/api/tasks/" + tid + "/steer", Map.of("text", "导出按钮放右侧")));
        String unackedId = unacked.path("steerId").asText();
        assertThat(unackedId).startsWith("str_").isNotEqualTo(steerId);
        assertThat(unacked.path("deliveryStatus").asText()).isEqualTo(TaskSignals.STEER_RECEIVED);
        assertThat(unacked.path("deliveryLabel").asText()).isEqualTo("已收到");

        // 模拟 runner 对第一条 steer 在模型回合真实消费后回报 steer_applied → 推送 applied_current_turn（本轮已采用）并从待确认队列移除
        taskExecutor.emitSteerApplied(tid, steerId, "签收先别做", "consumed");

        JsonNode done = c.waitTask(tid);
        assertThat(done.path("status").asText()).isEqualTo("SUCCEEDED");
        List<JsonNode> evs = c.events(tid, 0, Map.of());
        assertThat(evs).anyMatch(e ->
                "steer".equals(e.path("type").asText())
                        && steerId.equals(e.path("payload").path("steerId").asText())
                        && "签收先别做".equals(e.path("payload").path("text").asText())
                        && "received".equals(e.path("payload").path("deliveryStatus").asText()));
        assertThat(evs).anyMatch(e ->
                "steer_applied".equals(e.path("type").asText())
                        && steerId.equals(e.path("payload").path("steerId").asText())
                        && "applied_current_turn".equals(e.path("payload").path("deliveryStatus").asText())
                        && "本轮已采用".equals(e.path("payload").path("deliveryLabel").asText()));
        assertThat(evs).noneMatch(e ->
                "steer_deferred".equals(e.path("type").asText())
                        && steerId.equals(e.path("payload").path("steerId").asText()));
        JsonNode deferredEv = evs.stream()
                .filter(e -> "steer_deferred".equals(e.path("type").asText())
                        && unackedId.equals(e.path("payload").path("steerId").asText()))
                .findFirst().orElseThrow();
        assertThat(deferredEv.path("payload").path("deliveryStatus").asText()).isEqualTo("queued_next_round");
        assertThat(deferredEv.path("payload").path("deliveryLabel").asText()).isEqualTo("已加入下一轮");
        String persistedQueuedId = deferredEv.path("payload").path("queuedId").asText();
        assertThat(persistedQueuedId).startsWith("queue_");

        // 验证 task_message_queue 中确实落库了该 queuedId 行；若 afterTerminal 已自动派发下一轮任务则等其结束避免活跃任务冲突
        Map<String, Object> queueRow = jdbc.sql("""
                select id, content, status, sent_task_id from task_message_queue where id = ?
                """).param(persistedQueuedId).query().singleRow();
        assertThat(queueRow.get("content")).isEqualTo("导出按钮放右侧");
        Object sentTaskIdObj = queueRow.get("sent_task_id");
        if (sentTaskIdObj != null && !String.valueOf(sentTaskIdObj).isBlank()) {
            c.waitTask(String.valueOf(sentTaskIdObj));
        }

        // 任务终态后再 steer → 409 NOT_STEERABLE
        Client.Res afterDone = c.post("/api/tasks/" + tid + "/steer", Map.of("text", "补一个字段"));
        assertThat(afterDone.status()).isEqualTo(409);
        assertThat(afterDone.code()).isEqualTo("NOT_STEERABLE");

        // 模拟跨实例（非本机 signals）RUNNING 任务 → 同样先返回 received（已收到）并落 task_signal（含 steerId）；切换为 VERIFYING → queued_next_round（已加入下一轮 + 真实 queuedId）
        String remoteTid = "tsk_remote_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        jdbc.sql("""
                insert into task (id, workspace_id, app_id, type, status, input, attempt,
                                  phase_label, progress, lease_owner, lease_until, created_at, started_at)
                values (?, ?, ?, 'modify', 'RUNNING', '{"content":"调整页面"}'::jsonb, 1,
                        'AI 正在编写', 45, 'remote-worker-sim', now() + interval '10 minutes', clock_timestamp(), clock_timestamp())
                """).params(remoteTid, ws, appId).update();
        try {
            JsonNode pending = c.ok(c.post("/api/tasks/" + remoteTid + "/steer", Map.of("text", "签收先别做")));
            String remoteSteerId = pending.path("steerId").asText();
            assertThat(remoteSteerId).startsWith("str_");
            assertThat(pending.path("deliveryStatus").asText()).isEqualTo(TaskSignals.STEER_RECEIVED);
            assertThat(pending.path("deliveryLabel").asText()).isEqualTo("已收到");
            String storedSteerId = jdbc.sql("select payload->>'steerId' from task_signal where task_id = ? and kind = 'steer' and consumed_at is null")
                    .param(remoteTid).query(String.class).single();
            assertThat(storedSteerId).isEqualTo(remoteSteerId);

            jdbc.sql("update task set status = 'VERIFYING', phase_label = '正在校验构建', progress = 85 where id = ?")
                    .param(remoteTid).update();
            JsonNode queued = c.ok(c.post("/api/tasks/" + remoteTid + "/steer", Map.of("text", "导出按钮放右侧")));
            assertThat(queued.path("deliveryStatus").asText()).isEqualTo("queued_next_round");
            assertThat(queued.path("deliveryLabel").asText()).isEqualTo("已加入下一轮");
            assertThat(queued.path("queued").path("id").asText()).isNotBlank();
            assertThat(queued.path("queuedId").asText()).isEqualTo(queued.path("queued").path("id").asText());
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

    @Test
    void wholeTurnVetoEnforcesServerSideBuildAndGenerateAuthorization() {
        List<String> vetoPhrases = List.of(
                "等负责人审核通过后，我们可以开始做",
                "我觉得可以开始做，但还缺两份材料",
                "我还没想好",
                "两个选项分别是什么意思"
        );
        for (String phrase : vetoPhrases) {
            assertThat(AskService.hasExplicitBuildAuthorization(phrase, false)).as("idle auth: %s", phrase).isFalse();
            assertThat(AskService.hasExplicitBuildAuthorization(phrase, true)).as("waiting auth: %s", phrase).isFalse();
            assertThat(AskService.canEmitBuildDirective(phrase, false)).as("canEmit: %s", phrase).isFalse();
            assertThat(AskService.shouldForceStartBuild(phrase)).as("forceStart: %s", phrase).isFalse();
            assertThat(AskService.shouldAuthorizePlanExecution(phrase, "确认按以上计划开始生成吗？"))
                    .as("planExec: %s", phrase).isFalse();
        }
        assertThat(AskService.isHesitationOrOptionQuestion("我还没想好")).isTrue();
        assertThat(AskService.isHesitationOrOptionQuestion("两个选项分别是什么意思")).isTrue();
        assertThat(AskService.isShortNonChoiceReply("没问题")).isTrue();
        assertThat(AskService.canEmitBuildDirective("没问题", false, "字段列表包含设备编号与紧急程度，这些字段可以吗？")).isFalse();
        assertThat(AskService.hasExplicitBuildAuthorization("材料齐了，按这个方案开始做", true)).isTrue();
        assertThat(AskService.shouldAuthorizePlanExecution("材料齐了，按这个方案开始做", "要不要加紧急程度字段？")).isTrue();

        Client c = client();
        // 1) 四类未授权语料 + 确认字段时回复「没问题」：POST /ask 剥离 [[build]]，POST /build(triggerSource=auto) 严格返回 409 BUILD_NOT_AUTHORIZED，0 应用创建
        for (String phrase : vetoPhrases) {
            String convId = c.ok(c.post("/api/conversations", Map.of())).path("id").asText();
            Client.Res askRes = c.send("POST", "/api/conversations/" + convId + "/ask",
                    Map.of("content", "[slowstream] " + phrase),
                    Map.of("Accept", "text/event-stream"));
            assertThat(askRes.status()).isEqualTo(200);
            assertThat(askRes.body())
                    .doesNotContain("[[build")
                    .contains("\"buildAuthorized\":false");
            Client.Res autoBuild = c.post("/api/conversations/" + convId + "/build",
                    Map.of("triggerSource", "auto"));
            assertThat(autoBuild.status()).as("auto build rejected for: %s", phrase).isEqualTo(409);
            assertThat(autoBuild.code()).isEqualTo("BUILD_NOT_AUTHORIZED");
        }

        // 确认字段时回复「没问题」
        String fieldConvId = c.ok(c.post("/api/conversations", Map.of())).path("id").asText();
        jdbc.sql("insert into conversation_message (id, conversation_id, role, content, created_at) values (?, ?, 'user', '做一个设备报修台账', clock_timestamp() - interval '3 seconds')")
                .params("cmsg_u1_" + UUID.randomUUID().toString().substring(0, 8), fieldConvId).update();
        jdbc.sql("insert into conversation_message (id, conversation_id, role, content, created_at) values (?, ?, 'assistant', '请确认报修单是否需要包含紧急程度与责任人字段？', clock_timestamp() - interval '2 seconds')")
                .params("cmsg_a1_" + UUID.randomUUID().toString().substring(0, 8), fieldConvId).update();
        Client.Res okFieldAsk = c.send("POST", "/api/conversations/" + fieldConvId + "/ask",
                Map.of("content", "[slowstream] 没问题"),
                Map.of("Accept", "text/event-stream"));
        assertThat(okFieldAsk.status()).isEqualTo(200);
        assertThat(okFieldAsk.body()).doesNotContain("[[build").contains("\"buildAuthorized\":false");
        Client.Res okFieldBuild = c.post("/api/conversations/" + fieldConvId + "/build", Map.of("triggerSource", "auto"));
        assertThat(okFieldBuild.status()).isEqualTo(409);
        assertThat(okFieldBuild.code()).isEqualTo("BUILD_NOT_AUTHORIZED");
        assertThat(c.ok(c.get("/api/apps")).size()).isZero();

        // 2) 计划阶段服务端授权门禁：POST /api/apps/{id}/generate(triggerSource=auto) 拒绝未授权对话
        JsonNode planApp = c.createApp("做一个设备报修计划台账");
        String appId = planApp.path("id").asText();
        jdbc.sql("insert into message (id, app_id, role, content, status, created_at) values (?, ?, 'assistant', '要不要加紧急程度字段？', 'ok', clock_timestamp() - interval '2 seconds')")
                .params("msg_pa_" + UUID.randomUUID().toString().substring(0, 8), appId).update();
        jdbc.sql("insert into message (id, app_id, role, content, status, created_at) values (?, ?, 'user', '没问题', 'ok', clock_timestamp() - interval '1 second')")
                .params("msg_pu_" + UUID.randomUUID().toString().substring(0, 8), appId).update();

        Client.Res genFieldConfirm = c.post("/api/apps/" + appId + "/generate", Map.of("triggerSource", "auto"));
        assertThat(genFieldConfirm.status()).isEqualTo(409);
        assertThat(genFieldConfirm.code()).isEqualTo("GENERATE_NOT_AUTHORIZED");

        for (String phrase : vetoPhrases) {
            Client.Res genBlocked = c.post("/api/apps/" + appId + "/generate",
                    Map.of("triggerSource", "auto", "content", phrase));
            assertThat(genBlocked.status()).as("auto generate rejected for: %s", phrase).isEqualTo(409);
            assertThat(genBlocked.code()).isEqualTo("GENERATE_NOT_AUTHORIZED");
        }
        long genTaskCount = 0;
        for (JsonNode t : c.ok(c.get("/api/apps/" + appId + "/tasks"))) {
            if ("generate".equals(t.path("type").asText())) genTaskCount++;
        }
        assertThat(genTaskCount).isZero();
    }

    @Test
    void explicitAuthorizationAndManualButtonCreateStrictlyOneAppUnderConcurrency() throws Exception {
        Client c = client();
        // 1) waiting_materials → 明确授权「材料齐了，按这个方案开始做」→ 并发连点 + 同幂等键重试，严格仅创建 1 个应用
        String conv1 = c.ok(c.post("/api/conversations", Map.of())).path("id").asText();
        assertThat(c.send("POST", "/api/conversations/" + conv1 + "/ask",
                Map.of("content", "先别开始做，我还缺两份材料"), Map.of("Accept", "text/event-stream")).status()).isEqualTo(200);
        assertThat(c.ok(c.get("/api/conversations/" + conv1)).path("buildWaitState").asText()).isEqualTo("waiting_materials");

        Client.Res authTurn = c.send("POST", "/api/conversations/" + conv1 + "/ask",
                Map.of("content", "材料齐了，按这个方案开始做"), Map.of("Accept", "text/event-stream"));
        assertThat(authTurn.status()).isEqualTo(200);
        assertThat(authTurn.body()).contains("\"buildAuthorized\":true");
        assertThat(c.ok(c.get("/api/conversations/" + conv1)).path("buildWaitState").asText()).isEqualTo("ready_to_build");

        String keyA = "trackc-auto-a-" + UUID.randomUUID();
        String keyB = "trackc-auto-b-" + UUID.randomUUID();
        CountDownLatch gate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Client.Res> callA = () -> {
                gate.await();
                return c.post("/api/conversations/" + conv1 + "/build", Map.of("triggerSource", "auto"), keyA);
            };
            Callable<Client.Res> callB = () -> {
                gate.await();
                return c.post("/api/conversations/" + conv1 + "/build", Map.of("triggerSource", "auto"), keyB);
            };
            Future<Client.Res> fa = pool.submit(callA);
            Future<Client.Res> fb = pool.submit(callB);
            gate.countDown();
            Client.Res ra = fa.get();
            Client.Res rb = fb.get();
            int okCount = (ra.status() == 200 ? 1 : 0) + (rb.status() == 200 ? 1 : 0);
            int conflictCount = (ra.status() == 409 ? 1 : 0) + (rb.status() == 409 ? 1 : 0);
            assertThat(okCount).isEqualTo(1);
            assertThat(conflictCount).isEqualTo(1);
            Client.Res winner = ra.status() == 200 ? ra : rb;
            Client.Res loser = ra.status() == 200 ? rb : ra;
            String winnerKey = ra.status() == 200 ? keyA : keyB;
            assertThat(loser.code()).isEqualTo("BUILD_ALREADY_STARTED");
            String createdAppId = winner.json().path("id").asText();
            // 同幂等键重试返回同一个应用，不新建第二个
            JsonNode retrySame = c.ok(c.post("/api/conversations/" + conv1 + "/build",
                    Map.of("triggerSource", "auto"), winnerKey));
            assertThat(retrySame.path("id").asText()).isEqualTo(createdAppId);
            long linkedApps = jdbc.sql("select count(*) from app_conversation where conversation_id = ?")
                    .param(conv1).query(Long.class).single();
            assertThat(linkedApps).isEqualTo(1L);
            String activeTid = winner.json().path("activeTask").path("id").asText("");
            if (!activeTid.isBlank()) c.waitTask(activeTid);
        } finally {
            pool.shutdownNow();
        }

        // 2) waiting_materials 状态下 auto 被拒，manual_button 显式按钮允许开工且连点严格仅创建 1 个应用
        String conv2 = c.ok(c.post("/api/conversations", Map.of())).path("id").asText();
        assertThat(c.send("POST", "/api/conversations/" + conv2 + "/ask",
                Map.of("content", "等负责人审核通过后，我们可以开始做"), Map.of("Accept", "text/event-stream")).status()).isEqualTo(200);
        Client.Res blockedAuto = c.post("/api/conversations/" + conv2 + "/build", Map.of("triggerSource", "auto"));
        assertThat(blockedAuto.status()).isEqualTo(409);
        assertThat(blockedAuto.code()).isEqualTo("BUILD_NOT_AUTHORIZED");

        String mKey1 = "trackc-manual-1-" + UUID.randomUUID();
        String mKey2 = "trackc-manual-2-" + UUID.randomUUID();
        JsonNode manualOk = c.ok(c.post("/api/conversations/" + conv2 + "/build",
                Map.of("triggerSource", "manual_button"), mKey1));
        assertThat(manualOk.path("id").asText()).isNotBlank();
        Client.Res manualDup = c.post("/api/conversations/" + conv2 + "/build",
                Map.of("triggerSource", "manual_button"), mKey2);
        assertThat(manualDup.status()).isEqualTo(409);
        assertThat(manualDup.code()).isEqualTo("BUILD_ALREADY_STARTED");
        long linkedConv2 = jdbc.sql("select count(*) from app_conversation where conversation_id = ?")
                .param(conv2).query(Long.class).single();
        assertThat(linkedConv2).isEqualTo(1L);
        String activeTid2 = manualOk.path("activeTask").path("id").asText("");
        if (!activeTid2.isBlank()) c.waitTask(activeTid2);
    }

    @Test
    void unfulfilledConditionsBackgroundStatementsAndFieldQuestionsNeverAuthorizeBuild() throws Exception {
        // 1) 未发生条件 / 普通背景陈述 / 不带问号追问字段：全链路返回 false
        List<String> blockedTurns = List.of(
                "负责人签完字以后我们就可以开始做",
                "签完字以后我们就可以开始做",
                "负责人签完字我们就可以开始做",
                "审批通过后我们就可以开始做",
                "生产流程还在由工艺和安环部门会签",
                "系统评估报告经总经理批过之后，请直接创建台账页面",
                "系统评估报告经总经理批过之后请直接创建台账页面",
                "总经理批过就请直接创建台账页面",
                "请直接创建台账页面，等总经理批过之后",
                "总监点头以后，帮我直接搭建看板",
                "评估报告还需要总经理批示",
                "预计下周开始做",
                "我们产线目前用 Excel 做设备台账，每天三班倒。",
                "去年我们建过一个报修系统。",
                "这是设备字段说明：设备编号、名称、车间、状态、负责人。",
                "请问设备编号字段怎么填",
                "把所有字段含义说明一下",
                "排序字段按默认",
                "没问题"
        );
        for (String turn : blockedTurns) {
            assertThat(AskService.hasExplicitBuildAuthorization(turn, false)).as("idle blocked: %s", turn).isFalse();
            assertThat(AskService.hasExplicitBuildAuthorization(turn, true)).as("waiting blocked: %s", turn).isFalse();
            assertThat(AskService.canEmitBuildDirective(turn, false, "确认按以上方案开始生成吗？"))
                    .as("model prose cannot authorize: %s", turn).isFalse();
        }
        assertThat(AskService.isDeferredBuildRequest("负责人签完字以后我们就可以开始做")).isTrue();
        assertThat(AskService.isDeferredBuildRequest("签完字以后我们就可以开始做")).isTrue();
        assertThat(AskService.isDeferredBuildRequest("生产流程还在由工艺和安环部门会签")).isTrue();
        assertThat(AskService.isDeferredBuildRequest("系统评估报告经总经理批过之后，请直接创建台账页面")).isTrue();
        assertThat(AskService.hasExplicitBuildAuthorization("已经审批通过，按当前方案开始做", true)).isTrue();
        assertThat(AskService.hasExplicitBuildAuthorization("总经理已经批过了，请直接创建台账页面", true)).isTrue();
        assertThat(AskService.hasExplicitBuildAuthorization("帮我做一个设备报修台账，工单关闭需要主管审批确认", false)).isTrue();
        assertThat(AskService.hasExplicitBuildAuthorization("帮我做一个审批中的工单统计看板", false)).isTrue();
        assertThat(AskService.hasExplicitBuildAuthorization("帮我做一个设备台账，只是配色要简洁一点", false)).isTrue();

        Client c = client();
        // 2) 同一会话先发「负责人签完字以后我们就可以开始做」→ 即使助手落库 [[build:开发网站]] 与“正在创建”正文，/build（含 auto 与省略 triggerSource）仍 409 BUILD_NOT_AUTHORIZED
        String convSign = c.ok(c.post("/api/conversations", Map.of())).path("id").asText();
        Client.Res signAsk = c.send("POST", "/api/conversations/" + convSign + "/ask",
                Map.of("content", "[slowstream] 负责人签完字以后我们就可以开始做"),
                Map.of("Accept", "text/event-stream"));
        assertThat(signAsk.status()).isEqualTo(200);
        assertThat(signAsk.body()).doesNotContain("[[build").contains("\"buildAuthorized\":false");
        assertThat(c.ok(c.get("/api/conversations/" + convSign)).path("buildWaitState").asText()).isEqualTo("waiting_materials");

        // 模拟异常模型在助手消息中写入 [[build:开发网站]] 与“系统正在创建”正文
        jdbc.sql("insert into conversation_message (id, conversation_id, role, content, created_at) values (?, ?, 'assistant', '[[build:开发网站]]\n收到，系统正在为你创建应用。', clock_timestamp())")
                .params("cmsg_rogue_" + UUID.randomUUID().toString().substring(0, 8), convSign).update();
        assertThat(c.post("/api/conversations/" + convSign + "/build", Map.of("triggerSource", "auto")).code())
                .isEqualTo("BUILD_NOT_AUTHORIZED");
        assertThat(c.post("/api/conversations/" + convSign + "/build", Map.of()).code())
                .isEqualTo("BUILD_NOT_AUTHORIZED");

        // 同一会话再发纯提问 → 保持 waiting_materials，仍 409
        Client.Res qAsk = c.send("POST", "/api/conversations/" + convSign + "/ask",
                Map.of("content", "请问设备编号字段怎么填"),
                Map.of("Accept", "text/event-stream"));
        assertThat(qAsk.status()).isEqualTo(200);
        assertThat(qAsk.body()).contains("\"buildAuthorized\":false");
        assertThat(c.ok(c.get("/api/conversations/" + convSign)).path("buildWaitState").asText()).isEqualTo("waiting_materials");
        assertThat(c.post("/api/conversations/" + convSign + "/build", Map.of("triggerSource", "auto")).status()).isEqualTo(409);

        // 同一会话再发会签进行中 + 经总经理批过之后请直接创建 → 保持 waiting_materials，仍 409 BUILD_NOT_AUTHORIZED
        for (String pendingTurn : List.of(
                "生产流程还在由工艺和安环部门会签",
                "[slowstream] 系统评估报告经总经理批过之后，请直接创建台账页面"
        )) {
            Client.Res pAsk = c.send("POST", "/api/conversations/" + convSign + "/ask",
                    Map.of("content", pendingTurn),
                    Map.of("Accept", "text/event-stream"));
            assertThat(pAsk.status()).isEqualTo(200);
            assertThat(pAsk.body()).doesNotContain("[[build").contains("\"buildAuthorized\":false");
            assertThat(c.ok(c.get("/api/conversations/" + convSign)).path("buildWaitState").asText()).isEqualTo("waiting_materials");
            assertThat(c.post("/api/conversations/" + convSign + "/build", Map.of("triggerSource", "auto")).code())
                    .isEqualTo("BUILD_NOT_AUTHORIZED");
        }

        // 同一会话发「已经审批通过，按当前方案开始做」→ buildAuthorized=true、ready_to_build，并发双发 /build 严格只创建 1 个应用
        Client.Res signedAsk = c.send("POST", "/api/conversations/" + convSign + "/ask",
                Map.of("content", "已经审批通过，按当前方案开始做"),
                Map.of("Accept", "text/event-stream"));
        assertThat(signedAsk.status()).isEqualTo(200);
        assertThat(signedAsk.body()).contains("\"buildAuthorized\":true");
        assertThat(c.ok(c.get("/api/conversations/" + convSign)).path("buildWaitState").asText()).isEqualTo("ready_to_build");

        JsonNode builtSign = c.ok(c.post("/api/conversations/" + convSign + "/build",
                Map.of("triggerSource", "auto"), "sign-once-" + UUID.randomUUID()));
        assertThat(builtSign.path("id").asText()).isNotBlank();
        Client.Res dupSign = c.post("/api/conversations/" + convSign + "/build",
                Map.of("triggerSource", "auto"), "sign-dup-" + UUID.randomUUID());
        assertThat(dupSign.status()).isEqualTo(409);
        assertThat(dupSign.code()).isEqualTo("BUILD_ALREADY_STARTED");
        long linkedSign = jdbc.sql("select count(*) from app_conversation where conversation_id = ?")
                .param(convSign).query(Long.class).single();
        assertThat(linkedSign).isEqualTo(1L);
        String signTid = builtSign.path("activeTask").path("id").asText("");
        if (!signTid.isBlank()) c.waitTask(signTid);

        // 3) 普通背景陈述（idle 态 + 异常模型 [[build]]）也绝不允许 /build 自动创建
        String convBg = c.ok(c.post("/api/conversations", Map.of())).path("id").asText();
        Client.Res bgAsk = c.send("POST", "/api/conversations/" + convBg + "/ask",
                Map.of("content", "[slowstream] 我们产线目前用 Excel 做设备台账，每天三班倒。"),
                Map.of("Accept", "text/event-stream"));
        assertThat(bgAsk.status()).isEqualTo(200);
        assertThat(bgAsk.body()).doesNotContain("[[build").contains("\"buildAuthorized\":false");
        jdbc.sql("insert into conversation_message (id, conversation_id, role, content, created_at) values (?, ?, 'assistant', '[[build:开发网站]]\n马上创建。', clock_timestamp())")
                .params("cmsg_bg_" + UUID.randomUUID().toString().substring(0, 8), convBg).update();
        Client.Res bgBuild = c.post("/api/conversations/" + convBg + "/build", Map.of("triggerSource", "auto"));
        assertThat(bgBuild.status()).isEqualTo(409);
        assertThat(bgBuild.code()).isEqualTo("BUILD_NOT_AUTHORIZED");

        // 4) 过期 ready_to_build 遇非授权新一轮立即复位并拦截 /build
        String convStale = c.ok(c.post("/api/conversations", Map.of())).path("id").asText();
        c.send("POST", "/api/conversations/" + convStale + "/ask",
                Map.of("content", "先别开始，我先发旧表"), Map.of("Accept", "text/event-stream"));
        c.send("POST", "/api/conversations/" + convStale + "/ask",
                Map.of("content", "已经签字通过，按当前方案开始做"), Map.of("Accept", "text/event-stream"));
        assertThat(c.ok(c.get("/api/conversations/" + convStale)).path("buildWaitState").asText()).isEqualTo("ready_to_build");
        Client.Res staleFollow = c.send("POST", "/api/conversations/" + convStale + "/ask",
                Map.of("content", "我们目前每天三班倒，每个班次约 20 条记录。"), Map.of("Accept", "text/event-stream"));
        assertThat(staleFollow.body()).contains("\"buildAuthorized\":false");
        assertThat(c.ok(c.get("/api/conversations/" + convStale)).path("buildWaitState").asText()).isEqualTo("idle");
        assertThat(c.post("/api/conversations/" + convStale + "/build", Map.of("triggerSource", "auto")).code())
                .isEqualTo("BUILD_NOT_AUTHORIZED");

        // 5) 首轮明确要求直接创建（保留原有直达体验，业务描述里的「提交后生成工单号 / 如果状态异常」不误拦）
        String convDirect = c.ok(c.post("/api/conversations", Map.of())).path("id").asText();
        Client.Res directAsk = c.send("POST", "/api/conversations/" + convDirect + "/ask",
                Map.of("content", "直接创建一个纯静态单页设备报修台账，包含提交后生成工单号、如果状态异常就标红"),
                Map.of("Accept", "text/event-stream"));
        assertThat(directAsk.status()).isEqualTo(200);
        assertThat(directAsk.body()).contains("\"buildAuthorized\":true");
        JsonNode builtDirect = c.ok(c.post("/api/conversations/" + convDirect + "/build",
                Map.of("triggerSource", "auto"), "direct-once-" + UUID.randomUUID()));
        assertThat(builtDirect.path("id").asText()).isNotBlank();
        String directTid = builtDirect.path("activeTask").path("id").asText("");
        if (!directTid.isBlank()) c.waitTask(directTid);
    }
}
