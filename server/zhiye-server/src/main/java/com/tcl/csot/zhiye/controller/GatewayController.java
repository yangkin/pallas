package com.tcl.csot.zhiye.controller;

import com.tcl.csot.zhiye.client.UpstreamClient;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.service.llm.LlmRoute;
import com.tcl.csot.zhiye.service.llm.LlmRouter;
import com.tcl.csot.zhiye.service.llm.TaskTokenService;
import com.tcl.csot.zhiye.service.llm.UsageService;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.service.dev.FaultState;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * 模型网关（OpenAI 兼容）：runner 用任务临时令牌访问，网关按任务找到上游路由（本地统一上游，
 * 或五星模式下员工自己的 llm-gateway 路由），带真实密钥转发，原样透传（含流式），统计 usage。
 * 不设任务级 token 上限；额度由五星AI岛 / llm-gateway 按人控制。
 */
@RestController
@Profile("api")
@RequestMapping("/llm/v1")
public class GatewayController {
    private static final Logger log = LoggerFactory.getLogger(GatewayController.class);

    private final TaskTokenService tokens;
    private final UpstreamClient upstream;
    private final UsageService usage;
    private final FaultState faults;
    private final LlmRouter router;
    private final ZhiyeProperties props;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.ops.PlatformLogService platformLogs;

    public GatewayController(TaskTokenService tokens, UpstreamClient upstream, UsageService usage, FaultState faults,
                             LlmRouter router, ZhiyeProperties props) {
        this.tokens = tokens;
        this.upstream = upstream;
        this.usage = usage;
        this.faults = faults;
        this.router = router;
        this.props = props;
    }

    /** 路由取不到（未登录、五星AI岛不可用、没有配置模型）时按 OpenAI 错误格式返回，runner 会把 message 带回任务 */
    private LlmRoute route(String taskId, HttpServletResponse res) throws IOException {
        try {
            return router.forTask(taskId);
        } catch (ApiException e) {
            if (platformLogs != null) {
                platformLogs.error("llm_gateway", "GATEWAY_ROUTE_FAILED", null, null, null, taskId,
                        e.status().value(), null, "模型路由解析失败：" + e.code() + " · " + e.getMessage(), null,
                        java.util.Map.of("code", e.code()));
            }
            error(res, e.status().value(), "invalid_request_error", e.code(), e.getMessage());
            return null;
        }
    }

