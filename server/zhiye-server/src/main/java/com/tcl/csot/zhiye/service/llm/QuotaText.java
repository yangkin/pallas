package com.tcl.csot.zhiye.service.llm;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 额度用完时给用户看的话：五星模式下说明是五星AI岛的个人额度，并带上重置时间（llm-gateway 错误体里有的话）。 */
public final class QuotaText {
    private static final Pattern RESET = Pattern.compile("\"(?:reset_at|token_next_reset_at|resetAt)\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern BIFROST_USAGE = Pattern.compile("\\((\\d{5,})\\s*/\\s*(\\d{5,})(?:,\\s*resets every\\s*([0-9]+[wdhm]))?\\)", Pattern.CASE_INSENSITIVE);
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("M月d日 HH:mm").withZone(ZoneId.of("Asia/Shanghai"));

    private QuotaText() {}

    /** 错误体里的重置时间（reset_at / token_next_reset_at / resetAt），格式化成北京时间；没有返回 null。错误体可能夹在 runner 的说明文字里，所以按正则找 */
    public static String resetAt(String body) {
        if (body == null) return null;
        Matcher m = RESET.matcher(body);
        if (!m.find()) return null;
        try { return FMT.format(Instant.parse(m.group(1))); } catch (Exception e) { return null; }
    }

    /** 从 Bifrost token_limited 错误体提取用量与周期说明，例如 "60.0M/60.0M，每周重置"。 */
    public static String windowHint(String body) {
        if (body == null || body.isBlank()) return null;
        Matcher m = BIFROST_USAGE.matcher(body);
        if (!m.find()) return null;
        try {
            long used = Long.parseLong(m.group(1));
            long limit = Long.parseLong(m.group(2));
            String cycle = m.group(3) == null ? "" : switch (m.group(3).toLowerCase(java.util.Locale.ROOT)) {
                case "1w" -> "，每周重置";
                case "1d" -> "，每日重置";
                case "1h" -> "，每小时重置";
                default -> "，每 " + m.group(3) + " 重置";
            };
            return formatTokens(used) + "/" + formatTokens(limit) + cycle;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String formatTokens(long n) {
        if (n >= 1_000_000L) return String.format(java.util.Locale.ROOT, "%.1fM", n / 1_000_000.0);
        if (n >= 1_000L) return String.format(java.util.Locale.ROOT, "%.1fK", n / 1_000.0);
        return String.valueOf(n);
    }

    public static String exhausted(boolean fivestar, String body) {
        String hint = windowHint(body);
        String hintSuffix = hint == null ? "" : "（" + hint + "）";
        if (!fivestar) return "模型服务配额已用完" + hintSuffix + "，请稍后重试或联系管理员";
        String at = resetAt(body);
        return "你在五星AI岛的本周模型额度已用完" + (at == null ? hintSuffix : "，" + at + " 重置" + hintSuffix) + "。";
    }

    /** 每分钟限流（TPM/RPM）：临时限制，明确告诉用户不是额度用完 */
    public static String rateLimited() {
        return "模型触发每分钟调用限流，请稍后重试（这是瞬时限制，不是额度用完）。";
    }
}
