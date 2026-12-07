package com.tcl.csot.zhiye.service.llm;

import com.tcl.csot.zhiye.client.KimiClient;
import com.tcl.csot.zhiye.service.cloud.FunctionService;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.channels.ClosedChannelException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 生产日志（16,487 行全量审计）显性与隐藏问题深度加固单元测试：
 * 覆盖上下文贴边超限解析、Bifrost raw_request 脱敏、403/404 模型不可用、多模态不支持判定、
 * 客户端断流识别、multipart/推理字段解析、/help 反引号链接清洗、配额 vs 瞬时限流分类、
 * 云函数分级超时与 base64 堆栈脱敏、小织提示词约束。
 */
class ProdLogDeepHardeningTest {

    @Test
    void parseContextOverflowMatchesProdL485AndComputesSafeBudget() {
        String prodL485 = "This model's maximum context length is 262144 tokens. "
                + "However, you requested 32768 output tokens and your prompt contains at least 229377 input tokens.";
        LlmDiagnostics.ContextOverflow ov = LlmDiagnostics.parseContextOverflow(prodL485);
        assertThat(ov).isNotNull();
        assertThat(ov.maxContextTokens()).isEqualTo(262144);
        assertThat(ov.inputTokens()).isEqualTo(229377);
        assertThat(ov.requestedOutputTokens()).isEqualTo(32768);
        // 262144 - 229377 - 256 = 32511
        assertThat(ov.safeOutputBudget(32768)).isEqualTo(32511);

        // 余量不足 1024 时返回 -1，避免无意义重试
        String tight = "maximum context length is 262144 tokens. prompt contains 261500 input tokens.";
        LlmDiagnostics.ContextOverflow tightOv = LlmDiagnostics.parseContextOverflow(tight);
        assertThat(tightOv).isNotNull();
        assertThat(tightOv.safeOutputBudget(4096)).isEqualTo(-1);

        // 反向语序兼容
        String alt = "Your prompt contains 120000 input tokens while maximum context length is 128000 tokens.";
        LlmDiagnostics.ContextOverflow altOv = LlmDiagnostics.parseContextOverflow(alt);
        assertThat(altOv).isNotNull();
        assertThat(altOv.safeOutputBudget(16384)).isEqualTo(128000 - 120000 - 256);

        assertThat(LlmDiagnostics.parseContextOverflow("normal bad request")).isNull();
    }

    @Test
    void scrubErrorBodyStripsBifrostRawRequestAndTruncatedJson() {
        String bifrost403 = """
                {
                  "error": {"code": "AccessDenied.Unpurchased", "message": "Access to model denied"},
                  "raw_request": {"messages": [{"role": "system", "content": "SECRET_TOP_LEVEL_PROMPT"}]},
                  "extra_fields": {
                    "provider": "bailian",
                    "raw_request": {"messages": [{"role": "system", "content": "SECRET_NESTED_SYSTEM_PROMPT"}]},
                    "request_body": "SECRET_BODY",
                    "raw_response": "SECRET_RESP"
                  }
                }
                """;
        String scrubbed = LlmDiagnostics.scrubErrorBody(bifrost403, 2000);
        assertThat(scrubbed)
                .contains("AccessDenied.Unpurchased")
                .contains("bailian")
                .doesNotContain("SECRET_TOP_LEVEL_PROMPT")
                .doesNotContain("SECRET_NESTED_SYSTEM_PROMPT")
                .doesNotContain("SECRET_BODY")
                .doesNotContain("SECRET_RESP")
                .doesNotContain("raw_request");

        // 非完整截断 JSON 也能安全剥离 raw_request 尾部
        String truncated = "{\"error\":{\"message\":\"denied\"},\"extra_fields\":{\"raw_request\":{\"messages\":[{\"role\":\"system\",\"content\":\"SECRET_PARTIAL";
        String scrubbedTrunc = LlmDiagnostics.scrubErrorBody(truncated, 2000);
        assertThat(scrubbedTrunc)
                .contains("denied")
                .contains("[raw_request omitted]")
                .doesNotContain("SECRET_PARTIAL");

        // 仍执行长度上限截断
        String huge = "{\"error\":{\"message\":\"" + "a".repeat(300) + "\"}}";
        assertThat(LlmDiagnostics.scrubErrorBody(huge, 80).length()).isLessThanOrEqualTo(81);
    }

