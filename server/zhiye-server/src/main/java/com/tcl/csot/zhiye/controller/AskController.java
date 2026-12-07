package com.tcl.csot.zhiye.controller;

import com.tcl.csot.zhiye.util.Threads;

import com.tcl.csot.zhiye.service.chat.AskAttachments;
import com.tcl.csot.zhiye.service.chat.AskService;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.MessageRepository;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.util.CurrentPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 创造页的「问一句」：只回答，不创建应用。
 * POST /api/chat/ask { content, skillAppIds? } → SSE：delta / done / error
 */
@RestController
@RequestMapping("/api/chat")
public class AskController {
    private static final Logger log = LoggerFactory.getLogger(AskController.class);
    private final AskService ask;
    private final AskAttachments attachments;
    private final CurrentPrincipal principal;
    private final AppRepository apps;
    private final MessageRepository messages;
    private static final class ActiveAsk {
        final String userMsgId;
        final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean savedOrStarted = new java.util.concurrent.atomic.AtomicBoolean(false);
        final SseEmitter emitter = new SseEmitter(0L);
        private boolean closed;

        ActiveAsk(String userMsgId) {
            this.userMsgId = userMsgId;
        }

        String userMsgId() { return userMsgId; }

        java.util.concurrent.atomic.AtomicBoolean savedOrStarted() { return savedOrStarted; }

        synchronized void send(String name, Object data) throws Exception {
            if (closed || cancelled.get()) throw new java.io.IOException("用户已停止回答");
            emitter.send(SseEmitter.event().name(name).data(Json.write(data), MediaType.APPLICATION_JSON));
        }

        synchronized void complete() {
            if (closed) return;
            closed = true;
            try { emitter.complete(); } catch (Exception ignored) { }
        }

        synchronized void completeWithError(Throwable t) {
            if (closed) return;
            closed = true;
            try { emitter.completeWithError(t); } catch (Exception ignored) { }
        }

        void cancelAndClose() {
            cancelled.set(true);
            complete();
        }
    }

    private final java.util.concurrent.ConcurrentHashMap<String, ActiveAsk> activeAsks = new java.util.concurrent.ConcurrentHashMap<>();
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.common.RateLimitService rateLimit;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.common.RemoteStopService remoteStop;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.tcl.csot.zhiye.service.app.AppService appService;

    public AskController(AskService ask, AskAttachments attachments, CurrentPrincipal principal, AppRepository apps, MessageRepository messages) {
        this.ask = ask;
        this.attachments = attachments;
        this.principal = principal;
        this.apps = apps;
        this.messages = messages;
    }

    private void checkRateLimit(String ws) {
        if (rateLimit != null) {
            rateLimit.check("ws-ask:" + ws, 60, 60, "RATE_LIMITED", "提问太频繁，请稍后再试");
        }
    }

