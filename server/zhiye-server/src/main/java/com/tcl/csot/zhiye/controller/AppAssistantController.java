package com.tcl.csot.zhiye.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.entity.SsoUser;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.service.assistant.AppAssistantConfigService;
import com.tcl.csot.zhiye.service.assistant.AppAssistantService;
import com.tcl.csot.zhiye.service.cloud.AccessService;
import com.tcl.csot.zhiye.service.cloud.CloudPolicy;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.util.Threads;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 应用内悬浮 AI 助手数据面接口（无 @Profile 限制，api 与 site 双进程共享）：
 * - 预览态：/cloud/{appId}/assistant/*（Bearer 应用令牌）
 * - 发布态：/__zhiye/assistant/*（SiteFilter 已核对站点域名、访问权限、X-Zhiye-Request 与访客 SSO 会话）
 */
@RestController
@RequestMapping({"/cloud/{appId}/assistant", "/__zhiye/assistant"})
public class AppAssistantController {
    public static final String ATTR_USER = "zhiye.site.user";

    private final AppAssistantService assistant;
    private final AppAssistantConfigService configs;
    private final CloudService cloud;
    private final AccessService access;
    private record ActiveRun(AtomicBoolean cancelled, AtomicBoolean completed, Object writeLock, SseEmitter emitter) {
        void abortNow() {
            cancelled.set(true);
            if (completed.compareAndSet(false, true)) {
                synchronized (writeLock) {
                    try { emitter.complete(); } catch (Exception ignored) { }
                }
            }
        }
    }

    private final ConcurrentHashMap<String, ActiveRun> activeRuns = new ConcurrentHashMap<>();
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.common.RemoteStopService remoteStop;

    public AppAssistantController(AppAssistantService assistant, AppAssistantConfigService configs, CloudService cloud, AccessService access) {
        this.assistant = assistant;
        this.configs = configs;
        this.cloud = cloud;
        this.access = access;
    }

    private record Caller(String appId, CloudPolicy.Who who, String origin) {}

