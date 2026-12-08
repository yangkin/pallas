package com.tcl.csot.zhiye.service.cloud;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.storage.ObjectStore;
import com.tcl.csot.zhiye.repository.VersionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * 云服务：每个应用一份独立的 Postgres schema 和一份对象存储前缀，应用令牌只代表这一个应用。
 * v1 只支持「预览里用」——令牌注入到预览页面；发布的站点暂不注入（见 docs/cloud-services.md）。
 */
@Service
public class CloudService {
    private static final Logger log = LoggerFactory.getLogger(CloudService.class);
    private static final String DEV_SECRET = "zhiye-cloud-dev-secret";
    private static final String LEGACY_DEV_SECRET = "zhiye-dev-cloud-secret-change-me";
    private static final int MIN_PROD_SECRET_LENGTH = 24;
    private static final Set<String> WEAK_DEV_SECRETS = Set.of(
            DEV_SECRET,
            LEGACY_DEV_SECRET,
            "dev",
            "changeme",
            "secret"
    );
    private static final Set<String> BLOCKED_UPLOAD_EXTENSIONS = Set.of(
            "exe", "dll", "bat", "cmd", "sh", "bash", "msi", "ps1",
            "vbs", "vbe", "jse", "wsf", "wsh", "jar", "war", "ear",
            "com", "scr", "pif", "cpl", "php", "phtml", "jsp", "jspx",
            "asp", "aspx", "apk", "ipa", "dmg", "pkg", "deb", "rpm",
            "elf", "so", "dylib", "svg", "svgz"
    );
    static final int MAX_TABLES = com.tcl.csot.zhiye.constants.Capabilities.MAX_TABLES;
    static final int MAX_COLUMNS = 40;
    static final int MAX_ROWS = 200;
    private static final Set<String> TYPES = Set.of("text", "int", "integer", "bigint", "real", "double precision", "numeric", "boolean", "date", "timestamp", "timestamptz", "jsonb");
    private static final java.util.regex.Pattern NAME = java.util.regex.Pattern.compile("[a-z_][a-z0-9_]{0,62}");

    private final JdbcClient jdbc;
    private final ObjectStore store;
    private final AppRepository apps;
    private final VersionRepository versions;
    private final GitService git;
    /** 令牌签名密钥，启动时确定；生产环境不允许回落到开发密钥 */
    private final String secretKey;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.ops.PlatformLogService platformLogs;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.transaction.support.TransactionTemplate txTemplate;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.tcl.csot.zhiye.service.connector.AutomationTriggerService automationTriggers;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DatabaseQuotaService dbQuota;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.app.AppPublishLockService publishLocks;
    /** 按应用粒度的 Schema 操作锁，避免不同应用的启用/建表互相阻塞（严格位于 AppPublishLock 之下：AppPublishLock → schemaLock → DB 事务） */
    private final java.util.concurrent.ConcurrentHashMap<String, Object> schemaLocks = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long META_CACHE_TTL_MS = 10_000L;
    private static final int MAX_META_CACHE_ENTRIES = 1024;
    private record MetaCacheEntry<T>(T value, long expiresAt) {
        boolean fresh() { return System.currentTimeMillis() < expiresAt; }
    }
    /** 短 TTL 表元数据缓存（appId + "\0" + tableName -> {columns, policy}），写 Schema / 切预设时立即失效 */
    private final java.util.concurrent.ConcurrentHashMap<String, MetaCacheEntry<Map<String, Object>>> tableMetaCache = new java.util.concurrent.ConcurrentHashMap<>();
    /** 短 TTL 表清单缓存（appId + "\0" + versionId -> tables list），消除重复 JGit + DB 查询 */
    private final java.util.concurrent.ConcurrentHashMap<String, MetaCacheEntry<List<Map<String, Object>>>> tablesListCache = new java.util.concurrent.ConcurrentHashMap<>();
    /** 不可变 Git commit 粒度的 schema 表注释缓存（appId:commit -> table->desc） */
    private final java.util.concurrent.ConcurrentHashMap<String, Map<String, String>> commitDescCache = new java.util.concurrent.ConcurrentHashMap<>();
    /** 不可变 Git commit 粒度的 policies.json 元信息缓存（appId:commit -> ParsedPolicies） */
    private final java.util.concurrent.ConcurrentHashMap<String, CloudPolicy.ParsedPolicies> commitPoliciesCache = new java.util.concurrent.ConcurrentHashMap<>();

    private Object schemaLock(String appId) {
        return schemaLocks.computeIfAbsent(appId, k -> new Object());
    }

    private <T> T withPublishLock(String appId, String opLabel, java.util.function.Supplier<T> action) {
        if (publishLocks != null) {
            return publishLocks.withLock(appId, opLabel, action);
        }
        return action.get();
    }

    private void firePublishLifecycleHook(String phase) {
        if (publishLocks != null) {
            publishLocks.fireLifecycleHook(phase);
        }
    }

    public void invalidateMetaCache(String appId) {
        if (appId == null) return;
        String prefix = appId + "\0";
        tableMetaCache.keySet().removeIf(k -> k.startsWith(prefix));
        tablesListCache.keySet().removeIf(k -> k.startsWith(prefix));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public CloudService(JdbcClient jdbc, ObjectStore store, AppRepository apps, VersionRepository versions, GitService git,
                        @org.springframework.beans.factory.annotation.Value("${zhiye.cloud.secret:}") String configuredSecret,
                        org.springframework.core.env.Environment env) {
        this.jdbc = jdbc;
        this.store = store;
        this.apps = apps;
        this.versions = versions;
        this.git = git;
        this.secretKey = resolveSecret(configuredSecret, env);
    }

    public CloudService(JdbcClient jdbc, ObjectStore store, AppRepository apps, VersionRepository versions, GitService git) {
        this(jdbc, store, apps, versions, git, "", null);
    }

    /** ZHIYE_CLOUD_SECRET 统一校验：prod/k8s 下禁止为空、使用已知开发密钥或长度不足 24 字符，其他环境回落开发密钥并告警 */
    private static String resolveSecret(String configuredSecret, org.springframework.core.env.Environment env) {
        String raw = configuredSecret;
        if ((raw == null || raw.isBlank()) && env != null) {
            String prop = env.getProperty("ZHIYE_CLOUD_SECRET");
            if (prop != null && !prop.isBlank()) raw = prop;
        } else if ((raw == null || raw.isBlank()) && env == null) {
            String envSecret = System.getenv("ZHIYE_CLOUD_SECRET");
            if (envSecret != null && !envSecret.isBlank()) raw = envSecret;
        }
        String trimmed = raw == null ? "" : raw.trim();
        boolean isDefault = trimmed.isEmpty() || WEAK_DEV_SECRETS.contains(trimmed.toLowerCase(Locale.ROOT));
        boolean tooShort = trimmed.length() < MIN_PROD_SECRET_LENGTH;
        if (isProdOrK8s(env) && (isDefault || tooShort)) {
            throw new IllegalStateException("生产环境必须设置强度足够的 ZHIYE_CLOUD_SECRET（云服务应用令牌的签名密钥），禁止为空、使用默认开发密钥或长度不足 "
                    + MIN_PROD_SECRET_LENGTH + " 字符");
        }
        if (trimmed.isEmpty()) {
            log.warn("ZHIYE_CLOUD_SECRET 未设置，使用内置开发密钥；生产环境必须配置");
            return DEV_SECRET;
        }
        if (isDefault) {
            log.warn("CloudService 正在使用默认开发密钥 zhiye.cloud.secret；生产环境请务必通过环境变量 ZHIYE_CLOUD_SECRET 配置独立强密钥");
        }
        return raw;
    }

    private static boolean isProdOrK8s(org.springframework.core.env.Environment env) {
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

    public record Cloud(String appId, String status, String schema, String storagePrefix, Instant0 enabledAt, boolean published) {
        public Cloud(String appId, String status, String schema, String storagePrefix, Instant0 enabledAt) {
            this(appId, status, schema, storagePrefix, enabledAt, false);
        }

        public Cloud asPublished() {
            return published ? this : new Cloud(appId, status, schema, storagePrefix, enabledAt, true);
        }

        public Cloud asDraft() {
            return !published ? this : new Cloud(appId, status, schema, storagePrefix, enabledAt, false);
        }
    }
    /** 时间用 String 避免引入类型 */
    public record Instant0(String at) {}

    /** 发布/回退时同步线上云表元数据返回的结构快照 */
    public record PublishedSchemaSnapshot(Map<String, Map<String, String>> schemas, Map<String, JsonNode> policies) {
        public static final PublishedSchemaSnapshot EMPTY = new PublishedSchemaSnapshot(Map.of(), Map.of());
    }

    // ---------- 控制面 ----------

    public Map<String, Object> status(String ws, String appId) {
        require(ws, appId);
        var c = find(appId).orElse(null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", c != null && "on".equals(c.status));
        out.put("status", c == null ? "off" : c.status);
        out.put("schema", c == null ? null : c.schema);
        out.put("tables", c == null ? List.of() : tables(appId));
        out.put("storagePrefix", c == null ? null : c.storagePrefix);
        return out;
    }

    public List<Map<String, Object>> tables(String appId) {
        return tables(appId, false);
    }

    /** 线上态缓存隔离维度：带上 published_version_id + published_cloud_state + updated_at，确保 api 与 site 多进程发布/回退零延迟生效 */
    private String publishedCacheScope(String appId) {
        return jdbc.sql("""
                select coalesce(published_version_id, '') || ':' || coalesce(published_cloud_state, '') || ':' || coalesce(extract(epoch from updated_at)::text, '')
                from app where id = ?
                """).param(appId).query(String.class).optional().orElse("");
    }

    /** 按运行态读取表清单：published=false 读草稿/预览表定义，published=true 严格按已发布快照读（区分「已初始化但表清单为空」与「尚未初始化」） */
    public List<Map<String, Object>> tables(String appId, boolean published) {
        if (published && !isOn(appId)) return List.of();
        AppRow app = apps.findById(appId).orElse(null);
        String verId = app == null ? "" : (published ? app.publishedVersionId() : app.currentVersionId());
        if (published) ensurePublishedSchemaState(appId);
        String scope = published ? publishedCacheScope(appId) : (verId == null ? "" : verId);
        String cacheKey = appId + "\0" + (published ? "pub" : "draft") + "\0" + scope;
        MetaCacheEntry<List<Map<String, Object>>> cached = tablesListCache.get(cacheKey);
        if (cached != null && cached.fresh()) return cached.value();
        Map<String, String> desc = descriptionsForCurrent(appId, verId);
        List<Map<String, Object>> list;
        if (published) {
            boolean initialized = isPublishedSchemaInitialized(appId);
            if (initialized || hasPublishedTableSnapshot(appId)) {
                list = jdbc.sql("""
                        select name, published_columns, published_policy
                        from app_cloud_table
                        where app_id = ? and published_columns is not null
                        order by name
                        """).params(appId).query((rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<String, Object>();
                    m.put("name", rs.getString(1));
                    if (desc.containsKey(rs.getString(1))) m.put("description", desc.get(rs.getString(1)));
                    m.put("columns", Json.read(rs.getString(2)));
                    m.put("policy", Json.read(rs.getString(3)));
                    return Collections.unmodifiableMap(m);
                }).list();
            } else {
                // 仅当应用尚未发布（published_version_id == null）且未初始化时才兜底草稿
                list = jdbc.sql("select name, columns, policy from app_cloud_table where app_id = ? order by name")
                        .params(appId).query((rs, i) -> {
                            Map<String, Object> m = new LinkedHashMap<String, Object>();
                            m.put("name", rs.getString(1));
                            if (desc.containsKey(rs.getString(1))) m.put("description", desc.get(rs.getString(1)));
                            m.put("columns", Json.read(rs.getString(2)));
                            m.put("policy", Json.read(rs.getString(3)));
                            return Collections.unmodifiableMap(m);
                        }).list();
            }
        } else {
            list = jdbc.sql("select name, columns, policy from app_cloud_table where app_id = ? and not draft_hidden order by name")
                    .params(appId).query((rs, i) -> {
                        Map<String, Object> m = new LinkedHashMap<String, Object>();
                        m.put("name", rs.getString(1));
                        if (desc.containsKey(rs.getString(1))) m.put("description", desc.get(rs.getString(1)));
                        m.put("columns", Json.read(rs.getString(2)));
                        m.put("policy", Json.read(rs.getString(3)));
                        return Collections.unmodifiableMap(m);
                    }).list();
        }
        List<Map<String, Object>> result = Collections.unmodifiableList(list);
        if (!published || isPublishedSchemaInitialized(appId)) {
            if (tablesListCache.size() > MAX_META_CACHE_ENTRIES) tablesListCache.clear();
            tablesListCache.put(cacheKey, new MetaCacheEntry<>(result, System.currentTimeMillis() + META_CACHE_TTL_MS));
        }
        return result;
    }

    public boolean hasPublishedTableSnapshot(String appId) {
        Boolean exists = jdbc.sql("select exists(select 1 from app_cloud_table where app_id = ? and published_columns is not null)")
                .param(appId).query(Boolean.class).single();
        return Boolean.TRUE.equals(exists);
    }

    /** 查询应用是否已完成线上云表快照初始化（initialized 或 reconciled_from_git；即使表清单为空也视为已初始化，绝不回读草稿） */
    public boolean isPublishedSchemaInitialized(String appId) {
        String state = jdbc.sql("select published_cloud_state from app where id = ?")
                .param(appId).query(String.class).optional().orElse("uninitialized");
        return "initialized".equals(state) || "reconciled_from_git".equals(state);
    }

    /** 若应用已有 published_version_id 但 published_cloud_state 仍为 uninitialized，则立即执行老应用对齐（绝不盲拷草稿） */
    public boolean ensurePublishedSchemaState(String appId) {
        if (isPublishedSchemaInitialized(appId)) return true;
        AppRow app = apps.findById(appId).orElse(null);
        if (app == null || app.publishedVersionId() == null || app.publishedVersionId().isBlank()) return false;
        reconcileLegacyPublishedApp(appId);
        return isPublishedSchemaInitialized(appId);
    }

    /** 线上已发布版本是否真正包含可用云表（用于发布站点注入与运行时隔离） */
    public boolean hasPublishedCloudTables(String appId) {
        if (!isOn(appId)) return false;
        return !tables(appId, true).isEmpty();
    }

    private Map<String, String> descriptionsForCurrent(String appId, String versionId) {
        if (versionId == null || versionId.isBlank()) return Map.of();
        var v = versions.find(versionId).orElse(null);
        if (v == null || v.gitCommit() == null) return Map.of();
        String key = appId + ":" + v.gitCommit();
        Map<String, String> cached = commitDescCache.get(key);
        if (cached != null) return cached;
        Map<String, String> parsed = Collections.unmodifiableMap(descriptions(readFromCommit(appId, v.gitCommit(), "cloud/schema.sql")));
        if (commitDescCache.size() > MAX_META_CACHE_ENTRIES) commitDescCache.clear();
        commitDescCache.put(key, parsed);
        return parsed;
    }

    /** 读取指定版本（默认当前版本）cloud/policies.json 中的 menus / roles / functions 声明（按 commit 不可变缓存） */
    public CloudPolicy.ParsedPolicies readPoliciesMeta(String appId) {
        String verId = apps.findById(appId).map(AppRow::currentVersionId).orElse(null);
        return readPoliciesMeta(appId, verId);
    }

    public CloudPolicy.ParsedPolicies readPoliciesMeta(String appId, String versionId) {
        if (appId == null || versionId == null || versionId.isBlank()) return CloudPolicy.ParsedPolicies.EMPTY;
        var v = versions.find(versionId).orElse(null);
        if (v == null || v.gitCommit() == null) return CloudPolicy.ParsedPolicies.EMPTY;
        String key = appId + ":" + v.gitCommit();
        CloudPolicy.ParsedPolicies cached = commitPoliciesCache.get(key);
        if (cached != null) return cached;
        String raw = readFromCommit(appId, v.gitCommit(), "cloud/policies.json");
        CloudPolicy.ParsedPolicies parsed = CloudPolicy.parseMetadata(raw);
        if (commitPoliciesCache.size() > MAX_META_CACHE_ENTRIES) commitPoliciesCache.clear();
        commitPoliciesCache.put(key, parsed);
        return parsed;
    }

    /** 启用：建 schema、按 cloud/schema.sql 建表，返回一次性的应用令牌（统一先获取 AppPublishLock 再获取 schemaLock，防止与发布/审批/回退竞态） */
    public Map<String, Object> enable(String ws, String appId) {
        require(ws, appId);
        return withPublishLock(appId, "启用云服务", () -> {
            firePublishLifecycleHook("cloud_enable:after_lock");
            synchronized (schemaLock(appId)) {
                return enableLocked(ws, appId);
            }
        });
    }

    private Map<String, Object> enableLocked(String ws, String appId) {
        AppRow app = require(ws, appId);
        if (app.isService()) {
            throw ApiException.validation("单体后端应用请前往工作台「服务托管」开启独立 PostgreSQL Schema 或 /data 持久化卷，无需启用静态云服务");
        }
        // 即使已启用也重新应用 cloud/schema.sql：agent 新增表/列后，用户重新启用一次即可生效
        String schema = "app_" + appId.replaceAll("[^a-zA-Z0-9]", "_");
        String prefix = "cloud/" + appId + "/";
        String token = mint(appId, 24 * 3600);

        long t0 = System.currentTimeMillis();
        List<String> ddlLog = new ArrayList<>();
        try {
            String createSchemaSql = "create schema if not exists \"" + schema + "\"";
            jdbc.sql(createSchemaSql).update();
            ddlLog.add(createSchemaSql + ";");
            Schema sc = readSchema(appId);
            for (TableDef t : sc.tables()) createTable(appId, schema, t, sc.policies().get(t.name()), ddlLog);
            dropPlaceholder(appId, schema, sc, ddlLog);
            List<TableDef> defs = sc.tables();

        jdbc.sql("""
                insert into app_cloud (app_id, status, schema_name, storage_prefix, token_hash, enabled_at)
                values (?, 'on', ?, ?, ?, now())
                on conflict (app_id) do update set status='on', schema_name=excluded.schema_name,
                    storage_prefix=excluded.storage_prefix, token_hash=excluded.token_hash, enabled_at=now(), updated_at=now()
                """).params(appId, schema, prefix, "").update();
            log.info("云服务启用：app={} schema={} tables={}", appId, schema, defs.size());
            invalidateMetaCache(appId);
            recordSchemaEvent("CLOUD_ENABLE", ws, appId, schema, defs, ddlLog, t0, null);
            Map<String, Object> out = status(ws, appId);
            out.put("token", token); // 明文只在启用时返回一次；之后通过 /token 取（同工作空间）
            return out;
        } catch (Exception e) {
            recordSchemaEvent("CLOUD_ENABLE_FAILED", ws, appId, schema, List.of(), ddlLog, t0, e);
            throw e;
        }
    }

    /** 任务成功后：已启用云服务的应用按新版本的 cloud/schema.sql 事务性补建表/列（PG 支持事务 DDL，任一表失败全部回滚）；未启用返回 -1 */
    public int applySchema(String appId) {
        synchronized (schemaLock(appId)) {
            return applySchemaLocked(appId);
        }
    }

    private int applySchemaLocked(String appId) {
        Cloud c = find(appId).orElse(null);
        if (c == null || !"on".equals(c.status)) return -1;
        long t0 = System.currentTimeMillis();
        List<String> ddlLog = new ArrayList<>();
        try {
            Schema sc = readSchema(appId);
            Runnable applyAll = () -> {
                for (TableDef t : sc.tables()) createTable(appId, c.schema, t, sc.policies().get(t.name()), ddlLog);
                dropPlaceholder(appId, c.schema, sc, ddlLog);
            };
            if (txTemplate != null) {
                txTemplate.executeWithoutResult(status -> applyAll.run());
            } else {
                applyAll.run();
            }
            invalidateMetaCache(appId);
            recordSchemaEvent("APPLY_SCHEMA", null, appId, c.schema, sc.tables(), ddlLog, t0, null);
            return sc.tables().size();
        } catch (Exception e) {
            recordSchemaEvent("APPLY_SCHEMA_FAILED", null, appId, c.schema, List.of(), ddlLog, t0, e);
            throw e;
        }
    }

    private void recordSchemaEvent(String action, String wsHint, String appId, String schema, List<TableDef> defs,
                                   List<String> ddlLog, long startMs, Exception err) {
        if (platformLogs == null) return;
        int ms = (int) Math.max(0L, System.currentTimeMillis() - startMs);
        String wsId = wsHint != null ? wsHint : apps.findById(appId).map(AppRow::workspaceId).orElse(null);
        if (err == null) {
            List<String> tableNames = defs.stream().map(TableDef::name).toList();
            String summary = ("CLOUD_ENABLE".equals(action) ? "启用云服务并同步 Schema " : "更新云数据库 Schema ")
                    + schema + "（" + defs.size() + " 张表：" + String.join(", ", tableNames) + "）";
            platformLogs.record("cloud_schema", "INFO", action, wsId, null, appId, null, true, null, ms,
                    summary, String.join("\n", ddlLog), Map.of("schema", schema, "tables", tableNames));
        } else {
            String detail = (ddlLog.isEmpty() ? "" : "已执行 DDL:\n" + String.join("\n", ddlLog) + "\n\n")
                    + "异常堆栈:\n" + com.tcl.csot.zhiye.service.ops.PlatformLogService.stackTrace(err);
            platformLogs.error("cloud_schema", action, wsId, null, appId, null, null, ms,
                    "Schema " + schema + " 操作失败：" + err.getMessage(), detail, Map.of("schema", schema));
        }
    }

    /**
     * 先启用、后有 schema.sql 时，启用那会儿建的默认 notes 表会留在控制台里和真正的表并列。
     * 有了正式的表结构、里面没声明 notes、notes 还是默认的两列且没有数据，就把它去掉；有数据一律保留。
     * 安全隔离边界：若线上已发布版本仍在使用 notes（published_columns 非空或尚未初始化线上快照），
     * 绝不在草稿同步时 DROP 物理 notes 表或删除 app_cloud_table 记录，而是仅标记 draft_hidden=true，
     * 保证线上旧版继续正常读写 notes，同时草稿表清单不被占位表干扰。
     */
    private void dropPlaceholder(String appId, String schema, Schema sc, List<String> ddlLog) {
        if (sc.placeholder() || sc.tables().stream().anyMatch(t -> t.name().equals("notes"))) return;
        var rowOpt = jdbc.sql("select columns, published_columns, draft_hidden from app_cloud_table where app_id = ? and name = 'notes'")
                .param(appId)
                .query((rs, i) -> new Object[]{rs.getString(1), rs.getString(2), rs.getBoolean(3)})
                .optional();
        if (rowOpt.isEmpty()) return;
        String cols = (String) rowOpt.get()[0];
        String pubCols = (String) rowOpt.get()[1];
        boolean alreadyHidden = Boolean.TRUE.equals(rowOpt.get()[2]);
        if (cols == null) return;
        var userCols = new java.util.TreeSet<String>();
        Json.read(cols).fieldNames().forEachRemaining(userCols::add);
        userCols.removeAll(SYSTEM_COLUMNS);
        if (!userCols.equals(new java.util.TreeSet<>(List.of("content", "title")))) return;
        AppRow liveApp = apps.findById(appId).orElse(null);
        boolean livePublishesNotes = liveApp != null
                && liveApp.publishedVersionId() != null
                && !liveApp.publishedVersionId().isBlank()
                && (pubCols != null || !isPublishedSchemaInitialized(appId));
        if (livePublishesNotes) {
            if (!alreadyHidden) {
                jdbc.sql("update app_cloud_table set draft_hidden = true where app_id = ? and name = 'notes'")
                        .param(appId).update();
                invalidateMetaCache(appId);
                log.info("保留线上仍在使用的默认 notes 表，仅在草稿态隐藏：app={}", appId);
            }
            return;
        }
        String q = "\"" + schema + "\".\"notes\"";
        Long rows = jdbc.sql("select count(*) from " + q).query(Long.class).single();
        if (rows > 0) return;
        String dropSql = "drop table " + q;
        jdbc.sql(dropSql).update();
        ddlLog.add(dropSql + ";");
        jdbc.sql("delete from app_cloud_table where app_id = ? and name = 'notes'").param(appId).update();
        invalidateMetaCache(appId);
        log.info("去掉默认的空 notes 表：app={}", appId);
    }

    /** 校验 cloud/schema.sql 能不能被平台接受；返回错误说明，没问题返回 null */
    public static String checkSchema(String sql) {
        return checkSchema(sql, null);
    }

    /** 同时校验 cloud/policies.json（可以没有） */
    public static String checkSchema(String sql, String policiesJson) {
        try {
            List<TableDef> defs = parse(sql);
            if (defs.isEmpty()) return "cloud/schema.sql 里没有可用的 create table 语句";
            CloudPolicy.parse(policiesJson, columnsByTable(defs));
            return null;
        } catch (ApiException e) {
            return e.getMessage();
        }
    }

    private static Map<String, LinkedHashMap<String, String>> columnsByTable(List<TableDef> defs) {
        Map<String, LinkedHashMap<String, String>> m = new LinkedHashMap<>();
        for (TableDef d : defs) m.put(d.name(), d.columns());
        return m;
    }

    /** 控制台：应用主人取已启用的云服务 */
    public Cloud forOwner(String ws, String appId) {
        require(ws, appId);
        return requireOn(find(appId).orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "CLOUD_DISABLED", "这个应用的云服务没有启用")));
    }

    /** 控制台概览：每张表的行数（遵循 Cloud 的草稿/线上视图） */
    public Map<String, Long> rowCounts(Cloud c) {
        Map<String, Long> out = new LinkedHashMap<>();
        for (var t : tables(c.appId(), c.published())) {
            String name = (String) t.get("name");
            try {
                Long cnt = runCloudQueryWithStatementTimeout(() ->
                        jdbc.sql("select count(*) from " + qt(c, name)).query(Long.class).single());
                out.put(name, cnt == null ? 0L : cnt);
            } catch (org.springframework.dao.DataAccessException e) {
                out.put(name, 0L);
            }
        }
        return out;
    }

    /** 检查应用专属 PostgreSQL schema 下当前真实存在的物理表及列类型（供审批漂移/可用性校验使用） */
    public Map<String, Map<String, String>> inspectPhysicalTables(String appId) {
        Cloud c = find(appId).orElse(null);
        if (c == null || c.schema() == null || c.schema().isBlank()) return Map.of();
        Map<String, Map<String, String>> out = new LinkedHashMap<>();
        jdbc.sql("""
                select t.table_name, col.column_name, col.data_type, col.udt_name
                from information_schema.tables t
                left join information_schema.columns col
                  on col.table_schema = t.table_schema and col.table_name = t.table_name
                where t.table_schema = ? and t.table_type = 'BASE TABLE'
                order by t.table_name, col.ordinal_position
                """).param(c.schema()).query(rs -> {
            String tbl = rs.getString(1);
            Map<String, String> cols = out.computeIfAbsent(tbl, k -> new LinkedHashMap<>());
            String colName = rs.getString(2);
            if (colName != null) {
                cols.put(colName, normalizePgColumnType(rs.getString(3), rs.getString(4)));
            }
        });
        return out;
    }

    /** 查询 app_cloud_table 中当前已登记的全部表名（含仅线上保留的 notes） */
    public Set<String> registeredTableNames(String appId) {
        return new LinkedHashSet<>(jdbc.sql("select name from app_cloud_table where app_id = ? order by name")
                .param(appId).query(String.class).list());
    }

    private static String normalizePgColumnType(String dataType, String udtName) {
        String dt = dataType == null ? "" : dataType.toLowerCase(Locale.ROOT);
        String udt = udtName == null ? "" : udtName.toLowerCase(Locale.ROOT);
        if ("jsonb".equals(dt) || "jsonb".equals(udt) || "json".equals(dt) || "json".equals(udt)) return "jsonb";
        if ("bigint".equals(dt) || "int8".equals(udt)) return "bigint";
        if ("integer".equals(dt) || "int4".equals(udt) || "smallint".equals(dt) || "int2".equals(udt)) return "int";
        if ("boolean".equals(dt) || "bool".equals(udt)) return "boolean";
        if ("numeric".equals(dt) || "decimal".equals(dt)) return "numeric";
        if ("real".equals(dt) || "float4".equals(udt)) return "real";
        if ("double precision".equals(dt) || "float8".equals(udt)) return "double precision";
        if ("date".equals(dt)) return "date";
        if (dt.contains("with time zone") || "timestamptz".equals(udt)) return "timestamptz";
        if (dt.contains("timestamp")) return "timestamp";
        return "text";
    }

    /**
     * 将物理 PostgreSQL 列类型或 cloud/schema.sql 声明类型归一化为标准兼容类型：
     * - character varying / varchar / char / uuid / text → text
     * - integer / int4 / int / smallint / int2 / serial → int
     * - bigint / int8 / bigserial → bigint
     * - double precision / real / float / float4 / float8 → real
     * - numeric / decimal → numeric
     * - boolean / bool → boolean
     * - date → date
     * - timestamp without time zone / timestamp → timestamp
     * - timestamp with time zone / timestamptz → timestamptz
     * - jsonb / json → jsonb
     */
    public static String canonicalColumnType(String raw) {
        if (raw == null || raw.isBlank()) return "text";
        String s = raw.trim().toLowerCase(Locale.ROOT).replaceAll("\\([^)]*\\)", "").replaceAll("\\s+", " ");
        if (s.startsWith("timestamp with time zone") || "timestamptz".equals(s)) return "timestamptz";
        if (s.startsWith("timestamp without time zone") || "timestamp".equals(s)) return "timestamp";
        if (s.startsWith("character varying") || s.startsWith("varchar")
                || s.startsWith("character") || s.startsWith("char")
                || "text".equals(s) || "uuid".equals(s)) return "text";
        if (s.startsWith("double precision") || "real".equals(s) || "float".equals(s)
                || "float4".equals(s) || "float8".equals(s)) return "real";
        if ("integer".equals(s) || "int4".equals(s) || "int".equals(s)
                || "smallint".equals(s) || "int2".equals(s) || "serial".equals(s)) return "int";
        if ("bigint".equals(s) || "int8".equals(s) || "bigserial".equals(s)) return "bigint";
        if ("numeric".equals(s) || "decimal".equals(s)) return "numeric";
        if ("boolean".equals(s) || "bool".equals(s)) return "boolean";
        if ("date".equals(s)) return "date";
        if ("jsonb".equals(s) || "json".equals(s)) return "jsonb";
        return s;
    }

    /**
     * 校验目标版本（versionId 为空时取当前版本）的 cloud/schema.sql 声明列类型与现有物理 PostgreSQL 表列类型是否兼容。
     * 对每张已物理存在的表，逐列比对归一化后的物理类型与声明类型；不兼容项返回 { table, column, physicalType, declaredType, reason }。
     */
    public List<Map<String, Object>> checkSchemaTypeCompatibility(String appId, String versionId) {
        if (appId == null || appId.isBlank() || !isOn(appId)) return List.of();
        Schema sc = (versionId == null || versionId.isBlank())
                ? readSchema(appId)
                : readSchemaForVersion(appId, versionId);
        if (sc == null || sc.tables().isEmpty()) return List.of();
        Map<String, Map<String, String>> physicalTables = inspectPhysicalTables(appId);
        if (physicalTables.isEmpty()) return List.of();
        List<Map<String, Object>> incompatibilities = new ArrayList<>();
        for (TableDef t : sc.tables()) {
            Map<String, String> physCols = physicalTables.get(t.name());
            if (physCols == null || physCols.isEmpty()) continue;
            for (var colEntry : t.columns().entrySet()) {
                String colName = colEntry.getKey();
                String rawPhys = physCols.get(colName);
                if (rawPhys == null) continue;
                String physType = canonicalColumnType(rawPhys);
                String declType = canonicalColumnType(colEntry.getValue());
                if (!Objects.equals(physType, declType)) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("table", t.name());
                    item.put("column", colName);
                    item.put("physicalType", physType);
                    item.put("declaredType", declType);
                    item.put("reason", t.name() + "." + colName + " (物理类型 " + physType + " ≠ 声明类型 " + declType + ")");
                    incompatibilities.add(item);
                }
            }
        }
        return incompatibilities;
    }