    @Test
    void isModelUnavailableRecognizes403And404Only() {
        assertThat(LlmDiagnostics.isModelUnavailable(403, "{\"code\":\"AccessDenied.Unpurchased\"}")).isTrue();
        assertThat(LlmDiagnostics.isModelUnavailable(403, "Access to model denied")).isTrue();
        assertThat(LlmDiagnostics.isModelUnavailable(403, "not eligible for using the model")).isTrue();
        assertThat(LlmDiagnostics.isModelUnavailable(403, "not in the platform free catalog")).isTrue();
        assertThat(LlmDiagnostics.isModelUnavailable(404, "Model not found: foo")).isTrue();
        assertThat(LlmDiagnostics.isModelUnavailable(404, "no running instances available")).isTrue();

        assertThat(LlmDiagnostics.isModelUnavailable(403, "csrf token invalid")).isFalse();
        assertThat(LlmDiagnostics.isModelUnavailable(400, "Model not found")).isFalse();
        assertThat(LlmDiagnostics.isModelUnavailable(500, "AccessDenied.Unpurchased")).isFalse();
    }

    @Test
    void isVisionUnsupportedExcludesCorruptImageErrors() {
        assertThat(LlmDiagnostics.isVisionUnsupportedError("this is not a multimodal model")).isTrue();
        assertThat(LlmDiagnostics.isVisionUnsupportedError("model does not support image input")).isTrue();
        assertThat(LlmDiagnostics.isVisionUnsupportedError("unknown variant `image_url`, expected `text`")).isTrue();
        assertThat(LlmDiagnostics.isVisionUnsupportedError("image_url is not supported by this model")).isTrue();

        // 损坏/格式错误不能误判为模型不支持多模态
        assertThat(LlmDiagnostics.isVisionUnsupportedError("unsupported image format: image/bmp")).isFalse();
        assertThat(LlmDiagnostics.isVisionUnsupportedError("failed to decode image_url payload")).isFalse();
        assertThat(LlmDiagnostics.isVisionUnsupportedError("invalid image data (corrupt header)")).isFalse();
    }

    @Test
    void isClientDisconnectDistinguishesClientAbortFromUpstreamTimeout() {
        assertThat(LlmDiagnostics.isClientDisconnect(new IOException("Broken pipe"))).isTrue();
        assertThat(LlmDiagnostics.isClientDisconnect(new IOException("Connection reset by peer"))).isTrue();
        assertThat(LlmDiagnostics.isClientDisconnect(new ClosedChannelException())).isTrue();
        assertThat(LlmDiagnostics.isClientDisconnect(
                new RuntimeException("outer", new IOException("ServletOutputStream failed to flush")))).isTrue();

        assertThat(LlmDiagnostics.isClientDisconnect(new SocketTimeoutException("Read timed out"))).isFalse();
        assertThat(LlmDiagnostics.isClientDisconnect(new IOException("upstream gateway timeout"))).isFalse();
    }

    @Test
    void extractDeltaTextAndThinkingCoverMultipartAndAllReasoningFields() {
        assertThat(LlmDiagnostics.extractDeltaText(Json.read("\"纯文本\""))).isEqualTo("纯文本");
        assertThat(LlmDiagnostics.extractDeltaText(Json.read("""
                [{"type":"text","text":"A"},{"type":"image_url","url":"x"},{"type":"output_text","text":"B"}]
                """))).isEqualTo("AB");
        assertThat(LlmDiagnostics.extractDeltaText(Json.read("{\"text\":\"obj\"}"))).isEqualTo("obj");

        assertThat(LlmDiagnostics.extractDeltaThinking(Json.read("{\"reasoning_content\":\"r1\"}"))).isEqualTo("r1");
        assertThat(LlmDiagnostics.extractDeltaThinking(Json.read("{\"reasoning\":\"r2\"}"))).isEqualTo("r2");
        assertThat(LlmDiagnostics.extractDeltaThinking(Json.read("{\"thinking\":\"r3\"}"))).isEqualTo("r3");
        assertThat(LlmDiagnostics.extractDeltaThinking(Json.read("{\"reasoning_text\":\"r4\"}"))).isEqualTo("r4");
        assertThat(LlmDiagnostics.extractDeltaThinking(Json.read("""
                {"reasoning_details":[{"text":"d1"},{"summary":"d2"}]}
                """))).contains("d1");
    }

