package com.tcl.csot.zhiye.service.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.util.Db;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 生态级「应用 AI 助手」配置与预设管理服务（api 与 site 双进程共享）：
 * - 维护工作空间级可复用预设（workspace_assistant_preset），并内置开箱即用的零配置默认预设；
 * - 维护应用级开关与配置（app_assistant），预览与发布态热生效，零侵入应用源码；
 * - 提供带短时内存缓存的运行态配置读取，供 SiteFilter / ServiceProxyHandler / AppAssistantService 高频访问。
 */
@Service
public class AppAssistantConfigService {
    public static final String BUILTIN_PRESET_ID = "builtin-default";
    public static final String DEFAULT_NAME = "Pallas 应用助手";
    public static final String DEFAULT_WELCOME = "你好！我是这个应用的 AI 分析助手，可以帮你查询应用数据、做聚合对比分析、解答页面口径，或一键生成结构化分析报告。";
    public static final List<String> DEFAULT_QUICK_PROMPTS = List.of(
            "帮我汇总当前应用的核心数据指标",
            "分析当前数据的异常项或 Top 排行并画图",
            "帮我生成一份结构化数据分析报告"
    );

    public record Capabilities(
            boolean pageContext,
            boolean cloudDb,
            boolean dataSources,
            boolean bitable,
            boolean mcp,
            boolean reportExport,
            boolean feishuPush
    ) {
        public static final Capabilities ALL = new Capabilities(true, true, true, true, true, true, true);

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pageContext", pageContext);
            m.put("cloudDb", cloudDb);
            m.put("dataSources", dataSources);
            m.put("bitable", bitable);
            m.put("mcp", mcp);
            m.put("reportExport", reportExport);
            m.put("feishuPush", feishuPush);
            return m;
        }

