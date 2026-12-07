package com.tcl.csot.zhiye.client;

import com.tcl.csot.zhiye.exception.LlmException;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.service.llm.LlmRoute;
import com.tcl.csot.zhiye.service.llm.LlmRouter;
import com.tcl.csot.zhiye.service.llm.QuotaText;
import com.tcl.csot.zhiye.service.llm.UsageService;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.service.dev.FaultState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.net.http.HttpResponse;

/** Java 侧的非流式模型调用（生成计划等）；长度截断且正文为空时提高预算重试一次。 */
@Component
public class KimiClient {
    private static final Logger log = LoggerFactory.getLogger(KimiClient.class);
    private static final int MAX_RETRY_TOKENS = 32000;
    private final UpstreamClient upstream;
    private final UsageService usage;
    private final FaultState faults;
    private final ZhiyeProperties props;
    private final LlmRouter router;

    public KimiClient(UpstreamClient upstream, UsageService usage, FaultState faults, ZhiyeProperties props, LlmRouter router) {
        this.upstream = upstream;
        this.usage = usage;
        this.faults = faults;
        this.props = props;
        this.router = router;
    }

    public String chat(String taskId, String system, String user, int maxTokens) throws LlmException {
        return chat(taskId, system, Json.obj().put("role", "user").put("content", user), maxTokens);
    }

