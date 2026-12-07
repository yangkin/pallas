package com.tcl.csot.zhiye.service.cloud;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.client.UpstreamClient;
import com.tcl.csot.zhiye.service.llm.UsageHook;
import com.tcl.csot.zhiye.storage.ObjectStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 应用内 AI（技术方案 20.5.1）：生成的应用调用 window.zhiye.ai.chat，平台代为调用模型，模型密钥只在服务端。
 * - 预览带应用令牌；发布站点走同源 /__zhiye/ai/chat，且只有构建产物里确实用到 zhiye.ai 的应用才开放
 * - 限制：消息条数与长度、图片数量与大小、单次输出 token 上限、90 秒超时、每个应用每分钟次数
 */
@Service
public class AppAiService {
    private static final Logger log = LoggerFactory.getLogger(AppAiService.class);
    static final int MAX_MESSAGES = 40, MAX_CHARS = 60_000, MAX_IMAGES = 4, MAX_IMAGE_BYTES = 4 * 1024 * 1024, MAX_TOKENS = 4096;
    static final int PER_MINUTE = 60;
    private static final Pattern DATA_URL = Pattern.compile("^data:image/(png|jpe?g|webp|gif);base64,[A-Za-z0-9+/=\\s]+$");

    private final UpstreamClient upstream;
    private final ZhiyeProperties props;
    private final UsageHook usage;
    private final ObjectStore store;
    private final Map<String, Boolean> usesCache = new ConcurrentHashMap<>();
    @org.springframework.beans.factory.annotation.Autowired
    private com.tcl.csot.zhiye.service.llm.LlmRouter router;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.jdbc.core.simple.JdbcClient jdbc;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.common.RateLimitService rateLimit;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.ops.PlatformLogService platformLogs;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.llm.UsageService usageService;
    private final Map<String, Deque<Long>> calls = new ConcurrentHashMap<>();

    public AppAiService(UpstreamClient upstream, ZhiyeProperties props, UsageHook usage, ObjectStore store) {
        this.upstream = upstream;
        this.props = props;
        this.usage = usage;
        this.store = store;
    }

    /** 构建产物（某个前缀下的 html/js）里有没有调用 zhiye.ai；按前缀缓存（构建产物不可变） */
    public boolean usesAi(String prefix) { return buildUses(prefix, "zhiye.ai"); }

    /** 构建产物里有没有出现某段代码（例如 zhiye.fn），用来决定是否注入 SDK */
    public boolean buildUses(String prefix, String needle) {
        if (prefix == null) return false;
        return usesCache.computeIfAbsent(prefix + "|" + needle, k -> {
            String p = prefix;
            try {
                for (String key : store.list(p + "/")) {
                    if (!(key.endsWith(".js") || key.endsWith(".html") || key.endsWith(".mjs"))) continue;
                    var bytes = store.getBytes(key);
                    if (bytes.isPresent() && new String(bytes.get(), StandardCharsets.UTF_8).contains(needle)) return true;
                }
            } catch (Exception e) {
                log.warn("检查构建产物是否用到应用内 AI 失败：{}", e.toString());
            }
            return false;
        });
    }

    /** {messages:[{role, content}], system?, images?:[dataURL], maxTokens?, json?} → {content, usage} */
    public Map<String, Object> chat(String appId, CloudPolicy.Who who, JsonNode req) {
        return chat(appId, who, req, "app_ai");
    }

