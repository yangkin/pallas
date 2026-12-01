package com.tcl.csot.zhiye.service.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.service.runtime.ServiceCrypto;
import com.tcl.csot.zhiye.util.Db;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 企业连接器中心 & 公域飞书（open.feishu.cn）生产级运行时客户端：
 * - 支持 feishu_bot（群机器人 Webhook + 签名）、feishu_app（开放平台 IM 交互卡片）、feishu_bitable（多维表格 CRUD）、webhook_http
 * - 全部走真实公域 open.feishu.cn / 白名单主机直连（无本地沙箱 mock 伪造）
 * - 所有密钥均经 AES-256-GCM 加密存储，绝不进入前端、云函数或 Runner 沙箱
 * - 内置 SSRF 主机校验、每分钟限流与全量调用审计日志
 */
@Service
public class EnterpriseConnectorService {
    private static final Logger log = LoggerFactory.getLogger(EnterpriseConnectorService.class);
    private static final Set<String> ALLOWED_KINDS = Set.of("feishu_bot", "feishu_bitable", "feishu_app", "webhook_http");
    private static final Set<String> DEFAULT_FEISHU_HOSTS = Set.of("open.feishu.cn", "open.larksuite.com");
    private static final Set<String> VALID_CARD_COLORS = Set.of(
            "blue", "wathet", "turquoise", "green", "yellow", "orange", "red", "carmine", "violet", "purple", "indigo", "grey");

    public record ConnectorRow(
            String id, String workspaceId, String name, String kind, String mode, boolean enabled,
            JsonNode config, String secretsEnc, int rateLimitPerMin, Instant createdAt, Instant updatedAt
    ) {}

    private record CachedToken(String token, Instant expiresAt) {}
    private record RateWindow(long minuteBucket, AtomicInteger count) {}

    private final JdbcClient jdbc;
    private final ServiceCrypto crypto;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    private final ConcurrentHashMap<String, CachedToken> tokenCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, RateWindow> rateWindows = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CachedToken> wikiAppTokenCache = new ConcurrentHashMap<>();
    private static final java.util.regex.Pattern BASE_URL_APP_TOKEN = java.util.regex.Pattern.compile("/base/([A-Za-z0-9_-]+)");
    private static final java.util.regex.Pattern WIKI_URL_NODE_TOKEN = java.util.regex.Pattern.compile("/wiki/([A-Za-z0-9_-]+)");
    private static final java.util.regex.Pattern TABLE_ID = java.util.regex.Pattern.compile("[?&]table=([A-Za-z0-9_-]+)");
    private final byte[] appTokenSigningKey;
    @org.springframework.beans.factory.annotation.Value("${zhiye.connectors.allow-loopback-for-test:false}")
    private boolean allowLoopbackForTest;

    public EnterpriseConnectorService(JdbcClient jdbc, ServiceCrypto crypto) {
        this.jdbc = jdbc;
        this.crypto = crypto;
        String envKey = System.getenv("ZHIYE_CONNECTOR_TOKEN_SECRET");
        this.appTokenSigningKey = (envKey != null && !envKey.isBlank())
                ? envKey.getBytes(StandardCharsets.UTF_8)
                : crypto.deriveHmacKey("zhiye-app-connector-bridge-v1");
    }

    /** 查询指定应用所属的工作空间 ID，用于严格隔离企业连接器调用权限。 */
    public String workspaceOfApp(String appId) {
        if (appId == null || appId.isBlank()) return null;
        return jdbc.sql("select workspace_id from app where id = ? and deleted_at is null")
                .param(appId).query(String.class).optional().orElse(null);
    }

    private static boolean isVisibleToWorkspace(ConnectorRow conn, String ws) {
        if (conn == null) return false;
        if (conn.workspaceId() == null || conn.workspaceId().isBlank()) return true;
        return ws != null && !ws.isBlank() && conn.workspaceId().equals(ws);
    }