    /** userMessage 是完整的 user 消息（content 可以是多模态数组，带图片） */
    public String chat(String taskId, String system, ObjectNode userMessage, int maxTokens) throws LlmException {
        if (faults.llmError()) throw new LlmException("模型服务暂不可用（注入的故障）");
        LlmRoute route;
        try {
            route = taskId == null ? upstream.localRoute() : router.forTask(taskId);
        } catch (ApiException e) {
            throw new LlmException("MODEL_ROUTE", e.getMessage());
        }
        ObjectNode effUserMsg = userMessage == null ? Json.obj().put("role", "user").put("content", "") : userMessage.deepCopy();
        boolean hasImages = hasImagePart(effUserMsg);
        if (hasImages && !route.local() && !route.multimodal()) {
            LlmRoute vision = router.visionFor(route.account());
            if (vision != null) route = vision;
        }
        if (hasImages && !route.multimodal()) {
            stripImageParts(effUserMsg);
        }
        ObjectNode body = Json.obj();
        body.put("model", route.model());
        body.put("reasoning_effort", "low");
        var msgs = body.putArray("messages");
        if (system != null) msgs.addObject().put("role", "system").put("content", system);
        msgs.add(effUserMsg);
        for (int attempt = 0; attempt < 2; attempt++) {
            int budget = attempt == 0 ? maxTokens : Math.min(MAX_RETRY_TOKENS, Math.max(maxTokens + 1, maxTokens * 2));
            body.put("max_tokens", budget);
            try {
                HttpResponse<InputStream> res = upstream.send(route, "POST", "/chat/completions", Json.write(body).getBytes());
                String text;
                try (InputStream in = res.body()) { text = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8); }
                if (res.statusCode() >= 400) {
                    // 上游错误体里才有配额/预算的依据（例如 exceeded_current_quota_error / insufficient_quota），
                    // 截断后带上，并按与 runner 相同的一套规则给出错误码
                    String detail = text.length() > 300 ? text.substring(0, 300) + "…" : text;
                    String code = codeFor(res.statusCode(), text);
                    if ("PROVIDER_QUOTA".equals(code)) throw new LlmException(code, QuotaText.exhausted(router.fivestar(), text));
                    if ("PROVIDER_RATE_LIMIT".equals(code)) throw new LlmException(code, QuotaText.rateLimited());
                    throw new LlmException(code, "模型服务返回错误（HTTP " + res.statusCode() + "）：" + detail);
                }
                JsonNode n = Json.read(text);
                JsonNode used = UsageService.findUsage(n);
                usage.record(null, null, taskId, null, null, "plan", route.provider(), route.model(), used);
                JsonNode choice = n.path("choices").path(0);
                JsonNode content = choice.path("message").path("content");
                if (content.isMissingNode() || content.isNull() || content.asText().isBlank()) {
                    int outputTokens = used == null ? 0 : used.path("completion_tokens").asInt(used.path("output_tokens").asInt(0));
                    boolean truncated = "length".equals(choice.path("finish_reason").asText()) || outputTokens >= budget;
                    if (attempt == 0 && truncated && budget < MAX_RETRY_TOKENS) {
                        log.warn("模型输出达到长度上限且正文为空，task={}，将预算从 {} 提高到 {} 后重试一次", taskId, budget,
                                Math.min(MAX_RETRY_TOKENS, Math.max(maxTokens + 1, maxTokens * 2)));
                        continue;
                    }
                    throw new LlmException(truncated ? "模型输出达到长度上限，仍未返回正文" : "模型没有返回内容");
                }
                return content.asText();
            } catch (LlmException e) {
                throw e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new LlmException("模型调用被中断", e);
            } catch (Exception e) {
                throw new LlmException("模型服务暂不可用：" + e.getMessage(), e);
            }
        }
        throw new LlmException("模型没有返回内容");
    }

    /** 与 runner/src/util.mjs 的 classifyError 保持同一套判断。织页不设任务级上限，额度类错误都来自上游（五星AI岛 / 供应商）。 */
    public static String codeFor(int status, String body) {
        String t = body == null ? "" : body.toLowerCase(java.util.Locale.ROOT);
        boolean hardLongQuota = t.contains("token_limited")
                || t.contains("user token limit exceeded")
                || t.contains("resets every 1w")
                || t.contains("resets every 1d")
                || t.contains("resets every 1m")
                || t.contains("current_quota")
                || t.contains("insufficient_quota")
                || t.contains("quota exceeded")
                || t.contains("usage limit");
        // 短时限流（TPM/RPM/QPS/RPS/每秒/每分钟/并发）：临时限流，不是长周期额度用完
        if (!hardLongQuota && java.util.regex.Pattern.compile("per minute|per second|\\btpm\\b|\\brpm\\b|\\bqps\\b|\\brps\\b|concurrency").matcher(t).find()) {
            return "PROVIDER_RATE_LIMIT";
        }
        if (hardLongQuota || t.contains("rate limit")) return "PROVIDER_QUOTA";
        boolean quotaWord = t.contains("quota") || t.contains("rate_limit") || t.contains("exceed");
        if (status == 429 && quotaWord) return "PROVIDER_QUOTA";
        // DeepSeek 余额不足是 402（Insufficient Balance）
        if (status == 402) return "PROVIDER_QUOTA";
        return "MODEL_ERROR";
    }

    private static boolean hasImagePart(JsonNode msg) {
        JsonNode content = msg == null ? null : msg.path("content");
        if (content == null || !content.isArray()) return false;
        for (JsonNode part : content) {
            if ("image_url".equals(part.path("type").asText())) return true;
        }
        return false;
    }

    private static void stripImageParts(ObjectNode msg) {
        JsonNode content = msg.path("content");
        if (!content.isArray()) return;
        var arr = (com.fasterxml.jackson.databind.node.ArrayNode) content;
        for (int i = 0; i < arr.size(); i++) {
            if (!"image_url".equals(arr.get(i).path("type").asText())) continue;
            arr.set(i, Json.obj().put("type", "text").put("text", "[图片已省略：当前模型不支持图片输入]"));
        }
    }

    /** 从模型输出中稳健地提取 JSON 对象（去掉代码块、前后说明文字） */
    public static JsonNode extractJson(String content) {
        if (content == null) return null;
        String s = content.trim();
        int fence = s.indexOf("```");
        if (fence >= 0) {
            int start = s.indexOf('\n', fence);
            int end = s.indexOf("```", start + 1);
            if (start > 0 && end > start) {
                try { return Json.M.readTree(s.substring(start + 1, end)); } catch (Exception ignored) { }
            }
        }
        int a = s.indexOf('{'), b = s.lastIndexOf('}');
        while (a >= 0 && b > a) {
            try { return Json.M.readTree(s.substring(a, b + 1)); } catch (Exception e) {
                a = s.indexOf('{', a + 1);
            }
        }
        return null;
    }
}
