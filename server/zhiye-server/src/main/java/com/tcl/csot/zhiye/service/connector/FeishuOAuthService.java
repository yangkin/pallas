package com.tcl.csot.zhiye.service.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.config.FeishuOAuthProperties;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.service.runtime.ServiceCrypto;
import com.tcl.csot.zhiye.util.Db;
import com.tcl.csot.zhiye.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工作区级飞书个人授权服务（OAuth 2.0 Device Flow / RFC 8628，与星Claw / lark-cli 同款协议，纯 Java 实现）。
 * <p>核心特点：
 * <ul>
 *   <li>不依赖平台全局飞书应用，也无需在飞书开放平台配置回调域名（Redirect URL）；</li>
 *   <li>引导员工直接复用五星AI岛星Claw已有的飞书应用 App ID + App Secret（AES-256-GCM 加密托管），不会顶掉星Claw登录态；</li>
 *   <li>自动适配权限组合：优先尝试全套可写权限，自动降级精准命中星Claw预批全家桶（多维表格只读 + 知识库 Wiki + 云文档 Docx + 电子表格 + 云空间搜索），也可兜底最小多维表格权限；</li>
 *   <li>单次有效 {@code refresh_token} 并发安全轮换（按工作区互斥锁原子写库）；</li>
 *   <li>同时运行在 {@code api} 与 {@code site} 两个 profile 中，保障预览态与已发布站点均可正常读取与续期。</li>
 * </ul>
 */
@Service
public class FeishuOAuthService {
    private static final Logger log = LoggerFactory.getLogger(FeishuOAuthService.class);
    private static final SecureRandom RNG = new SecureRandom();
    private static final long REFRESH_AHEAD_SECONDS = 120L;
    private static final String GRANT_DEVICE_CODE = "urn:ietf:params:oauth:grant-type:device_code";

    public static final String BRAND_FEISHU = "feishu";
    public static final String BRAND_LARK = "lark";

    public static final String SCOPE_MODE_AUTO = "auto";
    public static final String SCOPE_MODE_STARCLAW = "starclaw";
    public static final String SCOPE_MODE_READWRITE = "readwrite";
    public static final String SCOPE_MODE_READONLY = "readonly";
    public static final String SCOPE_MODE_CUSTOM = "custom";

    private static final String DEFAULT_FEISHU_API = "https://open.feishu.cn";
    private static final String DEFAULT_FEISHU_ACCOUNTS = "https://accounts.feishu.cn";
    private static final String DEFAULT_LARK_API = "https://open.larksuite.com";
    private static final String DEFAULT_LARK_ACCOUNTS = "https://accounts.larksuite.com";

    private final JdbcTemplate jdbc;
    private final ServiceCrypto secrets;
    private final FeishuOAuthProperties props;
    private final HttpClient http;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.transaction.support.TransactionTemplate txTemplate;

    private final ConcurrentHashMap<String, Object> wsLocks = new ConcurrentHashMap<>();

    public FeishuOAuthService(JdbcTemplate jdbc, ServiceCrypto secrets, FeishuOAuthProperties props) {
        this.jdbc = jdbc;
        this.secrets = secrets;
        this.props = props;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public record WorkspaceAppCredentials(String brand, String appId, String appSecret, String apiBase, String accountsBase) {}

    public record UserTokenResult(String accessToken, String apiBase, String grantedScopes, String feishuName) {}

    private static final class DeviceFlowSession {
        final String flowId;
        final String workspaceId;
        final String brand;
        final String appId;
        final String appSecret;
        final String apiBase;
        final String accountsBase;
        final String deviceCode;
        final String userCode;
        final String verificationUrl;
        final String requestedScope;
        final Instant expiresAt;
        volatile int intervalSeconds;

        DeviceFlowSession(String flowId, String workspaceId, String brand, String appId, String appSecret,
                          String apiBase, String accountsBase, String deviceCode, String userCode,
                          String verificationUrl, String requestedScope, int intervalSeconds, Instant expiresAt) {
            this.flowId = flowId;
            this.workspaceId = workspaceId;
            this.brand = brand;
            this.appId = appId;
            this.appSecret = appSecret;
            this.apiBase = apiBase;
            this.accountsBase = accountsBase;
            this.deviceCode = deviceCode;
            this.userCode = userCode;
            this.verificationUrl = verificationUrl;
            this.requestedScope = requestedScope;
            this.intervalSeconds = Math.max(1, intervalSeconds);
            this.expiresAt = expiresAt;
        }
    }

    // ==================== 状态查询 ====================

    public Map<String, Object> statusView(String ws) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hasApp", false);
        out.put("connected", false);
        out.put("status", "unconfigured");
        out.put("brand", BRAND_FEISHU);
        out.put("appId", "");
        out.put("starclawUrl", props.getStarclawUrl() == null ? "" : props.getStarclawUrl());
        out.put("canReadBitable", false);
        out.put("canWriteBitable", false);
        out.put("canReadWiki", false);
        out.put("canReadDocx", false);
        out.put("canReadSheets", false);
        out.put("canSearchDrive", false);

        if (ws == null || ws.isBlank()) return out;
        OAuthRow row = loadRow(ws);
        if (row == null) return out;

        boolean hasApp = !blank(row.appId) && !blank(row.appSecretEnc);
        boolean hasTokens = !blank(row.tokensEnc);
        boolean refreshExpired = row.refreshExpiresAt != null && row.refreshExpiresAt.isBefore(Instant.now());
        boolean connected = hasApp && hasTokens && "active".equals(row.status) && !refreshExpired;

        String effectiveStatus;
        if (!hasApp) effectiveStatus = "unconfigured";
        else if (connected) effectiveStatus = "active";
        else if (refreshExpired || "expired".equals(row.status)) effectiveStatus = "expired";
        else if ("error".equals(row.status)) effectiveStatus = "error";
        else effectiveStatus = "app_only";

        String scopes = row.grantedScopes == null ? "" : row.grantedScopes;
        out.put("hasApp", hasApp);
        out.put("brand", blank(row.brand) ? BRAND_FEISHU : row.brand);
        out.put("appId", row.appId == null ? "" : row.appId);
        out.put("connected", connected);
        out.put("status", effectiveStatus);
        if (!blank(row.feishuName)) out.put("name", row.feishuName);
        if (!blank(row.feishuOpenId)) out.put("openId", row.feishuOpenId);
        if (!blank(row.feishuAvatar)) out.put("avatar", row.feishuAvatar);
        if (!blank(scopes)) out.put("grantedScopes", scopes);
        out.put("canWriteBitable", hasAnyScope(scopes,
                "bitable:app", "base:record:create", "base:record:update", "base:record:delete"));
        out.put("canReadBitable", hasAnyScope(scopes,
                "bitable:app", "bitable:app:readonly", "base:record:read", "base:record:retrieve"));
        out.put("canReadWiki", hasAnyScope(scopes,
                "wiki:wiki", "wiki:wiki:readonly", "wiki:node:read", "wiki:node:retrieve"));
        out.put("canReadDocx", hasAnyScope(scopes,
                "docx:document", "docx:document:readonly", "docs:doc", "docs:doc:readonly", "docs:document.content:read"));
        out.put("canReadSheets", hasAnyScope(scopes,
                "sheets:spreadsheet", "sheets:spreadsheet:readonly", "sheets:spreadsheet:read"));
        out.put("canSearchDrive", hasAnyScope(scopes,
                "drive:drive", "drive:drive:readonly", "drive:drive.search:readonly", "search:docs:read"));
        if (row.accessExpiresAt != null) out.put("accessExpiresAt", row.accessExpiresAt.toString());
        if (row.refreshExpiresAt != null) out.put("refreshExpiresAt", row.refreshExpiresAt.toString());
        if (!blank(row.lastError)) out.put("lastError", row.lastError);
        if (row.updatedAt != null) out.put("updatedAt", row.updatedAt.toString());
        return out;
    }

