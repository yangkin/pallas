package com.tcl.csot.zhiye.service.task;

import com.tcl.csot.zhiye.util.Threads;

import com.tcl.csot.zhiye.entity.TaskRow;
import com.tcl.csot.zhiye.repository.TaskRepository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.controller.*;
import com.tcl.csot.zhiye.entity.*;
import com.tcl.csot.zhiye.repository.*;
import com.tcl.csot.zhiye.service.app.*;
import com.tcl.csot.zhiye.util.Db;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.util.ServerPort;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.service.dev.FaultState;
import com.tcl.csot.zhiye.client.KimiClient;
import com.tcl.csot.zhiye.exception.LlmException;
import com.tcl.csot.zhiye.service.llm.TaskTokenService;
import com.tcl.csot.zhiye.service.llm.UsageService;
import com.tcl.csot.zhiye.service.llm.QuotaText;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.sandbox.RunnerException;
import com.tcl.csot.zhiye.sandbox.SandboxProvider;
import com.tcl.csot.zhiye.storage.ObjectStore;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.entity.VersionRow;
import com.tcl.csot.zhiye.service.version.VersionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * 任务编排（Java 是唯一的裁判）：准备工作区 → runner → 校验/修复循环 → 提交版本。
 * 版本只在 COMMITTING 阶段、校验通过后创建；失败和停止都不创建版本。
 */
@Component
public class TaskExecutor {
    private static final Logger log = LoggerFactory.getLogger(TaskExecutor.class);

    private final TaskRepository tasks;
    private final TaskEvents events;
    private final TaskSignals signals;
    private final TaskService taskService;
    private final AppRepository apps;
    private final MessageRepository messages;
    private final DraftRepository drafts;
    private final VersionRepository versions;
    private final VersionService versionService;
    private final GitService git;
    private final SandboxProvider sandbox;
    private final TaskTokenService tokens;
    private final KimiClient kimi;
    private final UsageService usage;
    private final FaultState faults;
    private final ObjectStore store;
    private final ZhiyeProperties props;
    private final ServerPort port;
    private final JdbcClient jdbc;
    @org.springframework.beans.factory.annotation.Autowired
    private com.tcl.csot.zhiye.service.skillhub.SkillRefs skillRefs;
    @org.springframework.beans.factory.annotation.Autowired
    private com.tcl.csot.zhiye.service.source.DataSourceService dataSources;
    @org.springframework.beans.factory.annotation.Autowired
    private com.tcl.csot.zhiye.service.chat.AskAttachments attachments;
    @org.springframework.beans.factory.annotation.Autowired
    private com.tcl.csot.zhiye.service.llm.LlmRouter router;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.common.RuntimeMetricsService metrics;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.ops.PlatformLogService platformLogs;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.ops.ClusterSandboxService clusterSandbox;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.runtime.MonolithServiceManager monolithService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.workspace.WorkspaceMemoryService memories;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.mcp.McpRegistryService mcpRegistry;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private CheckpointService checkpoints;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.runtime.LiveWorkspaceService liveWorkspace;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.connector.EnterpriseConnectorService enterpriseConnectors;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.cloud.AppStorageService appStorage;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TaskQueueService taskQueue;

    public TaskExecutor(TaskRepository tasks, TaskEvents events, TaskSignals signals, TaskService taskService,
                        AppRepository apps, MessageRepository messages, DraftRepository drafts, VersionRepository versions,
                        VersionService versionService, GitService git, SandboxProvider sandbox, TaskTokenService tokens,
                        KimiClient kimi, UsageService usage, FaultState faults, ObjectStore store, ZhiyeProperties props,
                        ServerPort port, JdbcClient jdbc) {
        this.tasks = tasks;
        this.events = events;
        this.signals = signals;
        this.taskService = taskService;
        this.apps = apps;
        this.messages = messages;
        this.drafts = drafts;
        this.versions = versions;
        this.versionService = versionService;
        this.git = git;
        this.sandbox = sandbox;
        this.tokens = tokens;
        this.kimi = kimi;
        this.usage = usage;
        this.faults = faults;
        this.store = store;
        this.props = props;
        this.port = port;
        this.jdbc = jdbc;
    }

    private record PendingSteer(String steerId, String text) {}
    /** 本实例已下发给 runner、尚未收到 runner `steer_applied` 回执的补充要求（进入校验/保存或终态时统一降级为 steer_deferred）。 */
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentLinkedDeque<PendingSteer>> pendingSteers =
            new java.util.concurrent.ConcurrentHashMap<>();

    // ================= 入口 =================
    public void execute(TaskRow task) {
        TaskContext ctx = new TaskContext(task, Instant.now().plus(Duration.ofMinutes(props.task().maxDurationMinutes())));
        signals.onCancel(task.id(), () -> requestCancel(ctx));
        signals.onSteer(task.id(), (text, steerId) -> steer(ctx, text, steerId));
        signals.onConfirm(task.id(), (id, accept, text) -> answerConfirm(ctx, id, accept, text));
        MDCish.set(task.id());
        try {
            events.status(task.id(), "PREPARING", "正在准备工作区", 5);
            if ("CANCELLING".equals(tasks.status(task.id()))) ctx.cancelRequested = true;
            ctx.checkCancelled();
            switch (task.type()) {
                case "plan" -> runPlan(ctx);
                case "generate", "modify" -> runAgent(ctx);
                case "visual_save" -> runVisualSave(ctx);
                case "code_save" -> runCodeSave(ctx);
                case "import" -> runImport(ctx);
                case "clone" -> runClone(ctx);
                default -> throw new TaskContext.Fail("INTERNAL", "未知的任务类型");
            }
        } catch (TaskContext.Cancelled c) {
            onCancelled(ctx);
        } catch (TaskContext.Fail f) {
            if (isCancelPending(ctx)) onCancelled(ctx);
            else onFailed(ctx, f.code, f.getMessage());
        } catch (Throwable e) {
            if (isCancelPending(ctx)) onCancelled(ctx);
            else {
                log.error("任务 {} 执行出错", task.id(), e);
                onFailed(ctx, "INTERNAL", "执行出错：" + Objects.toString(e.getMessage(), e.getClass().getSimpleName()));
            }
        } finally {
            flushText(ctx, true);
            endThinking(ctx, null);
            if (ctx.runner != null) ctx.runner.close();
            if (clusterSandbox != null && ctx.sandboxId != null) {
                clusterSandbox.markClosed(ctx.sandboxId, task, ctx.cancelRequested ? "cancelled" : "task_finished");
            }
            tokens.revoke(task.id());
            pendingSteers.remove(task.id());
            signals.remove(task.id());
            try { Files.deleteIfExists(props.runtimePath().resolve("draft-previews").resolve(task.id() + ".meta")); } catch (Exception ignored) {}
            if (ctx.cleanupOnExit) cleanup(ctx);
            MDCish.clear();
        }
    }

    /** 对话中途补充：只在 agent 正在执行 prompt 时转给 runner；正在等「继续」或「方案确认」时拦截只读提问与未决回复，避免误提交确认卡 */
    private boolean steer(TaskContext ctx, String text, String steerId) {
        String waiting = ctx.pendingConfirmId;
        if (waiting != null && ("continue".equals(ctx.pendingConfirmKind) || "choice".equals(ctx.pendingConfirmKind))) {
            if (com.tcl.csot.zhiye.service.chat.AskService.isReadOnlyAnalysisQuestion(text)
                    || com.tcl.csot.zhiye.service.chat.AskService.isStopReasonQuery(text)
                    || com.tcl.csot.zhiye.service.chat.AskService.isHesitationOrOptionQuestion(text)
                    || com.tcl.csot.zhiye.service.chat.AskService.isShortNonChoiceReply(text)) {
                throw new IllegalStateException("当前任务正在等待确认，只读提问或未明确选择不会自动提交确认结果");
            }
            boolean answered = answerConfirm(ctx, waiting, true, text);
            if (answered) {
                emitSteerApplied(ctx.id(), steerId, text, "confirm_answered");
            }
            return answered;
        }
        var r = ctx.runner;
        if (r == null || !r.alive() || ctx.cancelRequested || !"prompt".equals(ctx.currentCommand)) return false;
        String sid = steerId == null ? "" : steerId.trim();
        pendingSteers.computeIfAbsent(ctx.id(), k -> new java.util.concurrent.ConcurrentLinkedDeque<>())
                .addLast(new PendingSteer(sid, text));
        ObjectNode cmd = Json.obj().put("text", text);
        if (!sid.isEmpty()) cmd.put("steerId", sid);
        r.sendAsync("steer", cmd);
        return true;
    }

    /** 记录 runner 回报的真实 steer_applied 回执，移除待确认记录并推送 SSE 事件。 */
    public void emitSteerApplied(String taskId, String steerId, String text, String status) {
        String resolvedId = steerId == null ? "" : steerId.trim();
        String safeText = text == null ? "" : text;
        var q = pendingSteers.get(taskId);
        if (q != null) {
            PendingSteer matched = null;
            if (!resolvedId.isEmpty()) {
                for (PendingSteer ps : q) {
                    if (resolvedId.equals(ps.steerId())) { matched = ps; break; }
                }
            }
            if (matched == null && !safeText.isEmpty()) {
                for (PendingSteer ps : q) {
                    if (safeText.equals(ps.text())) { matched = ps; break; }
                }
            }
            if (matched != null) {
                q.remove(matched);
                if (resolvedId.isEmpty() && matched.steerId() != null) resolvedId = matched.steerId();
            }
        }
        ObjectNode p = Json.obj()
                .put("text", safeText)
                .put("status", status == null || status.isBlank() ? "applied" : status)
                .put("deliveryStatus", TaskSignals.STEER_APPLIED_CURRENT_TURN)
                .put("deliveryLabel", TaskSignals.steerDeliveryLabel(TaskSignals.STEER_APPLIED_CURRENT_TURN));
        if (!resolvedId.isEmpty()) p.put("steerId", resolvedId);
        events.emit(taskId, "steer_applied", p);
    }

    /** 当任务进入 VERIFYING/COMMITTING 或结束时，把尚未收到 runner 消费回执的补充要求真实写入 task_message_queue；仅在持久化成功拿到 queuedId 时才发 queued_next_round，否则如实发 not_applied。 */
    public void deferUnappliedSteers(String taskId, String note) {
        deferUnappliedSteers(taskId, note, true);
    }

    public void deferUnappliedSteers(String taskId, String note, boolean allowQueue) {
        var q = pendingSteers.remove(taskId);
        if (q == null || q.isEmpty()) return;
        TaskRow task = tasks.findById(taskId).orElse(null);
        for (PendingSteer ps; (ps = q.pollFirst()) != null; ) {
            emitDeferredOrNotApplied(taskId, task, ps.steerId(), ps.text(), note, allowQueue);
        }
    }

    private void emitDeferredOrNotApplied(String taskId, TaskRow task, String steerId, String text, String note, boolean allowQueue) {
        String safeText = text == null ? "" : text;
        String queuedId = null;
        if (allowQueue && taskQueue != null && task != null && !safeText.isBlank()
                && task.active() && !"CANCELLING".equals(task.status())) {
            try {
                Map<String, Object> queuedRow = taskQueue.enqueue(task.workspaceId(), task.id(), safeText, false, null);
                if (queuedRow != null && queuedRow.get("id") != null && !String.valueOf(queuedRow.get("id")).isBlank()) {
                    queuedId = String.valueOf(queuedRow.get("id"));
                }
            } catch (Exception ex) {
                log.info("任务 {} 的未采纳 steer 写入下一轮队列失败：{}", taskId, ex.getMessage());
            }
        }
        Map<String, Object> notice = new LinkedHashMap<>();
        if (steerId != null && !steerId.isBlank()) notice.put("steerId", steerId);
        notice.put("text", safeText);
        if (queuedId != null) {
            notice.put("queuedId", queuedId);
            notice.put("queued", true);
            notice.put("deliveryStatus", TaskSignals.STEER_QUEUED_NEXT_ROUND);
            notice.put("deliveryLabel", TaskSignals.steerDeliveryLabel(TaskSignals.STEER_QUEUED_NEXT_ROUND));
            notice.put("expired", true);
            notice.put("note", note != null && !note.isBlank() ? note : "该补充要求未能在当前编写轮次采用，已加入下一轮队列。");
        } else {
            notice.put("queued", false);
            notice.put("deliveryStatus", TaskSignals.STEER_NOT_APPLIED);
            notice.put("deliveryLabel", TaskSignals.steerDeliveryLabel(TaskSignals.STEER_NOT_APPLIED));
            notice.put("expired", true);
            notice.put("note", "任务已结束或无法加入下一轮队列，该补充要求本轮未采用。");
        }
        events.emit(taskId, "steer_deferred", notice);
    }

    static final List<String> CLOUD_CONFIRM_ITEMS = List.of(
            "独立 PostgreSQL 表空间与行级数据权限",
            "员工登录鉴权、整站门禁与 Deno 云函数",
            "预览与发布页自动注入 SDK（文件存储可按需单独开关）");
    static final List<String> STORAGE_CONFIRM_ITEMS = List.of("对象存储（图片、文档、附件）", "按应用隔离，不创建云数据库", "预览和发布页面自动注入文件存储 SDK");

    /** runner 的 request_confirm：cloud 已启用就直接放行；cloud/choice 发确认卡等用户选 */
    private void onConfirmEvent(TaskContext ctx, JsonNode ev) {
        String id = ev.path("id").asText(), kind = ev.path("kind").asText(), state = ev.path("state").asText();
        ObjectNode p = Json.obj().put("id", id).put("kind", kind).put("state", state).put("reason", ev.path("reason").asText(""));
        if (ev.has("title")) p.put("title", ev.path("title").asText(""));
        if (!"pending".equals(state)) {
            if (id.equals(ctx.pendingConfirmId)) { ctx.pendingConfirmId = null; ctx.pendingConfirmKind = null; }
            events.emit(ctx.id(), "confirm", p);
            return;
        }
        var r = ctx.runner;
        if (r == null) return;
        if ("choice".equals(kind)) {
            ctx.pendingConfirmId = id;
            ctx.pendingConfirmKind = kind;
            if (!p.has("title") || p.path("title").asText("").isBlank()) p.put("title", "需要你确认一个方案细节");
            if (ev.has("options") && ev.get("options").isArray()) p.set("options", ev.get("options"));
            events.emit(ctx.id(), "confirm", p);
            return;
        }
        if (!"cloud".equals(kind) && !"storage".equals(kind)) { r.sendAsync("confirm", Json.obj().put("confirmId", id).put("accept", false)); return; }
        if ("cloud".equals(kind) && cloud != null && cloud.isOn(ctx.task.appId())) {
            r.sendAsync("confirm", Json.obj().put("confirmId", id).put("accept", true).put("note", "这个应用之前已经启用了云服务。"));
            return;
        }
        if ("storage".equals(kind) && appStorage != null && appStorage.isOn(ctx.task.appId())) {
            r.sendAsync("confirm", Json.obj().put("confirmId", id).put("accept", true).put("note", "这个应用之前已经启用了独立文件存储。"));
            return;
        }
        ctx.pendingConfirmId = id;
        ctx.pendingConfirmKind = kind;
        p.put("title", "storage".equals(kind) ? "是否要开通独立文件存储？" : "是否要启用 Pallas 云服务？");
        com.fasterxml.jackson.databind.node.ArrayNode items = p.putArray("items");
        List<String> labels = "storage".equals(kind) ? STORAGE_CONFIRM_ITEMS : CLOUD_CONFIRM_ITEMS;
        labels.forEach(items::add);
        events.emit(ctx.id(), "confirm", p);
    }

    /** 用户在确认卡上的选择：cloud 先启用云服务；choice 透传用户选项；continue 唤醒等待中的执行线程 */
    private boolean answerConfirm(TaskContext ctx, String id, boolean accept, String text) {
        if ("continue".equals(ctx.pendingConfirmKind)) {
            synchronized (ctx) {
                var wait = ctx.continueWait;
                if (wait == null || ctx.cancelRequested || id == null || !id.equals(ctx.pendingConfirmId)) return false;
                ctx.pendingConfirmId = null;
                return wait.complete(accept ? java.util.Optional.ofNullable(text) : null);
            }
        }
        var r = ctx.runner;
        if (r == null || ctx.cancelRequested || id == null || !id.equals(ctx.pendingConfirmId)) return false;
        String kind;
        synchronized (ctx) {
            if (!id.equals(ctx.pendingConfirmId)) return false;
            kind = ctx.pendingConfirmKind;
            ctx.pendingConfirmId = null;
        }
        String note = "";
        if ("choice".equals(kind)) {
            note = text == null ? "" : text.trim();
        } else if (accept && "cloud".equals(kind)) {
            AppRow app = apps.findById(ctx.task.appId()).orElseThrow();
            Map<String, Object> on = cloud.enable(app.workspaceId(), app.id());
            StringBuilder names = new StringBuilder();
            if (on.get("tables") instanceof List<?> ts) for (Object t : ts)
                if (t instanceof Map<?, ?> m) { if (names.length() > 0) names.append("、"); names.append(m.get("name")); }
            note = "当前已有的表：" + names + "。在 cloud/schema.sql 里声明这个应用需要的表，任务成功后平台会自动建表。";
        } else if (accept && "storage".equals(kind)) {
            AppRow app = apps.findById(ctx.task.appId()).orElseThrow();
            appStorage.enable(app.workspaceId(), app.id());
            note = "独立文件存储已启用，没有创建云数据库。页面可使用 zhiye.storage 上传、下载、列举和删除文件。";
        }
        r.sendAsync("confirm", Json.obj().put("confirmId", id).put("accept", accept).put("note", note));
        return true;
    }

    /** 判断任务是否已被用户请求停止（兼顾内存标记与数据库 CANCELLING 状态，避免停止时网关 401 误报为模型不可用）。 */
    boolean isCancelPending(TaskContext ctx) {
        if (ctx.cancelRequested) return true;
        String status = tasks.status(ctx.id());
        if ("CANCELLING".equals(status) || "CANCELLED".equals(status)) {
            ctx.cancelRequested = true;
            return true;
        }
        return false;
    }

    private void requestCancel(TaskContext ctx) {
        if (ctx.cancelRequested) return;
        ctx.cancelRequested = true;
        var wait = ctx.continueWait;
        if (wait != null) wait.complete(null);
        var r = ctx.runner;
        if (r == null) return;
        if ("prompt".equals(ctx.currentCommand)) {
            r.abort();
            Threads.start(() -> {
                try { Thread.sleep(3_000); } catch (InterruptedException ignored) { }
                if ("prompt".equals(ctx.currentCommand) && r.alive()) r.kill();
            });
        } else {
            r.kill();
        }
    }

    // ================= 阶段 =================
    private void phase(TaskContext ctx, String status, String label, int progress) throws TaskContext.Cancelled, TaskContext.Fail {
        ctx.checkCancelled();
        flushText(ctx, true);
        int effProg = Math.max(ctx.lastProgress, Math.max(0, Math.min(99, progress)));
        ctx.lastProgress = effProg;
        ctx.lastPhaseLabel = label;
        if (!tasks.advance(ctx.id(), status, label, effProg)) {
            String s = tasks.status(ctx.id());
            if ("CANCELLING".equals(s)) { ctx.cancelRequested = true; throw new TaskContext.Cancelled(); }
            throw new TaskContext.Fail("worker_lost", "任务状态已改变（" + s + "）");
        }
        events.status(ctx.id(), status, label, effProg);
        if ("VERIFYING".equals(status) || "COMMITTING".equals(status)) {
            deferUnappliedSteers(ctx.id(), "任务已进入校验/保存阶段，该补充要求未能在当前编写轮次采用，已加入下一轮队列。", true);
        }
    }

    /** 用户停止任务时保存「任务中断前自动保存」版本；失败只记日志，不影响停止流程。 */
    private String snapshotInterrupted(TaskContext ctx, TaskRow t) {
        try {
            AppRow app = apps.findById(t.appId()).orElse(null);
            if (app == null || ctx.workspace == null) return null;
            String title = "任务中断前自动保存";
            GitService.CommitResult c = git.commitWorkspace(app.id(), ctx.workspace, title + "\n\nPallas 任务 " + ctx.id(), ctx.id());
            String buildId = null;
            if (!app.noPreview()) {
                try {
                    Path dist = ctx.workspace.resolve(".zhiye");
                    buildId = versionService.ensureBuild(app.id(), c.tree(), dist.resolve("dist-preview"), dist.resolve("dist-publish"), app.visualEditable()).id();
                } catch (Exception ignored) {
                    // 半成品可能编译不过：只存源码快照
                }
            }
            return versionService.createInterrupted(app.id(), c.commit(), c.tree(), buildId).id();
        } catch (Exception e) {
            log.warn("任务 {} 中断前自动保存失败：{}", t.id(), e.getMessage());
            return null;
        }
    }