    /** 创造页「润色」：把粗略需求改写得更清楚，不创建应用 */
    @PostMapping("/polish")
    public Map<String, Object> polish(@RequestBody JsonNode body) {
        checkRateLimit(principal.workspaceId());
        try {
            return Map.of("text", ask.polish(principal.workspaceId(), body == null ? "" : body.path("content").asText("")));
        } catch (com.tcl.csot.zhiye.exception.LlmException e) {
            log.warn("润色失败 code={} message={}", e.code(), e.getMessage());
            String msg = switch (e.code()) {
                case "PROVIDER_QUOTA", "MODEL_ROUTE", "PROVIDER_RATE_LIMIT" -> e.getMessage();
                case "MODEL_EMPTY" -> "这段内容模型没有给出润色结果，换个说法再试试";
                default -> "润色失败：模型服务暂时不可用，请稍后重试";
            };
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "POLISH_FAILED", msg);
        }
    }

    /** 额度用完、未登录这类原因要原样告诉用户，其余笼统提示 */
    private static boolean userFacing(com.tcl.csot.zhiye.exception.LlmException e) {
        return "PROVIDER_QUOTA".equals(e.code()) || "MODEL_ROUTE".equals(e.code());
    }

    @PostMapping("/intent")
    public Map<String, Object> intent(@RequestBody JsonNode body) {
        checkRateLimit(principal.workspaceId());
        try {
            String appId = body == null ? null : body.path("appId").asText(null);
            if (appId != null && appId.isBlank()) appId = null;
            return Map.of("intent", ask.intent(principal.workspaceId(), body == null ? "" : body.path("content").asText(""), body != null && body.path("hasElement").asBoolean(false),
                    body == null ? null : body.path("appName").asText(null), body == null ? null : body.path("appBrief").asText(null), appId));
        } catch (com.tcl.csot.zhiye.exception.LlmException e) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "INTENT_FAILED", userFacing(e) ? e.getMessage() : "暂时无法判断意图");
        }
    }

    @PostMapping("/ask/stop")
    public Map<String, Object> stopAsk(@RequestBody(required = false) JsonNode body) {
        String ws = principal.workspaceId();
        String appId = body == null ? "" : body.path("appId").asText("").trim();
        if (appId.isEmpty()) return Map.of("stopped", false);
        String key = ws + ":" + appId;
        if (remoteStop != null) remoteStop.signalStop("ask:" + key);
        var active = activeAsks.remove(key);
        if (active != null) {
            active.cancelAndClose();
            if (active.userMsgId() != null && !active.savedOrStarted().get()) {
                try {
                    messages.markCancelledIfUnlinked(active.userMsgId());
                } catch (Exception ignored) { }
            }
            return Map.of("stopped", true);
        }
        return Map.of("stopped", false, "remoteSignaled", remoteStop != null);
    }

    @PostMapping(value = "/ask", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter ask(@RequestBody JsonNode body) {
        String ws = principal.workspaceId();
        String appId = body.path("appId").asText("");
        // 工作台里问一句：回答存成一条助手消息，刷新后还在；由单入口主控模型自主决策是否调工具或启动修改
        String app = null;
        if (!appId.isBlank()) {
            app = apps.findById(appId).filter(a -> a.workspaceId().equals(ws) && a.deletedAt() == null)
                    .orElseThrow(() -> ApiException.notFound("应用")).id();
        }
        String content = body.path("content").asText("");
        // 多轮：保留最新历史由 AskService.normalizeHistory 统一去重、折叠旧文件块并裁剪最近 12 条
        java.util.List<JsonNode> history = new java.util.ArrayList<>();
        if (body.has("history") && body.get("history").isArray()) {
            for (JsonNode h : body.get("history")) {
                if (history.size() >= 100) break;
                if (h.hasNonNull("role") && h.hasNonNull("content")) history.add(h);
            }
        }
        // 校验放在请求线程：内容为空/超长/没有密钥时直接返回 400/503，而不是 SSE 错误事件
        String c = ask.validate(content);
        checkRateLimit(ws);
        java.util.List<String> skillIds = AskService.ids(body);
        // 消息里附带的素材：图片走视觉、文档提取文本，问答时能读
        java.util.List<String> assetIds = AskService.assetIds(body);
        java.util.List<AskAttachments.Attached> attached = attachments.load(ws, assetIds);
        String insertedUserMsgId = null;
        if (app != null) {
            if (!assetIds.isEmpty() && appService != null) {
                appService.mergeAppAssets(ws, app, assetIds);
            }
            insertedUserMsgId = messages.insert(app, "user", c, null, null, "ok",
                    assetIds.isEmpty() ? null : assetIds, skillIds.isEmpty() ? null : skillIds).id();
        }
        final String appForSave = app;
        final String userMsgId = insertedUserMsgId;
        final java.util.List<JsonNode> hist = java.util.List.copyOf(history);
        final java.util.List<String> savedAssetIds = java.util.List.copyOf(assetIds);
        final String modelRef = body.path("model").asText("");
        final String billingType = body.path("billingType").asText("");
        final ActiveAsk active = new ActiveAsk(userMsgId);
        final java.util.concurrent.atomic.AtomicBoolean cancelled = active.cancelled;
        final java.util.concurrent.atomic.AtomicBoolean savedOrStarted = active.savedOrStarted();
        final SseEmitter emitter = active.emitter;
        final String runKey = appForSave != null ? ws + ":" + appForSave : null;
        if (runKey != null) {
            var prev = activeAsks.put(runKey, active);
            if (prev != null) {
                prev.cancelAndClose();
                if (prev.userMsgId() != null && !prev.savedOrStarted().get()) {
                    try {
                        messages.markCancelledIfUnlinked(prev.userMsgId());
                    } catch (Exception ignored) { }
                }
            }
        }
        final java.time.Instant startedAt = (runKey != null && remoteStop != null)
                ? remoteStop.clearAndMarkStart("ask:" + runKey)
                : java.time.Instant.now();
        final long[] lastStopPollAt = { 0L };
        java.util.function.BooleanSupplier isCancelled = () -> {
            if (cancelled.get()) return true;
            if (runKey != null && remoteStop != null) {
                long now = System.currentTimeMillis();
                if (now - lastStopPollAt[0] >= 250L) {
                    lastStopPollAt[0] = now;
                    if (remoteStop.isStopped("ask:" + runKey, startedAt)) {
                        cancelled.set(true);
                        return true;
                    }
                }
            }
            return false;
        };
        emitter.onTimeout(active::cancelAndClose);
        emitter.onError((ex) -> cancelled.set(true));
        Threads.start("ask", () -> {
            try {
                // appId 非空时进入工作台单入口自主调度器（可对话、读代码、改名/回退、服务端直接起修改任务）
                ask.answer(ws, c, skillIds, appForSave, hist, null, attached, savedAssetIds, "", modelRef, billingType,
                        userMsgId,
                        isCancelled,
                        (reply) -> {
                            boolean remoteHit = runKey != null && remoteStop != null && remoteStop.isStopped("ask:" + runKey, startedAt);
                            if (remoteHit) cancelled.set(true);
                            if (appForSave != null && !cancelled.get()) {
                                messages.insertAssistant(appForSave, reply.content(), reply.thinking(), null, "ok");
                                savedOrStarted.set(true);
                            }
                        },
                        (name, data) -> {
                            if (isCancelled.getAsBoolean()) throw new java.io.IOException("用户已停止回答");
                            if ("task_started".equals(name) || "handoff".equals(name) || "suggest_new_app".equals(name)) {
                                savedOrStarted.set(true);
                            }
                            try {
                                active.send(name, data);
                            } catch (Exception sendErr) {
                                cancelled.set(true);
                                throw sendErr;
                            }
                        });
                active.complete();
            } catch (Exception e) {
                if (cancelled.get()) {
                    active.complete();
                } else {
                    active.completeWithError(e);
                }
            } finally {
                if (appForSave != null && userMsgId != null && !savedOrStarted.get()) {
                    try {
                        if (cancelled.get()) {
                            messages.markCancelledIfUnlinked(userMsgId);
                        } else {
                            messages.markFailedIfUnlinked(userMsgId);
                        }
                    } catch (Exception ignored) { }
                }
                if (runKey != null) activeAsks.remove(runKey, active);
            }
        });
        return emitter;
    }
}