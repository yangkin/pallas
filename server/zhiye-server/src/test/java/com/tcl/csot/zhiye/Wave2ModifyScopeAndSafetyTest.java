package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.entity.TaskRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.DraftRepository;
import com.tcl.csot.zhiye.repository.MessageRepository;
import com.tcl.csot.zhiye.repository.TaskRepository;
import com.tcl.csot.zhiye.service.app.AppService;
import com.tcl.csot.zhiye.service.chat.AskService;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.service.task.CheckpointService;
import com.tcl.csot.zhiye.service.task.TaskSignals;
import com.tcl.csot.zhiye.service.workspace.WorkspaceMemoryService;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 2 端到端集成测试：
 * 1. 工作台系统提示词去噪（无创造页 [[build:...]] 规则）+ 防幻觉与改动范围约束；
 * 2. 新增只读诊断工具 app_runtime_errors（查 platform_event_log WARN/ERROR）与 version_diff（真实 git 差异）；
 * 3. start_modify MAX_TOKENS 截断与混合 tool_calls 自愈恢复 + 触发用户消息 task_id 绑定；
 * 4. 队列安全：CANCELLED 不自动续跑，SUCCEEDED 续跑且保留 model/modelBilling/ecosystems；
 * 5. 陈旧草稿 baseVersionId 校验防护，不把过时 draftPatches 塞进新 modify 任务；
 * 6. CheckpointService.restore 事务锁与活跃任务/未保存草稿冲突保护；
 * 7. TaskController.draftPreview 对云服务/SDK 应用注入 window.__ZHIYE_CLOUD__ 与 /cloud/sdk.js 预览令牌；
 * 8. WorkspaceMemoryService 修改态软约束 framing 与 30s 学习去重。
 */
class Wave2ModifyScopeAndSafetyTest extends IntegrationTest {
    static { System.setProperty("KIMI_API_KEY", System.getenv().getOrDefault("KIMI_API_KEY", "test-key")); }

    @Autowired AppService appService;
    @Autowired AskService askService;
    @Autowired AppRepository appRepo;
    @Autowired TaskRepository taskRepo;
    @Autowired MessageRepository messageRepo;
    @Autowired DraftRepository draftRepo;
    @Autowired CheckpointService checkpoints;
    @Autowired TaskSignals signals;
    @Autowired CloudService cloudService;
    @Autowired WorkspaceMemoryService memoryService;
    @Autowired JdbcClient jdbc;

    @Test
    void workbenchSystemPromptOmitsCreateBuildDirectivesAndEnforcesScopeAndAntiHallucination() throws Exception {
        Client c = client();
        String appId = c.createApp("做一个库存盘点工具").path("id").asText();
        String ws = appRepo.findById(appId).orElseThrow().workspaceId();
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");

        // 创造页（appId == null）保留 [[build:...]] 规则
        String createBody = new String(askService.body(ws, "我想做一个报销审批工具", List.of(), null), StandardCharsets.UTF_8);
        assertThat(createBody).contains("[[build:");

        // 工作台（appId != null）剔除 [[build:...]] 创造页噪声，并注入改动范围与防幻觉规则
        String wbBody = new String(askService.body(ws, "帮我把导出按钮改一下", List.of(), appId), StandardCharsets.UTF_8);
        assertThat(wbBody)
                .doesNotContain("[[build:")
                .contains("已确证根因")
                .contains("已验证通过")
                .contains("不改动");
    }

