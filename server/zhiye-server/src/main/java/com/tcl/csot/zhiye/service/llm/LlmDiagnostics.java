package com.tcl.csot.zhiye.service.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.util.LogRedactor;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 模型网关与多助手共享的诊断、字段兼容与错误分类工具：
 * - 剥离 Bifrost/代理错误体里回显的 raw_request（防止完整系统提示词与 base64 图片泄入 platform_event_log）；
 * - 统一识别多模态不支持、模型未开通/下线（403/404）、客户端主动断流、以及上下文贴边超限（用于自动收紧 max_tokens）；
 * - 统一解析 OpenAI 兼容 multipart content 与多网关推理字段（reasoning_content / reasoning / thinking / reasoning_text / reasoning_details）。
 */
public final class LlmDiagnostics {
    private static final Pattern CONTEXT_OVERFLOW_RE = Pattern.compile(
            "maximum context length is\\s+(\\d+)\\s+tokens.*?(?:requested\\s+(\\d+)\\s+output tokens.*?)?prompt contains\\s+(?:at least\\s+)?(\\d+)\\s+input tokens",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern CONTEXT_OVERFLOW_ALT_RE = Pattern.compile(
            "prompt contains\\s+(?:at least\\s+)?(\\d+)\\s+input tokens.*?maximum context length is\\s+(\\d+)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern BACKTICK_HELP_LINK_RE = Pattern.compile(
            "`(\\[[^\\]\\n]{1,60}\\]\\(/help(?:/[a-zA-Z0-9_/-]*)?\\))`");

    private LlmDiagnostics() {}

    public record ContextOverflow(int maxContextTokens, int inputTokens, int requestedOutputTokens) {
        /** 计算安全可用的 output token 上限（预留 256 token 边界缓冲）；余量不足 1024 返回 -1 交由上层裁剪上下文。 */
        public int safeOutputBudget(int currentMaxTokens) {
            int headroom = maxContextTokens - inputTokens - 256;
            if (headroom < 1024) return -1;
            int cap = currentMaxTokens > 0 ? Math.min(currentMaxTokens - 1, headroom) : headroom;
            return cap >= 1024 ? cap : -1;
        }
    }

    /** 解析 vLLM / Bifrost 上下文超限 400 错误中的窗口大小与输入 token 数。 */
    public static ContextOverflow parseContextOverflow(String raw) {
        if (raw == null || raw.isBlank()) return null;
        Matcher m = CONTEXT_OVERFLOW_RE.matcher(raw);
        if (m.find()) {
            try {
                int ctx = Integer.parseInt(m.group(1));
                int reqOut = m.group(2) != null ? Integer.parseInt(m.group(2)) : 0;
                int input = Integer.parseInt(m.group(3));
                if (ctx > 0 && input > 0) return new ContextOverflow(ctx, input, reqOut);
            } catch (NumberFormatException ignored) { }
        }
        Matcher m2 = CONTEXT_OVERFLOW_ALT_RE.matcher(raw);
        if (m2.find()) {
            try {
                int input = Integer.parseInt(m2.group(1));
                int ctx = Integer.parseInt(m2.group(2));
                if (ctx > 0 && input > 0) return new ContextOverflow(ctx, input, 0);
            } catch (NumberFormatException ignored) { }
        }
        return null;
    }

    /** 清理上游错误体：删除 extra_fields.raw_request / raw_request / request_body 避免系统提示词与附件泄露到日志表，并脱敏截断。 */
    public static String scrubErrorBody(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) return "";
        String cleaned = raw.trim();
        try {
            JsonNode tree = Json.M.readTree(cleaned);
            if (tree != null && tree.isObject()) {
                stripRawRequestFields((ObjectNode) tree);
                cleaned = Json.write(tree);
            }
        } catch (Exception ignored) {
            // 非完整 JSON（例如被上游截断的 Bifrost 错误体）：直接按关键字截去 raw_request 尾部
            int rr = cleaned.indexOf("\"raw_request\"");
            if (rr > 0) {
                cleaned = cleaned.substring(0, rr).replaceAll("[,\\s]+$", "") + " [raw_request omitted]";
            }
        }
        cleaned = LogRedactor.redact(cleaned);
        if (maxLen > 0 && cleaned.length() > maxLen) {
            return cleaned.substring(0, maxLen) + "…";
        }
        return cleaned;
    }

    private static void stripRawRequestFields(ObjectNode obj) {
        obj.remove("raw_request");
        obj.remove("request_body");
        obj.remove("raw_response");
        JsonNode ef = obj.get("extra_fields");
        if (ef instanceof ObjectNode efo) {
            efo.remove("raw_request");
            efo.remove("request_body");
            efo.remove("raw_response");
        }
    }

