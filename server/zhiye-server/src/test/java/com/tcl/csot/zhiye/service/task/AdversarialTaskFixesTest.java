package com.tcl.csot.zhiye.service.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.entity.TaskRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.repository.*;
import com.tcl.csot.zhiye.service.app.AppService;
import com.tcl.csot.zhiye.service.llm.TaskTokenService;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.service.workspace.QuotaService;
import com.tcl.csot.zhiye.storage.ObjectStore;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 对抗审查与线上压测发现的后端 P0/P1/P2 问题回归单元测试：
 * - P0 #1：TaskQueueService 跨工作空间素材隔离 & 非法类型/超限拦截；TaskExecutor.copyAssets/assetPaths 租户过滤；
 * - P1 #5：PAUSED 任务 retry 支持附带补充指令与素材并合并至 app/input；
 * - P1 #8：TaskQueueService 排队消息放宽至 12,000 字且保留 ecosystems；
 * - P1 #11：service -> vite 降级在当前 reconciling 任务立即链接模板 node_modules；
 * - P1 #12：commit 后在 deployPreview 阶段取消 modify/generate 输出准确系统文案。
 */
class AdversarialTaskFixesTest {

    private static PlatformTransactionManager noopTx() {
        return new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition def) { return new SimpleTransactionStatus(); }
            @Override public void commit(TransactionStatus status) {}
            @Override public void rollback(TransactionStatus status) {}
        };
    }

    private static AppRow sampleApp(String id, String ws, String currentVer, String kind) {
        return new AppRow(id, ws, "DemoApp", false, "service".equals(kind) ? "fullstack" : "web",
                "", "prompt", "", null, false, "fast", "auto", false, "ready", "create",
                "service".equals(kind) ? "Node.js" : "React", kind, true, "demo-app",
                List.of(), currentVer, null, Instant.now(), Instant.now(), null);
    }

    private static TaskRow sampleTask(String id, String ws, String appId, String type, String status,
                                      String baseVer, String resultVer, String errorCode, JsonNode input) {
        return new TaskRow(id, ws, appId, type, status, baseVer, input == null ? Json.obj() : input,
                null, errorCode, null, null, 1, null, "running", 50, resultVer, null, null,
                0, 100000, Instant.now(), Instant.now(), null, null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void queueEnqueueValidatesAssetOwnershipDeduplicatesAndAllowsUpTo12000Chars() {
        TaskQueueRepository queueRepo = mock(TaskQueueRepository.class);
        TaskRepository taskRepo = mock(TaskRepository.class);
        AppRepository appRepo = mock(AppRepository.class);
        MessageRepository msgRepo = mock(MessageRepository.class);
        QuotaService quota = mock(QuotaService.class);
        when(quota.withWorkspaceLock(anyString(), any(Supplier.class))).thenAnswer(inv -> inv.getArgument(1, Supplier.class).get());

        JdbcClient jdbc = mock(JdbcClient.class);
        JdbcClient.StatementSpec spec = mock(JdbcClient.StatementSpec.class);
        JdbcClient.MappedQuerySpec<Long> countOk = mock(JdbcClient.MappedQuerySpec.class);
        JdbcClient.MappedQuerySpec<Long> countZero = mock(JdbcClient.MappedQuerySpec.class);
        when(countOk.single()).thenReturn(1L);
        when(countZero.single()).thenReturn(0L);
        when(jdbc.sql("select count(*) from asset where id = ? and workspace_id = ?")).thenReturn(spec);
        when(spec.params(eq("as_own"), eq("ws_1"))).thenReturn(spec);
        when(spec.params(eq("as_other"), eq("ws_1"))).thenReturn(mock(JdbcClient.StatementSpec.class));

        // 区分本空间与跨空间素材查询
        JdbcClient.StatementSpec ownSpec = mock(JdbcClient.StatementSpec.class);
        JdbcClient.StatementSpec otherSpec = mock(JdbcClient.StatementSpec.class);
        when(jdbc.sql("select count(*) from asset where id = ? and workspace_id = ?")).thenReturn(spec);
        when(spec.params("as_own", "ws_1")).thenReturn(ownSpec);
        when(ownSpec.query(Long.class)).thenReturn(countOk);
        when(spec.params("as_other", "ws_1")).thenReturn(otherSpec);
        when(otherSpec.query(Long.class)).thenReturn(countZero);

        TaskRow active = sampleTask("tsk_1", "ws_1", "app_1", "modify", "RUNNING", "ver_1", null, null, Json.obj());
        when(taskRepo.find("ws_1", "tsk_1")).thenReturn(Optional.of(active));
        when(appRepo.find("ws_1", "app_1")).thenReturn(Optional.of(sampleApp("app_1", "ws_1", "ver_1", "template")));

        ArgumentCaptor<JsonNode> optCaptor = ArgumentCaptor.forClass(JsonNode.class);
        when(queueRepo.insert(anyString(), eq("tsk_1"), eq("app_1"), eq("ws_1"), anyString(), eq(false), optCaptor.capture()))
                .thenAnswer(inv -> new TaskQueueRepository.QueuedMessage(
                        inv.getArgument(0), "tsk_1", "app_1", "ws_1", inv.getArgument(4),
                        "pending", Instant.now(), null, false, inv.getArgument(6)));

        TaskQueueService svc = new TaskQueueService(queueRepo, taskRepo, appRepo, msgRepo, quota, noopTx());
        ReflectionTestUtils.setField(svc, "jdbc", jdbc);

        // 1. 跨工作空间素材被拒绝（400）
        ObjectNode crossWs = Json.obj();
        crossWs.putArray("assetIds").add("as_other");
        assertThatThrownBy(() -> svc.enqueue("ws_1", "tsk_1", "附带偷来的素材", false, crossWs))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("素材不存在或不属于当前工作空间");

        // 2. 非字符串元素（队列投毒攻击）被拒绝（400）
        ObjectNode poisoned = Json.obj();
        poisoned.putArray("assetIds").addObject().put("evil", true);
        assertThatThrownBy(() -> svc.enqueue("ws_1", "tsk_1", "尝试投毒", false, poisoned))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("素材不存在或不属于当前工作空间");

        // 3. 超过 20 个素材被拒绝（400）
        ObjectNode tooMany = Json.obj();
        ArrayNode arr = tooMany.putArray("assetIds");
        for (int i = 0; i < 21; i++) arr.add("as_own");
        assertThatThrownBy(() -> svc.enqueue("ws_1", "tsk_1", "太多素材", false, tooMany))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("最多附带 20 个素材");

        // 4. 超过 12,000 字被拒绝
        assertThatThrownBy(() -> svc.enqueue("ws_1", "tsk_1", "a".repeat(12001), false, null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("12000");

        // 5. 5,000 字长内容（含生态块）+ 重复合法素材 -> 成功入队、自动去重、保留 ecosystems
        ObjectNode validOpt = Json.obj();
        validOpt.putArray("assetIds").add("as_own").add("as_own");
        validOpt.putArray("ecosystems").add("feishu_bot");
        String longContent = "补充需求".repeat(1000) + "\n【已选企业生态能力】飞书机器人";
        svc.enqueue("ws_1", "tsk_1", longContent, false, validOpt);

        JsonNode savedOpt = optCaptor.getValue();
        assertThat(savedOpt.path("assetIds").size()).isEqualTo(1);
        assertThat(savedOpt.path("assetIds").get(0).asText()).isEqualTo("as_own");
        assertThat(savedOpt.path("ecosystems").get(0).asText()).isEqualTo("feishu_bot");
    }

    @Test
    @SuppressWarnings("unchecked")
    void taskExecutorCopyAssetsAppliesWorkspaceTenantFilter(@TempDir Path tempDir) throws Exception {
        JdbcClient jdbc = mock(JdbcClient.class);
        JdbcClient.StatementSpec spec = mock(JdbcClient.StatementSpec.class);
        JdbcClient.MappedQuerySpec<String[]> mapped = mock(JdbcClient.MappedQuerySpec.class);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);

        when(jdbc.sql(sqlCaptor.capture())).thenReturn(spec);
        when(spec.params("as_victim", "ws_attacker")).thenReturn(spec);
        when(spec.query(any(RowMapper.class))).thenReturn(mapped);
        when(mapped.optional()).thenReturn(Optional.empty());

        ObjectStore store = mock(ObjectStore.class);
        TaskExecutor executor = new TaskExecutor(
                mock(TaskRepository.class), mock(TaskEvents.class), mock(TaskSignals.class), mock(TaskService.class),
                mock(AppRepository.class), mock(MessageRepository.class), mock(DraftRepository.class), mock(VersionRepository.class),
                null, mock(GitService.class), null, mock(TaskTokenService.class),
                null, null, null, store, mock(ZhiyeProperties.class), null, jdbc);

        TaskRow task = sampleTask("tsk_x", "ws_attacker", "app_a", "modify", "RUNNING", "v1", null, null, Json.obj());
        TaskContext ctx = new TaskContext(task, Instant.now().plusSeconds(60));
        ctx.workspace = tempDir;
        AppRow app = sampleApp("app_a", "ws_attacker", "v1", "template");

        ReflectionTestUtils.invokeMethod(executor, "copyAssets", ctx, app, List.of("as_victim"));
        assertThat(sqlCaptor.getValue()).contains("workspace_id = ?");
        verify(spec).params("as_victim", "ws_attacker");
        verifyNoInteractions(store);
    }

    @Test
    void ensureViteNodeModulesLinksTemplateCacheOnServiceToViteReconcile(@TempDir Path runtimeDir, @TempDir Path workspace) throws Exception {
        Path vueCacheNm = runtimeDir.resolve("vue-template-cache/node_modules");
        Path reactCacheNm = runtimeDir.resolve("template-cache/node_modules");
        Files.createDirectories(vueCacheNm.resolve("vite"));
        Files.createDirectories(reactCacheNm.resolve("vite"));

        // 模拟 service -> vite 降级后的纯前端 Vue Vite 工作区（无后端源码、无 node_modules）
        Files.writeString(workspace.resolve("package.json"),
                "{\"dependencies\":{\"vue\":\"^3.4.0\"},\"devDependencies\":{\"vite\":\"^5.0.0\",\"@vitejs/plugin-vue\":\"^5.0.0\"},\"scripts\":{\"build\":\"vite build\"}}",
                StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("index.html"), "<!doctype html><html><body><div id='app'></div></body></html>", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("vite.config.ts"), "export default {}", StandardCharsets.UTF_8);

        ZhiyeProperties props = mock(ZhiyeProperties.class);
        when(props.runtimePath()).thenReturn(runtimeDir);
        TaskEvents events = mock(TaskEvents.class);

        TaskExecutor executor = new TaskExecutor(
                mock(TaskRepository.class), events, mock(TaskSignals.class), mock(TaskService.class),
                mock(AppRepository.class), mock(MessageRepository.class), mock(DraftRepository.class), mock(VersionRepository.class),
                null, mock(GitService.class), null, mock(TaskTokenService.class),
                null, null, null, mock(ObjectStore.class), props, null, mock(JdbcClient.class));

        TaskRow task = sampleTask("tsk_r", "ws_1", "app_s", "modify", "RUNNING", "v1", null, null, Json.obj());
        TaskContext ctx = new TaskContext(task, Instant.now().plusSeconds(60));
        ctx.workspace = workspace;
        AppRow serviceApp = sampleApp("app_s", "ws_1", "v1", "service");

        ReflectionTestUtils.invokeMethod(executor, "prepareReconcileProjectKind", ctx, serviceApp);

        Path linkedNm = workspace.resolve("node_modules");
        assertThat(ctx.projectKind).isEqualTo("vite");
        assertThat(Files.isSymbolicLink(linkedNm)).isTrue();
        assertThat(Files.readSymbolicLink(linkedNm)).isEqualTo(vueCacheNm);
    }

    @Test
    @SuppressWarnings("unchecked")
    void retryPausedTaskAcceptsExtraContentAndMergesAssets() {
        TaskRepository taskRepo = mock(TaskRepository.class);
        TaskEvents events = mock(TaskEvents.class);
        TaskSignals signals = mock(TaskSignals.class);
        AppRepository appRepo = mock(AppRepository.class);
        MessageRepository msgRepo = mock(MessageRepository.class);
        QuotaService quota = mock(QuotaService.class);
        when(quota.withWorkspaceLock(anyString(), any(Supplier.class))).thenAnswer(inv -> inv.getArgument(1, Supplier.class).get());
        AppService appService = mock(AppService.class);

        ObjectNode oldInput = Json.obj().put("content", "做一个表格");
        oldInput.putArray("assetIds").add("as_old");
        TaskRow paused = sampleTask("tsk_old", "ws_1", "app_1", "modify", "FAILED", "ver_1", null, "PAUSED", oldInput);
        AppRow app = sampleApp("app_1", "ws_1", "ver_1", "template");
        TaskRepository.Checkpoint cp = new TaskRepository.Checkpoint("tsk_old", "/tmp/ws", "/tmp/ag", "/tmp/sess.jsonl", false);

        when(taskRepo.findByIdem("ws_1", null)).thenReturn(Optional.empty());
        when(taskRepo.find("ws_1", "tsk_old")).thenReturn(Optional.of(paused));
        when(taskRepo.checkpoint("tsk_old")).thenReturn(Optional.of(cp));
        when(taskRepo.activeForApp("app_1")).thenReturn(Optional.empty());
        when(appRepo.find("ws_1", "app_1")).thenReturn(Optional.of(app));
        when(appService.mergeAppAssets("ws_1", "app_1", List.of("as_new", "as_old")))
                .thenReturn(List.of("as_new", "as_old"));

        ArgumentCaptor<JsonNode> createdInput = ArgumentCaptor.forClass(JsonNode.class);
        when(taskRepo.findById(anyString())).thenAnswer(inv -> Optional.of(
                sampleTask(inv.getArgument(0), "ws_1", "app_1", "modify", "QUEUED", "ver_1", null, null, oldInput)));

        TaskService svc = new TaskService(taskRepo, events, signals, appRepo, msgRepo, quota,
                mock(TaskTokenService.class), mock(GitService.class), mock(ZhiyeProperties.class), mock(TaskQueueService.class));
        ReflectionTestUtils.setField(svc, "appService", appService);

        svc.retry("ws_1", "tsk_old", null, "顺便把导出列顺序改一下", List.of("as_new", "as_old"));

        verify(taskRepo).insert(anyString(), eq("ws_1"), eq("app_1"), eq("modify"), eq("ver_1"),
                createdInput.capture(), isNull(), eq(2), eq("tsk_old"));
        JsonNode in = createdInput.getValue();
        assertThat(in.path("resumeNote").asText()).isEqualTo("顺便把导出列顺序改一下");
        assertThat(in.path("resume").path("continueWork").asBoolean()).isTrue();
        List<String> mergedAssets = Json.M.convertValue(in.path("assetIds"), new com.fasterxml.jackson.core.type.TypeReference<>() {});
        assertThat(mergedAssets).containsExactly("as_old", "as_new");
    }

    @Test
    void afterTerminalPostCommitCancelEmitsAccurateCopyForCommittedVersion() {
        TaskRepository taskRepo = mock(TaskRepository.class);
        AppRepository appRepo = mock(AppRepository.class);
        MessageRepository msgRepo = mock(MessageRepository.class);
        TaskTokenService tokens = mock(TaskTokenService.class);

        TaskService svc = new TaskService(taskRepo, mock(TaskEvents.class), mock(TaskSignals.class), appRepo, msgRepo,
                mock(QuotaService.class), tokens, mock(GitService.class), mock(ZhiyeProperties.class), mock(TaskQueueService.class));

        // 场景 1：service modify 已 commit 保存为当前版本（ver_2 == app.currentVersionId），取消发生在后续 deployPreview
        TaskRow committedModify = sampleTask("tsk_m1", "ws_1", "app_1", "modify", "CANCELLED", "ver_1", "ver_2", null, Json.obj());
        AppRow appAtV2 = sampleApp("app_1", "ws_1", "ver_2", "service");
        when(taskRepo.findById("tsk_m1")).thenReturn(Optional.of(committedModify));
        when(appRepo.findById("app_1")).thenReturn(Optional.of(appAtV2));

        svc.afterTerminal(committedModify, "CANCELLED", null, null);
        verify(msgRepo).insert(eq("app_1"), eq("system"),
                eq("已停止后续部署，新版本代码已保存为当前版本（线上版本不受影响）。"), isNull(), eq("tsk_m1"), eq("ok"));

        // 场景 2：commit 前中断快照（ver_snap != app.currentVersionId），仍保持「未覆盖当前版本」提示
        reset(msgRepo);
        TaskRow preCommitSnap = sampleTask("tsk_m2", "ws_1", "app_1", "modify", "CANCELLED", "ver_2", "ver_snap", null, Json.obj());
        when(taskRepo.findById("tsk_m2")).thenReturn(Optional.of(preCommitSnap));
        svc.afterTerminal(preCommitSnap, "CANCELLED", null, null);
        verify(msgRepo).insert(eq("app_1"), eq("system"),
                contains("未覆盖当前版本"), isNull(), eq("tsk_m2"), eq("ok"));
    }
}