    @Test
    void diagnosticToolsReadRuntimeErrorsAndRealVersionDiff() throws Exception {
        Client c = client();
        String appId = c.createApp("做一个索赔核对助手").path("id").asText();
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");

        // 制造一次真实的 V2 修改，产生 V1 -> V2 的 git diff
        String modTask = c.ok(c.post("/api/apps/" + appId + "/messages", Map.of("content", "把页面标题改成索赔核对系统")))
                .path("task").path("id").asText();
        assertThat(c.waitTask(modTask).path("status").asText()).isEqualTo("SUCCEEDED");

        // 写入该应用的运行态错误事件（含 app_ai ERROR、cloud_fn WARN、llm_gateway ERROR、以及应被过滤的 INFO 和其他应用错误）
        jdbc.sql("""
                insert into platform_event_log (category, level, action, app_id, ok, status_code, summary, detail)
                values ('app_ai', 'ERROR', 'chat', ?, false, 400, 'AI 提取接口参数错误', 'missing required field messages'),
                       ('cloud_fn', 'WARN', 'invoke', ?, false, 502, '云函数超时告警', 'fn/extract timeout 15s'),
                       ('llm_gateway', 'ERROR', 'proxy', ?, false, 429, '模型上游限流', 'rate limit exceeded'),
                       ('app_ai', 'INFO', 'chat', ?, true, 200, '这是一条正常日志不应出现', 'ok'),
                       ('app_ai', 'ERROR', 'chat', 'app_other_999', false, 500, '其他应用的报错不应泄露', 'secret')
                """).params(appId, appId, appId, appId).update();

        var errMethod = AskService.class.getDeclaredMethod("appRuntimeErrorsTool", String.class);
        errMethod.setAccessible(true);
        String errOut = (String) errMethod.invoke(askService, appId);
        assertThat(errOut)
                .contains("AI 提取接口参数错误")
                .contains("HTTP 400")
                .contains("云函数超时告警")
                .contains("模型上游限流")
                .doesNotContain("这是一条正常日志不应出现")
                .doesNotContain("其他应用的报错不应泄露");

        var diffMethod = AskService.class.getDeclaredMethod("versionDiffTool", String.class, int.class, String.class);
        diffMethod.setAccessible(true);
        String diffOut = (String) diffMethod.invoke(askService, appId, 0, "");
        assertThat(diffOut)
                .contains("V2")
                .contains("V1")
                .contains("src/App.tsx")
                .contains("@@");
    }

    @Test
    void truncatedAndMixedStartModifyRecoverCleanlyAndLinkTriggeringUserMessage() {
        Client c = client();
        String appId = c.createApp("做一个任务看板").path("id").asText();
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");

        // 1) 单工具 start_modify 截断 JSON → 告知精简重试 → 成功拉起修改任务并绑定用户消息 task_id
        Client.Res sse1 = c.send("POST", "/api/chat/ask",
                Map.of("appId", appId, "content", "帮我改一下标题 [truncated_start_modify]"),
                Map.of("Accept", "text/event-stream"));
        assertThat(sse1.status()).isEqualTo(200);
        assertThat(sse1.body())
                .contains("event:task_started")
                .doesNotContain("未知工具");

        String taskId1 = extractTaskIdFromTaskStarted(sse1.body());
        assertThat(taskId1).isNotBlank();
        assertThat(c.waitTask(taskId1).path("status").asText()).isEqualTo("SUCCEEDED");

        TaskRow t1 = taskRepo.findById(taskId1).orElseThrow();
        assertThat(t1.input().path("rawUserContent").asText()).contains("帮我改一下标题");
        assertThat(t1.input().path("content").asText())
                .contains("把标题改成“精简标题”")
                .contains("### 本次改动范围")
                .contains("### 明确不改动范围（保持原样）");

        // 验证触发该任务的用户消息已关联 task_id，且终态后状态更新为 ok
        List<MessageRepository.MessageRow> msgs1 = messageRepo.list(appId);
        assertThat(msgs1).anySatisfy(m -> {
            assertThat(m.role()).isEqualTo("user");
            assertThat(m.content()).contains("[truncated_start_modify]");
            assertThat(m.taskId()).isEqualTo(taskId1);
            assertThat(m.status()).isEqualTo("ok");
        });

        // 2) 混合 tool_calls [list_files, truncated start_modify] → 同样不出现「未知工具」，第二轮成功拉起修改
        Client.Res sse2 = c.send("POST", "/api/chat/ask",
                Map.of("appId", appId, "content", "先看文件再改标题 [mixed_truncated_start_modify]"),
                Map.of("Accept", "text/event-stream"));
        assertThat(sse2.status()).isEqualTo(200);
        assertThat(sse2.body())
                .contains("event:task_started")
                .doesNotContain("未知工具");
        String taskId2 = extractTaskIdFromTaskStarted(sse2.body());
        assertThat(taskId2).isNotBlank();
        assertThat(c.waitTask(taskId2).path("status").asText()).isEqualTo("SUCCEEDED");
    }

