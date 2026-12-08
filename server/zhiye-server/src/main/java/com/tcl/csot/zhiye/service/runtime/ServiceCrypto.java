package com.tcl.csot.zhiye.service.runtime;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.Set;

/** AES-256-GCM 密文与 HMAC 预览签名工具：加密单体应用环境变量/数据库凭证，并签发隔离域名预览令牌。 */
@Component
public class ServiceCrypto {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ServiceCrypto.class);
    private static final String DEFAULT_DEV_SECRET = "zhiye-dev-cloud-secret-change-me";
    private static final String LEGACY_CLOUD_DEV_SECRET = "zhiye-cloud-dev-secret";
    private static final int MIN_PROD_SECRET_LENGTH = 24;
    private static final Set<String> WEAK_DEV_SECRETS = Set.of(
            DEFAULT_DEV_SECRET,
            LEGACY_CLOUD_DEV_SECRET,
            "dev",
            "changeme",
            "secret"
    );
    private static final SecureRandom RNG = new SecureRandom();
    private final String baseSecret;
    private final SecretKeySpec key;
    private final SecretKeySpec hmacKey;

    @Autowired
    public ServiceCrypto(@Value("${zhiye.cloud.secret:" + DEFAULT_DEV_SECRET + "}") String secret, Environment env) {
        this(secret, env, isProdOrK8s(env));
    }

    public ServiceCrypto(String secret) {
        this(secret, null, isProdOrK8s(null));
    }

    private ServiceCrypto(String secret, Environment env, boolean prodStrict) {
        try {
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
                throw new IllegalStateException("生产环境必须设置强度足够的 ZHIYE_CLOUD_SECRET（zhiye.cloud.secret），禁止为空、使用默认开发密钥或长度不足 "
                        + MIN_PROD_SECRET_LENGTH + " 字符");
            }
            String base = raw == null || raw.isBlank() ? "dev" : raw;
            this.baseSecret = base;
            if (isDefault) {
                log.warn("ServiceCrypto 正在使用默认开发密钥 zhiye.cloud.secret；生产环境请务必通过环境变量 ZHIYE_CLOUD_SECRET 配置独立强密钥");
            }
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(("zhiye-service-env:" + base).getBytes(StandardCharsets.UTF_8));
            this.key = new SecretKeySpec(hash, "AES");
            byte[] macHash = MessageDigest.getInstance("SHA-256")
                    .digest(("zhiye-service-preview:" + base).getBytes(StandardCharsets.UTF_8));
            this.hmacKey = new SecretKeySpec(macHash, "HmacSHA256");
        } catch (IllegalStateException e) {
            throw e;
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

    /** 基于平台主密钥按业务域派生独立 HMAC 密钥，避免子服务硬编码默认密钥。 */
    public byte[] deriveHmacKey(String domain) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest((domain + ":" + baseSecret).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 签发工作台隔离域名预览令牌（有效期 12 小时）。 */
    public String signPreviewToken(String appId) {
        long exp = Instant.now().getEpochSecond() + 12 * 3600L;
        String payload = appId + "." + exp;
        return payload + "." + hmac(payload);
    }

    /** 校验工作台隔离域名预览令牌。 */
    public boolean verifyPreviewToken(String appId, String token) {
        if (appId == null || token == null || token.isBlank()) return false;
        String[] parts = token.split("\\.");
        if (parts.length != 3 || !appId.equals(parts[0])) return false;
        try {
            long exp = Long.parseLong(parts[1]);
            if (exp < Instant.now().getEpochSecond()) return false;
            String expected = hmac(parts[0] + "." + parts[1]);
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), parts[2].getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    /** 签发平台内部控制面调用令牌（供只读 zhiye-site 委托 zhiye-api 执行缺省/新版本预览构建，有效期 120 秒）。 */
    public String signInternalServiceToken(String appId, String action) {
        long exp = Instant.now().getEpochSecond() + 120L;
        String payload = "internal:" + action + ":" + appId + "." + exp;
        return payload + "." + hmac(payload);
    }

    /** 校验平台内部控制面调用令牌。 */
    public boolean verifyInternalServiceToken(String appId, String action, String token) {
        if (appId == null || action == null || token == null || token.isBlank()) return false;
        String prefix = "internal:" + action + ":" + appId + ".";
        if (!token.startsWith(prefix)) return false;
        String rest = token.substring(prefix.length());
        int dot = rest.indexOf('.');
        if (dot <= 0) return false;
        try {
            long exp = Long.parseLong(rest.substring(0, dot));
            if (exp < Instant.now().getEpochSecond()) return false;
            String sig = rest.substring(dot + 1);
            String expected = hmac(prefix + exp);
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), sig.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    private String hmac(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(hmacKey);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public String encrypt(String plain) {
        if (plain == null) return "";
        try {
            byte[] iv = new byte[12];
            RNG.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(ct, 0, out, iv.length, ct.length);
            return "v1:" + Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            throw new IllegalStateException("加密环境变量失败", e);
        }
    }

    public String decrypt(String enc) {
        if (enc == null || enc.isEmpty()) return "";
        if (!enc.startsWith("v1:")) return enc;
        try {
            byte[] raw = Base64.getDecoder().decode(enc.substring(3));
            byte[] iv = new byte[12];
            byte[] ct = new byte[raw.length - 12];
            System.arraycopy(raw, 0, iv, 0, 12);
            System.arraycopy(raw, 12, ct, 0, ct.length);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
            return new String(c.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("解密环境变量失败", e);
        }
    }
}