    /** {messages:[{role, content}], system?, images?:[dataURL], maxTokens?, json?} → {content, usage} */
    public Map<String, Object> chat(String appId, CloudPolicy.Who who, JsonNode req, String stage) {
        String effStage = (stage == null || stage.isBlank()) ? "app_ai" : stage.trim();
        if (req == null || !req.isObject()) throw ApiException.validation("请求体要是 JSON 对象");
        JsonNode messages = req.get("messages");
        if (messages == null || !messages.isArray() || messages.isEmpty()) throw ApiException.validation("messages 不能为空");
        if (messages.size() > MAX_MESSAGES) throw ApiException.validation("messages 最多 " + MAX_MESSAGES + " 条");
        int chars = 0;
        int totalImages = 0;

        // 1. 先解析并校验 messages（原生兼容 OpenAI 多模态 content 数组，绝不把 content 数组 .toString() 计入文本字数）
        ArrayNode out = Json.M.createArrayNode();
        String system = req.path("system").asText("");
        if (!system.isBlank()) {
            out.addObject().put("role", "system").put("content", system);
            chars += system.length();
        }
        for (JsonNode m : messages) {
            String role = m.path("role").asText("user");
            if (!Set.of("user", "assistant").contains(role)) throw ApiException.validation("role 只能是 user 或 assistant");
            JsonNode rawContent = m.get("content");
            if (rawContent == null || rawContent.isNull()) {
                out.addObject().put("role", role).put("content", "");
            } else if (rawContent.isTextual()) {
                String c = rawContent.asText();
                chars += c.length();
                out.addObject().put("role", role).put("content", c);
            } else if (rawContent.isArray()) {
                if (!"user".equals(role)) throw ApiException.validation("仅 user 消息支持多模态 content 数组");
                ArrayNode parts = Json.M.createArrayNode();
                for (JsonNode part : rawContent) {
                    if (part == null || !part.isObject()) continue;
                    String ptype = part.path("type").asText("");
                    if ("text".equals(ptype) || "input_text".equals(ptype)) {
                        String t = part.path("text").asText("");
                        chars += t.length();
                        parts.addObject().put("type", "text").put("text", t);
                    } else if ("image_url".equals(ptype) || "input_image".equals(ptype)) {
                        String url = extractImageUrl(part);
                        validateImageDataUrl(url);
                        totalImages++;
                        if (totalImages > MAX_IMAGES) throw ApiException.validation("一次最多 " + MAX_IMAGES + " 张图片");
                        parts.addObject().put("type", "image_url").putObject("image_url").put("url", url);
                    } else {
                        throw ApiException.validation("不支持的 content 分段类型：" + ptype + "（仅支持 text / image_url，或改用顶层 images 数组）");
                    }
                }
                if (parts.isEmpty()) throw ApiException.validation("content 数组不能为空");
                ObjectNode msgObj = out.addObject().put("role", role);
                msgObj.set("content", parts);
            } else {
                throw ApiException.validation("messages[].content 必须是字符串或多模态分段数组");
            }
        }
        if (chars > MAX_CHARS) throw ApiException.validation("内容太长（最多 " + MAX_CHARS + " 字），请先截取要处理的部分");

        // 2. 兼容顶层 images: [dataURL] 契约（推荐用法），并合并附加到最后一条 user 消息
        JsonNode images = req.get("images");
        if (images != null && !images.isNull()) {
            if (!images.isArray()) throw ApiException.validation("images 必须是 dataURL 数组");
            if (!images.isEmpty()) {
                if (totalImages + images.size() > MAX_IMAGES) throw ApiException.validation("一次最多 " + MAX_IMAGES + " 张图片");
                ObjectNode last = (ObjectNode) out.get(out.size() - 1);
                if (!"user".equals(last.path("role").asText())) throw ApiException.validation("带图片时最后一条消息要是 user");
                ArrayNode parts;
                JsonNode existingContent = last.get("content");
                if (existingContent != null && existingContent.isArray()) {
                    parts = (ArrayNode) existingContent;
                } else {
                    parts = Json.M.createArrayNode();
                    parts.addObject().put("type", "text").put("text", last.path("content").asText(""));
                }
                for (JsonNode img : images) {
                    String url = img.asText("");
                    validateImageDataUrl(url);
                    totalImages++;
                    parts.addObject().put("type", "image_url").putObject("image_url").put("url", url);
                }
                last.set("content", parts);
            }
        }
        boolean hasImages = totalImages > 0;

        // 3. 解析模型路由（带图时优先切到视觉模型；五星模式下记在应用作者额度上）
        String ws = jdbc.sql("select workspace_id from app where id = ?").param(appId).query(String.class).optional().orElse(null);
        com.tcl.csot.zhiye.service.llm.LlmRoute route = router.forWorkspace(ws, com.tcl.csot.zhiye.service.llm.LlmRouter.AUTO);
        if (hasImages && !route.local() && !route.multimodal()) {
            com.tcl.csot.zhiye.service.llm.LlmRoute vision = router.visionFor(route.account());
            if (vision != null) route = vision;
        }
        if (hasImages && !route.multimodal()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "AI_VISION_UNAVAILABLE",
                    "当前未配置支持图片识别的多模态模型，请先在模型配置中启用视觉模型或改用纯文字输入");
        }