    @Test
    void queueDoesNotDrainOnCancelAndPreservesOptionsWhenDrainingAfterSucceeded() {
        Client c = client();
        String appId = c.createApp("做一个公告栏").path("id").asText();
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");

        // 启动一个慢任务并附带带 model / modelBilling / ecosystems 的排队消息
        String slow1 = c.ok(c.post("/api/apps/" + appId + "/messages", Map.of("content", "第一轮修改 [slow]")))
                .path("task").path("id").asText();
        c.waitUntil(slow1, t -> "RUNNING".equals(t.path("status").asText()));

        Map<String, Object> qPayload = Map.of(
                "content", "排队任务：补充统计卡片",
                "model", "auto",
                "modelBilling", "FREE",
                "ecosystems", Map.of("sources", List.of("sales_api"))
        );
        c.ok(c.post("/api/tasks/" + slow1 + "/queued", qPayload));

        // 取消任务：队列绝不自动消费
        c.ok(c.post("/api/tasks/" + slow1 + "/cancel", Map.of()));
        assertThat(c.waitTask(slow1).path("status").asText()).isEqualTo("CANCELLED");
        assertThat(c.ok(c.get("/api/apps/" + appId + "/queued"))).hasSize(1);

        // 失败任务（上游 503 导致 FAILED）：队列同样绝不自动消费
        com.tcl.csot.zhiye.support.FakeUpstreamController.failNext = 5;
        try {
            String failing = c.ok(c.post("/api/apps/" + appId + "/messages", Map.of("content", "模拟失败的修改")))
                    .path("task").path("id").asText();
            assertThat(c.waitTask(failing).path("status").asText()).isEqualTo("FAILED");
        } finally {
            com.tcl.csot.zhiye.support.FakeUpstreamController.failNext = 0;
        }
        assertThat(c.ok(c.get("/api/apps/" + appId + "/queued"))).hasSize(1);

        // 正常 SUCCEEDED 完成后 → 触发自动消费并保留 model / modelBilling / ecosystems
        String succeeding = c.ok(c.post("/api/apps/" + appId + "/messages", Map.of("content", "第二轮正常修改页脚文案")))
                .path("task").path("id").asText();
        assertThat(c.waitTask(succeeding).path("status").asText()).isEqualTo("SUCCEEDED");

        // 等待排队任务被创建并执行完成
        String drainedId = null;
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            List<TaskRow> all = jdbc.sql("select * from task where app_id = ? order by created_at desc")
                    .param(appId).query(TaskRow::map).list();
            for (TaskRow tr : all) {
                if ("modify".equals(tr.type()) && tr.input().path("content").asText("").contains("排队任务：补充统计卡片")) {
                    drainedId = tr.id();
                    break;
                }
            }
            if (drainedId != null) break;
            try { Thread.sleep(200); } catch (InterruptedException e) { throw new RuntimeException(e); }
        }
        assertThat(drainedId).as("SUCCEEDED 后应自动续跑排队任务").isNotNull();
        assertThat(c.waitTask(drainedId, Duration.ofSeconds(60)).path("status").asText()).isEqualTo("SUCCEEDED");