    /** 识别模型未开通/无权限（403 AccessDenied.Unpurchased）或已下线/无实例（404 Model not found）。 */
    public static boolean isModelUnavailable(int status, String raw) {
        if (status != 403 && status != 404) return false;
        String lower = raw == null ? "" : raw.toLowerCase(Locale.ROOT);
        if (status == 403) {
            return lower.contains("unpurchased")
                    || lower.contains("access to model denied")
                    || lower.contains("eligible for using the model")
                    || lower.contains("model access")
                    || lower.contains("not in the platform free catalog");
        }
        return lower.contains("model not found")
                || lower.contains("no running instances")
                || lower.contains("does not exist")
                || lower.contains("notfound");
    }

    /** 识别模型本身不支持图片/多模态输入（排除损坏图片或不支持的图片格式）。 */
    public static boolean isVisionUnsupportedError(String raw) {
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

    /** 判断流中断是否属于下游客户端主动断开（Broken pipe / Connection reset / ClosedChannelException），而非上游超时故障。 */
    public static boolean isClientDisconnect(Throwable e) {
        Throwable cur = e;
        int depth = 0;
        while (cur != null && depth++ < 8) {
            String cn = cur.getClass().getName();
            if (cn.contains("ClientAbortException")
                    || cn.contains("AsyncRequestNotUsableException")
                    || cn.contains("ClosedChannelException")) {
                return true;
            }
            String m = cur.getMessage();
            if (m != null) {
                String lower = m.toLowerCase(Locale.ROOT);
                if (lower.contains("broken pipe")
                        || lower.contains("connection reset by peer")
                        || lower.contains("closedchannelexception")
                        || lower.contains("servletoutputstream failed to flush")
                        || lower.contains("connection aborted")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    /** 兼容纯字符串与 OpenAI multipart 数组/对象格式的 delta.content。 */
    public static String extractDeltaText(JsonNode node) {
        if (node == null || node.isNull()) return "";
        if (node.isTextual()) return node.asText();
        if (node.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode part : node) {
                if (part == null || part.isNull()) continue;
                if (part.isTextual()) {
                    sb.append(part.asText());
                } else if (part.isObject()) {
                    String type = part.path("type").asText("");
                    if (type.isEmpty() || "text".equals(type) || "output_text".equals(type)) {
                        String t = part.path("text").asText("");
                        if (t.isEmpty() && part.path("content").isTextual()) t = part.path("content").asText("");
                        sb.append(t);
                    }
                }
            }
            return sb.toString();
        }
        if (node.isObject()) {
            return node.path("text").asText("");
        }
        return "";
    }

    /** 兼容 reasoning_content / reasoning / thinking / reasoning_text / reasoning_details 五种推理字段命名。 */
    public static String extractDeltaThinking(JsonNode delta) {
        if (delta == null || !delta.isObject()) return "";
        for (String key : List.of("reasoning_content", "reasoning", "thinking", "reasoning_text")) {
            String v = extractDeltaText(delta.get(key));
            if (!v.isEmpty()) return v;
        }
        JsonNode details = delta.get("reasoning_details");
        if (details != null && details.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode item : details) {
                if (item == null || item.isNull()) continue;
                if (item.isTextual()) sb.append(item.asText());
                else if (item.isObject()) {
                    String t = item.path("text").asText("");
                    if (t.isEmpty()) t = item.path("summary").asText("");
                    if (t.isEmpty()) t = item.path("content").asText("");
                    sb.append(t);
                }
            }
            return sb.toString();
        }
        return "";
    }

    /** 去掉知识库中误用反引号包裹的站内帮助链接（如 `[5 分钟上手](/help/...)` → [5 分钟上手](/help/...)），避免机器人输出不可点击代码。 */
    public static String unwrapBacktickHelpLinks(String md) {
        if (md == null || md.isEmpty() || !md.contains("(/help")) return md;
        return BACKTICK_HELP_LINK_RE.matcher(md).replaceAll("$1");
    }

    /** 去除单次模型/路由名里的快速思考关闭策略标记。 */
    public static boolean supportsThinkingDisable(LlmRoute route) {
        if (route == null) return false;
        String id = ((route.model() == null ? "" : route.model()) + " "
                + (route.provider() == null ? "" : route.provider())).toLowerCase(Locale.ROOT);
        return id.contains("kimi") || id.contains("moonshot") || id.contains("glm") || id.contains("deepseek");
    }
}