        int requestedMaxTokens = req.path("maxTokens").asInt(1500);
        int maxTokens = Math.max(16, Math.min(MAX_TOKENS, requestedMaxTokens));
        boolean wantJson = req.path("json").asBoolean(false);

        String uid = who == null ? null : who.userId();
        rateLimit(appId);
        usage.before(appId, uid, "ai");
        long t0 = System.currentTimeMillis();
        try {
            ObjectNode body = buildUpstreamBody(route.model(), maxTokens, out, wantJson, false);
            var res = upstream.send(route, "POST", "/chat/completions", Json.write(body).getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(90), 1);
            String text;
            try (InputStream in = res.body()) { text = new String(in.readAllBytes(), StandardCharsets.UTF_8); }

            // 若上游因非多模态模型拒收 400 且尚未切换过视觉模型，自动尝试 visionFor 兜底一次（排除当前已拒收模型）
            if (hasImages && res.statusCode() == 400 && isVisionUnsupportedError(text) && !route.local()) {
                com.tcl.csot.zhiye.service.llm.LlmRoute vision = router.visionFor(route.account(), Set.of(route.model()));
                if (vision != null && !vision.model().equals(route.model())) {
                    log.info("应用内 AI 模型 {} 不支持多模态，自动回退视觉模型 {}", route.model(), vision.model());
                    route = vision;
                    body = buildUpstreamBody(route.model(), maxTokens, out, wantJson, false);
                    res = upstream.send(route, "POST", "/chat/completions", Json.write(body).getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(90), 1);
                    try (InputStream in = res.body()) { text = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
                }
            }

            if (res.statusCode() >= 400) {
                int dur = (int) (System.currentTimeMillis() - t0);
                String safeErr = extractSafeUpstreamError(text);
                log.warn("应用内 AI 上游返回 {}（app={}, model={}, hasImages={}）：{}", res.statusCode(), appId, route.model(), hasImages, safeErr);
                recordAiLog("ERROR", "APP_AI_UPSTREAM_ERROR", ws, uid, appId, res.statusCode(), dur,
                        "应用内 AI 上游报错 HTTP " + res.statusCode() + "（" + route.model() + "）",
                        safeErr, Map.of("model", route.model(), "hasImages", hasImages, "images", totalImages));
                if (res.statusCode() == 400 && isVisionUnsupportedError(text)) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "AI_VISION_UNAVAILABLE",
                            "当前模型（" + route.model() + "）不支持图片识别，请在模型配置中启用多模态视觉模型或改用纯文字输入");
                }
                if ((res.statusCode() == 401 || com.tcl.csot.zhiye.service.llm.LlmDiagnostics.isModelUnavailable(res.statusCode(), text))
                        && !route.local()) {
                    router.evict(route.account());
                }
                String errCode = com.tcl.csot.zhiye.client.KimiClient.codeFor(res.statusCode(), text);
                if ("PROVIDER_QUOTA".equals(errCode)) {
                    throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "AI_QUOTA_EXCEEDED",
                            com.tcl.csot.zhiye.service.llm.QuotaText.exhausted(router.fivestar(), text));
                }
                if ("PROVIDER_RATE_LIMIT".equals(errCode)) {
                    throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "AI_RATE_LIMITED",
                            com.tcl.csot.zhiye.service.llm.QuotaText.rateLimited());
                }
                if (com.tcl.csot.zhiye.service.llm.LlmDiagnostics.isModelUnavailable(res.statusCode(), text)) {
                    throw new ApiException(HttpStatus.BAD_GATEWAY, "AI_MODEL_UNAVAILABLE",
                            "当前所选模型（" + route.model() + "）暂未开通或已下线，请切换可用模型后重试");
                }
                String detailSuffix = safeErr.isBlank() ? "" : "：" + safeErr;
                HttpStatus status = res.statusCode() == 400 ? HttpStatus.BAD_REQUEST : HttpStatus.BAD_GATEWAY;
                throw new ApiException(status, "AI_UNAVAILABLE", "模型服务拒绝或暂时不可用（HTTP " + res.statusCode() + "）" + detailSuffix);
            }

            JsonNode n = Json.read(text);
            JsonNode u1 = com.tcl.csot.zhiye.service.llm.UsageService.findUsage(n);
            if (u1 != null && usageService != null) {
                usageService.record(appId, ws, null, null, uid, effStage, route.provider(), route.model(), u1);
            }
            long totalPromptTokens = u1 == null ? 0L : Math.max(0L, u1.path("prompt_tokens").asLong(u1.path("input_tokens").asLong(0)));
            long totalCompletionTokens = u1 == null ? 0L : Math.max(0L, u1.path("completion_tokens").asLong(u1.path("output_tokens").asLong(0)));
            JsonNode choice = n.path("choices").path(0);
            JsonNode msgNode = choice.path("message");
            String content = extractMessageText(msgNode);
            String finishReason = choice.path("finish_reason").asText("");
            String reasoning = com.tcl.csot.zhiye.service.llm.LlmDiagnostics.extractDeltaThinking(msgNode);

            // 若推理模型把 max_tokens 全耗在 reasoning_content 上或触发 length 截断导致 content 为空，放宽 max_tokens 自动补救一次；
            // 仅在实际存在 reasoning 输出时才附带 reasoning_effort=low，若网关拒收（400/422）则去掉该字段重试一次
            if (content.isBlank() && ("length".equalsIgnoreCase(finishReason) || !reasoning.isBlank())) {
                int retryTokens = Math.min(MAX_TOKENS, Math.max(maxTokens * 2, 2048));
                boolean useLowReasoning = !reasoning.isBlank();
                ObjectNode retryBody = buildUpstreamBody(route.model(), retryTokens, out, wantJson, useLowReasoning);
                var res2 = upstream.send(route, "POST", "/chat/completions", Json.write(retryBody).getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(90), 1);
                String text2;
                try (InputStream in = res2.body()) { text2 = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
                if (useLowReasoning && (res2.statusCode() == 400 || res2.statusCode() == 422)) {
                    ObjectNode fallbackBody = buildUpstreamBody(route.model(), retryTokens, out, wantJson, false);
                    res2 = upstream.send(route, "POST", "/chat/completions", Json.write(fallbackBody).getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(90), 1);
                    try (InputStream in = res2.body()) { text2 = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
                }
                if (res2.statusCode() >= 200 && res2.statusCode() < 300) {
                    JsonNode n2 = Json.read(text2);
                    JsonNode u2 = com.tcl.csot.zhiye.service.llm.UsageService.findUsage(n2);
                    if (u2 != null && usageService != null) {
                        usageService.record(appId, ws, null, null, uid, effStage, route.provider(), route.model(), u2);
                    }
                    if (u2 != null) {
                        totalPromptTokens += Math.max(0L, u2.path("prompt_tokens").asLong(u2.path("input_tokens").asLong(0)));
                        totalCompletionTokens += Math.max(0L, u2.path("completion_tokens").asLong(u2.path("output_tokens").asLong(0)));
                    }
                    String content2 = extractMessageText(n2.path("choices").path(0).path("message"));
                    if (!content2.isBlank()) {
                        n = n2;
                        content = content2;
                        finishReason = n2.path("choices").path(0).path("finish_reason").asText("");
                    }
                }
            }

            if (content.isBlank()) {
                int dur = (int) (System.currentTimeMillis() - t0);
                log.warn("应用内 AI 返回空内容 app={} model={} hasImages={} finishReason={} reasoningLen={}",
                        appId, route.model(), hasImages, finishReason, reasoning.length());
                recordAiLog("WARN", "APP_AI_EMPTY_CONTENT", ws, uid, appId, 200, dur,
                        "应用内 AI 返回 200 但正文为空（" + route.model() + "）",
                        "finish_reason=" + finishReason + ", hasImages=" + hasImages + ", reasoningLen=" + reasoning.length(),
                        Map.of("model", route.model(), "hasImages", hasImages, "finishReason", finishReason));
            }

            long tokens = totalPromptTokens + totalCompletionTokens;
            usage.after(appId, uid, "ai", tokens);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("content", content);
            r.put("usage", Map.of("promptTokens", totalPromptTokens, "completionTokens", totalCompletionTokens));
            return r;
        } catch (ApiException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(HttpStatus.BAD_GATEWAY, "AI_UNAVAILABLE", "模型调用被中断");
        } catch (Exception e) {
            recordAiLog("ERROR", "APP_AI_EXCEPTION", ws, uid, appId, 502, (int) (System.currentTimeMillis() - t0),
                    "应用内 AI 调用异常：" + e.getMessage(), com.tcl.csot.zhiye.service.ops.PlatformLogService.stackTrace(e),
                    Map.of("model", route.model(), "hasImages", hasImages));
            throw new ApiException(HttpStatus.BAD_GATEWAY, "AI_UNAVAILABLE", "模型服务暂时不可用，请稍后重试");
        }
    }

    private static ObjectNode buildUpstreamBody(String model, int maxTokens, ArrayNode messages, boolean wantJson, boolean lowReasoning) {
        ObjectNode body = Json.obj();
        body.put("model", model);
        body.put("max_tokens", maxTokens);
        body.set("messages", messages.deepCopy());
        if (wantJson) body.putObject("response_format").put("type", "json_object");
        if (lowReasoning) body.put("reasoning_effort", "low");
        return body;
    }

    private static String extractImageUrl(JsonNode part) {
        JsonNode iu = part.get("image_url");
        if (iu != null) {
            if (iu.isTextual()) return iu.asText("");
            if (iu.isObject()) return iu.path("url").asText("");
        }
        return part.path("url").asText("");
    }

    private static void validateImageDataUrl(String url) {
        if (url == null || !DATA_URL.matcher(url).matches()) {
            throw ApiException.validation("图片要是 data:image/...;base64, 格式（png/jpg/webp/gif）");
        }
        if (url.length() * 3L / 4 > MAX_IMAGE_BYTES) {
            throw ApiException.validation("单张图片最大 4 MB，请先压缩");
        }
    }

    static String extractMessageText(JsonNode msg) {
        if (msg == null || msg.isMissingNode() || msg.isNull()) return "";
        JsonNode c = msg.get("content");
        if (c == null || c.isNull()) return "";
        if (c.isTextual()) return c.asText("");
        if (c.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode part : c) {
                if (part == null) continue;
                if (part.isTextual()) sb.append(part.asText(""));
                else if (part.isObject()) {
                    String t = part.path("text").asText(part.path("content").asText(""));
                    if (!t.isEmpty()) sb.append(t);
                }
            }
            return sb.toString();
        }
        return "";
    }

    static boolean isVisionUnsupportedError(String raw) {
        if (raw == null || raw.isBlank()) return false;
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.contains("image format")
                || lower.contains("image type")
                || lower.contains("decode")
                || lower.contains("corrupt")
                || lower.contains("invalid image")) {
            return false;
        }
        return lower.contains("not a multimodal")
                || lower.contains("does not support image")
                || lower.contains("does not support vision")
                || lower.contains("image_url is not supported")
                || lower.contains("unknown variant `image_url`")
                || (lower.contains("multimodal") && lower.contains("not support"))
                || (lower.contains("vision") && lower.contains("not support"))
                || (lower.contains("image_url") && lower.contains("not allowed"));
    }

    static String extractSafeUpstreamError(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String msg = raw.trim();
        try {
            JsonNode n = Json.read(raw);
            if (n != null && n.isObject()) {
                String m = n.path("error").path("message").asText(
                        n.path("message").asText(n.path("error").asText("")));
                if (!m.isBlank()) msg = m.trim();
            }
        } catch (Exception ignored) { }
        msg = com.tcl.csot.zhiye.util.LogRedactor.redact(msg).replaceAll("\\s+", " ");
        return msg.length() > 220 ? msg.substring(0, 220) + "…" : msg;
    }

    private void recordAiLog(String level, String action, String ws, String uid, String appId, int status, int durMs,
                             String summary, String detail, Map<String, Object> meta) {
        if (platformLogs == null) return;
        if ("WARN".equals(level)) platformLogs.warn("app_ai", action, ws, uid, appId, null, status, durMs, summary, detail, meta);
        else platformLogs.error("app_ai", action, ws, uid, appId, null, status, durMs, summary, detail, meta);
    }

    private void rateLimit(String appId) {
        if (rateLimit != null) {
            rateLimit.check("app-ai:" + appId, PER_MINUTE, 60, "AI_RATE_LIMITED",
                    "调用太频繁（每分钟最多 " + PER_MINUTE + " 次），请稍后再试");
            return;
        }
        long now = System.currentTimeMillis();
        Deque<Long> q = calls.computeIfAbsent(appId, k -> new ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && now - q.peekFirst() > 60_000) q.pollFirst();
            if (q.size() >= PER_MINUTE) throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "AI_RATE_LIMITED", "调用太频繁（每分钟最多 " + PER_MINUTE + " 次），请稍后再试");
            q.addLast(now);
        }
    }
}