    private void onCancelled(TaskContext ctx) {
        TaskRow t = ctx.task;
        if (ctx.manualVersionNumber > 0) {
            String msg = "你的手动修改已保存为 V" + ctx.manualVersionNumber + "；AI 修改没有完成：已停止";
            tasks.saveCheckpoint(new TaskRepository.Checkpoint(t.id(), ctx.workspace.toString(),
                    ctx.agentDir == null ? null : ctx.agentDir.toString(), ctx.sessionFile, true));
            tasks.finish(t.id(), "CANCELLED", "已停止", currentProgress(t.id()), "AI_NOT_FINISHED", msg, null, null);
            taskService.afterTerminal(t, "CANCELLED", "AI_NOT_FINISHED", msg);
            expirePendingSteerSignals(t.id(), false);
            events.emit(t.id(), "status", Map.of("status", "CANCELLED", "phaseLabel", "已停止", "progress", currentProgress(t.id())));
            events.emit(t.id(), "finished", taskService.finishedPayload("CANCELLED", null, "AI_NOT_FINISHED", msg));
            return;
        }
        boolean keep = ctx.prepared && ("generate".equals(t.type()) || "modify".equals(t.type())) && ctx.workspace != null;
        String savedVersion = ctx.committedVersionId;
        if (keep && savedVersion == null) {
            // 中断前把工作区快照存成一个版本；构建失败也保留源码快照，不顶替当前版本
            savedVersion = snapshotInterrupted(ctx, t);
            tasks.saveCheckpoint(new TaskRepository.Checkpoint(t.id(), ctx.workspace.toString(),
                    ctx.agentDir == null ? null : ctx.agentDir.toString(), ctx.sessionFile, ctx.draftApplied));
        } else if (!keep || savedVersion != null) {
            ctx.cleanupOnExit = true;
        }
        boolean won = tasks.finish(t.id(), "CANCELLED", "已停止", currentProgress(t.id()), null, null, savedVersion, null);
        if (!won) return;
        taskService.afterTerminal(t, "CANCELLED", null, null);
        recordTaskMetric(t, "CANCELLED", null);
        expirePendingSteerSignals(t.id(), false);
        events.emit(t.id(), "status", Map.of("status", "CANCELLED", "phaseLabel", "已停止", "progress", currentProgress(t.id())));
        events.emit(t.id(), "finished", taskService.finishedPayload("CANCELLED", savedVersion, null, null));
    }

    private void onFailed(TaskContext ctx, String code, String message) {
        if (isCancelPending(ctx)) {
            onCancelled(ctx);
            return;
        }
        TaskRow t = ctx.task;
        if (ctx.manualVersionNumber > 0 && !message.startsWith("你的手动修改"))
            message = "你的手动修改已保存为 V" + ctx.manualVersionNumber + "；AI 修改没有完成：" + message;
        String committedVerId = ctx.committedVersionId;
        boolean keep = committedVerId == null && ctx.prepared && ctx.sessionFile != null && ("generate".equals(t.type()) || "modify".equals(t.type()));
        if (keep) {
            tasks.saveCheckpoint(new TaskRepository.Checkpoint(t.id(), ctx.workspace.toString(),
                    ctx.agentDir == null ? null : ctx.agentDir.toString(), ctx.sessionFile, ctx.draftApplied));
        } else ctx.cleanupOnExit = true;
        // 先原子落终态，再执行 afterTerminal（以便排队消息 drainNext 能看到 current.terminal() == true 并可靠派发）
        boolean won = tasks.finish(t.id(), "FAILED", "失败", currentProgress(t.id()), code, message, committedVerId, null);
        if (!won) return;
        taskService.afterTerminal(t, "FAILED", code, message);
        recordTaskMetric(t, "FAILED", code);
        expirePendingSteerSignals(t.id(), false);
        events.emit(t.id(), "status", Map.of("status", "FAILED", "phaseLabel", "失败", "progress", currentProgress(t.id())));
        events.emit(t.id(), "finished", taskService.finishedPayload("FAILED", committedVerId, code, message));
    }

    private void succeed(TaskContext ctx, String versionId, JsonNode result) {
        // 先于终态将尚未消费的补充要求真实写入 task_message_queue，便于随后 afterTerminal 自动出队续跑
        expirePendingSteerSignals(ctx.id(), true);
        boolean won = tasks.finish(ctx.id(), "SUCCEEDED", "已完成", 100, null, null, versionId, result);
        if (!won) {
            ctx.cleanupOnExit = true;
            return;
        }
        taskService.afterTerminal(ctx.task, "SUCCEEDED", null, null);
        recordTaskMetric(ctx.task, "SUCCEEDED", null);
        events.emit(ctx.id(), "status", Map.of("status", "SUCCEEDED", "phaseLabel", "已完成", "progress", 100));
        events.emit(ctx.id(), "finished", taskService.finishedPayload("SUCCEEDED", versionId, null, null));
        ctx.cleanupOnExit = true;
    }

    /** 任务结束时安全过期尚未收到模型消费回执的本地/跨实例 steer 信号：allowQueue=true 且持久化入队成功才发 queued_next_round，否则诚实发 not_applied。 */
    private void expirePendingSteerSignals(String taskId, boolean allowQueue) {
        try {
            deferUnappliedSteers(taskId, "任务已先结束，该补充要求未能在当前轮次采用，已加入下一轮队列。", allowQueue);
            record ExpiredSteer(String steerId, String text) {}
            List<ExpiredSteer> expiredRows = jdbc.sql("""
                    update task_signal set consumed_at = now()
                     where task_id = ? and kind = 'steer' and consumed_at is null
                     returning payload->>'steerId' as steer_id, payload->>'text' as text
                    """).param(taskId).query((rs, i) -> new ExpiredSteer(rs.getString("steer_id"), rs.getString("text"))).list();
            if (!expiredRows.isEmpty()) {
                TaskRow task = tasks.findById(taskId).orElse(null);
                for (ExpiredSteer row : expiredRows) {
                    emitDeferredOrNotApplied(taskId, task, row.steerId(), row.text(),
                            "任务已先结束，该补充要求未能在当前轮注入，已加入下一轮队列。", allowQueue);
                }
            }
        } catch (Exception ignored) {
            // 清理过期信号失败不能阻断终态事件发送
        }
    }

    private void recordTaskMetric(TaskRow t, String status, String code) {
        if (metrics == null || t == null) return;
        Instant ref = t.startedAt() != null ? t.startedAt() : t.createdAt();
        long ms = ref == null ? 0L : Math.max(0L, Duration.between(ref, Instant.now()).toMillis());
        metrics.recordTask(t.type(), status, code, ms);
    }

    private int currentProgress(String id) { return tasks.findById(id).map(TaskRow::progress).orElse(0); }

    private void cleanup(TaskContext ctx) {
        if (!ctx.ownsDirs) return;
        try {
            GitService.deleteRecursively(ctx.workspace);
            GitService.deleteRecursively(ctx.agentDir);
        } catch (Exception e) {
            log.warn("清理工作区失败：{}", e.getMessage());
        }
    }