        TaskRow drained = taskRepo.findById(drainedId).orElseThrow();
        assertThat(drained.input().path("model").asText()).isEqualTo("auto");
        assertThat(drained.input().path("modelBilling").asText()).isEqualTo("FREE");
        assertThat(drained.input().path("ecosystems").path("sources").get(0).asText()).isEqualTo("sales_api");
    }

    @Test
    void staleDraftPatchesWithMismatchedBaseVersionAreNotAttachedToModifyTask() {
        Client c = client();
        String appId = c.createApp("做一个审批列表").path("id").asText();
        String ws = appRepo.findById(appId).orElseThrow().workspaceId();
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");
        String v1Id = appRepo.findById(appId).orElseThrow().currentVersionId();

        // 升级到 V2
        String mod1 = c.ok(c.post("/api/apps/" + appId + "/messages", Map.of("content", "把副标题改一下")))
                .path("task").path("id").asText();
        assertThat(c.waitTask(mod1).path("status").asText()).isEqualTo("SUCCEEDED");
        String v2Id = appRepo.findById(appId).orElseThrow().currentVersionId();
        assertThat(v2Id).isNotEqualTo(v1Id);

        // 模拟遗留的陈旧草稿（baseVersionId 仍指向 V1，而非当前 V2）
        draftRepo.upsert(appId, v1Id, Json.M.createArrayNode()
                .add(Json.obj().put("loc", "src/App.tsx:10").put("text", "陈旧草稿文字")));

        Map<String, Object> taskView = appService.startAutonomousModify(
                ws, appId, "把页脚颜色调浅一点", "调浅页脚颜色", "把页脚颜色调浅一点",
                List.of(), List.of(), "auto", null, null);
        String tId = String.valueOf(taskView.get("id"));
        TaskRow row = taskRepo.findById(tId).orElseThrow();
        assertThat(row.input().has("draftPatches"))
                .as("baseVersionId 与当前版本不匹配的陈旧草稿绝不能附带到新 modify 任务")
                .isFalse();
        assertThat(c.waitTask(tId).path("status").asText()).isEqualTo("SUCCEEDED");
    }

    @Test
    void checkpointRestoreGuardsAgainstUnsavedDraftAndActiveTask() throws Exception {
        Client c = client();
        String appId = c.createApp("做一个考勤统计页").path("id").asText();
        String ws = appRepo.findById(appId).orElseThrow().workspaceId();
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");

        List<Map<String, Object>> cps = checkpoints.list(ws, appId);
        assertThat(cps).isNotEmpty();
        String cpId = String.valueOf(cps.get(0).get("id"));
        AppRow app = appRepo.findById(appId).orElseThrow();

        // 1) 存在未保存可视化草稿时拒绝回退（DRAFT_PENDING）
        draftRepo.upsert(appId, app.currentVersionId(), Json.M.createArrayNode()
                .add(Json.obj().put("loc", "src/App.tsx:5").put("text", "未保存改动")));
        assertThatThrownBy(() -> checkpoints.restore(ws, appId, cpId))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("DRAFT_PENDING"));
        draftRepo.delete(appId);

        // 2) 存在进行中任务时拒绝回退（APP_BUSY）
        String running = c.ok(c.post("/api/apps/" + appId + "/messages", Map.of("content", "修改列表样式 [slow]")))
                .path("task").path("id").asText();
        c.waitUntil(running, t -> "RUNNING".equals(t.path("status").asText()));
        assertThatThrownBy(() -> checkpoints.restore(ws, appId, cpId))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("APP_BUSY"));

        // 取消任务后恢复正常回退
        c.ok(c.post("/api/tasks/" + running + "/cancel", Map.of()));
        assertThat(c.waitTask(running).path("status").asText()).isEqualTo("CANCELLED");

        Map<String, Object> restored = checkpoints.restore(ws, appId, cpId);
        assertThat(restored.get("ok")).isEqualTo(true);
        assertThat(restored.get("restoredFrom")).isEqualTo(cpId);
    }

    @Test
    void draftPreviewInjectsCloudSdkAndPreviewTokenForCloudOrSdkApps(@TempDir Path tempDir) throws Exception {
        Client c = client();
        String appId = c.createApp("做一个智能提取工具").path("id").asText();
        String genTaskId = c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText();
        assertThat(c.waitTask(genTaskId).path("status").asText()).isEqualTo("SUCCEEDED");

        // 1) 普通静态页且未启用云服务、未引用 zhiye.* SDK → 不注入
        Path plainDir = tempDir.resolve("plain");
        Files.createDirectories(plainDir);
        Files.writeString(plainDir.resolve("index.html"), "<!doctype html><html><head></head><body>Hello Plain</body></html>");
        signals.registerDraftPreview(genTaskId, "tok-plain-1", "static", plainDir);
        try {
            Client.Res r1 = c.get("/api/tasks/" + genTaskId + "/draft-preview/tok-plain-1/");
            assertThat(r1.status()).isEqualTo(200);
            assertThat(r1.body()).contains("Hello Plain").doesNotContain("window.__ZHIYE_CLOUD__");
        } finally {
            signals.remove(genTaskId);
        }

        // 2) 未开云数据库但前端代码引用 zhiye.ai → 自动注入 window.__ZHIYE_CLOUD__ + /cloud/sdk.js + 预览 token
        Path sdkDir = tempDir.resolve("sdk");
        Files.createDirectories(sdkDir);
        Files.writeString(sdkDir.resolve("index.html"),
                "<!doctype html><html><head><title>AI</title></head><body><script>window.zhiye.ai.chat('hi')</script></body></html>");
        signals.registerDraftPreview(genTaskId, "tok-sdk-2", "static", sdkDir);
        try {
            Client.Res r2 = c.get("/api/tasks/" + genTaskId + "/draft-preview/tok-sdk-2/");
            assertThat(r2.status()).isEqualTo(200);
            assertThat(r2.body())
                    .contains("window.__ZHIYE_CLOUD__=")
                    .contains("\"token\":")
                    .contains("/cloud/sdk.js");
        } finally {
            signals.remove(genTaskId);
        }

        // 3) 启用云服务后，哪怕是普通 HTML 也自动注入 window.__ZHIYE_CLOUD__ + /cloud/sdk.js
        String ws = appRepo.findById(appId).orElseThrow().workspaceId();
        cloudService.enable(ws, appId);
        signals.registerDraftPreview(genTaskId, "tok-cloud-3", "static", plainDir);
        try {
            Client.Res r3 = c.get("/api/tasks/" + genTaskId + "/draft-preview/tok-cloud-3/");
            assertThat(r3.status()).isEqualTo(200);
            assertThat(r3.body())
                    .contains("window.__ZHIYE_CLOUD__=")
                    .contains("\"cloud\":true")
                    .contains("/cloud/sdk.js");
        } finally {
            signals.remove(genTaskId);
        }
    }

    @Test
    void workspaceMemoryUsesSoftFramingForModifyAndDeduplicatesLearningWithin30Seconds() {
        Client c = client();
        String appId = c.createApp("做一个研发工单系统").path("id").asText();
        String ws = appRepo.findById(appId).orElseThrow().workspaceId();

        memoryService.add(ws, Json.obj().put("category", "preference").put("content", "偏好浅色清爽工业风格"));
        String createSec = memoryService.promptSection(ws, false);
        String modifySec = memoryService.promptSection(ws, true);
        assertThat(createSec).contains("偏好浅色清爽工业风格");
        assertThat(modifySec)
                .contains("偏好浅色清爽工业风格")
                .contains("软默认值，仅供参考")
                .contains("绝不可覆盖当前应用的既有视觉风格");

        int before = memoryService.list(ws).size();
        // 两次连续调用同一句话（一次附带生态块），30 秒去重生效且只录入一次正则快路径记忆
        String raw = "记住以后表格默认都要带导出 Excel 按钮";
        memoryService.learnFromPrompt(ws, raw + "\n\n【已选生态能力】\n- 数据源：demo");
        memoryService.learnFromPrompt(ws, raw);
        int after = memoryService.list(ws).size();
        assertThat(after - before).isLessThanOrEqualTo(1);
    }

    private static String extractTaskIdFromTaskStarted(String sseBody) {
        Matcher m = Pattern.compile("event:task_started\\s*\\ndata:\\s*(\\{[^\\n]+\\})").matcher(sseBody);
        if (!m.find()) return null;
        return Json.read(m.group(1)).path("id").asText(null);
    }
}