    public static ApiException schemaTypeIncompatibleException(Integer versionNumber, List<Map<String, Object>> incompatibilities) {
        List<String> parts = new ArrayList<>();
        if (incompatibilities != null) {
            for (Map<String, Object> it : incompatibilities) {
                Object r = it.get("reason");
                if (r != null && !String.valueOf(r).isBlank()) {
                    parts.add(String.valueOf(r));
                } else {
                    parts.add(it.get("table") + "." + it.get("column")
                            + " (物理类型 " + it.get("physicalType") + " ≠ 声明类型 " + it.get("declaredType") + ")");
                }
            }
        }
        String verTag = versionNumber == null ? "目标版本" : ("目标版本 V" + versionNumber);
        String detail = parts.isEmpty() ? "存在物理表列类型与声明类型不一致" : String.join("、", parts);
        return new ApiException(HttpStatus.CONFLICT, "SCHEMA_TYPE_INCOMPATIBLE",
                verTag + " 的 cloud/schema.sql 与现有物理数据表存在不兼容的字段类型：" + detail
                        + "。请先修正 cloud/schema.sql 中的字段类型，或迁移物理表列类型使其兼容后再重新审批发布。");
    }

    /** 控制台导出：UTF-8 带 BOM 的 CSV（Excel 直接打开不乱码），最多 10 万行 */
    public byte[] exportCsv(Cloud c, String table) {
        var t = table(c.appId(), table);
        List<String> cols = new ArrayList<>(columns(t));
        int exportTimeoutMs = Math.max(this.queryStatementTimeoutMs, 30_000);
        List<Map<String, Object>> rows = runCloudQueryWithStatementTimeout(exportTimeoutMs, () ->
                jdbc.sql("select * from " + qt(c, table) + " order by id limit 100000")
                        .query((rs, i) -> rowToMap(rs)).list());
        StringBuilder sb = new StringBuilder("\uFEFF");
        sb.append(String.join(",", cols.stream().map(CloudService::csv).toList())).append("\r\n");
        rows.forEach(r -> {
            List<String> cells = new ArrayList<>();
            for (String col : cols) {
                Object v = r.get(col);
                cells.add(csv(v == null ? "" : v instanceof JsonNode n ? (n.isTextual() ? n.asText() : n.toString()) : String.valueOf(v)));
            }
            sb.append(String.join(",", cells)).append("\r\n");
        });
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String csv(String s) {
        // 以 = + - @ 开头的单元格在 Excel 里会被当成公式，前面加 ' 防注入
        if (!s.isEmpty() && "=+-@".indexOf(s.charAt(0)) >= 0 && !s.matches("-?\\d+(\\.\\d+)?")) s = "'" + s;
        return s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r") ? "\"" + s.replace("\"", "\"\"") + "\"" : s;
    }

    public boolean isOn(String appId) {
        return find(appId).map(c -> "on".equals(c.status)).orElse(false);
    }

    public void disable(String ws, String appId) {
        require(ws, appId);
        withPublishLock(appId, "关闭云服务", () -> {
            firePublishLifecycleHook("cloud_disable:after_lock");
            synchronized (schemaLock(appId)) {
                disableLocked(ws, appId);
                return null;
            }
        });
    }

    private void disableLocked(String ws, String appId) {
        require(ws, appId);
        jdbc.sql("update app_cloud set status = 'off', updated_at = now() where app_id = ?").params(appId).update();
        invalidateMetaCache(appId);
        if (platformLogs != null) {
            platformLogs.info("cloud_schema", "CLOUD_DISABLE", ws, null, appId, null,
                    "关闭应用云服务（保留既有 Schema 与表数据）", null, Map.of());
        }
    }

    /** 工作空间内的令牌：预览页注入用 */
    public String token(String ws, String appId) {
        require(ws, appId);
        throw new ApiException(HttpStatus.NOT_FOUND, "TOKEN_NOT_AVAILABLE",
                "应用令牌只在启用时返回一次；预览页会自动带上，不需要手动复制");
    }

    private AppRow require(String ws, String appId) {
        return apps.findById(appId).filter(a -> a.workspaceId().equals(ws) && a.deletedAt() == null)
                .orElseThrow(() -> ApiException.notFound("应用"));
    }

    /** 是否已启用云服务（问答工具用，不校验工作空间——调用方已按会话归属校验过） */
    public boolean enabled(String appId) {
        return find(appId).map(c -> "on".equals(c.status)).orElse(false);
    }

    /**
     * 工作台问答的只读数据面（按创作者/admin 身份读）：
     * table 为空 → 每张表的名字、说明、字段、行数；指定表 → 最新 limit 行（≤50）。
     */
    public String askData(String appId, String table, int limit) {
        Cloud c = find(appId).orElse(null);
        if (c == null || !"on".equals(c.status)) return "这个应用没有启用云服务";
        if (table == null || table.isBlank()) {
            Map<String, Long> counts = rowCounts(c);
            StringBuilder sb = new StringBuilder("共 ").append(counts.size()).append(" 张表：\n");
            for (var t : tables(appId)) {
                sb.append("- ").append(t.get("name"));
                if (t.get("description") != null) sb.append("（").append(t.get("description")).append("）");
                sb.append("：").append(counts.getOrDefault(String.valueOf(t.get("name")), 0L)).append(" 行；字段 ")
                        .append(t.get("columns")).append('\n');
            }
            return sb.toString();
        }
        try {
            var res = list(c, table, Map.of("limit", String.valueOf(Math.max(1, Math.min(limit, 50)))),
                    CloudPolicy.Who.console(appId));
            String rows = Json.write(res.get("rows"));
            if (rows.length() > 8000) rows = rows.substring(0, 8000) + "…（已截断）";
            return "表 " + table + "：共 " + res.get("total") + " 行，返回最新 " + Math.min(limit, 50) + " 行：\n" + rows;
        } catch (ApiException e) {
            return e.getMessage();
        }
    }

    private Optional<Cloud> find(String appId) {
        return jdbc.sql("select app_id, status, schema_name, storage_prefix, enabled_at from app_cloud where app_id = ?")
                .params(appId).query((rs, i) -> new Cloud(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        new Instant0(String.valueOf(rs.getTimestamp(5))))).optional();
    }

    // ---------- schema.sql ----------

    public record TableDef(String name, LinkedHashMap<String, String> columns) {}

    /** placeholder：版本里还没有 cloud/schema.sql，用的是默认的 notes 表 */
    public record Schema(List<TableDef> tables, Map<String, com.fasterxml.jackson.databind.node.ObjectNode> policies, boolean placeholder) {}

    /** 读当前版本的 cloud/schema.sql 和 cloud/policies.json；没有 schema 就只建一张通用的 notes 表，方便先试 */
    Schema readSchema(String appId) {
        String verId = apps.findById(appId).map(AppRow::currentVersionId).orElse(null);
        return readSchemaForVersion(appId, verId);
    }

    /** 读指定版本的 cloud/schema.sql 和 cloud/policies.json（用于发布、审批对比、线上回退，互不干扰草稿） */
    public Schema readSchemaForVersion(String appId, String versionId) {
        String sql = readVersionFile(appId, versionId, "cloud/schema.sql");
        if (sql.isBlank()) {
            LinkedHashMap<String, String> c = new LinkedHashMap<>();
            c.put("title", "text");
            c.put("content", "text");
            return new Schema(List.of(new TableDef("notes", c)), Map.of(), true);
        }
        List<TableDef> defs = parse(sql);
        return new Schema(defs, CloudPolicy.parse(readVersionFile(appId, versionId, "cloud/policies.json"), columnsByTable(defs)), false);
    }

    private String readVersionFile(String appId, String versionId, String path) {
        if (versionId == null || versionId.isBlank()) return "";
        var v = versions.find(versionId).orElse(null);
        if (v == null) return "";
        return readFromCommit(appId, v.gitCommit(), path);
    }

    private String readCurrent(String appId, String path) {
        var app = apps.findById(appId).orElseThrow();
        return readVersionFile(appId, app.currentVersionId(), path);
    }

    /** 读取某版本将生效的云表结构与策略快照（不修改数据库，供提审/发布对比与影响评估用） */
    public PublishedSchemaSnapshot inspectVersionSchemaSnapshot(String appId, String versionId) {
        if (!isOn(appId)) return PublishedSchemaSnapshot.EMPTY;
        Schema sc = readSchemaForVersion(appId, versionId);
        AppRow app = apps.findById(appId).orElse(null);
        boolean isCurrent = app != null && versionId != null && versionId.equals(app.currentVersionId());
        Map<String, JsonNode> draftPolicies = isCurrent ? readDraftTablePolicies(appId) : Map.of();
        Map<String, Map<String, String>> schemas = new LinkedHashMap<>();
        Map<String, JsonNode> policies = new LinkedHashMap<>();
        for (TableDef t : sc.tables()) {
            schemas.put(t.name(), new LinkedHashMap<>(t.columns()));
            com.fasterxml.jackson.databind.node.ObjectNode filePolicy = sc.policies().get(t.name());
            JsonNode old = draftPolicies.get(t.name());
            policies.put(t.name(), mergeTablePolicy(old, filePolicy));
        }
        return new PublishedSchemaSnapshot(schemas, policies);
    }

    /** 读取当前线上生效的云表结构与策略快照（严格区分「已初始化但表清单为空」和「未初始化」） */
    public PublishedSchemaSnapshot readPublishedSchemaSnapshot(String appId) {
        if (!isOn(appId)) return PublishedSchemaSnapshot.EMPTY;
        boolean initialized = ensurePublishedSchemaState(appId);
        Map<String, Map<String, String>> schemas = new LinkedHashMap<>();
        Map<String, JsonNode> policies = new LinkedHashMap<>();
        String sql = (initialized || hasPublishedTableSnapshot(appId))
                ? "select name, published_columns, published_policy from app_cloud_table where app_id = ? and published_columns is not null order by name"
                : "select name, columns, policy from app_cloud_table where app_id = ? order by name";
        jdbc.sql(sql).param(appId).query(rs -> {
            String name = rs.getString(1);
            JsonNode colsNode = Json.read(rs.getString(2));
            Map<String, String> cols = new LinkedHashMap<>();
            if (colsNode != null && colsNode.isObject()) {
                colsNode.fields().forEachRemaining(e -> cols.put(e.getKey(), e.getValue().asText()));
            }
            schemas.put(name, cols);
            policies.put(name, Json.read(rs.getString(3)));
        });
        return new PublishedSchemaSnapshot(schemas, policies);
    }

    public Map<String, JsonNode> readDraftTablePolicies(String appId) {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        jdbc.sql("select name, policy from app_cloud_table where app_id = ? and not draft_hidden order by name").param(appId).query(rs -> {
            out.put(rs.getString(1), Json.read(rs.getString(2)));
        });
        return out;
    }

    /** 显式标记线上云表快照为空（用于 V3 未启用云服务时发布，或回退到原无云表的历史版本，防止后续草稿建表泄漏到线上） */
    public void markPublishedSchemaEmpty(String appId) {
        synchronized (schemaLock(appId)) {
            jdbc.sql("update app_cloud_table set published_columns = null, published_policy = null where app_id = ?")
                    .param(appId).update();
            jdbc.sql("update app set published_cloud_state = 'initialized', published_reconcile_audit = null, updated_at = now() where id = ?")
                    .param(appId).update();
            invalidateMetaCache(appId);
        }
    }

    /**
     * 将指定版本的云表结构与策略提升为线上已发布快照（仅更新 published_columns / published_policy，绝不覆盖编辑区草稿）。
     * 物理 PG 表仅执行增量建表与增量加列（永远不删旧列、不丢数据）。
     */
    public PublishedSchemaSnapshot promotePublishedSchema(String appId, String versionId, Map<String, JsonNode> policyOverrides) {
        return promotePublishedSchema(appId, versionId, policyOverrides, false);
    }

    public PublishedSchemaSnapshot promotePublishedSchema(String appId, String versionId, Map<String, JsonNode> policyOverrides, boolean explicitEmpty) {
        synchronized (schemaLock(appId)) {
            Cloud c = find(appId).orElse(null);
            if (explicitEmpty || c == null || !"on".equals(c.status)) {
                markPublishedSchemaEmpty(appId);
                return PublishedSchemaSnapshot.EMPTY;
            }
            Schema sc = readSchemaForVersion(appId, versionId);
            if (sc.placeholder()) {
                // 目标版本本身没有 cloud/schema.sql：仅当该应用已真实存在 notes 占位表且并非回退到空快照时才保留 notes，否则按空云表发布
                boolean hasNotesTable = Boolean.TRUE.equals(
                        jdbc.sql("select exists(select 1 from app_cloud_table where app_id = ? and name = 'notes')")
                                .param(appId).query(Boolean.class).single());
                if (!hasNotesTable) {
                    markPublishedSchemaEmpty(appId);
                    return PublishedSchemaSnapshot.EMPTY;
                }
            }
            AppRow app = apps.findById(appId).orElse(null);
            boolean isCurrent = app != null && versionId != null && versionId.equals(app.currentVersionId());
            Map<String, JsonNode> draftPolicies = isCurrent ? readDraftTablePolicies(appId) : Map.of();

            Map<String, Map<String, String>> schemas = new LinkedHashMap<>();
            Map<String, JsonNode> policies = new LinkedHashMap<>();
            List<String> ddlLog = new ArrayList<>();
            Runnable promoteAll = () -> {
                for (TableDef t : sc.tables()) {
                    ensurePhysicalTable(c.schema(), t, ddlLog);
                }
                jdbc.sql("update app_cloud_table set published_columns = null, published_policy = null where app_id = ?")
                        .param(appId).update();
                for (TableDef t : sc.tables()) {
                    JsonNode effectivePolicy;
                    if (policyOverrides != null && policyOverrides.containsKey(t.name()) && policyOverrides.get(t.name()) != null) {
                        effectivePolicy = policyOverrides.get(t.name());
                    } else {
                        effectivePolicy = mergeTablePolicy(draftPolicies.get(t.name()), sc.policies().get(t.name()));
                    }
                    String colsJson = Json.write(t.columns());
                    String polJson = Json.write(effectivePolicy);
                    jdbc.sql("""
                            insert into app_cloud_table (app_id, name, columns, policy, published_columns, published_policy)
                            values (?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb)
                            on conflict (app_id, name) do update
                              set published_columns = excluded.published_columns,
                                  published_policy = excluded.published_policy
                            """).params(appId, t.name(), colsJson, polJson, colsJson, polJson).update();
                    schemas.put(t.name(), new LinkedHashMap<>(t.columns()));
                    policies.put(t.name(), effectivePolicy);
                }
                jdbc.sql("update app set published_cloud_state = 'initialized', published_reconcile_audit = null where id = ?")
                        .param(appId).update();
            };
            if (txTemplate != null) {
                txTemplate.executeWithoutResult(status -> promoteAll.run());
            } else {
                promoteAll.run();
            }
            invalidateMetaCache(appId);
            return new PublishedSchemaSnapshot(schemas, policies);
        }
    }

    /** 读取老应用迁移对齐产生的人工核对清单（无遗留差异返回 null） */
    public Map<String, Object> readPublishedReconcileAudit(String appId) {
        if (appId == null || appId.isBlank()) return null;
        ensurePublishedSchemaState(appId);
        String raw = jdbc.sql("select published_reconcile_audit::text from app where id = ?")
                .param(appId).query(String.class).optional().orElse(null);
        if (raw == null || raw.isBlank()) return null;
        try {
            return Json.read(raw, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return null;
        }
    }

    /** 批量对齐所有处于 uninitialized 状态的已发布老应用（供启动自检和迁移验收调用） */
    public List<Map<String, Object>> reconcileAllLegacyPublishedApps() {
        List<String> appIds = jdbc.sql("""
                select id from app
                where published_version_id is not null
                  and published_cloud_state = 'uninitialized'
                  and deleted_at is null
                order by updated_at desc
                """).query(String.class).list();
        List<Map<String, Object>> audits = new ArrayList<>();
        for (String id : appIds) {
            try {
                Map<String, Object> a = reconcileLegacyPublishedApp(id);
                if (a != null) audits.add(a);
            } catch (Exception e) {
                log.warn("老应用线上快照对齐失败 app={}: {}", id, e.getMessage());
            }
        }
        return audits;
    }

    /**
     * 对齐单个老应用的线上快照：
     * - 同版本（published_version_id == current_version_id）：直接确认初始化；
     * - 存在草稿分叉（如 V3 已上线、V4 草稿已改表或权限）：绝不让 V3 继承 V4 草稿差异！
     *   严格从 V3 的 git commit 还原 V3 的 cloud/schema.sql 与 cloud/policies.json 到 published_columns / published_policy，
     *   并把历史无法可靠还原的项（如无历史版本的 app_site_access、可能存在的控制台手动预设覆盖等）明确记入 published_reconcile_audit。
     */
    public Map<String, Object> reconcileLegacyPublishedApp(String appId) {
        if (publishLocks != null) {
            return publishLocks.withLockOrSkip(appId, "老应用线上快照对齐", () -> {
                AppRow preApp = apps.findById(appId).orElse(null);
                if (preApp == null || preApp.publishedVersionId() == null || preApp.publishedVersionId().isBlank()) return null;
                String preState = jdbc.sql("select published_cloud_state from app where id = ?")
                        .param(appId).query(String.class).optional().orElse("uninitialized");
                if ("uninitialized".equals(preState)) {
                    firePublishLifecycleHook("legacy_reconcile:after_lock");
                }
                synchronized (schemaLock(appId)) {
                    return reconcileLegacyPublishedAppLocked(appId);
                }
            }, () -> {
                log.debug("跳过老应用线上快照对齐（应用正在执行发布生命周期操作，待当前操作结束后按需重试）app={}", appId);
                return null;
            });
        }
        synchronized (schemaLock(appId)) {
            return reconcileLegacyPublishedAppLocked(appId);
        }
    }

    private Map<String, Object> reconcileLegacyPublishedAppLocked(String appId) {
        Map<String, Object> res = txTemplate != null
                ? txTemplate.execute(status -> reconcileLegacyPublishedAppInTx(appId))
                : reconcileLegacyPublishedAppInTx(appId);
        invalidateMetaCache(appId);
        return res;
    }

    private Map<String, Object> reconcileLegacyPublishedAppInTx(String appId) {
        {
            AppRow app = apps.findById(appId).orElse(null);
            if (app == null || app.publishedVersionId() == null || app.publishedVersionId().isBlank()) return null;
            String curState = jdbc.sql("select published_cloud_state from app where id = ?")
                    .param(appId).query(String.class).optional().orElse("uninitialized");
            if (!"uninitialized".equals(curState)) {
                String raw = jdbc.sql("select published_reconcile_audit::text from app where id = ?")
                        .param(appId).query(String.class).optional().orElse(null);
                if (raw == null || raw.isBlank()) return null;
                try {
                    return Json.read(raw, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
                } catch (Exception e) {
                    return null;
                }
            }

            boolean hasReleaseSnap = Boolean.TRUE.equals(jdbc.sql("""
                    select exists(select 1 from app_release_snapshot where app_id = ? and version_id = ?)
                    """).params(appId, app.publishedVersionId()).query(Boolean.class).single());
            if (hasReleaseSnap) {
                jdbc.sql("update app set published_cloud_state = 'initialized', published_reconcile_audit = null where id = ?")
                        .param(appId).update();
                invalidateMetaCache(appId);
                return null;
            }

            // 1. 线上与草稿同版本：无代码版本分叉，但仍需核查「同版本发布后在控制台改过访问名单/角色」的场景
            if (app.publishedVersionId().equals(app.currentVersionId())) {
                if (isOn(appId)) {
                    jdbc.sql("""
                            update app_cloud_table
                            set published_columns = coalesce(published_columns, columns),
                                published_policy = coalesce(published_policy, policy)
                            where app_id = ? and not draft_hidden
                            """).param(appId).update();
                }
                var pubVerOptSame = versions.find(app.publishedVersionId());
                Integer pubNumSame = pubVerOptSame.map(com.tcl.csot.zhiye.entity.VersionRow::number).orElse(null);
                String pubTagSame = pubNumSame == null ? "线上版本" : ("V" + pubNumSame);
                CloudPolicy.ParsedPolicies sameMeta = CloudPolicy.ParsedPolicies.EMPTY;
                String sameCommit = pubVerOptSame.map(com.tcl.csot.zhiye.entity.VersionRow::gitCommit).orElse(null);
                if (sameCommit != null && !sameCommit.isBlank()) {
                    try {
                        sameMeta = CloudPolicy.parseMetadata(readFromCommit(appId, sameCommit, "cloud/policies.json"));
                    } catch (Exception ignored) { }
                }
                List<Map<String, Object>> verifiedBasis = new ArrayList<>();
                List<Map<String, Object>> isolatedDraftDiffs = new ArrayList<>();
                List<Map<String, Object>> pendingDiffs = new ArrayList<>();
                List<Map<String, Object>> manualReviewItems = new ArrayList<>();
                Map<String, Object> effectivePublished = reconcileLegacySiteAccess(
                        appId, app.publishedVersionId(), pubTagSame, pubTagSame, true,
                        sameMeta, sameMeta, verifiedBasis, isolatedDraftDiffs, pendingDiffs, manualReviewItems);
                if (!manualReviewItems.isEmpty() || !pendingDiffs.isEmpty() || !isolatedDraftDiffs.isEmpty()) {
                    Map<String, Object> audit = new LinkedHashMap<>();
                    audit.put("appId", appId);
                    audit.put("reconciledAt", java.time.Instant.now().toString());
                    audit.put("publishedVersionId", app.publishedVersionId());
                    audit.put("publishedVersionNumber", pubNumSame);
                    audit.put("draftVersionId", app.currentVersionId());
                    audit.put("draftVersionNumber", pubNumSame);
                    audit.put("sameCodeVersionAccessChanged", true);
                    audit.put("reconstructedFromGit", true);
                    audit.put("effectivePublished", effectivePublished);
                    audit.put("verifiedBasis", verifiedBasis);
                    audit.put("isolatedDraftDiffs", isolatedDraftDiffs);
                    audit.put("pendingDiffs", pendingDiffs);
                    audit.put("manualReviewItems", manualReviewItems);
                    audit.put("requiresManualReview", !manualReviewItems.isEmpty());
                    jdbc.sql("update app set published_cloud_state = 'initialized', published_reconcile_audit = ?::jsonb, updated_at = now() where id = ?")
                            .params(Json.write(audit), appId).update();
                    invalidateMetaCache(appId);
                    log.warn("已完成同版本老应用访问配置核查 app={} ver={} verified={} pendingDiffs={} manualReview={}",
                            appId, pubTagSame, verifiedBasis.size(), pendingDiffs.size(), manualReviewItems.size());
                    return audit;
                }
                jdbc.sql("update app set published_cloud_state = 'initialized', published_reconcile_audit = null, updated_at = now() where id = ?")
                        .param(appId).update();
                invalidateMetaCache(appId);
                return null;
            }

            // 2. 老应用分叉（V3 已上线，V4 草稿已推进）：严格从已发布版本的 git commit 还原 V3 表结构与表策略，绝不继承 V4 草稿
            var pubVerOpt = versions.find(app.publishedVersionId());
            var curVerOpt = app.currentVersionId() == null ? Optional.<com.tcl.csot.zhiye.entity.VersionRow>empty()
                    : versions.find(app.currentVersionId());
            Integer pubNum = pubVerOpt.map(com.tcl.csot.zhiye.entity.VersionRow::number).orElse(null);
            Integer curNum = curVerOpt.map(com.tcl.csot.zhiye.entity.VersionRow::number).orElse(null);
            String pubTag = pubNum == null ? "线上旧版" : ("V" + pubNum);
            String curTag = curNum == null ? "当前草稿" : ("V" + curNum);

            Map<String, Map<String, JsonNode>> draftTables = new LinkedHashMap<>();
            jdbc.sql("select name, columns, policy from app_cloud_table where app_id = ? and not draft_hidden order by name")
                    .param(appId).query(rs -> {
                        Map<String, JsonNode> m = new LinkedHashMap<>();
                        m.put("columns", Json.read(rs.getString(2)));
                        m.put("policy", Json.read(rs.getString(3)));
                        draftTables.put(rs.getString(1), m);
                    });

            List<Map<String, Object>> verifiedBasis = new ArrayList<>();
            List<Map<String, Object>> isolatedDraftDiffs = new ArrayList<>();
            List<Map<String, Object>> pendingDiffs = new ArrayList<>();
            List<Map<String, Object>> manualReviewItems = new ArrayList<>();
            boolean reconstructedFromGit = false;
            CloudPolicy.ParsedPolicies v3Meta = CloudPolicy.ParsedPolicies.EMPTY;
            CloudPolicy.ParsedPolicies v4Meta = CloudPolicy.ParsedPolicies.EMPTY;

            String pubCommit = pubVerOpt.map(com.tcl.csot.zhiye.entity.VersionRow::gitCommit).orElse(null);
            String curCommit = curVerOpt.map(com.tcl.csot.zhiye.entity.VersionRow::gitCommit).orElse(null);
            if (curCommit != null && !curCommit.isBlank()) {
                try {
                    v4Meta = CloudPolicy.parseMetadata(readFromCommit(appId, curCommit, "cloud/policies.json"));
                } catch (Exception ignored) { }
            }

            if (pubCommit == null || pubCommit.isBlank()) {
                jdbc.sql("update app_cloud_table set published_columns = null, published_policy = null where app_id = ?")
                        .param(appId).update();
                manualReviewItems.add(reconcileItem("v3_git_commit_unavailable", "critical",
                        pubTag + " 历史代码提交缺失，无法还原云表配置",
                        "已阻止线上 " + pubTag + " 继承 " + curTag + " 草稿云表；请人工核对线上所需表结构与权限后重新发布。"));
            } else {
                try {
                    String v3Sql = readFromCommit(appId, pubCommit, "cloud/schema.sql");
                    String v3PoliciesRaw = readFromCommit(appId, pubCommit, "cloud/policies.json");
                    v3Meta = CloudPolicy.parseMetadata(v3PoliciesRaw);
                    reconstructedFromGit = true;

                    jdbc.sql("update app_cloud_table set published_columns = null, published_policy = null where app_id = ?")
                            .param(appId).update();

                    if (v3Sql == null || v3Sql.isBlank()) {
                        // V3 本身没有 cloud/schema.sql：线上表清单保持为空，绝不把 V4 草稿表暴露到线上
                        verifiedBasis.add(reconcileItem("v3_schema_empty_from_git", "verified",
                                pubTag + " 代码快照无 cloud/schema.sql",
                                "依据 " + pubTag + " 历史提交 " + shortSha(pubCommit) + "，线上云表清单保持为空。"));
                        if (!draftTables.isEmpty()) {
                            String names = String.join("、", draftTables.keySet());
                            isolatedDraftDiffs.add(reconcileItem("draft_only_tables", "isolated",
                                    "已隔离 " + curTag + " 草稿新建的数据表",
                                    pubTag + " 代码中不含 cloud/schema.sql，已将草稿表（" + names + "）与线上隔离，线上表清单保持为空。"));
                            if (isOn(appId)) {
                                manualReviewItems.add(reconcileItem("v3_no_schema_sql_with_cloud_on", "warning",
                                        pubTag + " 未声明 cloud/schema.sql 但当前云服务已开启",
                                        "系统已将线上 " + pubTag + " 表清单置空以防 " + curTag + " 草稿表（" + names + "）泄漏；若 " + pubTag + " 上线时曾手动启用默认 notes 表，请人工核对。"));
                            }
                        }
                    } else {
                        List<TableDef> v3Defs = parse(v3Sql);
                        Map<String, com.fasterxml.jackson.databind.node.ObjectNode> v3Pols = CloudPolicy.parse(v3PoliciesRaw, columnsByTable(v3Defs));
                        Cloud c = find(appId).orElse(null);
                        List<String> ddlLog = new ArrayList<>();
                        Set<String> v3TableNames = new LinkedHashSet<>();

                        for (TableDef t : v3Defs) {
                            v3TableNames.add(t.name());
                            if (c != null && "on".equals(c.status)) {
                                ensurePhysicalTable(c.schema(), t, ddlLog);
                            }
                            com.fasterxml.jackson.databind.node.ObjectNode v3Policy = mergeTablePolicy(null, v3Pols.get(t.name()));
                            String colsJson = Json.write(t.columns());
                            String polJson = Json.write(v3Policy);
                            jdbc.sql("""
                                    insert into app_cloud_table (app_id, name, columns, policy, published_columns, published_policy)
                                    values (?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb)
                                    on conflict (app_id, name) do update
                                      set published_columns = excluded.published_columns,
                                          published_policy = excluded.published_policy
                                    """).params(appId, t.name(), colsJson, polJson, colsJson, polJson).update();

                            Map<String, JsonNode> draftTbl = draftTables.get(t.name());
                            if (draftTbl != null) {
                                JsonNode dCols = draftTbl.get("columns");
                                List<String> extraDraftCols = new ArrayList<>();
                                if (dCols != null && dCols.isObject()) {
                                    dCols.fieldNames().forEachRemaining(col -> {
                                        if (!t.columns().containsKey(col)) extraDraftCols.add(col);
                                    });
                                }
                                if (!extraDraftCols.isEmpty()) {
                                    isolatedDraftDiffs.add(reconcileItem("draft_only_columns", "isolated",
                                            "表 " + t.name() + " 已隔离 " + curTag + " 草稿新增字段",
                                            "线上 " + pubTag + " 仅保留原有字段，已隔离草稿新增字段：" + String.join("、", extraDraftCols) + "。"));
                                }
                                JsonNode dPol = draftTbl.get("policy");
                                if (dPol != null && !Json.write(v3Policy).equals(Json.write(dPol))) {
                                    String v3Preset = v3Policy.path("preset").asText(CloudPolicy.DEFAULT_PRESET);
                                    String draftPreset = dPol.path("preset").asText(CloudPolicy.DEFAULT_PRESET);
                                    isolatedDraftDiffs.add(reconcileItem("draft_table_policy_isolated", "isolated",
                                            "表 " + t.name() + " 已按 " + pubTag + " 代码策略还原",
                                            "线上 " + pubTag + " 策略已还原为代码快照（预设=" + v3Preset + "），未继承 " + curTag + " 草稿表策略改动。"));
                                    if (!Objects.equals(v3Preset, draftPreset)) {
                                        pendingDiffs.add(reconcileDiff("table_preset", "表 " + t.name() + " 权限预设", v3Preset, draftPreset));
                                        manualReviewItems.add(reconcileItem("table_policy_console_override_uncertain", "warning",
                                                "请核对表 " + t.name() + " 是否曾在控制台单独改过线上预设",
                                                "线上 " + pubTag + " 已按代码库 cloud/policies.json 恢复为「" + v3Preset + "」，但当前草稿库中预设为「" + draftPreset
                                                        + "」。升级前未单独记录控制台手动切换历史，若线上曾人工覆盖过该表预设，请在控制台核对确认。"));
                                    }
                                }
                            }
                        }
                        verifiedBasis.add(reconcileItem("v3_schema_and_policy_from_git", "verified",
                                "已依据 " + pubTag + " 代码快照还原 " + v3Defs.size() + " 张线上云表",
                                "依据历史提交 " + shortSha(pubCommit) + " 的 cloud/schema.sql 与 cloud/policies.json 还原表结构与表策略："
                                        + String.join("、", v3TableNames) + "。"));

                        for (String draftOnlyTbl : draftTables.keySet()) {
                            if (!v3TableNames.contains(draftOnlyTbl)) {
                                isolatedDraftDiffs.add(reconcileItem("draft_only_table", "isolated",
                                        "已隔离 " + curTag + " 草稿新增数据表 " + draftOnlyTbl,
                                        "表 " + draftOnlyTbl + " 在 " + pubTag + " 中不存在，线上已设为不可见，仅草稿预览可用。"));
                            }
                        }
                    }
                } catch (Exception e) {
                    jdbc.sql("update app_cloud_table set published_columns = null, published_policy = null where app_id = ?")
                            .param(appId).update();
                    manualReviewItems.add(reconcileItem("v3_git_read_failed", "critical",
                            "读取 " + pubTag + " 代码快照失败",
                            "读取历史提交 " + pubCommit + " 失败（" + e.getMessage() + "）；已阻止继承 " + curTag + " 草稿云表，请人工核对并重新发布。"));
                }
            }

            // 3. 核查 app_site_access：优先使用可信历史已审批发布单还原访问级别/成员/管理员；
            //    检测「同角色 key 授权扩张」「V4 新增菜单/角色」，并输出实际生效值、有依据项、待确认差异与人工核对项。
            Map<String, Object> effectivePublished = reconcileLegacySiteAccess(
                    appId, app.publishedVersionId(), pubTag, curTag, false,
                    v3Meta, v4Meta, verifiedBasis, isolatedDraftDiffs, pendingDiffs, manualReviewItems);

            Map<String, Object> audit = new LinkedHashMap<>();
            audit.put("appId", appId);
            audit.put("reconciledAt", java.time.Instant.now().toString());
            audit.put("publishedVersionId", app.publishedVersionId());
            audit.put("publishedVersionNumber", pubNum);
            audit.put("draftVersionId", app.currentVersionId());
            audit.put("draftVersionNumber", curNum);
            audit.put("sameCodeVersionAccessChanged", false);
            audit.put("reconstructedFromGit", reconstructedFromGit);
            audit.put("effectivePublished", effectivePublished);
            audit.put("verifiedBasis", verifiedBasis);
            audit.put("isolatedDraftDiffs", isolatedDraftDiffs);
            audit.put("pendingDiffs", pendingDiffs);
            audit.put("manualReviewItems", manualReviewItems);
            audit.put("requiresManualReview", !manualReviewItems.isEmpty());

            jdbc.sql("update app set published_cloud_state = 'reconciled_from_git', published_reconcile_audit = ?::jsonb, updated_at = now() where id = ?")
                    .params(Json.write(audit), appId).update();
            invalidateMetaCache(appId);
            log.warn("已完成老应用线上快照隔离对齐 app={} live={} draft={} verified={} isolatedDiffs={} pendingDiffs={} manualReviewItems={}",
                    appId, pubTag, curTag, verifiedBasis.size(), isolatedDraftDiffs.size(), pendingDiffs.size(), manualReviewItems.size());
            return audit;
        }
    }

    private Map<String, Object> reconcileLegacySiteAccess(String appId, String pubVersionId, String pubTag, String curTag,
                                                          boolean sameCodeVersion,
                                                          CloudPolicy.ParsedPolicies v3Meta, CloudPolicy.ParsedPolicies v4Meta,
                                                          List<Map<String, Object>> verifiedBasis,
                                                          List<Map<String, Object>> isolatedDraftDiffs,
                                                          List<Map<String, Object>> pendingDiffs,
                                                          List<Map<String, Object>> manualReviewItems) {
        var rowOpt = jdbc.sql("""
                select level, members, admins, rbac_config, updated_at
                from app_site_access where app_id = ?
                """).param(appId).query((rs, i) -> new Object[]{
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getTimestamp(5)
        }).optional();
        if (rowOpt.isEmpty()) {
            return Map.of("level", "public", "members", List.of(), "admins", List.of(), "roles", Map.of(), "memberGrants", Map.of());
        }
        Object[] row = rowOpt.get();
        String draftLevel = row[0] == null ? "public" : String.valueOf(row[0]);
        List<String> draftMembers = row[1] == null ? List.of() : Json.read(String.valueOf(row[1]), new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
        List<String> draftAdmins = row[2] == null ? List.of() : Json.read(String.valueOf(row[2]), new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
        AccessService.RbacConfig draftRbac = AccessService.parseRbacNode(Json.read(row[3] == null ? "{}" : String.valueOf(row[3])));
        java.time.Instant accessUpdatedAt = row[4] instanceof java.sql.Timestamp ts ? ts.toInstant() : null;

        // A. 优先查找针对 publishedVersionId 的可信历史记录：最新一条 status='approved' 的 publish_request
        record ApprovedHist(String id, String level, List<String> members, List<String> admins, AccessService.RbacConfig rbac, boolean hasRbacSnap) {}
        ApprovedHist approvedHist = jdbc.sql("""
                select id, access_level, form_json::text as form_json,
                       coalesce(effective_snapshot, submitted_snapshot)::text as snap_json
                from publish_request
                where app_id = ? and version_id = ? and status = 'approved'
                order by coalesce(reviewed_at, updated_at, created_at) desc
                limit 1
                """).params(appId, pubVersionId).query((rs, i) -> {
            String rid = rs.getString("id");
            String lvl = rs.getString("access_level");
            JsonNode fj = rs.getString("form_json") == null ? null : Json.read(rs.getString("form_json"));
            JsonNode sj = rs.getString("snap_json") == null ? null : Json.read(rs.getString("snap_json"));
            if (sj != null && sj.has("access") && sj.get("access").isObject()) {
                JsonNode an = sj.get("access");
                return new ApprovedHist(rid,
                        an.path("level").asText(lvl == null ? "public" : lvl),
                        readJsonStringList(an.get("members")),
                        readJsonStringList(an.get("admins")),
                        AccessService.parseRbacNode(an.get("rbac")),
                        an.has("rbac") && an.get("rbac").isObject());
            }
            if (fj != null && (fj.has("accessMembers") || fj.has("accessAdmins") || fj.has("accessLevel"))) {
                return new ApprovedHist(rid,
                        fj.path("accessLevel").asText(lvl == null ? "public" : lvl),
                        readJsonStringList(fj.get("accessMembers")),
                        readJsonStringList(fj.get("accessAdmins")),
                        null, false);
            }
            if (lvl != null && !lvl.isBlank()) {
                return new ApprovedHist(rid, lvl, null, null, null, false);
            }
            return null;
        }).optional().orElse(null);

        String pubLevel = draftLevel;
        List<String> pubMembers = draftMembers;
        List<String> pubAdmins = draftAdmins;
        boolean accessRestoredFromApproved = false;
        boolean rbacRestoredFromApproved = false;

        if (approvedHist != null) {
            if (approvedHist.level() != null && !approvedHist.level().isBlank()) {
                pubLevel = approvedHist.level();
            }
            if (approvedHist.members() != null && approvedHist.admins() != null) {
                pubMembers = approvedHist.members();
                pubAdmins = approvedHist.admins();
                accessRestoredFromApproved = true;
                verifiedBasis.add(reconcileItem("access_restored_from_approved_request", "verified",
                        "访问级别与成员/管理员名单依据已审批发布单 " + approvedHist.id() + " 还原",
                        "线上 " + pubTag + " 生效访问级别=" + pubLevel + "，指定成员=" + (pubMembers.isEmpty() ? "无" : String.join("、", pubMembers))
                                + "，管理员=" + (pubAdmins.isEmpty() ? "无" : String.join("、", pubAdmins)) + "。"));
                if (!Objects.equals(pubLevel, draftLevel)) {
                    isolatedDraftDiffs.add(reconcileItem("draft_access_level_isolated", "isolated",
                            "已隔离草稿访问级别变更", "线上保持「" + pubLevel + "」，草稿为「" + draftLevel + "」。"));
                    pendingDiffs.add(reconcileDiff("access_level", "访问级别", pubLevel, draftLevel));
                }
                final List<String> restoredMembers = pubMembers;
                if (!new LinkedHashSet<>(restoredMembers).equals(new LinkedHashSet<>(draftMembers))) {
                    List<String> added = draftMembers.stream().filter(m -> !restoredMembers.contains(m)).toList();
                    List<String> removed = restoredMembers.stream().filter(m -> !draftMembers.contains(m)).toList();
                    isolatedDraftDiffs.add(reconcileItem("draft_members_isolated", "isolated",
                            "已依据历史审批单隔离草稿成员名单变更",
                            "新增草稿成员=" + (added.isEmpty() ? "无" : String.join("、", added))
                                    + "，移出=" + (removed.isEmpty() ? "无" : String.join("、", removed)) + "（不影响线上 " + pubTag + "）。"));
                    pendingDiffs.add(reconcileDiff("access_members", "指定访问成员",
                            pubMembers.isEmpty() ? "无" : String.join("、", pubMembers),
                            draftMembers.isEmpty() ? "无" : String.join("、", draftMembers)));
                }
                if (!new LinkedHashSet<>(pubAdmins).equals(new LinkedHashSet<>(draftAdmins))) {
                    pendingDiffs.add(reconcileDiff("access_admins", "应用管理员",
                            pubAdmins.isEmpty() ? "无" : String.join("、", pubAdmins),
                            draftAdmins.isEmpty() ? "无" : String.join("、", draftAdmins)));
                }
            }
        }

        // B. 识别 V3 vs V4 的菜单、角色，以及「同角色 key 授权扩张（例如 V3/V4 都叫 technician，但 V4 多开了一个菜单）」
        Set<String> v3Menus = new LinkedHashSet<>();
        for (var m : v3Meta.menus()) v3Menus.add(m.key());
        Set<String> v4OnlyMenus = new LinkedHashSet<>();
        for (var m : v4Meta.menus()) {
            if (!v3Menus.contains(m.key())) v4OnlyMenus.add(m.key());
        }
        Map<String, CloudPolicy.RoleDef> v3RoleMap = new LinkedHashMap<>();
        for (var r : v3Meta.roles()) v3RoleMap.put(r.key(), r);
        Map<String, CloudPolicy.RoleDef> v4RoleMap = new LinkedHashMap<>();
        for (var r : v4Meta.roles()) v4RoleMap.put(r.key(), r);
        Set<String> v4OnlyRoles = new LinkedHashSet<>();
        for (var r : v4Meta.roles()) {
            if (!v3RoleMap.containsKey(r.key())) v4OnlyRoles.add(r.key());
        }

        // 检测同角色 key 在 V4 中授权菜单变化（扩张或收缩）
        Map<String, Set<String>> roleExpandedMenus = new LinkedHashMap<>();
        if (!sameCodeVersion) {
            for (var e : v3RoleMap.entrySet()) {
                String rk = e.getKey();
                CloudPolicy.RoleDef r3 = e.getValue();
                CloudPolicy.RoleDef r4 = v4RoleMap.get(rk);
                if (r4 != null && !new LinkedHashSet<>(r3.menus()).equals(new LinkedHashSet<>(r4.menus()))) {
                    Set<String> addedMenus = new LinkedHashSet<>(r4.menus());
                    addedMenus.removeAll(r3.menus());
                    if (!addedMenus.isEmpty()) roleExpandedMenus.put(rk, addedMenus);
                    verifiedBasis.add(reconcileItem("same_role_restored_from_git:" + rk, "verified",
                            "角色「" + r3.label() + " (" + rk + ")」线上菜单依据 " + pubTag + " 代码快照还原",
                            "线上 " + pubTag + " 保持 " + r3.menus() + "，未继承 " + curTag + " 对同名角色的菜单变更 " + r4.menus() + "。"));
                    isolatedDraftDiffs.add(reconcileItem("same_role_menus_changed:" + rk, "isolated",
                            "已隔离同名角色「" + r3.label() + " (" + rk + ")」在 " + curTag + " 中的授权变更",
                            pubTag + " 菜单=" + r3.menus() + "，" + curTag + " 草稿菜单=" + r4.menus() + "。"));
                    pendingDiffs.add(reconcileDiff("role_menus", "角色 " + r3.label() + " (" + rk + ") 菜单授权",
                            String.join("、", r3.menus()), String.join("、", r4.menus())));
                }
            }
        }

        AccessService.RbacConfig pubRbac;
        List<String> strippedGrants = new ArrayList<>();
        List<String> strippedRoleOverrides = new ArrayList<>();
        if (approvedHist != null && approvedHist.hasRbacSnap() && approvedHist.rbac() != null) {
            pubRbac = approvedHist.rbac();
            rbacRestoredFromApproved = true;
            verifiedBasis.add(reconcileItem("rbac_restored_from_approved_request", "verified",
                    "成员角色与菜单授权依据已审批发布单 " + approvedHist.id() + " 完整还原",
                    "已恢复历史审批快照中的角色组与成员授权配置。"));
        } else {
            List<CloudPolicy.MenuDef> pubMenus = draftRbac.menus().stream().filter(m -> !v4OnlyMenus.contains(m.key())).toList();
            List<CloudPolicy.RoleDef> pubRoles = new ArrayList<>();
            for (var r : draftRbac.roles()) {
                if (v4OnlyRoles.contains(r.key())) continue;
                CloudPolicy.RoleDef v3Decl = v3RoleMap.get(r.key());
                if (v3Decl != null && !sameCodeVersion) {
                    // 若控制台自定义角色覆盖了 V3 已声明的同名角色且带入 V4 扩张菜单，线上回退到 V3 声明菜单并记录人工核对项
                    List<String> filtered = r.menus().stream().filter(mk -> !v4OnlyMenus.contains(mk)).toList();
                    if (!new LinkedHashSet<>(filtered).equals(new LinkedHashSet<>(v3Decl.menus()))) {
                        strippedRoleOverrides.add(r.key());
                        pubRoles.add(new CloudPolicy.RoleDef(v3Decl.key(), v3Decl.label(), v3Decl.menus()));
                        pendingDiffs.add(reconcileDiff("custom_role_override", "同名角色自定义覆盖 " + r.key(),
                                String.join("、", v3Decl.menus()), String.join("、", filtered)));
                        manualReviewItems.add(reconcileItem("same_role_console_override_uncertain:" + r.key(), "warning",
                                "请核对角色「" + v3Decl.label() + " (" + r.key() + ")」的自定义菜单覆盖",
                                "线上 " + pubTag + " 已按代码快照还原为 " + v3Decl.menus() + "，但当前控制台自定义角色配置为 " + filtered
                                        + "；若该覆盖是在 " + pubTag + " 线上手动调整的，请人工核对确认。"));
                        continue;
                    }
                }
                pubRoles.add(new CloudPolicy.RoleDef(r.key(), r.label(), r.menus().stream().filter(mk -> !v4OnlyMenus.contains(mk)).toList()));
            }
            Map<String, AccessService.MemberGrant> pubGrants = new LinkedHashMap<>();
            for (var e : draftRbac.memberGrants().entrySet()) {
                List<String> keptMenus = e.getValue().menus().stream().filter(mk -> !v4OnlyMenus.contains(mk)).toList();
                List<String> keptRoles = e.getValue().roles().stream().filter(rk -> !v4OnlyRoles.contains(rk)).toList();
                if (keptMenus.size() != e.getValue().menus().size() || keptRoles.size() != e.getValue().roles().size()) {
                    strippedGrants.add(e.getKey());
                }
                // 若某成员持有在 V4 中被扩张的同名角色，且同时被直接授予了那个扩张菜单，提示人工核对
                for (String rk : keptRoles) {
                    Set<String> exp = roleExpandedMenus.get(rk);
                    if (exp != null) {
                        List<String> overlap = keptMenus.stream().filter(exp::contains).toList();
                        if (!overlap.isEmpty()) {
                            manualReviewItems.add(reconcileItem("member_direct_grant_overlap:" + e.getKey(), "warning",
                                    "请核对成员「" + e.getKey() + "」的直接菜单授权",
                                    "成员持有角色 " + rk + "，同时被直接授予菜单 " + overlap + "（与 " + curTag + " 给该角色新增的菜单重合），历史无法区分是否早于 " + curTag + " 授予。"));
                        }
                    }
                }
                if (!keptMenus.isEmpty() || !keptRoles.isEmpty()) {
                    pubGrants.put(e.getKey(), new AccessService.MemberGrant(keptMenus, keptRoles));
                }
            }
            pubRbac = new AccessService.RbacConfig(pubMenus, pubRoles, pubGrants);
        }

        jdbc.sql("""
                update app_site_access
                set published_level = ?,
                    published_members = ?::jsonb,
                    published_admins = ?::jsonb,
                    published_rbac_config = ?::jsonb,
                    published_updated_at = now()
                where app_id = ?
                """).params(pubLevel, Json.write(pubMembers), Json.write(pubAdmins), Json.write(pubRbac), appId).update();

        if (!strippedGrants.isEmpty() || !strippedRoleOverrides.isEmpty() || !v4OnlyMenus.isEmpty() || !v4OnlyRoles.isEmpty()) {
            isolatedDraftDiffs.add(reconcileItem("draft_only_rbac_keys_stripped", "isolated",
                    "已从线上权限快照剥离 " + curTag + " 新增菜单/角色声明",
                    "新增菜单=" + v4OnlyMenus + "，新增角色=" + v4OnlyRoles
                            + (strippedRoleOverrides.isEmpty() ? "" : "，已重置同名角色覆盖=" + String.join("、", strippedRoleOverrides))
                            + (strippedGrants.isEmpty() ? "" : "，已调整成员授权=" + String.join("、", strippedGrants)) + "。"));
        }

        // C. 同版本控制台改过访问名单核查（published_version_id == current_version_id）
        boolean sameVersionEditedAfterDeploy = false;
        if (sameCodeVersion && accessUpdatedAt != null) {
            java.time.Instant deployAt = jdbc.sql("""
                    select coalesce(
                      (select max(created_at) from deployment where app_id = ? and version_id = ?),
                      (select max(created_at) from deployment where app_id = ?)
                    )
                    """).params(appId, pubVersionId, appId).query(java.sql.Timestamp.class).optional()
                    .map(java.sql.Timestamp::toInstant).orElse(null);
            if (deployAt != null && accessUpdatedAt.isAfter(deployAt.plusSeconds(1))) {
                sameVersionEditedAfterDeploy = true;
            }
        }

        boolean hasNonTrivialAccess = !"public".equals(draftLevel) || !draftMembers.isEmpty() || !draftAdmins.isEmpty() || !draftRbac.isEmpty();
        if (!sameCodeVersion && hasNonTrivialAccess && (!accessRestoredFromApproved || !rbacRestoredFromApproved)) {
            StringBuilder detail = new StringBuilder();
            if (accessRestoredFromApproved) {
                detail.append("访问级别与成员名单已依据历史审批单还原，但历史审批单不含成员级角色/菜单授权（memberGrants）快照，请人工核对当前线上生效授权：");
            } else {
                detail.append("升级前系统未保存 ").append(pubTag).append(" 的历史审批访问快照，以下项无法自动还原，请人工核对当前线上生效值：");
                detail.append("访问级别=").append(pubLevel);
                detail.append("；指定成员(").append(pubMembers.size()).append(")=").append(pubMembers.isEmpty() ? "无" : String.join("、", pubMembers));
                detail.append("；管理员(").append(pubAdmins.size()).append(")=").append(pubAdmins.isEmpty() ? "无" : String.join("、", pubAdmins)).append("；");
            }
            detail.append("成员角色/菜单授权=").append(pubRbac.memberGrants().isEmpty() ? "无" : String.join("、", pubRbac.memberGrants().keySet())).append("。");
            Map<String, Object> item = reconcileItem("site_access_history_unavailable", "warning",
                    accessRestoredFromApproved ? "请人工核对成员级角色/菜单授权（memberGrants）" : "请人工核对线上访问范围、成员名单与角色授权",
                    detail.toString());
            item.put("baseline", Map.of(
                    "level", pubLevel,
                    "members", pubMembers,
                    "admins", pubAdmins,
                    "memberGrantLogins", new ArrayList<>(pubRbac.memberGrants().keySet())
            ));
            manualReviewItems.add(item);
        } else if (sameCodeVersion && sameVersionEditedAfterDeploy && !accessRestoredFromApproved) {
            Map<String, Object> item = reconcileItem("same_version_console_access_edited", "warning",
                    "代码版本未变（" + pubTag + "），但发布后曾在控制台修改过访问配置",
                    "检测到 app_site_access 修改时间晚于 " + pubTag + " 部署时间且缺少历史审批快照，无法自动区分原发布名单与后续调整。当前线上实际生效：访问级别="
                            + pubLevel + "，指定成员(" + pubMembers.size() + ")=" + (pubMembers.isEmpty() ? "无" : String.join("、", pubMembers))
                            + "，管理员(" + pubAdmins.size() + ")=" + (pubAdmins.isEmpty() ? "无" : String.join("、", pubAdmins)) + "，请人工确认。");
            item.put("baseline", Map.of(
                    "level", pubLevel,
                    "members", pubMembers,
                    "admins", pubAdmins,
                    "memberGrantLogins", new ArrayList<>(pubRbac.memberGrants().keySet())
            ));
            manualReviewItems.add(item);
        } else if (sameCodeVersion && accessRestoredFromApproved && !pendingDiffs.isEmpty() && !rbacRestoredFromApproved && !pubRbac.memberGrants().isEmpty()) {
            manualReviewItems.add(reconcileItem("site_access_history_unavailable", "warning",
                    "请人工核对同版本（" + pubTag + "）成员级角色/菜单授权",
                    "访问级别与成员名单已依据历史审批单还原并隔离控制台新增改动，但成员级授权（" + String.join("、", pubRbac.memberGrants().keySet()) + "）无历史快照，请人工确认。"));
        }

        // 组装当前线上实际生效的角色菜单映射，方便管理员一眼核对
        Map<String, List<String>> effectiveRoleMenus = new LinkedHashMap<>();
        for (var r : v3Meta.roles()) effectiveRoleMenus.put(r.key(), r.menus());
        for (var r : pubRbac.roles()) effectiveRoleMenus.put(r.key(), r.menus());
        Map<String, Object> effectivePublished = new LinkedHashMap<>();
        effectivePublished.put("level", pubLevel);
        effectivePublished.put("members", pubMembers);
        effectivePublished.put("admins", pubAdmins);
        effectivePublished.put("roles", effectiveRoleMenus);
        effectivePublished.put("memberGrants", pubRbac.memberGrants());
        effectivePublished.put("basisSource", accessRestoredFromApproved
                ? (rbacRestoredFromApproved ? "approved_publish_request_full" : "approved_publish_request_partial")
                : "current_access_fallback");
        return effectivePublished;
    }

    private static List<String> readJsonStringList(JsonNode n) {
        if (n == null || !n.isArray()) return List.of();
        List<String> out = new ArrayList<>();
        for (JsonNode x : n) {
            if (x != null && x.isTextual() && !x.asText().isBlank()) out.add(x.asText().trim());
        }
        return out;
    }

    private static String shortSha(String sha) {
        if (sha == null) return "";
        return sha.length() > 8 ? sha.substring(0, 8) : sha;
    }

    private static Map<String, Object> reconcileDiff(String category, String label, String effectivePublishedVal, String currentDraftVal) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("category", category);
        m.put("label", label);
        m.put("effectivePublished", effectivePublishedVal);
        m.put("currentDraft", currentDraftVal);
        return m;
    }

    private static Map<String, Object> reconcileItem(String code, String severity, String title, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("severity", severity);
        m.put("title", title);
        m.put("detail", detail);
        return m;
    }

    private void ensurePhysicalTable(String schema, TableDef t, List<String> ddlLog) {
        StringBuilder cols = new StringBuilder("id bigserial primary key, created_at timestamptz not null default now(), updated_at timestamptz not null default now()");
        for (var e : t.columns().entrySet()) cols.append(", \"").append(e.getKey()).append("\" ").append(e.getValue());
        String q = "\"" + schema + "\".\"" + t.name() + "\"";
        String createSql = "create table if not exists " + q + " (" + cols + ")";
        jdbc.sql(createSql).update();
        ddlLog.add(createSql + ";");
        for (var e : t.columns().entrySet()) {
            String alterSql = "alter table " + q + " add column if not exists \"" + e.getKey() + "\" " + e.getValue();
            jdbc.sql(alterSql).update();
            ddlLog.add(alterSql + ";");
        }
        for (String sys : List.of("created_by", "created_by_name", "updated_by")) {
            String sysSql = "alter table " + q + " add column if not exists " + sys + " text";
            jdbc.sql(sysSql).update();
            ddlLog.add(sysSql + ";");
        }
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode mergeTablePolicy(JsonNode old, com.fasterxml.jackson.databind.node.ObjectNode filePolicy) {
        com.fasterxml.jackson.databind.node.ObjectNode policy = Json.obj();
        String oldPreset = old == null ? null : old.path("preset").asText(null);
        String oldFile = old == null ? null : old.path("filePreset").asText(null);
        String filePreset = filePolicy == null ? null : filePolicy.path("preset").asText(null);
        String preset = filePreset != null && !filePreset.equals(oldFile) ? filePreset : oldPreset != null ? oldPreset : CloudPolicy.DEFAULT_PRESET;
        policy.put("preset", preset);
        if (filePreset != null) policy.put("filePreset", filePreset);
        if (filePolicy != null && filePolicy.has("fields")) policy.set("fields", filePolicy.get("fields"));
        if (filePolicy != null && filePolicy.has("transitions")) policy.set("transitions", filePolicy.get("transitions"));
        for (String rbacField : List.of(
                "allowMenus", "allowRoles", "readMenus", "writeMenus",
                "readRoles", "writeRoles", "readAllRoles", "readAllMenus",
                "ownerField", "assigneeField")) {
            if (filePolicy != null && filePolicy.has(rbacField)) policy.set(rbacField, filePolicy.get(rbacField));
        }
        return policy;
    }

    private String readFromCommit(String appId, String commit, String path) {
        if (commit == null || commit.isBlank()) return "";
        try {
            var bytes = git.readFile(appId, commit, path).orElse(null);
            return bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw ApiException.validation("读取 " + path + " 失败：" + e.getMessage());
        }
    }

    private static final java.util.regex.Pattern CREATE_NAME = java.util.regex.Pattern.compile(
            "create\\s+table\\s+(?:if\\s+not\\s+exists\\s+)?([a-z_][a-z0-9_]*)", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** 每张表的说明：紧挨在 create table 上面的那行 `-- 注释`（控制台里显示成「描述」） */
    static Map<String, String> descriptions(String sql) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String raw : sql.split(";")) {
            var m = CREATE_NAME.matcher(raw);
            if (!m.find()) continue;
            String before = raw.substring(0, m.start());
            String last = null;
            for (String line : before.split("\n")) {
                String l = line.trim();
                if (l.startsWith("--")) last = l.replaceFirst("^-+\\s*", "").trim();
                else if (!l.isEmpty()) last = null;
            }
            if (last != null && !last.isEmpty()) out.put(m.group(1).toLowerCase(), last.length() > 80 ? last.substring(0, 80) : last);
        }
        return out;
    }

    /** 只允许建表 / 加列 / 建索引；类型用白名单 */
    static List<TableDef> parse(String sql) {
        LinkedHashMap<String, TableDef> tables = new LinkedHashMap<>();
        for (String raw : sql.split(";")) {
            String stmt = raw.replaceAll("--[^\n]*", "").trim();
            if (stmt.isEmpty()) continue;
            var create = java.util.regex.Pattern.compile("create\\s+table\\s+(?:if\\s+not\\s+exists\\s+)?([a-z_][a-z0-9_]*)\\s*\\((.*)\\)", java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.DOTALL).matcher(stmt);
            var alter = java.util.regex.Pattern.compile("alter\\s+table\\s+([a-z_][a-z0-9_]*)\\s+add\\s+column\\s+(?:if\\s+not\\s+exists\\s+)?([a-z_][a-z0-9_]*)\\s+(.+)", java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.DOTALL).matcher(stmt);
            var index = java.util.regex.Pattern.compile("create\\s+(?:unique\\s+)?index\\s+(?:if\\s+not\\s+exists\\s+)?([a-z_][a-z0-9_]*)\\s+on\\s+([a-z_][a-z0-9_]*)\\s*\\([^)]*\\)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(stmt);
            if (create.matches()) {
                String name = create.group(1);
                checkName(name);
                if (tables.containsKey(name)) throw ApiException.validation("表重复定义：" + name);
                if (tables.size() >= MAX_TABLES) throw ApiException.validation("最多 " + MAX_TABLES + " 张表");
                LinkedHashMap<String, String> cols = new LinkedHashMap<>();
                for (String part : splitColumns(create.group(2))) {
                    String p = part.trim();
                    if (p.isEmpty()) continue;
                    if (TABLE_CONSTRAINT.matcher(p).lookingAt()) continue; // 表级约束（主键/唯一/外键/check）平台不建，跳过
                    String[] bits = p.split("\\s+", 2);
                    if (bits.length < 2) throw ApiException.validation("列定义不完整：" + p);
                    String col = bits[0].replace("\"", "").toLowerCase();
                    checkName(col);
                    if (col.equals("id") || col.equals("created_at") || col.equals("updated_at")) continue; // 系统自动加
                    String type = normalizeType(bits[1]);
                    if (type == null) throw ApiException.validation("不支持的字段类型：" + bits[1].split("\\s+")[0] + "（可用 text/int/bigint/real/numeric/boolean/date/timestamp/jsonb）");
                    cols.put(col, type);
                    if (cols.size() > MAX_COLUMNS) throw ApiException.validation("一张表最多 " + MAX_COLUMNS + " 列");
                }
                tables.put(name, new TableDef(name, cols));
            } else if (alter.matches()) {
                String name = alter.group(1);
                checkName(name);
                TableDef t = tables.get(name);
                if (t == null) throw ApiException.validation("alter table 之前要先 create table " + name);
                String type = normalizeType(alter.group(3));
                if (type == null) throw ApiException.validation("不支持的字段类型：" + alter.group(3).trim().split("\\s+")[0]);
                checkName(alter.group(2));
                t.columns().put(alter.group(2), type);
            } else if (index.matches()) {
                // 索引只校验表名，具体执行在 createTable 之后统一做
                continue;
            } else {
                throw ApiException.validation("cloud/schema.sql 只允许 create table / alter table add column / create index，发现不支持的语句：" + stmt.substring(0, Math.min(60, stmt.length())));
            }
        }
        if (tables.isEmpty()) throw ApiException.validation("cloud/schema.sql 里没有有效的建表语句");
        return new ArrayList<>(tables.values());
    }

    private static List<String> splitColumns(String body) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int depth = 0;
        for (char c : body.toCharArray()) {
            if (c == '(') depth++;
            if (c == ')') depth--;
            if (c == ',' && depth == 0) { out.add(cur.toString()); cur.setLength(0); } else cur.append(c);
        }
        out.add(cur.toString());
        return out;
    }

    private static void checkName(String n) {
        if (!NAME.matcher(n).matches()) throw ApiException.validation("表名/列名只能是小写字母、数字、下划线，且以字母或下划线开头：" + n);
    }

    private static final java.util.regex.Pattern TABLE_CONSTRAINT = java.util.regex.Pattern.compile(
            "(?i)(primary\\s+key|unique\\s*\\(|foreign\\s+key|constraint\\s|check\\s*\\()");
    /** 模型常写的同义类型映射到白名单；列定义后面的 not null / default 等修饰平台不处理 */
    private static final Map<String, String> TYPE_ALIASES = Map.ofEntries(
            Map.entry("varchar", "text"), Map.entry("character varying", "text"), Map.entry("char", "text"),
            Map.entry("character", "text"), Map.entry("uuid", "text"), Map.entry("smallint", "int"), Map.entry("int4", "int"),
            Map.entry("int8", "bigint"), Map.entry("serial", "int"), Map.entry("bigserial", "bigint"), Map.entry("float", "real"),
            Map.entry("float4", "real"), Map.entry("float8", "double precision"), Map.entry("decimal", "numeric"),
            Map.entry("bool", "boolean"), Map.entry("timestamptz", "timestamptz"), Map.entry("timestamp with time zone", "timestamptz"),
            Map.entry("timestamp without time zone", "timestamp"), Map.entry("json", "jsonb"));

    static String normalizeType(String t) {
        String s = t.trim().toLowerCase().replaceAll("\\([^)]*\\)", "").replaceAll("\\s+", " ");
        for (String cand : List.of("timestamp with time zone", "timestamp without time zone", "character varying", "double precision")) {
            if (s.startsWith(cand)) return TYPE_ALIASES.getOrDefault(cand, cand);
        }
        String first = s.split(" ")[0];
        if (TYPES.contains(first)) return first.equals("integer") ? "int" : first;
        return TYPE_ALIASES.get(first);
    }

    private void createTable(String appId, String schema, TableDef t, com.fasterxml.jackson.databind.node.ObjectNode filePolicy, List<String> ddlLog) {
        ensurePhysicalTable(schema, t, ddlLog);
        // 预设：policies.json 里这张表的预设变了才覆盖（控制台里手动切换的保留）；字段规则和状态流转以文件为准
        // 注意：此处仅更新草稿 columns / policy，绝不改动已发布线上快照 published_columns / published_policy
        JsonNode old = jdbc.sql("select policy from app_cloud_table where app_id = ? and name = ?").params(appId, t.name())
                .query((rs, i) -> Json.read(rs.getString(1))).optional().orElse(null);
        com.fasterxml.jackson.databind.node.ObjectNode policy = mergeTablePolicy(old, filePolicy);
        jdbc.sql("""
                insert into app_cloud_table (app_id, name, columns, policy, draft_hidden) values (?, ?, ?::jsonb, ?::jsonb, false)
                on conflict (app_id, name) do update set columns = excluded.columns, policy = excluded.policy, draft_hidden = false
                """).params(appId, t.name(), Json.write(t.columns()), Json.write(policy)).update();
        invalidateMetaCache(appId);
    }

    // ---------- 数据面 ----------

    private static final java.util.regex.Pattern PREVIEW_MEMBER_LOGIN = java.util.regex.Pattern.compile("[A-Za-z0-9._@\\-]{1,64}");
    private static final List<String> BASE_ROLES = List.of("admin", "member", "anon");

    /** 校验预览身份：admin / member / anon / member:<loginName> */
    public static boolean isValidPreviewRole(String role) {
        if (role == null || role.isBlank()) return false;
        if ("admin".equals(role) || "member".equals(role) || "anon".equals(role)) return true;
        if (role.startsWith("member:")) {
            return PREVIEW_MEMBER_LOGIN.matcher(role.substring("member:".length())).matches();
        }
        return false;
    }

    /** 令牌里的身份：admin = 作者本人（预览默认），member = 模拟普通员工，anon = 模拟未登录，member:<loginName> = 指定成员预览 */
    public static final Set<String> ROLES = new AbstractSet<>() {
        @Override public Iterator<String> iterator() { return BASE_ROLES.iterator(); }
        @Override public int size() { return BASE_ROLES.size(); }
        @Override public boolean contains(Object o) { return o instanceof String s && isValidPreviewRole(s); }
    };

    public record Bound(Cloud cloud, String role) {}

    /** 校验带签名的应用令牌：不在库里存明文，过期即失效 */
    public Cloud auth(String token) {
        return authBound(token).cloud();
    }

    public Bound authBound(String token) {
        String[] parsed = parseToken(token);
        Cloud c = find(parsed[0]).orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "CLOUD_TOKEN_INVALID", "应用令牌无效"));
        return new Bound(requireOn(c), parsed[1]);
    }

    /** 按 appId 取云服务（默认草稿态） */
    public Cloud forSite(String appId) {
        Cloud c = find(appId).orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "CLOUD_DISABLED", "这个应用的云服务没有启用"));
        return requireOn(c);
    }