    public boolean isWorkspaceAuthorized(String ws) {
        if (ws == null || ws.isBlank()) return false;
        OAuthRow row = loadRow(ws);
        if (row == null || blank(row.appId) || blank(row.appSecretEnc) || blank(row.tokensEnc)) return false;
        if (!"active".equals(row.status)) return false;
        return row.refreshExpiresAt == null || row.refreshExpiresAt.isAfter(Instant.now());
    }

    public boolean canWorkspaceWriteBitable(String ws) {
        if (ws == null || ws.isBlank()) return false;
        OAuthRow row = loadRow(ws);
        if (row == null || !isWorkspaceAuthorized(ws)) return false;
        return hasAnyScope(row.grantedScopes,
                "bitable:app", "base:record:create", "base:record:update", "base:record:delete");
    }

    /** 供「应用身份」复用工作区已保存的星Claw/自建飞书应用凭证（仅服务端解密，永不暴露给前端）。 */
    public WorkspaceAppCredentials getWorkspaceAppCredentials(String ws) {
        if (ws == null || ws.isBlank()) {
            throw badReq("FEISHU_WORKSPACE_APP_MISSING", "当前工作区尚未配置飞书应用，请先在生态管理顶部配置 App ID 与 App Secret");
        }
        OAuthRow row = loadRow(ws);
        if (row == null || blank(row.appId) || blank(row.appSecretEnc)) {
            throw badReq("FEISHU_WORKSPACE_APP_MISSING", "当前工作区尚未配置飞书应用，请先在生态管理顶部配置 App ID 与 App Secret");
        }
        String secret = decryptOrNull(row.appSecretEnc);
        if (blank(secret)) {
            throw badReq("FEISHU_WORKSPACE_APP_INVALID", "工作区飞书应用密钥解密失败，请重新填写 App Secret");
        }
        String brand = normalizeBrand(row.brand);
        return new WorkspaceAppCredentials(
                brand,
                row.appId,
                secret,
                resolveApiBase(brand, row.apiBase),
                resolveAccountsBase(brand, row.accountsBase));
    }

    // ==================== Device Flow Step 1: 发起设备授权 ====================

    public Map<String, Object> startDeviceFlow(String ws, JsonNode body) {
        if (ws == null || ws.isBlank()) throw badReq("WORKSPACE_REQUIRED", "缺少工作空间");
        pruneExpiredFlows();

        OAuthRow existing = loadRow(ws);
        String brand = normalizeBrand(text(body, "brand", existing != null ? existing.brand : BRAND_FEISHU));
        String appId = text(body, "appId", "").trim();
        String appSecret = text(body, "appSecret", "").trim();
        if (appId.isEmpty() && existing != null && !blank(existing.appId)) {
            appId = existing.appId;
        }
        if (appSecret.isEmpty() && existing != null && !blank(existing.appSecretEnc)) {
            appSecret = decryptOrNull(existing.appSecretEnc);
            if (appSecret == null) appSecret = "";
        }
        if (appId.isEmpty()) {
            throw badReq("FEISHU_APP_ID_REQUIRED", "请填写飞书应用的 App ID（推荐从五星AI岛星Claw页面复制，如 cli_xxx）");
        }
        if (appSecret.isEmpty()) {
            throw badReq("FEISHU_APP_SECRET_REQUIRED", "请填写飞书应用的 App Secret");
        }

        String apiBase = resolveApiBase(brand, text(body, "apiBase", null));
        String accountsBase = resolveAccountsBase(brand, text(body, "accountsBase", null));
        String scopeMode = normalizeScopeMode(text(body, "scopeMode", SCOPE_MODE_AUTO));
        String customScopes = text(body, "customScopes", "").trim();

        saveWorkspaceAppCredentials(ws, brand, appId, appSecret, apiBase, accountsBase);

        // 与星Claw（lark-cli auth login --domain all）一致：优先查询该应用在飞书已开通的全部 user 级权限，让飞书授权卡片展示完整勾选清单
        List<String> discoveredUserScopes = SCOPE_MODE_CUSTOM.equals(scopeMode)
                ? List.of()
                : discoverAppUserScopes(apiBase, appId, appSecret);
        List<ScopeCandidate> candidates = buildScopeCandidates(scopeMode, customScopes, discoveredUserScopes);
        DeviceAuthResponse authResp = null;
        ScopeCandidate chosen = null;
        String lastErr = null;
        for (ScopeCandidate cand : candidates) {
            try {
                authResp = callDeviceAuthorization(accountsBase, appId, appSecret, cand.scopes);
                chosen = cand;
                break;
            } catch (DeviceAuthScopeException scopeEx) {
                lastErr = scopeEx.getMessage();
                log.info("Feishu device_authorization scope fallback ws={} scopes='{}': {}", ws, cand.scopes, lastErr);
            }
        }
        if (authResp == null || chosen == null) {
            throw badReq("FEISHU_DEVICE_AUTH_FAILED",
                    lastErr != null ? lastErr : "无法发起飞书授权，请检查该应用是否已开通飞书文档/多维表格用户级权限并发布版本");
        }

        String flowId = randomFlowId();
        Instant expiresAt = Instant.now().plusSeconds(Math.max(60, authResp.expiresIn));
        DeviceFlowSession session = new DeviceFlowSession(
                flowId, ws, brand, appId, appSecret, apiBase, accountsBase,
                authResp.deviceCode, authResp.userCode, authResp.verificationUrl,
                chosen.scopes, authResp.interval, expiresAt);
        saveFlow(session);

        List<String> requestedScopeList = Arrays.stream(chosen.scopes.split("\\s+"))
                .filter(s -> !s.isBlank() && !"offline_access".equals(s))
                .toList();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("flowId", flowId);
        result.put("verificationUrl", authResp.verificationUrl);
        if (!blank(authResp.verificationUri)) result.put("verificationUri", authResp.verificationUri);
        if (!blank(authResp.userCode)) result.put("userCode", authResp.userCode);
        result.put("interval", session.intervalSeconds);
        result.put("expiresIn", authResp.expiresIn);
        result.put("expiresAt", expiresAt.toString());
        result.put("requestedScope", chosen.scopes);
        result.put("requestedScopeCount", requestedScopeList.size());
        result.put("discoveredFromApp", chosen.fromAppDiscovery);
        if (!blank(chosen.fallbackNote)) result.put("scopeFallbackNote", chosen.fallbackNote);
        result.put("appId", appId);
        result.put("brand", brand);
        return result;
    }