    // ================= plan =================
    private void runPlan(TaskContext ctx) throws Exception {
        AppRow app = apps.findById(ctx.task.appId()).orElseThrow(() -> new TaskContext.Fail("NOT_FOUND", "应用不存在"));
        phase(ctx, "RUNNING", "正在生成创造计划", 30);
        String system = app.isService() ? """
                你是「Pallas」的全栈与后端服务规划助手。根据用户的需求写一份清晰的实现计划：若用户需要页面，则在全栈架构下规划前端页面与后端 API；若用户只需要无页面的纯后端 Python（FastAPI/Flask/http.server）或 Node.js（Express/Fastify/node:http）REST API / Webhook / 数据接口服务，则直接规划纯后端 API 服务（无需强行编写前端页面，根路径 / 返回服务状态或接口说明 JSON）。
                只输出一个 JSON 对象，不要输出其他文字：
                {"name": "简洁的中文应用名，不超过 16 字", "shape": "service", "scale": "normal", "planDoc": "Markdown 格式的创造计划"}
                planDoc 结构：# 应用名称 / ## 应用目标 / ## 界面与交互（纯后端无页面服务写「无页面纯后端 API 服务」） / ## 后端 REST API 契约（列出每条 GET/POST/PATCH/DELETE 路径、入参、出参及校验规则，含 GET /api/health）/ ## 数据持久化方案（DATA_DIR 文件存储或 PG 表结构）/ ## 验收标准。
                要求：后端绑定 0.0.0.0:${PORT:-8080}，遵守单应用 1C 1G 约束，不引入 Redis/Kafka/微服务。总字数 400～1000 字。
                """ : app.isSkill() ? """
                你是「Pallas」的技能规划助手。根据用户的需求写一份简洁的中文创造计划，用来指导编码 agent 编写一个符合 SkillHub 规范的 skill 包（只有文件，不是网页）。
                只输出一个 JSON 对象，不要输出其他文字：
                {"name": "技能名：4～12 个字的名词短语，直接点明做什么（如「马云口吻问答」「储位告警查询」「周报生成」）。必须是名称而不是一句话：不要用「以…视角」「帮助…」「用于…」「面向…」开头，不要用顿号罗列多个场景，不要用「技能/助手」凑长度；需要归属时写「业务域 - 用途」，总长不超过 16 字", "planDoc": "Markdown 格式的创造计划"}
                planDoc 结构：# 技能名称（与 name 一致） / ## 技能目标（功能与适用场景，对应 description ≤120 字）/ ## 文件结构（根目录 SKILL.md ≤500 行、references/、scripts/ 下的每个文件及用途）/ ## 使用流程（输入、步骤、输出格式）/ ## 依赖与权限（运行环境 compatibility、依赖的系统权限或其它技能）/ ## 验收标准（含 SkillHub 命名、无敏感信息、无临时文件）。
                总字数 200～500 字。不要描述页面、界面或交互。
                """ : """
                你是「Pallas」的产品规划助手。先判断这个需求**应该做成什么形态**，再写一份简洁的中文创造计划。
                形态只能是下面五种之一，自己按需求判断，不要被用户选的类型限制：
                - "web"：需要界面和交互的网页应用（Vite + React + Tailwind），网页应用默认选这个；
                - "vue"：用户**明确要求用 Vue** 开发的网页应用（Vite + Vue 3 + Tailwind）；用户没提 Vue 时不要选；
                - "service"：需要真实后端（Java/Spring Boot、Python、Node.js 等）的前后端全栈应用；只有前端页面的不要选它；
                - "static"：纯静态 HTML 页面（用户明确要求写单个/纯 HTML 页面、静态网页、展示页，或把 Word/汇报文档做成直接打开的 HTML 页面），直接交付 index.html + styles.css + app.js，零构建、无后端服务托管；
                - "script"：无页面的 Python 3 或 Node.js (JS/MJS) 命令行程序 / 数据处理脚本 / 自动化任务，支持工作台直接在线运行并交付可运行代码，没有网页页面；
                - "doc"：用户明确要**网页形式**的文档站（带目录、搜索的在线文档网站）；只是要一份文档时不会走到这里（会话里直接写成文件）。
                只输出一个 JSON 对象，不要输出其他文字：
                {"name": "名称（2～12 个字）", "shape": "web|vue|service|static|script|doc", "reason": "一句话说明为什么选这个形态", "scale": "normal|phased", "planDoc": "Markdown 格式的创造计划"}
                技术栈约束（计划必须与实际可交付的模板一致，不得承诺平台没有的组合）：
                - web 固定 Vite + React + TypeScript + Tailwind（预装 lucide-react、recharts、echarts、papaparse）；
                - vue 固定 Vite + Vue 3 + TypeScript + Tailwind（预装 lucide-vue、echarts、papaparse；**没有** Ant Design Vue / Element Plus 等组件库，不要承诺）；
                - service 默认 React 前端 + Java 17 Spring Boot 3.5 后端离线骨架；只有当用户**明确要求 Vue** 时才写 Vue 3 + Java Spring Boot（vue-springboot 骨架）。
                如果用户要求的组合不在上述范围（如 Vue + 非 Spring 后端、Angular、Next.js、Ant Design Vue），在计划的「本期不实现」里写清并给出最接近的替代方案，不要写成默认承诺。
                planDoc 结构（按顺序）：
                # 名称
                ## 目标（2～3 句，写清给谁用、解决什么）
                ## 内容与功能（列表；web/vue/static 写页面与交互，doc 写 docs/ 章节结构，script 写入口脚本、参数、输入输出与退出码）
                ## 业务规则（如有，用表格：规则 / 说明；没有就写「无」）
                ## 异常与边界情况（列表：空数据、超长输入、重复、失败重试等；至少 2 条）
                ## 验收标准（列表，每条都能直接勾验）
                ## 本期不实现（列表，明确砍掉的范围；没有就写「无」）
                计划要能被评审直接看懂；总字数 400～900 字，能写成表格的用表格。不要在计划里写代码或 diff。
                """ + com.tcl.csot.zhiye.constants.Capabilities.PLAN;
        // 创建时点选的技能：计划阶段就要遵循技能里的规范，否则计划和后续生成会打架
        List<String> planSkillIds = jdbc.sql("select skill_app_ids from app where id = ?").param(app.id())
                .query(String.class).optional()
                .map(js -> Json.read(js, new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}))
                .orElse(List.of());
        String skillText = planSkillIds.isEmpty() ? "" : skillRefs.planContext(app.workspaceId(), planSkillIds);
        String user = "用户选的类型（只是参考，不要被它限制）：" + app.type() + "\n类型指引：" + Catalog.typeHint(app.type())
                + "\n生成模式：" + app.mode() + "\n用户需求：\n" + app.prompt()
                + (skillText.isBlank() ? "" : "\n\n## 参考技能（计划必须遵循其中的规范、格式与流程）\n" + skillText)
                + dataSources.summary(app.id())
                + (memories == null ? "" : memories.promptSection(app.workspaceId()));
        // 会话里附的截图、需求文档也要给计划看：只给文字时模型会写「未提供截图」，计划只能靠复述猜
        List<com.tcl.csot.zhiye.service.chat.AskAttachments.Attached> planAssets = planAttachments(app);
        if (!planAssets.isEmpty()) user += "\n\n用户附上了下面的素材（截图请按图里的界面理解需求，计划里不要再写「未提供截图」）：";
        String content;
        try {
            content = kimi.chat(ctx.id(), system, com.tcl.csot.zhiye.service.chat.AskService.userMessage(user, planAssets), 16000);
        } catch (LlmException e) {
            ctx.checkCancelled();
            if (platformLogs != null) {
                platformLogs.error("llm_gateway", "PLAN_LLM_FAILED", app.workspaceId(), null, app.id(), ctx.id(),
                        null, null, "需求规划调用模型失败：" + e.code() + " · " + e.getMessage(),
                        com.tcl.csot.zhiye.service.ops.PlatformLogService.stackTrace(e),
                        Map.of("code", e.code()));
            }
            // 与生成阶段一致：供应商配额 / 任务预算要分开，否则用户会被提示「简化需求」
            throw modelFailure(ctx, e.code(), e.getMessage());
        }
        ctx.checkCancelled();
        JsonNode j = KimiClient.extractJson(content);
        String name = j == null ? null : Json.text(j, "name");
        String doc = j == null ? null : Json.text(j, "planDoc");
        if (doc == null || doc.isBlank()) doc = content.trim();
        if (name != null) {
            name = name.trim().replaceAll("[\\r\\n]", "");
            if (name.isEmpty()) name = null;
            else if (name.length() > 40) name = name.substring(0, 40);
        }
        // 形态由模型决定：web/doc 用 React 模板，vue 用 Vue 模板，static 用静态模板，script 用脚本模板，service 用全栈模板
        String shape = j == null ? null : Json.text(j, "shape");
        String kind = kindForShape(shape);
        // 用户显式选择了「全栈应用」时，不降级回纯前端模板；反之非全栈应用绝不擅自升格成带 Node/服务托管的 service
        if (app.isService() && !"service".equals(kind)) kind = null;
        if (!app.isService() && "service".equals(kind)) kind = "template";
        // 只在还没有任何版本时换模板（换模板会覆盖仓库的初始提交）
        if (kind != null && app.currentVersionId() != null) kind = null;
        if (kind != null && !kind.equals(app.projectKind())) {
            try {
                git.initFromTemplate(app.id(), templateFor(kind));
                apps.update(app.id(), "project_kind", kind);
                events.emit(ctx.id(), "stage", Map.of("label", "按「" + shapeLabel(kind) + "」准备项目结构"));
            } catch (Exception e) {
                throw new TaskContext.Fail("TEMPLATE_ERROR", "初始化「" + shapeLabel(kind) + "」项目结构失败：" + e.getMessage());
            }
        }
        // 超过单次规模：计划只写第一期，过程里提示一句，计划卡上也会显示分期说明
        boolean phased = (j != null && "phased".equalsIgnoreCase(Json.text(j, "scale"))) || doc.contains("## 分期计划");
        if (phased) events.emit(ctx.id(), "stage", Map.of("label", "需求比较大，先做第一期，其余排进分期计划"));
        events.emit(ctx.id(), "agent_text", Map.of("delta", doc));
        apps.setPlan(app.id(), name, doc, "plan");
        succeed(ctx, null, Json.obj().put("name", name).put("shape", kind == null ? app.projectKind() : kind).put("phased", phased));
    }

    /** 计划里给的形态 → 内部构建方式（projectKind） */
    static String kindForShape(String shape) {
        if (shape == null) return null;
        return switch (shape.trim().toLowerCase()) {
            case "web", "doc" -> "template";
            case "vue" -> "vue";
            case "static" -> "static";
            case "script" -> "script";
            case "skill" -> "skill";
            case "service", "fullstack" -> "service";
            default -> null;
        };
    }

    static String templateFor(String kind) {
        return switch (kind) {
            case "skill" -> "skill-template";
            case "script" -> "script-template";
            case "static" -> "static-template";
            case "vue" -> "vue-template";
            case "service" -> "fullstack-template";
            default -> "app-template";
        };
    }

    static String shapeLabel(String kind) {
        return switch (kind) {
            case "script" -> "命令行脚本";
            case "service" -> "前后端全栈应用";
            case "static" -> "静态页面";
            case "skill" -> "技能包";
            case "vue" -> "网页应用（Vue）";
            default -> "网页应用";
        };
    }

    // ================= generate / modify =================
    private void runAgent(TaskContext ctx) throws Exception {
        TaskRow t = ctx.task;
        AppRow app = apps.findById(t.appId()).orElseThrow(() -> new TaskContext.Fail("NOT_FOUND", "应用不存在"));
        JsonNode input = t.input();
        JsonNode resume = input.get("resume");
        boolean resumed = resume != null && Files.isDirectory(Path.of(resume.path("workspaceDir").asText("/nonexistent")));
        boolean retry = resumed && resume.path("retry").asBoolean(false);
        if (resumed) {
            ctx.workspace = Path.of(resume.path("workspaceDir").asText());
            ctx.agentDir = Path.of(resume.path("agentDir").asText(props.runtimePath().resolve("agents/" + t.id()).toString()));
            ctx.sessionFile = resume.path("sessionFile").isTextual() ? resume.path("sessionFile").asText() : null;
            ctx.draftApplied = resume.path("draftApplied").asBoolean(false);
        } else {
            prepareWorkspace(ctx, app, baseCommit(app, t.baseVersionId()));
        }
        ctx.projectKind = app.projectKind();
        if (!app.noPreview() && !app.isService() && ctx.workspace != null) {
            ctx.draftToken = UUID.randomUUID().toString().replace("-", "");
            signals.registerDraftPreview(ctx.id(), ctx.draftToken, app.projectKind(), ctx.workspace);
            try {
                Path metaDir = props.runtimePath().resolve("draft-previews");
                Files.createDirectories(metaDir);
                Files.writeString(metaDir.resolve(ctx.id() + ".meta"),
                        ctx.draftToken + "\n" + app.projectKind() + "\n" + ctx.workspace.toAbsolutePath() + "\n",
                        java.nio.charset.StandardCharsets.UTF_8);
            } catch (Exception ignored) {}
        }
        // 之前的任务已经保存过手动修改（重试 / 继续）：不再写回草稿
        if (input.has("manualVersionId")) { ctx.draftApplied = true; ctx.manualVersionNumber = input.path("manualVersionNumber").asInt(0); }
        List<String> msgAssets = Json.M.convertValue(input.path("assetIds").isArray() ? input.get("assetIds") : Json.M.createArrayNode(),
                new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
        if ("generate".equals(t.type())) {
            if (!resumed) copyAssets(ctx, app, app.assetIds());
            else if (!msgAssets.isEmpty()) copyAssets(ctx, app, msgAssets);
        }
        boolean continuing = input.hasNonNull("continueContent");
        if ("modify".equals(t.type()) && (!resumed || continuing || !msgAssets.isEmpty())) copyAssets(ctx, app, msgAssets);
        // 引用的技能：生成用创建时选的；对话修改将应用已挂载技能与本轮消息选的技能合并去重，防止丢弃应用级技能
        List<String> appSkillIds = jdbc.sql("select skill_app_ids from app where id = ?").param(app.id()).query(String.class).optional()
                .map(js -> Json.read(js, new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {})).orElse(List.of());
        List<String> skillIds;
        if ("modify".equals(t.type())) {
            List<String> msgSkillIds = Json.M.convertValue(input.path("skillAppIds").isArray() ? input.get("skillAppIds") : Json.M.createArrayNode(),
                    new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
            LinkedHashSet<String> mergedSkills = new LinkedHashSet<>();
            if (appSkillIds != null) mergedSkills.addAll(appSkillIds);
            if (msgSkillIds != null) mergedSkills.addAll(msgSkillIds);
            skillIds = List.copyOf(mergedSkills);
        } else {
            skillIds = appSkillIds;
        }
        List<com.tcl.csot.zhiye.service.skillhub.SkillRefs.Placed> skills = skillIds.isEmpty() ? List.of() : skillRefs.place(ctx.agentDir, skillIds);
        if (app.isService() && monolithService != null) {
            try {
                ObjectNode snap = monolithService.inspectSnapshotForAgent(app);
                if (snap != null) {
                    Files.writeString(ctx.agentDir.resolve("runtime-inspect.json"), Json.write(snap), java.nio.charset.StandardCharsets.UTF_8);
                }
            } catch (Exception e) {
                log.warn("写入全栈运行态快照失败 app={}：{}", app.id(), e.getMessage());
            }
        }
        // Harness V2：写入企业 MCP 清单（脱敏、按当前工作空间隔离）+ 企业连接器清单 + 绑定数据源探测快照，供智能体调用
        if (mcpRegistry != null) {
            mcpRegistry.writeCatalogForAgent(ctx.agentDir, app.workspaceId());
        }
        if (enterpriseConnectors != null && !app.isSkill()) {
            enterpriseConnectors.writeConnectorsCatalogForAgent(ctx.agentDir, app.workspaceId());
        }
        boolean modify = "modify".equals(t.type());
        String modifyProbeText = modify
                ? (input.path("content").asText("") + "\n" + input.path("rawUserContent").asText("")).trim()
                : "";
        if (!app.isSkill()) {
            writeSourcesInspectSnapshot(ctx.agentDir, app.id(), modify, modifyProbeText);
        }
        // 任务开始前自动打一份前置检查点（便于时间旅行一键回退到改动前状态）
        if (checkpoints != null && !resumed && app.currentVersionId() != null) {
            final AppRow preTaskApp = app;
            versions.find(preTaskApp.currentVersionId()).ifPresent(prev -> checkpoints.record(
                    preTaskApp.id(), preTaskApp.workspaceId(), t.id(), prev.id(), "pre_task",
                    "任务前自动快照（V" + prev.number() + "）", prev.gitCommit(), prev.gitTree(),
                    checkpoints.readSchemaSqlFromCommit(preTaskApp.id(), prev.gitCommit()), null));
        }
        startRunner(ctx, false);
        JsonNode elementContext = input.get("elementContext");
        JsonNode patches = input.path("draftPatches");
        if (modify && patches.isArray() && !patches.isEmpty() && !ctx.draftApplied)
            elementContext = saveManualFirst(ctx, app, patches, elementContext);
        ObjectNode init = Json.obj();
        init.put("agentDir", ctx.agentDir.toString());
        if (ctx.sessionFile != null) init.put("sessionFile", ctx.sessionFile); else init.putNull("sessionFile");
        init.putObject("model").put("provider", props.runner().modelProvider()).put("id", props.runner().modelId());
        init.put("thinking", Catalog.thinking(app.mode()));
        init.put("projectKind", app.projectKind());
        init.put("isModify", modify);
        // 启用了云服务的应用：告诉 agent 怎么用（预览页已经注入了 SDK 和令牌）
        boolean cloudOn = jdbc.sql("select count(*) from app_cloud where app_id = ? and status = 'on'").params(app.id()).query(Long.class).single() > 0;
        init.put("cloudEnabled", cloudOn);
        init.put("storageEnabled", appStorage != null && appStorage.isOn(app.id()));
        init.put("maxTurns", props.task().maxAgentTurns());
        JsonNode ir = call(ctx, "init", init);
        if (ir.hasNonNull("sessionFile")) ctx.sessionFile = ir.get("sessionFile").asText();
        ctx.prepared = true;
        // 技能已放进 agent 目录：等 init 成功（agent 真的就绪）才打这一行，
        // 手动修改写回失败、init 失败等「AI 还没开始」的路径不该留下已加载的假象
        if (!skills.isEmpty()) {
            StringBuilder names = new StringBuilder();
            for (com.tcl.csot.zhiye.service.skillhub.SkillRefs.Placed s : skills) {
                if (!names.isEmpty()) names.append('、');
                names.append(s.name());
            }
            events.emit(ctx.id(), "tool", Map.of("id", "skills", "name", "skill",
                    "summary", "加载技能 · " + names, "state", "end", "ok", true));
        }
        List<com.tcl.csot.zhiye.service.source.DataSourceService.Source> bound = app.isSkill() ? List.of() : dataSources.boundSources(app.id());
        if (!bound.isEmpty())
            events.emit(ctx.id(), "tool", Map.of("id", "sources", "name", "source",
                    "summary", "读取数据源 · " + String.join("、", bound.stream().map(com.tcl.csot.zhiye.service.source.DataSourceService.Source::name).toList()),
                    "state", "end", "ok", true));

        phase(ctx, "RUNNING", "正在编写代码", 20);
        String instruction = modify ? Prompts.modify(input.path("content").asText(), elementContext, app.projectKind())
                : Prompts.generate(app, assetPaths(ctx, app, app.assetIds()));
        if (!app.isSkill() && !app.isScript() && appStorage != null) {
            instruction += Prompts.storageGuidance(appStorage.isOn(app.id()), app.isService());
        }
        // 纯静态 HTML 页面不注入无关的企业连接器说明，避免分散模型注意力
        if (!app.isSkill() && !"static".equals(app.projectKind()) && enterpriseConnectors != null) {
            String connGuide = enterpriseConnectors.promptGuideForAgent(app.workspaceId(), app.isService(), cloudOn);
            if (!connGuide.isBlank()) instruction = instruction + connGuide;
        }
        if (modify && !msgAssets.isEmpty()) {
            String assetSec = Prompts.formatAssetSection("## 用户这次附带的素材（已放进项目）", assetPaths(ctx, app, msgAssets), app.isSkill());
            if (!assetSec.isEmpty()) instruction += "\n\n" + assetSec;
        }
        instruction += com.tcl.csot.zhiye.service.skillhub.SkillRefs.instruction(skills);
        if (!bound.isEmpty()) instruction += dataSources.instruction(app.id(), app.isService());
        if (modify && !app.isSkill()) {
            String repoMap = RepoMap.build(ctx.workspace, app.projectKind(), recentVersions(app.id()));
            if (!repoMap.isEmpty()) instruction += repoMap;
            String qa = recentWorkbenchQa(app.id(), t);
            if (!qa.isEmpty()) instruction += qa;
            String fnErrors = functions.recentErrors(app.id());
            if (!fnErrors.isEmpty()) {
                instruction += fnErrors;
                events.emit(ctx.id(), "tool", Map.of("id", "fn-logs", "name", "read", "summary", "读取云函数报错日志", "state", "end", "ok", true));
            }
        }
        String matchProbe = modify
                ? modifyProbeText
                : (Objects.toString(app.prompt(), "") + "\n" + Objects.toString(app.planDoc(), ""));
        Set<String> taken = new HashSet<>();
        for (com.tcl.csot.zhiye.service.skillhub.SkillRefs.Placed s : skills) taken.add(s.name());
        if (app.isSkill()) {
            // 「开发 skill」模式自动挂载并内联 skill-creator 元技能
            for (var b : skillRefs.builtinCatalog()) {
                if (!"skill-creator".equals(b.rawName())) taken.add(b.rawName());
            }
        } else if (app.isTemplateLike() || app.isService() || app.isScript() || "static".equals(app.projectKind())) {
            taken.add("skill-creator");
            taken.addAll(blacklistedBuiltinSkills(app.projectKind(), cloudOn, !bound.isEmpty(), matchProbe));
        }
        if (app.isSkill() || app.isTemplateLike() || app.isService() || app.isScript() || "static".equals(app.projectKind())) {
            List<com.tcl.csot.zhiye.service.skillhub.SkillRefs.Builtin> placedBuiltins = skillRefs.placeBuiltin(ctx.agentDir, taken);
            List<String> allAssetPaths = modify ? assetPaths(ctx, app, msgAssets) : assetPaths(ctx, app, app.assetIds());
            List<String> autoNames = com.tcl.csot.zhiye.service.skillhub.SkillRefs.autoMatchBuiltinSkills(
                    matchProbe, app.projectKind(), allAssetPaths, !modify);
            Set<String> autoSet = new LinkedHashSet<>(autoNames);
            List<com.tcl.csot.zhiye.service.skillhub.SkillRefs.Builtin> autoLoaded = new ArrayList<>();
            List<com.tcl.csot.zhiye.service.skillhub.SkillRefs.Builtin> lazyBuiltins = new ArrayList<>();
            for (var b : placedBuiltins) {
                if (autoSet.contains(b.name())) autoLoaded.add(b);
                else lazyBuiltins.add(b);
            }
            if (!autoLoaded.isEmpty()) {
                instruction += skillRefs.inlinedBuiltinInstruction(autoLoaded);
                String loadedNames = autoLoaded.stream()
                        .map(b -> skillRefs.builtinTitle(b.name()))
                        .reduce((a, b) -> a + "、" + b).orElse("");
                events.emit(ctx.id(), "tool", Map.of("id", "builtin-skills", "name", "skill",
                        "summary", "自动加载内置技能 · " + loadedNames, "state", "end", "ok", true));
            }
            instruction += com.tcl.csot.zhiye.service.skillhub.SkillRefs.catalogInstruction(lazyBuiltins);
        }
        if (memories != null) {
            String memSection = memories.promptSection(app.workspaceId(), modify);
            if (!memSection.isBlank()) instruction += memSection;
        }
        if (mcpRegistry != null) {
            String mcpGuide = mcpRegistry.promptGuideForWorkspace(app.workspaceId(), false);
            if (!mcpGuide.isBlank()) instruction += mcpGuide;
        }
        String resumeNote = input.hasNonNull("resumeNote") ? input.path("resumeNote").asText("") : "";
        if (resumed && !msgAssets.isEmpty()) {
            List<String> addedPaths = assetPaths(ctx, app, msgAssets);
            if (!addedPaths.isEmpty()) {
                String addedBlock = "本次恢复任务新附带的参考文件已拷贝并自动解包到项目目录：\n- " + String.join("\n- ", addedPaths);
                resumeNote = resumeNote.isBlank() ? addedBlock : resumeNote + "\n\n" + addedBlock;
            }
        }
        String text;
        if (continuing && resumed) {
            text = Prompts.continuePrevious(input.path("continueContent").asText(), instruction);
        } else if (resumed && (!retry || resume.path("continueWork").asBoolean(false))) {
            boolean dirtySession = hasExistingSessionTurns(ctx.sessionFile);
            if (dirtySession) {
                String shortBrief = modify
                        ? (!input.path("rawUserContent").asText("").isBlank() ? input.path("rawUserContent").asText("") : input.path("content").asText(""))
                        : Objects.toString(app.prompt(), "");
                text = Prompts.resumeCompact(shortBrief, resumeNote);
            } else {
                text = Prompts.resume(instruction, resumeNote);
            }
        } else {
            text = instruction;
        }
        String summary = prompt(ctx, text);

        // 代码驱动的 project_kind 演进（校验前只做只读探查与工作区内临时调整，绝不提前改库或停掉线上旧服务，待校验通过 commit 前再落库）
        AppRow originalApp = app;
        PreparedReconcile reconciled = prepareReconcileProjectKind(ctx, app);
        app = reconciled.previewApp();

        int fixRounds = props.task().verifyFixRounds();
        JsonNode passed = null;
        List<String> fixes = new ArrayList<>();
        for (int round = 0; ; round++) {
            phase(ctx, "VERIFYING", verifyPhaseLabel(app.projectKind()), Math.max(ctx.lastProgress, 78 + round * 3));
            JsonNode v;
            if (canReuseAgentVerifyWithPublishFallback(ctx, app)) {
                ObjectNode reused = Json.obj().put("ok", true);
                ArrayNode checks;
                if (ctx.freshVerifyChecks != null && ctx.freshVerifyChecks.isArray()) {
                    checks = (ArrayNode) ctx.freshVerifyChecks.deepCopy();
                } else {
                    checks = Json.M.createArrayNode();
                    checks.addObject().put("name", "工程自检").put("ok", true).put("detail", "");
                }
                reused.set("checks", checks);
                v = withFunctionCheck(ctx, withSchemaCheck(ctx, reused));
                events.emit(ctx.id(), "verify", Map.of("checks", v.path("checks")));
            } else {
                v = verifyWithCloudChecks(ctx, app, round, app.projectKind());
            }
            if (v.path("ok").asBoolean(false)) {
                completeSystemTodo(ctx, "修复校验发现的问题并复检");
                passed = v;
                break;
            }
            if (round >= fixRounds)
                throw new TaskContext.Fail("VERIFY_FAILED", "校验未通过（已修复 " + fixRounds + " 轮）：" + failedSummary(v));
            appendOrUpdateSystemTodo(ctx, "修复校验发现的问题并复检", "in_progress");
            phase(ctx, "RUNNING", "校验未通过，正在自动修复（第 " + (round + 1) + " 轮）", Math.max(ctx.lastProgress, 80 + round * 3));
            String fixSummary = prompt(ctx, Prompts.fix(v.path("checks"), round + 1, app.projectKind()));
            if (fixSummary != null && !fixSummary.isBlank()) fixes.add(fixSummary.trim());
        }

        // Harness V2：刷新项目架构摘要 .zhiye/architecture.md；独立对抗式 QA 仅在首次生成复杂应用时运行，日常增量修改与纯静态 HTML 不拖慢节奏
        try {
            call(ctx, "arch_summary", Json.obj().put("projectKind", app.projectKind()));
        } catch (Exception ignored) {}

        JsonNode qaVerdict = null;
        boolean runQaGate = props.task().qaGateEnabled()
                && !modify
                && !app.isSkill()
                && !app.isScript()
                && !"static".equals(app.projectKind());
        if (runQaGate) {
            int maxQa = Math.max(1, props.task().qaMaxRounds());
            String reqText = modify ? input.path("content").asText("") : app.prompt();
            for (int qaRound = 1; qaRound <= maxQa; qaRound++) {
                phase(ctx, "VERIFYING", "独立 QA 子智能体正在实测验收（第 " + qaRound + " 轮）", 82);
                try {
                    ObjectNode qaCmd = Json.obj();
                    qaCmd.put("agentDir", ctx.agentDir.toString());
                    qaCmd.put("projectKind", app.projectKind());
                    qaCmd.put("round", qaRound);
                    qaCmd.put("maxTurns", props.task().qaMaxTurns());
                    qaCmd.put("requirement", reqText == null ? "" : reqText);
                    qaCmd.put("planDoc", app.planDoc() == null ? "" : app.planDoc());
                    qaCmd.putObject("model").put("provider", props.runner().modelProvider()).put("id", props.runner().modelId());
                    qaVerdict = call(ctx, "qa_review", qaCmd);
                } catch (Exception e) {
                    log.warn("独立 QA 验收调用跳过 app={} round={}: {}", app.id(), qaRound, e.getMessage());
                    break;
                }
                boolean qaOk = qaVerdict != null && qaVerdict.path("passed").asBoolean(true);
                int qaScore = qaVerdict == null ? 0 : qaVerdict.path("score").asInt(0);
                int defectCnt = qaVerdict != null && qaVerdict.path("defects").isArray() ? qaVerdict.path("defects").size() : 0;
                events.emit(ctx.id(), "stage", Map.of("label", qaOk
                        ? "独立 QA 实测验收通过（" + qaScore + " 分）"
                        : "独立 QA 发现 " + defectCnt + " 处阻断问题（" + qaScore + " 分），自动打回修复"));
                if (qaOk || qaRound >= maxQa) {
                    completeSystemTodo(ctx, "修复独立 QA 发现的问题并复检");
                    break;
                }

                appendOrUpdateSystemTodo(ctx, "修复独立 QA 发现的问题并复检", "in_progress");
                phase(ctx, "RUNNING", "正在根据独立 QA 实测缺陷自动修复（第 " + qaRound + " 轮）", Math.max(ctx.lastProgress, 84));
                String qaFix = prompt(ctx, formatQaFixPrompt(qaVerdict, qaRound));
                if (qaFix != null && !qaFix.isBlank()) fixes.add(qaFix.trim());

                // 修复后重新走一次构建与冒烟门禁
                phase(ctx, "VERIFYING", "QA 修复后重新校验构建与冒烟", Math.max(ctx.lastProgress, 87));
                JsonNode recheck = verifyWithCloudChecks(ctx, app, fixRounds + qaRound, app.projectKind());
                if (recheck.path("ok").asBoolean(false)) {
                    completeSystemTodo(ctx, "修复独立 QA 发现的问题并复检");
                    passed = recheck;
                }
            }
        }

        String displayTitle = input.path("displayTitle").asText("").trim();
        String title = modify
                ? modifyTitle(!displayTitle.isEmpty() ? displayTitle : input.path("content").asText())
                : "页面与交互生成完成";
        if (!modify && !app.nameLocked()) {
            maybeAutoNameFromWorkspace(ctx.workspace, app);
        }
        // 校验全部通过后，若触发了 project_kind 演进，此时再落库更新 app 形态并安全停止旧单体服务
        app = finalizeReconcileProjectKind(originalApp, reconciled);
        VersionRow ver = commit(ctx, app, title, modify ? "modify" : "generate", false);
        if (checkpoints != null) {
            checkpoints.record(app.id(), app.workspaceId(), t.id(), ver.id(), "post_task",
                    "V" + ver.number() + " · " + title, ver.gitCommit(), ver.gitTree(),
                    checkpoints.readSchemaSqlFromCommit(app.id(), ver.gitCommit()), qaVerdict);
        }
        // Phase 2：同步新版本与验证产物到持久化活体开发环境（支撑 Snapshot-to-Deploy 与热更新）
        if (liveWorkspace != null) {
            liveWorkspace.syncAfterTask(app, ctx.workspace, ver.gitCommit());
        }
        if (app.isService() && monolithService != null) {
            ctx.checkCancelled();
            phase(ctx, "COMMITTING", "正在构建并更新预览服务", 92);
            try {
                monolithService.deployPreview(app, ver);
            } catch (Exception e) {
                throw new TaskContext.Fail("BUILD_FAILED",
                        "新版本 V" + ver.number() + " 代码已保存，但预览服务启动失败（已发布线上版本不受影响）：" + e.getMessage());
            }
        }
        String cloudNote = app.isService() ? null : applyCloudSchema(ctx, app);
        String finalSummary = summary == null || summary.isBlank() ? (modify ? "已完成修改。" : "已完成生成。") : summary.trim();
        if (ctx.manualVersionNumber > 0)
            finalSummary = "已先把你的手动修改保存为 V" + ctx.manualVersionNumber + "，AI 修改保存为 V" + ver.number() + "。\n\n" + finalSummary;
        if (app.isSkill()) finalSummary = finalSummary.replace("预览已就绪", "").trim() + "\n\n技能包已" + (modify ? "更新" : "生成") + "，可在「代码」中查看。";
        // 校验通过后由系统补「检查结果」（失败路径不走这里）；模型给的 [[next]] 下一步始终放在最后一行
        finalSummary = composeSummary(finalSummary, fixes, checkSummary(passed == null ? null : passed.path("checks")));
        if (qaVerdict != null && !qaVerdict.path("rawFallback").asBoolean(false)) {
            String qaLine = (qaVerdict.path("passed").asBoolean(true) ? "**独立 QA 实测验收**：已通过（" : "**独立 QA 实测验收**：")
                    + qaVerdict.path("score").asInt(0) + " 分）· " + qaVerdict.path("summary").asText("");
            finalSummary = withNoteBeforeNext(finalSummary, qaLine);
        }
        if (reconciled.note() != null) finalSummary = withNoteBeforeNext(finalSummary, reconciled.note());
        if (cloudNote != null) finalSummary = withNoteBeforeNext(finalSummary, cloudNote);
        if (modify) messages.setStatusByTask(t.id(), "ok");
        messages.insert(app.id(), "assistant", finalSummary, null, t.id(), "ok");
        tasks.deleteCheckpoint(t.id());
        succeed(ctx, ver.id(), Json.obj().put("summary", finalSummary).put("turns", ctx.turns));
    }

    private static final java.util.regex.Pattern HTML_TITLE_TAG = java.util.regex.Pattern.compile(
            "<title[^>]*>([^<\\r\\n]{2,40})</title>", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.Set<String> GENERIC_HTML_TITLES = java.util.Set.of(
            "document", "app", "vite + react", "vite + react + ts", "vite + vue", "vite app", "react app", "vue app",
            "织页", "织页应用", "pallas", "pallas 应用", "pallas 全栈应用", "pallas vue + spring boot 全栈应用", "我的应用");

    /** 跳过计划直接生成时，若应用名尚未被用户锁定，从生成的 index.html <title> 提取干净标题。 */
    private void maybeAutoNameFromWorkspace(Path workspace, AppRow app) {
        if (workspace == null || app == null || app.nameLocked()) return;
        for (String rel : List.of("index.html", "frontend/index.html", "public/index.html")) {
            Path p = workspace.resolve(rel);
            if (!Files.isRegularFile(p)) continue;
            try {
                String html = Files.readString(p, java.nio.charset.StandardCharsets.UTF_8);
                var m = HTML_TITLE_TAG.matcher(html);
                if (!m.find()) continue;
                String candidate = m.group(1).trim().replaceAll("\\s+", " ");
                int dash = candidate.indexOf(" - ");
                if (dash >= 2) candidate = candidate.substring(0, dash).trim();
                int bar = candidate.indexOf(" | ");
                if (bar >= 2) candidate = candidate.substring(0, bar).trim();
                if (candidate.length() < 2 || candidate.length() > 24) continue;
                if (GENERIC_HTML_TITLES.contains(candidate.toLowerCase(Locale.ROOT))) continue;
                apps.update(app.id(), "name", candidate);
                return;
            } catch (Exception ignored) { }
        }
    }

    static String modifyTitle(String content) {
        String clean = com.tcl.csot.zhiye.service.conversation.ConversationService.stripEcosystemBlock(content);
        String c = (clean.isEmpty() ? content : clean).trim().replaceAll("\\s+", " ");
        return c.length() > 24 ? c.substring(0, 24) + "…" : c;
    }

    private record CachedSourceProbe(int status, String sample, long fetchedAtMs) {}

    private static final long SOURCE_PROBE_TTL_MS = 5 * 60 * 1000L;
    private static final java.util.regex.Pattern SOURCE_PROBE_HINT = java.util.regex.Pattern.compile(
            "(?i)数据源|source|接口|同步|刷新|api|查数|字段|agw");
    private static final java.util.regex.Pattern STATIC_CLOUD_FN_HINT = java.util.regex.Pattern.compile(
            "(?i)云函数|function|deno|zhiye\\.fn|后端接口");
    private static final java.util.regex.Pattern STATIC_SOURCE_HINT = java.util.regex.Pattern.compile(
            "(?i)数据源|source|agw|接口|zhiye\\.source");
    private final java.util.concurrent.ConcurrentHashMap<String, CachedSourceProbe> sourceProbeCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** 按项目形态与当前云/数据源上下文计算应过滤的内置技能（static 保留 app-ai 与 charts-dashboard，按需放行 cloud-functions/data-sources）。 */
    static Set<String> blacklistedBuiltinSkills(String projectKind, boolean cloudEnabled, boolean hasBoundSources, String probeText) {
        String kind = projectKind == null ? "template" : projectKind;
        String probe = probeText == null ? "" : probeText;
        Set<String> out = new LinkedHashSet<>();
        if ("script".equals(kind)) {
            out.addAll(List.of("charts-dashboard", "multi-page-app", "fullstack-app", "cloud-functions",
                    "app-ai", "data-sources", "forms-and-tables", "enterprise-ui-craft",
                    "frontend-design-system", "pptx-slide-deck",
                    "vue-springboot-enterprise", "zhiye-deploy-preflight"));
        } else if ("static".equals(kind)) {
            out.addAll(List.of("multi-page-app", "fullstack-app", "forms-and-tables",
                    "vue-springboot-enterprise", "python-js-automation-scripts", "zhiye-deploy-preflight"));
            if (!cloudEnabled && !STATIC_CLOUD_FN_HINT.matcher(probe).find()) {
                out.add("cloud-functions");
            }
            if (!cloudEnabled && !hasBoundSources && !STATIC_SOURCE_HINT.matcher(probe).find()) {
                out.add("data-sources");
            }
        } else if ("vue".equals(kind)) {
            out.addAll(List.of("charts-dashboard", "multi-page-app", "fullstack-app",
                    "vue-springboot-enterprise", "python-js-automation-scripts"));
        } else if ("service".equals(kind)) {
            out.addAll(List.of("cloud-functions", "app-ai", "data-sources", "python-js-automation-scripts"));
        } else {
            out.addAll(List.of("fullstack-app", "vue-springboot-enterprise", "python-js-automation-scripts"));
        }
        return out;
    }

    private static final Set<String> SESSION_TURN_TYPES = Set.of(
            "message", "prompt", "compaction", "custom_message", "branch_summary", "user", "assistant");

    /** 判断检查点 sessionFile 是否已经包含至少一轮真实对话消息（排除 init/session/model_change 等元数据头），避免重试时把完整上下文指令二次重复注入。 */
    static boolean hasExistingSessionTurns(String sessionFile) {
        if (sessionFile == null || sessionFile.isBlank()) return false;
        Path p = Path.of(sessionFile);
        if (!Files.isRegularFile(p)) return false;
        try {
            for (String line : Files.readAllLines(p, java.nio.charset.StandardCharsets.UTF_8)) {
                String trimmed = line == null ? "" : line.trim();
                if (trimmed.isEmpty()) continue;
                try {
                    JsonNode node = Json.M.readTree(trimmed);
                    String type = node.path("type").asText("").toLowerCase(Locale.ROOT);
                    if (SESSION_TURN_TYPES.contains(type)) return true;
                    if (node.has("message") || node.has("role")) return true;
                } catch (Exception ignored) { }
            }
        } catch (Exception ignored) { }
        return false;
    }

    /** 将绑定数据源的元信息与可选安全探活样例写入 {agentDir}/sources-inspect.json，供 inspect_source 读取。 */
    private void writeSourcesInspectSnapshot(Path agentDir, String appId, boolean modify, String probeText) {
        try {
            var list = dataSources.boundSources(appId);
            if (list.isEmpty()) return;
            boolean allowLiveProbe = !modify || (probeText != null && SOURCE_PROBE_HINT.matcher(probeText).find());
            long now = System.currentTimeMillis();
            ObjectNode root = Json.obj();
            ArrayNode arr = root.putArray("sources");
            for (var s : list) {
                ObjectNode item = arr.addObject();
                item.put("key", s.key());
                item.put("name", s.name());
                item.put("method", s.method());
                item.put("description", s.description() == null ? "" : s.description());
                item.put("sample", s.sample() == null ? "" : s.sample());
                item.set("params", Json.M.valueToTree(s.params()));
                // 对于无必填参数的 GET 只读数据源：优先命中 5 分钟缓存；modify 且未涉及数据源/接口时跳过外部 HTTP 探活
                boolean safeGet = "GET".equalsIgnoreCase(s.method())
                        && s.params().stream().noneMatch(com.tcl.csot.zhiye.service.source.DataSourceService.Param::required);
                if (safeGet) {
                    String cacheKey = appId + ":" + s.key();
                    CachedSourceProbe cached = sourceProbeCache.get(cacheKey);
                    if (cached != null && now - cached.fetchedAtMs() < SOURCE_PROBE_TTL_MS) {
                        ObjectNode lp = item.putObject("liveProbe");
                        lp.put("status", cached.status());
                        lp.put("sample", cached.sample());
                    } else if (allowLiveProbe) {
                        try {
                            Map<String, Object> probe = dataSources.query(appId, s.key(), null, "agent_probe");
                            int st = probe.get("status") instanceof Number n ? n.intValue() : 200;
                            String json = Json.write(probe.get("data"));
                            String sample = json.length() > 2500 ? json.substring(0, 2500) : json;
                            if (sourceProbeCache.size() > 512) {
                                sourceProbeCache.entrySet().removeIf(e -> now - e.getValue().fetchedAtMs() >= SOURCE_PROBE_TTL_MS);
                            }
                            sourceProbeCache.put(cacheKey, new CachedSourceProbe(st, sample, now));
                            ObjectNode lp = item.putObject("liveProbe");
                            lp.put("status", st);
                            lp.put("sample", sample);
                        } catch (Exception ignored) {}
                    }
                }
            }
            Files.createDirectories(agentDir);
            Files.writeString(agentDir.resolve("sources-inspect.json"), Json.write(root), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("写入数据源探测快照失败 app={}：{}", appId, e.getMessage());
        }
    }

    private static String formatQaFixPrompt(JsonNode qaVerdict, int round) {
        StringBuilder sb = new StringBuilder();
        sb.append("独立 QA 子智能体在第 ").append(round).append(" 轮实测验收中发现以下阻断问题，请逐项彻底修复，并用 `browser_test`（全栈同步用 `test_endpoint`）复测通过：\n\n");
        sb.append("QA 结论：").append(qaVerdict.path("summary").asText("")).append("\n\n");
        JsonNode defects = qaVerdict.path("defects");
        if (defects.isArray()) {
            int i = 1;
            for (JsonNode d : defects) {
                sb.append(i++).append(". [").append(d.path("severity").asText("high").toUpperCase()).append("] ")
                        .append(d.path("area").asText("页面/功能")).append("\n")
                        .append("   - 复现步骤：").append(d.path("repro").asText("")).append("\n")
                        .append("   - 期望表现：").append(d.path("expected").asText("")).append("\n")
                        .append("   - 实际问题：").append(d.path("actual").asText("")).append("\n");
            }
        }
        sb.append("\n修复完成后务必调用 `verify_app` 确认全量构建与冒烟通过。");
        return sb.toString();
    }

    // ================= visual_save =================
    private void runVisualSave(TaskContext ctx) throws Exception {
        TaskRow t = ctx.task;
        AppRow app = apps.findById(t.appId()).orElseThrow(() -> new TaskContext.Fail("NOT_FOUND", "应用不存在"));
        JsonNode patches = t.input().path("patches");
        if (!Objects.equals(app.currentVersionId(), t.baseVersionId()))
            throw new TaskContext.Fail("VERSION_MISMATCH", "当前版本已变化，请刷新后重新编辑");
        prepareWorkspace(ctx, app, baseCommit(app, t.baseVersionId()));
        startRunner(ctx, false);
        ctx.prepared = true;
        phase(ctx, "RUNNING", "正在把修改写回源码", 30);
        applyVisual(ctx, app, patches);
        phase(ctx, "VERIFYING", "正在校验与构建", 60);
        JsonNode v = verify(ctx, app.projectKind());
        if (!v.path("ok").asBoolean(false)) throw new TaskContext.Fail("VERIFY_FAILED", "校验未通过：" + failedSummary(v));
        String title = t.input().hasNonNull("title") && !t.input().path("title").asText().isBlank()
                ? t.input().path("title").asText() : "可视化编辑 · " + patches.size() + " 处修改";
        VersionRow ver = commit(ctx, app, title, "visual", true);
        succeed(ctx, ver.id(), Json.obj().put("applied", patches.size()));
    }

    // ================= code_save =================
    private void runCodeSave(TaskContext ctx) throws Exception {
        TaskRow t = ctx.task;
        AppRow app = apps.findById(t.appId()).orElseThrow(() -> new TaskContext.Fail("NOT_FOUND", "应用不存在"));
        if (!Objects.equals(app.currentVersionId(), t.baseVersionId()))
            throw new TaskContext.Fail("VERSION_MISMATCH", "当前版本已变化，请刷新后重新编辑");
        prepareWorkspace(ctx, app, baseCommit(app, t.baseVersionId()));
        JsonNode files = t.input().path("files");
        phase(ctx, "RUNNING", "正在写入文件", 25);
        Path root = ctx.workspace.toRealPath();
        for (JsonNode f : files) {
            Path target = root.resolve(f.path("path").asText()).normalize();
            if (!target.startsWith(root) || target.startsWith(root.resolve(".git")) || target.startsWith(root.resolve("node_modules")))
                throw new TaskContext.Fail("VALIDATION", "文件路径不合法：" + f.path("path").asText());
            if (f.path("delete").asBoolean(false)) {
                if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) Files.delete(target);
            } else {
                if (Files.isDirectory(target)) throw new TaskContext.Fail("VALIDATION", "「" + f.path("path").asText() + "」是一个目录");
                Files.createDirectories(target.getParent());
                Files.writeString(target, f.path("content").asText(), java.nio.charset.StandardCharsets.UTF_8);
            }
            events.emit(ctx.id(), "tool", Map.of("id", "code-" + f.path("path").asText(), "name", "write",
                    "summary", (f.path("delete").asBoolean(false) ? "删除 " : "修改 ") + f.path("path").asText(), "state", "end", "ok", true));
        }
        startRunner(ctx, false);
        ctx.prepared = true;
        AppRow originalApp = app;
        PreparedReconcile reconciled = prepareReconcileProjectKind(ctx, app);
        app = reconciled.previewApp();
        phase(ctx, "VERIFYING", "正在检查", 60);
        if (app.isService()) {
            app = finalizeReconcileProjectKind(originalApp, reconciled);
            VersionRow ver = commit(ctx, app, "代码编辑 · " + files.size() + " 个文件", "code", false);
            if (monolithService != null) {
                phase(ctx, "RUNNING", "正在构建并更新预览服务", 85);
                try {
                    monolithService.deployPreview(app, ver);
                } catch (Exception e) {
                    throw new TaskContext.Fail("BUILD_FAILED", "代码已保存，但预览服务启动失败（已发布线上版本不受影响）：" + e.getMessage());
                }
            }
            messages.insert(app.id(), "assistant",
                    "已保存你对 " + files.size() + " 个文件的修改（V" + ver.number() + "），工作台预览已更新；线上已发布版本保持不变，确认无误后点击右上角 **「发布」** 切流上线。"
                            + (reconciled.note() == null ? "" : "\n\n" + reconciled.note()),
                    null, t.id(), "ok");
            succeed(ctx, ver.id(), Json.obj().put("files", files.size()));
            return;
        }
        JsonNode v = verifyWithCloudChecks(ctx, null, -1, app.projectKind());
        if (!v.path("ok").asBoolean(false)) throw new TaskContext.Fail("VERIFY_FAILED", "检查没有通过，修改未保存：" + failedSummary(v));
        app = finalizeReconcileProjectKind(originalApp, reconciled);
        VersionRow ver = commit(ctx, app, "代码编辑 · " + files.size() + " 个文件", "code", false);
        String cloudNote = applyCloudSchema(ctx, app);
        String extraNotes = (reconciled.note() == null ? "" : "\n\n" + reconciled.note()) + (cloudNote == null ? "" : "\n\n" + cloudNote);
        messages.insert(app.id(), "assistant", "已保存你对 " + files.size() + " 个文件的修改（V" + ver.number() + "）" + extraNotes, null, t.id(), "ok");
        succeed(ctx, ver.id(), Json.obj().put("files", files.size()));
    }

    private record PreparedReconcile(AppRow previewApp, WorkspaceKindReconciler.Decision decision, String note) {}

    /**
     * 阶段 1（校验前）：根据工作区真实代码判断是否需要演进 project_kind，仅更新内存中的 previewApp / ctx.projectKind 与任务临时工作区目录，
     * 绝不提前修改数据库 app.project_kind 或停止线上运行中的单体服务，防止校验失败或用户取消时应用进入半残状态。
     */
    private PreparedReconcile prepareReconcileProjectKind(TaskContext ctx, AppRow app) {
        if (ctx.workspace == null || app == null) return new PreparedReconcile(app, null, null);
        WorkspaceKindReconciler.Decision d = WorkspaceKindReconciler.inspect(ctx.workspace, app.projectKind());
        if (!d.changed()) return new PreparedReconcile(app, null, null);
        if ("service".equals(d.targetKind()) && monolithService == null) {
            return new PreparedReconcile(app, null, null);
        }
        try {
            if (d.promotePublicDir()) {
                WorkspaceKindReconciler.promotePublicToRoot(ctx.workspace);
            }
            if ("vite".equals(d.targetKind())) {
                ensureViteNodeModules(ctx.workspace, app.id());
            }
            boolean wasService = app.isService();
            String nextFramework = (d.targetFramework() != null && !d.targetFramework().isBlank()) ? d.targetFramework() : app.framework();
            String nextType = app.type();
            if (wasService && !"service".equals(d.targetKind()) && Catalog.FULLSTACK_TYPE.equals(app.type())) {
                nextType = Catalog.DEFAULT_TYPE;
            } else if (!wasService && "service".equals(d.targetKind()) && !Catalog.FULLSTACK_TYPE.equals(app.type())) {
                nextType = Catalog.FULLSTACK_TYPE;
            }
            AppRow previewApp = new AppRow(
                    app.id(), app.workspaceId(), app.name(), app.nameLocked(), nextType, app.description(),
                    app.prompt(), app.planDoc(), app.style(), app.materials(), app.mode(), app.model(),
                    app.favorite(), app.phase(), app.source(), nextFramework, d.targetKind(),
                    app.visible(), app.slug(), app.assetIds(), app.currentVersionId(),
                    app.publishedVersionId(), app.createdAt(), app.updatedAt(), app.deletedAt());
            ctx.projectKind = d.targetKind();
            ctx.freshVerifyOk = false;
            ctx.freshVerifyChecks = null;
            events.emit(ctx.id(), "stage", Map.of("label", d.reason()));
            return new PreparedReconcile(previewApp, d, "**项目形态已自动更新**：" + d.reason() + "。");
        } catch (Exception e) {
            log.warn("预演进项目形态失败 app={} target={}：{}", app.id(), d.targetKind(), e.getMessage());
            return new PreparedReconcile(app, null, null);
        }
    }

    /**
     * 阶段 2（校验通过、commit 前）：将确认通过的 project_kind 演进落库，并在从 service 降级为前端模式时停止旧单体服务。
     */
    private AppRow finalizeReconcileProjectKind(AppRow originalApp, PreparedReconcile rec) {
        if (rec == null || rec.decision() == null || !rec.decision().changed()) {
            return rec == null ? originalApp : rec.previewApp();
        }
        WorkspaceKindReconciler.Decision d = rec.decision();
        try {
            boolean wasService = originalApp.isService();
            apps.update(originalApp.id(), "project_kind", d.targetKind());
            if (d.targetFramework() != null && !d.targetFramework().isBlank()) {
                apps.update(originalApp.id(), "framework", d.targetFramework());
            }
            if (wasService && !"service".equals(d.targetKind()) && Catalog.FULLSTACK_TYPE.equals(originalApp.type())) {
                apps.update(originalApp.id(), "type", Catalog.DEFAULT_TYPE);
            } else if (!wasService && "service".equals(d.targetKind()) && !Catalog.FULLSTACK_TYPE.equals(originalApp.type())) {
                apps.update(originalApp.id(), "type", Catalog.FULLSTACK_TYPE);
            }
            if (wasService && !"service".equals(d.targetKind()) && monolithService != null) {
                try { monolithService.stopForTrash(originalApp); } catch (Exception e) {
                    log.warn("降级静态模式时停止旧单体服务失败 app={}：{}", originalApp.id(), e.getMessage());
                }
            }
            return apps.findById(originalApp.id()).orElse(rec.previewApp());
        } catch (Exception e) {
            log.warn("落库项目形态演进失败 app={} target={}：{}", originalApp.id(), d.targetKind(), e.getMessage());
            return rec.previewApp();
        }
    }

    private JsonNode applyVisual(TaskContext ctx, AppRow app, JsonNode patches) throws Exception {
        ObjectNode args = Json.obj();
        args.put("projectKind", app.projectKind());
        args.set("patches", patches);
        JsonNode r = call(ctx, "visual", args);
        JsonNode failures = r.path("failures");
        if (failures.isArray() && !failures.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode f : failures) sb.append(f.path("reason").asText("无法写回")).append("（").append(f.path("loc").asText()).append("）；");
            throw new TaskContext.Fail("VISUAL_FAILED", "可视化编辑没能写回源码：" + sb);
        }
        return r;
    }

    // ================= clone（从模板复刻） =================
    private void runClone(TaskContext ctx) throws Exception {
        TaskRow t = ctx.task;
        AppRow app = apps.findById(t.appId()).orElseThrow(() -> new TaskContext.Fail("NOT_FOUND", "应用不存在"));
        prepareWorkspace(ctx, app, null);
        phase(ctx, "RUNNING", "正在复制模板文件", 20);
        Path root = ctx.workspace.toRealPath();
        int count = 0;
        try (InputStream in = store.get(t.input().path("objectKey").asText()).orElseThrow(() -> new TaskContext.Fail("NOT_FOUND", "模板文件不存在，可能已被删除"));
             java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(in)) {
            for (java.util.zip.ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                if (e.isDirectory()) continue;
                String name = e.getName();
                int slash = name.indexOf('/');
                if (slash < 0) continue;
                Path target = root.resolve(name.substring(slash + 1)).normalize();
                if (!target.startsWith(root) || target.startsWith(root.resolve(".git")) || target.startsWith(root.resolve("node_modules")))
                    throw new TaskContext.Fail("VALIDATION", "模板里有不合法的路径：" + name);
                Files.createDirectories(target.getParent());
                Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING);
                count++;
            }
        }
        if (count == 0) throw new TaskContext.Fail("VALIDATION", "模板里没有文件");
        events.emit(ctx.id(), "tool", Map.of("id", "clone-files", "name", "write", "summary", "复制模板文件 · " + count + " 个", "state", "end", "ok", true));
        if (app.isService()) {
            phase(ctx, "VERIFYING", "正在提交单体项目源码", 45);
            VersionRow ver = commit(ctx, app, "从模板「" + t.input().path("templateName").asText("") + "」复刻", "import", false);
            phase(ctx, "COMMITTING", "正在构建并部署单体服务", 75);
            if (monolithService == null) {
                throw new TaskContext.Fail("SERVICE_RUNTIME_DISABLED", "当前环境未启用单体应用托管服务");
            }
            com.tcl.csot.zhiye.service.runtime.MonolithServiceManager.ServiceRow svc = null;
            String deployError = null;
            try {
                svc = monolithService.initializeAndDeploy(app, ver);
            } catch (Exception e) {
                deployError = e.getMessage();
                svc = monolithService.find(app.id()).orElse(null);
                log.warn("复刻单体模板首次启动未就绪（保留 V1 供用户在「服务托管」补全环境变量后重启）app={}: {}", app.id(), deployError);
            }
            String fw = svc != null && svc.framework() != null && !svc.framework().isBlank() ? svc.framework() : app.framework();
            if (deployError == null) {
                events.emit(ctx.id(), "tool", Map.of("id", "svc-deploy", "name", "deploy",
                        "summary", "单体服务启动就绪（" + (fw == null ? "service" : fw) + "）", "state", "end", "ok", true));
                versionService.publishInternal(app.id(), ver.id());
            } else {
                events.emit(ctx.id(), "tool", Map.of("id", "svc-deploy", "name", "deploy",
                        "summary", "模板源码已复刻为 V1，但首次启动未就绪，请补全环境变量或配置后重新部署",
                        "detail", deployError, "state", "end", "ok", false));
                String shortErr = deployError.length() > 600 ? deployError.substring(0, 600) + "…" : deployError;
                messages.insert(app.id(), "assistant",
                        "模板源码已复刻保存为 **V1**（原作者密钥、环境变量值与业务数据已自动隔离），但首次启动未就绪：\n\n```\n" + shortErr
                                + "\n```\n\n请按上方配置指引或切换到 **「服务托管 → 环境变量」** 补齐所需变量后点击 **「保存并重启生效」**。",
                        null, ctx.id(), "ok");
            }
            jdbc.sql("update app set visible = true, phase = 'ready', framework = coalesce(?, framework), updated_at = now() where id = ?")
                    .params(fw, app.id()).update();
            succeed(ctx, ver.id(), Json.obj()
                    .put("files", count)
                    .put("projectKind", "service")
                    .put("status", deployError == null ? "running" : "failed")
                    .put("deployPending", deployError != null));
            return;
        }
        if (app.isScript()) {
            phase(ctx, "COMMITTING", "正在保存脚本版本", 75);
            VersionRow ver = commit(ctx, app, "从模板「" + t.input().path("templateName").asText("") + "」复刻", "import", false);
            jdbc.sql("update app set visible = true, phase = 'ready', updated_at = now() where id = ?").param(app.id()).update();
            succeed(ctx, ver.id(), Json.obj().put("files", count).put("projectKind", "script"));
            return;
        }
        boolean viteClone = "vite".equals(app.projectKind());
        startRunner(ctx, viteClone);
        ctx.prepared = true;
        if (viteClone) {
            phase(ctx, "RUNNING", "正在安装依赖", 35);
            JsonNode ins = call(ctx, "install", Json.obj());
            if (ins.has("ok") && !ins.path("ok").asBoolean()) throw new TaskContext.Fail("INSTALL_FAILED", "安装依赖失败：" + ins.path("log").asText(""));
        }
        phase(ctx, "VERIFYING", "正在构建与校验", 60);
        JsonNode v = verifyWithCloudChecks(ctx, null, -1, app.projectKind());
        ctx.checkCancelled();
        if (!v.path("ok").asBoolean(false)) throw new TaskContext.Fail("BUILD_FAILED", "构建或校验失败：" + failedSummary(v));
        VersionRow ver = commit(ctx, app, "从模板「" + t.input().path("templateName").asText("") + "」复刻", "import", false);
        if ("vite".equals(app.projectKind())) saveDeps(app.id(), ctx.workspace);
        phase(ctx, "COMMITTING", "正在部署", 95);
        versionService.publishInternal(app.id(), ver.id());
        boolean hasSchema = Files.isRegularFile(ctx.workspace.resolve("cloud/schema.sql"));
        if (hasSchema && cloud != null && !app.isSkill()) {
            try {
                cloud.enable(app.workspaceId(), app.id());
                events.emit(ctx.id(), "tool", Map.of("id", "cloud-schema", "name", "cloud",
                        "summary", "复刻自动启用云服务并创建 Schema", "state", "end", "ok", true));
            } catch (Exception e) {
                log.warn("复刻 {} 启用云服务失败：{}", app.id(), e.getMessage());
                events.emit(ctx.id(), "tool", Map.of("id", "cloud-schema", "name", "cloud",
                        "summary", "复刻启用云服务失败：" + e.getMessage(),
                        "detail", com.tcl.csot.zhiye.service.ops.PlatformLogService.stackTrace(e),
                        "state", "end", "ok", false));
            }
        }
        jdbc.sql("update app set visible = true, phase = 'ready', updated_at = now() where id = ?").param(app.id()).update();
        succeed(ctx, ver.id(), Json.obj().put("files", count).put("cloud", hasSchema));
    }

    // ================= import =================
    private boolean adaptImportedUploads(TaskContext ctx, AppRow app) throws Exception {
        List<String> paths = com.tcl.csot.zhiye.service.importer.UploadStorageInspector.inspect(ctx.workspace);
        if (paths.isEmpty()) return false;
        if (appStorage == null) throw new TaskContext.Fail("STORAGE_UNAVAILABLE", "当前环境未启用独立对象存储，无法适配上传功能");
        appStorage.enable(app.workspaceId(), app.id());
        if (ctx.runner == null) {
            startRunner(ctx, false);
            ctx.prepared = true;
        }
        phase(ctx, "RUNNING", "正在把上传功能接入对象存储", 45);
        events.emit(ctx.id(), "tool", Map.of("id", "storage-adapt", "name", "storage",
                "summary", "启用独立对象存储并适配上传 · " + String.join("、", paths.stream().limit(3).toList()),
                "state", "end", "ok", true));
        prompt(ctx, Prompts.adaptImportedUploads(paths, app.isService()));
        if (!com.tcl.csot.zhiye.service.importer.UploadStorageInspector.hasPlatformStorageIntegration(ctx.workspace, app.isService())) {
            throw new TaskContext.Fail("STORAGE_ADAPTATION_INCOMPLETE", "上传适配没有落到源码，已停止导入和发布。请重试，或在导入后让 AI 继续完成对象存储适配。");
        }
        return true;
    }

    private void runImport(TaskContext ctx) throws Exception {
        TaskRow t = ctx.task;
        AppRow app = apps.findById(t.appId()).orElseThrow(() -> new TaskContext.Fail("NOT_FOUND", "应用不存在"));
        JsonNode input = t.input();
        ctx.workspace = props.runtimePath().resolve("workspaces/" + t.id());
        ctx.agentDir = props.runtimePath().resolve("agents/" + t.id());
        GitService.deleteRecursively(ctx.workspace);
        git.checkout(app.id(), null, ctx.workspace, input.path("projectKind").asText("static"));
        Files.createDirectories(ctx.agentDir);
        String format = input.path("format").asText("zip");
        String origFileName = input.path("fileName").asText("");
        String ext = "html".equals(format) ? ".html" : "script".equals(format) ? ("-" + (origFileName.isBlank() ? "script.py" : Path.of(origFileName).getFileName().toString())) : ".zip";
        Path archive = ctx.agentDir.resolve("upload" + ext);
        try (InputStream in = store.get(input.path("objectKey").asText()).orElseThrow(() -> new TaskContext.Fail("IMPORT_INVALID", "上传的文件已过期，请重新选择"))) {
            Files.copy(in, archive, StandardCopyOption.REPLACE_EXISTING);
        }
        String requestedKind = input.path("projectKind").asText("static");
        if ("skill".equals(requestedKind)) {
            runSkillImport(ctx, app, input, archive);
            return;
        }
        if ("service".equals(requestedKind)) {
            runServiceImport(ctx, app, input, archive);
            return;
        }
        if ("script".equals(requestedKind)) {
            runScriptImport(ctx, app, input, archive);
            return;
        }
        boolean vite = "vite".equals(requestedKind);
        startRunner(ctx, vite);
        ctx.prepared = true;

        phase(ctx, "RUNNING", "正在解包并识别项目", 15);
        ObjectNode args = Json.obj();
        args.put("archivePath", archive.toString());
        args.put("format", format);
        if (input.hasNonNull("folderName")) args.put("folderName", input.path("folderName").asText());
        if (!input.path("rootDir").asText("").isEmpty()) args.put("rootDir", input.path("rootDir").asText());
        JsonNode r = call(ctx, "import", args);
        if (!r.path("deployable").asBoolean(false))
            throw new TaskContext.Fail("IMPORT_UNSUPPORTED", r.path("unsupportedReason").asText("暂不支持部署这个项目"));
        String kind = r.path("projectKind").asText(vite ? "vite" : "static");
        String framework = r.path("framework").asText(app.framework());
        jdbc.sql("update app set project_kind = ?, framework = ? where id = ?").params(kind, framework, app.id()).update();
        ArrayNode notes = Json.M.createArrayNode();
        String prebuiltHint = input.hasNonNull("prebuiltDir")
                ? "\n\n压缩包里有已经构建好的 " + input.path("prebuiltDir").asText() + "/，可以重新导入并选择直接部署这个目录（不需要安装依赖和构建）。" : "";
        if ("vite".equals(kind)) {
            phase(ctx, "RUNNING", "正在安装依赖", 30);
            JsonNode ins = call(ctx, "install", Json.obj());
            ins.path("notes").forEach(notes::add);
            if (ins.has("ok") && !ins.path("ok").asBoolean())
                throw new TaskContext.Fail("INSTALL_FAILED", "安装依赖失败：" + ins.path("log").asText(ins.path("detail").asText("")) + prebuiltHint);
        }
        adaptImportedUploads(ctx, app);
        phase(ctx, "VERIFYING", "正在构建与校验", 60);
        JsonNode v = verify(ctx, kind);
        v.path("notes").forEach(notes::add);
        if (!v.path("ok").asBoolean(false)) throw new TaskContext.Fail("BUILD_FAILED", "构建或校验失败：" + failedSummary(v) + prebuiltHint);
        app = apps.findById(app.id()).orElseThrow();
        VersionRow ver = commit(ctx, app, "导入代码并部署", "import", false);
        if ("vite".equals(kind)) saveDeps(app.id(), ctx.workspace);
        phase(ctx, "COMMITTING", props.publish().reviewRequired() ? "正在准备预览" : "正在部署", 95);
        if (!props.publish().reviewRequired()) {
            versionService.publishInternal(app.id(), ver.id());
        }
        jdbc.sql("update app set visible = true, phase = 'ready', updated_at = now() where id = ?").param(app.id()).update();
        ObjectNode result = Json.obj().put("framework", framework).put("projectKind", kind);
        result.set("notes", notes);
        succeed(ctx, ver.id(), result);
    }

    /** Agent Skill 技能包导入流程：安全解包保留 SKILL.md + scripts/references → 提交 V1 → 直接进入技能工作台并可供「技能」挂载与发布。 */
    private void runSkillImport(TaskContext ctx, AppRow app, JsonNode input, Path archive) throws Exception {
        phase(ctx, "RUNNING", "正在解包并校验技能包", 25);
        var imp = props.importer();
        var limits = new com.tcl.csot.zhiye.service.importer.ImportInspector.Limits(
                imp.maxUploadBytes(), imp.maxFiles(), imp.maxUnpackedBytes(), imp.maxFileBytes());
        String rootDir = input.path("rootDir").asText("");
        int extracted = com.tcl.csot.zhiye.service.importer.ImportInspector.extractZipToDir(archive, ctx.workspace, rootDir, limits);
        events.emit(ctx.id(), "tool", Map.of("id", "skill-unpack", "name", "import", "summary", "导入 Agent Skill 技能包 · " + extracted + " 个文件", "state", "end", "ok", true));
        jdbc.sql("update app set project_kind = 'skill', type = ?, framework = 'Agent Skill' where id = ?")
                .params(Catalog.SKILL_TYPE, app.id()).update();
        app = apps.findById(app.id()).orElseThrow();
        phase(ctx, "COMMITTING", "正在保存技能包版本", 85);
        VersionRow ver = commit(ctx, app, "导入 Agent Skill 技能包", "import", false);
        jdbc.sql("update app set visible = true, phase = 'ready', updated_at = now() where id = ?").param(app.id()).update();
        ObjectNode result = Json.obj()
                .put("framework", "Agent Skill")
                .put("projectKind", "skill");
        succeed(ctx, ver.id(), result);
    }

    /** 无页面 Python / Node.js 脚本导入流程：安全解包（单文件或 ZIP）→ 提交 V1 → 直接进入工作台「在线运行」。 */
    private void runScriptImport(TaskContext ctx, AppRow app, JsonNode input, Path archive) throws Exception {
        phase(ctx, "RUNNING", "正在解包并校验脚本项目", 25);
        String format = input.path("format").asText("zip");
        int extracted;
        if ("script".equals(format)) {
            String rawName = input.path("fileName").asText("main.py").replace('\\', '/');
            String safeName = Path.of(rawName).getFileName().toString();
            if (safeName.isBlank() || safeName.contains("..")) safeName = "main.py";
            Files.copy(archive, ctx.workspace.resolve(safeName), StandardCopyOption.REPLACE_EXISTING);
            extracted = 1;
        } else {
            var imp = props.importer();
            var limits = new com.tcl.csot.zhiye.service.importer.ImportInspector.Limits(
                    imp.maxUploadBytes(), imp.maxFiles(), imp.maxUnpackedBytes(), imp.maxFileBytes());
            String rootDir = input.path("rootDir").asText("");
            extracted = com.tcl.csot.zhiye.service.importer.ImportInspector.extractZipToDir(archive, ctx.workspace, rootDir, limits);
        }
        events.emit(ctx.id(), "tool", Map.of("id", "script-unpack", "name", "import", "summary", "导入无页面脚本 · " + extracted + " 个文件", "state", "end", "ok", true));
        jdbc.sql("update app set project_kind = 'script' where id = ?").param(app.id()).update();
        app = apps.findById(app.id()).orElseThrow();
        phase(ctx, "COMMITTING", "正在保存脚本版本", 85);
        VersionRow ver = commit(ctx, app, "导入无页面脚本", "import", false);
        jdbc.sql("update app set visible = true, phase = 'ready', updated_at = now() where id = ?").param(app.id()).update();
        ObjectNode result = Json.obj()
                .put("framework", app.framework() == null ? "Python / Node.js 脚本" : app.framework())
                .put("projectKind", "script");
        succeed(ctx, ver.id(), result);
    }

    /** 单体后端 / 前后端一体应用导入流程：安全解包 → 提交 V1 → 自动编译构建并启动托管实例。 */
    private void runServiceImport(TaskContext ctx, AppRow app, JsonNode input, Path archive) throws Exception {
        if (monolithService == null) throw new TaskContext.Fail("SERVICE_DISABLED", "当前环境未启用单体后端托管服务");
        phase(ctx, "RUNNING", "正在解包并识别单体应用", 15);
        String format = input.path("format").asText("zip");
        int extracted;
        if ("script".equals(format)) {
            String rawName = input.path("fileName").asText("main.py").replace('\\', '/');
            String safeName = Path.of(rawName).getFileName().toString();
            if (safeName.isBlank() || safeName.contains("..")) safeName = "main.py";
            Files.copy(archive, ctx.workspace.resolve(safeName), StandardCopyOption.REPLACE_EXISTING);
            extracted = 1;
        } else {
            var imp = props.importer();
            var limits = new com.tcl.csot.zhiye.service.importer.ImportInspector.Limits(
                    imp.maxUploadBytes(), imp.maxFiles(), imp.maxUnpackedBytes(), imp.maxFileBytes());
            String rootDir = input.path("rootDir").asText("");
            extracted = com.tcl.csot.zhiye.service.importer.ImportInspector.extractZipToDir(archive, ctx.workspace, rootDir, limits);
        }
        events.emit(ctx.id(), "tool", Map.of("id", "svc-unpack", "name", "import", "summary", "解包单体项目 · " + extracted + " 个文件", "state", "end", "ok", true));

        jdbc.sql("update app set project_kind = 'service' where id = ?").param(app.id()).update();
        app = apps.findById(app.id()).orElseThrow();
        adaptImportedUploads(ctx, app);
        VersionRow ver = commit(ctx, app, "导入单体项目并部署", "import", false);

        phase(ctx, "VERIFYING", "正在构建并启动单体服务", 55);
        com.tcl.csot.zhiye.service.runtime.MonolithServiceManager.ServiceRow svc = null;
        String deployError = null;
        try {
            svc = monolithService.initializeAndDeploy(app, ver);
        } catch (Exception e) {
            deployError = e.getMessage();
            svc = monolithService.find(app.id()).orElse(null);
            log.warn("单体应用首次启动未就绪（保留源码 V1 供用户在「服务托管」补全环境变量或命令）app={}: {}", app.id(), deployError);
        }
        String fw = svc != null && svc.framework() != null ? svc.framework() : app.framework();
        String rt = svc != null && svc.runtime() != null ? svc.runtime() : "service";
        if (deployError == null) {
            events.emit(ctx.id(), "tool", Map.of("id", "svc-deploy", "name", "deploy",
                    "summary", "单体服务启动就绪（" + fw + "）", "state", "end", "ok", true));
            if (!props.publish().reviewRequired()) {
                phase(ctx, "COMMITTING", "正在上线网关路由", 95);
                versionService.publishInternal(app.id(), ver.id());
            } else {
                phase(ctx, "COMMITTING", "预览实例已就绪（正式发布需审核）", 95);
            }
        } else {
            events.emit(ctx.id(), "tool", Map.of("id", "svc-deploy", "name", "deploy",
                    "summary", "源码已导入为 V1，但首次启动未就绪，请前往「服务托管」配置环境变量/数据库或启动命令后重新部署",
                    "detail", deployError, "state", "end", "ok", false));
            String shortErr = deployError.length() > 600 ? deployError.substring(0, 600) + "…" : deployError;
            messages.insert(app.id(), "assistant",
                    "源码已导入保存为 **V1**，但首次启动未就绪：\n\n```\n" + shortErr
                            + "\n```\n\n请切换到右上角 **「服务托管」** 面板，按需补充环境变量（如 `STORAGE=sqlite`、密钥等）、开启独立 PostgreSQL Schema 或调整构建/启动命令后，点击 **「重新部署」** 即可上线。",
                    null, ctx.id(), "ok");
        }
        jdbc.sql("update app set visible = true, phase = 'ready', framework = ?, updated_at = now() where id = ?")
                .params(fw, app.id()).update();
        ObjectNode result = Json.obj()
                .put("framework", fw)
                .put("projectKind", "service")
                .put("runtime", rt)
                .put("status", deployError == null ? "running" : "failed")
                .put("deployPending", deployError != null);
        succeed(ctx, ver.id(), result);
    }

    // ================= 公共步骤 =================
    private String baseCommit(AppRow app, String baseVersionId) throws Exception {
        if (baseVersionId != null) {
            Optional<VersionRow> v = versions.find(baseVersionId);
            if (v.isPresent()) return v.get().gitCommit();
        }
        return git.head(app.id()).map(GitService.CommitResult::commit).orElse(null);
    }

    private void prepareWorkspace(TaskContext ctx, AppRow app, String commit) throws Exception {
        ctx.workspace = props.runtimePath().resolve("workspaces/" + ctx.id());
        ctx.agentDir = props.runtimePath().resolve("agents/" + ctx.id());
        GitService.deleteRecursively(ctx.workspace);
        git.checkout(app.id(), commit, ctx.workspace, app.projectKind());
        signals.setWorkspace(ctx.id(), ctx.workspace);
        Files.createDirectories(ctx.agentDir);
        // Phase 2：优先复用持久化活体工作区里已安装的热依赖层（包含通过 install_package 扩展的包）
        boolean warmLinked = liveWorkspace != null && liveWorkspace.attachWarmDepsToTask(app.id(), ctx.workspace);
        if (!warmLinked && app.isTemplateLike()) {
            // React 模板和 Vue 模板各有一份预装依赖缓存，工作区的 node_modules 链接过去
            boolean vue = app.isVue();
            Path nm = props.runtimePath().resolve(vue ? "vue-template-cache/node_modules" : "template-cache/node_modules");
            Path link = ctx.workspace.resolve("node_modules");
            if (Files.isDirectory(nm) && !Files.exists(link, LinkOption.NOFOLLOW_LINKS)) Files.createSymbolicLink(link, nm);
            syncTemplateDeps(ctx.workspace.resolve("package.json"), props.rootPath().resolve(vue ? "packages/vue-template/package.json" : "packages/app-template/package.json"));
        } else if ("vite".equals(app.projectKind())) {
            ensureViteNodeModules(ctx.workspace, app.id());
        } else if (app.isService() && Files.isRegularFile(ctx.workspace.resolve("package.json")) && Files.isRegularFile(ctx.workspace.resolve("server/index.mjs"))) {
            Path nm = props.runtimePath().resolve("fullstack-template-cache/node_modules");
            Path link = ctx.workspace.resolve("node_modules");
            if (Files.isDirectory(nm) && !Files.exists(link, LinkOption.NOFOLLOW_LINKS)) Files.createSymbolicLink(link, nm);
        } else if (app.isService() && Files.isRegularFile(ctx.workspace.resolve("frontend/package.json"))) {
            Path nm = props.runtimePath().resolve("vue-template-cache/node_modules");
            Path link = ctx.workspace.resolve("frontend/node_modules");
            if (Files.isDirectory(nm) && !Files.exists(link, LinkOption.NOFOLLOW_LINKS)) Files.createSymbolicLink(link, nm);
        }
    }

    private Path depsDir(String appId) { return props.runtimePath().resolve("deps/" + appId); }

    /** 为 vite 项目确保工作区存在 node_modules（优先复用已保存依赖，否则按 package.json 回退链接模板依赖缓存）。 */
    void ensureViteNodeModules(Path workspace, String appId) throws java.io.IOException {
        if (workspace == null) return;
        Path target = workspace.resolve("node_modules");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return;
        Path saved = appId == null ? null : depsDir(appId).resolve("node_modules");
        if (saved != null && Files.isDirectory(saved, LinkOption.NOFOLLOW_LINKS)) {
            linkTree(saved, target);
            return;
        }
        // 当 service 降级为 vite 且尚无 deps/{appId}/node_modules 时，按 package.json 回退链接模板依赖缓存
        boolean looksVue = false;
        try {
            Path pkg = workspace.resolve("package.json");
            if (Files.isRegularFile(pkg)) {
                String pkgText = Files.readString(pkg, java.nio.charset.StandardCharsets.UTF_8);
                looksVue = pkgText.contains("\"vue\"") || pkgText.contains("@vitejs/plugin-vue");
            }
        } catch (Exception ignored) {}
        Path fallbackNm = props.runtimePath().resolve(looksVue ? "vue-template-cache/node_modules" : "template-cache/node_modules");
        if (Files.isDirectory(fallbackNm)) Files.createSymbolicLink(target, fallbackNm);
    }

    private void saveDeps(String appId, Path workspace) {
        Path nm = workspace.resolve("node_modules");
        if (!Files.isDirectory(nm, LinkOption.NOFOLLOW_LINKS)) return;
        try {
            Path dir = depsDir(appId);
            GitService.deleteRecursively(dir);
            Files.createDirectories(dir);
            Files.move(nm, dir.resolve("node_modules"));
        } catch (Exception e) {
            log.warn("保存导入项目的依赖失败 app={}: {}", appId, e.toString());
        }
    }

    static void linkTree(Path src, Path dst) throws java.io.IOException {
        Files.walkFileTree(src, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes a) throws java.io.IOException {
                Files.createDirectories(dst.resolve(src.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path f, java.nio.file.attribute.BasicFileAttributes a) throws java.io.IOException {
                Path t = dst.resolve(src.relativize(f).toString());
                if (a.isSymbolicLink()) Files.createSymbolicLink(t, Files.readSymbolicLink(f));
                else if (a.isRegularFile()) {
                    try { Files.createLink(t, f); } catch (java.io.IOException | UnsupportedOperationException e) { Files.copy(f, t, StandardCopyOption.COPY_ATTRIBUTES); }
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static boolean syncTemplateDeps(Path pkg, Path templatePkg) throws Exception {
        if (!Files.isRegularFile(pkg) || !Files.isRegularFile(templatePkg)) return false;
        ObjectNode cur = (ObjectNode) Json.M.readTree(pkg.toFile());
        JsonNode tpl = Json.M.readTree(templatePkg.toFile());
        boolean changed = false;
        for (String sec : List.of("dependencies", "devDependencies")) {
            JsonNode want = tpl.path(sec);
            if (!want.isObject()) continue;
            ObjectNode have = cur.path(sec).isObject() ? (ObjectNode) cur.get(sec) : cur.putObject(sec);
            for (var it = want.fields(); it.hasNext(); ) {
                var e = it.next();
                if (!have.has(e.getKey())) { have.set(e.getKey(), e.getValue()); changed = true; }
            }
        }
        if (!changed) return false;
        var printer = new com.fasterxml.jackson.core.util.DefaultPrettyPrinter()
                .withSeparators(com.fasterxml.jackson.core.util.Separators.createDefaultInstance()
                        .withObjectFieldValueSpacing(com.fasterxml.jackson.core.util.Separators.Spacing.AFTER))
                .withArrayIndenter(com.fasterxml.jackson.core.util.DefaultIndenter.SYSTEM_LINEFEED_INSTANCE);
        Files.writeString(pkg, Json.M.writer(printer).writeValueAsString(cur).replace("\r\n", "\n") + "\n");
        return true;
    }

    /** 计划阶段带上应用素材（图片走多模态、文档提取文字）；读不到就不带，不影响出计划 */
    private List<com.tcl.csot.zhiye.service.chat.AskAttachments.Attached> planAttachments(AppRow app) {
        if (app.assetIds() == null || app.assetIds().isEmpty()) return List.of();
        try {
            return attachments.load(app.workspaceId(), app.assetIds());
        } catch (Exception e) {
            log.warn("计划阶段读取素材失败 app={}：{}", app.id(), e.getMessage());
            return List.of();
        }
    }

    private List<String> assetPaths(TaskContext ctx, AppRow app, List<String> assetIds) {
        List<String> out = new ArrayList<>();
        String dir = assetDir(app);
        for (String id : assetIds == null ? List.<String>of() : assetIds) {
            jdbc.sql("select name from asset where id = ? and workspace_id = ?").params(id, app.workspaceId()).query(String.class).optional().ifPresent(n -> {
                String safe = safeName(n);
                out.add(dir + safe);
                if (ctx == null || ctx.workspace == null) return;
                String stem = assetStem(safe);
                String parsedRel = dir + stem + "-parsed.md";
                if (Files.isRegularFile(ctx.workspace.resolve(parsedRel))) {
                    out.add(parsedRel);
                }
                Path mediaDir = ctx.workspace.resolve(dir + stem + "-media");
                if (Files.isDirectory(mediaDir)) {
                    try (var stream = Files.list(mediaDir)) {
                        stream.filter(Files::isRegularFile)
                                .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                                .forEach(p -> out.add(dir + stem + "-media/" + p.getFileName()));
                    } catch (Exception ignored) { }
                }
                Path unpackedDir = ctx.workspace.resolve(dir + stem + "-unpacked");
                if (Files.isDirectory(unpackedDir)) {
                    try (var stream = Files.walk(unpackedDir, 6)) {
                        stream.filter(Files::isRegularFile)
                                .sorted(Comparator.comparing(p -> unpackedDir.relativize(p).toString()))
                                .limit(40)
                                .forEach(p -> out.add(dir + stem + "-unpacked/" + unpackedDir.relativize(p).toString().replace('\\', '/')));
                    } catch (Exception ignored) { }
                }
            });
        }
        return out;
    }

    static String assetDir(AppRow app) {
        if (app.isSkill()) return "references/assets/";
        if ("static".equals(app.projectKind())) return "assets/";
        return "public/assets/";
    }

    public static String safeName(String n) {
        String s = n.replaceAll("[\\\\/:*?\"<>|\\s]+", "-");
        return s.isBlank() ? "asset" : s;
    }

    static String assetStem(String safeName) {
        int dot = safeName.lastIndexOf('.');
        String stem = dot > 0 ? safeName.substring(0, dot) : safeName;
        return stem.isBlank() ? "document" : stem;
    }

    private void copyAssets(TaskContext ctx, AppRow app, List<String> assetIds) throws Exception {
        if (assetIds == null) return;
        String dir = assetDir(app);
        for (String id : assetIds) {
            var row = jdbc.sql("select name, mime, object_key from asset where id = ? and workspace_id = ?")
                    .params(id, app.workspaceId())
                    .query((rs, i) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)}).optional();
            if (row.isEmpty()) continue;
            String origName = row.get()[0];
            String mime = row.get()[1];
            String objectKey = row.get()[2];
            String safe = safeName(origName);
            Path target = ctx.workspace.resolve(dir + safe);
            Files.createDirectories(target.getParent());
            var bytesOpt = store.getBytes(objectKey);
            if (bytesOpt.isEmpty()) continue;
            byte[] data = bytesOpt.get();
            Files.write(target, data);
            unpackDocumentAsset(ctx.workspace, dir, safe, origName, mime, data, app.isSkill());
        }
    }

    /**
     * 对二进制文档素材（.docx / .pdf / .pptx）自动生成可读 Markdown（*-parsed.md），
     * 并将 Word 内嵌图片全部解压到 *-media/ 目录，使编码智能体可直接 read 文档并嵌入原图。
     */
    public static void unpackDocumentAsset(Path workspace, String dir, String safeName, String origName, String mime, byte[] data, boolean skill) {
        String lower = safeName.toLowerCase(Locale.ROOT);
        String stem = assetStem(safeName);
        try {
            if (com.tcl.csot.zhiye.util.EncryptedDocs.isEncryptedContainer(data)) {
                String md = "# " + origName + "\n\n> " + com.tcl.csot.zhiye.util.EncryptedDocs.encryptedHint(origName) + "\n";
                Files.writeString(workspace.resolve(dir + stem + "-parsed.md"), md, java.nio.charset.StandardCharsets.UTF_8);
                return;
            }
            if (lower.endsWith(".docx") || (mime != null && mime.toLowerCase(Locale.ROOT).contains("wordprocessingml.document"))) {
                String mediaRelDir = dir + stem + "-media/";
                String linkPrefix = skill ? ("./" + stem + "-media/") : ("./" + mediaRelDir.replaceFirst("^public/", ""));
                var res = com.tcl.csot.zhiye.service.chat.DocxExtractor.extract(data, linkPrefix);
                if (!res.images().isEmpty()) {
                    Path mediaDir = workspace.resolve(mediaRelDir);
                    Files.createDirectories(mediaDir);
                    for (var img : res.images()) {
                        Files.write(mediaDir.resolve(img.filename()), img.bytes());
                    }
                }
                StringBuilder md = new StringBuilder();
                md.append("# ").append(origName).append("\n\n");
                if (res.notice() != null && !res.notice().isBlank()) {
                    md.append("> ").append(res.notice()).append("\n\n");
                }
                if (!res.images().isEmpty()) {
                    md.append("> 本文档共提取出 ").append(res.images().size()).append(" 张内嵌图片，已全部解压至 `")
                            .append(mediaRelDir).append("`，正文中的图片路径可直接用于 HTML `<img>` 标签。\n\n");
                }
                if (res.markdown() != null && !res.markdown().isBlank()) {
                    md.append(res.markdown()).append('\n');
                }
                if (res.hasContent() || res.notice() != null) {
                    Files.writeString(workspace.resolve(dir + stem + "-parsed.md"), md.toString(), java.nio.charset.StandardCharsets.UTF_8);
                }
            } else if (lower.endsWith(".pdf") || lower.endsWith(".pptx") || "application/pdf".equalsIgnoreCase(mime)) {
                String extracted = com.tcl.csot.zhiye.service.chat.AskAttachments.extract(origName, mime, data);
                if (extracted != null && !extracted.isBlank()) {
                    String md = "# " + origName + "\n\n" + extracted + "\n";
                    Files.writeString(workspace.resolve(dir + stem + "-parsed.md"), md, java.nio.charset.StandardCharsets.UTF_8);
                }
            } else if (lower.endsWith(".zip") || "application/zip".equalsIgnoreCase(mime) || "application/x-zip-compressed".equalsIgnoreCase(mime)) {
                unpackZipAsset(workspace, dir, stem, origName, data);
            }
        } catch (Exception e) {
            log.warn("自动解包文档素材失败 {}：{}", origName, e.getMessage());
        }
    }

    /** 安全解压用户作为参考附件上传的 .zip 到 <dir><stem>-unpacked/ 并生成索引 Markdown（严防 Zip-Slip 与 Zip-Bomb）。 */
    private static void unpackZipAsset(Path workspace, String dir, String stem, String origName, byte[] data) throws Exception {
        try {
            unpackZipAssetWithCharset(workspace, dir, stem, origName, data, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException gbkFallback) {
            unpackZipAssetWithCharset(workspace, dir, stem, origName, data, java.nio.charset.Charset.forName("GBK"));
        }
    }

    private static void unpackZipAssetWithCharset(Path workspace, String dir, String stem, String origName, byte[] data,
                                                  java.nio.charset.Charset cs) throws Exception {
        String unpackRel = dir + stem + "-unpacked/";
        Path unpackDir = workspace.resolve(unpackRel).normalize();
        List<String> extracted = new ArrayList<>();
        long totalBytes = 0;
        final int maxFiles = 300;
        final long maxTotalBytes = 100L * 1024 * 1024;
        final long maxSingleFile = 20L * 1024 * 1024;

        try (var zin = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(data), cs)) {
            java.util.zip.ZipEntry entry;
            int seen = 0;
            while ((entry = zin.getNextEntry()) != null && seen++ < 2000 && extracted.size() < maxFiles) {
                if (entry.isDirectory()) continue;
                String norm = com.tcl.csot.zhiye.service.chat.AskAttachments.safeZipEntryPath(entry.getName());
                if (norm == null) continue;
                Path dest = unpackDir.resolve(norm).normalize();
                if (!dest.startsWith(unpackDir)) continue;
                long remaining = Math.min(maxSingleFile, maxTotalBytes - totalBytes);
                if (remaining <= 0) break;
                byte[] fileBytes = com.tcl.csot.zhiye.service.chat.AskAttachments.readZipEntryBounded(zin, remaining);
                if (fileBytes == null) continue;
                totalBytes += fileBytes.length;
                Files.createDirectories(dest.getParent());
                Files.write(dest, fileBytes);
                extracted.add(unpackRel + norm);
            }
        }
        if (!extracted.isEmpty()) {
            StringBuilder md = new StringBuilder();
            md.append("# ").append(origName).append("（ZIP 压缩包已自动解包）\n\n");
            md.append("> 共安全解压 ").append(extracted.size()).append(" 个文件至 `").append(unpackRel)
                    .append("`，可直接读取、解析或引用其中的图片、数据与参考代码。\n\n");
            for (String p : extracted) md.append("- `").append(p).append("`\n");
            Files.writeString(workspace.resolve(dir + stem + "-parsed.md"), md.toString(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private void startRunner(TaskContext ctx, boolean allowNet) throws Exception {
        ctx.checkCancelled();
        signals.setWorkspace(ctx.id(), ctx.workspace);
        // 令牌只在任务进行中有效（结束即失效）；任务可以多次「继续」，总时长不固定，有效期给足
        String token = tokens.issue(ctx.id(), Duration.ofHours(24));
        String gw = props.llm().gatewayUrl();
        if (gw == null || gw.isBlank()) gw = port.selfBase() + "/llm/v1";
        long startedMs = System.currentTimeMillis();
        String sbxId = clusterSandbox == null ? null : clusterSandbox.registerCreating(ctx.task, allowNet);
        ctx.sandboxId = sbxId;
        try {
            ctx.runner = sandbox.start(new SandboxProvider.Spec(ctx.id(), ctx.workspace, ctx.agentDir, allowNet, gw, token,
                    taskService.logFile(ctx.id()), ev -> onRunnerEvent(ctx, ev)));
            long dur = System.currentTimeMillis() - startedMs;
            if (metrics != null) metrics.recordSandboxStart(dur, true);
            if (clusterSandbox != null && sbxId != null) {
                clusterSandbox.markReady(sbxId, ctx.task, ctx.runner, (int) Math.max(0L, dur));
            }
        } catch (Exception e) {
            long dur = System.currentTimeMillis() - startedMs;
            if (metrics != null) metrics.recordSandboxStart(dur, false);
            if (clusterSandbox != null && sbxId != null) {
                clusterSandbox.markFailed(sbxId, ctx.task, e.getMessage());
            }
            if (platformLogs != null) {
                platformLogs.error("sandbox", "SANDBOX_START_FAILED", ctx.task.workspaceId(), null, ctx.task.appId(), ctx.id(),
                        null, (int) Math.max(0L, dur), "沙箱启动失败：" + e.getMessage(),
                        com.tcl.csot.zhiye.service.ops.PlatformLogService.stackTrace(e), Map.of());
            }
            throw new TaskContext.Fail("SANDBOX_FAILED", "沙箱启动失败：" + e.getMessage());
        }
        if (ctx.cancelRequested) {
            ctx.runner.kill();
            if (clusterSandbox != null && sbxId != null) clusterSandbox.markClosed(sbxId, ctx.task, "cancelled_before_run");
            throw new TaskContext.Cancelled();
        }
    }

    private JsonNode call(TaskContext ctx, String cmd, ObjectNode args) throws Exception {
        ctx.checkCancelled();
        Duration remaining = Duration.between(Instant.now(), ctx.deadline);
        if (remaining.isNegative() || remaining.isZero()) throw timeout();
        Duration timeout = "prompt".equals(cmd) || "verify".equals(cmd) || "install".equals(cmd) ? remaining
                : Duration.ofSeconds(Math.min(remaining.toSeconds(), props.runner().commandTimeoutSeconds()));
        ctx.currentCommand = cmd;
        try {
            return ctx.runner.call(cmd, args, timeout);
        } catch (RunnerException.CommandFailed e) {
            if (isCancelPending(ctx)) throw new TaskContext.Cancelled();
            throw new TaskContext.Fail(e.code(), e.getMessage());
        } catch (RunnerException e) {
            if (isCancelPending(ctx)) throw new TaskContext.Cancelled();
            if (Instant.now().isAfter(ctx.deadline)) throw timeout();
            throw new TaskContext.Fail("RUNNER_ERROR", "执行环境出错：" + e.getMessage());
        } finally {
            ctx.currentCommand = null;
            flushText(ctx, true);
        }
    }

    /** 运行一轮 agent，返回 agent 的总结 */
    private String prompt(TaskContext ctx, String text) throws Exception {
        JsonNode r;
        try {
            r = call(ctx, "prompt", Json.obj().put("text", text));
        } catch (TaskContext.Fail f) {
            if (isCancelPending(ctx)) throw new TaskContext.Cancelled();
            if ("MODEL_ERROR".equals(f.code) || "BUDGET_EXCEEDED".equals(f.code) || "PROVIDER_QUOTA".equals(f.code)) throw modelFailure(ctx, f.code, f.getMessage());
            throw f;
        }
        ctx.turns += r.path("turns").asInt(0);
        if (isCancelPending(ctx)) throw new TaskContext.Cancelled();
        if (r.path("aborted").asBoolean(false)) {
            if (isCancelPending(ctx)) throw new TaskContext.Cancelled();
            throw new TaskContext.Fail("MODEL_ERROR", "agent 被中断");
        }
        JsonNode err = r.get("error");
        if (err != null && !err.isNull()) {
            if (isCancelPending(ctx)) throw new TaskContext.Cancelled();
            String msg = err.isTextual() ? err.asText() : err.path("message").asText("模型调用失败");
            String code = err.isObject() ? err.path("code").asText("MODEL_ERROR") : "MODEL_ERROR";
            if ("TURN_LIMIT".equals(code) || msg.startsWith("超过最大轮数")) {
                if (props.task().continueCheckpointEnabled()) {
                    return prompt(ctx, Prompts.keepGoing(awaitContinue(ctx)));
                }
                throw new TaskContext.Fail("PAUSED",
                        "本次任务已连续执行 " + ctx.turns + " 步达到单次步数上限（" + props.task().maxAgentTurns()
                                + " 步），已自动暂停并保留当前进度；如需继续完善，点「重试」即可接着做。");
            }
            throw modelFailure(ctx, code, msg);
        }
        ctx.checkCancelled();
        return r.path("text").asText("");
    }

    /**
     * 每做 maxAgentTurns 步停一下：发「要继续吗？」确认卡，等用户点「继续」或在输入框里说话（说的话当作补充要求一起带上）。
     * 「先到这里」或长时间没人回应：任务暂停为 PAUSED，已做的部分保留，重试会接着做。
     */
    private String awaitContinue(TaskContext ctx) throws Exception {
        ctx.checkCancelled();
        flushText(ctx, true);
        var wait = new java.util.concurrent.CompletableFuture<java.util.Optional<String>>();
        String id = "continue-" + (++ctx.continues);
        synchronized (ctx) {
            ctx.continueWait = wait;
            ctx.pendingConfirmId = id;
            ctx.pendingConfirmKind = "continue";
        }
        ObjectNode p = Json.obj().put("id", id).put("kind", "continue").put("state", "pending")
                .put("title", "已经连续做了 " + ctx.turns + " 步，还没做完，要继续吗？")
                .put("reason", "已做的部分都保留着。点「继续」，或者直接在输入框里说「继续」（也可以顺便补充要求），AI 会接着刚才的进度做。")
                .put("acceptLabel", "继续").put("declineLabel", "先到这里");
        List<String> progressItems = continueProgressItems(ctx.id());
        if (!progressItems.isEmpty()) {
            var arr = p.putArray("items");
            progressItems.forEach(arr::add);
        }
        events.emit(ctx.id(), "confirm", p);
        events.status(ctx.id(), "RUNNING", "等你确认是否继续", tasks.findById(ctx.id()).map(TaskRow::progress).orElse(50));
        java.util.Optional<String> answer;
        String state;
        try {
            answer = wait.get(Math.max(1, props.task().continueWaitMinutes()), java.util.concurrent.TimeUnit.MINUTES);
            state = answer == null ? "declined" : "accepted";
        } catch (java.util.concurrent.TimeoutException e) {
            answer = null;
            state = "timeout";
        } finally {
            synchronized (ctx) {
                ctx.continueWait = null;
                if (id.equals(ctx.pendingConfirmId)) ctx.pendingConfirmId = null;
                ctx.pendingConfirmKind = null;
            }
        }
        events.emit(ctx.id(), "confirm", Json.obj().put("id", id).put("kind", "continue").put("state", state));
        ctx.checkCancelled();
        if ("timeout".equals(state))
            throw new TaskContext.Fail("PAUSED", "等了 " + props.task().continueWaitMinutes() + " 分钟没有收到「继续」，先暂停在这里。已做的部分都保留着，点「重试」会接着做。");
        if (answer == null) throw new TaskContext.Fail("PAUSED", "按你的选择先停在这里。已做的部分都保留着，想接着做时点「重试」。");
        ctx.deadline = Instant.now().plus(Duration.ofMinutes(props.task().maxDurationMinutes()));
        events.status(ctx.id(), "RUNNING", "AI 正在继续编写", tasks.findById(ctx.id()).map(TaskRow::progress).orElse(50));
        return answer.orElse("");
    }

    /** 从 task.todos 提取本段已完成/进行中摘要，放在「继续」确认卡上帮助用户判断是否继续。 */
    private List<String> continueProgressItems(String taskId) {
        String raw = jdbc.sql("select todos::text from task where id = ?").param(taskId).query(String.class).optional().orElse(null);
        if (raw == null || raw.isBlank()) return List.of();
        JsonNode todos = Json.read(raw);
        if (!todos.isArray() || todos.isEmpty()) return List.of();
        List<String> done = new ArrayList<>();
        List<String> doing = new ArrayList<>();
        for (JsonNode item : todos) {
            String text = item.path("content").asText("").trim();
            if (text.isEmpty()) continue;
            String st = item.path("status").asText("");
            if ("completed".equals(st)) done.add(text);
            else if ("in_progress".equals(st)) doing.add(text);
        }
        List<String> out = new ArrayList<>();
        out.add("当前进度：已完成 " + done.size() + " / " + todos.size() + " 项待办");
        for (int i = Math.max(0, done.size() - 2); i < done.size(); i++) out.add("已完成：" + done.get(i));
        if (!doing.isEmpty()) out.add("正在做：" + doing.get(0));
        return out;
    }

    private TaskContext.Fail timeout() {
        return new TaskContext.Fail("TIMEOUT", "本次任务运行超过了 " + props.task().maxDurationMinutes() + " 分钟还没结束（执行环境可能卡住了）。已做的部分都保留着，点「重试」会接着做。");
    }

    private TaskContext.Fail modelFailure(TaskContext ctx, String code, String detail) {
        // 每分钟限流（TPM/RPM）：临时限流，进度已留检查点，稍后重试接着做
        if ("PROVIDER_RATE_LIMIT".equals(code)) {
            return new TaskContext.Fail("PROVIDER_RATE_LIMIT", QuotaText.rateLimited() + "已做的部分都保留着，点「重试」会接着做。");
        }
        // 额度用完（五星AI岛个人额度或供应商配额）：进度已留检查点，额度恢复后重试会接着做
        if ("PROVIDER_QUOTA".equals(code) || "BUDGET_EXCEEDED".equals(code)) {
            String msg = detail != null && detail.startsWith("你在五星AI岛") ? detail : QuotaText.exhausted(router.fivestar(), detail);
            return new TaskContext.Fail("PROVIDER_QUOTA", msg + (router.fivestar() ? "已做的部分都保留着，额度恢复后点「重试」会接着做。" : ""));
        }
        // 取不到模型路由（未登录、五星AI岛不可用、没有配置模型）：原样告诉用户
        if ("MODEL_ROUTE".equals(code)) return new TaskContext.Fail("MODEL_ROUTE", detail);
        return new TaskContext.Fail("MODEL_ERROR", "模型服务暂不可用，请稍后重试" + (detail == null || detail.isBlank() ? "" : "（" + truncate(detail, 200) + "）"));
    }

    /** 编码代理刚通过 verify_app 且之后未再改文件、且所需构建产物已就绪时，直接复用校验结果；若仅缺 dist-publish，快速补构 publishOnly。 */
    private boolean canReuseAgentVerifyWithPublishFallback(TaskContext ctx, AppRow app) throws Exception {
        if (!ctx.freshVerifyOk || faults.buildError()) return false;
        if (app.noPreview() || app.isService()) return true;
        Path dist = ctx.workspace == null ? null : ctx.workspace.resolve(".zhiye");
        if (dist == null) return false;
        boolean previewReady = Files.isRegularFile(dist.resolve("dist-preview/index.html"));
        if (!previewReady) return false;
        boolean publishReady = Files.isRegularFile(dist.resolve("dist-publish/index.html"));
        if (publishReady) return true;
        // 中间 verify_app 跳过 dist-publish 时，仅补跑 publishOnly 构建，避免重复 tsc/preview/smoke
        try {
            JsonNode pubRes = call(ctx, "verify", Json.obj().put("projectKind", app.projectKind()).put("publishOnly", true));
            boolean ok = pubRes != null && pubRes.path("ok").asBoolean(false)
                    && Files.isRegularFile(dist.resolve("dist-publish/index.html"));
            if (ok && ctx.freshVerifyChecks != null) {
                ctx.freshVerifyChecks = mergePublishOnlyChecks(ctx.freshVerifyChecks, pubRes.path("checks"));
            }
            return ok;
        } catch (TaskContext.Cancelled c) {
            throw c;
        } catch (Exception e) {
            log.warn("任务 {} publishOnly 补构失败，回退全量校验：{}", ctx.id(), e.getMessage());
            return false;
        }
    }

    /** publishOnly 补打 dist-publish 成功后，将中间 verify_app 留下的「构建/生成发布版 skipped」项更新为真实通过状态。 */
    static ArrayNode mergePublishOnlyChecks(JsonNode prevChecks, JsonNode pubChecks) {
        ArrayNode merged = Json.M.createArrayNode();
        Map<String, JsonNode> completedPub = new LinkedHashMap<>();
        if (pubChecks != null && pubChecks.isArray()) {
            for (JsonNode pc : pubChecks) {
                if (pc.isObject() && !pc.path("skipped").asBoolean(false) && pc.path("ok").asBoolean(false)) {
                    String n = pc.path("name").asText("").trim();
                    if (!n.isEmpty()) completedPub.put(n, pc);
                }
            }
        }
        if (prevChecks != null && prevChecks.isArray()) {
            for (JsonNode c : prevChecks) {
                if (c.isObject() && c.path("skipped").asBoolean(false)) {
                    String name = c.path("name").asText("").trim();
                    JsonNode replacement = completedPub.get(name);
                    if (replacement != null) {
                        merged.add(replacement.deepCopy());
                        continue;
                    }
                    if ("构建发布版".equals(name) || "生成发布版".equals(name)) {
                        merged.addObject().put("name", name).put("ok", true).put("detail", "");
                        continue;
                    }
                }
                merged.add(c.deepCopy());
            }
        }
        return merged;
    }

    private JsonNode verify(TaskContext ctx, String projectKind) throws Exception {
        return verifyInternal(ctx, null, -1, projectKind, false);
    }

    private JsonNode verifyWithCloudChecks(TaskContext ctx, AppRow app, int round, String projectKind) throws Exception {
        return verifyInternal(ctx, app, round, projectKind, true);
    }

    private JsonNode verifyInternal(TaskContext ctx, AppRow app, int round, String projectKind, boolean includeCloudChecks) throws Exception {
        JsonNode v;
        try {
            v = call(ctx, "verify", Json.obj().put("projectKind", projectKind));
        } catch (TaskContext.Fail f) {
            if (!"RUNNER_ERROR".equals(f.code) && !"TIMEOUT".equals(f.code)) {
                ObjectNode n = Json.obj();
                n.put("ok", false);
                n.putArray("checks").addObject().put("name", "构建").put("ok", false).put("detail", f.getMessage());
                v = n;
            } else throw f;
        }
        if (faults.buildError()) {
            ObjectNode n = Json.obj();
            n.put("ok", false);
            ArrayNode checks = n.putArray("checks");
            checks.addObject().put("name", "类型检查").put("ok", true).put("detail", "");
            checks.addObject().put("name", "构建").put("ok", false).put("detail", "构建失败：注入的构建故障（开发环境故障开关 build=error）");
            v = n;
        }
        ArrayNode checks = v.path("checks").isArray() ? (ArrayNode) v.get("checks") : Json.M.createArrayNode();
        String shot = extractAndStripScreenshot(checks);
        String shotUrl = shot == null ? null : persistScreenshotBase64(ctx, shot);
        if (round == 0 && shot != null && app != null && props.task().visualCritiqueEnabled()
                && (app.isTemplateLike() || app.isService() || "static".equals(app.projectKind()))
                && visualCritique != null && v.path("ok").asBoolean(false)) {
            Optional<String> issue = visualCritique.review(ctx.id(), app, shot);
            if (issue.isPresent()) {
                if (v.isObject()) ((ObjectNode) v).put("ok", false);
                checks.addObject().put("name", "视觉自查").put("ok", false).put("detail", issue.get());
            } else {
                checks.addObject().put("name", "视觉自查").put("ok", true).put("detail", "");
            }
        }
        if (includeCloudChecks) {
            v = withFunctionCheck(ctx, withSchemaCheck(ctx, v));
        }
        Map<String, Object> verifyPayload = new LinkedHashMap<>();
        verifyPayload.put("checks", v.path("checks").isArray() ? v.get("checks") : checks);
        if (shotUrl != null) verifyPayload.put("imageUrl", shotUrl);
        events.emit(ctx.id(), "verify", verifyPayload);
        return v;
    }

    private static String extractAndStripScreenshot(ArrayNode checks) {
        String shot = null;
        for (JsonNode c : checks) {
            if (c.isObject() && c.has("screenshot")) {
                if (shot == null && c.get("screenshot").isTextual()) shot = c.get("screenshot").asText();
                ((ObjectNode) c).remove("screenshot");
            }
        }
        return shot;
    }

    /** 校验通过后的一行结论：通过的检查名称拼在一起，跳过项单独列出。 */
    private static String checkSummary(JsonNode checks) {
        if (checks == null || !checks.isArray()) return "";
        StringBuilder ok = new StringBuilder();
        StringBuilder skipped = new StringBuilder();
        for (JsonNode c : checks) {
            String name = c.path("name").asText("").trim();
            if (name.isEmpty()) continue;
            if (c.path("skipped").asBoolean(false)) {
                if (!skipped.isEmpty()) skipped.append('、');
                skipped.append(name);
            } else if (c.path("ok").asBoolean(false)) {
                if (!ok.isEmpty()) ok.append('、');
                ok.append(name);
            }
        }
        if (ok.isEmpty() && skipped.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("检查：");
        if (!ok.isEmpty()) sb.append(ok).append("均通过");
        if (!skipped.isEmpty()) {
            if (!ok.isEmpty()) sb.append("；");
            sb.append(skipped).append("已跳过");
        }
        return sb.toString();
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.tcl.csot.zhiye.service.cloud.CloudService cloud;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private VisualCritiqueService visualCritique;

    @org.springframework.beans.factory.annotation.Autowired
    private com.tcl.csot.zhiye.service.cloud.FunctionService functions;

    /** 工作区里有 functions/*.ts 时：逐个加载，确认能编译并有默认导出（不执行处理函数） */
    private JsonNode withFunctionCheck(TaskContext ctx, JsonNode v) {
        Path dir = ctx.workspace == null ? null : ctx.workspace.resolve("functions");
        if (dir == null || !Files.isDirectory(dir) || !functions.available()) return v;
        List<String> errors = new ArrayList<>();
        int n = 0;
        try (var s = Files.list(dir)) {
            for (Path f : s.sorted().toList()) {
                String file = f.getFileName().toString();
                if (!file.endsWith(".ts") || file.endsWith(".d.ts")) continue;
                String name = file.substring(0, file.length() - 3);
                n++;
                if (!com.tcl.csot.zhiye.service.cloud.FunctionService.NAME.matcher(name).matches()) { errors.add(file + "：文件名只能用小写字母、数字、- 和 _"); continue; }
                String err = functions.check(name, Files.readString(f));
                if (err != null) errors.add(file + "：" + err);
            }
        } catch (Exception e) {
            errors.add("读取 functions/ 失败：" + e.getMessage());
        }
        if (n == 0 && errors.isEmpty()) return v;
        com.fasterxml.jackson.databind.node.ObjectNode out = v.deepCopy();
        com.fasterxml.jackson.databind.node.ArrayNode checks = out.has("checks") && out.get("checks").isArray()
                ? (com.fasterxml.jackson.databind.node.ArrayNode) out.get("checks") : out.putArray("checks");
        com.fasterxml.jackson.databind.node.ObjectNode c = checks.addObject().put("name", "云函数").put("ok", errors.isEmpty());
        if (!errors.isEmpty()) {
            c.put("detail", String.join("；", errors));
            out.put("ok", false);
        }
        return out;
    }

    /** 工作区里有 cloud/schema.sql 时，平台不接受的写法当作一项校验失败，交给 agent 修 */
    private JsonNode withSchemaCheck(TaskContext ctx, JsonNode v) {
        Path f = ctx.workspace == null ? null : ctx.workspace.resolve("cloud/schema.sql");
        if (f == null || !Files.isRegularFile(f)) return v;
        String err;
        Path pf = ctx.workspace.resolve("cloud/policies.json");
        try { err = com.tcl.csot.zhiye.service.cloud.CloudService.checkSchema(Files.readString(f), Files.isRegularFile(pf) ? Files.readString(pf) : null); }
        catch (Exception e) { err = "读取 cloud/schema.sql 失败：" + e.getMessage(); }
        com.fasterxml.jackson.databind.node.ObjectNode out = v.deepCopy();
        com.fasterxml.jackson.databind.node.ArrayNode checks = out.has("checks") && out.get("checks").isArray()
                ? (com.fasterxml.jackson.databind.node.ArrayNode) out.get("checks") : out.putArray("checks");
        com.fasterxml.jackson.databind.node.ObjectNode c = checks.addObject().put("name", "云数据库表结构").put("ok", err == null);
        if (err != null) {
            c.put("detail", err + (err.contains("policies.json") ? "" : "（只允许 create table / alter table add column / create index，类型用 text/int/bigint/real/boolean/date/timestamp/jsonb）"));
            out.put("ok", false);
        }
        return out;
    }

    static final String CLOUD_OFF_NOTE = "**注意：这一版用到了云数据库，但云服务现在是关闭的**，页面读写数据会报错。到「云服务」里重新启用后，会按 `cloud/schema.sql` 自动建表。";

    /** 提示插在 [[next]] 那一行前面（[[next]] 必须留在最后一行） */
    static String withNoteBeforeNext(String summary, String note) {
        java.util.regex.Matcher m = NEXT_LINE.matcher(summary);
        if (!m.find()) return summary + "\n\n" + note;
        return summary.substring(0, m.start()).stripTrailing() + "\n\n" + note + "\n\n" + summary.substring(m.start()).trim();
    }

    /**
     * 已启用云服务的应用：任务成功后按新版本的 cloud/schema.sql 补建表和列，不用再手动「重新启用」。
     * 新版本带了 schema.sql 但云服务没开（例如生成中被用户关掉了）：不建表，返回一句提示给回复，避免回复说「已存到云端」而实际读写都报错。
     */
    private String applyCloudSchema(TaskContext ctx, AppRow app) {
        if (cloud == null || app.isSkill()) return null;
        if (!cloud.isOn(app.id()))
            return ctx.workspace != null && Files.isRegularFile(ctx.workspace.resolve("cloud/schema.sql")) ? CLOUD_OFF_NOTE : null;
        try {
            int n = cloud.applySchema(app.id());
            if (n >= 0) {
                List<String> tnames = cloud.tables(app.id()).stream().map(m -> String.valueOf(m.get("name"))).toList();
                events.emit(ctx.id(), "tool", Map.of("id", "cloud-schema", "name", "cloud",
                        "summary", "更新云数据库表结构 · " + n + " 张表",
                        "detail", "同步表：" + String.join(", ", tnames),
                        "state", "end", "ok", true));
            }
        } catch (Exception e) {
            log.warn("任务 {} 应用云表结构失败：{}", ctx.id(), e.getMessage());
            events.emit(ctx.id(), "tool", Map.of("id", "cloud-schema", "name", "cloud",
                    "summary", "更新云数据库表结构失败：" + e.getMessage(),
                    "detail", com.tcl.csot.zhiye.service.ops.PlatformLogService.stackTrace(e),
                    "state", "end", "ok", false));
            return "⚠️ 云数据库表结构更新失败（已自动回滚，未产生半迁移状态）：" + e.getMessage() + "。请修正 `cloud/schema.sql` 后重试。";
        }
        return null;
    }

    /** 取最近几次版本演进摘要（跨任务保留演进轨迹） */
    private List<RepoMap.VersionNote> recentVersions(String appId) {
        return jdbc.sql("select number, source, title from version where app_id = ? order by number desc limit 3")
                .param(appId)
                .query((rs, i) -> new RepoMap.VersionNote(rs.getInt("number"), rs.getString("source"), rs.getString("title")))
                .list();
    }

    /**
     * 取上一个成功任务之后、本次修改之前的最近几条工作台问答（task_id 为空），避免「先讨论再按讨论改」断片：
     * 1) 锚点只看 SUCCEEDED 任务（避免中间失败/停止任务把最新讨论切掉）；
     * 2) 预算从最新消息往旧消息倒推分配，确保刚敲定的修改决策绝不被旧讨论挤掉；
     * 3) 跳过与本次触发指令完全重复的那条用户消息，减少冗余。
     */
    public String recentWorkbenchQa(String appId, TaskRow current) {
        if (current == null || current.createdAt() == null) return "";
        Instant after = jdbc.sql(
                        "select max(coalesce(finished_at, created_at)) as ts from task where app_id = ? and id <> ? and status = 'SUCCEEDED' and created_at <= ?")
                .params(appId, current.id(), java.sql.Timestamp.from(current.createdAt()))
                .query((rs, i) -> Db.ts(rs, "ts")).optional().orElse(null);
        List<MessageRepository.MessageRow> rows = (after == null
                ? jdbc.sql("select id, app_id, role, content, status, created_at from message where app_id = ? and task_id is null and status = 'ok' and role in ('user','assistant') and created_at <= ? order by created_at desc, id desc limit 12")
                        .params(appId, java.sql.Timestamp.from(current.createdAt()))
                : jdbc.sql("select id, app_id, role, content, status, created_at from message where app_id = ? and task_id is null and status = 'ok' and role in ('user','assistant') and created_at > ? and created_at <= ? order by created_at desc, id desc limit 12")
                        .params(appId, java.sql.Timestamp.from(after), java.sql.Timestamp.from(current.createdAt())))
                .query((rs, i) -> new MessageRepository.MessageRow(rs.getString("id"), rs.getString("app_id"), rs.getString("role"), rs.getString("content"),
                        null, null, rs.getString("status"), Db.ts(rs, "created_at"), null, null, false))
                .list();
        String curRaw = current.input() == null ? "" : current.input().path("rawUserContent").asText("").trim();
        String curContent = current.input() == null ? "" : current.input().path("content").asText("").trim();
        return formatRecentWorkbenchQa(rows, curRaw, curContent);
    }

    static String formatRecentWorkbenchQa(List<MessageRepository.MessageRow> rowsNewestFirst, String curRaw, String curContent) {
        if (rowsNewestFirst == null || rowsNewestFirst.isEmpty()) return "";
        String normRaw = com.tcl.csot.zhiye.service.conversation.ConversationService.stripEcosystemBlock(curRaw == null ? "" : curRaw).trim();
        String normCur = com.tcl.csot.zhiye.service.conversation.ConversationService.stripEcosystemBlock(curContent == null ? "" : curContent).trim();
        int remaining = 3600;
        List<String> selectedNewestFirst = new ArrayList<>();
        boolean skippedTriggeringUser = false;
        for (MessageRepository.MessageRow m : rowsNewestFirst) {
            String content = m.content() == null ? "" : m.content().trim();
            if (content.isEmpty()) continue;
            if (!skippedTriggeringUser && "user".equals(m.role())) {
                String normMsg = com.tcl.csot.zhiye.service.conversation.ConversationService.stripEcosystemBlock(content).trim();
                if ((!normRaw.isEmpty() && normMsg.equals(normRaw))
                        || (!normCur.isEmpty() && normMsg.equals(normCur))) {
                    skippedTriggeringUser = true;
                    continue;
                }
            }
            int capLimit = Math.min(1000, remaining - 12);
            if (capLimit <= 40) break;
            String body = com.tcl.csot.zhiye.service.chat.AskService.cap(content, capLimit);
            if (body.length() < content.length()) body += "…";
            String line = "- " + ("assistant".equals(m.role()) ? "助手" : "用户") + "：" + body + "\n";
            if (line.length() > remaining) break;
            selectedNewestFirst.add(line);
            remaining -= line.length();
        }
        if (selectedNewestFirst.isEmpty()) return "";
        Collections.reverse(selectedNewestFirst);
        StringBuilder sb = new StringBuilder("\n\n## 工作台最近讨论记录（先问答后修改，供参考）\n");
        for (String line : selectedNewestFirst) sb.append(line);
        return sb.toString();
    }

    private static final java.util.regex.Pattern NEXT_LINE = java.util.regex.Pattern.compile("(?m)^\\s*\\[\\[next\\]\\].*$");

    /** 正文 + 检查结果（含自动修复说明）+ 末尾一行 [[next]]；正文里模型自己写的「检查结果」小节去掉，以系统校验为准 */
    static String composeSummary(String summary, List<String> fixes, String checkLine) {
        java.util.regex.Matcher m = NEXT_LINE.matcher(summary);
        String next = null;
        while (m.find()) next = m.group().trim();
        for (String f : fixes) {
            java.util.regex.Matcher fm = NEXT_LINE.matcher(f);
            while (fm.find()) next = fm.group().trim();
        }
        String body = NEXT_LINE.matcher(summary).replaceAll("")
                .replaceAll("(?ms)^#{2,4}\\s*检查结果\\s*$.*?(?=^#{2,4}\\s|\\z)", "").trim();
        StringBuilder sb = new StringBuilder(body);
        StringBuilder check = new StringBuilder();
        if (!checkLine.isEmpty()) check.append(checkLine.replaceFirst("^检查：", ""));
        if (!fixes.isEmpty()) {
            if (!check.isEmpty()) check.append("。");
            check.append("中途校验未通过 ").append(fixes.size()).append(" 次，已自动修复：");
            String last = NEXT_LINE.matcher(fixes.get(fixes.size() - 1)).replaceAll("").trim().replaceAll("\\s*\\n+\\s*", " ");
            check.append(last.length() > 200 ? last.substring(0, 200) + "…" : last);
        }
        if (!check.isEmpty()) sb.append("\n\n### 检查结果\n").append(check);
        if (next != null) sb.append("\n\n").append(next);
        return sb.toString();
    }

    private static String failedSummary(JsonNode v) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode c : v.path("checks")) {
            if (c.path("ok").asBoolean(true)) continue;
            sb.append(c.path("name").asText()).append("：").append(truncate(c.path("detail").asText(""), 300)).append("；");
        }
        return sb.isEmpty() ? "未知错误" : sb.toString();
    }

    static String truncate(String s, int n) { return s == null ? "" : s.length() > n ? s.substring(0, n) + "…" : s; }

    /**
     * 对话修改的第一步：先把草稿（手动修改）写回源码、校验并保存成独立的版本（source=visual），再清空草稿。
     * 失败时任务直接失败、草稿保留、AI 不开始。返回按 locMap 改写后的元素上下文。
     */
    private JsonNode saveManualFirst(TaskContext ctx, AppRow app, JsonNode patches, JsonNode elementContext) throws Exception {
        phase(ctx, "RUNNING", "正在保存你的手动修改", 10);
        JsonNode r;
        try {
            r = applyVisual(ctx, app, patches);
            phase(ctx, "VERIFYING", "正在检查你的手动修改", 14);
            JsonNode v = verify(ctx, app.projectKind());
            if (!v.path("ok").asBoolean(false)) throw new TaskContext.Fail("VERIFY_FAILED", "检查没有通过：" + failedSummary(v));
        } catch (TaskContext.Fail f) {
            String reason = f.getMessage().replaceFirst("^可视化编辑没能写回源码：", "").replaceAll("[；。]+$", "");
            throw new TaskContext.Fail("MANUAL_SAVE_FAILED", "你的手动修改没能保存：" + reason + "。AI 修改没有开始，手动修改仍保留在草稿中。");
        }
        VersionRow mv = commit(ctx, app, "可视化编辑 · " + patches.size() + " 处修改", "visual", true, "visual");
        ctx.draftApplied = true;
        ctx.manualVersionNumber = mv.number();
        events.emit(ctx.id(), "agent_text", Map.of("delta", "已把你的手动修改保存为 V" + mv.number() + "。\n"));

        // 元素上下文：手动修改可能让行号偏移，按 runner 返回的 locMap 改写；被删除的元素明确告诉 agent
        JsonNode remapped = elementContext;
        if (elementContext != null && !elementContext.isNull()) {
            ObjectNode ec = elementContext.deepCopy();
            String loc = ec.path("loc").asText();
            JsonNode locMap = r.path("locMap");
            if (locMap.has(loc)) {
                if (locMap.get(loc).isNull()) ec.put("removedByDraft", true);
                else ec.put("loc", locMap.get(loc).asText());
            }
            for (JsonNode p : patches)
                if (loc.equals(p.path("loc").asText()) && p.path("removed").asBoolean(false) && !p.has("index")) ec.put("removedByDraft", true);
            remapped = ec;
        }
        // 记进任务输入：重试 / 继续从这个手动修改版本开始，且不再重复写回草稿
        ObjectNode newInput = ctx.task.input().deepCopy();
        newInput.remove("draftPatches");
        newInput.put("manualVersionId", mv.id());
        newInput.put("manualVersionNumber", mv.number());
        if (remapped != null && !remapped.isNull()) newInput.set("elementContext", remapped);
        jdbc.sql("update task set input = ?::jsonb where id = ?").params(Json.write(newInput), ctx.id()).update();
        return remapped;
    }

    private VersionRow commit(TaskContext ctx, AppRow app, String title, String source, boolean clearDraft) throws Exception {
        return commit(ctx, app, title, source, clearDraft, "main");
    }

    private VersionRow commit(TaskContext ctx, AppRow app, String title, String source, boolean clearDraft, String stage) throws Exception {
        phase(ctx, "COMMITTING", "visual".equals(stage) ? "正在保存你的手动修改" : "正在保存版本", "visual".equals(stage) ? 18 : 90);
        GitService.CommitResult c = git.commitWorkspace(app.id(), ctx.workspace, title + "\n\nPallas 任务 " + ctx.id(), ctx.id());
        VersionRow ver;
        if (app.noPreview() || app.isService()) { // 技能包、脚本和单体后端项目没有静态前端构建产物，版本不关联 build
            ver = versionService.createForTask(app.id(), ctx.id(), stage, title, source, c.commit(), c.tree(), null, clearDraft);
        } else {
            Path dist = ctx.workspace.resolve(".zhiye");
            VersionRepository.BuildRow build;
            try {
                build = versionService.ensureBuild(app.id(), c.tree(), dist.resolve("dist-preview"), dist.resolve("dist-publish"), app.visualEditable());
            } catch (IllegalStateException e) {
                throw new TaskContext.Fail("BUILD_MISSING", e.getMessage());
            }
            ver = versionService.createForTask(app.id(), ctx.id(), stage, title, source, c.commit(), c.tree(), build.id(), clearDraft);
        }
        if ("main".equals(stage)) {
            ctx.committedVersionId = ver.id();
            ctx.committedVersionNumber = ver.number();
        }
        return ver;
    }

    // ================= runner 事件 → TaskEvent =================
    private void onRunnerEvent(TaskContext ctx, JsonNode ev) {
        if (clusterSandbox != null && ctx.sandboxId != null) clusterSandbox.touchActivity(ctx.sandboxId);
        String type = ev.path("type").asText();
        if (!"thinking".equals(type) && !"thinking_end".equals(type)) endThinking(ctx, null);
        switch (type) {
            case "thinking" -> thinking(ctx, ev.path("text").asText(""));
            case "thinking_end" -> endThinking(ctx, ev.hasNonNull("durationMs") ? ev.get("durationMs").asLong() : null);
            case "agent_text" -> {
                synchronized (ctx.textBuf) { ctx.textBuf.append(ev.path("delta").asText("")); }
                flushText(ctx, false);
            }
            case "tool" -> {
                flushText(ctx, true);
                String toolName = ev.path("name").asText();
                String toolState = ev.path("state").asText();
                if ("verify_app".equals(toolName) && "end".equals(toolState)) {
                    boolean ok = ev.path("ok").asBoolean(false) && ev.path("detail").path("ok").asBoolean(false);
                    ctx.freshVerifyOk = ok;
                    ctx.freshVerifyChecks = ok && ev.path("detail").has("checks") ? ev.path("detail").get("checks") : null;
                } else if ("end".equals(toolState) && shouldInvalidateFreshVerify(toolName, ev.path("summary").asText(""), ev.path("detail"))) {
                    ctx.freshVerifyOk = false;
                    ctx.freshVerifyChecks = null;
                }
                ObjectNode p = Json.obj();
                p.put("id", ev.path("id").asText());
                p.put("name", toolName);
                p.put("summary", ev.path("summary").asText());
                p.put("state", toolState);
                if (ev.has("ok")) p.set("ok", ev.get("ok"));
                if (ev.hasNonNull("detail")) {
                    JsonNode sanitized = persistToolScreenshot(ctx, ev.get("detail"));
                    capDetail(p, sanitized);
                }
                events.emit(ctx.id(), "tool", p);
                if ("end".equals(toolState) && ev.path("ok").asBoolean(true)) {
                    maybeTriggerDraftPreview(ctx, toolName);
                }
            }
            case "draft_ready" -> emitDraftPreview(ctx);
            case "confirm" -> { flushText(ctx, true); onConfirmEvent(ctx, ev); }
            case "todo" -> {
                flushText(ctx, true);
                ArrayNode items = ev.path("items").isArray() ? (ArrayNode) ev.get("items").deepCopy() : Json.M.createArrayNode();
                // 防止空列表清空已有待办栏导致界面待办突然消失
                if (items.isEmpty() && ctx.currentTodos != null && !ctx.currentTodos.isEmpty()) break;
                ctx.currentTodos = items;
                jdbc.sql("update task set todos = ?::jsonb where id = ?").params(Json.write(items), ctx.id()).update();
                events.emit(ctx.id(), "todo", Map.of("items", items));
                syncProgressFromTodos(ctx, items);
            }
            case "steer_applied" -> emitSteerApplied(
                    ctx.id(),
                    ev.path("steerId").asText(""),
                    ev.path("text").asText(""),
                    ev.path("status").asText("applied"));
            case "log" -> events.emit(ctx.id(), "log", Map.of("line", ev.path("line").asText()));
            case "turn" -> {
                int n = ev.path("n").asInt(0);
                if ("RUNNING".equals(tasks.status(ctx.id()))) {
                    boolean hasTodos = ctx.currentTodos != null && !ctx.currentTodos.isEmpty();
                    int candidate = hasTodos ? Math.min(72, ctx.lastProgress + (n % 2 == 0 ? 1 : 0)) : Math.min(68, 20 + n * 4);
                    advanceRunningProgress(ctx, candidate);
                }
            }
            default -> events.emit(ctx.id(), "log", Map.of("line", ev.toString()));
        }
    }

    private static final Set<String> READ_ONLY_BASH_BINS = Set.of(
            "ls", "cat", "head", "tail", "grep", "rg", "egrep", "fgrep", "find",
            "wc", "pwd", "stat", "file", "tree", "sort", "uniq", "cut", "tr", "echo", "diff", "which");
    private static final Set<String> READ_ONLY_GIT_SUBCMDS = Set.of(
            "status", "diff", "log", "show", "branch", "ls-files", "rev-parse", "shortlog");

    /** 判断某次工具调用是否会污染已通过的 verify_app 构建产物（只读 bash 与更新 docs/PROJECT_NOTES.md 不使其失效）。 */
    static boolean shouldInvalidateFreshVerify(String toolName, String summary, JsonNode detail) {
        if (toolName == null) return false;
        if ("install_package".equals(toolName) || "enable_cloud".equals(toolName)) return true;
        if ("write".equals(toolName) || "edit".equals(toolName) || "multi_edit".equals(toolName)) {
            String path = detail != null ? detail.path("path").asText("").trim() : "";
            String norm = path.replace('\\', '/').replaceFirst("^\\./", "");
            if ("docs/PROJECT_NOTES.md".equals(norm)) return false;
            if (norm.isEmpty() && summary != null && summary.contains("docs/PROJECT_NOTES.md")) return false;
            return true;
        }
        if ("bash".equals(toolName)) {
            String cmd = detail != null ? detail.path("command").asText("").trim() : "";
            if (cmd.isEmpty() && summary != null) {
                cmd = summary.replaceFirst("^(?:执行命令|运行)[：:\\s]*", "").trim();
            }
            return !isReadOnlyBashCommand(cmd);
        }
        return false;
    }

    /** 严格判定 bash 命令是否为纯只读检查（禁止重定向、命令拼接、命令替换与写操作）。 */
    static boolean isReadOnlyBashCommand(String rawCmd) {
        if (rawCmd == null || rawCmd.isBlank()) return false;
        String cmd = rawCmd.trim();
        // 任何重定向、多命令分隔、命令替换、换行均视为非纯只读
        if (cmd.contains(">") || cmd.contains(";") || cmd.contains("&&") || cmd.contains("||")
                || cmd.contains("$(") || cmd.contains("`") || cmd.contains("\n") || cmd.contains("\r")) {
            return false;
        }
        String[] segments = cmd.split("\\|");
        for (String seg : segments) {
            String s = seg.trim();
            if (s.isEmpty()) return false;
            String[] toks = s.split("\\s+");
            String bin = toks[0];
            if (bin.contains("/")) bin = bin.substring(bin.lastIndexOf('/') + 1);
            if ("git".equals(bin)) {
                int idx = 1;
                while (idx < toks.length && toks[idx].startsWith("-")) {
                    // 跳过如 -C <dir> 的单参数选项
                    if ("-C".equals(toks[idx]) || "--git-dir".equals(toks[idx]) || "--work-tree".equals(toks[idx])) idx += 2;
                    else idx++;
                }
                if (idx >= toks.length || !READ_ONLY_GIT_SUBCMDS.contains(toks[idx])) return false;
                if ("branch".equals(toks[idx])) {
                    for (int k = idx + 1; k < toks.length; k++) {
                        if (toks[k].equals("-d") || toks[k].equals("-D") || toks[k].equals("-m") || toks[k].equals("-M")) return false;
                    }
                }
                continue;
            }
            if (!READ_ONLY_BASH_BINS.contains(bin)) return false;
            if ("find".equals(bin)) {
                for (int k = 1; k < toks.length; k++) {
                    if (toks[k].equals("-exec") || toks[k].equals("-execdir") || toks[k].equals("-delete") || toks[k].equals("-ok")) return false;
                }
            }
        }
        return true;
    }

    /** 按待办项完成比例实时推进 RUNNING 进度（15%～72% 严格单调递增），确保进度数字与待办完全一致。 */
    private void syncProgressFromTodos(TaskContext ctx, ArrayNode items) {
        if (items == null || items.isEmpty() || !"RUNNING".equals(tasks.status(ctx.id()))) return;
        int total = items.size();
        int done = 0;
        int inProgress = 0;
        for (JsonNode it : items) {
            String st = it.path("status").asText("");
            if ("completed".equals(st)) done++;
            else if ("in_progress".equals(st)) inProgress++;
        }
        double ratio = Math.min(1.0, (done + (inProgress > 0 ? 0.35 : 0.0)) / total);
        int candidate = 15 + (int) Math.round(57.0 * ratio);
        advanceRunningProgress(ctx, Math.min(72, candidate));
    }

    private void advanceRunningProgress(TaskContext ctx, int candidate) {
        int next = Math.max(ctx.lastProgress, Math.min(95, candidate));
        if (next <= ctx.lastProgress) return;
        ctx.lastProgress = next;
        jdbc.sql("update task set progress = greatest(progress, ?) where id = ? and status = 'RUNNING'")
                .params(next, ctx.id()).update();
        events.status(ctx.id(), "RUNNING", ctx.lastPhaseLabel, next);
    }

    /** 后端校验打回修复时同步补一条系统待办，避免界面出现「待办全勾完却仍在继续改代码测试」的割裂感。 */
    private void appendOrUpdateSystemTodo(TaskContext ctx, String content, String status) {
        ArrayNode items = ctx.currentTodos == null ? Json.M.createArrayNode() : (ArrayNode) ctx.currentTodos.deepCopy();
        if (items.isEmpty()) return;
        boolean found = false;
        for (JsonNode it : items) {
            if (it instanceof ObjectNode o) {
                if (content.equals(o.path("content").asText(""))) {
                    o.put("status", status);
                    found = true;
                } else if ("in_progress".equals(status) && "in_progress".equals(o.path("status").asText(""))) {
                    o.put("status", "completed");
                }
            }
        }
        if (!found) {
            items.addObject().put("content", content).put("status", status);
        }
        ctx.currentTodos = items;
        jdbc.sql("update task set todos = ?::jsonb where id = ?").params(Json.write(items), ctx.id()).update();
        events.emit(ctx.id(), "todo", Map.of("items", items));
    }

    private void completeSystemTodo(TaskContext ctx, String content) {
        if (ctx.currentTodos == null || ctx.currentTodos.isEmpty()) return;
        ArrayNode items = (ArrayNode) ctx.currentTodos.deepCopy();
        boolean changed = false;
        for (JsonNode it : items) {
            if (it instanceof ObjectNode o && content.equals(o.path("content").asText("")) && !"completed".equals(o.path("status").asText(""))) {
                o.put("status", "completed");
                changed = true;
            }
        }
        if (!changed) return;
        ctx.currentTodos = items;
        jdbc.sql("update task set todos = ?::jsonb where id = ?").params(Json.write(items), ctx.id()).update();
        events.emit(ctx.id(), "todo", Map.of("items", items));
    }

    /** 将 screenshot / verify_app 工具返回的内嵌截图 base64 落盘到 ObjectStore，替换为轻量 imageUrl 避免撑爆事件表。 */
    private JsonNode persistToolScreenshot(TaskContext ctx, JsonNode detail) {
        if (detail == null || !detail.isObject()) return detail;
        String keyField = detail.hasNonNull("imageBase64") ? "imageBase64"
                : detail.hasNonNull("screenshotBase64") ? "screenshotBase64" : null;
        if (keyField == null) return detail;
        ObjectNode copy = detail.deepCopy();
        String b64 = copy.path(keyField).asText("");
        copy.remove("imageBase64");
        copy.remove("screenshotBase64");
        copy.remove("mimeType");
        copy.remove("screenshotMime");
        String shotUrl = persistScreenshotBase64(ctx, b64);
        if (shotUrl != null) copy.put("imageUrl", shotUrl);
        return copy;
    }

    private String persistScreenshotBase64(TaskContext ctx, String b64) {
        if (b64 == null || b64.isBlank()) return null;
        try {
            byte[] bytes = Base64.getDecoder().decode(b64);
            if (bytes.length > 0 && bytes.length <= 4 * 1024 * 1024) {
                String shotId = com.tcl.csot.zhiye.util.Ids.newId("sh");
                store.put("task-shots/" + ctx.id() + "/" + shotId + ".jpg", bytes);
                return "/api/tasks/" + ctx.id() + "/shots/" + shotId;
            }
        } catch (Exception e) {
            log.debug("保存任务截图失败 task={}：{}", ctx.id(), e.getMessage());
        }
        return null;
    }

    /**
     * 方案 A 实时草稿预览：
     * - 纯静态 HTML 写完即秒刷；
     * - React/Vue 应用在沙箱 runner 内由 LiveDraftBuilder 异步单飞增量构建并原子切换 .zhiye/dist-live 后发出 draft_ready 事件（兼容 Local/OpenSandbox/K8s）；
     * - verify_app / screenshot 产出 .zhiye/dist-preview 或 .zhiye/dist-shot 后同步推送刷新。
     */
    private void maybeTriggerDraftPreview(TaskContext ctx, String toolName) {
        if (ctx.draftToken == null || ctx.workspace == null || ctx.cancelRequested) return;
        String kind = ctx.projectKind == null ? "template" : ctx.projectKind;
        boolean fileEdit = "write".equals(toolName) || "edit".equals(toolName) || "multi_edit".equals(toolName);
        boolean verified = "verify_app".equals(toolName) || "screenshot".equals(toolName);
        if (!fileEdit && !verified) return;

        if ("static".equals(kind)) {
            if (!Files.isRegularFile(ctx.workspace.resolve("index.html"))) return;
            long now = System.currentTimeMillis();
            if (!verified && now - ctx.lastDraftEmitMs < 1000) return;
            ctx.lastDraftEmitMs = now;
            emitDraftPreview(ctx);
            return;
        }
        if (!"template".equals(kind) && !"vue".equals(kind) && !"vite".equals(kind)) return;
        if (verified) {
            if (Files.isRegularFile(ctx.workspace.resolve(".zhiye/dist-preview/index.html"))
                    || Files.isRegularFile(ctx.workspace.resolve(".zhiye/dist-shot/index.html"))) {
                emitDraftPreview(ctx);
            }
        }
    }

    private void emitDraftPreview(TaskContext ctx) {
        if (ctx.cancelRequested || ctx.draftToken == null) return;
        int rev = ++ctx.draftPreviewRev;
        String url = "/api/tasks/" + ctx.id() + "/draft-preview/" + ctx.draftToken + "/";
        events.emit(ctx.id(), "draft_preview", Map.of("url", url, "rev", rev));
    }

    static final int THINKING_MAX_CHARS = 200_000;

    /** 思考块：第一段文字时建一行事件，之后原地追加（每 500ms 写一次库），增量实时推给 SSE */
    private void thinking(TaskContext ctx, String chunk) {
        if (chunk.isEmpty()) return;
        synchronized (ctx.thinking) {
            long now = System.currentTimeMillis();
            if (ctx.thinkingSeq == 0) {
                flushText(ctx, true);
                ctx.thinking.setLength(0);
                ctx.thinkingStart = now;
                ctx.thinkingSeq = events.emit(ctx.id(), "thinking", thinkingPayload("", false, null));
                ctx.thinkingFlushed = now;
                ctx.thinkingPersistedLen = 0;
            }
            if (ctx.thinking.length() >= THINKING_MAX_CHARS) return;
            int offset = ctx.thinking.length();
            ctx.thinking.append(chunk);
            events.thinkingDelta(ctx.id(), new TaskEvents.ThinkingDelta(ctx.thinkingSeq, offset, chunk));
            if (now - ctx.thinkingFlushed > 500) {
                events.updatePayload(ctx.id(), ctx.thinkingSeq, thinkingPayload(ctx.thinking.toString(), false, null));
                ctx.thinkingFlushed = now;
                ctx.thinkingPersistedLen = ctx.thinking.length();
            }
        }
    }

    private void endThinking(TaskContext ctx, Long durationMs) {
        synchronized (ctx.thinking) {
            if (ctx.thinkingSeq == 0) return;
            long d = durationMs != null ? durationMs : System.currentTimeMillis() - ctx.thinkingStart;
            int blockSeq = ctx.thinkingSeq;
            events.updatePayload(ctx.id(), blockSeq, thinkingPayload(ctx.thinking.toString(), true, d));
            events.endLiveThinking(ctx.id(), blockSeq);
            ctx.thinkingSeq = 0;
            ctx.thinking.setLength(0);
            events.emit(ctx.id(), "thinking_end", Map.of("blockSeq", blockSeq, "durationMs", d));
        }
    }

    static String verifyPhaseLabel(String projectKind) {
        if (projectKind == null) return "正在校验：类型检查、构建、冒烟测试";
        return switch (projectKind) {
            case "skill" -> "正在校验：技能规范、引用与安全检查";
            case "script" -> "正在校验：脚本入口、README 与语法检查";
            case "static" -> "正在校验：入口文件、语法与冒烟测试";
            case "service" -> "正在校验：编译打包、服务启动与健康探活";
            default -> "正在校验：类型检查、构建、冒烟测试";
        };
    }

    private static ObjectNode thinkingPayload(String text, boolean done, Long durationMs) {
        ObjectNode p = Json.obj();
        p.put("text", text);
        p.put("done", done);
        if (durationMs != null) p.put("durationMs", durationMs);
        return p;
    }

    static final int DETAIL_MAX_BYTES = 16 * 1024;

    /** 工具结果详情最多存 16 KB：文字截断，结构化内容超限时改成截断后的 JSON 文本 */
    static void capDetail(ObjectNode p, JsonNode detail) {
        String json = Json.write(detail);
        if (json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= DETAIL_MAX_BYTES) { p.set("detail", detail); return; }
        if (detail.isTextual()) p.put("detail", utf8Prefix(detail.asText(), DETAIL_MAX_BYTES - 64));
        else if (detail.isObject()) {
            ObjectNode d = detail.deepCopy();
            // 先截断对象里最长的文字字段
            String longest = null;
            int max = 0;
            for (var it = d.fields(); it.hasNext(); ) {
                var e = it.next();
                if (e.getValue().isTextual() && e.getValue().asText().length() > max) { max = e.getValue().asText().length(); longest = e.getKey(); }
            }
            if (longest != null) {
                int other = json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length - d.get(longest).asText().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                d.put(longest, utf8Prefix(d.get(longest).asText(), Math.max(0, DETAIL_MAX_BYTES - other - 64)));
            }
            if (Json.write(d).getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= DETAIL_MAX_BYTES) p.set("detail", d);
            else p.put("detail", utf8Prefix(json, DETAIL_MAX_BYTES - 64));
        } else p.put("detail", utf8Prefix(json, DETAIL_MAX_BYTES - 64));
        p.put("detailTruncated", true);
    }

    static String utf8Prefix(String s, int maxBytes) {
        byte[] b = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (b.length <= maxBytes) return s;
        int n = maxBytes;
        while (n > 0 && (b[n] & 0xC0) == 0x80) n--;
        return new String(b, 0, n, java.nio.charset.StandardCharsets.UTF_8) + "…";
    }

    private void flushText(TaskContext ctx, boolean force) {
        String delta;
        synchronized (ctx.textBuf) {
            long now = System.currentTimeMillis();
            if (ctx.textBuf.isEmpty() || (!force && now - ctx.lastFlush < 300 && ctx.textBuf.length() < 400)) return;
            delta = ctx.textBuf.toString();
            ctx.textBuf.setLength(0);
            ctx.lastFlush = now;
        }
        events.emit(ctx.id(), "agent_text", Map.of("delta", delta));
    }

    /** 把任务编号放进日志上下文 */
    static final class MDCish {
        static void set(String id) { org.slf4j.MDC.put("task", id); }
        static void clear() { org.slf4j.MDC.remove("task"); }
    }
}