    /** 线上已发布站点：严格按已发布版本的表结构与权限策略快照执行，不受草稿修改影响 */
    public Cloud forPublishedSite(String appId) {
        return forSite(appId).asPublished();
    }

    private static Cloud requireOn(Cloud c) {
        if (!"on".equals(c.status)) throw new ApiException(HttpStatus.FORBIDDEN, "CLOUD_DISABLED", "这个应用的云服务没有启用");
        return c;
    }

    /** 令牌里的模拟身份（admin / member / anon） */
    public String tokenRole(String token) {
        return parseToken(token)[1];
    }

    /** 只校验应用令牌的签名和时效，返回 appId（数据源调用不要求启用云服务） */
    public String verifyToken(String token) {
        return parseToken(token)[0];
    }

    /** zt.{appId}.{exp}.{role}.{sig}（兼容 role 含点号如 member:zhang.san）；旧格式 zt.{appId}.{exp}.{sig} 视为 admin */
    private String[] parseToken(String token) {
        if (token == null || token.isBlank()) throw new ApiException(HttpStatus.UNAUTHORIZED, "CLOUD_TOKEN_REQUIRED", "缺少应用令牌");
        if (!token.startsWith("zt.")) throw invalidToken();
        int p1 = token.indexOf('.', 3);
        if (p1 <= 3) throw invalidToken();
        int p2 = token.indexOf('.', p1 + 1);
        if (p2 <= p1 + 1) throw invalidToken();
        int pLast = token.lastIndexOf('.');
        if (pLast < p2 || pLast == token.length() - 1) throw invalidToken();
        String appId = token.substring(3, p1);
        long exp;
        try { exp = Long.parseLong(token.substring(p1 + 1, p2)); } catch (NumberFormatException e) { throw invalidToken(); }
        String actual = token.substring(pLast + 1);
        String role;
        String expect;
        if (pLast == p2) {
            role = "admin";
            expect = sign(appId, exp);
        } else {
            role = token.substring(p2 + 1, pLast);
            expect = sign(appId + ":" + exp + ":" + role);
        }
        if (!isValidPreviewRole(role)
                || !java.security.MessageDigest.isEqual(expect.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8))) {
            throw invalidToken();
        }
        if (exp < System.currentTimeMillis() / 1000) throw new ApiException(HttpStatus.UNAUTHORIZED, "CLOUD_TOKEN_EXPIRED", "应用令牌已过期");
        return new String[]{appId, role};
    }

    private static ApiException invalidToken() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "CLOUD_TOKEN_INVALID", "应用令牌无效");
    }

    /** 由签名密钥派生的 32 字节密钥（不同用途用不同 label，例如数据源凭证加密） */
    public byte[] deriveKey(String label) {
        try {
            var mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(secret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(("zhiye-derive:" + label).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 给应用发一个有时效的令牌：预览页用 30 分钟，启用时给用户的可用 24 小时 */
    public String mint(String appId, long ttlSeconds) {
        return mint(appId, ttlSeconds, "admin");
    }

    public String mint(String appId, long ttlSeconds, String role) {
        if (!isValidPreviewRole(role)) throw new IllegalArgumentException("role " + role);
        long exp = System.currentTimeMillis() / 1000 + ttlSeconds;
        return "zt." + appId + "." + exp + "." + role + "." + sign(appId + ":" + exp + ":" + role);
    }

    private String sign(String appId, long exp) {
        return sign(appId + ":" + exp);
    }

    /** 对任意文本签名（令牌、登录状态 cookie） */
    public String sign(String text) {
        try {
            var mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(secret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String secret() {
        return secretKey;
    }

    private Map<String, Object> table(String appId, String name) {
        return table(appId, name, false);
    }

    private Map<String, Object> table(String appId, String name, boolean published) {
        checkName(name);
        String scope = published ? ("\0" + publishedCacheScope(appId)) : "";
        String cacheKey = appId + "\0" + (published ? "pub" : "draft") + scope + "\0" + name;
        MetaCacheEntry<Map<String, Object>> cached = tableMetaCache.get(cacheKey);
        if (cached != null && cached.fresh()) return cached.value();
        Map<String, Object> meta;
        if (published) {
            boolean initialized = ensurePublishedSchemaState(appId);
            var row = jdbc.sql("select published_columns, published_policy, columns, policy from app_cloud_table where app_id = ? and name = ?")
                    .params(appId, name)
                    .query((rs, i) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)})
                    .optional().orElseThrow(() -> ApiException.notFound("数据表 " + name));
            if (row[0] != null && row[1] != null) {
                meta = Map.of("columns", Json.read(row[0]), "policy", Json.read(row[1]));
            } else if (initialized || hasPublishedTableSnapshot(appId)) {
                // 线上快照已初始化（即便表清单为空，例如 V3 原无云表、V4 草稿首次建表）：绝不回读草稿表
                throw ApiException.notFound("数据表 " + name);
            } else {
                meta = Map.of("columns", Json.read(row[2]), "policy", Json.read(row[3]));
            }
        } else {
            meta = jdbc.sql("select columns, policy from app_cloud_table where app_id = ? and name = ? and not draft_hidden").params(appId, name)
                    .query((rs, i) -> Map.<String, Object>of("columns", Json.read(rs.getString(1)), "policy", Json.read(rs.getString(2))))
                    .optional().orElseThrow(() -> ApiException.notFound("数据表 " + name));
        }
        boolean cacheable = !published || isPublishedSchemaInitialized(appId);
        if (cacheable) {
            if (tableMetaCache.size() > MAX_META_CACHE_ENTRIES) tableMetaCache.clear();
            tableMetaCache.put(cacheKey, new MetaCacheEntry<>(meta, System.currentTimeMillis() + META_CACHE_TTL_MS));
        }
        return meta;
    }

    /** 线上态按已发布列清单裁剪返回字段，避免草稿新增列泄漏到旧版线上接口 */
    private static Map<String, Object> projectRow(Map<String, Object> row, Map<String, String> allowedTypes, boolean published) {
        if (!published || row == null) return row;
        Map<String, Object> out = new LinkedHashMap<>();
        for (var e : row.entrySet()) {
            if (allowedTypes.containsKey(e.getKey())) out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    /** 判断调用者是否具备某张表的读权限（结合菜单/角色 RBAC 与表级预设，供应用 AI 助手隐藏无权模块） */
    public boolean canReadTable(String appId, String table, CloudPolicy.Who who) {
        return canReadTable(appId, table, who, false);
    }

    public boolean canReadTable(String appId, String table, CloudPolicy.Who who, boolean published) {
        try {
            var t = table(appId, table, published);
            return CloudPolicy.TablePolicy.fromJson(policyOf(t)).canRead(who);
        } catch (ApiException e) {
            return false;
        }
    }

    /** 判断调用者是否具备某张表的写权限 */
    public boolean canWriteTable(String appId, String table, CloudPolicy.Who who) {
        return canWriteTable(appId, table, who, false);
    }

    public boolean canWriteTable(String appId, String table, CloudPolicy.Who who, boolean published) {
        try {
            var t = table(appId, table, published);
            return CloudPolicy.TablePolicy.fromJson(policyOf(t)).canWrite(who);
        } catch (ApiException e) {
            return false;
        }
    }

    private static JsonNode policyOf(Map<String, Object> t) {
        return t.get("policy") instanceof JsonNode n ? n : null;
    }

    private String qt(Cloud c, String table) {
        return "\"" + c.schema() + "\".\"" + table + "\"";
    }

    static final Set<String> SYSTEM_COLUMNS = Set.of("id", "created_at", "updated_at", "created_by", "created_by_name", "updated_by");
    private static final List<String> OPS = List.of("gte", "lte", "gt", "lt", "ne", "like", "in");
    private static final Set<String> PAGING = Set.of("limit", "offset", "order", "after", "col");

    /** 把查询参数翻译成 where：等值、__gte/__lte/__gt/__lt/__ne、__like（包含）、__in（逗号分隔） */
    private static void filters(Map<String, String> query, Map<String, String> types, StringBuilder where, List<Object> params) {
        for (var e : query.entrySet()) {
            String key = e.getKey();
            if (PAGING.contains(key)) continue;
            String col = key, op = "eq";
            int i = key.lastIndexOf("__");
            if (i > 0 && OPS.contains(key.substring(i + 2))) { col = key.substring(0, i); op = key.substring(i + 2); }
            if (!types.containsKey(col)) throw ApiException.validation("没有这个字段：" + col);
            String t = types.get(col), q = "\"" + col + "\"";
            switch (op) {
                case "eq" -> {
                    String val = validateFilterValue(col, t, e.getValue());
                    String[] dayBounds = dateOnlyTimestampBounds(t, val);
                    if (dayBounds != null) {
                        where.append(" and ").append(q).append(" >= ?::").append(t)
                                .append(" and ").append(q).append(" < ?::").append(t);
                        params.add(dayBounds[0]);
                        params.add(dayBounds[1]);
                    } else {
                        where.append(" and ").append(q).append(" = ?::").append(t);
                        params.add(val);
                    }
                }
                case "ne" -> {
                    String val = validateFilterValue(col, t, e.getValue());
                    String[] dayBounds = dateOnlyTimestampBounds(t, val);
                    if (dayBounds != null) {
                        where.append(" and (").append(q).append(" is null or ").append(q)
                                .append(" < ?::").append(t).append(" or ").append(q)
                                .append(" >= ?::").append(t).append(')');
                        params.add(dayBounds[0]);
                        params.add(dayBounds[1]);
                    } else {
                        where.append(" and ").append(q).append(" is distinct from ?::").append(t);
                        params.add(val);
                    }
                }
                case "gte", "lte", "gt", "lt" -> {
                    String val = validateFilterValue(col, t, e.getValue());
                    String[] dayBounds = dateOnlyTimestampBounds(t, val);
                    if (dayBounds != null) {
                        switch (op) {
                            case "gte" -> { where.append(" and ").append(q).append(" >= ?::").append(t); params.add(dayBounds[0]); }
                            case "lt" -> { where.append(" and ").append(q).append(" < ?::").append(t); params.add(dayBounds[0]); }
                            case "lte" -> { where.append(" and ").append(q).append(" < ?::").append(t); params.add(dayBounds[1]); }
                            case "gt" -> { where.append(" and ").append(q).append(" >= ?::").append(t); params.add(dayBounds[1]); }
                            default -> { }
                        }
                    } else {
                        String sym = Map.of("gte", ">=", "lte", "<=", "gt", ">", "lt", "<").get(op);
                        where.append(" and ").append(q).append(' ').append(sym).append(" ?::").append(t);
                        params.add(val);
                    }
                }
                case "like" -> { where.append(" and ").append(q).append("::text ilike ?"); params.add("%" + e.getValue().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"); }
                case "in" -> {
                    String[] vals = e.getValue().split(",", -1);
                    if (vals.length > 100) throw ApiException.validation("__in 最多 100 个值");
                    where.append(" and ").append(q).append(" in (");
                    for (int k = 0; k < vals.length; k++) {
                        String val = validateFilterValue(col, t, vals[k].trim());
                        where.append(k == 0 ? "" : ", ").append("?::").append(t);
                        params.add(val);
                    }
                    where.append(')');
                }
                default -> { }
            }
        }
    }

    /** 对 timestamp/timestamptz 列传入纯日期 YYYY-MM-DD 时展开为本地整天半开区间 [start, nextDay)，避免 lte/eq 截断到 00:00:00 漏掉当天记录。 */
    private static String[] dateOnlyTimestampBounds(String type, String val) {
        if (val == null || val.length() != 10) return null;
        String norm = type == null ? "" : type.toLowerCase(Locale.ROOT).trim();
        if (!"timestamp".equals(norm) && !"timestamptz".equals(norm)) return null;
        if (!val.matches("\\d{4}-\\d{2}-\\d{2}")) return null;
        java.time.LocalDate ld = java.time.LocalDate.parse(val);
        if ("timestamptz".equals(norm)) {
            java.time.ZoneId zone = java.time.ZoneId.systemDefault();
            return new String[]{
                    ld.atStartOfDay(zone).toOffsetDateTime().toString(),
                    ld.plusDays(1).atStartOfDay(zone).toOffsetDateTime().toString()
            };
        }
        return new String[]{ld.atStartOfDay().toString(), ld.plusDays(1).atStartOfDay().toString()};
    }

    /** 校验筛选参数是否符合 PostgreSQL 列类型，避免非法输入在 SQL 强制类型转换时抛出未捕获 500。 */
    private static String validateFilterValue(String col, String type, String raw) {
        if (raw == null) throw ApiException.validation("筛选字段「" + col + "」的值不能为空");
        String norm = type == null ? "text" : type.toLowerCase(Locale.ROOT).trim();
        if ("text".equals(norm)) return raw;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) throw ApiException.validation("筛选字段「" + col + "」的值不能为空（类型为 " + norm + "）");
        try {
            switch (norm) {
                case "int", "integer" -> Integer.parseInt(trimmed);
                case "bigint" -> Long.parseLong(trimmed);
                case "real", "double precision", "numeric" -> new java.math.BigDecimal(trimmed);
                case "boolean" -> {
                    if (!"true".equalsIgnoreCase(trimmed) && !"false".equalsIgnoreCase(trimmed)) {
                        throw new IllegalArgumentException("bad boolean");
                    }
                }
                case "date" -> java.time.LocalDate.parse(trimmed);
                case "timestamp", "timestamptz" -> {
                    String iso = trimmed.replace(' ', 'T');
                    boolean ok = false;
                    try { java.time.Instant.parse(iso); ok = true; } catch (Exception ignored) { }
                    if (!ok) try { java.time.OffsetDateTime.parse(iso); ok = true; } catch (Exception ignored) { }
                    if (!ok) try { java.time.LocalDateTime.parse(iso); ok = true; } catch (Exception ignored) { }
                    if (!ok) try { java.time.LocalDate.parse(trimmed); ok = true; } catch (Exception ignored) { }
                    if (!ok) throw new IllegalArgumentException("bad timestamp");
                }
                case "jsonb" -> Json.M.readTree(trimmed);
                default -> { }
            }
        } catch (Exception e) {
            throw ApiException.validation("筛选字段「" + col + "」的值格式无效（期望 " + norm + "）：" + trimmed);
        }
        return trimmed;
    }

    private static void scope(String filter, JsonNode policy, CloudPolicy.Who who, StringBuilder where, List<Object> params) {
        if (filter == null) return;
        where.append(" and ").append(filter);
        params.addAll(CloudPolicy.readFilterParams(policy, who));
    }

    /** 列表：{rows, total}；total 是满足条件的总数 */
    public Map<String, Object> list(Cloud c, String table, Map<String, String> query, CloudPolicy.Who who) {
        return listWithCap(c, table, query, who, MAX_ROWS);
    }

    /** 带上限控制的列表查询（供应用 AI 助手内部汇总最多 5000 行，严格保留菜单与行级权限过滤） */
    public Map<String, Object> listWithCap(Cloud c, String table, Map<String, String> query, CloudPolicy.Who who, int maxRows) {
        int cap = Math.max(1, Math.min(maxRows, 5000));
        Map<String, String> safeQuery = query == null ? Map.of() : query;
        var t = table(c.appId(), table, c.published());
        JsonNode policy = policyOf(t);
        Map<String, String> types = columnTypes(t);
        StringBuilder where = new StringBuilder(" where true");
        List<Object> params = new ArrayList<>();
        scope(CloudPolicy.readFilter(policy, who), policy, who, where, params);
        filters(safeQuery, types, where, params);
        String orderRaw = safeQuery.getOrDefault("order", "-id");
        // 支持多列排序：逗号分隔，每列可单独带 '-' 前缀表示倒序（如 "-report_date,line"）；
        // AI 生成的应用常把多列写成逗号串，单列用法与之前完全一致
        List<String> orderCols = new ArrayList<>();
        List<String> orderDirs = new ArrayList<>();
        for (String token : orderRaw.split(",")) {
            String tok = token.trim();
            if (tok.isEmpty()) continue;
            boolean d = tok.startsWith("-");
            String col = d ? tok.substring(1).trim() : tok;
            if (!types.containsKey(col)) throw ApiException.validation("不能按「" + col + "」排序：没有这个字段");
            orderCols.add(col);
            orderDirs.add(d ? "desc" : "asc");
        }
        if (orderCols.isEmpty()) { orderCols.add("id"); orderDirs.add("desc"); }
        String firstCol = orderCols.get(0);
        boolean desc = orderDirs.get(0).equals("desc");
        if (safeQuery.containsKey("after")) {
            String afterVal = validateFilterValue("after", "bigint", safeQuery.get("after"));
            where.append(" and id ").append(desc ? "<" : ">").append(" ?::bigint");
            params.add(afterVal);
        }
        int limit = Math.max(1, Math.min(cap, parseInt(safeQuery.get("limit"), 50)));
        int offset = Math.max(0, parseInt(safeQuery.get("offset"), 0));
        List<Object> p2 = new ArrayList<>(params);
        p2.add(limit);
        p2.add(offset);
        StringBuilder orderBy = new StringBuilder();
        for (int i = 0; i < orderCols.size(); i++)
            orderBy.append(i == 0 ? " order by " : ", ").append("\"").append(orderCols.get(i)).append("\" ").append(orderDirs.get(i));
        if (!firstCol.equals("id")) orderBy.append(", \"id\" desc");
        String countSql = "select count(*) from " + qt(c, table) + where;
        String selectSql = "select * from " + qt(c, table) + where + orderBy + " limit ? offset ?";
        return runCloudQueryWithStatementTimeout(() -> {
            long total = jdbc.sql(countSql).params(params.toArray()).query(Long.class).single();
            List<Map<String, Object>> rows = jdbc.sql(selectSql)
                    .params(p2.toArray()).query((rs, i) -> projectRow(rowToMap(rs), types, c.published())).list();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("rows", rows);
            out.put("total", total);
            if (!rows.isEmpty() && firstCol.equals("id")) out.put("next", rows.get(rows.size() - 1).get("id"));
            return out;
        });
    }

    public long count(Cloud c, String table) {
        table(c.appId(), table, c.published());
        return runCloudQueryWithStatementTimeout(() ->
                jdbc.sql("select count(*) from " + qt(c, table)).query(Long.class).single());
    }

    /** 单条：按菜单与读权限过滤，无权访问表抛 403，看不到他人记录返回空 */
    public Optional<Map<String, Object>> get(Cloud c, String table, long id, CloudPolicy.Who who) {
        var t = table(c.appId(), table, c.published());
        JsonNode policy = policyOf(t);
        Map<String, String> types = columnTypes(t);
        String filter = CloudPolicy.readFilter(policy, who);
        return runCloudQueryWithStatementTimeout(() -> row(c, table, id))
                .filter(r -> filter == null || CloudPolicy.isRowReadable(policy, r, who))
                .map(r -> projectRow(r, types, c.published()));
    }

    /** 一组写操作在一个事务里执行，任何一步失败全部回滚：[{op: insert|update|remove|increment, table, id, row, ...}] */
    @org.springframework.transaction.annotation.Transactional
    public List<Object> transaction(Cloud c, JsonNode ops, CloudPolicy.Who who) {
        if (ops == null || !ops.isArray() || ops.isEmpty()) throw ApiException.validation("事务里没有操作");
        if (ops.size() > 50) throw ApiException.validation("一个事务最多 50 个操作");
        // 整批事务仅计 1 次写入速率配额（与 insertMany 一致），避免 >30 步事务必然在第 31 步触发 30/s 限流回滚
        if (dbQuota != null) dbQuota.checkCloudWriteRateLimit(c.appId(), who != null && who.function());
        applyWriteTimeouts();
        List<Object> out = new ArrayList<>();
        int i = 0;
        for (JsonNode op : ops) {
            i++;
            String table = op.path("table").asText(null);
            long id = op.path("id").asLong(0);
            try {
                switch (op.path("op").asText("")) {
                    case "insert" -> out.add(insertInternal(c, table, op.get("row"), who, false));
                    case "update" -> out.add(updateInternal(c, table, id, op.get("row"), who, false));
                    case "remove" -> { delete(c, table, id, who); out.add(null); }
                    case "increment" -> out.add(increment(c, table, id, op, who));
                    default -> throw ApiException.validation("op 只能是 insert / update / remove / increment");
                }
            } catch (ApiException e) {
                throw new ApiException(e.status(), e.code(), "事务第 " + i + " 步（" + table + "）：" + e.getMessage());
            }
        }
        return out;
    }

    private Optional<Map<String, Object>> row(Cloud c, String table, long id) {
        return jdbc.sql("select * from " + qt(c, table) + " where id = ?").params(id).query((rs, i) -> rowToMap(rs)).optional();
    }

    private volatile int writeLockTimeoutMs = 4000;

    @org.springframework.beans.factory.annotation.Value("${zhiye.cloud.query-statement-timeout-ms:10000}")
    private volatile int queryStatementTimeoutMs = 10_000;

    public void setWriteLockTimeoutMsForTest(int ms) {
        this.writeLockTimeoutMs = Math.max(0, ms);
    }

    public void setQueryStatementTimeoutMsForTest(int ms) {
        this.queryStatementTimeoutMs = Math.max(0, ms);
    }

    private <T> T runCloudQueryWithStatementTimeout(java.util.function.Supplier<T> action) {
        return runCloudQueryWithStatementTimeout(this.queryStatementTimeoutMs, action);
    }

    private <T> T runCloudQueryWithStatementTimeout(int timeoutMs, java.util.function.Supplier<T> action) {
        if (txTemplate == null || timeoutMs <= 0) {
            return action.get();
        }
        return txTemplate.execute(status -> {
            jdbc.sql("set local statement_timeout = '" + timeoutMs + "ms'").update();
            return action.get();
        });
    }

    private void applyWriteTimeouts() {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            return;
        }
        int lockMs = this.writeLockTimeoutMs;
        int stmtMs = this.queryStatementTimeoutMs;
        if (lockMs > 0) {
            jdbc.sql("set local lock_timeout = '" + lockMs + "ms'").update();
        }
        if (stmtMs > 0) {
            jdbc.sql("set local statement_timeout = '" + stmtMs + "ms'").update();
        }
    }

    private <T> T runCloudWriteWithLockTimeout(java.util.function.Supplier<T> action) {
        int lockMs = this.writeLockTimeoutMs;
        int stmtMs = this.queryStatementTimeoutMs;
        if (txTemplate == null || (lockMs <= 0 && stmtMs <= 0)) {
            return action.get();
        }
        return txTemplate.execute(status -> {
            applyWriteTimeouts();
            return action.get();
        });
    }

    public Map<String, Object> insert(Cloud c, String table, JsonNode body, CloudPolicy.Who who) {
        return runCloudWriteWithLockTimeout(() -> insertInternal(c, table, body, who, true));
    }

    private Map<String, Object> insertInternal(Cloud c, String table, JsonNode body, CloudPolicy.Who who, boolean checkRateLimit) {
        if (checkRateLimit && dbQuota != null) dbQuota.checkCloudWriteRateLimit(c.appId(), who != null && who.function());
        var t = table(c.appId(), table, c.published());
        JsonNode policy = policyOf(t);
        CloudPolicy.checkInsert(policy, who);
        return insertChecked(c, table, t, policy, body, who, false);
    }

    private Map<String, Object> insertChecked(Cloud c, String table, Map<String, Object> t, JsonNode policy, JsonNode body, CloudPolicy.Who who, boolean batchPrechecked) {
        Map<String, Object> data = cleanData(t, body);
        Map<String, String> types = columnTypes(t);
        CloudPolicy.TablePolicy tp = CloudPolicy.TablePolicy.fromJson(policy);
        if (tp.hasCustomOwnerField() && who != null && !who.anonymous() && !who.consoleAdmin() && !who.function() && who.loginName() != null) {
            String of = tp.effectiveOwnerColumn();
            Object existing = data.get(of);
            boolean blank = existing == null || String.valueOf(existing).isBlank();
            boolean enforceOwn = !who.admin() && ("own".equals(tp.preset()) || "own_admin_read".equals(tp.preset()));
            if (blank || enforceOwn) {
                data.put(of, who.loginName());
            }
        }
        if (data.isEmpty()) throw ApiException.validation("没有要写入的字段");
        long rowBytes = dbQuota != null ? dbQuota.checkRowPayloadSize(body, data) : 0L;
        if (dbQuota != null && !batchPrechecked) {
            dbQuota.checkCloudWriteAllowed(c.appId(), c.schema(), table, 1L, rowBytes);
        }
        CloudPolicy.checkFields(policy, data, true);
        CloudPolicy.checkInitialState(policy, data);
        checkUnique(c, table, policy, data, types, null);
        StringBuilder cols = new StringBuilder();
        StringBuilder marks = new StringBuilder();
        List<Object> params = new ArrayList<>();
        for (var e : data.entrySet()) {
            if (cols.length() > 0) { cols.append(", "); marks.append(", "); }
            cols.append("\"").append(e.getKey()).append("\"");
            marks.append("?::").append(types.get(e.getKey()));
            params.add(e.getValue());
        }
        if (who != null && !who.anonymous()) {
            cols.append(", created_by, created_by_name, updated_by");
            marks.append(", ?, ?, ?");
            params.add(who.userId());
            params.add(who.name() == null ? who.loginName() : who.name());
            params.add(who.actor());
        } else if (who != null && who.function()) {
            cols.append(", updated_by");
            marks.append(", ?");
            params.add(who.actor());
        }
        List<Map<String, Object>> rows = jdbc.sql("insert into " + qt(c, table) + " (" + cols + ") values (" + marks + ") returning *")
                .params(params.toArray()).query((rs, i) -> projectRow(rowToMap(rs), types, c.published())).list();
        Map<String, Object> inserted = rows.get(0);
        if (automationTriggers != null) automationTriggers.onCloudRowEvent(c.appId(), table, "db_insert", inserted);
        return inserted;
    }

    /** 值和列类型对不上（SQLState 22/23）、数据恢复锁冲突（55P03/40P01/40001/57014）：转成清晰状态码与中文说明 */
    public static ApiException badValue(org.springframework.dao.DataAccessException e) {
        Throwable root = e.getMostSpecificCause();
        String state = root instanceof java.sql.SQLException se ? se.getSQLState() : null;
        if (state == null) return null;
        if ("55P03".equals(state)) {
            return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "CLOUD_DATA_RESTORING",
                    "系统正在恢复业务数据，为防止记录丢失已暂缓本次写入，请稍后重试");
        }
        if ("40P01".equals(state) || "40001".equals(state)) {
            return new ApiException(HttpStatus.CONFLICT, "CLOUD_CONCURRENT_CONFLICT",
                    "数据并发修改冲突，请稍后重试");
        }
        if ("57014".equals(state)) {
            return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "CLOUD_BUSY",
                    "数据库操作超时，请稍后重试");
        }
        if (!(state.startsWith("22") || state.startsWith("23"))) return null;
        String msg = root.getMessage() == null ? "" : root.getMessage().replaceFirst("(?s)^ERROR:\\s*", "").split("\n")[0];
        return new ApiException(HttpStatus.BAD_REQUEST, "CLOUD_BAD_VALUE", "数据格式不对：" + msg);
    }

    /** 控制台导入：一次最多 5000 行，任何一行不合规则整批不写 */
    @org.springframework.transaction.annotation.Transactional
    public int insertMany(Cloud c, String table, JsonNode rows, CloudPolicy.Who who) {
        if (rows == null || !rows.isArray() || rows.isEmpty()) throw ApiException.validation("没有要导入的数据");
        if (rows.size() > 5000) throw ApiException.validation("一次最多导入 5000 行");
        if (dbQuota != null) dbQuota.checkCloudWriteRateLimit(c.appId(), who != null && who.function());
        applyWriteTimeouts();
        var t = table(c.appId(), table, c.published());
        JsonNode policy = policyOf(t);
        CloudPolicy.checkInsert(policy, who);
        if (dbQuota != null) {
            long estBatchBytes = Json.write(rows).getBytes(StandardCharsets.UTF_8).length;
            dbQuota.checkCloudWriteAllowed(c.appId(), c.schema(), table, rows.size(), estBatchBytes);
        }
        int n = 0;
        for (JsonNode r : rows) {
            try {
                insertChecked(c, table, t, policy, r, who, true);
            } catch (ApiException e) {
                throw ApiException.validation("第 " + (n + 1) + " 行：" + e.getMessage());
            } catch (org.springframework.dao.DataAccessException e) {
                ApiException bad = badValue(e);
                if (bad == null) throw e;
                if (bad.status().is5xxServerError()) throw bad;
                throw ApiException.validation("第 " + (n + 1) + " 行：" + bad.getMessage());
            }
            n++;
        }
        return n;
    }

    public Map<String, Object> update(Cloud c, String table, long id, JsonNode body, CloudPolicy.Who who) {
        return runCloudWriteWithLockTimeout(() -> updateInternal(c, table, id, body, who, true));
    }

    private Map<String, Object> updateInternal(Cloud c, String table, long id, JsonNode body, CloudPolicy.Who who, boolean checkRateLimit) {
        if (checkRateLimit && dbQuota != null) dbQuota.checkCloudWriteRateLimit(c.appId(), who != null && who.function());
        var t = table(c.appId(), table, c.published());
        JsonNode policy = policyOf(t);
        String filter = CloudPolicy.writeFilter(policy, who);
        Map<String, Object> data = cleanData(t, body);
        Map<String, String> types = columnTypes(t);
        if (data.isEmpty()) throw ApiException.validation("没有要更新的字段");
        CloudPolicy.TablePolicy tp = CloudPolicy.TablePolicy.fromJson(policy);
        if (dbQuota != null) {
            long rowBytes = dbQuota.checkRowPayloadSize(body, data);
            dbQuota.checkCloudWriteAllowed(c.appId(), c.schema(), table, 0L, rowBytes);
        }
        Map<String, Object> before = row(c, table, id).orElseThrow(() -> ApiException.notFound("这条记录"));
        if (filter != null && !CloudPolicy.isRowUpdatable(policy, before, who)) {
            throw CloudPolicy.denied(tp.hasAssigneeField() ? "只能修改自己创建或指派给自己的记录" : "只能修改自己创建的记录");
        }
        if (tp.hasCustomOwnerField() && who != null && !who.anonymous() && !who.consoleAdmin() && !who.function() && !who.admin()
                && ("own".equals(tp.preset()) || "own_admin_read".equals(tp.preset()))) {
            String of = tp.effectiveOwnerColumn();
            if (data.containsKey(of)) {
                Object prevOwner = before.get(of);
                Object nextOwner = data.get(of);
                boolean unchanged = prevOwner != null && nextOwner != null
                        && String.valueOf(nextOwner).equalsIgnoreCase(String.valueOf(prevOwner));
                boolean selfFillFromNull = prevOwner == null && nextOwner != null
                        && who.loginName() != null && String.valueOf(nextOwner).equalsIgnoreCase(who.loginName());
                if (!unchanged && !selfFillFromNull) {
                    throw CloudPolicy.denied("不能修改记录归属人");
                }
            }
        }
        CloudPolicy.checkFields(policy, data, false);
        CloudPolicy.checkTransitions(policy, before, data, who);
        checkUnique(c, table, policy, data, types, id);
        StringBuilder set = new StringBuilder();
        List<Object> params = new ArrayList<>();
        for (var e : data.entrySet()) {
            if (set.length() > 0) set.append(", ");
            set.append("\"").append(e.getKey()).append("\" = ?::").append(types.get(e.getKey()));
            params.add(e.getValue());
        }
        set.append(", updated_at = now(), updated_by = ?");
        params.add(who == null ? null : who.actor());
        params.add(id);
        List<Map<String, Object>> rows = jdbc.sql("update " + qt(c, table) + " set " + set + " where id = ? returning *")
                .params(params.toArray()).query((rs, i) -> projectRow(rowToMap(rs), types, c.published())).list();
        if (rows.isEmpty()) throw ApiException.notFound("这条记录");
        Map<String, Object> updated = rows.get(0);
        if (automationTriggers != null) automationTriggers.onCloudRowEvent(c.appId(), table, "db_update", updated);
        return updated;
    }

    public void delete(Cloud c, String table, long id, CloudPolicy.Who who) {
        runCloudWriteWithLockTimeout(() -> {
            deleteInternal(c, table, id, who);
            return null;
        });
    }

    private void deleteInternal(Cloud c, String table, long id, CloudPolicy.Who who) {
        var t = table(c.appId(), table, c.published());
        JsonNode policy = policyOf(t);
        String filter = CloudPolicy.writeFilter(policy, who);
        Map<String, Object> before = row(c, table, id).orElseThrow(() -> ApiException.notFound("这条记录"));
        if (filter != null && !CloudPolicy.isRowOwner(policy, before, who)) throw CloudPolicy.denied("只能删除自己创建的记录");
        jdbc.sql("delete from " + qt(c, table) + " where id = ?").params(id).update();
        if (dbQuota != null) dbQuota.onCloudDataDeleted(c.appId(), c.schema(), table);
    }

    /** 原子加减：set col = col + delta，可选 min / max，越界时不改并报错（库存扣减不会扣成负数） */
    public Map<String, Object> increment(Cloud c, String table, long id, JsonNode body, CloudPolicy.Who who) {
        return runCloudWriteWithLockTimeout(() -> incrementInternal(c, table, id, body, who));
    }

    private Map<String, Object> incrementInternal(Cloud c, String table, long id, JsonNode body, CloudPolicy.Who who) {
        var t = table(c.appId(), table, c.published());
        JsonNode policy = policyOf(t);
        String filter = CloudPolicy.writeFilter(policy, who);
        Map<String, String> types = columnTypes(t);
        String col = body == null ? null : body.path("column").asText(null);
        if (col == null || !types.containsKey(col) || SYSTEM_COLUMNS.contains(col)) throw ApiException.validation("没有这个字段：" + col);
        if (!Set.of("int", "bigint", "real", "double precision", "numeric").contains(types.get(col))) throw ApiException.validation("「" + col + "」不是数字字段");
        JsonNode d = body.get("delta");
        if (d == null || !d.isNumber()) throw ApiException.validation("delta 要是数字");
        StringBuilder where = new StringBuilder(" where id = ?");
        List<Object> params = new ArrayList<>();
        String q = "\"" + col + "\"";
        params.add(d.asText());
        params.add(id);
        if (filter != null) { where.append(" and ").append(filter); params.addAll(CloudPolicy.writeFilterParams(policy, who)); }
        if (body.hasNonNull("min")) {
            JsonNode minNode = body.get("min");
            if (!minNode.isNumber()) throw ApiException.validation("min 要是数字");
            where.append(" and coalesce(").append(q).append(", 0) + ?::numeric >= ?::numeric");
            params.add(d.asText());
            params.add(minNode.asText());
        }
        if (body.hasNonNull("max")) {
            JsonNode maxNode = body.get("max");
            if (!maxNode.isNumber()) throw ApiException.validation("max 要是数字");
            where.append(" and coalesce(").append(q).append(", 0) + ?::numeric <= ?::numeric");
            params.add(d.asText());
            params.add(maxNode.asText());
        }
        List<Map<String, Object>> rows = jdbc.sql("update " + qt(c, table) + " set " + q + " = coalesce(" + q + ", 0) + ?::" + types.get(col)
                        + ", updated_at = now()" + where + " returning *")
                .params(params.toArray()).query((rs, i) -> projectRow(rowToMap(rs), types, c.published())).list();
        if (!rows.isEmpty()) return rows.get(0);
        Map<String, Object> before = row(c, table, id).orElseThrow(() -> ApiException.notFound("这条记录"));
        if (filter != null && !CloudPolicy.isRowUpdatable(policy, before, who)) {
            CloudPolicy.TablePolicy tp = CloudPolicy.TablePolicy.fromJson(policy);
            throw CloudPolicy.denied(tp.hasAssigneeField() ? "只能修改自己创建或指派给自己的记录" : "只能修改自己创建的记录");
        }
        throw ApiException.validation("「" + col + "」现在是 " + before.get(col) + "，" + (d.asDouble() < 0 ? "再减就低于下限 " + body.path("min").asText() : "再加就超过上限 " + body.path("max").asText()));
    }

    private static final Map<String, String> DATE_GROUP_FORMATS = Map.of(
            "day", "YYYY-MM-DD",
            "week", "IYYY-\"W\"IW",
            "month", "YYYY-MM",
            "quarter", "YYYY-\"Q\"Q",
            "year", "YYYY"
    );

    /**
     * 聚合：{groupBy:[列], dateGroupBy:{列:"month"|"day"|"week"|"quarter"} 或 {column, unit, alias?},
     * count:true, sum:[列], avg:[列], min:[列], max:[列], where:{同 list 的过滤}}，在数据库里算
     */
    public List<Map<String, Object>> aggregate(Cloud c, String table, JsonNode spec, CloudPolicy.Who who) {
        var t = table(c.appId(), table, c.published());
        JsonNode policy = policyOf(t);
        Map<String, String> types = columnTypes(t);
        StringBuilder where = new StringBuilder(" where true");
        List<Object> params = new ArrayList<>();
        scope(CloudPolicy.readFilter(policy, who), policy, who, where, params);
        Map<String, String> w = new LinkedHashMap<>();
        if (spec != null && spec.path("where").isObject()) {
            spec.get("where").fields().forEachRemaining(e -> {
                JsonNode v = e.getValue();
                if (v == null || v.isNull()) return;
                if (v.isArray()) {
                    List<String> parts = new ArrayList<>();
                    for (JsonNode item : v) {
                        if (item != null && !item.isNull()) parts.add(item.asText());
                    }
                    w.put(e.getKey(), String.join(",", parts));
                } else {
                    w.put(e.getKey(), v.asText());
                }
            });
        }
        filters(w, types, where, params);
        List<String> select = new ArrayList<>(), group = new ArrayList<>();
        Set<String> usedAliases = new HashSet<>();
        if (spec != null && spec.path("groupBy").isArray()) for (JsonNode g : spec.get("groupBy")) {
            String col = g.asText();
            if (!types.containsKey(col)) throw ApiException.validation("没有这个字段：" + col);
            select.add("\"" + col + "\"");
            group.add("\"" + col + "\"");
            usedAliases.add(col);
        }
        if (spec != null && spec.has("dateGroupBy") && !spec.get("dateGroupBy").isNull()) {
            JsonNode dgb = spec.get("dateGroupBy");
            if (dgb.isObject()) {
                boolean hasColKey = (dgb.has("column") && dgb.get("column").isTextual())
                        || (dgb.has("field") && dgb.get("field").isTextual());
                boolean hasUnitKey = dgb.has("unit") || dgb.has("granularity") || dgb.has("by") || dgb.has("grain");
                if (hasColKey && hasUnitKey) {
                    String col = (dgb.has("column") && dgb.get("column").isTextual()
                            ? dgb.get("column") : dgb.get("field")).asText().trim();
                    String unit = dgb.has("unit") ? dgb.get("unit").asText("")
                            : dgb.has("grain") ? dgb.get("grain").asText("")
                            : dgb.has("granularity") ? dgb.get("granularity").asText("")
                            : dgb.path("by").asText("");
                    String alias = dgb.hasNonNull("alias") ? dgb.get("alias").asText("").trim() : null;
                    addDateGroupBy(col, unit, alias, types, select, group, usedAliases);
                } else {
                    var it = dgb.fields();
                    while (it.hasNext()) {
                        var e = it.next();
                        addDateGroupBy(e.getKey(), e.getValue().asText(""), null, types, select, group, usedAliases);
                    }
                }
            } else if (dgb.isArray()) {
                for (JsonNode item : dgb) {
                    if (!item.isObject()) throw ApiException.validation("dateGroupBy 每一项要是一个对象");
                    String col = (item.has("column") && item.get("column").isTextual()
                            ? item.get("column") : item.path("field")).asText("").trim();
                    String unit = item.has("unit") ? item.get("unit").asText("")
                            : item.has("grain") ? item.get("grain").asText("")
                            : item.has("granularity") ? item.get("granularity").asText("")
                            : item.path("by").asText("");
                    String alias = item.hasNonNull("alias") ? item.get("alias").asText("").trim() : null;
                    addDateGroupBy(col, unit, alias, types, select, group, usedAliases);
                }
            } else {
                throw ApiException.validation("dateGroupBy 需要是对象或数组，例如 {\"report_date\":\"month\"}");
            }
        }
        if (spec == null || spec.path("count").asBoolean(true)) select.add("count(*) as count");
        for (String fn : List.of("sum", "avg", "min", "max")) {
            if (spec == null || !spec.path(fn).isArray()) continue;
            for (JsonNode x : spec.get(fn)) {
                String col = x.asText();
                if (!types.containsKey(col)) throw ApiException.validation("没有这个字段：" + col);
                if (!fn.equals("min") && !fn.equals("max") && !Set.of("int", "bigint", "real", "double precision", "numeric").contains(types.get(col)))
                    throw ApiException.validation("「" + col + "」不是数字字段，不能 " + fn);
                select.add(fn + "(\"" + col + "\") as \"" + fn + "_" + col + "\"");
            }
        }
        if (select.size() > 30 || group.size() > 5) throw ApiException.validation("聚合的字段太多");
        String sql = "select " + String.join(", ", select) + " from " + qt(c, table) + where
                + (group.isEmpty() ? "" : " group by " + String.join(", ", group) + " order by " + String.join(", ", group)) + " limit 1000";
        return runCloudQueryWithStatementTimeout(() ->
                jdbc.sql(sql).params(params.toArray()).query((rs, i) -> rowToMap(rs)).list());
    }

    private static void addDateGroupBy(String col, String unitRaw, String aliasRaw, Map<String, String> types,
                                       List<String> select, List<String> group, Set<String> usedAliases) {
        if (col == null || !types.containsKey(col)) throw ApiException.validation("没有这个字段：" + col);
        String colType = types.get(col);
        if (!Set.of("date", "timestamp", "timestamptz").contains(colType)) {
            throw ApiException.validation("「" + col + "」不是日期/时间字段，不能按日期粒度分组");
        }
        String unit = unitRaw == null ? "" : unitRaw.trim().toLowerCase(Locale.ROOT);
        String fmt = DATE_GROUP_FORMATS.get(unit);
        if (fmt == null) {
            throw ApiException.validation("dateGroupBy 粒度只支持 day / week / month / quarter / year");
        }
        String alias = (aliasRaw != null && !aliasRaw.isBlank())
                ? aliasRaw
                : (usedAliases.contains(col) ? col + "_" + unit : col);
        checkName(alias);
        usedAliases.add(alias);
        String expr = "to_char(\"" + col + "\", '" + fmt + "')";
        select.add(expr + " as \"" + alias + "\"");
        group.add(expr);
    }

    private void checkUnique(Cloud c, String table, JsonNode policy, Map<String, Object> data, Map<String, String> types, Long selfId) {
        for (String col : CloudPolicy.uniqueFields(policy)) {
            if (!data.containsKey(col) || data.get(col) == null) continue;
            List<Object> p = new ArrayList<>(List.of(data.get(col)));
            String sql = "select count(*) from " + qt(c, table) + " where \"" + col + "\" = ?::" + types.get(col);
            if (selfId != null) { sql += " and id <> ?"; p.add(selfId); }
            if (jdbc.sql(sql).params(p.toArray()).query(Long.class).single() > 0)
                throw ApiException.validation("「" + col + "」为「" + data.get(col) + "」的记录已经存在");
        }
    }

    /** 控制台「清空数据」：使用 TRUNCATE 立刻释放底层磁盘页并触发容量缓存刷新，便于超限应用自助恢复 */
    public long clear(Cloud c, String table) {
        table(c.appId(), table);
        long deleted = runCloudWriteWithLockTimeout(() -> {
            Long cnt = jdbc.sql("select count(*) from " + qt(c, table)).query(Long.class).single();
            long d = cnt == null ? 0L : cnt;
            jdbc.sql("truncate table " + qt(c, table)).update();
            return d;
        });
        if (dbQuota != null) dbQuota.onCloudDataDeleted(c.appId(), c.schema(), table);
        return deleted;
    }

    /** 控制台切换预设（之后 AI 改 policies.json 里同一张表的预设时才会被覆盖） */
    public void setPreset(String appId, String table, String preset) {
        if (!CloudPolicy.PRESETS.containsKey(preset)) throw ApiException.validation("没有这个权限预设：" + preset);
        var t = table(appId, table);
        com.fasterxml.jackson.databind.node.ObjectNode p = policyOf(t) instanceof com.fasterxml.jackson.databind.node.ObjectNode o ? o.deepCopy() : Json.obj();
        p.put("preset", preset);
        jdbc.sql("update app_cloud_table set policy = ?::jsonb where app_id = ? and name = ?").params(Json.write(p), appId, table).update();
        invalidateMetaCache(appId);
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (Exception e) { return def; }
    }

    /** 表的列名集合（含系统列）；columns 从 jsonb 读出来是 JsonNode，不是 Map */
    private static Set<String> columns(Map<String, Object> t) {
        return columnTypes(t).keySet();
    }

    /** 列名 → 类型（白名单里的类型，可以直接拼进 ?::type）；参数都按字符串绑定，靠类型转换写进 int/date 等列 */
    private static Map<String, String> columnTypes(Map<String, Object> t) {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("id", "bigint");
        Object raw = t.get("columns");
        if (raw instanceof java.util.Map<?, ?> m) {
            for (var e : m.entrySet()) out.put(String.valueOf(e.getKey()), castType(String.valueOf(e.getValue())));
        } else if (raw instanceof JsonNode n && n.isObject()) {
            n.fields().forEachRemaining(e -> out.put(e.getKey(), castType(e.getValue().asText())));
        }
        out.put("created_at", "timestamptz");
        out.put("updated_at", "timestamptz");
        out.put("created_by", "text");
        out.put("created_by_name", "text");
        out.put("updated_by", "text");
        return out;
    }

    private static String castType(String type) {
        String n = normalizeType(type == null ? "" : type);
        return n == null ? "text" : n;
    }

    private static Map<String, Object> cleanData(Map<String, Object> t, JsonNode body) {
        if (body == null || !body.isObject()) throw ApiException.validation("请求体要是一个 JSON 对象");
        Set<String> cols = columns(t);
        Map<String, Object> out = new LinkedHashMap<>();
        body.fields().forEachRemaining(e -> {
            String k = e.getKey();
            if (SYSTEM_COLUMNS.contains(k)) return;
            if (!cols.contains(k)) throw ApiException.validation("没有这个字段：" + k);
            out.put(k, e.getValue().isNull() ? null : e.getValue().isObject() || e.getValue().isArray() ? Json.write(e.getValue()) : e.getValue().asText());
        });
        return out;
    }

    private static Map<String, Object> rowToMap(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        var md = rs.getMetaData();
        for (int i = 1; i <= md.getColumnCount(); i++) {
            String name = md.getColumnLabel(i);
            Object v = rs.getObject(i);
            if (v instanceof java.sql.Timestamp ts) v = ts.toInstant().toString();
            else if (v instanceof java.sql.Date d) v = d.toLocalDate().toString();
            if (v != null && v.getClass().getName().equals("org.postgresql.util.PGobject")) {
                String sv = String.valueOf(v);
                if (sv.startsWith("{") || sv.startsWith("[")) v = Json.read(sv);
            }
            m.put(name, v);
        }
        return m;
    }

    // ---------- 存储 ----------

    public static final int MAX_STORAGE_FILE_BYTES = 10 * 1024 * 1024;
    public static final int MAX_STORAGE_FILES_PER_APP = 200;

    public Map<String, Object> putFile(Cloud c, String path, byte[] data) throws java.io.IOException {
        return putFile(c, path, data, "/cloud/" + c.appId());
    }

    public Map<String, Object> putFile(Cloud c, String path, byte[] data, String basePrefix) throws java.io.IOException {
        String p = safePath(path);
        checkUploadExtension(p);
        byte[] bytes = data == null ? new byte[0] : data;
        if (bytes.length > MAX_STORAGE_FILE_BYTES) throw ApiException.validation("单个文件最多 10 MB");
        String key = c.storagePrefix() + p;
        if (!store.exists(key)) {
            List<String> existing = store.list(c.storagePrefix());
            if (existing.size() >= MAX_STORAGE_FILES_PER_APP) {
                throw new ApiException(HttpStatus.CONFLICT, "STORAGE_QUOTA_EXCEEDED",
                        "单应用云存储最多保存 " + MAX_STORAGE_FILES_PER_APP + " 个文件，请先清理无用文件后再上传");
            }
        }
        store.put(key, bytes);
        String encoded = java.net.URLEncoder.encode(p, StandardCharsets.UTF_8).replace("+", "%20");
        String url = (basePrefix == null ? "/cloud/" + c.appId() : basePrefix) + "/storage?path=" + encoded;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("path", p);
        out.put("size", bytes.length);
        out.put("url", url);
        out.put("contentType", guessContentType(p));
        if (com.tcl.csot.zhiye.util.EncryptedDocs.isEncryptedContainer(bytes)) {
            out.put("encrypted", true);
            out.put("encryptedHint", com.tcl.csot.zhiye.util.EncryptedDocs.storageEncryptedHint(p));
        }
        return out;
    }

    public Optional<byte[]> readFile(Cloud c, String path) throws java.io.IOException {
        return store.getBytes(c.storagePrefix() + safePath(path));
    }

    public List<String> listFiles(Cloud c) throws java.io.IOException {
        return store.list(c.storagePrefix()).stream().map(k -> k.substring(c.storagePrefix().length())).toList();
    }

    public void deleteFile(Cloud c, String path) throws java.io.IOException {
        store.delete(c.storagePrefix() + safePath(path));
    }

    public static String guessContentType(String path) {
        String lower = path == null ? "" : path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".csv")) return "text/csv; charset=utf-8";
        if (lower.endsWith(".json")) return "application/json; charset=utf-8";
        if (lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".log")) return "text/plain; charset=utf-8";
        if (lower.endsWith(".xlsx")) return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        if (lower.endsWith(".docx")) return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        if (lower.endsWith(".zip")) return "application/zip";
        return "application/octet-stream";
    }

    public static boolean requiresAttachmentDisposition(String path) {
        String lower = path == null ? "" : path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".svg")
                || lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".xml");
    }

    private static void checkUploadExtension(String safePath) {
        int slash = safePath.lastIndexOf('/');
        String filename = slash >= 0 ? safePath.substring(slash + 1) : safePath;
        int dot = filename.lastIndexOf('.');
        if (dot >= 0 && dot < filename.length() - 1) {
            String ext = filename.substring(dot + 1).toLowerCase(Locale.ROOT);
            if (BLOCKED_UPLOAD_EXTENSIONS.contains(ext)) {
                throw ApiException.validation("不支持上传该类型的文件：" + ext);
            }
        }
    }

    private static String safePath(String path) {
        if (path == null || path.isBlank()) throw ApiException.validation("缺少文件路径");
        String p = path.replace('\\', '/').trim();
        if (p.startsWith("/") || p.endsWith("/") || p.contains("..") || p.contains("//"))
            throw ApiException.validation("路径只能是相对路径，不能含 .. 或空目录段");
        for (int i = 0; i < p.length(); i++) {
            char ch = p.charAt(i);
            if (ch < 0x20 || ch == 0x7f) throw ApiException.validation("文件路径包含非法控制字符");
        }
        if (p.length() > 200) throw ApiException.validation("路径过长");
        return p;
    }
}