    // ==================== Device Flow Step 2: 轮询授权结果 ====================

    public Map<String, Object> pollDeviceFlow(String ws, String flowId) {
        if (ws == null || ws.isBlank()) throw badReq("WORKSPACE_REQUIRED", "缺少工作空间");
        if (flowId == null || flowId.isBlank()) throw badReq("FLOW_ID_REQUIRED", "缺少授权会话 ID");
        pruneExpiredFlows();

        DeviceFlowSession session = loadFlow(flowId, ws);
        if (session == null || !ws.equals(session.workspaceId)) {
            return Map.of("status", "expired", "message", "授权会话不存在或已过期，请重新获取授权链接");
        }
        if (Instant.now().isAfter(session.expiresAt)) {
            deleteFlow(flowId);
            return Map.of("status", "expired", "message", "授权链接已过期，请重新获取授权链接");
        }

        try {
            String form = formUrlEncoded(Map.of(
                    "grant_type", GRANT_DEVICE_CODE,
                    "device_code", session.deviceCode,
                    "client_id", session.appId,
                    "client_secret", session.appSecret));
            HttpRequest req = HttpRequest.newBuilder(URI.create(session.apiBase + "/open-apis/authen/v2/oauth/token"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode root = parseJsonOrEmpty(resp.body());

            String oauthErr = firstNonBlank(root.path("error").asText(""), root.path("data").path("error").asText(""));
            if (!oauthErr.isBlank()) {
                return handlePollError(session, oauthErr, firstNonBlank(
                        root.path("error_description").asText(""),
                        root.path("msg").asText(""),
                        root.path("message").asText("")));
            }
            if (resp.statusCode() >= 400) {
                return Map.of("status", "error", "message", extractFeishuError(root, resp.statusCode()));
            }

            JsonNode tok = root.hasNonNull("access_token") ? root : root.path("data");
            String accessToken = tok.path("access_token").asText("");
            if (accessToken.isBlank()) {
                int code = root.path("code").asInt(0);
                if (code != 0) {
                    return Map.of("status", "error", "message", extractFeishuError(root, resp.statusCode()));
                }
                return Map.of("status", "pending", "interval", session.intervalSeconds, "message", "等待你在飞书页面点击「同意授权」");
            }

            String refreshToken = tok.path("refresh_token").asText("");
            long expiresIn = tok.path("expires_in").asLong(7200L);
            long refreshExpiresIn = tok.has("refresh_token_expires_in")
                    ? tok.path("refresh_token_expires_in").asLong(604800L)
                    : tok.path("refresh_expires_in").asLong(604800L);
            String grantedScopes = tok.path("scope").asText("").trim();

            UserInfo user = fetchUserInfo(session.apiBase, accessToken);
            Instant now = Instant.now();
            Instant accessExp = now.plusSeconds(Math.max(60, expiresIn));
            Instant refreshExp = refreshToken.isBlank() ? null : now.plusSeconds(Math.max(300, refreshExpiresIn));

            saveAuthorizedTokens(session, user, grantedScopes, accessToken, refreshToken, accessExp, refreshExp);
            deleteFlow(flowId);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "authorized");
            out.put("message", "飞书个人授权成功");
            out.put("oauth", statusView(ws));
            return out;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Feishu device poll failed ws={} flowId={}: {}", ws, flowId, e.getMessage());
            return Map.of("status", "error", "message", "查询飞书授权状态失败：" + safeMsg(e));
        }
    }

    private Map<String, Object> handlePollError(DeviceFlowSession session, String oauthErr, String desc) {
        switch (oauthErr) {
            case "authorization_pending" -> {
                return Map.of(
                        "status", "pending",
                        "interval", session.intervalSeconds,
                        "message", "等待你在飞书页面点击「同意授权」");
            }
            case "slow_down" -> {
                session.intervalSeconds = Math.min(30, session.intervalSeconds + 5);
                jdbc.update("UPDATE workspace_feishu_oauth_flow SET interval_seconds = ? WHERE flow_id = ?", session.intervalSeconds, session.flowId);
                return Map.of(
                        "status", "pending",
                        "slowDown", true,
                        "interval", session.intervalSeconds,
                        "message", "等待你在飞书页面点击「同意授权」");
            }
            case "access_denied" -> {
                deleteFlow(session.flowId);
                return Map.of("status", "denied", "message", "你已取消飞书授权，如需使用可重新发起");
            }
            case "expired_token", "invalid_grant" -> {
                deleteFlow(session.flowId);
                return Map.of("status", "expired", "message", "授权链接已过期，请重新获取授权链接");
            }
            default -> {
                deleteFlow(session.flowId);
                String detail = desc.isBlank() ? oauthErr : (oauthErr + "：" + desc);
                return Map.of("status", "error", "message", "飞书授权未完成：" + detail);
            }
        }
    }

    // ==================== 断开 / 清除 ====================

    public void disconnect(String ws, boolean clearApp) {
        if (ws == null || ws.isBlank()) return;
        jdbc.update("DELETE FROM workspace_feishu_oauth_flow WHERE workspace_id = ?", ws);
        if (clearApp) {
            jdbc.update("DELETE FROM workspace_feishu_oauth WHERE workspace_id = ?", ws);
            return;
        }
        jdbc.update("""
                UPDATE workspace_feishu_oauth
                SET tokens_enc = '', feishu_open_id = NULL, feishu_union_id = NULL, feishu_name = NULL,
                    feishu_avatar = NULL, granted_scopes = NULL, access_expires_at = NULL,
                    refresh_expires_at = NULL, status = 'app_only', last_error = NULL, updated_at = NOW()
                WHERE workspace_id = ?""", ws);
    }

    // ==================== 获取可用 user_access_token（跨副本行锁并发安全自动刷新） ====================

    private record RefreshOutcome(UserTokenResult result, ApiException error) {}

    public UserTokenResult getValidAccessToken(String ws, boolean forceRefresh) {
        if (ws == null || ws.isBlank()) {
            throw badReq("FEISHU_OAUTH_REQUIRED", "请先在「生态管理」完成飞书个人授权");
        }
        // 快路径：无需强刷且当前令牌仍在有效期内时直接返回，不占用数据库行锁
        OAuthRow snapshot = loadRow(ws);
        if (snapshot == null || blank(snapshot.appId) || blank(snapshot.appSecretEnc) || blank(snapshot.tokensEnc)) {
            throw badReq("FEISHU_OAUTH_REQUIRED", "当前工作区尚未完成飞书个人授权，请先在「生态管理」顶部点击「复用星Claw / 配置飞书授权」");
        }
        if (!forceRefresh && "active".equals(snapshot.status)
                && snapshot.accessExpiresAt != null
                && snapshot.accessExpiresAt.isAfter(Instant.now().plusSeconds(REFRESH_AHEAD_SECONDS))) {
            String tokenJson = decryptOrNull(snapshot.tokensEnc);
            if (!blank(tokenJson)) {
                String accessToken = Json.read(tokenJson).path("accessToken").asText("");
                if (!accessToken.isBlank()) {
                    return new UserTokenResult(
                            accessToken,
                            resolveApiBase(normalizeBrand(snapshot.brand), snapshot.apiBase),
                            snapshot.grantedScopes,
                            snapshot.feishuName);
                }
            }
        }
        final String preLockTokensEnc = snapshot.tokensEnc;
        Object lock = wsLocks.computeIfAbsent(ws, k -> new Object());
        synchronized (lock) {
            RefreshOutcome outcome;
            if (txTemplate != null) {
                outcome = txTemplate.execute(status -> refreshWithRowLock(ws, forceRefresh, preLockTokensEnc, true));
            } else {
                outcome = refreshWithRowLock(ws, forceRefresh, preLockTokensEnc, false);
            }
            if (outcome == null) {
                throw badReq("FEISHU_OAUTH_REFRESH_FAILED", "刷新飞书授权令牌失败");
            }
            if (outcome.error() != null) throw outcome.error();
            return outcome.result();
        }
    }

    private RefreshOutcome refreshWithRowLock(String ws, boolean forceRefresh, String preLockTokensEnc, boolean forUpdate) {
        OAuthRow row = forUpdate ? loadRowForUpdate(ws) : loadRow(ws);
        if (row == null || blank(row.appId) || blank(row.appSecretEnc) || blank(row.tokensEnc)) {
            return new RefreshOutcome(null, badReq("FEISHU_OAUTH_REQUIRED",
                    "当前工作区尚未完成飞书个人授权，请先在「生态管理」顶部点击「复用星Claw / 配置飞书授权」"));
        }
        if (!"active".equals(row.status) && !forceRefresh) {
            return new RefreshOutcome(null, badReq("FEISHU_OAUTH_EXPIRED",
                    "飞书个人授权已失效，请在「生态管理」点击重新授权" + (blank(row.lastError) ? "" : "（" + row.lastError + "）")));
        }

        String appSecret = decryptOrNull(row.appSecretEnc);
        String tokenJson = decryptOrNull(row.tokensEnc);
        if (blank(appSecret) || blank(tokenJson)) {
            markErrorIfUnchanged(ws, row.tokensEnc, "error", "本地加密令牌损坏，请重新授权");
            return new RefreshOutcome(null, badReq("FEISHU_OAUTH_EXPIRED", "飞书授权令牌读取失败，请重新授权"));
        }
        JsonNode tokens = Json.read(tokenJson);
        String accessToken = tokens.path("accessToken").asText("");
        String refreshToken = tokens.path("refreshToken").asText("");
        String apiBase = resolveApiBase(normalizeBrand(row.brand), row.apiBase);

        Instant now = Instant.now();
        boolean accessFresh = !accessToken.isBlank()
                && row.accessExpiresAt != null
                && row.accessExpiresAt.isAfter(now.plusSeconds(REFRESH_AHEAD_SECONDS));
        boolean rotatedByPeer = preLockTokensEnc != null && !preLockTokensEnc.equals(row.tokensEnc);
        // 拿到跨副本行锁后二次检查：若其他副本刚完成轮换，直接复用最新令牌，绝不重复消费单次 refresh_token
        if (accessFresh && (!forceRefresh || rotatedByPeer)) {
            return new RefreshOutcome(new UserTokenResult(accessToken, apiBase, row.grantedScopes, row.feishuName), null);
        }

        if (refreshToken.isBlank() || (row.refreshExpiresAt != null && row.refreshExpiresAt.isBefore(now))) {
            markErrorIfUnchanged(ws, row.tokensEnc, "expired", "授权已超过续期有效期，请重新授权");
            return new RefreshOutcome(null, badReq("FEISHU_OAUTH_EXPIRED",
                    "飞书个人授权已过期，请在「生态管理」点击「一键重新授权」"));
        }

        try {
            return new RefreshOutcome(refreshAndPersist(ws, row, appSecret, refreshToken, apiBase), null);
        } catch (ApiException e) {
            return new RefreshOutcome(null, e);
        }
    }

    private UserTokenResult refreshAndPersist(String ws, OAuthRow row, String appSecret, String refreshToken, String apiBase) {
        try {
            String form = formUrlEncoded(Map.of(
                    "grant_type", "refresh_token",
                    "refresh_token", refreshToken,
                    "client_id", row.appId,
                    "client_secret", appSecret));
            HttpRequest req = HttpRequest.newBuilder(URI.create(apiBase + "/open-apis/authen/v2/oauth/token"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode root = parseJsonOrEmpty(resp.body());
            JsonNode tok = root.hasNonNull("access_token") ? root : root.path("data");
            String newAccess = tok.path("access_token").asText("");
            if (resp.statusCode() >= 400 || newAccess.isBlank()) {
                String err = extractFeishuError(root, resp.statusCode());
                markErrorIfUnchanged(ws, row.tokensEnc, "expired", "自动续期失败：" + err);
                throw badReq("FEISHU_OAUTH_EXPIRED",
                        "飞书个人授权续期失败，请在「生态管理」重新授权（" + err + "）");
            }
            String newRefresh = tok.path("refresh_token").asText(refreshToken);
            long expiresIn = tok.path("expires_in").asLong(7200L);
            long refreshExpiresIn = tok.has("refresh_token_expires_in")
                    ? tok.path("refresh_token_expires_in").asLong(604800L)
                    : tok.path("refresh_expires_in").asLong(604800L);
            String grantedScopes = firstNonBlank(tok.path("scope").asText(""), row.grantedScopes);

            Instant now = Instant.now();
            Instant accessExp = now.plusSeconds(Math.max(60, expiresIn));
            Instant refreshExp = newRefresh.isBlank() ? row.refreshExpiresAt : now.plusSeconds(Math.max(300, refreshExpiresIn));

            String payload = Json.write(Map.of("accessToken", newAccess, "refreshToken", newRefresh));
            String enc = secrets.encrypt(payload);
            jdbc.update("""
                    UPDATE workspace_feishu_oauth
                    SET tokens_enc = ?, granted_scopes = ?, access_expires_at = ?, refresh_expires_at = ?,
                        status = 'active', last_error = NULL, updated_at = NOW()
                    WHERE workspace_id = ?""",
                    enc, grantedScopes, Timestamp.from(accessExp),
                    refreshExp == null ? null : Timestamp.from(refreshExp), ws);
            return new UserTokenResult(newAccess, apiBase, grantedScopes, row.feishuName);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Feishu OAuth refresh error ws={}: {}", ws, e.getMessage());
            throw badReq("FEISHU_OAUTH_REFRESH_FAILED", "刷新飞书授权令牌时网络异常：" + safeMsg(e));
        }
    }

    // ==================== 权限智能发现（与星Claw lark-cli auth login --domain all 完全一致） ====================

    /** 星Claw（openclaw.yaml）预批的完整用户级权限清单，作为应用信息接口不可用时的精准兜底。 */
    private static final String STARCLAW_FULL_USER_SCOPES = String.join(" ",
            "bitable:app:readonly",
            "wiki:wiki:readonly",
            "docx:document",
            "docs:doc",
            "docs:doc:readonly",
            "sheets:spreadsheet:readonly",
            "drive:drive",
            "drive:drive:readonly",
            "drive:drive.search:readonly",
            "drive:export:readonly",
            "drive:file",
            "drive:file:readonly",
            "drive:file.meta.sec_label.read_only",
            "mindnote:node:read",
            "mindnote:node:create",
            "slides:presentation:screenshot",
            "calendar:calendar",
            "calendar:calendar:readonly",
            "contact:user.employee_id:readonly",
            "contact:user.email:readonly",
            "im:chat",
            "im:chat:readonly",
            "minutes:minutes",
            "minutes:minutes.transcript:export",
            "task:task:writeonly",
            "search:bot",
            "offline_access");

    private static final int MAX_DEVICE_AUTH_SCOPES = 48;

    private record ScopeCandidate(String scopes, String fallbackNote, boolean fromAppDiscovery) {}

    /**
     * 与星Claw lark-cli 一致：先换取 tenant_access_token 调用 /open-apis/application/v6/applications/{appId}
     * 拉取该应用已开通的全部 user 级权限，确保飞书弹出的授权卡片展示完整可勾选项。
     */
    private List<String> discoverAppUserScopes(String apiBase, String appId, String appSecret) {
        try {
            String tatBody = Json.write(Map.of("app_id", appId, "app_secret", appSecret));
            HttpRequest tatReq = HttpRequest.newBuilder(URI.create(apiBase + "/open-apis/auth/v3/tenant_access_token/internal"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(tatBody, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> tatResp = http.send(tatReq, HttpResponse.BodyHandlers.ofString());
            JsonNode tatJson = parseJsonOrEmpty(tatResp.body());
            if (tatResp.statusCode() >= 400 || tatJson.path("code").asInt(-1) != 0) {
                return List.of();
            }
            String tat = tatJson.path("tenant_access_token").asText("");
            if (tat.isBlank()) return List.of();

            HttpRequest appReq = HttpRequest.newBuilder(
                            URI.create(apiBase + "/open-apis/application/v6/applications/" + URLEncoder.encode(appId, StandardCharsets.UTF_8) + "?lang=zh_cn"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + tat)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> appResp = http.send(appReq, HttpResponse.BodyHandlers.ofString());
            JsonNode appJson = parseJsonOrEmpty(appResp.body());
            if (appResp.statusCode() >= 400 || appJson.path("code").asInt(-1) != 0) {
                return List.of();
            }

            JsonNode scopesArr = appJson.path("data").path("app").path("scopes");
            if (!scopesArr.isArray() || scopesArr.isEmpty()) return List.of();

            // 优先保留多维表格、知识库、云文档、表格、云空间等文档核心权限在前，再拼接该应用开通的其余全部用户级权限
            List<String> priority = new ArrayList<>();
            List<String> others = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (JsonNode s : scopesArr) {
                String scopeName = s.path("scope").asText("").trim();
                if (scopeName.isEmpty() || "offline_access".equals(scopeName) || !seen.add(scopeName)) continue;
                boolean isUser = false;
                JsonNode types = s.path("token_types");
                if (types.isArray()) {
                    for (JsonNode t : types) {
                        if ("user".equalsIgnoreCase(t.asText("").trim())) {
                            isUser = true;
                            break;
                        }
                    }
                }
                if (!isUser) continue;
                if (isCoreDocScope(scopeName)) priority.add(scopeName);
                else others.add(scopeName);
            }
            List<String> ordered = new ArrayList<>(priority.size() + others.size());
            ordered.addAll(priority);
            ordered.addAll(others);
            if (ordered.size() > MAX_DEVICE_AUTH_SCOPES) {
                ordered = ordered.subList(0, MAX_DEVICE_AUTH_SCOPES);
            }
            log.info("Discovered {} enabled user scopes from Feishu app {}", ordered.size(), appId);
            return ordered;
        } catch (Exception e) {
            log.debug("Feishu app scope discovery skipped for appId={}: {}", appId, e.getMessage());
            return List.of();
        }
    }

    private static boolean isCoreDocScope(String scope) {
        return scope.startsWith("bitable:")
                || scope.startsWith("base:")
                || scope.startsWith("wiki:")
                || scope.startsWith("docx:")
                || scope.startsWith("docs:")
                || scope.startsWith("sheets:")
                || scope.startsWith("drive:")
                || scope.startsWith("mindnote:")
                || scope.startsWith("slides:");
    }

    private List<ScopeCandidate> buildScopeCandidates(String scopeMode, String customScopes, List<String> discoveredUserScopes) {
        String fullRw = ensureOfflineAccess(firstNonBlank(props.getDefaultScopes(),
                "bitable:app bitable:app:readonly wiki:wiki:readonly docx:document docs:doc:readonly sheets:spreadsheet:readonly drive:drive:readonly drive:drive.search:readonly offline_access"));
        String starclawDocSuite = ensureOfflineAccess(firstNonBlank(props.getStarclawScopes(),
                "bitable:app:readonly wiki:wiki:readonly docx:document docs:doc:readonly sheets:spreadsheet:readonly drive:drive:readonly drive:drive.search:readonly offline_access"));
        String bitableRwWiki = "bitable:app wiki:wiki:readonly offline_access";
        String bitableRoWiki = "bitable:app:readonly wiki:wiki:readonly offline_access";
        String bitableRwOnly = "bitable:app offline_access";
        String bitableRoOnly = "bitable:app:readonly offline_access";

        if (SCOPE_MODE_CUSTOM.equals(scopeMode)) {
            if (blank(customScopes)) {
                throw badReq("FEISHU_SCOPES_REQUIRED", "自定义模式下请填写至少一个飞书权限 Scope");
            }
            return List.of(new ScopeCandidate(ensureOfflineAccess(customScopes), null, false));
        }

        List<ScopeCandidate> list = new ArrayList<>();
        // 1. 首选：应用实际开通的全部用户级权限（与星Claw --domain all 完全一致，打开飞书授权卡片可自由勾选）
        if (discoveredUserScopes != null && !discoveredUserScopes.isEmpty()) {
            list.add(new ScopeCandidate(
                    ensureOfflineAccess(String.join(" ", discoveredUserScopes)),
                    "已同步该应用开通的全部 " + discoveredUserScopes.size() + " 项用户级权限（与星Claw一致），请在飞书授权卡片中按需勾选并同意。",
                    true));
        }

        switch (scopeMode) {
            case SCOPE_MODE_READWRITE -> {
                list.add(new ScopeCandidate(fullRw, null, false));
                list.add(new ScopeCandidate(bitableRwWiki, "已适配为「多维表格读写 + 知识库 Wiki」权限。", false));
            }
            case SCOPE_MODE_READONLY -> {
                list.add(new ScopeCandidate(bitableRoWiki, null, false));
                list.add(new ScopeCandidate(bitableRoOnly, "已适配为「多维表格只读」权限。", false));
            }
            default -> {
                // 2. 次选：星Claw 全套用户权限兜底（当应用未开通 admin:app.info:readonly 时）
                list.add(new ScopeCandidate(
                        STARCLAW_FULL_USER_SCOPES,
                        "已按星Claw全套用户权限发起授权，请在打开的飞书卡片中按需勾选并同意。",
                        false));
                // 3. 逐级平滑降级，确保任意自建应用都能成功弹出飞书授权卡片
                list.add(new ScopeCandidate(
                        starclawDocSuite,
                        "已自动适配星Claw核心文档权限（多维表格只读 + 知识库 + 云文档 + 电子表格 + 云空间搜索），请在飞书卡片中勾选确认。",
                        false));
                list.add(new ScopeCandidate(fullRw, null, false));
                list.add(new ScopeCandidate(bitableRwWiki, "已自动适配为「多维表格读写 + 知识库 Wiki」权限。", false));
                list.add(new ScopeCandidate(bitableRoWiki, "已自动适配为「多维表格只读 + 知识库 Wiki」权限。", false));
                list.add(new ScopeCandidate(bitableRwOnly, "已自动适配为「多维表格读写（/base/ 链接）」权限。", false));
                list.add(new ScopeCandidate(bitableRoOnly, "已自动适配为「多维表格只读（/base/ 链接）」权限。", false));
            }
        }
        return list;
    }

    private record DeviceAuthResponse(String deviceCode, String userCode, String verificationUri,
                                      String verificationUrl, int expiresIn, int interval) {}

    private static final class DeviceAuthScopeException extends RuntimeException {
        DeviceAuthScopeException(String message) { super(message); }
    }

    private DeviceAuthResponse callDeviceAuthorization(String accountsBase, String appId, String appSecret, String scopes) {
        try {
            String basic = Base64.getEncoder().encodeToString((appId + ":" + appSecret).getBytes(StandardCharsets.UTF_8));
            Map<String, String> params = new LinkedHashMap<>();
            params.put("client_id", appId);
            if (!blank(scopes)) params.put("scope", scopes);
            String form = formUrlEncoded(params);

            HttpRequest req = HttpRequest.newBuilder(URI.create(accountsBase + "/oauth/v1/device_authorization"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Basic " + basic)
                    .header("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode root = parseJsonOrEmpty(resp.body());

            String errCode = firstNonBlank(root.path("error").asText(""), root.path("data").path("error").asText(""));
            String errDesc = firstNonBlank(
                    root.path("error_description").asText(""),
                    root.path("msg").asText(""),
                    root.path("message").asText(""));
            if (resp.statusCode() >= 400 || !errCode.isBlank()) {
                String lower = (errCode + " " + errDesc).toLowerCase(Locale.ROOT);
                if (lower.contains("invalid_scope") || lower.contains("scope") || lower.contains("permission") || lower.contains("20027")) {
                    throw new DeviceAuthScopeException("应用尚未开通所需用户权限（" + scopes + "）：" + (errDesc.isBlank() ? errCode : errDesc));
                }
                if (lower.contains("invalid_client") || lower.contains("client_secret") || lower.contains("app_secret")) {
                    throw badReq("FEISHU_INVALID_CLIENT", "飞书应用 App ID 或 App Secret 校验失败，请核对是否从星Claw或飞书后台完整复制");
                }
                throw badReq("FEISHU_DEVICE_AUTH_FAILED",
                        "发起飞书设备授权失败（HTTP " + resp.statusCode() + "）：" + extractFeishuError(root, resp.statusCode()));
            }

            JsonNode data = root.hasNonNull("device_code") ? root : root.path("data");
            String deviceCode = data.path("device_code").asText("");
            String userCode = data.path("user_code").asText("");
            String verificationUri = data.path("verification_uri").asText("");
            String verificationUrl = firstNonBlank(
                    data.path("verification_uri_complete").asText(""),
                    data.path("verification_url").asText(""),
                    verificationUri);
            if (deviceCode.isBlank() || verificationUrl.isBlank()) {
                throw badReq("FEISHU_DEVICE_AUTH_FAILED", "飞书未返回有效的授权链接，请检查应用配置");
            }
            int expiresIn = data.path("expires_in").asInt(data.path("expire_in").asInt(240));
            int interval = data.path("interval").asInt(3);
            return new DeviceAuthResponse(deviceCode, userCode, verificationUri, verificationUrl, expiresIn, interval);
        } catch (DeviceAuthScopeException | ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Feishu device_authorization request error: {}", e.getMessage());
            throw badReq("FEISHU_DEVICE_AUTH_FAILED", "连接飞书授权服务失败：" + safeMsg(e));
        }
    }

    private record UserInfo(String openId, String unionId, String name, String avatar) {}

    private UserInfo fetchUserInfo(String apiBase, String accessToken) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(apiBase + "/open-apis/authen/v1/user_info"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + accessToken)
                    .GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode root = parseJsonOrEmpty(resp.body());
            JsonNode data = root.path("data");
            if (resp.statusCode() < 400 && data.isObject()) {
                return new UserInfo(
                        data.path("open_id").asText(""),
                        data.path("union_id").asText(""),
                        firstNonBlank(data.path("name").asText(""), data.path("en_name").asText(""), "飞书用户"),
                        data.path("avatar_url").asText(""));
            }
        } catch (Exception e) {
            log.debug("Fetch Feishu user_info skipped: {}", e.getMessage());
        }
        return new UserInfo("", "", "飞书用户", "");
    }

    // ==================== 数据库持久化 ====================

    private void saveWorkspaceAppCredentials(String ws, String brand, String appId, String appSecret,
                                             String apiBase, String accountsBase) {
        String secretEnc = secrets.encrypt(appSecret);
        jdbc.update("""
                INSERT INTO workspace_feishu_oauth
                  (workspace_id, brand, app_id, app_secret_enc, api_base, accounts_base, tokens_enc, status, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, '', 'app_only', NOW())
                ON CONFLICT (workspace_id) DO UPDATE SET
                  brand = EXCLUDED.brand,
                  app_id = EXCLUDED.app_id,
                  app_secret_enc = EXCLUDED.app_secret_enc,
                  api_base = EXCLUDED.api_base,
                  accounts_base = EXCLUDED.accounts_base,
                  tokens_enc = CASE WHEN workspace_feishu_oauth.app_id = EXCLUDED.app_id THEN workspace_feishu_oauth.tokens_enc ELSE '' END,
                  status = CASE WHEN workspace_feishu_oauth.app_id = EXCLUDED.app_id THEN workspace_feishu_oauth.status ELSE 'app_only' END,
                  last_error = NULL,
                  updated_at = NOW()""",
                ws, brand, appId, secretEnc, apiBase, accountsBase);
    }

    private void saveAuthorizedTokens(DeviceFlowSession session, UserInfo user, String grantedScopes,
                                      String accessToken, String refreshToken, Instant accessExp, Instant refreshExp) {
        String secretEnc = secrets.encrypt(session.appSecret);
        String tokensEnc = secrets.encrypt(Json.write(Map.of(
                "accessToken", accessToken,
                "refreshToken", refreshToken == null ? "" : refreshToken)));
        jdbc.update("""
                INSERT INTO workspace_feishu_oauth
                  (workspace_id, brand, app_id, app_secret_enc, api_base, accounts_base,
                   feishu_open_id, feishu_union_id, feishu_name, feishu_avatar, granted_scopes,
                   tokens_enc, access_expires_at, refresh_expires_at, status, last_error, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'active', NULL, NOW(), NOW())
                ON CONFLICT (workspace_id) DO UPDATE SET
                  brand = EXCLUDED.brand,
                  app_id = EXCLUDED.app_id,
                  app_secret_enc = EXCLUDED.app_secret_enc,
                  api_base = EXCLUDED.api_base,
                  accounts_base = EXCLUDED.accounts_base,
                  feishu_open_id = EXCLUDED.feishu_open_id,
                  feishu_union_id = EXCLUDED.feishu_union_id,
                  feishu_name = EXCLUDED.feishu_name,
                  feishu_avatar = EXCLUDED.feishu_avatar,
                  granted_scopes = EXCLUDED.granted_scopes,
                  tokens_enc = EXCLUDED.tokens_enc,
                  access_expires_at = EXCLUDED.access_expires_at,
                  refresh_expires_at = EXCLUDED.refresh_expires_at,
                  status = 'active',
                  last_error = NULL,
                  updated_at = NOW()""",
                session.workspaceId, session.brand, session.appId, secretEnc, session.apiBase, session.accountsBase,
                user.openId, user.unionId, user.name, user.avatar, grantedScopes,
                tokensEnc, Timestamp.from(accessExp),
                refreshExp == null ? null : Timestamp.from(refreshExp));
    }

    private void markErrorIfUnchanged(String ws, String expectedTokensEnc, String status, String err) {
        if (expectedTokensEnc == null) {
            markError(ws, status, err);
            return;
        }
        jdbc.update("""
                UPDATE workspace_feishu_oauth SET status = ?, last_error = ?, updated_at = NOW()
                WHERE workspace_id = ? AND tokens_enc = ?""", status, truncate(err, 400), ws, expectedTokensEnc);
    }

    private void markError(String ws, String status, String err) {
        jdbc.update("""
                UPDATE workspace_feishu_oauth SET status = ?, last_error = ?, updated_at = NOW()
                WHERE workspace_id = ?""", status, truncate(err, 400), ws);
    }

    private record OAuthRow(String workspaceId, String brand, String appId, String appSecretEnc,
                            String apiBase, String accountsBase,
                            String feishuOpenId, String feishuUnionId, String feishuName, String feishuAvatar,
                            String grantedScopes, String tokensEnc,
                            Instant accessExpiresAt, Instant refreshExpiresAt,
                            String status, String lastError, Instant updatedAt) {}

    private OAuthRow loadRow(String ws) {
        return loadRowInternal(ws, false);
    }

    private OAuthRow loadRowForUpdate(String ws) {
        return loadRowInternal(ws, true);
    }

    private OAuthRow loadRowInternal(String ws, boolean forUpdate) {
        String sql = """
                SELECT workspace_id, brand, app_id, app_secret_enc, api_base, accounts_base,
                       feishu_open_id, feishu_union_id, feishu_name, feishu_avatar, granted_scopes,
                       tokens_enc, access_expires_at, refresh_expires_at, status, last_error, updated_at
                FROM workspace_feishu_oauth WHERE workspace_id = ?""" + (forUpdate ? " FOR UPDATE" : "");
        List<OAuthRow> rows = jdbc.query(sql,
                (rs, i) -> new OAuthRow(
                        rs.getString("workspace_id"),
                        rs.getString("brand"),
                        rs.getString("app_id"),
                        rs.getString("app_secret_enc"),
                        rs.getString("api_base"),
                        rs.getString("accounts_base"),
                        rs.getString("feishu_open_id"),
                        rs.getString("feishu_union_id"),
                        rs.getString("feishu_name"),
                        rs.getString("feishu_avatar"),
                        rs.getString("granted_scopes"),
                        rs.getString("tokens_enc"),
                        Db.ts(rs, "access_expires_at"),
                        Db.ts(rs, "refresh_expires_at"),
                        rs.getString("status"),
                        rs.getString("last_error"),
                        Db.ts(rs, "updated_at")),
                ws);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static ApiException badReq(String code, String msg) {
        return new ApiException(HttpStatus.BAD_REQUEST, code, msg);
    }

    private String resolveApiBase(String brand, String candidate) {
        String configured = trimSlash(props.getApiBase());
        if (props.isAllowLoopbackForTest()) {
            if (!blank(candidate) && isLoopbackHttp(candidate)) return trimSlash(candidate);
            if (!blank(configured) && isLoopbackHttp(configured)) return configured;
        }
        return BRAND_LARK.equals(brand) ? DEFAULT_LARK_API : (blank(configured) ? DEFAULT_FEISHU_API : configured);
    }

    private String resolveAccountsBase(String brand, String candidate) {
        String configured = trimSlash(props.getAccountsBase());
        if (props.isAllowLoopbackForTest()) {
            if (!blank(candidate) && isLoopbackHttp(candidate)) return trimSlash(candidate);
            if (!blank(configured) && isLoopbackHttp(configured)) return configured;
        }
        return BRAND_LARK.equals(brand) ? DEFAULT_LARK_ACCOUNTS : (blank(configured) ? DEFAULT_FEISHU_ACCOUNTS : configured);
    }

    private static boolean isLoopbackHttp(String raw) {
        try {
            URI u = URI.create(raw.trim());
            String host = u.getHost();
            return ("http".equalsIgnoreCase(u.getScheme()) || "https".equalsIgnoreCase(u.getScheme()))
                    && ("127.0.0.1".equals(host) || "localhost".equals(host));
        } catch (Exception e) {
            return false;
        }
    }

    private static String normalizeBrand(String raw) {
        if (raw == null) return BRAND_FEISHU;
        return BRAND_LARK.equalsIgnoreCase(raw.trim()) ? BRAND_LARK : BRAND_FEISHU;
    }

    private static String normalizeScopeMode(String raw) {
        if (raw == null) return SCOPE_MODE_AUTO;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case SCOPE_MODE_STARCLAW -> SCOPE_MODE_STARCLAW;
            case SCOPE_MODE_READWRITE -> SCOPE_MODE_READWRITE;
            case SCOPE_MODE_READONLY -> SCOPE_MODE_READONLY;
            case SCOPE_MODE_CUSTOM -> SCOPE_MODE_CUSTOM;
            default -> SCOPE_MODE_AUTO;
        };
    }

    private static String ensureOfflineAccess(String raw) {
        String cleaned = raw == null ? "" : raw.trim().replaceAll("[,\\s]+", " ");
        if (cleaned.isEmpty()) return "offline_access";
        Set<String> set = new LinkedHashSet<>(Arrays.asList(cleaned.split(" ")));
        set.add("offline_access");
        return String.join(" ", set);
    }

    private static boolean hasScope(String granted, String target) {
        if (blank(granted) || blank(target)) return false;
        for (String tok : granted.trim().split("[,\\s]+")) {
            if (target.equalsIgnoreCase(tok.trim())) return true;
        }
        return false;
    }

    private static boolean hasAnyScope(String granted, String... targets) {
        for (String target : targets) {
            if (hasScope(granted, target)) return true;
        }
        return false;
    }

    private String decryptOrNull(String enc) {
        if (blank(enc)) return null;
        try { return secrets.decrypt(enc); } catch (Exception e) { return null; }
    }

    private void saveFlow(DeviceFlowSession s) {
        jdbc.update("""
                INSERT INTO workspace_feishu_oauth_flow
                  (flow_id, workspace_id, brand, app_id, device_code, user_code, verification_url,
                   requested_scope, api_base, accounts_base, interval_seconds, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (flow_id) DO UPDATE SET
                  interval_seconds = EXCLUDED.interval_seconds, expires_at = EXCLUDED.expires_at
                """, s.flowId, s.workspaceId, s.brand, s.appId, s.deviceCode, s.userCode, s.verificationUrl,
                s.requestedScope, s.apiBase, s.accountsBase, s.intervalSeconds, Timestamp.from(s.expiresAt));
    }

    private DeviceFlowSession loadFlow(String flowId, String ws) {
        OAuthRow app = loadRow(ws);
        if (app == null) return null;
        String appSecret = decryptOrNull(app.appSecretEnc);
        if (blank(appSecret)) return null;
        List<DeviceFlowSession> rows = jdbc.query("""
                SELECT * FROM workspace_feishu_oauth_flow WHERE flow_id = ? AND workspace_id = ?
                """, (rs, i) -> {
            String appId = rs.getString("app_id");
            if (!appId.equals(app.appId)) return null;
            return new DeviceFlowSession(
                    rs.getString("flow_id"), rs.getString("workspace_id"), rs.getString("brand"), appId, appSecret,
                    rs.getString("api_base"), rs.getString("accounts_base"), rs.getString("device_code"),
                    rs.getString("user_code"), rs.getString("verification_url"), rs.getString("requested_scope"),
                    rs.getInt("interval_seconds"), rs.getTimestamp("expires_at").toInstant());
        }, flowId, ws);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void deleteFlow(String flowId) {
        jdbc.update("DELETE FROM workspace_feishu_oauth_flow WHERE flow_id = ?", flowId);
    }

    private void pruneExpiredFlows() {
        jdbc.update("DELETE FROM workspace_feishu_oauth_flow WHERE expires_at < NOW() - INTERVAL '60 seconds'");
    }

    private static String randomFlowId() {
        byte[] b = new byte[24];
        RNG.nextBytes(b);
        return "flw_" + Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String formUrlEncoded(Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        for (var e : params.entrySet()) {
            if (sb.length() > 0) sb.append('&');
            sb.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(e.getValue() == null ? "" : e.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private static JsonNode parseJsonOrEmpty(String body) {
        if (body == null || body.isBlank()) return Json.obj();
        try { return Json.read(body); } catch (Exception e) { return Json.obj(); }
    }

    private static String extractFeishuError(JsonNode root, int status) {
        if (root != null && root.isObject()) {
            String desc = firstNonBlank(
                    root.path("error_description").asText(""),
                    root.path("msg").asText(""),
                    root.path("message").asText(""),
                    root.path("error").asText(""));
            int code = root.path("code").asInt(0);
            if (!desc.isBlank()) return code != 0 ? (desc + "（code=" + code + "）") : desc;
            if (code != 0) return "飞书返回错误码 " + code;
        }
        return "HTTP " + status;
    }

    private static String text(JsonNode node, String field, String fallback) {
        if (node == null || !node.isObject() || !node.hasNonNull(field)) return fallback;
        String v = node.path(field).asText(null);
        return v == null ? fallback : v;
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }
    private static String trimSlash(String s) { return s == null ? "" : s.trim().replaceAll("/+$", ""); }
    private static String safeMsg(Throwable e) { return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(); }
    private static String truncate(String s, int max) { return s == null ? "" : (s.length() <= max ? s : s.substring(0, max)); }
    private static String firstNonBlank(String... vs) {
        for (String v : vs) if (v != null && !v.isBlank()) return v;
        return "";
    }
}