    /** 为单体全栈应用签发受控连接器网关令牌（仅标识 appId，不含任何飞书真实密钥）。 */
    public String issueAppConnectorToken(String appId) {
        if (appId == null || appId.isBlank()) return "";
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(appTokenSigningKey, "HmacSHA256"));
            String sig = HexFormat.of().formatHex(mac.doFinal(appId.getBytes(StandardCharsets.UTF_8)));
            return "zct1." + appId + "." + sig;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 校验单体应用连接器网关令牌并返回其 appId。 */
    public String verifyAppConnectorToken(String authHeaderOrToken) {
        String raw = authHeaderOrToken == null ? "" : authHeaderOrToken.trim();
        if (raw.startsWith("Bearer ")) raw = raw.substring(7).trim();
        String[] parts = raw.split("\\.");
        if (parts.length != 3 || !"zct1".equals(parts[0]) || parts[1].isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CONNECTOR_TOKEN", "无效的应用连接器令牌");
        }
        String expected = issueAppConnectorToken(parts[1]);
        if (!java.security.MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), raw.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CONNECTOR_TOKEN", "应用连接器令牌验签失败");
        }
        return parts[1];
    }

    /** 将工作空间可用企业连接器清单（完全脱敏，无密钥）写入 .zhiye/connectors.json 供编码智能体查阅。 */
    public void writeConnectorsCatalogForAgent(java.nio.file.Path agentDir, String ws) {
        try {
            List<Map<String, Object>> enabled = list(ws).stream()
                    .filter(c -> Boolean.TRUE.equals(c.get("enabled")))
                    .toList();
            java.nio.file.Files.createDirectories(agentDir);
            java.nio.file.Files.writeString(agentDir.resolve("connectors.json"),
                    Json.write(Map.of("connectors", enabled)), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("写入连接器清单失败: {}", e.getMessage());
        }
    }

    /** 为编码智能体提示词生成简洁清晰的「平台已托管企业连接器与调用方式」段落，确保 AI 直接调用真连接器而非瞎写 fetch。 */
    public String promptGuideForAgent(String ws, boolean isService, boolean cloudEnabled) {
        List<Map<String, Object>> enabled = list(ws).stream()
                .filter(c -> Boolean.TRUE.equals(c.get("enabled")))
                .toList();
        if (enabled.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("\n\n## 平台已托管企业连接器（免密直连，严禁在源码硬编码飞书密钥或前端直连 open.feishu.cn）\n");
        sb.append("当前可用连接器清单：\n");
        for (Map<String, Object> c : enabled) {
            String kind = String.valueOf(c.getOrDefault("kind", ""));
            String note = "feishu_bot".equals(kind) ? "，已直接绑定目标飞书群，发卡免配群 ID" : "";
            sb.append("- `").append(c.get("id")).append("` — **").append(c.get("name")).append("**")
                    .append("（类型：`").append(kind).append("`，模式：`").append(c.get("mode")).append("`").append(note).append("）\n");
        }
        boolean hasBot = enabled.stream().anyMatch(c -> "feishu_bot".equals(c.get("kind")));
        boolean hasBitable = enabled.stream().anyMatch(c -> "feishu_bitable".equals(c.get("kind")) || "feishu_app".equals(c.get("kind")));
        if (hasBot) {
            sb.append("- **飞书群自定义机器人（`feishu_bot`）铁律**：Webhook 地址已直接绑定到目标飞书群，发卡片只需传 `connectorId`（可选，不传则自动使用当前工作空间默认机器人）、`title`、`content`（可选 `templateColor` / `fields` / `buttons`）；**严禁向用户索要或检查 `FEISHU_GROUP_ID`、`chat_id`、`groupId`、`receive_id` 或 Webhook 环境变量，严禁在页面显示「未配置目标群」阻塞发送**！\n");
        }
        if (hasBitable) {
            sb.append("- **开发前字段探测（强烈推荐）**：接入飞书多维表格前，请先调用 `inspect_bitable` 读取真实表头列名与样例记录，严禁凭空猜测中英文列名！\n");
        }
        if (isService) {
            sb.append("""
                    - **单体全栈后端调用方式（平台在预览与线上运行态已自动注入 `ZHIYE_CONNECTOR_API`、`ZHIYE_CONNECTOR_TOKEN` 及默认 `ZHIYE_FEISHU_BOT_ID`，无需用户在环境变量面板手动配置）**：
                      - 发飞书卡片：`POST ${ZHIYE_CONNECTOR_API}/feishu/send-card`，Header `Authorization: Bearer ${ZHIYE_CONNECTOR_TOKEN}`，Body `{ connectorId, title, content, templateColor: "blue"|"green"|"orange"|"red", fields: [{label, value}] }`（不需要 `groupId` / `FEISHU_GROUP_ID`；离线沙箱 `test_endpoint` 不注入该变量属正常，运行态与线上托管均会自动注入）
                      - 飞书多维表格 CRUD：`POST ${ZHIYE_CONNECTOR_API}/bitable/list`（Body `{ connectorId, pageSize, pageToken }`，pageSize 最大 100；返回 `{ ok, total, items, data }`，翻页看 `data.has_more` / `data.page_token`）、`.../bitable/create`（Body `{ connectorId, fields }`，返回 `{ ok, record_id, fields, data }`）、`.../bitable/update`（Body `{ connectorId, recordId, fields }`，返回 `{ ok, record_id, fields, data }`）
                      - 查企业员工目录：`POST ${ZHIYE_CONNECTOR_API}/org/employees`（`{ q }`）
                    """);
        } else {
            sb.append("""
                    - **普通网页前端免后端直发飞书卡片（首选，无需开启云服务、无需搭建后端、预览与发布均可直接生效，零密钥暴露）**：
                      - `await window.zhiye.feishu.sendCard({ connectorId, title, content, templateColor: 'blue'|'green'|'orange'|'red', fields: [{ label, value }] })`
                      - 适合表单提交自动推群、异常告警上报、日报/汇总一键发群、状态流转通知等场景；平台自动代发签名与限流，绝不暴露 Webhook 地址。
                    """);
        }
        if (cloudEnabled) {
            sb.append("""
                    - **云函数（`functions/*.ts`）调用方式（Deno 宿主已原生注入，适合多表事务或服务端校验后发卡）**：
                      - `await ctx.feishu.sendCard({ connectorId, title, content, templateColor, fields })`
                      - `await ctx.bitable.list(connectorId, { pageSize, pageToken })`（pageSize 最大 100；返回的 `data.has_more` 为 true 时把 `data.page_token` 传回继续翻页）/ `await ctx.bitable.create(connectorId, fields)` / `await ctx.bitable.update(connectorId, recordId, fields)`
                      - `await ctx.org.searchEmployees(q)`
                    """);
        }
        return sb.toString();
    }

    /** 返回工作空间默认启用的某类连接器 ID（优先本工作空间自建，其次平台全局；无则返回空串）。 */
    public String defaultEnabledConnectorId(String ws, String kind) {
        if (kind == null || kind.isBlank()) return "";
        try {
            if (ws != null && !ws.isBlank()) {
                return jdbc.sql("""
                        select id from enterprise_connector
                         where enabled = true and kind = ?
                           and (workspace_id is null or workspace_id = ?)
                         order by (workspace_id = ?) desc, updated_at desc
                         limit 1
                        """).params(kind, ws, ws).query(String.class).optional().orElse("");
            }
            return jdbc.sql("""
                    select id from enterprise_connector
                     where enabled = true and kind = ? and workspace_id is null
                     order by updated_at desc
                     limit 1
                    """).param(kind).query(String.class).optional().orElse("");
        } catch (Exception e) {
            return "";
        }
    }

    // ==================== CRUD 管理 ====================

    public List<Map<String, Object>> listEnabledForWorkspace(String ws) {
        if (ws == null || ws.isBlank()) return List.of();
        return list(ws).stream().filter(c -> Boolean.TRUE.equals(c.get("enabled"))).toList();
    }

    /** 供对话助手查阅的脱敏飞书连接器目录（严禁暴露 Webhook、AppSecret 等密钥）。 */
    public String formatCatalogTextForWorkspace(String ws) {
        List<Map<String, Object>> enabled = listEnabledForWorkspace(ws);
        if (enabled.isEmpty()) return "当前工作空间暂未配置可用的飞书连接器（可在左侧「生态」→「飞书与多维表格」中添加）。";
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> c : enabled) {
            String kind = String.valueOf(c.getOrDefault("kind", ""));
            String kindLabel = "feishu_bitable".equals(kind) ? "飞书多维表格（支持 bitable_list 读取 / bitable_create 写入）"
                    : "feishu_app".equals(kind) ? "飞书开放应用（支持多维表格与卡片通知）"
                    : "飞书群机器人（支持 feishu_send_card 发交互卡片）";
            sb.append("- **").append(c.get("name")).append("**（connectorId: `").append(c.get("id")).append("`）— ")
                    .append(kindLabel).append('\n');
        }
        return sb.toString().trim();
    }

    /** 注入对话系统提示词的精简飞书生态引导（脱敏，绝不含密钥/Webhook）。 */
    public String promptGuideForChat(String ws) {
        List<Map<String, Object>> enabled = listEnabledForWorkspace(ws);
        if (enabled.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("\n\n【当前工作空间可用飞书生态连接器（免密托管，对话可随时调用）】\n");
        sb.append("当用户要求读取/查询/统计飞书多维表格，或要求基于多维表格做成看板/应用时，**请直接调用 `bitable_list` 读取真实字段和记录**；仅当用户明确要求写入记录或发送群通知时，再调用 `bitable_create` 或 `feishu_send_card`（飞书群机器人 Webhook 已绑定目标群，发卡片无需询问群 ID；做成普通网页应用时直接用 `window.zhiye.feishu.sendCard` 免后端发卡）：\n");
        for (Map<String, Object> c : enabled) {
            String kind = String.valueOf(c.getOrDefault("kind", ""));
            String label = "feishu_bitable".equals(kind) ? "飞书多维表格" : "feishu_app".equals(kind) ? "飞书开放应用" : "飞书群机器人（已绑定目标群）";
            sb.append("- **").append(c.get("name")).append("**（connectorId: `").append(c.get("id")).append("`，").append(label).append("）\n");
        }
        return sb.toString();
    }

    /** 将多维表格返回结果整理为「真实字段名清单 + 样本记录」便于模型精准分析或基于真实字段搭建看板。 */
    public static String formatBitableResultForModel(Map<String, Object> res) {
        if (res == null) return "未获取到多维表格数据。";
        String connName = String.valueOf(res.getOrDefault("connectorName", res.getOrDefault("connectorId", "")));
        int total = res.get("total") instanceof Number n ? n.intValue() : 0;
        JsonNode items = res.get("items") instanceof JsonNode jn ? jn : Json.M.valueToTree(res.get("items"));
        LinkedHashSet<String> fieldNames = new LinkedHashSet<>();
        List<Map<String, Object>> previewRows = new ArrayList<>();
        if (items != null && items.isArray()) {
            for (JsonNode it : items) {
                JsonNode f = it.path("fields");
                if (f != null && f.isObject()) {
                    f.fieldNames().forEachRemaining(fieldNames::add);
                    Map<String, Object> row = new LinkedHashMap<>();
                    String rid = it.path("record_id").asText(it.path("id").asText(""));
                    if (!rid.isBlank()) row.put("record_id", rid);
                    row.put("fields", f);
                    previewRows.add(row);
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("飞书多维表格「").append(connName).append("」查询成功：总记录数 ").append(total)
                .append("，本次返回 ").append(previewRows.size()).append(" 条。\n");
        if (!fieldNames.isEmpty()) {
            sb.append("真实字段名（表头）：").append(String.join("、", fieldNames)).append('\n');
        }
        if (previewRows.isEmpty()) {
            sb.append("当前表格暂无记录。");
        } else {
            String json = Json.write(previewRows);
            if (json.length() > 9500) json = json.substring(0, 9500) + "\n…（已截断）";
            sb.append("样本记录：\n```json\n").append(json).append("\n```");
        }
        return sb.toString();
    }

    public List<Map<String, Object>> list(String ws) {
        return jdbc.sql("""
                select * from enterprise_connector
                 where workspace_id is null or workspace_id = ?
                 order by (workspace_id is null) desc, updated_at desc
                """).param(ws == null ? "" : ws)
                .query((rs, i) -> toView(mapRow(rs))).list();
    }

    public List<Map<String, Object>> listAllAdmin() {
        return jdbc.sql("select * from enterprise_connector order by updated_at desc")
                .query((rs, i) -> toView(mapRow(rs))).list();
    }

    public Optional<ConnectorRow> findById(String id) {
        return jdbc.sql("select * from enterprise_connector where id = ?")
                .param(id).query((rs, i) -> mapRow(rs)).optional();
    }

    public Map<String, Object> upsert(String ws, JsonNode body) {
        String id = body.path("id").asText("").trim();
        if (id.isEmpty()) id = Ids.newId("conn");
        String name = body.path("name").asText("").trim();
        if (name.isEmpty()) throw ApiException.validation("连接器名称不能为空");
        String kind = body.path("kind").asText("feishu_bot").trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_KINDS.contains(kind)) {
            throw ApiException.validation("连接器类型不支持：" + kind + "，允许：" + ALLOWED_KINDS);
        }
        String mode = "live";
        boolean enabled = body.path("enabled").asBoolean(true);
        int rateLimit = Math.max(5, Math.min(600, body.path("rateLimitPerMin").asInt(60)));
        JsonNode config = body.has("config") && body.get("config").isObject() ? body.get("config") : Json.obj();

        // 保留既有密文，若传入新 secrets 则与旧密文合并后重新加密
        Optional<ConnectorRow> existing = findById(id);
        ObjectNode mergedSecrets = Json.obj();
        if (existing.isPresent() && existing.get().secretsEnc() != null && !existing.get().secretsEnc().isBlank()) {
            try {
                JsonNode old = Json.read(crypto.decrypt(existing.get().secretsEnc()));
                if (old != null && old.isObject()) old.fields().forEachRemaining(e -> mergedSecrets.set(e.getKey(), e.getValue()));
            } catch (Exception ignored) {}
        }
        if (body.has("secrets") && body.get("secrets").isObject()) {
            body.get("secrets").fields().forEachRemaining(e -> {
                String v = e.getValue().asText("");
                if (!v.isBlank()) mergedSecrets.put(e.getKey(), v);
            });
        }
        String secretsEnc = mergedSecrets.isEmpty() ? null : crypto.encrypt(Json.write(mergedSecrets));
        String effectiveWs = body.path("platformWide").asBoolean(false) ? null : (ws != null && !ws.isBlank() ? ws : null);

        jdbc.sql("""
                insert into enterprise_connector
                  (id, workspace_id, name, kind, mode, enabled, config_json, secrets_enc, rate_limit_per_min, updated_at)
                values (?,?,?,?,?,?,?::jsonb,?,?,now())
                on conflict (id) do update
                   set name = excluded.name,
                       kind = excluded.kind,
                       mode = excluded.mode,
                       enabled = excluded.enabled,
                       config_json = excluded.config_json,
                       secrets_enc = excluded.secrets_enc,
                       rate_limit_per_min = excluded.rate_limit_per_min,
                       updated_at = now()
                """).params(id, effectiveWs, name, kind, mode, enabled, Json.write(config), secretsEnc, rateLimit).update();
        tokenCache.remove(id);
        final String cachePrefix = id + "|";
        wikiAppTokenCache.keySet().removeIf(k -> k.startsWith(cachePrefix));
        return toView(findById(id).orElseThrow());
    }

    /**
     * 普通工作空间用户自助添加/编辑自己的飞书群机器人或飞书多维表格（仅作用于当前工作空间，绝不能修改平台全局或其他工作空间连接器）。
     * 支持直接粘贴飞书多维表格完整链接（自动解析 appToken 与 tableId），大幅降低使用门槛。
     */
    public Map<String, Object> upsertForWorkspace(String ws, JsonNode body) {
        if (ws == null || ws.isBlank()) throw ApiException.validation("缺少工作空间上下文");
        ObjectNode normalized = body != null && body.isObject() ? (ObjectNode) body.deepCopy() : Json.obj();
        normalized.put("platformWide", false);
        String id = normalized.path("id").asText("").trim();
        if (!id.isEmpty()) {
            Optional<ConnectorRow> existing = findById(id);
            if (existing.isPresent() && !ws.equals(existing.get().workspaceId())) {
                throw new ApiException(HttpStatus.FORBIDDEN, "CONNECTOR_READONLY", "平台托管连接器仅管理员可修改，请新建自己的工作空间连接器");
            }
        }
        // 支持用户直接粘贴飞书多维表格浏览器链接，自动提取 appToken / wikiToken & tableId；编辑时以新链接为准覆盖旧值
        String bitableUrl = normalized.path("bitableUrl").asText("").trim();
        if (!bitableUrl.isEmpty()) {
            ObjectNode cfg = normalized.has("config") && normalized.get("config").isObject()
                    ? (ObjectNode) normalized.get("config") : Json.obj();
            cfg.put("bitableUrl", bitableUrl);
            extractBitableUrl(bitableUrl, cfg, true);
            normalized.set("config", cfg);
        }
        // 统一使用真实公域飞书直连模式（live），若填写了 Webhook URL 则立即做 SSRF 白名单校验
        String wh = normalized.path("secrets").path("webhookUrl").asText("").trim();
        if (!wh.isEmpty()) {
            validateOutboundUrl(wh, normalized.path("config"), allowLoopbackForTest);
        }
        normalized.put("mode", "live");
        return upsert(ws, normalized);
    }

    /** 普通工作空间用户删除自己创建的连接器（不可删除平台全局连接器）。 */
    public void deleteForWorkspace(String ws, String id) {
        ConnectorRow row = findById(id).orElseThrow(() -> ApiException.notFound("企业连接器"));
        if (ws == null || !ws.equals(row.workspaceId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "CONNECTOR_READONLY", "平台全局连接器不可删除");
        }
        delete(id);
    }

    public void delete(String id) {
        jdbc.sql("delete from enterprise_connector where id = ?").param(id).update();
        tokenCache.remove(id);
        final String cachePrefix = id + "|";
        wikiAppTokenCache.keySet().removeIf(k -> k.startsWith(cachePrefix));
    }

    public List<Map<String, Object>> recentAudits(String connectorId, int limit) {
        int lim = Math.max(1, Math.min(limit <= 0 ? 30 : limit, 200));
        if (connectorId != null && !connectorId.isBlank()) {
            return jdbc.sql("select * from connector_call_audit where connector_id = ? order by created_at desc limit ?")
                    .params(connectorId, lim).query((rs, i) -> mapAudit(rs)).list();
        }
        return jdbc.sql("select * from connector_call_audit order by created_at desc limit ?")
                .param(lim).query((rs, i) -> mapAudit(rs)).list();
    }

    // ==================== 连通性测试 ====================

    public Map<String, Object> testConnectorForWorkspace(String ws, String connectorId) {
        return testConnectorForWorkspace(ws, connectorId, null);
    }

    public Map<String, Object> testConnectorForWorkspace(String ws, String connectorId, JsonNode customCard) {
        ConnectorRow conn = requireEnabledConnector(connectorId);
        if (!isVisibleToWorkspace(conn, ws)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "CONNECTOR_FORBIDDEN", "无权访问或测试其他工作空间的私有连接器");
        }
        return testConnectorRow(conn, customCard);
    }

    public Map<String, Object> testConnector(String connectorId) {
        return testConnector(connectorId, null);
    }

    public Map<String, Object> testConnector(String connectorId, JsonNode customCard) {
        return testConnectorRow(requireEnabledConnector(connectorId), customCard);
    }

    private Map<String, Object> testConnectorRow(ConnectorRow conn, JsonNode customCard) {
        if ("feishu_bitable".equals(conn.kind())) {
            return bitableList(conn.id(), null, Map.of("pageSize", 5));
        }
        boolean hasCustom = customCard != null && customCard.isObject()
                && (!customCard.path("title").asText("").isBlank() || !customCard.path("content").asText("").isBlank());
        if (hasCustom) {
            String title = truncate(customCard.path("title").asText("Pallas 试发卡片").trim(), 200);
            String content = truncate(customCard.path("content").asText("").trim(), 8000);
            String color = normalizeCardColor(customCard.path("templateColor").asText(customCard.path("color").asText("blue")));
            List<Map<String, String>> fields = parseCardFields(customCard.get("fields"));
            if (fields.isEmpty()) {
                fields = List.of(
                        Map.of("label", "连接器", "value", conn.name()),
                        Map.of("label", "发送时间", "value", Instant.now().toString())
                );
            }
            return executeSendFeishuCard(conn, null, title.isBlank() ? "Pallas 试发卡片" : title, content, color, fields, List.of());
        }
        return executeSendFeishuCard(conn, null,
                "Pallas 连接器连通性自检",
                "连接器「" + conn.name() + "」连通性验证通过，后续可在对话、网页应用、云函数或全栈服务中直接调用（无需填写群 ID）。",
                "blue",
                List.of(Map.of("label", "连接器 ID", "value", conn.id()), Map.of("label", "时间", "value", Instant.now().toString())),
                List.of());
    }

    // ==================== 1. 发送公域飞书交互卡片 ====================

    /** 统一解析应用侧（前端 SDK / 内部全栈网关）发卡请求：兼容多种常见字段别名、自动回退工作空间默认机器人、忽略多余 groupId。 */
    @SuppressWarnings("unchecked")
    public Map<String, Object> sendFeishuCardFromPayload(String appId, JsonNode b) {
        String connectorId = b == null ? "" : firstNonBlank(
                b.path("connectorId").asText(""),
                b.path("connector_id").asText(""));
        String title = b == null ? "Pallas 应用通知" : firstNonBlank(
                b.path("title").asText(""),
                b.path("heading").asText(""),
                b.path("subject").asText(""),
                "Pallas 应用通知");
        String content = b == null ? "" : firstNonBlank(
                b.path("content").asText(""),
                b.path("text").asText(""),
                b.path("markdown").asText(""),
                b.path("message").asText(""));
        String color = normalizeCardColor(b == null ? "blue" : firstNonBlank(
                b.path("templateColor").asText(""),
                b.path("color").asText(""),
                b.path("headerColor").asText(""),
                "blue"));
        List<Map<String, String>> fields = parseCardFields(b == null ? null : b.get("fields"));
        List<Map<String, Object>> buttons = new ArrayList<>();
        if (b != null && b.has("buttons") && b.get("buttons").isArray()) {
            int count = 0;
            for (JsonNode n : b.get("buttons")) {
                if (count++ >= 4) break;
                if (n != null && n.isObject()) {
                    buttons.add(Json.convert(n, Map.class));
                }
            }
        }
        return sendFeishuCard(
                connectorId,
                appId,
                truncate(title, 200),
                truncate(content, 8000),
                color,
                fields,
                buttons);
    }

    private static List<Map<String, String>> parseCardFields(JsonNode node) {
        List<Map<String, String>> fields = new ArrayList<>();
        if (node == null || !node.isArray()) return fields;
        int count = 0;
        for (JsonNode n : node) {
            if (count++ >= 20) break;
            if (n == null || !n.isObject()) continue;
            String label = firstNonBlank(n.path("label").asText(""), n.path("key").asText(""), n.path("name").asText(""));
            String value = n.path("value").asText("");
            if (!label.isBlank() || !value.isBlank()) {
                fields.add(Map.of("label", truncate(label, 80), "value", truncate(value, 500)));
            }
        }
        return fields;
    }

    private static String normalizeCardColor(String raw) {
        String c = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return VALID_CARD_COLORS.contains(c) ? c : "blue";
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) return c.trim();
        }
        return "";
    }

    public Map<String, Object> sendFeishuCard(String connectorId, String appId, String title, String content,
                                              String templateColor, List<Map<String, String>> fields,
                                              List<Map<String, Object>> buttons) {
        ConnectorRow conn = resolveConnector(connectorId, appId, "feishu_bot", "feishu_app");
        return executeSendFeishuCard(conn, appId, title, content, templateColor, fields, buttons);
    }

    /** 对话 / 工作空间级安全调用：严格校验工作空间隔离后发送飞书交互卡片。 */
    public Map<String, Object> sendFeishuCardForWorkspace(String ws, String connectorIdOrName, String appId,
                                                          String title, String content, String templateColor,
                                                          List<Map<String, String>> fields,
                                                          List<Map<String, Object>> buttons) {
        ConnectorRow conn = resolveConnectorForWorkspace(ws, connectorIdOrName, "feishu_bot", "feishu_app");
        return executeSendFeishuCard(conn, appId, title, content, templateColor, fields, buttons);
    }

    private Map<String, Object> executeSendFeishuCard(ConnectorRow conn, String appId, String title, String content,
                                                      String templateColor, List<Map<String, String>> fields,
                                                      List<Map<String, Object>> buttons) {
        enforceRateLimit(conn);
        long t0 = System.currentTimeMillis();

        // 若飞书群自定义机器人配置了安全关键词（config.keyword），且标题/正文未包含，则自动在标题前置关键词避免触发 19024 拦截
        String effectiveTitle = (title == null || title.isBlank()) ? "Pallas 通知" : title;
        String effectiveContent = content == null ? "" : content;
        if ("feishu_bot".equals(conn.kind()) && conn.config() != null) {
            String kw = conn.config().path("keyword").asText(conn.config().path("securityKeyword").asText("")).trim();
            if (!kw.isEmpty() && !effectiveTitle.contains(kw) && !effectiveContent.contains(kw)) {
                effectiveTitle = "[" + kw + "] " + effectiveTitle;
            }
        }

        Map<String, Object> card = buildInteractiveCard(effectiveTitle, effectiveContent, normalizeCardColor(templateColor), fields, buttons);
        String reqSummary = "title=" + truncate(effectiveTitle, 80) + " mode=" + conn.mode();

        try {
            JsonNode secrets = decryptSecrets(conn);
            String webhookUrl = secrets.path("webhookUrl").asText(conn.config().path("webhookUrl").asText("")).trim();
            if ("feishu_bot".equals(conn.kind())) {
                if (webhookUrl.isEmpty()) {
                    throw ApiException.validation("飞书群机器人未配置 Webhook 地址，请在「生态」页编辑并填写 https://open.feishu.cn/open-apis/bot/v2/hook/...");
                }
                validateOutboundUrl(webhookUrl, conn.config(), allowLoopbackForTest);
                Map<String, Object> payload = new LinkedHashMap<>();
                String signSecret = secrets.path("webhookSignSecret").asText(secrets.path("webhookSecret").asText("")).trim();
                if (!signSecret.isEmpty()) {
                    long ts = Instant.now().getEpochSecond();
                    payload.put("timestamp", String.valueOf(ts));
                    payload.put("sign", feishuBotSign(ts, signSecret));
                }
                payload.put("msg_type", "interactive");
                payload.put("card", card);
                HttpResponse<String> resp = postJson(webhookUrl, Json.write(payload), Map.of());
                if (resp.statusCode() >= 400) {
                    throw new IllegalStateException("飞书机器人接口返回 HTTP " + resp.statusCode() + ": " + truncate(resp.body(), 300));
                }
                JsonNode parsed = Json.read(resp.body());
                int code = parsed != null ? parsed.path("code").asInt(parsed.path("StatusCode").asInt(0)) : 0;
                if (code != 0) {
                    String rawMsg = parsed != null ? parsed.path("msg").asText(parsed.path("StatusMessage").asText(resp.body())) : resp.body();
                    throw new IllegalStateException(formatFeishuWebhookError(code, rawMsg));
                }
                Map<String, Object> out = Map.of("ok", true, "mode", "live", "connectorId", conn.id(), "connectorName", conn.name(), "response", parsed == null ? resp.body() : parsed);
                recordAudit(conn.id(), appId, "feishu.sendCard", "ok", System.currentTimeMillis() - t0, reqSummary, truncate(resp.body(), 300), null);
                return out;
            }

            // feishu_app：使用 tenant_access_token 调用 open.feishu.cn/open-apis/im/v1/messages
            String apiBase = apiBaseOf(conn);
            String token = getTenantAccessToken(conn, apiBase, secrets);
            String chatId = conn.config().path("defaultChatId").asText("").trim();
            if (chatId.isEmpty()) throw ApiException.validation("飞书应用连接器未配置 defaultChatId");
            String url = apiBase + "/open-apis/im/v1/messages?receive_id_type=chat_id";
            validateOutboundUrl(url, conn.config(), allowLoopbackForTest);
            Map<String, Object> body = Map.of(
                    "receive_id", chatId,
                    "msg_type", "interactive",
                    "content", Json.write(card)
            );
            HttpResponse<String> resp = postJson(url, Json.write(body), Map.of("Authorization", "Bearer " + token));
            JsonNode parsed = Json.read(resp.body());
            if (resp.statusCode() >= 400 || (parsed != null && parsed.path("code").asInt(0) != 0)) {
                throw new IllegalStateException("飞书 IM 发卡失败: " + truncate(resp.body(), 300));
            }
            String messageId = parsed.path("data").path("message_id").asText("");
            recordAudit(conn.id(), appId, "feishu.sendCard", "ok", System.currentTimeMillis() - t0, reqSummary, "messageId=" + messageId, null);
            return Map.of("ok", true, "mode", "live", "connectorId", conn.id(), "connectorName", conn.name(), "messageId", messageId);
        } catch (Exception e) {
            recordAudit(conn.id(), appId, "feishu.sendCard", "error", System.currentTimeMillis() - t0, reqSummary, null, e.getMessage());
            throw e instanceof ApiException ae ? ae : new ApiException(HttpStatus.BAD_GATEWAY, "CONNECTOR_CALL_FAILED", e.getMessage());
        }
    }

    // ==================== 2. 公域飞书多维表格 (Bitable) CRUD ====================

    /** 从飞书浏览器链接提取 App Token / Table ID（不覆盖已有字段，适用于运行时兜底解析）。 */
    static void extractBitableUrl(String url, ObjectNode cfg) {
        extractBitableUrl(url, cfg, false);
    }

    /** 从飞书浏览器链接提取 App Token / Table ID；overwrite=true 时以新粘贴链接为准覆盖旧值并清理互斥 token。 */
    static void extractBitableUrl(String url, ObjectNode cfg, boolean overwrite) {
        if (url == null || url.isBlank() || cfg == null) return;
        var mApp = BASE_URL_APP_TOKEN.matcher(url);
        if (mApp.find()) {
            if (overwrite || cfg.path("appToken").asText("").isBlank()) cfg.put("appToken", mApp.group(1));
            if (overwrite || cfg.path("bitableAppToken").asText("").isBlank()) cfg.put("bitableAppToken", mApp.group(1));
            if (overwrite) cfg.remove("wikiToken");
        } else {
            var mWiki = WIKI_URL_NODE_TOKEN.matcher(url);
            if (mWiki.find()) {
                if (overwrite) {
                    cfg.put("wikiToken", mWiki.group(1));
                    cfg.remove("appToken");
                    cfg.remove("bitableAppToken");
                } else if (cfg.path("appToken").asText("").isBlank()
                        && cfg.path("bitableAppToken").asText("").isBlank()
                        && cfg.path("wikiToken").asText("").isBlank()) {
                    cfg.put("wikiToken", mWiki.group(1));
                }
            }
        }
        var mTbl = TABLE_ID.matcher(url);
        if (mTbl.find()) {
            if (overwrite || cfg.path("tableId").asText("").isBlank()) cfg.put("tableId", mTbl.group(1));
            if (overwrite || cfg.path("bitableTableId").asText("").isBlank()) cfg.put("bitableTableId", mTbl.group(1));
        }
    }

    /** 多维表格 App Token：直接用配置的 base 链接；如果配的是 wiki 链接，用租户令牌解析 wiki 节点背后的 bitable。 */
    private String bitableAppToken(ConnectorRow conn, String apiBase, String tenantToken, Map<String, Object> opts) {
        ObjectNode cfg = conn.config().deepCopy();
        String savedUrl = cfg.path("bitableUrl").asText("").trim();
        if (!savedUrl.isEmpty()) extractBitableUrl(savedUrl, cfg, false);
        String direct = optStr(opts, "appToken", cfg.path("bitableAppToken").asText(cfg.path("appToken").asText("")));
        if (!direct.isBlank()) return direct;
        String wikiToken = cfg.path("wikiToken").asText("").trim();
        if (wikiToken.isBlank()) return "";
        return resolveWikiAppToken(conn, apiBase, tenantToken, wikiToken);
    }

    /** 多维表格 Table ID：优先显式参数，其次配置字段，最后从保存的 bitableUrl 兜底提取。 */
    private String bitableTableId(ConnectorRow conn, Map<String, Object> opts) {
        ObjectNode cfg = conn.config().deepCopy();
        String savedUrl = cfg.path("bitableUrl").asText("").trim();
        if (!savedUrl.isEmpty()) extractBitableUrl(savedUrl, cfg, false);
        return optStr(opts, "tableId", cfg.path("bitableTableId").asText(cfg.path("tableId").asText("")));
    }

    private String resolveWikiAppToken(ConnectorRow conn, String apiBase, String tenantToken, String wikiToken) {
        String cacheKey = conn.id() + "|" + wikiToken;
        CachedToken cached = wikiAppTokenCache.get(cacheKey);
        if (cached != null && cached.expiresAt().isAfter(Instant.now())) return cached.token();
        String url = apiBase + "/open-apis/wiki/v2/spaces/get_node?token="
                + java.net.URLEncoder.encode(wikiToken, StandardCharsets.UTF_8);
        validateOutboundUrl(url, conn.config(), allowLoopbackForTest);
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(12))
                    .header("Authorization", "Bearer " + tenantToken).GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode parsed = Json.read(resp.body());
            if (resp.statusCode() >= 400 || (parsed != null && parsed.path("code").asInt(0) != 0)) {
                int feishuCode = parsed != null ? parsed.path("code").asInt(resp.statusCode()) : resp.statusCode();
                String feishuMsg = parsed != null ? parsed.path("msg").asText("") : "";
                throw new IllegalStateException(
                        "解析飞书 Wiki 节点失败（code=" + feishuCode + (feishuMsg.isBlank() ? "" : ", " + feishuMsg)
                                + "）。请确认飞书自建应用已开通 wiki:wiki:readonly 权限，且已将该应用添加为该知识库/多维表格的协作者；原始响应："
                                + truncate(resp.body(), 240));
            }
            JsonNode node = parsed.path("data").path("node");
            String objType = node.path("obj_type").asText("");
            String objToken = node.path("obj_token").asText("");
            if (!"bitable".equals(objType) || objToken.isBlank()) {
                throw ApiException.validation("这个飞书 Wiki 链接指向的是「" + (objType.isBlank() ? "未知类型" : objType)
                        + "」，不是多维表格；请改用多维表格自己的 /base/ 链接，或选择指向多维表格的 Wiki 节点");
            }
            wikiAppTokenCache.put(cacheKey, new CachedToken(objToken, Instant.now().plusSeconds(1800)));
            return objToken;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "BITABLE_WIKI_RESOLVE_FAILED", "解析飞书 Wiki 链接失败：" + e.getMessage());
        }
    }

    public Map<String, Object> bitableList(String connectorId, String appId, Map<String, Object> opts) {
        ConnectorRow conn = resolveConnector(connectorId, appId, "feishu_bitable", "feishu_app");
        return executeBitableList(conn, appId, opts);
    }

    /** 对话 / Runner 安全只读探查：严格按当前工作空间隔离。 */
    public Map<String, Object> bitableListForWorkspace(String ws, String connectorIdOrName, String appId, Map<String, Object> opts) {
        ConnectorRow conn = resolveConnectorForWorkspace(ws, connectorIdOrName, "feishu_bitable", "feishu_app");
        return executeBitableList(conn, appId, opts);
    }

    private Map<String, Object> executeBitableList(ConnectorRow conn, String appId, Map<String, Object> opts) {
        enforceRateLimit(conn);
        long t0 = System.currentTimeMillis();
        try {
            JsonNode secrets = decryptSecrets(conn);
            String apiBase = apiBaseOf(conn);
            String token = getTenantAccessToken(conn, apiBase, secrets);
            String appToken = bitableAppToken(conn, apiBase, token, opts);
            String tableId = bitableTableId(conn, opts);
            if (appToken.isBlank() || tableId.isBlank()) {
                throw ApiException.validation("缺少多维表格 bitableAppToken 或 bitableTableId，请在连接器中粘贴包含 /base/ 或 /wiki/ 且带 ?table= 的完整多维表格链接");
            }
            int pageSize = 20;
            String pageToken = "";
            if (opts != null) {
                Object ps = opts.containsKey("pageSize") ? opts.get("pageSize") : opts.get("page_size");
                if (ps != null) {
                    try { pageSize = Integer.parseInt(String.valueOf(ps).trim()); } catch (NumberFormatException ignored) { }
                }
                Object pt = opts.containsKey("pageToken") ? opts.get("pageToken") : opts.get("page_token");
                if (pt != null) pageToken = String.valueOf(pt).trim();
            }
            pageSize = Math.max(1, Math.min(100, pageSize));
            String url = apiBase + "/open-apis/bitable/v1/apps/" + appToken + "/tables/" + tableId + "/records?page_size=" + pageSize;
            if (!pageToken.isEmpty()) url += "&page_token=" + java.net.URLEncoder.encode(pageToken, java.nio.charset.StandardCharsets.UTF_8);
            validateOutboundUrl(url, conn.config(), allowLoopbackForTest);
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(12))
                    .header("Authorization", "Bearer " + token).GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode parsed = Json.read(resp.body());
            if (resp.statusCode() >= 400 || (parsed != null && parsed.path("code").asInt(0) != 0)) {
                throw new IllegalStateException("多维表格查询失败: " + truncate(resp.body(), 300));
            }
            JsonNode dataNode = parsed.path("data");
            int total = dataNode.path("total").asInt(dataNode.path("items").isArray() ? dataNode.path("items").size() : 0);
            recordAudit(conn.id(), appId, "bitable.list", "ok", System.currentTimeMillis() - t0, "appToken=" + appToken, "total=" + total, null);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("mode", "live");
            out.put("connectorId", conn.id());
            out.put("connectorName", conn.name());
            out.put("total", total);
            out.put("items", dataNode.path("items"));
            out.put("data", dataNode);
            return out;
        } catch (Exception e) {
            recordAudit(conn.id(), appId, "bitable.list", "error", System.currentTimeMillis() - t0, "list", null, e.getMessage());
            throw e instanceof ApiException ae ? ae : new ApiException(HttpStatus.BAD_GATEWAY, "BITABLE_FAILED", e.getMessage());
        }
    }

    public Map<String, Object> bitableCreate(String connectorId, String appId, Map<String, Object> fields, Map<String, Object> opts) {
        ConnectorRow conn = resolveConnector(connectorId, appId, "feishu_bitable", "feishu_app");
        return executeBitableCreate(conn, appId, fields, opts);
    }

    /** 对话中按用户明确要求写入多维表格记录：严格按当前工作空间隔离。 */
    public Map<String, Object> bitableCreateForWorkspace(String ws, String connectorIdOrName, String appId,
                                                         Map<String, Object> fields, Map<String, Object> opts) {
        ConnectorRow conn = resolveConnectorForWorkspace(ws, connectorIdOrName, "feishu_bitable", "feishu_app");
        return executeBitableCreate(conn, appId, fields, opts);
    }

    private Map<String, Object> executeBitableCreate(ConnectorRow conn, String appId, Map<String, Object> fields, Map<String, Object> opts) {
        enforceRateLimit(conn);
        long t0 = System.currentTimeMillis();
        try {
            JsonNode secrets = decryptSecrets(conn);
            String apiBase = apiBaseOf(conn);
            String token = getTenantAccessToken(conn, apiBase, secrets);
            String appToken = bitableAppToken(conn, apiBase, token, opts);
            String tableId = bitableTableId(conn, opts);
            if (appToken.isBlank() || tableId.isBlank()) {
                throw ApiException.validation("缺少多维表格 bitableAppToken 或 bitableTableId，请在连接器中粘贴包含 /base/ 或 /wiki/ 且带 ?table= 的完整多维表格链接");
            }
            String url = apiBase + "/open-apis/bitable/v1/apps/" + appToken + "/tables/" + tableId + "/records";
            validateOutboundUrl(url, conn.config(), allowLoopbackForTest);
            HttpResponse<String> resp = postJson(url, Json.write(Map.of("fields", fields == null ? Map.of() : fields)), Map.of("Authorization", "Bearer " + token));
            JsonNode parsed = Json.read(resp.body());
            if (resp.statusCode() >= 400 || (parsed != null && parsed.path("code").asInt(0) != 0)) {
                throw new IllegalStateException("多维表格写入失败: " + truncate(resp.body(), 300));
            }
            JsonNode dataNode = parsed.path("data");
            JsonNode recNode = dataNode.path("record");
            String recId = recNode.path("record_id").asText(recNode.path("id").asText(dataNode.path("record_id").asText("")));
            recordAudit(conn.id(), appId, "bitable.create", "ok", System.currentTimeMillis() - t0, "create", truncate(resp.body(), 200), null);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("mode", "live");
            out.put("connectorId", conn.id());
            out.put("connectorName", conn.name());
            out.put("record_id", recId);
            out.put("recordId", recId);
            out.put("fields", recNode.path("fields"));
            out.put("data", dataNode);
            return out;
        } catch (Exception e) {
            recordAudit(conn.id(), appId, "bitable.create", "error", System.currentTimeMillis() - t0, "create", null, e.getMessage());
            throw e instanceof ApiException ae ? ae : new ApiException(HttpStatus.BAD_GATEWAY, "BITABLE_FAILED", e.getMessage());
        }
    }

    public Map<String, Object> bitableUpdate(String connectorId, String appId, String recordId, Map<String, Object> fields, Map<String, Object> opts) {
        ConnectorRow conn = resolveConnector(connectorId, appId, "feishu_bitable", "feishu_app");
        enforceRateLimit(conn);
        long t0 = System.currentTimeMillis();
        try {
            JsonNode secrets = decryptSecrets(conn);
            String apiBase = apiBaseOf(conn);
            String token = getTenantAccessToken(conn, apiBase, secrets);
            String appToken = bitableAppToken(conn, apiBase, token, opts);
            String tableId = bitableTableId(conn, opts);
            if (appToken.isBlank() || tableId.isBlank()) {
                throw ApiException.validation("缺少多维表格 bitableAppToken 或 bitableTableId，请在连接器中粘贴包含 /base/ 或 /wiki/ 且带 ?table= 的完整多维表格链接");
            }
            if (recordId == null || recordId.isBlank()) {
                throw ApiException.validation("缺少待更新的多维表格记录 ID（recordId）");
            }
            String url = apiBase + "/open-apis/bitable/v1/apps/" + appToken + "/tables/" + tableId + "/records/" + recordId;
            validateOutboundUrl(url, conn.config(), allowLoopbackForTest);
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(12))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token)
                    .PUT(HttpRequest.BodyPublishers.ofString(Json.write(Map.of("fields", fields == null ? Map.of() : fields))))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode parsed = Json.read(resp.body());
            if (resp.statusCode() >= 400 || (parsed != null && parsed.path("code").asInt(0) != 0)) {
                throw new IllegalStateException("多维表格更新失败: " + truncate(resp.body(), 300));
            }
            JsonNode dataNode = parsed.path("data");
            JsonNode recNode = dataNode.path("record");
            String recId = recNode.path("record_id").asText(recordId);
            recordAudit(conn.id(), appId, "bitable.update", "ok", System.currentTimeMillis() - t0, "recordId=" + recordId, "ok", null);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("mode", "live");
            out.put("connectorId", conn.id());
            out.put("record_id", recId);
            out.put("recordId", recId);
            out.put("fields", recNode.path("fields"));
            out.put("data", dataNode);
            return out;
        } catch (Exception e) {
            recordAudit(conn.id(), appId, "bitable.update", "error", System.currentTimeMillis() - t0, "update", null, e.getMessage());
            throw e instanceof ApiException ae ? ae : new ApiException(HttpStatus.BAD_GATEWAY, "BITABLE_FAILED", e.getMessage());
        }
    }

    // ==================== 3. 企业组织员工目录查询（云函数 ctx.org.searchEmployees） ====================

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.config.AuthProperties auth;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.source.AgwClientTokenService agwTokens;

    /** 查询平台已登录用户 + 公司 TPFM 员工目录（不再只限登录过的人）。 */
    public List<Map<String, String>> searchOrgEmployees(String query) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<Map<String, String>> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        try {
            jdbc.sql("""
                    select login_name, coalesce(nullif(display_name, ''), login_name) as name,
                           coalesce(department, '研发中心') as dept
                      from app_user
                     where lower(login_name) like ? or lower(coalesce(display_name, '')) like ?
                     limit 20
                    """).params("%" + q + "%", "%" + q + "%").query(rs -> {
                Map<String, String> e = Map.of(
                        "loginName", rs.getString("login_name"),
                        "realName", rs.getString("name"),
                        "department", rs.getString("dept"));
                if (seen.add(e.get("loginName"))) out.add(e);
            });
        } catch (Exception ignored) {}
        for (Map<String, String> e : directoryEmployees(q)) {
            if (seen.add(e.get("loginName"))) out.add(e);
        }
        return out.size() > 20 ? out.subList(0, 20) : out;
    }

    private List<Map<String, String>> directoryEmployees(String q) {
        if (auth == null || agwTokens == null) return List.of();
        try {
            String base = auth.sso().gatewayUrl().replaceAll("/+$", "");
            String token = agwTokens.metisServiceToken();
            List<Map<String, String>> byName = tpfmQuery(base, "name", q, token);
            List<Map<String, String>> out = byName.isEmpty() ? tpfmQuery(base, "accounts", q, token) : byName;
            log.info("员工目录查询 q={} byName={} byAccounts={}", q, byName.size(), out.size());
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<Map<String, String>> tpfmQuery(String base, String param, String q, String token) {
        try {
            String url = base + "/tpfm/v2/31/employeeVos?page=0&size=50&" + param + "="
                    + java.net.URLEncoder.encode(q, java.nio.charset.StandardCharsets.UTF_8);
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + token).GET().build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() >= 400) return List.of();
            JsonNode root = Json.read(res.body());
            JsonNode d = root.has("data") && !root.get("data").isNull() ? root.get("data") : root;
            JsonNode arr = d.isArray() ? d : d.path("content").isArray() ? d.get("content")
                    : d.path("records").isArray() ? d.get("records") : d.path("list").isArray() ? d.get("list") : null;
            List<Map<String, String>> out = new ArrayList<>();
            if (arr == null) return out;
            for (JsonNode e : arr) {
                String loginName = e.path("account").asText("");
                if (loginName.isBlank()) loginName = e.path("userAccount").asText(e.path("loginName").asText(""));
                if (loginName.isBlank()) continue;
                String realName = e.path("name").asText(e.path("userName").asText(loginName));
                String dept = e.path("unitName").asText(e.path("department").asText(""));
                out.add(Map.of("loginName", loginName, "realName", realName, "department", dept));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    // ==================== 卡片构建 & 内部工具 ====================

    public static Map<String, Object> buildInteractiveCard(String title, String content, String templateColor,
                                                           List<Map<String, String>> fields, List<Map<String, Object>> buttons) {
        String tpl = (templateColor == null || templateColor.isBlank()) ? "blue" : templateColor;
        List<Map<String, Object>> elements = new ArrayList<>();
        if (content != null && !content.isBlank()) {
            elements.add(Map.of("tag", "markdown", "content", content));
        }
        if (fields != null && !fields.isEmpty()) {
            List<Map<String, Object>> fList = new ArrayList<>();
            for (var f : fields) {
                fList.add(Map.of(
                        "is_short", true,
                        "text", Map.of("tag", "lark_md", "content", "**" + f.getOrDefault("label", "") + "**\n" + f.getOrDefault("value", ""))
                ));
            }
            elements.add(Map.of("tag", "div", "fields", fList));
        }
        if (buttons != null && !buttons.isEmpty()) {
            List<Map<String, Object>> actions = new ArrayList<>();
            for (var b : buttons) {
                Map<String, Object> btn = new LinkedHashMap<>();
                btn.put("tag", "button");
                btn.put("text", Map.of("tag", "plain_text", "content", String.valueOf(b.getOrDefault("label", "确认"))));
                btn.put("type", String.valueOf(b.getOrDefault("type", "primary")));
                if (b.containsKey("url") && b.get("url") != null) {
                    btn.put("url", String.valueOf(b.get("url")));
                } else {
                    btn.put("value", b.getOrDefault("value", Map.of()));
                }
                actions.add(btn);
            }
            elements.add(Map.of("tag", "action", "actions", actions));
        }
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("config", Map.of("wide_screen_mode", true));
        card.put("header", Map.of("template", tpl, "title", Map.of("tag", "plain_text", "content", title == null ? "Pallas 通知" : title)));
        card.put("elements", elements);
        return card;
    }

    private ConnectorRow resolveConnector(String connectorId, String appId, String primaryKind, String fallbackKind) {
        boolean hasAppContext = appId != null && !appId.isBlank();
        String callerWs = hasAppContext ? workspaceOfApp(appId) : null;
        if (connectorId != null && !connectorId.isBlank()) {
            ConnectorRow conn = requireEnabledConnector(connectorId);
            if (hasAppContext && !isVisibleToWorkspace(conn, callerWs)) {
                throw new ApiException(HttpStatus.FORBIDDEN, "CONNECTOR_FORBIDDEN", "当前应用无权调用其他工作空间的私有连接器");
            }
            return conn;
        }
        Optional<ConnectorRow> found;
        if (callerWs != null && !callerWs.isBlank()) {
            found = jdbc.sql("""
                    select * from enterprise_connector
                     where enabled = true and kind in (?, ?)
                       and (workspace_id is null or workspace_id = ?)
                     order by (workspace_id = ?) desc, (mode = 'live') desc, updated_at desc
                     limit 1
                    """).params(primaryKind, fallbackKind, callerWs, callerWs).query((rs, i) -> mapRow(rs)).optional();
        } else {
            found = jdbc.sql("""
                    select * from enterprise_connector
                     where enabled = true and kind in (?, ?)
                       and workspace_id is null
                     order by (mode = 'live') desc, updated_at desc
                     limit 1
                    """).params(primaryKind, fallbackKind).query((rs, i) -> mapRow(rs)).optional();
        }
        return found.orElseThrow(() -> ApiException.notFound("可用的 " + primaryKind + " 连接器"));
    }

    /** 严格按工作空间可见性解析连接器（支持传 ID、精确名称或留空自动取工作空间默认同类型连接器）。 */
    private ConnectorRow resolveConnectorForWorkspace(String ws, String connectorIdOrName, String primaryKind, String fallbackKind) {
        if (ws == null || ws.isBlank()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "CONNECTOR_FORBIDDEN", "缺少工作空间上下文");
        }
        String target = connectorIdOrName == null ? "" : connectorIdOrName.trim();
        if (!target.isEmpty()) {
            Optional<ConnectorRow> byId = findById(target);
            if (byId.isPresent()) {
                ConnectorRow conn = byId.get();
                if (!isVisibleToWorkspace(conn, ws)) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "CONNECTOR_FORBIDDEN", "无权调用其他工作空间的私有连接器");
                }
                if (!conn.enabled()) {
                    throw ApiException.conflict("CONNECTOR_DISABLED", "该企业连接器已禁用：" + conn.name());
                }
                if (!primaryKind.equals(conn.kind()) && !fallbackKind.equals(conn.kind())) {
                    throw ApiException.validation("连接器「" + conn.name() + "」类型为 " + conn.kind() + "，不支持当前操作");
                }
                return conn;
            }
            Optional<ConnectorRow> byName = jdbc.sql("""
                    select * from enterprise_connector
                     where enabled = true and lower(name) = lower(?)
                       and (workspace_id is null or workspace_id = ?)
                     order by (workspace_id = ?) desc, updated_at desc
                     limit 1
                    """).params(target, ws, ws).query((rs, i) -> mapRow(rs)).optional();
            if (byName.isPresent()) {
                ConnectorRow conn = byName.get();
                if (!primaryKind.equals(conn.kind()) && !fallbackKind.equals(conn.kind())) {
                    throw ApiException.validation("连接器「" + conn.name() + "」类型为 " + conn.kind() + "，不支持当前操作");
                }
                return conn;
            }
            throw ApiException.notFound("企业连接器「" + target + "」");
        }
        return jdbc.sql("""
                select * from enterprise_connector
                 where enabled = true and kind in (?, ?)
                   and (workspace_id is null or workspace_id = ?)
                 order by (workspace_id = ?) desc, (mode = 'live') desc, updated_at desc
                 limit 1
                """).params(primaryKind, fallbackKind, ws, ws).query((rs, i) -> mapRow(rs)).optional()
                .orElseThrow(() -> ApiException.notFound("可用的 " + primaryKind + " 连接器"));
    }

    private ConnectorRow requireEnabledConnector(String id) {
        ConnectorRow conn = findById(id).orElseThrow(() -> ApiException.notFound("企业连接器"));
        if (!conn.enabled()) throw ApiException.conflict("CONNECTOR_DISABLED", "该企业连接器已禁用：" + conn.name());
        return conn;
    }

    private void enforceRateLimit(ConnectorRow conn) {
        long bucket = Instant.now().getEpochSecond() / 60L;
        if (rateWindows.size() > 1000) {
            rateWindows.entrySet().removeIf(e -> e.getValue().minuteBucket() < bucket - 2);
        }
        RateWindow rw = rateWindows.compute(conn.id(), (k, old) ->
                (old == null || old.minuteBucket() != bucket) ? new RateWindow(bucket, new AtomicInteger(0)) : old);
        if (rw.count().incrementAndGet() > conn.rateLimitPerMin()) {
            recordAudit(conn.id(), null, "rate_limit", "blocked", 0, "exceeded", null, "超出每分钟限流阈值 " + conn.rateLimitPerMin());
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "CONNECTOR_RATE_LIMITED",
                    "连接器「" + conn.name() + "」触发限流（" + conn.rateLimitPerMin() + " 次/分钟）");
        }
    }

    private String getTenantAccessToken(ConnectorRow conn, String apiBase, JsonNode secrets) throws Exception {
        CachedToken cached = tokenCache.get(conn.id());
        if (cached != null && Instant.now().isBefore(cached.expiresAt())) {
            return cached.token();
        }
        String appId = conn.config().path("appId").asText(secrets.path("appId").asText("")).trim();
        String appSecret = secrets.path("appSecret").asText("").trim();
        if (appId.isEmpty() || appSecret.isEmpty()) {
            throw ApiException.validation("调用飞书开放平台需配置 App ID 与 App Secret");
        }
        String url = apiBase + "/open-apis/auth/v3/tenant_access_token/internal";
        validateOutboundUrl(url, conn.config(), allowLoopbackForTest);
        HttpResponse<String> resp = postJson(url, Json.write(Map.of("app_id", appId, "app_secret", appSecret)), Map.of());
        JsonNode parsed = Json.read(resp.body());
        if (resp.statusCode() >= 400 || parsed == null || parsed.path("code").asInt(-1) != 0) {
            throw new IllegalStateException("获取飞书 tenant_access_token 失败: " + truncate(resp.body(), 300));
        }
        String tok = parsed.path("tenant_access_token").asText("");
        int expireSec = Math.max(60, parsed.path("expire").asInt(7200) - 120);
        tokenCache.put(conn.id(), new CachedToken(tok, Instant.now().plusSeconds(expireSec)));
        return tok;
    }

    public static void validateOutboundUrl(String rawUrl, JsonNode config) {
        validateOutboundUrl(rawUrl, config, false);
    }

    static void validateOutboundUrl(String rawUrl, JsonNode config, boolean allowLoopback) {
        try {
            URI u = URI.create(rawUrl);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            if (!"https".equals(scheme) && !"http".equals(scheme)) {
                throw ApiException.validation("SSRF 拦截：仅允许 HTTP/HTTPS 协议");
            }
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
            if (host.isEmpty()) throw ApiException.validation("非法目标 URL");
            // 严禁访问云元数据地址；非测试模式严禁访问本机回环地址
            if (host.equals("169.254.169.254")) {
                throw ApiException.validation("SSRF 安全拦截：禁止访问元数据地址 " + host);
            }
            boolean isLoopback = host.equals("localhost") || host.startsWith("127.") || host.equals("::1");
            if (isLoopback) {
                if (allowLoopback) return;
                throw ApiException.validation("SSRF 安全拦截：禁止访问元数据或回环地址 " + host);
            }
            Set<String> allowed = new HashSet<>(DEFAULT_FEISHU_HOSTS);
            if (config != null && config.has("allowedHosts") && config.get("allowedHosts").isArray()) {
                config.get("allowedHosts").forEach(h -> allowed.add(h.asText("").trim().toLowerCase(Locale.ROOT)));
            }
            if (!allowed.contains(host)) {
                InetAddress addr = InetAddress.getByName(host);
                if (addr.isLinkLocalAddress() || addr.isLoopbackAddress() || addr.isAnyLocalAddress()) {
                    throw ApiException.validation("SSRF 安全拦截：目标域名解析到受限地址");
                }
                throw ApiException.validation("SSRF 白名单拦截：主机 " + host + " 未在允许列表（默认允许 open.feishu.cn / open.larksuite.com）");
            }
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw ApiException.validation("目标 URL 校验失败：" + e.getMessage());
        }
    }

    private HttpResponse<String> postJson(String url, String body, Map<String, String> headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(12))
                .header("Content-Type", "application/json; charset=utf-8");
        headers.forEach(b::header);
        return http.send(b.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode decryptSecrets(ConnectorRow conn) {
        if (conn.secretsEnc() == null || conn.secretsEnc().isBlank()) return Json.obj();
        try {
            JsonNode n = Json.read(crypto.decrypt(conn.secretsEnc()));
            return n == null ? Json.obj() : n;
        } catch (Exception e) {
            return Json.obj();
        }
    }

    private static String apiBaseOf(ConnectorRow conn) {
        String base = conn.config().path("apiBase").asText("https://open.feishu.cn").trim();
        if (base.isEmpty()) base = "https://open.feishu.cn";
        return base.replaceAll("/+$", "");
    }

    private static String feishuBotSign(long timestamp, String secret) throws Exception {
        String stringToSign = timestamp + "\n" + secret;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(stringToSign.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] signData = mac.doFinal(new byte[0]);
        return Base64.getEncoder().encodeToString(signData);
    }

    private void recordAudit(String connectorId, String appId, String action, String status, long durationMs,
                             String reqSummary, String resSummary, String error) {
        try {
            jdbc.sql("""
                    insert into connector_call_audit
                      (id, connector_id, app_id, action, status, duration_ms, request_summary, response_summary, error)
                    values (?,?,?,?,?,?,?,?,?)
                    """).params(Ids.newId("caud"), connectorId, appId, action, status, (int) durationMs,
                    truncate(reqSummary, 400), truncate(resSummary, 400), truncate(error, 1000)).update();
        } catch (Exception ignored) {}
    }

    private ConnectorRow mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ConnectorRow(
                rs.getString("id"), rs.getString("workspace_id"), rs.getString("name"),
                rs.getString("kind"), rs.getString("mode"), rs.getBoolean("enabled"),
                Json.read(rs.getString("config_json")), rs.getString("secrets_enc"),
                rs.getInt("rate_limit_per_min"), Db.ts(rs, "created_at"), Db.ts(rs, "updated_at")
        );
    }

    private Map<String, Object> toView(ConnectorRow r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("workspaceId", r.workspaceId());
        m.put("platformWide", r.workspaceId() == null);
        m.put("name", r.name());
        m.put("kind", r.kind());
        m.put("mode", r.mode());
        m.put("enabled", r.enabled());
        m.put("config", r.config() == null ? Json.obj() : r.config());
        m.put("hasSecrets", r.secretsEnc() != null && !r.secretsEnc().isBlank());
        m.put("rateLimitPerMin", r.rateLimitPerMin());
        m.put("createdAt", Db.iso(r.createdAt()));
        m.put("updatedAt", Db.iso(r.updatedAt()));
        return m;
    }

    private static Map<String, Object> mapAudit(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("connectorId", rs.getString("connector_id"));
        m.put("appId", rs.getString("app_id"));
        m.put("action", rs.getString("action"));
        m.put("status", rs.getString("status"));
        m.put("durationMs", rs.getInt("duration_ms"));
        m.put("requestSummary", rs.getString("request_summary"));
        m.put("responseSummary", rs.getString("response_summary"));
        m.put("error", rs.getString("error"));
        m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
        return m;
    }

    private static String optStr(Map<String, Object> opts, String key, String def) {
        if (opts != null && opts.get(key) != null && !String.valueOf(opts.get(key)).isBlank()) {
            return String.valueOf(opts.get(key)).trim();
        }
        return def == null ? "" : def.trim();
    }

    private static String formatFeishuWebhookError(int code, String rawMsg) {
        String lower = rawMsg == null ? "" : rawMsg.toLowerCase(Locale.ROOT);
        if (code == 19024 || lower.contains("key words not found")) {
            return "飞书群机器人开启了「自定义关键词」校验（错误码 " + code + "）：请在「生态 → 编辑连接器」中填入对应的安全关键词，系统发卡时将自动附带该关键词。";
        }
        if (code == 19021 || lower.contains("sign match fail")) {
            return "飞书群机器人「签名校验」失败（错误码 " + code + "）：请核对「签名校验 Secret」是否与飞书群机器人安全设置完全一致。";
        }
        if (code == 19001 || code == 19002 || lower.contains("invalid webhook") || lower.contains("not found")) {
            return "飞书群机器人 Webhook 地址无效或已被重置（错误码 " + code + "）：请在飞书群机器人设置中重新复制完整 Webhook 地址并更新。";
        }
        return "飞书机器人返回错误码 " + code + ": " + truncate(rawMsg, 260);
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
