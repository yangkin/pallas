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

        // 紧接着发送第二条 steer 且不发送 steer_applied 回执 → 任务离开 RUNNING 进入 VERIFYING 时诚实降级为 steer_deferred（已安排到下一轮）
        JsonNode unacked = c.ok(c.post("/api/tasks/" + tid + "/steer", Map.of("text", "导出按钮放右侧")));
        String unackedId = unacked.path("steerId").asText();
        assertThat(unackedId).startsWith("str_").isNotEqualTo(steerId);
        assertThat(unacked.path("deliveryStatus").asText()).isEqualTo(TaskSignals.STEER_RECEIVED);
        assertThat(unacked.path("deliveryLabel").asText()).isEqualTo("已收到");

        // 模拟 runner 对第一条 steer 真实完成 session.steer 后回报 steer_applied → 推送 applied_current_turn（已用于本轮）并从待确认队列移除
        taskExecutor.emitSteerApplied(tid, steerId, "签收先别做", "applied");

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
                        && "已用于本轮".equals(e.path("payload").path("deliveryLabel").asText()));
        assertThat(evs).noneMatch(e ->
                "steer_deferred".equals(e.path("type").asText())
                        && steerId.equals(e.path("payload").path("steerId").asText()));
        assertThat(evs).anyMatch(e ->
                "steer_deferred".equals(e.path("type").asText())
                        && unackedId.equals(e.path("payload").path("steerId").asText())
                        && "queued_next_round".equals(e.path("payload").path("deliveryStatus").asText())
                        && "已安排到下一轮".equals(e.path("payload").path("deliveryLabel").asText()));

        // 任务终态后再 steer → 409 NOT_STEERABLE
        Client.Res afterDone = c.post("/api/tasks/" + tid + "/steer", Map.of("text", "补一个字段"));
        assertThat(afterDone.status()).isEqualTo(409);
        assertThat(afterDone.code()).isEqualTo("NOT_STEERABLE");

        // 模拟跨实例（非本机 signals）RUNNING 任务 → 同样先返回 received（已收到）并落 task_signal（含 steerId）；切换为 VERIFYING → queued_next_round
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