    @Test
    void unwrapBacktickHelpLinksOnlyUnwrapsHelpMarkdownLinks() {
        String raw = "详见 `[云服务](/help/cloud)` 与 `[首页](/help)`，但保留 `const x = 1` 和 `[外链](https://example.com)` 的代码块。";
        String out = LlmDiagnostics.unwrapBacktickHelpLinks(raw);
        assertThat(out)
                .contains("详见 [云服务](/help/cloud) 与 [首页](/help)")
                .contains("`const x = 1`")
                .contains("`[外链](https://example.com)`");
    }

    @Test
    void quotaClassificationAndBifrostWindowHintMatchProdLog() {
        String bifrostWeekly = "{\"error\":{\"type\":\"token_limited\",\"message\":\"User-level rate limit exceeded: user token limit exceeded (60036472/60000000, resets every 1w)\"}}";
        assertThat(KimiClient.codeFor(429, bifrostWeekly)).isEqualTo("PROVIDER_QUOTA");
        assertThat(QuotaText.windowHint(bifrostWeekly)).isEqualTo("60.0M/60.0M，每周重置");
        assertThat(QuotaText.exhausted(true, bifrostWeekly))
                .contains("五星AI岛")
                .contains("60.0M/60.0M，每周重置");
        assertThat(QuotaText.exhausted(false, bifrostWeekly))
                .contains("60.0M/60.0M，每周重置");

        assertThat(QuotaText.windowHint("limit (1500000/1000000, resets every 1d)")).isEqualTo("1.5M/1.0M，每日重置");
        assertThat(QuotaText.windowHint("limit (50000/50000, resets every 1h)")).isEqualTo("50.0K/50.0K，每小时重置");

        // 瞬时速率/并发限流归为 PROVIDER_RATE_LIMIT
        assertThat(KimiClient.codeFor(429, "{\"message\":\"Too many requests per second\"}")).isEqualTo("PROVIDER_RATE_LIMIT");
        assertThat(KimiClient.codeFor(429, "{\"message\":\"QPS limit exceeded\"}")).isEqualTo("PROVIDER_RATE_LIMIT");
        assertThat(KimiClient.codeFor(429, "{\"message\":\"TPM per minute reached\"}")).isEqualTo("PROVIDER_RATE_LIMIT");
        assertThat(KimiClient.codeFor(429, "{\"message\":\"concurrency exceeded\"}")).isEqualTo("PROVIDER_RATE_LIMIT");
        // 同时出现 token_limited 与 per minute 时仍保护为 PROVIDER_QUOTA
        assertThat(KimiClient.codeFor(429, "{\"type\":\"token_limited\",\"message\":\"resets every 1w (not per minute)\"}")).isEqualTo("PROVIDER_QUOTA");
    }

    @Test
    void functionServiceTimeoutsAndStackSanitization() {
        assertThat(FunctionService.timeoutSecondsFor("export default async (a, ctx) => ctx.db.list('t')", false)).isEqualTo(10);
        assertThat(FunctionService.timeoutSecondsFor("export default async (a, ctx) => ctx.source.query('erp')", false)).isEqualTo(30);
        assertThat(FunctionService.timeoutSecondsFor("export default async (a, ctx) => ctx.bitable.list()", false)).isEqualTo(30);
        assertThat(FunctionService.timeoutSecondsFor("export default async (a, ctx) => ctx.feishu.send()", false)).isEqualTo(30);
        assertThat(FunctionService.timeoutSecondsFor("export default async (a, ctx) => ctx.org.search()", false)).isEqualTo(30);
        assertThat(FunctionService.timeoutSecondsFor("export default async (a, ctx) => ctx.ai.chat('hi')", false)).isEqualTo(90);
        // 语法校验模式始终保持 10s
        assertThat(FunctionService.timeoutSecondsFor("export default async (a, ctx) => ctx.ai.chat('hi')", true)).isEqualTo(10);

        String leakedStack = "TypeError: Cannot read properties of null\n"
                + "    at handler (data:application/typescript;base64,ZXhwb3J0IGRlZmF1bHQgYXN5bmMgKCkgPT4ge30=:12:5)\n"
                + "    at file:///opt/zhiye/host.ts:99:3";
        String clean = FunctionService.sanitizeStack("ai_extract", leakedStack);
        assertThat(clean)
                .doesNotContain("data:application/typescript;base64")
                .doesNotContain("ZXhwb3J0")
                .contains("functions/ai_extract.ts:12:5");
    }
}