    private Caller resolve(String appId, HttpServletRequest req) {
        if (appId == null) {
            if (!(req.getAttribute(CloudDataController.ATTR_APP) instanceof String siteApp)) {
                throw ApiException.notFound("应用");
            }
            CloudPolicy.Who who = (CloudPolicy.Who) req.getAttribute(CloudDataController.ATTR_WHO);
            if (who == null && req.getAttribute(ATTR_USER) instanceof SsoUser u) {
                who = access.whoPublished(siteApp, u);
            }
            return new Caller(siteApp, who == null ? CloudPolicy.Who.ANON : who, "site_assistant");
        }
        String header = req.getHeader("Authorization");
        String token = header != null && header.startsWith("Bearer ") ? header.substring(7) : header;
        if (!cloud.verifyToken(token).equals(appId)) throw ApiException.notFound("应用");
        String role = cloud.tokenRole(token);
        CloudPolicy.Who who = access.previewWho(appId, role);
        String origin;
        if ("anon".equals(role)) {
            origin = "preview_assistant_anon";
        } else if ("admin".equals(role)) {
            origin = "preview_assistant_admin";
        } else if ("member".equals(role) || (role != null && role.startsWith("member:"))) {
            origin = "preview_assistant_member";
        } else {
            origin = "preview_assistant_anon";
        }
        return new Caller(appId, who, origin);
    }

    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(@PathVariable(required = false) String appId,
                           @RequestBody JsonNode body,
                           HttpServletRequest req) {
        Caller caller = resolve(appId, req);
        if (!configs.isEnabled(caller.appId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ASSISTANT_DISABLED", "当前应用未开启 AI 助手");
        }
        String runId = body == null ? "" : body.path("runId").asText("").trim();
        String runKey = caller.appId() + ":" + (runId.isEmpty() ? java.util.UUID.randomUUID().toString() : runId);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        SseEmitter emitter = new SseEmitter(0L);
        AtomicBoolean completed = new AtomicBoolean(false);
        Object writeLock = new Object();
        ActiveRun activeRun = new ActiveRun(cancelled, completed, writeLock, emitter);
        ActiveRun prev = activeRuns.put(runKey, activeRun);
        if (prev != null) prev.abortNow();
        final java.time.Instant startedAt = (remoteStop != null && !runId.isEmpty())
                ? remoteStop.clearAndMarkStart("ast:" + runKey)
                : java.time.Instant.now();
        final long[] lastStopPollAt = { 0L };
        java.util.function.BooleanSupplier isCancelled = () -> {
            if (cancelled.get()) return true;
            if (remoteStop != null && !runId.isEmpty()) {
                long now = System.currentTimeMillis();
                if (now - lastStopPollAt[0] >= 250L) {
                    lastStopPollAt[0] = now;
                    if (remoteStop.isStopped("ast:" + runKey, startedAt)) {
                        cancelled.set(true);
                        return true;
                    }
                }
            }
            return false;
        };

        emitter.onTimeout(() -> {
            cancelled.set(true);
            completed.set(true);
        });
        emitter.onError(ex -> {
            cancelled.set(true);
            completed.set(true);
        });
        emitter.onCompletion(() -> completed.set(true));

        // 定期发送 SSE 注释心跳，防止企业网关/代理/Nginx 在慢查数或长研报预填充期间因空闲断开连接
        Thread heartbeat = Threads.start("app-assistant-hb", () -> {
            while (!completed.get() && !cancelled.get()) {
                try {
                    Thread.sleep(10_000L);
                } catch (InterruptedException ie) {
                    return;
                }
                if (completed.get() || cancelled.get()) return;
                synchronized (writeLock) {
                    if (completed.get() || cancelled.get()) return;
                    try {
                        emitter.send(SseEmitter.event().comment("keepalive"));
                    } catch (Exception ex) {
                        cancelled.set(true);
                        completed.set(true);
                        return;
                    }
                }
            }
        });

        Threads.start("app-assistant", () -> {
            try {
                assistant.chatStream(caller.appId(), caller.who(), caller.origin(), body, isCancelled,
                        (name, data) -> {
                            if (isCancelled.getAsBoolean()) throw new IOException("访客已停止分析");
                            synchronized (writeLock) {
                                if (isCancelled.getAsBoolean() || completed.get()) throw new IOException("访客已停止分析");
                                try {
                                    emitter.send(SseEmitter.event().name(name).data(Json.write(data), MediaType.APPLICATION_JSON));
                                } catch (Exception sendErr) {
                                    cancelled.set(true);
                                    completed.set(true);
                                    throw sendErr;
                                }
                            }
                        });
                completed.set(true);
                synchronized (writeLock) {
                    try { emitter.complete(); } catch (Exception ignored) { }
                }
            } catch (ApiException e) {
                if (!cancelled.get()) {
                    synchronized (writeLock) {
                        try {
                            emitter.send(SseEmitter.event().name("error")
                                    .data(Json.write(Map.of("code", e.code(), "message", e.getMessage())), MediaType.APPLICATION_JSON));
                        } catch (Exception ignored) { }
                    }
                }
                completed.set(true);
                synchronized (writeLock) {
                    try { emitter.complete(); } catch (Exception ignored) { }
                }
            } catch (Exception e) {
                if (!cancelled.get()) {
                    synchronized (writeLock) {
                        try {
                            emitter.send(SseEmitter.event().name("error")
                                    .data(Json.write(Map.of("code", "AI_UNAVAILABLE", "message", "分析服务暂时不可用，请点击「重试」或稍后再试。")), MediaType.APPLICATION_JSON));
                        } catch (Exception ignored) { }
                    }
                }
                completed.set(true);
                synchronized (writeLock) {
                    try { emitter.complete(); } catch (Exception ignored) { }
                }
            } finally {
                completed.set(true);
                heartbeat.interrupt();
                activeRuns.remove(runKey, activeRun);
            }
        });
        return emitter;
    }

    @PostMapping("/stop")
    public Map<String, Object> stop(@PathVariable(required = false) String appId,
                                    @RequestBody(required = false) JsonNode body,
                                    HttpServletRequest req) {
        Caller caller = resolve(appId, req);
        String runId = body == null ? "" : body.path("runId").asText("").trim();
        if (runId.isEmpty()) return Map.of("stopped", false);
        String key = caller.appId() + ":" + runId;
        if (remoteStop != null) remoteStop.signalStop("ast:" + key);
        ActiveRun run = activeRuns.remove(key);
        if (run != null) {
            run.abortNow();
            return Map.of("stopped", true);
        }
        return Map.of("stopped", false, "remoteSignaled", remoteStop != null);
    }

    @PostMapping("/push-feishu")
    public Map<String, Object> pushFeishu(@PathVariable(required = false) String appId,
                                          @RequestBody JsonNode body,
                                          HttpServletRequest req) {
        Caller caller = resolve(appId, req);
        return assistant.pushReportToFeishu(caller.appId(), caller.who(), body);
    }
}
