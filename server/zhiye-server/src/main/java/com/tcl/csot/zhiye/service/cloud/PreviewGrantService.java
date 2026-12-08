package com.tcl.csot.zhiye.service.cloud;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 预览凭证签发与校验服务（api 与 site 共享，不限 Spring profile）：
 * - 单段路径嵌入短期 HMAC-SHA256 凭证：/p/{buildId}.{exp}.{roleCode}.{sig}/index.html
 * - 密钥由 zhiye.cloud.secret（ZHIYE_CLOUD_SECRET）按独立域前缀 SHA-256 派生，与 zt.* 令牌密钥域隔离
 * - exp 按 5 分钟桶量化（始终有效 25–30 分钟），保证 TanStack Query 轮询期间 previewUrl 稳定不抖动
 * - prod/k8s profile 下未配置独立密钥时快速失败（fail-fast）
 */
@Service
public class PreviewGrantService {
    private static final Logger log = LoggerFactory.getLogger(PreviewGrantService.class);
    static final String DEFAULT_DEV_SECRET = "zhiye-dev-cloud-secret-change-me";
    private static final String LEGACY_CLOUD_DEV_SECRET = "zhiye-cloud-dev-secret";
    private static final int MIN_PROD_SECRET_LENGTH = 24;
    private static final Set<String> WEAK_DEV_SECRETS = Set.of(
            DEFAULT_DEV_SECRET,
            LEGACY_CLOUD_DEV_SECRET,
            "dev",
            "changeme",
            "secret"
    );
    private static final String DOMAIN = "preview-grant:v1:";
    private static final Pattern BUILD_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,128}$");
    private static final Pattern LOGIN_PATTERN = Pattern.compile("^[a-zA-Z0-9._@-]{1,64}$");

    public record Grant(String buildId, long exp, String maxRole) {}

    private final SecretKeySpec hmacKey;

    @Autowired
    public PreviewGrantService(@Value("${zhiye.cloud.secret:}") String secret, Environment env) {
        this(resolveSecret(secret, env, isProdOrK8s(env)));
    }

    public PreviewGrantService(String secret) {
        this(resolveSecret(secret, null, isProdOrK8s(null)));
    }

    private PreviewGrantService(byte[] derivedKey) {
        this.hmacKey = new SecretKeySpec(derivedKey, "HmacSHA256");
    }

    private static byte[] resolveSecret(String secret, Environment env, boolean prodStrict) {
        String raw = secret;
        if ((raw == null || raw.isBlank()) && env == null) {
            String envSecret = System.getenv("ZHIYE_CLOUD_SECRET");
            if (envSecret != null && !envSecret.isBlank()) raw = envSecret;
        }
        String trimmed = raw == null ? "" : raw.trim();
        boolean isDefault = trimmed.isEmpty()
                || WEAK_DEV_SECRETS.contains(trimmed.toLowerCase(Locale.ROOT));
        boolean tooShort = trimmed.length() < MIN_PROD_SECRET_LENGTH;
        if (prodStrict && (isDefault || tooShort)) {
            throw new IllegalStateException("生产环境必须设置强度足够的 ZHIYE_CLOUD_SECRET（预览凭证的签名密钥），禁止为空、使用默认开发密钥或长度不足 "
                    + MIN_PROD_SECRET_LENGTH + " 字符");
        }
        String effective = raw == null || raw.isBlank() ? DEFAULT_DEV_SECRET : raw;
        if (isDefault) {
            log.warn("PreviewGrantService 正在使用默认开发密钥 zhiye.cloud.secret；生产环境请务必通过环境变量 ZHIYE_CLOUD_SECRET 配置独立强密钥");
        }
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest((DOMAIN + effective).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean isProdOrK8s(Environment env) {
        if (env != null) {
            for (String p : env.getActiveProfiles()) {
                if ("prod".equalsIgnoreCase(p) || "k8s".equalsIgnoreCase(p)) return true;
            }
            return false;
        }
        String profiles = System.getenv().getOrDefault("SPRING_PROFILES_ACTIVE", "");
        for (String p : profiles.split(",")) {
            String t = p.trim();
            if ("prod".equalsIgnoreCase(t) || "k8s".equalsIgnoreCase(t)) return true;
        }
        return false;
    }

    public String signSegment(String buildId) {
        return signSegment(buildId, "admin");
    }

    public String signSegment(String buildId, String maxRole) {
        return signSegmentAt(buildId, maxRole, Instant.now());
    }

    /** 按指定基准时间签发（按 5 分钟桶量化 exp，使同一窗口内签名稳定且有效期落在 25–30 分钟）。 */
    public String signSegmentAt(String buildId, String maxRole, Instant now) {
        if (buildId == null || !BUILD_ID_PATTERN.matcher(buildId).matches()) {
            throw new IllegalArgumentException("Invalid buildId: " + buildId);
        }
        String code = roleToCode(maxRole);
        if (code == null) {
            throw new IllegalArgumentException("Unsupported preview maxRole: " + maxRole);
        }
        long epoch = now.getEpochSecond();
        long exp = ((epoch / 300) + 1) * 300 + 1500;
        String sig = hmac(DOMAIN + buildId + ":" + exp + ":" + code);
        return buildId + "." + exp + "." + code + "." + sig;
    }

    public Grant verify(String segment) {
        return verifyAt(segment, Instant.now());
    }

    Grant verifyAt(String segment, Instant now) {
        if (segment == null || segment.isBlank()
                || segment.contains("..") || segment.contains("/")
                || segment.contains("\\") || segment.contains(";")) {
            return null;
        }
        String[] parts = segment.split("\\.", -1);
        if (parts.length != 4) return null;
        String buildId = parts[0];
        String expStr = parts[1];
        String code = parts[2];
        String sig = parts[3];
        if (!BUILD_ID_PATTERN.matcher(buildId).matches()) return null;
        String maxRole = codeToRole(code);
        if (maxRole == null) return null;
        if (expStr.isEmpty() || expStr.length() > 18 || sig.isEmpty()) return null;
        for (int i = 0; i < expStr.length(); i++) {
            char c = expStr.charAt(i);
            if (c < '0' || c > '9') return null;
        }
        long exp;
        try {
            exp = Long.parseLong(expStr);
        } catch (NumberFormatException e) {
            return null;
        }
        if (exp <= 0) return null;
        String expected = hmac(DOMAIN + buildId + ":" + exp + ":" + code);
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), sig.getBytes(StandardCharsets.UTF_8))) {
            return null;
        }
        if (exp < now.getEpochSecond()) return null;
        return new Grant(buildId, exp, maxRole);
    }

    public static int roleRank(String role) {
        if (role == null) return -1;
        if ("admin".equals(role)) return 2;
        if ("member".equals(role) || role.startsWith("member:")) return 1;
        if ("anon".equals(role)) return 0;
        return -1;
    }

    public static boolean isAllowedEffectiveRole(String requestedAs, String grantMaxRole) {
        if (requestedAs == null || requestedAs.isBlank()) return false;
        boolean valid = "admin".equals(requestedAs)
                || "member".equals(requestedAs)
                || "anon".equals(requestedAs)
                || (requestedAs.startsWith("member:") && LOGIN_PATTERN.matcher(requestedAs.substring("member:".length())).matches());
        if (!valid) return false;
        int reqRank = roleRank(requestedAs);
        int maxRank = roleRank(grantMaxRole);
        return reqRank >= 0 && maxRank >= 0 && reqRank <= maxRank;
    }

    private static String roleToCode(String role) {
        if (role == null) return null;
        return switch (role) {
            case "admin" -> "a";
            case "member" -> "m";
            case "anon" -> "n";
            default -> null;
        };
    }

    private static String codeToRole(String code) {
        if (code == null) return null;
        return switch (code) {
            case "a" -> "admin";
            case "m" -> "member";
            case "n" -> "anon";
            default -> null;
        };
    }

    private String hmac(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(hmacKey);
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