        public static Capabilities parse(JsonNode n) {
            if (n == null || !n.isObject()) return ALL;
            return new Capabilities(
                    n.path("pageContext").asBoolean(true),
                    n.path("cloudDb").asBoolean(true),
                    n.path("dataSources").asBoolean(true),
                    n.path("bitable").asBoolean(true),
                    n.path("mcp").asBoolean(true),
                    n.path("reportExport").asBoolean(true),
                    n.path("feishuPush").asBoolean(true)
            );
        }
    }

    public record PresetRow(
            String id, String workspaceId, String name, String description,
            String welcomeMessage, String systemPersona, String knowledgeText,
            List<String> quickPrompts, List<String> mcpServerKeys, String feishuConnectorId,
            Capabilities capabilities, boolean builtin, String createdAt, String updatedAt
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", name);
            m.put("description", description);
            m.put("welcomeMessage", welcomeMessage);
            m.put("systemPersona", systemPersona);
            m.put("knowledgeText", knowledgeText);
            m.put("quickPrompts", quickPrompts);
            m.put("mcpServerKeys", mcpServerKeys);
            m.put("feishuConnectorId", feishuConnectorId);
            m.put("capabilities", capabilities.toMap());
            m.put("builtin", builtin);
            m.put("createdAt", createdAt);
            m.put("updatedAt", updatedAt);
            return m;
        }
    }

    public record AppConfig(
            String appId, boolean enabled, String presetId, String name,
            String welcomeMessage, String systemPersona, String knowledgeText,
            List<String> quickPrompts, List<String> mcpServerKeys, String feishuConnectorId,
            Capabilities capabilities, String updatedAt
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("appId", appId);
            m.put("enabled", enabled);
            m.put("presetId", presetId);
            m.put("name", name);
            m.put("welcomeMessage", welcomeMessage);
            m.put("systemPersona", systemPersona);
            m.put("knowledgeText", knowledgeText);
            m.put("quickPrompts", quickPrompts);
            m.put("mcpServerKeys", mcpServerKeys);
            m.put("feishuConnectorId", feishuConnectorId);
            m.put("capabilities", capabilities.toMap());
            m.put("updatedAt", updatedAt);
            return m;
        }

        /** 注入浏览器页面 window.__ZHIYE_CLOUD__.assistant 的精简公共配置（绝不含敏感内部 prompt 或密钥）。 */
        public Map<String, Object> clientView(boolean hasFeishuBot) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("enabled", enabled);
            m.put("name", name == null || name.isBlank() ? DEFAULT_NAME : name);
            m.put("welcome", welcomeMessage == null || welcomeMessage.isBlank() ? DEFAULT_WELCOME : welcomeMessage);
            m.put("quickPrompts", quickPrompts == null || quickPrompts.isEmpty() ? DEFAULT_QUICK_PROMPTS : quickPrompts);
            m.put("pageContext", capabilities.pageContext());
            m.put("reportExport", capabilities.reportExport());
            m.put("feishuPush", capabilities.feishuPush() && hasFeishuBot);
            return m;
        }
    }

    private record CachedConfig(AppConfig config, long expiresAt) {}

    private final JdbcClient jdbc;
    private final AppRepository apps;
    private final ConcurrentHashMap<String, CachedConfig> cache = new ConcurrentHashMap<>();
    private static final long CACHE_TTL_MS = 1_500L;

    public AppAssistantConfigService(JdbcClient jdbc, AppRepository apps) {
        this.jdbc = jdbc;
        this.apps = apps;
    }

    /** 应用归属转移或外部配置变更后立即失效内存缓存。 */
    public void invalidateCache(String appId) {
        if (appId != null) cache.remove(appId);
    }

    public PresetRow builtinPreset() {
        return new PresetRow(
                BUILTIN_PRESET_ID, "", DEFAULT_NAME + "（标准版）",
                "开箱即用：自动理解应用结构、感知当前页面数据、按访客权限查云表与已绑定数据源、精确统计画图并一键导出 Word/PDF 分析报告。",
                DEFAULT_WELCOME, "", "", DEFAULT_QUICK_PROMPTS, List.of(), null,
                Capabilities.ALL, true, null, null
        );
    }

    // ==================== 工作空间预设管理（「生态 -> AI 助手」） ====================

    public List<Map<String, Object>> listPresets(String ws) {
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(builtinPreset().toMap());
        List<PresetRow> rows = jdbc.sql("""
                select id, workspace_id, name, description, welcome_message, system_persona, knowledge_text,
                       quick_prompts, mcp_server_keys, feishu_connector_id, capabilities, created_at, updated_at
                  from workspace_assistant_preset
                 where workspace_id = ?
                 order by updated_at desc
                """).param(ws).query(AppAssistantConfigService::mapPreset).list();
        for (PresetRow r : rows) out.add(r.toMap());
        return out;
    }

    public Optional<PresetRow> findPreset(String ws, String presetId) {
        if (presetId == null || presetId.isBlank() || BUILTIN_PRESET_ID.equals(presetId)) {
            return Optional.of(builtinPreset());
        }
        return jdbc.sql("""
                select id, workspace_id, name, description, welcome_message, system_persona, knowledge_text,
                       quick_prompts, mcp_server_keys, feishu_connector_id, capabilities, created_at, updated_at
                  from workspace_assistant_preset
                 where id = ? and workspace_id = ?
                """).params(presetId, ws).query(AppAssistantConfigService::mapPreset).optional();
    }

    public Map<String, Object> createPreset(String ws, JsonNode body) {
        if (body == null || !body.isObject()) throw ApiException.validation("请提供助手预设参数");
        String name = trimMax(body.path("name").asText(""), 40);
        if (name.isEmpty()) throw ApiException.validation("请填写助手预设名称（1～40 字）");
        String id = Ids.newId("ast");
        String desc = trimMax(body.path("description").asText(""), 240);
        String welcome = trimMax(body.path("welcomeMessage").asText(""), 400);
        String persona = trimMax(body.path("systemPersona").asText(""), 2000);
        String knowledge = trimMax(body.path("knowledgeText").asText(""), 8000);
        List<String> quick = parseStringList(body.get("quickPrompts"), 6, 80);
        List<String> mcps = parseStringList(body.get("mcpServerKeys"), 10, 80);
        String feishuId = blankToNull(trimMax(body.path("feishuConnectorId").asText(""), 80));
        Capabilities caps = Capabilities.parse(body.get("capabilities"));

        jdbc.sql("""
                insert into workspace_assistant_preset
                  (id, workspace_id, name, description, welcome_message, system_persona, knowledge_text,
                   quick_prompts, mcp_server_keys, feishu_connector_id, capabilities)
                values (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?::jsonb)
                """).params(id, ws, name, desc, welcome, persona, knowledge,
                Json.write(quick), Json.write(mcps), feishuId, Json.write(caps.toMap())).update();
        return findPreset(ws, id).orElseThrow().toMap();
    }

    public Map<String, Object> updatePreset(String ws, String id, JsonNode body) {
        if (BUILTIN_PRESET_ID.equals(id)) throw ApiException.validation("内置标准预设不可修改，请新建自定义预设");
        PresetRow existing = findPreset(ws, id).orElseThrow(() -> ApiException.notFound("AI 助手预设"));
        if (body == null || !body.isObject()) return existing.toMap();
        String name = body.has("name") ? trimMax(body.path("name").asText(""), 40) : existing.name();
        if (name.isEmpty()) throw ApiException.validation("请填写助手预设名称（1～40 字）");
        String desc = body.has("description") ? trimMax(body.path("description").asText(""), 240) : existing.description();
        String welcome = body.has("welcomeMessage") ? trimMax(body.path("welcomeMessage").asText(""), 400) : existing.welcomeMessage();
        String persona = body.has("systemPersona") ? trimMax(body.path("systemPersona").asText(""), 2000) : existing.systemPersona();
        String knowledge = body.has("knowledgeText") ? trimMax(body.path("knowledgeText").asText(""), 8000) : existing.knowledgeText();
        List<String> quick = body.has("quickPrompts") ? parseStringList(body.get("quickPrompts"), 6, 80) : existing.quickPrompts();
        List<String> mcps = body.has("mcpServerKeys") ? parseStringList(body.get("mcpServerKeys"), 10, 80) : existing.mcpServerKeys();
        String feishuId = body.has("feishuConnectorId") ? blankToNull(trimMax(body.path("feishuConnectorId").asText(""), 80)) : existing.feishuConnectorId();
        Capabilities caps = body.has("capabilities") ? Capabilities.parse(body.get("capabilities")) : existing.capabilities();

        jdbc.sql("""
                update workspace_assistant_preset
                   set name = ?, description = ?, welcome_message = ?, system_persona = ?, knowledge_text = ?,
                       quick_prompts = ?::jsonb, mcp_server_keys = ?::jsonb, feishu_connector_id = ?,
                       capabilities = ?::jsonb, updated_at = now()
                 where id = ? and workspace_id = ?
                """).params(name, desc, welcome, persona, knowledge,
                Json.write(quick), Json.write(mcps), feishuId, Json.write(caps.toMap()), id, ws).update();
        return findPreset(ws, id).orElseThrow().toMap();
    }

    public void deletePreset(String ws, String id) {
        if (BUILTIN_PRESET_ID.equals(id)) throw ApiException.validation("内置标准预设不可删除");
        int n = jdbc.sql("delete from workspace_assistant_preset where id = ? and workspace_id = ?").params(id, ws).update();
        if (n == 0) throw ApiException.notFound("AI 助手预设");
    }

    // ==================== 应用级开关与配置 ====================

    public Map<String, Object> getForOwner(String ws, String appId) {
        AppRow app = requireApp(ws, appId);
        if (app.noPreview()) return defaultDisabled(appId).toMap();
        return loadAppConfig(appId).toMap();
    }

    /** 批量返回当前工作空间下所有已配置/已开启 AI 助手的应用状态（排除无页面的脚本与技能包，供「生态 → AI 助手」已有应用热开关使用）。 */
    public Map<String, Map<String, Object>> listWorkspaceAppStates(String ws) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        jdbc.sql("""
                select aa.app_id, aa.enabled, aa.name, aa.updated_at
                  from app_assistant aa
                  join app a on a.id = aa.app_id
                 where a.workspace_id = ?
                   and a.deleted_at is null
                   and coalesce(a.project_kind, '') not in ('script', 'skill')
                   and a.type <> '开发skill'
                """).params(ws).query((rs, i) -> {
            String aid = rs.getString("app_id");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("enabled", rs.getBoolean("enabled"));
            String n = rs.getString("name");
            item.put("name", (n == null || n.isBlank()) ? DEFAULT_NAME : n);
            item.put("updatedAt", Db.iso(Db.ts(rs, "updated_at")));
            out.put(aid, item);
            return aid;
        }).list();
        return out;
    }

    public Map<String, Object> upsertForOwner(String ws, String appId, JsonNode body) {
        AppRow app = requireApp(ws, appId);
        if (app.isSkill() || app.isScript()) {
            throw ApiException.validation("技能包或命令行脚本没有页面预览，暂不支持悬浮 AI 助手");
        }
        AppConfig cur = loadAppConfig(appId);
        if (body == null || !body.isObject()) return cur.toMap();

        boolean enabled = body.has("enabled") ? body.path("enabled").asBoolean(cur.enabled()) : cur.enabled();
        String requestedPresetId = body.has("presetId") ? blankToNull(body.path("presetId").asText("")) : cur.presetId();
        boolean applyPreset = body.path("applyPreset").asBoolean(false)
                || (body.has("presetId") && !Objects.equals(requestedPresetId, cur.presetId())
                && !body.has("name") && !body.has("welcomeMessage") && !body.has("knowledgeText"));

        PresetRow preset = null;
        if (requestedPresetId != null && !BUILTIN_PRESET_ID.equals(requestedPresetId)) {
            preset = findPreset(ws, requestedPresetId).orElseThrow(() -> ApiException.notFound("AI 助手预设"));
        } else if (BUILTIN_PRESET_ID.equals(requestedPresetId)) {
            preset = builtinPreset();
        }
        String dbPresetId = (preset == null || preset.builtin()) ? null : preset.id();

        String name;
        String welcome;
        String persona;
        String knowledge;
        List<String> quick;
        List<String> mcps;
        String feishuId;
        Capabilities caps;

        if (applyPreset && preset != null) {
            name = preset.builtin() ? DEFAULT_NAME : preset.name();
            welcome = preset.welcomeMessage();
            persona = preset.systemPersona();
            knowledge = preset.knowledgeText();
            quick = preset.quickPrompts();
            mcps = preset.mcpServerKeys();
            feishuId = preset.feishuConnectorId();
            caps = preset.capabilities();
        } else {
            name = body.has("name") ? trimMax(body.path("name").asText(""), 40) : cur.name();
            if (name.isEmpty()) name = DEFAULT_NAME;
            welcome = body.has("welcomeMessage") ? trimMax(body.path("welcomeMessage").asText(""), 400) : cur.welcomeMessage();
            persona = body.has("systemPersona") ? trimMax(body.path("systemPersona").asText(""), 2000) : cur.systemPersona();
            knowledge = body.has("knowledgeText") ? trimMax(body.path("knowledgeText").asText(""), 8000) : cur.knowledgeText();
            quick = body.has("quickPrompts") ? parseStringList(body.get("quickPrompts"), 6, 80) : cur.quickPrompts();
            mcps = body.has("mcpServerKeys") ? parseStringList(body.get("mcpServerKeys"), 10, 80) : cur.mcpServerKeys();
            feishuId = body.has("feishuConnectorId") ? blankToNull(trimMax(body.path("feishuConnectorId").asText(""), 80)) : cur.feishuConnectorId();
            caps = body.has("capabilities") ? Capabilities.parse(body.get("capabilities")) : cur.capabilities();
        }

        jdbc.sql("""
                insert into app_assistant
                  (app_id, enabled, preset_id, name, welcome_message, system_persona, knowledge_text,
                   quick_prompts, mcp_server_keys, feishu_connector_id, capabilities, updated_at)
                values (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?::jsonb, now())
                on conflict (app_id) do update set
                  enabled = excluded.enabled,
                  preset_id = excluded.preset_id,
                  name = excluded.name,
                  welcome_message = excluded.welcome_message,
                  system_persona = excluded.system_persona,
                  knowledge_text = excluded.knowledge_text,
                  quick_prompts = excluded.quick_prompts,
                  mcp_server_keys = excluded.mcp_server_keys,
                  feishu_connector_id = excluded.feishu_connector_id,
                  capabilities = excluded.capabilities,
                  updated_at = now()
                """).params(appId, enabled, dbPresetId, name, welcome, persona, knowledge,
                Json.write(quick), Json.write(mcps), feishuId, Json.write(caps.toMap())).update();
        cache.remove(appId);
        return loadAppConfig(appId).toMap();
    }

    /** 新建应用时一键启用（从创造页或会话页「生态」弹窗勾选带入；无页面的脚本/技能包直接跳过）。 */
    public void enableOnCreate(String ws, String appId, String presetId) {
        if (appId == null || appId.isBlank()) return;
        AppRow app = apps.find(ws, appId).orElse(null);
        if (app == null || app.noPreview()) return;
        PresetRow p = findPreset(ws, presetId).orElseGet(this::builtinPreset);
        String dbPresetId = p.builtin() ? null : p.id();
        String name = p.builtin() ? DEFAULT_NAME : p.name();
        jdbc.sql("""
                insert into app_assistant
                  (app_id, enabled, preset_id, name, welcome_message, system_persona, knowledge_text,
                   quick_prompts, mcp_server_keys, feishu_connector_id, capabilities, updated_at)
                values (?, true, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?::jsonb, now())
                on conflict (app_id) do update set enabled = true, updated_at = now()
                """).params(appId, dbPresetId, name, p.welcomeMessage(), p.systemPersona(), p.knowledgeText(),
                Json.write(p.quickPrompts()), Json.write(p.mcpServerKeys()), p.feishuConnectorId(),
                Json.write(p.capabilities().toMap())).update();
        cache.remove(appId);
    }

    /** 应用形态切换为无页面脚本/技能包时，自动关闭已开启的悬浮 AI 助手并清理运行态缓存。 */
    public void disable(String appId) {
        if (appId == null || appId.isBlank()) return;
        jdbc.sql("update app_assistant set enabled = false, updated_at = now() where app_id = ? and enabled = true")
                .param(appId).update();
        cache.remove(appId);
    }

    /** 运行态直读（无跨进程缓存延迟，供预览热开关即时生效使用）。 */
    public AppConfig runtimeConfigFresh(String appId) {
        if (appId == null || appId.isBlank()) return defaultDisabled(appId);
        AppConfig loaded = loadAppConfig(appId);
        cache.put(appId, new CachedConfig(loaded, System.currentTimeMillis() + CACHE_TTL_MS));
        return loaded;
    }

    /** 运行态读取（带短时缓存，供 SiteFilter / ServiceProxyHandler / AppAssistantService 使用）。 */
    public AppConfig runtimeConfig(String appId) {
        if (appId == null || appId.isBlank()) return defaultDisabled(appId);
        long now = System.currentTimeMillis();
        CachedConfig c = cache.get(appId);
        if (c != null && c.expiresAt() > now) return c.config();
        AppConfig loaded = loadAppConfig(appId);
        cache.put(appId, new CachedConfig(loaded, now + CACHE_TTL_MS));
        return loaded;
    }

    public boolean isEnabled(String appId) {
        return runtimeConfig(appId).enabled();
    }

    public void evictCache(String appId) {
        if (appId != null) cache.remove(appId);
    }

    private AppConfig loadAppConfig(String appId) {
        return jdbc.sql("""
                select aa.app_id, aa.enabled, aa.preset_id, aa.name, aa.welcome_message, aa.system_persona, aa.knowledge_text,
                       aa.quick_prompts, aa.mcp_server_keys, aa.feishu_connector_id, aa.capabilities, aa.updated_at
                  from app_assistant aa
                  join app a on a.id = aa.app_id
                 where aa.app_id = ?
                   and a.deleted_at is null
                   and coalesce(a.project_kind, '') not in ('script', 'skill')
                   and a.type <> '开发skill'
                """).param(appId).query(AppAssistantConfigService::mapAppConfig)
                .optional().orElseGet(() -> defaultDisabled(appId));
    }

    private static AppConfig defaultDisabled(String appId) {
        return new AppConfig(appId, false, BUILTIN_PRESET_ID, DEFAULT_NAME, DEFAULT_WELCOME, "", "",
                DEFAULT_QUICK_PROMPTS, List.of(), null, Capabilities.ALL, null);
    }

    private AppRow requireApp(String ws, String appId) {
        return apps.find(ws, appId).orElseThrow(() -> ApiException.notFound("应用"));
    }

    private static PresetRow mapPreset(ResultSet rs, int i) throws SQLException {
        return new PresetRow(
                rs.getString("id"),
                rs.getString("workspace_id"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getString("welcome_message"),
                rs.getString("system_persona"),
                rs.getString("knowledge_text"),
                readStringList(rs.getString("quick_prompts")),
                readStringList(rs.getString("mcp_server_keys")),
                rs.getString("feishu_connector_id"),
                Capabilities.parse(readJson(rs.getString("capabilities"))),
                false,
                Db.iso(Db.ts(rs, "created_at")),
                Db.iso(Db.ts(rs, "updated_at"))
        );
    }

    private static AppConfig mapAppConfig(ResultSet rs, int i) throws SQLException {
        String pid = rs.getString("preset_id");
        List<String> qp = readStringList(rs.getString("quick_prompts"));
        return new AppConfig(
                rs.getString("app_id"),
                rs.getBoolean("enabled"),
                pid == null || pid.isBlank() ? BUILTIN_PRESET_ID : pid,
                rs.getString("name"),
                rs.getString("welcome_message"),
                rs.getString("system_persona"),
                rs.getString("knowledge_text"),
                qp.isEmpty() ? DEFAULT_QUICK_PROMPTS : qp,
                readStringList(rs.getString("mcp_server_keys")),
                rs.getString("feishu_connector_id"),
                Capabilities.parse(readJson(rs.getString("capabilities"))),
                Db.iso(Db.ts(rs, "updated_at"))
        );
    }

    private static JsonNode readJson(String raw) {
        if (raw == null || raw.isBlank()) return Json.obj();
        try { return Json.read(raw); } catch (Exception e) { return Json.obj(); }
    }

    private static List<String> readStringList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            JsonNode arr = Json.read(raw);
            if (!arr.isArray()) return List.of();
            List<String> out = new ArrayList<>();
            for (JsonNode n : arr) {
                String s = n.asText("").trim();
                if (!s.isEmpty()) out.add(s);
            }
            return List.copyOf(out);
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<String> parseStringList(JsonNode arr, int maxItems, int maxChars) {
        if (arr == null || !arr.isArray()) return List.of();
        List<String> out = new ArrayList<>();
        for (JsonNode n : arr) {
            if (out.size() >= maxItems) break;
            String s = trimMax(n.asText(""), maxChars);
            if (!s.isEmpty() && !out.contains(s)) out.add(s);
        }
        return List.copyOf(out);
    }

    private static String trimMax(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