    private static void error(HttpServletResponse res, int status, String type, String code, String message) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json;charset=UTF-8");
        var n = Json.obj();
        n.putObject("error").put("message", message).put("type", type).put("code", code);
        res.getOutputStream().write(Json.write(n).getBytes(StandardCharsets.UTF_8));
    }

    private Optional<String> auth(HttpServletRequest req) {
        String h = req.getHeader("Authorization");
        String token = h != null && h.regionMatches(true, 0, "Bearer ", 0, 7) ? h.substring(7).trim() : req.getHeader("x-api-key");
        return tokens.validate(token);
    }

    @GetMapping("/models")
    public void models(HttpServletRequest req, HttpServletResponse res) throws Exception {
        Optional<String> taskId = auth(req);
        if (taskId.isEmpty()) { error(res, 401, "invalid_request_error", "UNAUTHORIZED", "网关令牌无效或任务已结束"); return; }
        LlmRoute route = route(taskId.get(), res);
        if (route == null) return;
        HttpResponse<InputStream> up = upstream.send(route, "GET", "/models", null);
        res.setStatus(up.statusCode());
        res.setContentType(up.headers().firstValue("content-type").orElse("application/json"));
        try (InputStream in = up.body()) { in.transferTo(res.getOutputStream()); }
    }

    @PostMapping("/chat/completions")
    public void chat(HttpServletRequest req, HttpServletResponse res) throws Exception {
        long t0 = System.currentTimeMillis();
        Optional<String> taskId = auth(req);
        if (taskId.isEmpty()) {
            if (platformLogs != null) {
                platformLogs.warn("llm_gateway", "GATEWAY_UNAUTHORIZED", null, null, null, null,
                        401, null, "模型网关鉴权失败：任务令牌无效或已结束", null, java.util.Map.of());
            }
            error(res, 401, "invalid_request_error", "UNAUTHORIZED", "网关令牌无效或任务已结束");
            return;
        }
        String tid = taskId.get();
        if (faults.llmError()) {
            if (platformLogs != null) {
                platformLogs.error("llm_gateway", "GATEWAY_FAULT_INJECTED", null, null, null, tid,
                        500, null, "模型网关返回注入故障 500", null, java.util.Map.of());
            }
            error(res, 500, "server_error", "MODEL_ERROR", "模型服务暂不可用（注入的故障）");
            return;
        }
        byte[] body = req.getInputStream().readAllBytes();
        JsonNode parsed;
        try { parsed = Json.M.readTree(body); } catch (Exception e) { error(res, 400, "invalid_request_error", "VALIDATION", "请求体不是 JSON"); return; }
        LlmRoute route = route(tid, res);
        if (route == null) return;
        boolean stream = parsed.path("stream").asBoolean(false);
        String model = parsed.path("model").asText(props.llm().model());
        // 五星模式：runner 不知道员工的路由，模型名在这里换成 llm-gateway 上的 xclaw-{工号}-{供应商}/{模型}
        if (!route.local() && parsed.isObject()) {
            // runner 侧模型定义固定是多模态，实际路由可能不是：带图的调用自动切到该员工的多模态模型
            if (!route.multimodal() && hasImages(parsed)) {
                LlmRoute vision = router.visionFor(route.account());
                if (vision != null) route = vision;
            }
            ((com.fasterxml.jackson.databind.node.ObjectNode) parsed).put("model", route.model());
            // 没有多模态模型可切时兜底：图片降级成文本，避免上游 400 毁掉整个任务
            if (!route.multimodal()) stripImages(parsed);
            body = Json.write(parsed).getBytes(StandardCharsets.UTF_8);
            model = route.model();
        }

        HttpResponse<InputStream> up;
        try {
            up = upstream.send(route, "POST", "/chat/completions", body);
        } catch (IOException e) {
            int ms = (int) Math.max(0L, System.currentTimeMillis() - t0);
            if (platformLogs != null) {
                platformLogs.error("llm_gateway", "GATEWAY_UPSTREAM_IO", null, null, null, tid,
                        502, ms, "连接上游模型服务失败：" + e.getMessage(),
                        com.tcl.csot.zhiye.service.ops.PlatformLogService.stackTrace(e),
                        java.util.Map.of("provider", route.provider(), "model", model, "stream", stream));
            }
            error(res, 502, "server_error", "MODEL_ERROR", "模型服务暂不可用：" + e.getMessage());
            return;
        }
        OutputStream out = res.getOutputStream();
        JsonNode lastUsage = null;
        String errBody = null;
        String streamErr = null;
        boolean clientAbort = false;
        int respStatus = up.statusCode();
        // 上下文贴边超限（例如 input=229377 + max_tokens=32768 = 262145 > 262144）：自动收紧 output token 重试 1 次，避免因差几个 token 打断长任务
        if (up.statusCode() == 400 && parsed.isObject()) {
            byte[] err400;
            try (InputStream ein = up.body()) { err400 = ein.readAllBytes(); }
            String raw400 = new String(err400, StandardCharsets.UTF_8);
            var ov = com.tcl.csot.zhiye.service.llm.LlmDiagnostics.parseContextOverflow(raw400);
            int curMax = Math.max(parsed.path("max_tokens").asInt(0), parsed.path("max_completion_tokens").asInt(0));
            int clamped = ov != null ? ov.safeOutputBudget(curMax) : -1;
            if (clamped >= 1024) {
                var obj = (com.fasterxml.jackson.databind.node.ObjectNode) parsed.deepCopy();
                if (obj.has("max_completion_tokens")) obj.put("max_completion_tokens", clamped);
                if (obj.has("max_tokens") || !obj.has("max_completion_tokens")) obj.put("max_tokens", clamped);
                log.info("网关上下文贴边超限（input={}, ctx={}），自动收紧输出上限 {} → {} 重试一次（task={}）",
                        ov.inputTokens(), ov.maxContextTokens(), curMax, clamped, tid);
                try {
                    up = upstream.send(route, "POST", "/chat/completions", Json.write(obj).getBytes(StandardCharsets.UTF_8));
                    respStatus = up.statusCode();
                } catch (IOException retryIo) {
                    up = new BufferedStreamResponse(up, err400);
                }
            } else {
                up = new BufferedStreamResponse(up, err400);
            }
        }
        try (InputStream in = up.body()) {
            if (stream && up.statusCode() < 400) {
                res.setStatus(up.statusCode());
                res.setContentType(up.headers().firstValue("content-type").orElse("text/event-stream"));
                res.setHeader("Cache-Control", "no-cache");
                long idleTimeoutMs = Math.max(15L, props.llm().streamIdleTimeoutSeconds()) * 1000L;
                long maxDurSec = props.llm().streamMaxDurationSeconds() > 0 ? Math.max(60L, props.llm().streamMaxDurationSeconds()) : 360L;
                long maxDurationMs = maxDurSec * 1000L;
                long streamStartNs = System.nanoTime();
                var lastChunkNs = new java.util.concurrent.atomic.AtomicLong(streamStartNs);
                var timedOutReason = new java.util.concurrent.atomic.AtomicReference<String>(null);
                var streamDone = new java.util.concurrent.atomic.AtomicBoolean(false);
                Thread watchdog = com.tcl.csot.zhiye.util.Threads.start("gw-idle-" + tid, () -> {
                    while (!streamDone.get()) {
                        try { Thread.sleep(2000); } catch (InterruptedException ie) { return; }
                        if (streamDone.get()) return;
                        long nowNs = System.nanoTime();
                        long idleMs = (nowNs - lastChunkNs.get()) / 1_000_000L;
                        long totalMs = (nowNs - streamStartNs) / 1_000_000L;
                        if (idleMs >= idleTimeoutMs) {
                            timedOutReason.set("上游模型流式响应空闲超时（超过 " + props.llm().streamIdleTimeoutSeconds() + " 秒无新数据）");
                            try { in.close(); } catch (IOException ignored) { }
                            return;
                        }
                        if (totalMs >= maxDurationMs) {
                            timedOutReason.set("上游模型流式响应总时长超时（超过 " + maxDurSec + " 秒仍未结束）");
                            try { in.close(); } catch (IOException ignored) { }
                            return;
                        }
                    }
                });
                try {
                    byte[] buf = new byte[8192];
                    ByteArrayOutputStream line = new ByteArrayOutputStream();
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        lastChunkNs.set(System.nanoTime());
                        out.write(buf, 0, n);
                        out.flush();
                        for (int i = 0; i < n; i++) {
                            if (buf[i] == '\n') {
                                JsonNode u = usageFromLine(line.toString(StandardCharsets.UTF_8));
                                if (u != null) lastUsage = u;
                                line.reset();
                            } else line.write(buf[i]);
                        }
                    }
                    JsonNode u = usageFromLine(line.toString(StandardCharsets.UTF_8));
                    if (u != null) lastUsage = u;
                    if (timedOutReason.get() != null) {
                        throw new IOException(timedOutReason.get());
                    }
                } catch (IOException ioe) {
                    if (timedOutReason.get() != null) {
                        throw new IOException(timedOutReason.get(), ioe);
                    }
                    if (com.tcl.csot.zhiye.service.llm.LlmDiagnostics.isClientDisconnect(ioe)) {
                        clientAbort = true;
                    }
                    throw ioe;
                } finally {
                    streamDone.set(true);
                    watchdog.interrupt();
                }
            } else {
                byte[] all = in.readAllBytes();
                if (up.statusCode() < 400) {
                    res.setStatus(up.statusCode());
                    res.setContentType(up.headers().firstValue("content-type").orElse("application/json"));
                    out.write(all);
                    try { lastUsage = UsageService.findUsage(Json.M.readTree(all)); } catch (Exception ignored) { }
                } else {
                    String rawErr = new String(all, StandardCharsets.UTF_8);
                    errBody = com.tcl.csot.zhiye.service.llm.LlmDiagnostics.scrubErrorBody(rawErr, 2500);
                    log.warn("上游模型错误 {}：{}", up.statusCode(), errBody.substring(0, Math.min(errBody.length(), 500)));
                    if ((up.statusCode() == 401 || com.tcl.csot.zhiye.service.llm.LlmDiagnostics.isModelUnavailable(up.statusCode(), rawErr))
                            && !route.local()) {
                        router.evict(route.account());
                    }
                    if (isHardQuotaExhausted(up.statusCode(), rawErr)) {
                        // 长周期配额耗尽（如周额度 60M/60M）：改写为 402 + insufficient_quota 阻止 Pi SDK 无意义重试，同时保留 reset_at 供前端展示重置时间
                        respStatus = 402;
                        String detail = extractUpstreamErrorMessage(rawErr);
                        String resetAt = extractUpstreamResetAt(rawErr);
                        res.setStatus(402);
                        res.setContentType("application/json;charset=UTF-8");
                        var n = Json.obj();
                        var errObj = n.putObject("error")
                                .put("message", "quota exceeded (insufficient_quota): " + (detail.isBlank() ? errBody.substring(0, Math.min(errBody.length(), 300)) : detail))
                                .put("type", "insufficient_quota")
                                .put("code", "PROVIDER_QUOTA");
                        if (!resetAt.isBlank()) errObj.put("reset_at", resetAt);
                        out.write(Json.write(n).getBytes(StandardCharsets.UTF_8));
                    } else {
                        res.setStatus(up.statusCode());
                        res.setContentType(up.headers().firstValue("content-type").orElse("application/json"));
                        out.write(all);
                    }
                }
            }
        } catch (IOException e) {
            streamErr = e.getMessage();
            log.info("网关流中断（任务 {}，clientAbort={}）：{}", tid, clientAbort, e.getMessage());
        } finally {
            if (lastUsage != null) usage.record(null, null, tid, null, null, null, route.provider(), model, lastUsage);
            if (platformLogs != null) {
                int ms = (int) Math.max(0L, System.currentTimeMillis() - t0);
                boolean ok = respStatus < 400 && streamErr == null;
                String action = !ok ? (streamErr != null ? "GATEWAY_STREAM_BROKEN" : "GATEWAY_UPSTREAM_ERROR") : "GATEWAY_CHAT";
                String level = ok ? "INFO" : (clientAbort ? "WARN" : "ERROR");
                String summary = ok
                        ? String.format("%s / %s · HTTP %d · %dms", route.provider(), model, respStatus, ms)
                        : (clientAbort
                            ? String.format("%s / %s · 客户端主动断开 · %dms", route.provider(), model, ms)
                            : String.format("%s / %s · 异常 HTTP %d · %s", route.provider(), model, respStatus, streamErr != null ? streamErr : "上游报错"));
                java.util.Map<String, Object> meta = new java.util.LinkedHashMap<>();
                meta.put("provider", route.provider());
                meta.put("model", model);
                meta.put("stream", stream);
                meta.put("local", route.local());
                if (clientAbort) meta.put("clientAbort", true);
                platformLogs.record("llm_gateway", level, action, null, null, null, tid, ok,
                        respStatus, ms, summary, errBody != null ? errBody : streamErr, meta);
            }
        }
    }

    private static final class BufferedStreamResponse implements HttpResponse<InputStream> {
        private final HttpResponse<InputStream> delegate;
        private final byte[] bytes;
        BufferedStreamResponse(HttpResponse<InputStream> delegate, byte[] bytes) { this.delegate = delegate; this.bytes = bytes; }
        @Override public int statusCode() { return delegate.statusCode(); }
        @Override public java.net.http.HttpRequest request() { return delegate.request(); }
        @Override public Optional<HttpResponse<InputStream>> previousResponse() { return delegate.previousResponse(); }
        @Override public java.net.http.HttpHeaders headers() { return delegate.headers(); }
        @Override public InputStream body() { return new java.io.ByteArrayInputStream(bytes); }
        @Override public Optional<javax.net.ssl.SSLSession> sslSession() { return delegate.sslSession(); }
        @Override public java.net.URI uri() { return delegate.uri(); }
        @Override public java.net.http.HttpClient.Version version() { return delegate.version(); }
    }

    /** 判断上游错误是否属于不可通过秒级重试恢复的长周期配额耗尽（如周/日 Token 上限、账户余额不足），排除短时 TPM/RPM 限流。 */
    public static boolean isHardQuotaExhausted(int status, String body) {
        if (status == 402) return true;
        if (status != 429 || body == null || body.isBlank()) return false;
        String lower = body.toLowerCase(java.util.Locale.ROOT);
        if (java.util.regex.Pattern.compile("per minute|\\btpm\\b|\\brpm\\b|requests per second").matcher(lower).find()) {
            return false;
        }
        return lower.contains("token_limited")
                || lower.contains("user token limit exceeded")
                || lower.contains("resets every 1w")
                || lower.contains("resets every 1d")
                || lower.contains("insufficient_quota")
                || lower.contains("quota exceeded")
                || lower.contains("monthly usage limit")
                || lower.contains("weekly usage limit");
    }

    private static String extractUpstreamErrorMessage(String body) {
        try {
            JsonNode n = Json.M.readTree(body);
            String m = n.path("error").path("message").asText("");
            if (m.isBlank()) m = n.path("message").asText("");
            return m.trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String extractUpstreamResetAt(String body) {
        try {
            JsonNode n = Json.M.readTree(body);
            for (String field : new String[]{"reset_at", "resets_at", "resetAt"}) {
                String v = n.path("error").path(field).asText("");
                if (v.isBlank()) v = n.path(field).asText("");
                if (!v.isBlank()) return v.trim();
            }
            return "";
        } catch (Exception ignored) {
            return "";
        }
    }

    /** 请求里是否带图片（OpenAI 多模态消息）。 */
    static boolean hasImages(JsonNode parsed) {
        for (JsonNode msg : parsed.path("messages")) {
            JsonNode content = msg.path("content");
            if (!content.isArray()) continue;
            for (JsonNode part : content) if ("image_url".equals(part.path("type").asText())) return true;
        }
        return false;
    }

    /** 把消息里的图片改写成文本占位（非多模态路由用），其余内容原样保留。 */
    static void stripImages(JsonNode parsed) {
        for (JsonNode msg : parsed.path("messages")) {
            JsonNode content = msg.path("content");
            if (!content.isArray()) continue;
            com.fasterxml.jackson.databind.node.ArrayNode arr = (com.fasterxml.jackson.databind.node.ArrayNode) content;
            for (int i = 0; i < arr.size(); i++) {
                if (!"image_url".equals(arr.get(i).path("type").asText())) continue;
                var text = Json.obj();
                text.put("type", "text");
                text.put("text", "[图片已省略：当前模型不支持图片输入]");
                arr.set(i, text);
            }
        }
    }

    private static JsonNode usageFromLine(String line) {
        String l = line.trim();
        if (!l.startsWith("data:")) return null;
        String data = l.substring(5).trim();
        if (data.isEmpty() || data.equals("[DONE]") || !data.contains("usage")) return null;
        try { return UsageService.findUsage(Json.M.readTree(data)); } catch (Exception e) { return null; }
    }
}
