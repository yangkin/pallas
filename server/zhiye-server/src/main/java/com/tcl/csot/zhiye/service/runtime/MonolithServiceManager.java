package com.tcl.csot.zhiye.service.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.config.ServiceRuntimeProperties;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.entity.VersionRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.util.Db;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.util.LogRedactor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * 单体后端应用托管核心编排服务（覆盖一期 + 二期全能力）：
 * - Python / Node.js / Java / Go / Dockerfile / 前后端一体自动探测与标准 Dockerfile 生成
 * - 部署、启停、重启、休眠（Scale-to-Zero）、按需透明唤醒
 * - 密文环境变量管理（AES-256-GCM）
 * - 独立 PostgreSQL Schema 自动分配（DATABASE_URL / JDBC_DATABASE_URL）与 /data 持久化卷配置
 * - 闲置自动休眠定时回收与发布流水日志
 */
@Service
public class MonolithServiceManager {
    private static final Logger log = LoggerFactory.getLogger(MonolithServiceManager.class);
    private static final Pattern ENV_KEY_RE = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,63}$");
    private static final Set<String> RESERVED_ENV = Set.of(
            "PORT", "SERVER_PORT", "HOST", "DATA_DIR", "STATIC_DIR",
            "ZHIYE_CONNECTOR_API", "ZHIYE_CONNECTOR_TOKEN", "ZHIYE_FEISHU_BOT_ID",
            "ZHIYE_STORAGE_API", "ZHIYE_STORAGE_TOKEN");

    public record ServiceRow(
            String appId, String runtime, String framework, String frontendDir, String backendDir,
            String buildCmd, String startCmd, int port, String healthPath, int memoryMb, int cpuMillicores,
            int idleSleepMin, boolean pgEnabled, String pgSchema, String pgRole, String pgPasswordEnc,
            boolean pvcEnabled, int pvcSizeGi, String status, String desiredVersionId, String runningVersionId,
            String imageRef, String endpointUrl, Instant lastAccessAt, Instant lastStartedAt,
            String lastError, String buildLog, Instant createdAt, Instant updatedAt,
            String previewVersionId, String previewEndpointUrl, String previewStatus
    ) {
        static ServiceRow map(ResultSet rs, int i) throws SQLException {
            return new ServiceRow(
                    rs.getString("app_id"), rs.getString("runtime"), rs.getString("framework"),
                    rs.getString("frontend_dir"), rs.getString("backend_dir"), rs.getString("build_cmd"),
                    rs.getString("start_cmd"), rs.getInt("port"), rs.getString("health_path"),
                    rs.getInt("memory_mb"), rs.getInt("cpu_millicores"), rs.getInt("idle_sleep_min"),
                    rs.getBoolean("pg_enabled"), rs.getString("pg_schema"), rs.getString("pg_role"),
                    rs.getString("pg_password_enc"), rs.getBoolean("pvc_enabled"), rs.getInt("pvc_size_gi"),
                    rs.getString("status"), rs.getString("desired_version_id"), rs.getString("running_version_id"),
                    rs.getString("image_ref"), rs.getString("endpoint_url"), Db.ts(rs, "last_access_at"),
                    Db.ts(rs, "last_started_at"), rs.getString("last_error"), rs.getString("build_log"),
                    Db.ts(rs, "created_at"), Db.ts(rs, "updated_at"),
                    rs.getString("preview_version_id"), rs.getString("preview_endpoint_url"), rs.getString("preview_status"));
        }
    }

    private final JdbcClient jdbc;
    private final AppRepository apps;
    private final VersionRepository versions;
    private final GitService git;
    private final ServiceRuntimeProvider provider;
    private final ServiceDatabaseService dbService;
    private final ServiceCrypto crypto;
    private final ServiceRuntimeProperties props;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.ops.PlatformLogService platformLogs;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DeployDiagnosisService diagnosisService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DeployLogBroadcaster deployLogBroadcaster;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.connector.EnterpriseConnectorService enterpriseConnectors;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.cloud.AppStorageService appStorage;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.util.ServerPort serverPort;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.core.env.Environment springEnv;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.tcl.csot.zhiye.service.app.AppService appService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.tcl.csot.zhiye.service.app.ReleaseSnapshotService releaseSnapshots;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.transaction.PlatformTransactionManager transactionManager;
    private volatile Boolean siteOnlyOverride;
    private volatile long statusCacheTtlMs = 5000L;
    private record CachedState(Boolean running, ServiceRuntimeProvider.WorkloadState workloadState, long expiresAtMs) {}
    private final ConcurrentHashMap<String, CachedState> runtimeStateCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> runtimeProbeLocks = new ConcurrentHashMap<>();
    private final java.net.http.HttpClient internalHttp = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(5))
            .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
            .build();
    private final ConcurrentHashMap<String, ReentrantLock> appLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> lastTouchMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> lastPreviewTouchMs = new ConcurrentHashMap<>();

    public MonolithServiceManager(JdbcClient jdbc, AppRepository apps, VersionRepository versions, GitService git,
                                  ServiceRuntimeProvider provider, ServiceDatabaseService dbService,
                                  ServiceCrypto crypto, ServiceRuntimeProperties props) {
        this.jdbc = jdbc;
        this.apps = apps;
        this.versions = versions;
        this.git = git;
        this.provider = provider;
        this.dbService = dbService;
        this.crypto = crypto;
        this.props = props;
    }

    /** 仅用于测试中模拟只读 zhiye-site 进程角色。 */
    void setSiteOnlyOverride(Boolean siteOnly) {
        this.siteOnlyOverride = siteOnly;
    }

    @org.springframework.beans.factory.annotation.Value("${zhiye.service-runtime.status-cache-ttl-ms:5000}")
    public void setStatusCacheTtlMs(long statusCacheTtlMs) {
        this.statusCacheTtlMs = Math.max(0L, statusCacheTtlMs);
    }

    /** 主动失效指定槽位（live slug 或 slug-prev）的短 TTL 运行状态缓存（部署/启停/休眠/502 时调用）。 */
    public void invalidateRuntimeStatusCache(String slug) {
        if (slug != null && !slug.isBlank()) {
            runtimeStateCache.remove(slug);
        }
    }

    private void invalidateAppStatusCache(String appId, String slug) {
        if (slug != null && !slug.isBlank()) {
            runtimeStateCache.remove(slug);
            runtimeStateCache.remove(previewSlug(slug));
        }
        if (appId != null && !appId.isBlank()) {
            runtimeStateCache.remove(appId);
            runtimeStateCache.remove(previewAppId(appId));
        }
    }

    private static String cacheKey(String targetAppId, String targetSlug) {
        return (targetSlug != null && !targetSlug.isBlank()) ? targetSlug : targetAppId;
    }

    private void putRuntimeStateCache(String targetAppId, String targetSlug, ServiceRuntimeProvider.WorkloadState state) {
        long ttl = this.statusCacheTtlMs;
        String key = cacheKey(targetAppId, targetSlug);
        if (ttl > 0 && key != null && state != null) {
            runtimeStateCache.put(key, new CachedState(state == ServiceRuntimeProvider.WorkloadState.RUNNING, state, System.currentTimeMillis() + ttl));
        }
    }

    private boolean cachedIsRunning(String targetAppId, String targetSlug) {
        long ttl = this.statusCacheTtlMs;
        String key = cacheKey(targetAppId, targetSlug);
        long now = System.currentTimeMillis();
        if (ttl > 0 && key != null) {
            CachedState cached = runtimeStateCache.get(key);
            if (cached != null && now < cached.expiresAtMs() && cached.running() != null) {
                return cached.running();
            }
            // 同槽位单飞合并：缓存冷启动或到期瞬间的高并发请求只触发一次 K8s GET，防止惊群打爆 kube-apiserver
            ReentrantLock probeLock = runtimeProbeLocks.computeIfAbsent(key, k -> new ReentrantLock());
            probeLock.lock();
            try {
                long afterLockNow = System.currentTimeMillis();
                CachedState recheck = runtimeStateCache.get(key);
                if (recheck != null && afterLockNow < recheck.expiresAtMs() && recheck.running() != null) {
                    return recheck.running();
                }
                boolean up = provider.isRunning(targetAppId, targetSlug);
                runtimeStateCache.put(key, new CachedState(up, up ? ServiceRuntimeProvider.WorkloadState.RUNNING : null,
                        System.currentTimeMillis() + ttl));
                return up;
            } finally {
                probeLock.unlock();
            }
        }
        return provider.isRunning(targetAppId, targetSlug);
    }

    private ServiceRuntimeProvider.WorkloadState freshWorkloadState(String targetAppId, String targetSlug) {
        ServiceRuntimeProvider.WorkloadState state = provider.workloadState(targetAppId, targetSlug);
        putRuntimeStateCache(targetAppId, targetSlug, state);
        return state;
    }

    private boolean freshIsRunning(String targetAppId, String targetSlug) {
        boolean up = provider.isRunning(targetAppId, targetSlug);
        long ttl = this.statusCacheTtlMs;
        String key = cacheKey(targetAppId, targetSlug);
        if (ttl > 0 && key != null) {
            runtimeStateCache.put(key, new CachedState(up, up ? ServiceRuntimeProvider.WorkloadState.RUNNING : null, System.currentTimeMillis() + ttl));
        }
        return up;
    }

    /** 当前进程是否为只读站点网关节点（启用了 site Profile 且未启用 api Profile）。 */
    boolean isSiteOnlyProcess() {
        Boolean ov = siteOnlyOverride;
        if (ov != null) return ov;
        if (springEnv == null) return false;
        List<String> profiles = Arrays.asList(springEnv.getActiveProfiles());
        return profiles.contains("site") && !profiles.contains("api");
    }

    public Optional<ServiceRow> find(String appId) {
        return jdbc.sql("select * from app_service where app_id = ?").param(appId).query(ServiceRow::map).optional();
    }

    public Map<String, Object> summaryForApp(String appId) {
        return find(appId).map(s -> {
            AppRow app = apps.findById(appId).orElse(null);
            boolean liveReady = app != null && cachedIsRunning(app.id(), app.slug());
            boolean previewReady = app != null && s.previewVersionId() != null
                    && cachedIsRunning(previewAppId(app.id()), previewSlug(app.slug()));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("runtime", s.runtime());
            m.put("framework", s.framework());
            m.put("status", effectiveStatus(s));
            m.put("previewStatus", effectivePreviewStatus(app, s));
            m.put("liveReady", liveReady);
            m.put("previewReady", previewReady);
            m.put("lastError", s.lastError());
            m.put("port", s.port());
            m.put("provider", provider.name());
            m.put("pgEnabled", s.pgEnabled());
            m.put("pvcEnabled", s.pvcEnabled());
            m.put("idleSleepMin", s.idleSleepMin());
            m.put("lastStartedAt", Db.iso(s.lastStartedAt()));
            m.put("lastAccessAt", Db.iso(s.lastAccessAt()));
            return m;
        }).orElse(null);
    }

    /** 导入或新建单体应用版本后初始化配置并立刻构建部署到线上槽位。 */
    public ServiceRow initializeAndDeploy(AppRow app, VersionRow ver) throws Exception {
        ReentrantLock lock = lockFor(app.id());
        lock.lock();
        try {
            ensureInitializedLocked(app, ver);
            ServiceRow row = deployLocked(app, ver);
            clearPreviewSlotLocked(app);
            return row;
        } finally {
            lock.unlock();
        }
    }

    /** 正式发布到线上槽位（Deploy Engine V2）：若预览槽位已构建通过同一版本，自动走 0 重建晋升切流；否则正常构建切流。 */
    public ServiceRow publishDeploy(AppRow app, VersionRow ver) throws Exception {
        ReentrantLock lock = lockFor(app.id());
        lock.lock();
        try {
            ensureInitializedLocked(app, ver);
            ServiceRow row = deployOrPromoteLocked(app, ver);
            clearPreviewSlotLocked(app);
            return row;
        } finally {
            lock.unlock();
        }
    }

    /** 线上回退部署到线上槽位：优先复用指定 releaseId 或同版本预构建产物/镜像（0 重建秒级切流），且保留独立的草稿预览槽位。 */
    public ServiceRow rollbackDeploy(AppRow app, VersionRow ver, String preferredReleaseId) throws Exception {
        ReentrantLock lock = lockFor(app.id());
        lock.lock();
        try {
            ensureInitializedLocked(app, ver);
            Optional<PrebuiltCand> cand = Optional.empty();
            if (preferredReleaseId != null && !preferredReleaseId.isBlank()) {
                cand = findPrebuiltCandidateByReleaseId(app.id(), ver.id(), preferredReleaseId);
            }
            if (cand.isEmpty()) {
                cand = findPrebuiltCandidate(app.id(), ver.id());
            }
            if (cand.isPresent()) {
                PrebuiltCand c = cand.get();
                return deployWithPrebuiltCandidateLocked(app, ver, c.id(), c.imageRef(), c.artifactDir(), "rollback");
            }
            return deployLocked(app, ver);
        } finally {
            lock.unlock();
        }
    }

    /** 当运行时切流已成功但后续数据库指针提交异常时，尽力将线上槽位恢复回原运行版本（首次发布无旧版时直接停服），避免运行态与 published_version_id 漂移。 */
    public void bestEffortRevertLiveDeploy(AppRow app, String previousVersionId) {
        if (app == null || !app.isService()) return;
        if (previousVersionId == null || previousVersionId.isBlank()) {
            bestEffortStopOrphanLiveDeploy(app);
            return;
        }
        try {
            VersionRow prev = versions.find(previousVersionId).filter(v -> v.appId().equals(app.id())).orElse(null);
            if (prev == null) {
                bestEffortStopOrphanLiveDeploy(app);
                return;
            }
            rollbackDeploy(app, prev, null);
        } catch (Exception e) {
            log.warn("发布数据库回滚后自动恢复单体服务旧版本失败 app={} prevVer={}: {}", app.id(), previousVersionId, e.getMessage());
        }
    }

    /** 当首次发布（原无线上版本）在运行态部署后、数据库元数据提交异常时，尽力停止刚启动的孤儿线上实例，防止未发布版本继续对外提供服务。 */
    public void bestEffortStopOrphanLiveDeploy(AppRow app) {
        if (app == null || !app.isService()) return;
        try {
            ReentrantLock lock = lockFor(app.id());
            lock.lock();
            try {
                try {
                    provider.stop(app.id(), app.slug());
                } catch (Exception e) {
                    log.warn("停止孤儿线上单体服务异常 app={}: {}", app.id(), e.getMessage());
                }
                invalidateRuntimeStatusCache(app.slug());
                jdbc.sql("update app_service set status = 'stopped', running_version_id = null, endpoint_url = null, updated_at = now() where app_id = ?")
                        .param(app.id()).update();
                logEvent(true, "SERVICE_REVERT_STOP", app,
                        "首次发布数据库提交失败，已自动停止新启动的线上实例：" + app.name(),
                        null, Map.of("provider", provider.name()));
            } finally {
                lock.unlock();
            }
        } catch (Exception e) {
            log.warn("首次发布数据库回滚后自动停止单体服务失败 app={}: {}", app.id(), e.getMessage());
        }
    }

    /** 手动一键将已验证的预览槽位晋升至线上（0 重建零停机切流，并同步更新统一发布状态 published_version_id / deployment / app_release_snapshot）。 */
    public Map<String, Object> promotePreview(String ws, String appId) throws Exception {
        return promotePreview(ws, appId, null);
    }

    public Map<String, Object> promotePreview(String ws, String appId, String actor) throws Exception {
        AppRow app = requireServiceApp(ws, appId);
        ServiceRow cur = find(app.id()).orElseThrow(() -> ApiException.notFound("单体服务配置"));
        String prevVid = cur.previewVersionId();
        if (prevVid == null || prevVid.isBlank()) {
            throw ApiException.conflict("NO_PREVIEW_SLOT", "当前没有可晋升的预览槽位版本，请先预览或重新部署");
        }
        VersionRow ver = versions.find(prevVid).filter(v -> v.appId().equals(app.id()))
                .orElseThrow(() -> ApiException.notFound("预览版本"));
        if (appService != null) {
            Map<String, Object> pubRes = appService.publishApproved(
                    ws, appId, ver.id(), null, null, "promote", actor, "预览槽位零重建晋升上线");
            Map<String, Object> view = statusView(ws, appId);
            view.put("siteUrl", pubRes.get("siteUrl"));
            view.put("publishedVersionId", pubRes.get("versionId"));
            view.put("releaseSnapshotId", pubRes.get("releaseSnapshotId"));
            view.put("autoBackup", pubRes.get("autoBackup"));
            return view;
        }
        ReentrantLock lock = lockFor(app.id());
        lock.lock();
        try {
            deployOrPromoteLocked(app, ver);
            clearPreviewSlotLocked(app);
        } finally {
            lock.unlock();
        }
        return statusView(ws, appId);
    }

    /** 秒级回滚到历史发布记录：严格复用统一发布/回退规则，拒绝从未正式上线的预览构建（409 VERSION_NOT_PUBLISHED），并同步切换运行服务、published_version_id、权限快照、deployment 与 app_release_snapshot。 */
    public Map<String, Object> rollbackToRelease(String ws, String appId, String releaseId) throws Exception {
        return rollbackToRelease(ws, appId, releaseId, null);
    }

    public Map<String, Object> rollbackToRelease(String ws, String appId, String releaseId, String actor) throws Exception {
        AppRow app = requireServiceApp(ws, appId);
        record RelTarget(String id, String versionId, String status, String imageRef, String artifactDir) {}
        RelTarget rel = jdbc.sql("select id, version_id, status, image_ref, artifact_dir from app_service_release where id = ? and app_id = ?")
                .params(releaseId, app.id())
                .query((rs, i) -> new RelTarget(rs.getString("id"), rs.getString("version_id"),
                        rs.getString("status"), rs.getString("image_ref"), rs.getString("artifact_dir")))
                .optional().orElseThrow(() -> ApiException.notFound("发布记录"));
        if (!"succeeded".equals(rel.status())) {
            throw ApiException.validation("仅支持回滚到构建成功的发布记录（当前状态=" + rel.status() + "）");
        }
        if (rel.versionId() == null || rel.versionId().isBlank()) {
            throw ApiException.validation("该发布记录缺少版本信息，无法回滚");
        }
        VersionRow ver = versions.find(rel.versionId()).filter(v -> v.appId().equals(app.id()))
                .orElseThrow(() -> ApiException.notFound("目标版本"));
        if (!formallyPublishedVersionIds(app.id()).contains(ver.id())) {
            throw new ApiException(HttpStatus.CONFLICT, "VERSION_NOT_PUBLISHED",
                    "V" + ver.number() + " 仅预览构建，尚未正式上线，不能通过回滚直接切到线上；请走右上角「发布」正式上线审批");
        }
        if (appService != null) {
            Map<String, Object> rbRes = appService.rollbackLive(ws, appId, ver.id(), actor, rel.id());
            Map<String, Object> view = statusView(ws, appId);
            view.put("ok", true);
            view.put("publishedVersionId", rbRes.get("publishedVersionId"));
            view.put("publishedVersionNumber", rbRes.get("publishedVersionNumber"));
            view.put("previousPublishedVersionId", rbRes.get("previousPublishedVersionId"));
            view.put("previousPublishedVersionNumber", rbRes.get("previousPublishedVersionNumber"));
            view.put("releaseSnapshotId", rbRes.get("releaseSnapshotId"));
            view.put("restoredFromSnapshot", rbRes.get("restoredFromSnapshot"));
            view.put("autoBackup", rbRes.get("autoBackup"));
            return view;
        }
        ReentrantLock lock = lockFor(app.id());
        lock.lock();
        try {
            deployWithPrebuiltCandidateLocked(app, ver, rel.id(), rel.imageRef(), rel.artifactDir(), "rollback");
        } finally {
            lock.unlock();
        }
        return statusView(ws, appId);
    }

    /** 查询该应用所有曾经正式上线过的版本 ID（app_release_snapshot ∪ deployment，绝不含仅预览构建） */
    public Set<String> formallyPublishedVersionIds(String appId) {
        if (appId == null || appId.isBlank()) return Set.of();
        if (releaseSnapshots != null) {
            return releaseSnapshots.previouslyPublishedVersionIds(appId);
        }
        return new LinkedHashSet<>(jdbc.sql("""
                select distinct version_id from app_release_snapshot where app_id = ?
                union
                select distinct version_id from deployment where app_id = ?
                """).params(appId, appId).query(String.class).list());
    }

    /** 查询单体服务最近 15 条构建/发布记录（含 formallyPublished / isCurrentLive / rollbackable / rollbackBlockedReason） */
    public List<Map<String, Object>> listReleases(String ws, String appId) {
        AppRow app = requireServiceApp(ws, appId);
        ServiceRow s = find(app.id()).orElse(null);
        if (s == null) return List.of();
        return buildReleaseRows(app, s);
    }

    private List<Map<String, Object>> buildReleaseRows(AppRow app, ServiceRow s) {
        Set<String> publishedVerIds = formallyPublishedVersionIds(app.id());
        Map<String, Integer> verNumbers = new HashMap<>();
        jdbc.sql("select id, number from version where app_id = ?").param(app.id()).query(rs -> {
            verNumbers.put(rs.getString(1), rs.getInt(2));
        });
        String currentPubVid = app.publishedVersionId();
        boolean hasLivePublished = currentPubVid != null && !currentPubVid.isBlank();
        String runningVid = s == null ? null : s.runningVersionId();

        return jdbc.sql("""
                select id, version_id, slot, status, image_ref, artifact_dir, duration_ms,
                       promoted_from_release_id, error_category, error, started_at, finished_at
                  from app_service_release
                 where app_id = ?
                 order by started_at desc
                 limit 15
                """)
                .param(app.id()).query((rs, i) -> {
                    Map<String, Object> rm = new LinkedHashMap<>();
                    String st = rs.getString("status");
                    String vid = rs.getString("version_id");
                    String artDir = rs.getString("artifact_dir");
                    boolean hasSnap = artDir != null && !artDir.isBlank() && Files.isDirectory(Path.of(artDir));
                    boolean succeeded = "succeeded".equals(st);
                    boolean formallyPublished = vid != null && !vid.isBlank() && publishedVerIds.contains(vid);
                    boolean isCurrentLive = hasLivePublished && vid != null && vid.equals(currentPubVid)
                            && (runningVid == null || vid.equals(runningVid));
                    boolean rollbackable = succeeded && vid != null && !vid.isBlank()
                            && formallyPublished && !isCurrentLive && hasLivePublished;
                    String blockedReason = null;
                    if (!succeeded) {
                        blockedReason = "failed".equals(st) ? "构建失败，无法回滚" : "构建进行中，暂不可回滚";
                    } else if (vid == null || vid.isBlank()) {
                        blockedReason = "该记录缺少版本信息，无法回滚";
                    } else if (!formallyPublished) {
                        blockedReason = "仅预览构建，尚未正式上线，请走右上角「发布」正式上线审批";
                    } else if (isCurrentLive) {
                        blockedReason = "当前已是线上版本";
                    } else if (!hasLivePublished) {
                        blockedReason = "应用当前未上线，请走右上角「发布」重新上线";
                    }
                    rm.put("id", rs.getString("id"));
                    rm.put("versionId", vid);
                    rm.put("versionNumber", vid == null ? null : verNumbers.get(vid));
                    rm.put("slot", rs.getString("slot"));
                    rm.put("status", st);
                    rm.put("imageRef", rs.getString("image_ref"));
                    rm.put("durationMs", rs.getObject("duration_ms") == null ? null : rs.getLong("duration_ms"));
                    rm.put("promotedFromReleaseId", rs.getString("promoted_from_release_id"));
                    rm.put("errorCategory", rs.getString("error_category"));
                    rm.put("error", rs.getString("error"));
                    rm.put("formallyPublished", formallyPublished);
                    rm.put("isCurrentLive", isCurrentLive);
                    rm.put("rollbackable", rollbackable);
                    rm.put("rollbackBlockedReason", blockedReason);
                    rm.put("zeroRebuildReady", succeeded && (hasSnap || (props.isK8s() && rs.getString("image_ref") != null)));
                    rm.put("startedAt", Db.iso(Db.ts(rs, "started_at")));
                    rm.put("finishedAt", Db.iso(Db.ts(rs, "finished_at")));
                    return rm;
                }).list();
    }

    /**
     * 预览槽位部署（FS-04 + Deploy Engine V2）：用于 AI 生成/修改、代码在线编辑、历史版本恢复。
     * - 若应用已发布 V1，绝不改动或中断线上 V1 槽位，仅独立更新预览槽位（appId-prev）；
     * - 记录不可变预览构建产物快照（artifact_dir / image_ref），点击「发布」时可直接 0 重建晋升上线。
     */
    public ServiceRow deployPreview(AppRow app, VersionRow ver) throws Exception {
        if (isSiteOnlyProcess()) {
            throw new IllegalStateException("平台只读站点网关（zhiye-site）禁止执行本地预览镜像构建，请由控制面（zhiye-api）触发部署");
        }
        ReentrantLock lock = lockFor(app.id());
        lock.lock();
        try {
            return deployPreviewLocked(app, ver);
        } finally {
            lock.unlock();
        }
    }

    private ServiceRow deployPreviewLocked(AppRow app, VersionRow ver) throws Exception {
        ensureInitializedLocked(app, ver);
        ServiceRow cur = reconcileLegacyManagedPostgres(app, ver, find(app.id()).orElseThrow());
        cur = reconcileWorkflowStart(app, ver, cur);
        enforceRunQuota(app, cur);
        if (cur.pgEnabled()) {
            var p = dbService.ensureSchema(app.id(), cur.pgSchema(), cur.pgRole(), cur.pgPasswordEnc());
            jdbc.sql("update app_service set pg_schema=?, pg_role=?, pg_password_enc=? where app_id=?")
                    .params(p.schema(), p.role(), p.passwordEnc(), app.id()).update();
            cur = find(app.id()).orElseThrow();
        }
        boolean hasLive = hasActiveLiveSlot(app, cur);
        String relId = Ids.newId("srel");
        long t0 = System.currentTimeMillis();
        jdbc.sql("insert into app_service_release (id, app_id, version_id, slot, status) values (?,?,?,?,?)")
                .params(relId, app.id(), ver.id(), "preview", "building").update();
        if (hasLive) {
            jdbc.sql("update app_service set preview_status = 'building', updated_at = now() where app_id = ?")
                    .param(app.id()).update();
        } else {
            jdbc.sql("update app_service set status = 'building', preview_status = 'building', updated_at = now() where app_id = ?")
                    .param(app.id()).update();
        }
        if (deployLogBroadcaster != null) deployLogBroadcaster.reset(app.id(), "preview", ver.id());

        String prevAppId = previewAppId(app.id());
        String prevSlug = previewSlug(app.slug());
        Path tempSrc = Files.createTempDirectory("zhiye-svc-prev-");
        try {
            git.checkout(app.id(), ver.gitCommit(), tempSrc, "service");
            ServiceRuntimeProvider.DeploySpec spec = buildDeploySpec(app, cur, ver, tempSrc, prevAppId, prevSlug);
            ServiceRuntimeProvider.DeployResult res = provider.deploy(spec);
            putRuntimeStateCache(prevAppId, prevSlug, ServiceRuntimeProvider.WorkloadState.RUNNING);
            long durationMs = System.currentTimeMillis() - t0;
            boolean liveStillPresent = hasActiveLiveSlot(app, cur);
            if (liveStillPresent) {
                jdbc.sql("update app_service set preview_version_id = ?, preview_endpoint_url = ?, preview_status = 'running', "
                                + "desired_version_id = ?, build_log = ?, last_error = null, preview_last_access_at = now(), updated_at = now() where app_id = ?")
                        .params(ver.id(), res.endpointUrl(), ver.id(), truncate(res.buildLog(), 64_000), app.id()).update();
            } else {
                jdbc.sql("update app_service set status = 'running', preview_version_id = ?, preview_endpoint_url = ?, preview_status = 'running', "
                                + "desired_version_id = ?, build_log = ?, last_error = null, last_started_at = now(), last_access_at = now(), preview_last_access_at = now(), updated_at = now() where app_id = ?")
                        .params(ver.id(), res.endpointUrl(), ver.id(), truncate(res.buildLog(), 64_000), app.id()).update();
            }
            jdbc.sql("update app_service_release set status = 'succeeded', image_ref = ?, artifact_dir = ?, duration_ms = ?, build_log = ?, finished_at = now() where id = ?")
                    .params(res.imageRef(), res.artifactDir(), durationMs, truncate(res.buildLog(), 64_000), relId).update();
            logEvent(true, "SERVICE_PREVIEW_DEPLOY", app, "单体服务预览槽位更新成功：" + app.name() + "（V" + ver.number() + "，线上版本不受影响）",
                    truncate(res.buildLog(), 8_000), Map.of("runtime", cur.runtime(), "versionId", ver.id(), "hasLive", liveStillPresent, "releaseId", relId, "durationMs", durationMs));
            return find(app.id()).orElseThrow();
        } catch (Exception e) {
            invalidateRuntimeStatusCache(prevSlug);
            long durationMs = System.currentTimeMillis() - t0;
            String msg = deployErrorText(e);
            var diag = diagnoseFailure(msg, msg, cur, app);
            jdbc.sql("update app_service_release set status = 'failed', error = ?, build_log = ?, duration_ms = ?, error_category = ?, diagnosis_json = ?::jsonb, finished_at = now() where id = ?")
                    .params(msg, msg, durationMs, diag == null ? null : diag.category(), diag == null ? null : Json.write(diag.toMap()), relId).update();
            boolean liveStillPresent = hasActiveLiveSlot(app, cur);
            if (liveStillPresent) {
                jdbc.sql("update app_service set preview_status = 'failed', last_error = ?, build_log = ?, updated_at = now() where app_id = ?")
                        .params(msg, msg, app.id()).update();
            } else {
                jdbc.sql("update app_service set status = 'failed', preview_status = 'failed', last_error = ?, build_log = ?, updated_at = now() where app_id = ?")
                        .params(msg, msg, app.id()).update();
            }
            logEvent(false, "SERVICE_PREVIEW_DEPLOY", app, "单体服务预览部署失败：" + app.name() + " · " + truncate(msg, 180),
                    msg, Map.of("runtime", cur.runtime(), "versionId", ver.id(), "hasLive", liveStillPresent, "releaseId", relId));
            throw e;
        } finally {
            GitService.deleteRecursively(tempSrc);
        }
    }

    /** 预览工作负载缺失但仓库中已有同版本已构建镜像/快照时，0 重建恢复预览槽位（不创建 Kaniko Job）。 */
    private ServiceRow deployPreviewPrebuiltLocked(AppRow app, VersionRow ver, String sourceReleaseId,
                                                   String existingImageRef, String artifactDirStr) throws Exception {
        ServiceRow cur = reconcileLegacyManagedPostgres(app, ver, find(app.id()).orElseThrow());
        enforceRunQuota(app, cur);
        boolean hasLive = hasActiveLiveSlot(app, cur);
        String prevAppId = previewAppId(app.id());
        String prevSlug = previewSlug(app.slug());
        Path tempSrc = Files.createTempDirectory("zhiye-svc-prev-rec-");
        try {
            git.checkout(app.id(), ver.gitCommit(), tempSrc, "service");
            ServiceRuntimeProvider.DeploySpec spec = buildDeploySpec(app, cur, ver, tempSrc, prevAppId, prevSlug);
            Path snapPath = (artifactDirStr == null || artifactDirStr.isBlank()) ? null : Path.of(artifactDirStr);
            ServiceRuntimeProvider.DeployResult res = provider.deployPrebuilt(spec, existingImageRef, snapPath);
            putRuntimeStateCache(prevAppId, prevSlug, ServiceRuntimeProvider.WorkloadState.RUNNING);
            if (hasLive) {
                jdbc.sql("update app_service set preview_version_id = ?, preview_endpoint_url = ?, preview_status = 'running', "
                                + "preview_last_access_at = now(), updated_at = now() where app_id = ?")
                        .params(ver.id(), res.endpointUrl(), app.id()).update();
            } else {
                jdbc.sql("update app_service set status = 'running', preview_version_id = ?, preview_endpoint_url = ?, preview_status = 'running', "
                                + "last_error = null, last_started_at = now(), last_access_at = now(), preview_last_access_at = now(), updated_at = now() where app_id = ?")
                        .params(ver.id(), res.endpointUrl(), app.id()).update();
            }
            logEvent(true, "SERVICE_PREVIEW_RECOVER", app, "单体服务预览槽位免重建恢复成功：" + app.name() + "（复用镜像/快照）",
                    truncate(res.buildLog(), 8_000), Map.of("versionId", ver.id(), "sourceReleaseId", sourceReleaseId, "hasLive", hasLive));
            return find(app.id()).orElseThrow();
        } catch (Exception e) {
            invalidateRuntimeStatusCache(prevSlug);
            String msg = deployErrorText(e);
            if (hasLive) {
                jdbc.sql("update app_service set preview_status = 'failed', updated_at = now() where app_id = ?")
                        .param(app.id()).update();
            } else {
                jdbc.sql("update app_service set status = 'failed', preview_status = 'failed', last_error = ?, updated_at = now() where app_id = ?")
                        .params(truncate(msg, 2000), app.id()).update();
            }
            throw e;
        } finally {
            GitService.deleteRecursively(tempSrc);
        }
    }

    private boolean hasActiveLiveSlot(AppRow app, ServiceRow cur) {
        if (app == null || cur == null) return false;
        if (app.publishedVersionId() != null && !app.publishedVersionId().isBlank() && cur.runningVersionId() != null) {
            return true;
        }
        return cachedIsRunning(app.id(), app.slug());
    }

    /**
     * 兼容旧数据：历史版本可能开启过托管 PostgreSQL，但当时账号无 CREATEROLE 导致 Schema 从未建成（pg_schema 为空）。
     * 若当前版本实际不需要托管 PG（仓库里没有真实数据源配置），部署时自动关闭这项遗留配置，避免每次部署都被
     * 「请确认数据库账号具备 CREATEROLE 权限」挡住；已成功建过 Schema 的应用不做任何改动。
     */
    ServiceRow reconcileLegacyManagedPostgres(AppRow app, VersionRow ver, ServiceRow cur) {
        if (cur == null || !cur.pgEnabled()) return cur;
        if (cur.pgSchema() != null && !cur.pgSchema().isBlank()) return cur;
        if (needsManagedPostgres(app.id(), ver.gitCommit())) return cur;
        jdbc.sql("update app_service set pg_enabled = false, updated_at = now() where app_id = ?")
                .param(app.id()).update();
        logEvent(true, "SERVICE_PG_AUTO_DISABLED", app,
                "当前版本不需要托管 PostgreSQL，已自动关闭遗留的 PG 配置（不再尝试创建数据库角色）",
                null, Map.of("versionId", ver.id()));
        return find(app.id()).orElse(cur);
    }

    /**
     * 当仓库显式声明了 zhiye.yaml 的 start.command，且当前属于新版本部署或上次部署失败时，
     * 自动同步 app_service.start_cmd / backend_dir / health_path，避免 AI 在后续修改或修复 zhiye.yaml 后仍卡在旧版探测命令。
     */
    ServiceRow reconcileWorkflowStart(AppRow app, VersionRow ver, ServiceRow cur) {
        if (app == null || ver == null || cur == null || ver.gitCommit() == null) return cur;
        boolean shouldSync = !ver.id().equals(cur.desiredVersionId())
                || "failed".equalsIgnoreCase(cur.previewStatus())
                || "failed".equalsIgnoreCase(cur.status())
                || cur.previewVersionId() == null;
        if (!shouldSync) return cur;
        try {
            var entries = git.listFiles(app.id(), ver.gitCommit());
            Set<String> paths = new LinkedHashSet<>();
            for (var e : entries) paths.add(e.path());
            Optional<ServiceRuntimeDetector.WorkflowStart> wfOpt = ServiceRuntimeDetector.detectWorkflowStart(paths, p -> {
                try {
                    return git.readFile(app.id(), ver.gitCommit(), p).map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
                } catch (Exception ex) {
                    return null;
                }
            });
            if (wfOpt.isEmpty()) return cur;
            ServiceRuntimeDetector.WorkflowStart wf = wfOpt.get();
            String nextStart = wf.command();
            String nextBackend = wf.cwd() != null
                    ? wf.cwd()
                    : (!cur.backendDir().isEmpty() && nextStart.contains(cur.backendDir() + "/") ? "" : cur.backendDir());
            String nextHealth = (wf.health() != null && !wf.health().isBlank()) ? wf.health() : cur.healthPath();
            if (Objects.equals(nextStart, cur.startCmd())
                    && Objects.equals(nextBackend, cur.backendDir())
                    && Objects.equals(nextHealth, cur.healthPath())) {
                return cur;
            }
            jdbc.sql("update app_service set start_cmd = ?, backend_dir = ?, health_path = ?, updated_at = now() where app_id = ?")
                    .params(nextStart, nextBackend, nextHealth, app.id()).update();
            logEvent(true, "SERVICE_WORKFLOW_SYNC", app,
                    "已按 zhiye.yaml 同步服务启动命令：" + nextStart,
                    null, Map.of("versionId", ver.id(), "prevStartCmd", cur.startCmd(), "startCmd", nextStart, "healthPath", nextHealth));
            return find(app.id()).orElse(cur);
        } catch (Exception e) {
            log.debug("同步 zhiye.yaml 启动命令忽略 app={}: {}", app.id(), e.getMessage());
            return cur;
        }
    }

    private void ensureInitializedLocked(AppRow app, VersionRow ver) throws Exception {
        ServiceRow existing = find(app.id()).orElse(null);
        if (existing != null) return;
        checkWorkspaceServiceCount(app.workspaceId(), app.id());
        String fallbackFw = (app.framework() != null && !app.framework().isBlank())
                ? app.framework().trim() : ServiceRuntimeDetector.defaultFrameworkFor("node");
        ServiceRuntimeDetector.Spec detected = detectFromCommit(app.id(), ver.gitCommit())
                .orElse(new ServiceRuntimeDetector.Spec("node", fallbackFw, "", "", "", "npm start", 8080, "/", 512, 500));
        int initMem = Math.min(Math.max(128, detected.memoryMb()), props.maxMemoryMb());
        int initCpu = Math.min(Math.max(100, detected.cpuMillicores()), props.maxCpuMillicores());
        int initIdle = props.allowNeverSleep()
                ? Math.max(0, props.defaultIdleSleepMinutes())
                : Math.max(props.minIdleSleepMinutes(), props.defaultIdleSleepMinutes());
        boolean autoPg = needsManagedPostgres(app.id(), ver.gitCommit());
        if (autoPg && !dbService.canCreateRole()) {
            log.warn("当前数据库账号缺少 CREATEROLE 权限，跳过自动启用托管 PG Schema（服务将使用 DATA_DIR 运行）app={}", app.id());
            logEvent(true, "SERVICE_PG_AUTO_SKIPPED", app,
                    "当前数据库账号缺少 CREATEROLE 权限，已跳过自动开通托管 PG，服务将使用 DATA_DIR 持久化运行",
                    null, Map.of("runtime", detected.runtime(), "framework", detected.framework()));
            autoPg = false;
        }
        jdbc.sql("insert into app_service (app_id, runtime, framework, frontend_dir, backend_dir, build_cmd, start_cmd, port, health_path, memory_mb, cpu_millicores, idle_sleep_min, pg_enabled, status, desired_version_id) "
                        + "values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
                .params(app.id(), detected.runtime(), detected.framework(), detected.frontendDir(), detected.backendDir(),
                        detected.buildCmd(), detected.startCmd(), detected.port(), detected.healthPath(),
                        initMem, initCpu, initIdle, autoPg, "building", ver.id())
                .update();
        jdbc.sql("update app set framework = ?, updated_at = now() where id = ?")
                .params(detected.framework(), app.id()).update();
    }

    /**
     * 自动检测全栈项目是否实际需要托管 PostgreSQL Schema：
     * - Java/Spring Boot 项目中 pom.xml 常带可选 postgresql 驱动但 application.properties 排除了 DataSourceAutoConfiguration（走 DATA_DIR），
     *   因此仅当配置了真实数据源（spring.datasource.url / JDBC_DATABASE_URL / JPA 等）且未排除 DataSourceAutoConfiguration 时才自动开通托管 PG。
     */
    boolean needsManagedPostgres(String appId, String commit) {
        return needsManagedPostgres(p -> {
            try {
                return git.readFile(appId, commit, p).map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
            } catch (Exception ignored) {
                return null;
            }
        });
    }

    public static boolean needsManagedPostgres(java.util.function.Function<String, String> reader) {
        for (String p : List.of("package.json", "backend/package.json", "requirements.txt", "backend/requirements.txt",
                "go.mod", "backend/go.mod", "server/index.mjs", "server/index.js", "server/db.mjs",
                "backend/server/index.mjs", "backend/server/index.js")) {
            String txt = reader.apply(p);
            if (txt == null || txt.isBlank()) continue;
            if (p.endsWith("package.json") && txt.contains("\"pg\"")) return true;
            if (p.endsWith("requirements.txt") && (txt.contains("psycopg") || txt.contains("asyncpg"))) return true;
            if (p.endsWith("go.mod") && (txt.contains("pgx") || txt.contains("lib/pq"))) return true;
            if (txt.contains("DATABASE_URL") || txt.contains("JDBC_DATABASE_URL")) return true;
        }
        // Java / Spring Boot：结合 application.properties / application.yml 精准判断是否实际启用数据源
        boolean hasJavaPgDriver = false;
        boolean hasJavaOrm = false;
        for (String p : List.of("pom.xml", "backend/pom.xml", "build.gradle", "backend/build.gradle", "build.gradle.kts", "backend/build.gradle.kts")) {
            String txt = reader.apply(p);
            if (txt == null || txt.isBlank()) continue;
            if (txt.contains("postgresql")) hasJavaPgDriver = true;
            if (txt.contains("spring-boot-starter-data-jpa") || txt.contains("mybatis") || txt.contains("flyway") || txt.contains("liquibase")) {
                hasJavaOrm = true;
            }
        }
        if (hasJavaPgDriver) {
            boolean excludesDataSource = false;
            boolean configuresDataSource = false;
            for (String p : List.of(
                    "src/main/resources/application.properties", "backend/src/main/resources/application.properties",
                    "src/main/resources/application.yml", "backend/src/main/resources/application.yml",
                    "src/main/resources/application.yaml", "backend/src/main/resources/application.yaml")) {
                String txt = reader.apply(p);
                if (txt == null || txt.isBlank()) continue;
                for (String rawLine : txt.split("\\R")) {
                    String line = rawLine.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    if (line.contains("DataSourceAutoConfiguration")) excludesDataSource = true;
                    if (line.contains("spring.datasource.url") || line.contains("JDBC_DATABASE_URL")
                            || line.contains("DATABASE_URL") || line.startsWith("datasource:")) {
                        configuresDataSource = true;
                    }
                }
            }
            if (configuresDataSource) return true;
            if (excludesDataSource) return false;
            return hasJavaOrm;
        }
        return false;
    }

    private void clearPreviewSlotLocked(AppRow app) {
        try {
            provider.stop(previewAppId(app.id()), previewSlug(app.slug()));
        } catch (Exception ignored) {}
        invalidateRuntimeStatusCache(previewSlug(app.slug()));
        jdbc.sql("update app_service set preview_version_id = null, preview_endpoint_url = null, preview_status = null where app_id = ?")
                .param(app.id()).update();
    }

    private static boolean needsPreviewSelfHeal(ServiceRow s) {
        return s == null
                || !"running".equals(s.previewStatus())
                || "failed".equals(s.status())
                || (s.lastError() != null && !s.lastError().isBlank());
    }

    private static String previewAppId(String appId) { return appId + "-prev"; }
    private static String previewSlug(String slug) { return slug + "-prev"; }

    /**
     * 工作台预览代理入口：
     * 1) 手动停止（status=stopped）绝不自动唤醒；
     * 2) 目标版本与线上已发布版本一致且无独立预览版本时，直接复用线上槽位；
     * 3) 同版本预览工作负载已存在但休眠（replicas=0 / 数据库 running 与实际 Ready=0 漂移 / 历史只读报错残留 failed）：
     *    直接原地唤醒已有预览 Deployment（scale 0→1），绝不重建、不写 k8s-builds、不建 Kaniko Job、不影响正式槽位；
     * 4) 仅当预览工作负载缺失或版本变更时才需要构建/恢复；且只读 zhiye-site 绝不本地构建，经受认证内部 API 委托给 zhiye-api 执行。
     */
    public String ensurePreviewAwake(String appId) throws Exception {
        ServiceRow cur = find(appId).orElseThrow(() -> new IllegalStateException("该应用尚未配置单体运行托管"));
        AppRow app = apps.findById(appId).orElseThrow(() -> new IllegalStateException("应用不存在"));
        if ("stopped".equals(cur.status())) {
            throw new IllegalStateException("应用已手动停止，请在「云服务」点击启动或重新部署");
        }
        String targetVid = app.currentVersionId() != null ? app.currentVersionId() : cur.desiredVersionId();
        String prevAppId = previewAppId(app.id());
        String prevSlug = previewSlug(app.slug());

        // 若目标版本就是线上已发布运行版本且没有单独同版本预览槽位，直接复用线上槽位
        if (targetVid != null && targetVid.equals(cur.runningVersionId()) && !Objects.equals(targetVid, cur.previewVersionId())) {
            return ensureAwake(appId, false);
        }
        // 快路径：同版本预览实例当前确实处于 Ready 状态
        if (targetVid != null && Objects.equals(targetVid, cur.previewVersionId())
                && cur.previewEndpointUrl() != null && !cur.previewEndpointUrl().isBlank()) {
            if (!needsPreviewSelfHeal(cur)) {
                // DB 已健康 running：直接走短 TTL 缓存，零 K8s GET、零 SQL UPDATE
                if (cachedIsRunning(prevAppId, prevSlug)) {
                    return cur.previewEndpointUrl();
                }
            } else if (freshIsRunning(prevAppId, prevSlug)) {
                // DB 需要自愈（历史 failed / last_error / 非 running）：实时探活确认 Ready 后仅此一次写库自愈
                markPreviewRunningLocked(app, cur, cur.previewEndpointUrl());
                return cur.previewEndpointUrl();
            }
        }

        ReentrantLock lock = lockFor(appId);
        lock.lock();
        try {
            ServiceRow s = find(appId).orElseThrow(() -> new IllegalStateException("该应用尚未配置单体运行托管"));
            AppRow latestApp = apps.findById(appId).orElseThrow(() -> new IllegalStateException("应用不存在"));
            if ("stopped".equals(s.status())) {
                throw new IllegalStateException("应用已手动停止，请在「云服务」点击启动或重新部署");
            }
            String lockedTargetVid = latestApp.currentVersionId() != null ? latestApp.currentVersionId() : s.desiredVersionId();
            if (lockedTargetVid != null && lockedTargetVid.equals(s.runningVersionId()) && !Objects.equals(lockedTargetVid, s.previewVersionId())) {
                return ensureAwake(appId, false);
            }

            boolean samePreviewVersion = lockedTargetVid != null && Objects.equals(lockedTargetVid, s.previewVersionId());
            ServiceRuntimeProvider.WorkloadState prevState = freshWorkloadState(prevAppId, prevSlug);

            // 场景 1：同版本预览工作负载已经 Ready（兼容并发等待或 DB 状态漂移）
            if (samePreviewVersion && prevState == ServiceRuntimeProvider.WorkloadState.RUNNING) {
                String ep = resolvePreviewEndpoint(s, prevSlug);
                if (needsPreviewSelfHeal(s) || s.previewEndpointUrl() == null || s.previewEndpointUrl().isBlank()) {
                    markPreviewRunningLocked(latestApp, s, ep);
                }
                return ep;
            }

            // 场景 2：同版本预览工作负载存在但处于休眠态（replicas=0）—— 只唤醒，绝不重建！
            if (samePreviewVersion && prevState == ServiceRuntimeProvider.WorkloadState.SLEEPING) {
                return wakeExistingPreviewLocked(latestApp, s, lockedTargetVid);
            }

            // 场景 3：控制面正在构建预览版本，直接提示构建中，绝不重复触发 Kaniko
            if ("building".equals(s.previewStatus())) {
                throw new IllegalStateException("新版本预览正在构建启动中，请稍候片刻后刷新");
            }

            VersionRow ver = lockedTargetVid == null ? null : versions.find(lockedTargetVid).orElse(null);
            if (ver == null) return ensureAwake(appId, false);

            // 场景 4：目标版本变化或预览工作负载被删除 —— 只读 zhiye-site 严禁本地构建，委托 zhiye-api 执行
            if (isSiteOnlyProcess()) {
                return delegateToApiEnsure(latestApp.id(), "ensure-preview");
            }

            // 控制面（api）优先尝试复用同版本已构建通过的镜像/产物快照（0 重建恢复），无产物时再完整构建
            var cand = findPrebuiltCandidate(latestApp.id(), ver.id());
            if (cand.isPresent()) {
                ServiceRow recovered = deployPreviewPrebuiltLocked(latestApp, ver, cand.get().id(), cand.get().imageRef(), cand.get().artifactDir());
                return recovered.previewEndpointUrl();
            }
            ServiceRow updated = deployPreviewLocked(latestApp, ver);
            return updated.previewEndpointUrl();
        } finally {
            lock.unlock();
        }
    }

    /** 原地唤醒同版本已存在的休眠预览实例（K8s 直接 scale 0→1，Local 复用已有 work 目录，绝不触发构建，绝不误伤线上槽位）。 */
    private String wakeExistingPreviewLocked(AppRow app, ServiceRow s, String targetVid) throws Exception {
        enforceRunQuota(app, s);
        String prevAppId = previewAppId(app.id());
        String prevSlug = previewSlug(app.slug());
        boolean hasLive = hasActiveLiveSlot(app, s);
        log.info("唤醒已有单体预览实例（免重建）app={} slug={} version={} dbPreviewStatus={} hasLive={}",
                app.id(), prevSlug, targetVid, s.previewStatus(), hasLive);
        try {
            String endpoint;
            if (provider.supportsLightweightWake()) {
                endpoint = provider.wakeExisting(prevAppId, prevSlug);
            } else {
                VersionRow ver = targetVid == null ? null : versions.find(targetVid).orElse(null);
                if (ver == null) throw new IllegalStateException("找不到可唤醒的预览版本");
                Path tempSrc = Files.createTempDirectory("zhiye-svc-prev-wake-");
                try {
                    git.checkout(app.id(), ver.gitCommit(), tempSrc, "service");
                    ServiceRuntimeProvider.DeploySpec spec = buildDeploySpec(app, s, ver, tempSrc, prevAppId, prevSlug);
                    endpoint = provider.wake(spec, null);
                } finally {
                    GitService.deleteRecursively(tempSrc);
                }
            }
            putRuntimeStateCache(prevAppId, prevSlug, ServiceRuntimeProvider.WorkloadState.RUNNING);
            markPreviewRunningLocked(app, s, endpoint);
            logEvent(true, "SERVICE_PREVIEW_WAKE", app, "单体服务预览槽位已自动唤醒（免重建）：" + app.name(), null,
                    Map.of("runtime", s.runtime(), "provider", provider.name(), "slug", prevSlug, "hasLive", hasLive));
            return endpoint;
        } catch (Exception e) {
            invalidateRuntimeStatusCache(prevSlug);
            String safeMsg = LogRedactor.redact(truncate(deployErrorText(e), 2000));
            if (hasLive) {
                // 严格隔离：正式线上实例仍在运行时，预览唤醒失败绝不改写正式 status 或 endpoint_url
                jdbc.sql("update app_service set preview_status = 'failed', updated_at = now() where app_id = ?")
                        .param(app.id()).update();
            } else {
                jdbc.sql("update app_service set status = 'failed', preview_status = 'failed', last_error = ?, updated_at = now() where app_id = ?")
                        .params(safeMsg, app.id()).update();
            }
            logEvent(false, "SERVICE_PREVIEW_WAKE", app, "单体服务预览槽位唤醒失败：" + app.name() + " · " + truncate(safeMsg, 180),
                    safeMsg, Map.of("runtime", s.runtime(), "provider", provider.name(), "slug", prevSlug, "hasLive", hasLive));
            throw e;
        }
    }

    private void markPreviewRunningLocked(AppRow app, ServiceRow s, String endpoint) {
        boolean hasLive = hasActiveLiveSlot(app, s);
        boolean liveActuallyReady = false;
        if (hasLive) {
            try {
                liveActuallyReady = freshWorkloadState(app.id(), app.slug()) == ServiceRuntimeProvider.WorkloadState.RUNNING;
            } catch (Exception e) {
                log.debug("校正预览状态时读取正式实例就绪状态失败 app={}: {}", app.id(), e.getMessage());
            }
        }
        if (hasLive) {
            if (liveActuallyReady) {
                // 历史预览失败可能把全局 status / last_error 污染为 failed；线上实例实际健康时一并校正
                jdbc.sql("update app_service set status = 'running', preview_status = 'running', preview_endpoint_url = ?, "
                                + "endpoint_url = coalesce(endpoint_url, ?), last_error = null, preview_last_access_at = now(), updated_at = now() where app_id = ?")
                        .params(endpoint, resolveLiveEndpoint(s, app.slug()), app.id()).update();
            } else {
                jdbc.sql("update app_service set preview_status = 'running', preview_endpoint_url = ?, preview_last_access_at = now(), updated_at = now() where app_id = ?")
                        .params(endpoint, app.id()).update();
            }
        } else {
            jdbc.sql("update app_service set status = 'running', preview_status = 'running', preview_endpoint_url = ?, "
                            + "last_started_at = now(), last_access_at = now(), preview_last_access_at = now(), last_error = null, updated_at = now() where app_id = ?")
                    .params(endpoint, app.id()).update();
        }
    }

    private String resolvePreviewEndpoint(ServiceRow s, String prevSlug) {
        if (s.previewEndpointUrl() != null && !s.previewEndpointUrl().isBlank()) return s.previewEndpointUrl();
        if (props.isK8s()) {
            return "http://" + K8sServiceResourceFactory.resourceName(prevSlug) + "." + props.namespace() + ".svc.cluster.local";
        }
        return s.previewEndpointUrl();
    }

    private String resolveLiveEndpoint(ServiceRow s, String slug) {
        if (s.endpointUrl() != null && !s.endpointUrl().isBlank()) return s.endpointUrl();
        if (props.isK8s()) {
            return "http://" + K8sServiceResourceFactory.resourceName(slug) + "." + props.namespace() + ".svc.cluster.local";
        }
        return s.endpointUrl();
    }

    /** 只读站点网关（zhiye-site）向控制面（zhiye-api）发起受 HMAC 签名的内部构建/恢复委托。 */
    private String delegateToApiEnsure(String appId, String action) throws Exception {
        String base = props.resolvedInternalApiBase();
        if ((base == null || base.isBlank()) && !props.isK8s()) {
            base = "http://127.0.0.1:8080";
        }
        if (base == null || base.isBlank()) {
            throw new IllegalStateException("预览/运行实例尚未构建就绪，当前站点网关为只读安全模式且未配置控制面地址，请在工作台「云服务」点击重新部署");
        }
        String url = base + "/internal/service-runtime/" + action;
        String token = crypto.signInternalServiceToken(appId, action);
        var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                .timeout(java.time.Duration.ofSeconds(Math.max(60, props.buildTimeoutSeconds() + 30)))
                .header("Content-Type", "application/json")
                .header("X-Zhiye-Internal-Token", token)
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(Json.write(Map.of("appId", appId))))
                .build();
        try {
            var res = internalHttp.send(req, java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                JsonNode node = Json.M.readTree(res.body());
                String ep = node.path("endpointUrl").asText("").trim();
                if (!ep.isEmpty()) return ep;
            }
            String errMsg = "控制面返回 HTTP " + res.statusCode();
            try {
                JsonNode errNode = Json.M.readTree(res.body());
                String m = errNode.path("message").asText("").trim();
                if (!m.isEmpty()) errMsg = m;
            } catch (Exception ignored) {}
            throw new IllegalStateException("预览/运行实例尚未就绪（委托控制面失败：" + errMsg + "），请在工作台「云服务」检查状态或重新部署");
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            String reason = (e.getMessage() != null && !e.getMessage().isBlank())
                    ? truncate(e.getMessage(), 120)
                    : (e.getCause() != null && e.getCause().getMessage() != null && !e.getCause().getMessage().isBlank()
                    ? truncate(e.getCause().getMessage(), 120)
                    : e.getClass().getSimpleName());
            throw new IllegalStateException("当前预览实例尚未构建或版本已变更，站点网关处于只读安全模式且无法联系控制面完成构建（"
                    + reason + "），请在工作台「云服务」点击重新部署", e);
        }
    }

    /** 对已有单体应用重新构建并部署指定版本（默认当前版本）；未发布且仅有预览槽位时精准重部署预览槽位，避免孤儿线上进程。 */
    public Map<String, Object> redeploy(String ws, String appId, String versionId) throws Exception {
        AppRow app = requireServiceApp(ws, appId);
        String vid = (versionId == null || versionId.isBlank()) ? app.currentVersionId() : versionId;
        if (vid == null) throw ApiException.conflict("INVALID_PHASE", "应用还没有可部署的版本");
        VersionRow ver = versions.find(vid).filter(v -> v.appId().equals(app.id()))
                .orElseThrow(() -> ApiException.notFound("版本"));
        ReentrantLock lock = lockFor(app.id());
        lock.lock();
        try {
            ServiceRow existing = find(app.id()).orElse(null);
            if (existing == null) {
                initializeAndDeploy(app, ver);
            } else if ((versionId == null || versionId.isBlank())
                    && (app.publishedVersionId() == null || app.publishedVersionId().isBlank())
                    && existing.runningVersionId() == null
                    && existing.previewVersionId() != null) {
                deployPreviewLocked(app, ver);
            } else {
                deployLocked(app, ver);
                if (Objects.equals(ver.id(), app.currentVersionId())) {
                    clearPreviewSlotLocked(app);
                }
            }
        } finally {
            lock.unlock();
        }
        return statusView(ws, appId);
    }

    /** 网关请求进入时调用：仅当处于休眠态（sleeping）或进程意外退出时透明拉起；手动停止（stopped）绝不被访客流量唤醒。 */
    public String ensureAwake(String appId) throws Exception {
        return ensureAwake(appId, false);
    }

    /** 显式启动或网关唤醒：allowStopped=true 仅由作者「启动」或管理员「启动」调用。 */
    public String ensureAwake(String appId, boolean allowStopped) throws Exception {
        ServiceRow cur = find(appId).orElseThrow(() -> new IllegalStateException("该应用尚未配置单体运行托管"));
        if (!allowStopped && "stopped".equals(cur.status())) {
            throw new IllegalStateException("应用已手动停止，暂不对外提供服务（请由作者在工作台「云服务」点击启动或重新部署）");
        }
        if ("running".equals(cur.status()) && cur.endpointUrl() != null && !cur.endpointUrl().isBlank()) {
            AppRow app = apps.findById(appId).orElse(null);
            if (app != null && cachedIsRunning(appId, app.slug())) {
                return cur.endpointUrl();
            }
        }
        ReentrantLock lock = lockFor(appId);
        lock.lock();
        try {
            ServiceRow s = find(appId).orElseThrow(() -> new IllegalStateException("该应用尚未配置单体运行托管"));
            AppRow app = apps.findById(appId).orElseThrow(() -> new IllegalStateException("应用不存在"));
            if (!allowStopped && "stopped".equals(s.status())) {
                throw new IllegalStateException("应用已手动停止，暂不对外提供服务（请由作者在工作台「云服务」点击启动或重新部署）");
            }
            ServiceRuntimeProvider.WorkloadState liveState = freshWorkloadState(appId, app.slug());
            if (liveState == ServiceRuntimeProvider.WorkloadState.RUNNING) {
                String ep = resolveLiveEndpoint(s, app.slug());
                if (!"running".equals(s.status()) || s.endpointUrl() == null || s.endpointUrl().isBlank()) {
                    jdbc.sql("update app_service set status = 'running', endpoint_url = ?, last_access_at = now(), last_error = null, updated_at = now() where app_id = ?")
                            .params(ep, appId).update();
                }
                return ep;
            }
            String vid = s.runningVersionId() != null ? s.runningVersionId() : app.publishedVersionId();
            if (vid == null) vid = app.currentVersionId();
            VersionRow ver = vid == null ? null : versions.find(vid).orElse(null);
            if (ver == null) throw new IllegalStateException("找不到可唤醒的应用版本");
            enforceRunQuota(app, s);

            // 只读站点网关（zhiye-site）：已有 Deployment 直接轻量 scale(1) 唤醒；Deployment 缺失时委托控制面（api），绝不本地构建
            if (isSiteOnlyProcess()) {
                if (liveState == ServiceRuntimeProvider.WorkloadState.SLEEPING && provider.supportsLightweightWake()) {
                    try {
                        String endpoint = provider.wakeExisting(appId, app.slug());
                        putRuntimeStateCache(appId, app.slug(), ServiceRuntimeProvider.WorkloadState.RUNNING);
                        jdbc.sql("update app_service set status = 'running', running_version_id = coalesce(running_version_id, ?), endpoint_url = ?, "
                                        + "last_started_at = now(), last_access_at = now(), last_error = null, updated_at = now() where app_id = ?")
                                .params(ver.id(), endpoint, appId).update();
                        logEvent(true, "SERVICE_WAKE", app, "单体服务已自动唤醒：" + app.name(), null,
                                Map.of("runtime", s.runtime(), "provider", provider.name(), "slug", app.slug()));
                        return endpoint;
                    } catch (Exception e) {
                        invalidateRuntimeStatusCache(app.slug());
                        String safeMsg = LogRedactor.redact(truncate(deployErrorText(e), 2000));
                        jdbc.sql("update app_service set status = 'failed', last_error = ?, updated_at = now() where app_id = ?")
                                .params(safeMsg, appId).update();
                        logEvent(false, "SERVICE_WAKE", app, "单体服务唤醒失败：" + app.name() + " · " + truncate(safeMsg, 180),
                                safeMsg, Map.of("runtime", s.runtime(), "provider", provider.name()));
                        throw e;
                    }
                }
                return delegateToApiEnsure(appId, "ensure-live");
            }

            Path tempSrc = Files.createTempDirectory("zhiye-svc-wake-");
            try {
                git.checkout(app.id(), ver.gitCommit(), tempSrc, "service");
                ServiceRuntimeProvider.DeploySpec spec = buildDeploySpec(app, s, ver, tempSrc);
                String endpoint = provider.wake(spec, s.imageRef());
                putRuntimeStateCache(appId, app.slug(), ServiceRuntimeProvider.WorkloadState.RUNNING);
                jdbc.sql("update app_service set status = 'running', running_version_id = coalesce(running_version_id, ?), endpoint_url = ?, "
                                + "last_started_at = now(), last_access_at = now(), last_error = null, updated_at = now() where app_id = ?")
                        .params(ver.id(), endpoint, appId).update();
                logEvent(true, "SERVICE_WAKE", app, "单体服务已自动唤醒：" + app.name(), null,
                        Map.of("runtime", s.runtime(), "provider", provider.name(), "slug", app.slug()));
                return endpoint;
            } catch (Exception e) {
                invalidateRuntimeStatusCache(app.slug());
                String safeMsg = LogRedactor.redact(truncate(deployErrorText(e), 4000));
                jdbc.sql("update app_service set status = 'failed', last_error = ?, updated_at = now() where app_id = ?")
                        .params(truncate(safeMsg, 2000), appId).update();
                logEvent(false, "SERVICE_WAKE", app, "单体服务唤醒失败：" + app.name() + " · " + truncate(safeMsg, 180),
                        safeMsg, Map.of("runtime", s.runtime(), "provider", provider.name()));
                throw e;
            } finally {
                GitService.deleteRecursively(tempSrc);
            }
        } finally {
            lock.unlock();
        }
    }

    /** 节流记录线上槽位访问时间（用于闲置缩容到 0 判断，每应用最多 30 秒落一次库）。 */
    public void recordAccess(String appId) {
        long now = System.currentTimeMillis();
        Long prev = lastTouchMs.get(appId);
        if (prev != null && now - prev < 30_000L) return;
        lastTouchMs.put(appId, now);
        try {
            jdbc.sql("update app_service set last_access_at = now() where app_id = ?").param(appId).update();
        } catch (Exception ignored) {}
    }

    /** 节流记录预览槽位访问时间（独立于线上槽位，用于 30 分钟空闲自动休眠，每应用最多 30 秒落一次库）。 */
    public void recordPreviewAccess(String appId) {
        long now = System.currentTimeMillis();
        Long prev = lastPreviewTouchMs.get(appId);
        if (prev != null && now - prev < 30_000L) return;
        lastPreviewTouchMs.put(appId, now);
        try {
            jdbc.sql("update app_service set preview_last_access_at = now() where app_id = ?").param(appId).update();
        } catch (Exception ignored) {}
    }

    /** 定时扫描（仅控制面 api 执行，多副本下经 PG 咨询锁仅单副本巡检）：1) 校准漂移状态；2) 闲置线上服务缩容到 0；3) 闲置预览槽位独立休眠。 */
    @Scheduled(fixedDelayString = "#{${zhiye.service-runtime.idle-sweep-seconds:60} * 1000}")
    public void sleepIdleServices() {
        if (isSiteOnlyProcess()) return;
        if (transactionManager != null) {
            new org.springframework.transaction.support.TransactionTemplate(transactionManager)
                    .executeWithoutResult(tx -> {
                        Boolean acquired = jdbc.sql("select pg_try_advisory_xact_lock(hashtext('monolith_idle_sweep'))")
                                .query(Boolean.class).single();
                        if (!Boolean.TRUE.equals(acquired)) return;
                        doSleepIdleServices();
                    });
            return;
        }
        doSleepIdleServices();
    }

    private void doSleepIdleServices() {
        // 0. 校准数据库仍标 running 但实际副本已为 0 的漂移状态，避免前后端误判
        List<ServiceRow> markedRunning = jdbc.sql("select * from app_service where status = 'running' or preview_status = 'running'")
                .query(ServiceRow::map).list();
        for (ServiceRow s : markedRunning) {
            try {
                apps.findById(s.appId()).ifPresent(app -> {
                    if ("running".equals(s.previewStatus()) && s.previewVersionId() != null) {
                        var ps = freshWorkloadState(previewAppId(app.id()), previewSlug(app.slug()));
                        if (ps == ServiceRuntimeProvider.WorkloadState.SLEEPING) {
                            jdbc.sql("update app_service set preview_status = 'sleeping' where app_id = ? and preview_status = 'running'")
                                    .param(app.id()).update();
                        }
                    }
                    if ("running".equals(s.status())) {
                        var ls = freshWorkloadState(app.id(), app.slug());
                        boolean prevUp = s.previewVersionId() != null && freshIsRunning(previewAppId(app.id()), previewSlug(app.slug()));
                        if (ls == ServiceRuntimeProvider.WorkloadState.SLEEPING && !prevUp) {
                            jdbc.sql("update app_service set status = 'sleeping' where app_id = ? and status = 'running'")
                                    .param(app.id()).update();
                        }
                    }
                });
            } catch (Exception ignored) {}
        }

        List<ServiceRow> idle = jdbc.sql(
                "select * from app_service where status = 'running' and idle_sleep_min > 0 "
                        + "and coalesce(last_access_at, last_started_at, updated_at) < now() - (idle_sleep_min * interval '1 minute')")
                .query(ServiceRow::map).list();
        for (ServiceRow s : idle) {
            try {
                apps.findById(s.appId()).ifPresent(app -> {
                    ReentrantLock lock = lockFor(app.id());
                    lock.lock();
                    try {
                        boolean stillIdle = Boolean.TRUE.equals(jdbc.sql(
                                "select exists(select 1 from app_service where app_id = ? and status = 'running' and idle_sleep_min > 0 "
                                        + "and coalesce(last_access_at, last_started_at, updated_at) < now() - (idle_sleep_min * interval '1 minute'))")
                                .param(app.id()).query(Boolean.class).single());
                        if (!stillIdle) return;
                        provider.sleep(app.id(), app.slug());
                        invalidateRuntimeStatusCache(app.slug());
                        jdbc.sql("update app_service set status = 'sleeping', updated_at = now() where app_id = ? and status = 'running' "
                                        + "and coalesce(last_access_at, last_started_at, updated_at) < now() - (idle_sleep_min * interval '1 minute')")
                                .param(app.id()).update();
                        log.info("单体应用闲置自动休眠（缩容到 0）app={} slug={} idleMin={}", app.id(), app.slug(), s.idleSleepMin());
                        logEvent(true, "SERVICE_IDLE_SLEEP", app, "单体服务闲置自动休眠：" + app.name() + "（" + s.idleSleepMin() + " 分钟无访问）",
                                null, Map.of("runtime", s.runtime(), "idleSleepMin", s.idleSleepMin(), "provider", provider.name()));
                    } catch (Exception e) {
                        log.warn("闲置休眠失败 app={}: {}", app.id(), e.getMessage());
                    } finally {
                        lock.unlock();
                    }
                });
            } catch (Exception e) {
                log.warn("闲置休眠扫描异常 app={}: {}", s.appId(), e.getMessage());
            }
        }
        // 工作台预览槽位独立短休眠（默认 30 分钟）：基于 preview_last_access_at 独立判断，不与线上访问互相干扰
        int previewIdleMin = 30;
        List<ServiceRow> idlePreviews = jdbc.sql(
                "select * from app_service where preview_status = 'running' "
                        + "and coalesce(preview_last_access_at, last_access_at, updated_at) < now() - (? * interval '1 minute')")
                .param(previewIdleMin)
                .query(ServiceRow::map).list();
        for (ServiceRow s : idlePreviews) {
            try {
                apps.findById(s.appId()).ifPresent(app -> {
                    ReentrantLock lock = lockFor(app.id());
                    lock.lock();
                    try {
                        boolean stillIdle = Boolean.TRUE.equals(jdbc.sql(
                                "select exists(select 1 from app_service where app_id = ? and preview_status = 'running' "
                                        + "and coalesce(preview_last_access_at, last_access_at, updated_at) < now() - (? * interval '1 minute'))")
                                .params(app.id(), previewIdleMin).query(Boolean.class).single());
                        if (!stillIdle) return;
                        provider.sleep(previewAppId(app.id()), previewSlug(app.slug()));
                        invalidateRuntimeStatusCache(previewSlug(app.slug()));
                        jdbc.sql("update app_service set preview_status = 'sleeping' where app_id = ? and preview_status = 'running' "
                                        + "and coalesce(preview_last_access_at, last_access_at, updated_at) < now() - (? * interval '1 minute')")
                                .params(app.id(), previewIdleMin).update();
                        log.info("全栈预览槽位闲置自动休眠（不影响线上版）app={} idleMin={}", app.id(), previewIdleMin);
                    } catch (Exception e) {
                        log.warn("预览槽位休眠失败 app={}: {}", app.id(), e.getMessage());
                    } finally {
                        lock.unlock();
                    }
                });
            } catch (Exception e) {
                log.warn("预览槽位休眠扫描异常 app={}: {}", s.appId(), e.getMessage());
            }
        }
    }

    public Map<String, Object> start(String ws, String appId) throws Exception {
        AppRow app = requireServiceApp(ws, appId);
        startInternal(app);
        return statusView(ws, appId);
    }

    public Map<String, Object> stop(String ws, String appId) throws Exception {
        AppRow app = requireServiceApp(ws, appId);
        stopInternal(app);
        return statusView(ws, appId);
    }

    public Map<String, Object> sleep(String ws, String appId) throws Exception {
        AppRow app = requireServiceApp(ws, appId);
        sleepInternal(app);
        return statusView(ws, appId);
    }

    /** 管理员治理操作：按 appId 强行休眠（缩容到 0） */
    public Map<String, Object> adminSleep(String appId) throws Exception {
        AppRow app = apps.findById(appId).filter(AppRow::isService).orElseThrow(() -> ApiException.notFound("单体应用"));
        sleepInternal(app);
        return statusView(app.workspaceId(), appId);
    }

    /** 管理员治理操作：按 appId 强行停止 */
    public Map<String, Object> adminStop(String appId) throws Exception {
        AppRow app = apps.findById(appId).filter(AppRow::isService).orElseThrow(() -> ApiException.notFound("单体应用"));
        stopInternal(app);
        return statusView(app.workspaceId(), appId);
    }

    /** 管理员治理操作：按 appId 唤醒启动 */
    public Map<String, Object> adminStart(String appId) throws Exception {
        AppRow app = apps.findById(appId).filter(AppRow::isService).orElseThrow(() -> ApiException.notFound("单体应用"));
        startInternal(app);
        return statusView(app.workspaceId(), appId);
    }

    private void startInternal(AppRow app) throws Exception {
        ServiceRow cur = find(app.id()).orElseThrow(() -> new IllegalStateException("该应用尚未配置单体运行托管"));
        boolean previewOnly = (app.publishedVersionId() == null || app.publishedVersionId().isBlank())
                && cur.runningVersionId() == null
                && cur.previewVersionId() != null;
        if (previewOnly) {
            if ("stopped".equals(cur.status())) {
                jdbc.sql("update app_service set status = 'sleeping', preview_status = 'sleeping', updated_at = now() where app_id = ?")
                        .param(app.id()).update();
            }
            ensurePreviewAwake(app.id());
            return;
        }
        ensureAwake(app.id(), true);
    }

    public boolean isRunningNow(String appId, String slug) {
        return cachedIsRunning(appId, slug);
    }

    /** 检查单体应用（线上槽位或预览槽位任一）当前是否真正在运行，供管理台巡检与工作台状态校准使用。 */
    public boolean isEffectivelyRunning(String appId, String slug, String previewEndpointUrl) {
        if (cachedIsRunning(appId, slug)) return true;
        return previewEndpointUrl != null && !previewEndpointUrl.isBlank()
                && cachedIsRunning(previewAppId(appId), previewSlug(slug));
    }

    public String providerName() {
        return provider.name();
    }

    private void stopInternal(AppRow app) {
        ReentrantLock lock = lockFor(app.id());
        lock.lock();
        try {
            try { provider.stop(app.id(), app.slug()); } catch (Exception e) { log.warn("停止单体服务异常 app={}: {}", app.id(), e.getMessage()); }
            try { provider.stop(previewAppId(app.id()), previewSlug(app.slug())); } catch (Exception ignored) {}
            invalidateAppStatusCache(app.id(), app.slug());
            jdbc.sql("update app_service set status = 'stopped', "
                            + "preview_status = case when preview_version_id is not null then 'stopped' else preview_status end, "
                            + "updated_at = now() where app_id = ?")
                    .param(app.id()).update();
            logEvent(true, "SERVICE_STOP", app, "单体服务已停止：" + app.name(), null, Map.of("provider", provider.name()));
        } finally {
            lock.unlock();
        }
    }

    private void sleepInternal(AppRow app) {
        ReentrantLock lock = lockFor(app.id());
        lock.lock();
        try {
            try { provider.sleep(app.id(), app.slug()); } catch (Exception e) { log.warn("休眠单体服务异常 app={}: {}", app.id(), e.getMessage()); }
            try { provider.sleep(previewAppId(app.id()), previewSlug(app.slug())); } catch (Exception ignored) {}
            invalidateAppStatusCache(app.id(), app.slug());
            // 保留 preview_version_id 与 preview_endpoint_url，以便下次预览直接 0→1 原地唤醒而无需重新构建
            jdbc.sql("update app_service set status = 'sleeping', "
                            + "preview_status = case when preview_version_id is not null then 'sleeping' else preview_status end, "
                            + "updated_at = now() where app_id = ?")
                    .param(app.id()).update();
            logEvent(true, "SERVICE_SLEEP", app, "单体服务已休眠（缩容到 0）：" + app.name(), null, Map.of("provider", provider.name()));
        } finally {
            lock.unlock();
        }
    }

    public Map<String, Object> restart(String ws, String appId) throws Exception {
        AppRow app = requireServiceApp(ws, appId);
        ServiceRow cur = find(app.id()).orElseThrow(() -> ApiException.notFound("单体服务配置"));
        boolean hasLive = (app.publishedVersionId() != null && !app.publishedVersionId().isBlank()) || cur.runningVersionId() != null;
        boolean hasPreview = cur.previewVersionId() != null && !cur.previewVersionId().isBlank();
        ReentrantLock lock = lockFor(app.id());
        lock.lock();
        try {
            if (hasLive || !hasPreview) {
                provider.stop(app.id(), app.slug());
                jdbc.sql("update app_service set status = 'sleeping', updated_at = now() where app_id = ?").param(app.id()).update();
            }
            if (hasPreview) {
                try { provider.stop(previewAppId(app.id()), previewSlug(app.slug())); } catch (Exception ignored) {}
                jdbc.sql("update app_service set preview_status = 'sleeping', updated_at = now() where app_id = ?").param(app.id()).update();
            }
            invalidateAppStatusCache(app.id(), app.slug());
        } finally {
            lock.unlock();
        }
        if (hasLive || !hasPreview) {
            ensureAwake(app.id(), true);
        }
        if (hasPreview) {
            // 在 api 控制面重启预览槽位时通过 provider.wake 刷新环境变量 Secret（保存环境变量并重启生效）
            restartPreviewWithFreshEnv(app);
        }
        logEvent(true, "SERVICE_RESTART", app, "单体服务已重启：" + app.name(), null, Map.of("provider", provider.name()));
        return statusView(ws, appId);
    }

    private void restartPreviewWithFreshEnv(AppRow app) throws Exception {
        ReentrantLock lock = lockFor(app.id());
        lock.lock();
        try {
            ServiceRow s = find(app.id()).orElse(null);
            if (s == null || s.previewVersionId() == null || s.previewVersionId().isBlank()) return;
            VersionRow ver = versions.find(s.previewVersionId()).orElse(null);
            if (ver == null) return;
            String prevAppId = previewAppId(app.id());
            String prevSlug = previewSlug(app.slug());
            Path tempSrc = Files.createTempDirectory("zhiye-svc-prev-rst-");
            try {
                git.checkout(app.id(), ver.gitCommit(), tempSrc, "service");
                ServiceRuntimeProvider.DeploySpec spec = buildDeploySpec(app, s, ver, tempSrc, prevAppId, prevSlug);
                String ep = provider.wake(spec, null);
                putRuntimeStateCache(prevAppId, prevSlug, ServiceRuntimeProvider.WorkloadState.RUNNING);
                markPreviewRunningLocked(app, s, ep);
            } catch (Exception e) {
                invalidateRuntimeStatusCache(prevSlug);
                throw e;
            } finally {
                GitService.deleteRecursively(tempSrc);
            }
        } finally {
            lock.unlock();
        }
    }

    /** 软删除进入「最近删除」时仅停止运行进程并释放算力，完整保留 PostgreSQL Schema 与 /data 持久化卷，供管理员恢复应用后继续读写原数据。 */
    public void stopForTrash(AppRow app) {
        if (app == null || !app.isService()) return;
        stopInternal(app);
    }

    /** 永久清理（Purge）时彻底销毁运行时容器/目录、PVC 与独立 PostgreSQL Schema/角色。 */
    public void destroyForApp(AppRow app, boolean dropSchema) {
        if (app == null || !app.isService()) return;
        ReentrantLock lock = lockFor(app.id());
        lock.lock();
        try {
            ServiceRow s = find(app.id()).orElse(null);
            try {
                provider.destroy(previewAppId(app.id()), previewSlug(app.slug()));
            } catch (Exception ignored) {}
            try {
                provider.destroy(app.id(), app.slug());
            } catch (Exception e) {
                log.warn("销毁单体服务运行实例失败 app={}: {}", app.id(), e.getMessage());
            }
            invalidateAppStatusCache(app.id(), app.slug());
            if (dropSchema && s != null && s.pgSchema() != null) {
                dbService.dropSchemaAndRole(s.pgSchema(), s.pgRole());
            }
            jdbc.sql("update app_service set status = 'stopped', endpoint_url = null, updated_at = now() where app_id = ?").param(app.id()).update();
            logEvent(true, "SERVICE_DESTROY", app, "单体服务运行资源已彻底清理：" + app.name() + (dropSchema ? "（含数据库 Schema 与角色）" : ""),
                    null, Map.of("dropSchema", dropSchema, "provider", provider.name()));
        } finally {
            lock.unlock();
        }
    }

    public Map<String, Object> updateConfig(String ws, String appId, JsonNode body) {
        AppRow app = requireServiceApp(ws, appId);
        ServiceRow cur = find(app.id()).orElseThrow(() -> ApiException.notFound("单体服务配置"));
        String buildCmd = body.has("buildCmd") ? body.path("buildCmd").asText("").trim() : cur.buildCmd();
        String startCmd = body.has("startCmd") ? body.path("startCmd").asText("").trim() : cur.startCmd();
        int port = body.has("port") ? body.path("port").asInt(cur.port()) : cur.port();
        String healthPath = body.has("healthPath") ? body.path("healthPath").asText("/").trim() : cur.healthPath();
        int memoryMb = body.has("memoryMb") ? body.path("memoryMb").asInt(cur.memoryMb()) : cur.memoryMb();
        int cpuMillicores = body.has("cpuMillicores") ? body.path("cpuMillicores").asInt(cur.cpuMillicores()) : cur.cpuMillicores();
        int idleSleepMin = body.has("idleSleepMin") ? body.path("idleSleepMin").asInt(cur.idleSleepMin()) : cur.idleSleepMin();
        boolean pgEnabled = body.has("pgEnabled") ? body.path("pgEnabled").asBoolean(cur.pgEnabled()) : cur.pgEnabled();
        boolean pvcEnabled = body.has("pvcEnabled") ? body.path("pvcEnabled").asBoolean(cur.pvcEnabled()) : cur.pvcEnabled();
        int pvcSizeGi = body.has("pvcSizeGi") ? body.path("pvcSizeGi").asInt(cur.pvcSizeGi()) : cur.pvcSizeGi();

        if (port < 1024 || port > 65535) throw ApiException.validation("监听端口范围应为 1024～65535");
        if (memoryMb < 128 || memoryMb > props.maxMemoryMb())
            throw ApiException.validation("单应用内存配额上限为 " + props.maxMemoryMb() + " MB（1G），允许范围 128～" + props.maxMemoryMb() + " MB，超出上限不予部署");
        if (cpuMillicores < 100 || cpuMillicores > props.maxCpuMillicores())
            throw ApiException.validation("单应用 CPU 配额上限为 " + props.maxCpuMillicores() + " mCPU（1C），允许范围 100～" + props.maxCpuMillicores() + " mCPU，超出上限不予部署");
        if (!props.allowNeverSleep() && idleSleepMin < props.minIdleSleepMinutes())
            throw ApiException.validation("为避免闲置实例长期占用服务器资源，自动休眠时间须在 " + props.minIdleSleepMinutes() + "～10080 分钟（7 天）之间，默认 2880 分钟（2 天），不支持设为 0 常驻");
        if (idleSleepMin < 0 || idleSleepMin > 10080)
            throw ApiException.validation("闲置自动休眠时间范围应为 " + (props.allowNeverSleep() ? 0 : props.minIdleSleepMinutes()) + "～10080 分钟（7 天）");
        if (pvcSizeGi < 1 || pvcSizeGi > props.maxPvcSizeGi())
            throw ApiException.validation("持久化卷容量上限为 " + props.maxPvcSizeGi() + " Gi，允许范围 1～" + props.maxPvcSizeGi() + " Gi");
        if (healthPath.isEmpty() || !healthPath.startsWith("/")) healthPath = "/" + healthPath;
        if (buildCmd.length() > 500 || startCmd.length() > 500) throw ApiException.validation("构建/启动命令最多 500 字符");

        String pgSchema = cur.pgSchema();
        String pgRole = cur.pgRole();
        String pgPassEnc = cur.pgPasswordEnc();
        if (pgEnabled) {
            var provisioned = dbService.ensureSchema(app.id(), pgSchema, pgRole, pgPassEnc);
            pgSchema = provisioned.schema();
            pgRole = provisioned.role();
            pgPassEnc = provisioned.passwordEnc();
        }

        jdbc.sql("update app_service set build_cmd=?, start_cmd=?, port=?, health_path=?, memory_mb=?, cpu_millicores=?, "
                        + "idle_sleep_min=?, pg_enabled=?, pg_schema=?, pg_role=?, pg_password_enc=?, pvc_enabled=?, pvc_size_gi=?, updated_at=now() where app_id=?")
                .params(buildCmd, startCmd, port, healthPath, memoryMb, cpuMillicores, idleSleepMin,
                        pgEnabled, pgSchema, pgRole, pgPassEnc, pvcEnabled, pvcSizeGi, app.id())
                .update();
        logEvent(true, "SERVICE_CONFIG_UPDATE", app,
                "更新单体服务配置：" + app.name() + "（PG=" + pgEnabled + ", PVC=" + pvcEnabled + ", 休眠=" + idleSleepMin + "m）",
                null, Map.of("port", port, "memoryMb", memoryMb, "cpuMillicores", cpuMillicores, "pgEnabled", pgEnabled, "pvcEnabled", pvcEnabled, "idleSleepMin", idleSleepMin));
        return statusView(ws, appId);
    }

    public Map<String, Object> replaceEnvVars(String ws, String appId, JsonNode body) {
        AppRow app = requireServiceApp(ws, appId);
        JsonNode items = body == null ? null : body.get("vars");
        if (items == null || !items.isArray()) throw ApiException.validation("缺少 vars 数组");
        if (items.size() > 64) throw ApiException.validation("环境变量最多 64 个");

        Map<String, String> existingEnc = new LinkedHashMap<>();
        jdbc.sql("select env_key, value_enc from app_service_env where app_id = ?").param(app.id())
                .query((rs, i) -> Map.entry(rs.getString(1), rs.getString(2))).list()
                .forEach(e -> existingEnc.put(e.getKey(), e.getValue()));

        record EnvEntry(String key, String enc, boolean secret) {}
        List<EnvEntry> next = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (JsonNode n : items) {
            String k = n.path("key").asText("").trim();
            if (!ENV_KEY_RE.matcher(k).matches()) throw ApiException.validation("环境变量名不合法：" + k + "（仅允许字母、数字和下划线）");
            if (RESERVED_ENV.contains(k.toUpperCase(Locale.ROOT))) throw ApiException.validation("不能覆盖平台保留环境变量：" + k);
            if (!seen.add(k)) throw ApiException.validation("环境变量重复：" + k);
            boolean secret = n.path("secret").asBoolean(true);
            boolean keepExisting = n.path("keepExisting").asBoolean(false);
            String enc;
            if (keepExisting && existingEnc.containsKey(k)) {
                enc = existingEnc.get(k);
            } else {
                String val = n.path("value").asText("");
                if (val.length() > 8192) throw ApiException.validation("环境变量值过长：" + k);
                enc = crypto.encrypt(val);
            }
            next.add(new EnvEntry(k, enc, secret));
        }

        jdbc.sql("delete from app_service_env where app_id = ?").param(app.id()).update();
        for (EnvEntry e : next) {
            jdbc.sql("insert into app_service_env (app_id, env_key, value_enc, secret, updated_at) values (?,?,?,?,now())")
                    .params(app.id(), e.key(), e.enc(), e.secret()).update();
        }
        logEvent(true, "SERVICE_ENV_UPDATE", app, "更新单体服务环境变量：" + app.name() + "（共 " + next.size() + " 项）",
                null, Map.of("count", next.size()));
        return statusView(ws, appId);
    }

    public Map<String, Object> logs(String ws, String appId, int tail) {
        AppRow app = requireServiceApp(ws, appId);
        ServiceRow s = find(app.id()).orElse(null);
        String runtimeLogs = provider.logs(app.id(), app.slug(), tail);
        if ((runtimeLogs == null || runtimeLogs.isBlank()) && s != null && s.previewVersionId() != null) {
            runtimeLogs = provider.logs(previewAppId(app.id()), previewSlug(app.slug()), tail);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", s == null ? "stopped" : effectiveStatus(s));
        m.put("provider", provider.name());
        m.put("runtimeLogs", runtimeLogs);
        m.put("buildLog", s == null || s.buildLog() == null ? "" : s.buildLog());
        m.put("lastError", s == null ? null : s.lastError());
        return m;
    }

    /** 为编码 Agent 生成只读脱敏的运行态快照（不含任何密钥值，仅含状态、环境变量键名、PG 表结构与脱敏日志）。 */
    public ObjectNode inspectSnapshotForAgent(AppRow app) {
        if (app == null || !app.isService()) return null;
        ServiceRow s = find(app.id()).orElse(null);
        if (s == null) return null;
        ObjectNode root = Json.obj();
        ObjectNode svc = root.putObject("service");
        svc.put("status", effectiveStatus(s));
        svc.put("runtime", s.runtime() == null ? "" : s.runtime());
        svc.put("framework", s.framework() == null ? "" : s.framework());
        svc.put("healthPath", s.healthPath() == null ? "/api/health" : s.healthPath());
        if (s.buildCmd() != null) svc.put("buildCommand", s.buildCmd());
        if (s.startCmd() != null) svc.put("startCommand", s.startCmd());
        if (s.lastError() != null && !s.lastError().isBlank()) {
            svc.put("lastError", LogRedactor.redact(s.lastError()));
        }

        ArrayNode envKeys = root.putArray("envKeys");
        try {
            List<String> keys = jdbc.sql("select env_key from app_service_env where app_id = ? order by env_key")
                    .param(app.id()).query(String.class).list();
            keys.forEach(envKeys::add);
        } catch (Exception ignored) { }

        ArrayNode platformInjected = root.putArray("platformInjectedEnv");
        for (Map<String, String> item : buildPlatformInjectedEnvSummary(app, s)) {
            platformInjected.add(item.get("key"));
        }
        if (enterpriseConnectors != null) {
            ArrayNode connArr = root.putArray("connectors");
            try {
                for (Map<String, Object> c : enterpriseConnectors.listEnabledForWorkspace(app.workspaceId())) {
                    ObjectNode cn = connArr.addObject();
                    String kind = String.valueOf(c.getOrDefault("kind", ""));
                    cn.put("id", String.valueOf(c.getOrDefault("id", "")));
                    cn.put("name", String.valueOf(c.getOrDefault("name", "")));
                    cn.put("kind", kind);
                    if ("feishu_bot".equals(kind)) {
                        cn.put("boundToGroup", true);
                        cn.put("note", "自定义机器人 Webhook 已直接绑定目标飞书群，发卡片无需 FEISHU_GROUP_ID / groupId");
                    }
                }
            } catch (Exception ignored) { }
        }

        ObjectNode db = root.putObject("database");
        db.put("enabled", s.pgEnabled());
        if (s.pgEnabled() && s.pgSchema() != null && !s.pgSchema().isBlank()) {
            db.put("schemaName", s.pgSchema());
            ArrayNode tables = db.putArray("tables");
            try {
                Map<String, List<String>> byTable = new LinkedHashMap<>();
                jdbc.sql("""
                        select table_name, column_name, data_type
                          from information_schema.columns
                         where table_schema = ?
                         order by table_name, ordinal_position
                        """).param(s.pgSchema()).query(rs -> {
                    String tbl = rs.getString("table_name");
                    String col = rs.getString("column_name") + ":" + rs.getString("data_type");
                    byTable.computeIfAbsent(tbl, k -> new ArrayList<>()).add(col);
                });
                byTable.forEach((name, cols) -> {
                    ObjectNode tn = tables.addObject();
                    tn.put("name", name);
                    ArrayNode cn = tn.putArray("columns");
                    cols.stream().limit(40).forEach(cn::add);
                });
            } catch (Exception ignored) { }
        }

        String runtimeLogs = "";
        try {
            runtimeLogs = provider.logs(app.id(), app.slug(), 120);
            if ((runtimeLogs == null || runtimeLogs.isBlank()) && s.previewVersionId() != null) {
                runtimeLogs = provider.logs(previewAppId(app.id()), previewSlug(app.slug()), 120);
            }
        } catch (Exception ignored) { }
        String combined = (runtimeLogs == null ? "" : runtimeLogs.trim());
        if (combined.isEmpty() && s.buildLog() != null && !s.buildLog().isBlank()) {
            combined = s.buildLog().trim();
        }
        root.put("recentLogs", LogRedactor.redact(combined));
        return root;
    }

    public Map<String, Object> dockerfilePreview(String ws, String appId) throws Exception {
        AppRow app = requireServiceApp(ws, appId);
        ServiceRow s = find(app.id()).orElseThrow(() -> ApiException.notFound("单体服务配置"));
        String vid = app.currentVersionId();
        String custom = null;
        if (vid != null) {
            VersionRow v = versions.find(vid).orElse(null);
            if (v != null) {
                custom = git.readFile(app.id(), v.gitCommit(), "Dockerfile")
                        .map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
            }
        }
        boolean isCustom = custom != null && !custom.isBlank();
        String content = isCustom ? custom : DockerfileGenerator.generate(toSpec(s), props);
        return Map.of("custom", isCustom, "content", content);
    }

    public Map<String, Object> statusView(String ws, String appId) {
        AppRow app = requireServiceApp(ws, appId);
        ServiceRow s = find(app.id()).orElse(null);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("appId", app.id());
        m.put("slug", app.slug());
        m.put("provider", provider.name());
        m.put("k8sNamespace", props.isK8s() ? props.namespace() : null);
        if (s == null) {
            m.put("configured", false);
            m.put("status", "stopped");
            m.put("envVars", List.of());
            m.put("platformInjectedEnv", buildPlatformInjectedEnvSummary(app, null));
            m.put("releases", List.of());
            return m;
        }
        m.put("configured", true);
        m.put("runtime", s.runtime());
        m.put("framework", s.framework());
        m.put("frontendDir", s.frontendDir());
        m.put("backendDir", s.backendDir());
        m.put("buildCmd", s.buildCmd());
        m.put("startCmd", s.startCmd());
        m.put("port", s.port());
        m.put("healthPath", s.healthPath());
        m.put("memoryMb", s.memoryMb());
        m.put("cpuMillicores", s.cpuMillicores());
        m.put("idleSleepMin", s.idleSleepMin());
        m.put("pgEnabled", s.pgEnabled());
        m.put("pgSchema", s.pgSchema());
        m.put("pvcEnabled", s.pvcEnabled());
        m.put("pvcSizeGi", s.pvcSizeGi());
        m.put("status", effectiveStatus(s));
        m.put("desiredVersionId", s.desiredVersionId());
        m.put("runningVersionId", s.runningVersionId());
        m.put("publishedVersionId", app.publishedVersionId());
        m.put("previewVersionId", s.previewVersionId());
        String effPreviewStatus = effectivePreviewStatus(app, s);
        m.put("previewStatus", effPreviewStatus);
        m.put("liveReady", cachedIsRunning(app.id(), app.slug()));
        m.put("previewReady", s.previewVersionId() != null && cachedIsRunning(previewAppId(app.id()), previewSlug(app.slug())));
        m.put("hasUnpublishedChanges", app.currentVersionId() != null && !Objects.equals(app.currentVersionId(), app.publishedVersionId()));
        m.put("imageRef", s.imageRef());
        m.put("lastAccessAt", Db.iso(s.lastAccessAt()));
        m.put("lastStartedAt", Db.iso(s.lastStartedAt()));
        m.put("lastError", s.lastError());
        m.put("updatedAt", Db.iso(s.updatedAt()));

        List<Map<String, Object>> envList = jdbc.sql("select env_key, value_enc, secret, updated_at from app_service_env where app_id = ? order by env_key")
                .param(app.id()).query((rs, i) -> {
                    boolean sec = rs.getBoolean("secret");
                    Map<String, Object> em = new LinkedHashMap<>();
                    em.put("key", rs.getString("env_key"));
                    em.put("secret", sec);
                    em.put("value", sec ? "••••••••" : crypto.decrypt(rs.getString("value_enc")));
                    em.put("hasValue", true);
                    em.put("updatedAt", Db.iso(Db.ts(rs, "updated_at")));
                    return em;
                }).list();
        m.put("envVars", envList);
        m.put("platformInjectedEnv", buildPlatformInjectedEnvSummary(app, s));

        m.put("releases", buildReleaseRows(app, s));
        m.put("canPromotePreview", s.previewVersionId() != null && !s.previewVersionId().isBlank()
                && ("running".equals(effPreviewStatus) || "sleeping".equals(effPreviewStatus)));
        if (s.lastError() != null && !s.lastError().isBlank()) {
            var diag = diagnoseFailure(s.lastError(), s.buildLog(), s, app);
            if (diag != null) m.put("diagnosis", diag.toMap());
        }
        m.put("quota", quotaUsageView(ws));
        return m;
    }

    /** 结构化部署诊断报告（供前端告警卡片与 AI 一键自愈使用）。 */
    public Map<String, Object> diagnosisView(String ws, String appId) {
        AppRow app = requireServiceApp(ws, appId);
        ServiceRow s = find(app.id()).orElseThrow(() -> ApiException.notFound("单体服务配置"));
        String rtLogs = "";
        try {
            rtLogs = provider.logs(app.id(), app.slug(), 120);
            if ((rtLogs == null || rtLogs.isBlank()) && s.previewVersionId() != null) {
                rtLogs = provider.logs(previewAppId(app.id()), previewSlug(app.slug()), 120);
            }
        } catch (Exception ignored) {}
        DeployDiagnosisService svc = diagnosisService != null ? diagnosisService : new DeployDiagnosisService();
        var d = svc.diagnose(s.lastError(), s.buildLog(), rtLogs, s.runtime(), s.port(), s.healthPath());
        Map<String, Object> out = new LinkedHashMap<>(d.toMap());
        out.put("status", effectiveStatus(s));
        out.put("runtime", s.runtime());
        out.put("framework", s.framework());
        return out;
    }

    /** 采集应用实时运行指标与历史发布 SLA 统计。 */
    public Map<String, Object> metricsView(String ws, String appId) {
        AppRow app = requireServiceApp(ws, appId);
        ServiceRow s = find(app.id()).orElse(null);
        ServiceRuntimeProvider.RuntimeMetrics rm = provider.metrics(app.id(), app.slug());
        if (!rm.running() && s != null && s.previewVersionId() != null) {
            rm = provider.metrics(previewAppId(app.id()), previewSlug(app.slug()));
        }
        Map<String, Object> stats = jdbc.sql("""
                select count(*) as total,
                       count(*) filter (where status = 'succeeded') as ok_cnt,
                       coalesce(avg(duration_ms) filter (where status = 'succeeded' and duration_ms is not null), 0)::bigint as avg_ms,
                       coalesce(max(duration_ms) filter (where status = 'succeeded'), 0)::bigint as max_ms
                  from app_service_release
                 where app_id = ?
                """).param(app.id()).query((rs, i) -> {
            long total = rs.getLong("total");
            long ok = rs.getLong("ok_cnt");
            Map<String, Object> st = new LinkedHashMap<>();
            st.put("totalReleases", total);
            st.put("succeededReleases", ok);
            st.put("successRate", total == 0 ? 100.0 : Math.round(ok * 1000.0 / total) / 10.0);
            st.put("avgBuildMs", rs.getLong("avg_ms"));
            st.put("maxBuildMs", rs.getLong("max_ms"));
            return st;
        }).single();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("provider", rm.provider());
        m.put("running", rm.running());
        m.put("pid", rm.pid());
        m.put("port", rm.port());
        m.put("rssMb", rm.rssMb());
        m.put("cpuPercent", rm.cpuPercent());
        m.put("uptimeSeconds", rm.uptimeSeconds());
        m.put("memoryLimitMb", s == null ? props.maxMemoryMb() : s.memoryMb());
        m.put("cpuLimitMillicores", s == null ? props.maxCpuMillicores() : s.cpuMillicores());
        m.put("releases", stats);
        return m;
    }

    /** 在线 PostgreSQL 表浏览（严格限定本应用专属 pg_schema）。 */
    public Map<String, Object> listDbTables(String ws, String appId) {
        AppRow app = requireServiceApp(ws, appId);
        ServiceRow s = find(app.id()).orElseThrow(() -> ApiException.notFound("单体服务配置"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("pgEnabled", s.pgEnabled());
        m.put("schema", s.pgSchema());
        m.put("role", s.pgRole());
        m.put("tables", s.pgEnabled() && s.pgSchema() != null ? dbService.listTables(s.pgSchema()) : List.of());
        return m;
    }

    /** 只读数据表预览（仅允许本应用专属 Schema 下的真实表，上限 50 行，免写 SQL）。 */
    public Map<String, Object> previewDbTable(String ws, String appId, String tableName, int limit) {
        AppRow app = requireServiceApp(ws, appId);
        ServiceRow s = find(app.id()).orElseThrow(() -> ApiException.notFound("单体服务配置"));
        if (!s.pgEnabled()) {
            throw ApiException.validation("请先在「运行与存储配置」开启并保存「托管 PostgreSQL Schema」");
        }
        return dbService.previewTable(s.pgSchema(), s.pgRole(), s.pgPasswordEnc(), tableName, limit);
    }

    /** 在线 PostgreSQL 受控 SQL 查询（使用该应用专属最小权限 PG 角色执行，内核级隔离）。 */
    public Map<String, Object> queryDb(String ws, String appId, String sql, boolean allowWrite, int limit) {
        AppRow app = requireServiceApp(ws, appId);
        ServiceRow s = find(app.id()).orElseThrow(() -> ApiException.notFound("单体服务配置"));
        if (!s.pgEnabled()) {
            throw ApiException.validation("请先在「运行与存储配置」开启并保存「托管 PostgreSQL Schema」");
        }
        return dbService.executeScopedSql(s.pgSchema(), s.pgRole(), s.pgPasswordEnc(), sql, allowWrite, limit);
    }

    private Map<String, Object> quotaUsageView(String ws) {
        int[] wsActive = workspaceActiveUsage(ws, "");
        long wsCount = jdbc.sql("select count(*) from app where workspace_id = ? and project_kind = 'service' and deleted_at is null")
                .param(ws).query(Long.class).single();
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("maxMemoryMb", props.maxMemoryMb());
        q.put("maxCpuMillicores", props.maxCpuMillicores());
        q.put("maxPvcSizeGi", props.maxPvcSizeGi());
        q.put("minIdleSleepMinutes", props.minIdleSleepMinutes());
        q.put("allowNeverSleep", props.allowNeverSleep());
        q.put("maxServicesPerWorkspace", props.maxServicesPerWorkspace());
        q.put("workspaceServiceCount", wsCount);
        q.put("maxWorkspaceRunningMemoryMb", props.maxWorkspaceRunningMemoryMb());
        q.put("maxWorkspaceRunningCpuMillicores", props.maxWorkspaceRunningCpuMillicores());
        q.put("workspaceRunningMemoryMb", wsActive[0]);
        q.put("workspaceRunningCpuMillicores", wsActive[1]);
        return q;
    }

    private void checkWorkspaceServiceCount(String ws, String excludingAppId) {
        long existing = jdbc.sql("select count(*) from app where workspace_id = ? and project_kind = 'service' and deleted_at is null and id <> ?")
                .params(ws, excludingAppId).query(Long.class).single();
        if (existing >= props.maxServicesPerWorkspace()) {
            throw new ApiException(HttpStatus.CONFLICT, "SERVICE_QUOTA_EXCEEDED",
                    "单个工作空间最多创建 " + props.maxServicesPerWorkspace() + " 个单体后端服务（当前已有 " + existing + " 个），请先删除不用的服务后重试");
        }
    }

    /** 统计单个工作空间当前活跃槽位（同时计入线上槽位与独立预览槽位，避免未发布仅预览应用双倍计数）。 */
    public int[] workspaceActiveUsage(String ws, String excludingAppId) {
        return jdbc.sql("""
                select coalesce(sum(s.memory_mb * (
                         case
                           when s.running_version_id is not null then
                             (case when s.status in ('running', 'building') then 1 else 0 end)
                             + (case when s.preview_status in ('running', 'building') then 1 else 0 end)
                           when s.status in ('running', 'building') or s.preview_status in ('running', 'building') then 1
                           else 0
                         end
                       )), 0),
                       coalesce(sum(s.cpu_millicores * (
                         case
                           when s.running_version_id is not null then
                             (case when s.status in ('running', 'building') then 1 else 0 end)
                             + (case when s.preview_status in ('running', 'building') then 1 else 0 end)
                           when s.status in ('running', 'building') or s.preview_status in ('running', 'building') then 1
                           else 0
                         end
                       )), 0)
                from app_service s join app a on a.id = s.app_id
                where a.workspace_id = ? and a.deleted_at is null
                  and (s.status in ('running', 'building') or s.preview_status in ('running', 'building'))
                  and s.app_id <> ?
                """).params(ws, excludingAppId)
                .query((rs, i) -> new int[]{rs.getInt(1), rs.getInt(2)}).single();
    }

    /** 统计全平台当前活跃槽位（同时计入线上槽位与独立预览槽位，防止预览槽位绕过集群容量池上限）。 */
    public int[] platformActiveUsage(String excludingAppId) {
        return jdbc.sql("""
                select coalesce(sum(s.memory_mb * (
                         case
                           when s.running_version_id is not null then
                             (case when s.status in ('running', 'building') then 1 else 0 end)
                             + (case when s.preview_status in ('running', 'building') then 1 else 0 end)
                           when s.status in ('running', 'building') or s.preview_status in ('running', 'building') then 1
                           else 0
                         end
                       )), 0),
                       coalesce(sum(s.cpu_millicores * (
                         case
                           when s.running_version_id is not null then
                             (case when s.status in ('running', 'building') then 1 else 0 end)
                             + (case when s.preview_status in ('running', 'building') then 1 else 0 end)
                           when s.status in ('running', 'building') or s.preview_status in ('running', 'building') then 1
                           else 0
                         end
                       )), 0)
                from app_service s join app a on a.id = s.app_id
                where a.deleted_at is null
                  and (s.status in ('running', 'building') or s.preview_status in ('running', 'building'))
                  and s.app_id <> ?
                """).param(excludingAppId)
                .query((rs, i) -> new int[]{rs.getInt(1), rs.getInt(2)}).single();
    }

    private void enforceRunQuota(AppRow app, ServiceRow target) {
        if (target.memoryMb() > props.maxMemoryMb() || target.cpuMillicores() > props.maxCpuMillicores()) {
            throw ApiException.validation("该服务配置（" + target.memoryMb() + " MB / " + target.cpuMillicores()
                    + " mCPU）超出单应用上限（" + props.maxMemoryMb() + " MB / " + props.maxCpuMillicores() + " mCPU），请下调配额后再部署");
        }
        int[] wsUsed = workspaceActiveUsage(app.workspaceId(), app.id());
        if (wsUsed[0] + target.memoryMb() > props.maxWorkspaceRunningMemoryMb()) {
            throw new ApiException(HttpStatus.CONFLICT, "SERVICE_QUOTA_EXCEEDED",
                    "当前工作空间运行中服务内存已用 " + wsUsed[0] + " MB，启动本服务需 " + target.memoryMb()
                            + " MB，将超出个人运行上限 " + props.maxWorkspaceRunningMemoryMb() + " MB；请先休眠或停止其他闲置服务");
        }
        if (wsUsed[1] + target.cpuMillicores() > props.maxWorkspaceRunningCpuMillicores()) {
            throw new ApiException(HttpStatus.CONFLICT, "SERVICE_QUOTA_EXCEEDED",
                    "当前工作空间运行中服务 CPU 已用 " + wsUsed[1] + " mCPU，启动本服务需 " + target.cpuMillicores()
                            + " mCPU，将超出个人运行上限 " + props.maxWorkspaceRunningCpuMillicores() + " mCPU；请先休眠或停止其他闲置服务");
        }
        int[] platUsed = platformActiveUsage(app.id());
        if (platUsed[0] + target.memoryMb() > props.maxPlatformRunningMemoryMb()
                || platUsed[1] + target.cpuMillicores() > props.maxPlatformRunningCpuMillicores()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PLATFORM_CAPACITY_EXCEEDED",
                    "平台单体服务运行资源池已达上限（内存 " + platUsed[0] + "/" + props.maxPlatformRunningMemoryMb()
                            + " MB），暂不予部署；请联系管理员休眠闲置实例或扩容");
        }
    }

    private record PrebuiltCand(String id, String imageRef, String artifactDir) {}

    private Optional<PrebuiltCand> findPrebuiltCandidateByReleaseId(String appId, String versionId, String releaseId) {
        Optional<PrebuiltCand> cand = jdbc.sql("""
                select id, image_ref, artifact_dir
                  from app_service_release
                 where id = ? and app_id = ? and version_id = ? and status = 'succeeded'
                 limit 1
                """).params(releaseId, appId, versionId)
                .query((rs, i) -> new PrebuiltCand(rs.getString("id"), rs.getString("image_ref"), rs.getString("artifact_dir")))
                .optional();
        if (cand.isEmpty()) return Optional.empty();
        PrebuiltCand c = cand.get();
        boolean hasLocalSnap = c.artifactDir() != null && !c.artifactDir().isBlank() && Files.isDirectory(Path.of(c.artifactDir()).resolve("work"));
        boolean hasK8sImage = props.isK8s() && c.imageRef() != null && !c.imageRef().isBlank();
        return (hasLocalSnap || hasK8sImage) ? Optional.of(c) : Optional.empty();
    }

    private Optional<PrebuiltCand> findPrebuiltCandidate(String appId, String versionId) {
        Optional<PrebuiltCand> previewCand = jdbc.sql("""
                select id, image_ref, artifact_dir
                  from app_service_release
                 where app_id = ? and version_id = ? and status = 'succeeded'
                 order by started_at desc
                 limit 1
                """).params(appId, versionId)
                .query((rs, i) -> new PrebuiltCand(rs.getString("id"), rs.getString("image_ref"), rs.getString("artifact_dir")))
                .optional();
        if (previewCand.isEmpty()) return Optional.empty();
        PrebuiltCand c = previewCand.get();
        boolean hasLocalSnap = c.artifactDir() != null && !c.artifactDir().isBlank() && Files.isDirectory(Path.of(c.artifactDir()).resolve("work"));
        boolean hasK8sImage = props.isK8s() && c.imageRef() != null && !c.imageRef().isBlank();
        return (hasLocalSnap || hasK8sImage) ? Optional.of(c) : Optional.empty();
    }

    private ServiceRow deployOrPromoteLocked(AppRow app, VersionRow ver) throws Exception {
        Optional<PrebuiltCand> cand = findPrebuiltCandidate(app.id(), ver.id());
        if (cand.isPresent()) {
            PrebuiltCand c = cand.get();
            return deployWithPrebuiltCandidateLocked(app, ver, c.id(), c.imageRef(), c.artifactDir(), "promote");
        }
        return deployLocked(app, ver);
    }

    private ServiceRow deployWithPrebuiltCandidateLocked(AppRow app, VersionRow ver, String sourceReleaseId,
                                                         String existingImageRef, String artifactDirStr, String actionKind) throws Exception {
        ServiceRow cur = reconcileLegacyManagedPostgres(app, ver, find(app.id()).orElseThrow());
        cur = reconcileWorkflowStart(app, ver, cur);
        enforceRunQuota(app, cur);
        String relId = Ids.newId("srel");
        long t0 = System.currentTimeMillis();
        jdbc.sql("insert into app_service_release (id, app_id, version_id, slot, status, promoted_from_release_id) values (?,?,?,?,?,?)")
                .params(relId, app.id(), ver.id(), "live", "building", sourceReleaseId).update();
        if (deployLogBroadcaster != null) deployLogBroadcaster.reset(app.id(), actionKind, ver.id());

        if (cur.pgEnabled()) {
            var p = dbService.ensureSchema(app.id(), cur.pgSchema(), cur.pgRole(), cur.pgPasswordEnc());
            jdbc.sql("update app_service set pg_schema=?, pg_role=?, pg_password_enc=? where app_id=?")
                    .params(p.schema(), p.role(), p.passwordEnc(), app.id()).update();
            cur = find(app.id()).orElseThrow();
        }

        Path tempSrc = Files.createTempDirectory("zhiye-svc-promo-");
        try {
            git.checkout(app.id(), ver.gitCommit(), tempSrc, "service");
            ServiceRuntimeProvider.DeploySpec spec = buildDeploySpec(app, cur, ver, tempSrc);
            Path snapPath = (artifactDirStr == null || artifactDirStr.isBlank()) ? null : Path.of(artifactDirStr);
            ServiceRuntimeProvider.DeployResult res = provider.deployPrebuilt(spec, existingImageRef, snapPath);
            putRuntimeStateCache(app.id(), app.slug(), ServiceRuntimeProvider.WorkloadState.RUNNING);
            long durationMs = System.currentTimeMillis() - t0;

            jdbc.sql("update app_service set status = 'running', running_version_id = ?, desired_version_id = ?, image_ref = ?, endpoint_url = ?, "
                            + "build_log = ?, last_error = null, last_started_at = now(), last_access_at = now(), updated_at = now() where app_id = ?")
                    .params(ver.id(), ver.id(), res.imageRef(), res.endpointUrl(), truncate(res.buildLog(), 64_000), app.id()).update();
            jdbc.sql("update app_service_release set status = 'succeeded', image_ref = ?, artifact_dir = ?, duration_ms = ?, build_log = ?, finished_at = now() where id = ?")
                    .params(res.imageRef(), res.artifactDir(), durationMs, truncate(res.buildLog(), 64_000), relId).update();
            String evtAction = "rollback".equals(actionKind) ? "SERVICE_ROLLBACK" : "SERVICE_PROMOTE";
            String evtLabel = "rollback".equals(actionKind) ? "秒级回滚成功" : "0 重建晋升上线成功";
            logEvent(true, evtAction, app, "单体服务" + evtLabel + "：" + app.name() + "（V" + ver.number() + "，" + durationMs + "ms）",
                    truncate(res.buildLog(), 12_000), Map.of("versionId", ver.id(), "sourceReleaseId", sourceReleaseId, "releaseId", relId, "durationMs", durationMs));
            return find(app.id()).orElseThrow();
        } catch (Exception e) {
            long durationMs = System.currentTimeMillis() - t0;
            String msg = deployErrorText(e);
            var diag = diagnoseFailure(msg, msg, cur, app);
            jdbc.sql("update app_service_release set status = 'failed', error = ?, build_log = ?, duration_ms = ?, error_category = ?, diagnosis_json = ?::jsonb, finished_at = now() where id = ?")
                    .params(msg, msg, durationMs, diag == null ? null : diag.category(), diag == null ? null : Json.write(diag.toMap()), relId).update();
            // 蓝绿切流失败时若线上旧实例仍存活，保留 running 状态仅写入 last_error，绝不误报宕机
            boolean stillAlive = freshIsRunning(app.id(), app.slug());
            jdbc.sql("update app_service set status = ?, last_error = ?, build_log = ?, updated_at = now() where app_id = ?")
                    .params(stillAlive ? "running" : "failed", msg, msg, app.id()).update();
            throw e;
        } finally {
            GitService.deleteRecursively(tempSrc);
        }
    }

    private ServiceRow deployLocked(AppRow app, VersionRow ver) throws Exception {
        ServiceRow cur = reconcileLegacyManagedPostgres(app, ver, find(app.id()).orElseThrow());
        cur = reconcileWorkflowStart(app, ver, cur);
        enforceRunQuota(app, cur);
        String relId = Ids.newId("srel");
        long t0 = System.currentTimeMillis();
        jdbc.sql("insert into app_service_release (id, app_id, version_id, slot, status) values (?,?,?,?,?)")
                .params(relId, app.id(), ver.id(), "live", "building").update();
        jdbc.sql("update app_service set status = 'building', desired_version_id = ?, last_error = null, updated_at = now() where app_id = ?")
                .params(ver.id(), app.id()).update();
        if (deployLogBroadcaster != null) deployLogBroadcaster.reset(app.id(), "live", ver.id());

        // 若已开启 PG 托管，确保 Schema 与凭证就绪
        if (cur.pgEnabled()) {
            var p = dbService.ensureSchema(app.id(), cur.pgSchema(), cur.pgRole(), cur.pgPasswordEnc());
            jdbc.sql("update app_service set pg_schema=?, pg_role=?, pg_password_enc=? where app_id=?")
                    .params(p.schema(), p.role(), p.passwordEnc(), app.id()).update();
            cur = find(app.id()).orElseThrow();
        }

        Path tempSrc = Files.createTempDirectory("zhiye-svc-src-");
        try {
            git.checkout(app.id(), ver.gitCommit(), tempSrc, "service");
            ServiceRuntimeProvider.DeploySpec spec = buildDeploySpec(app, cur, ver, tempSrc);
            ServiceRuntimeProvider.DeployResult res = provider.deploy(spec);
            putRuntimeStateCache(app.id(), app.slug(), ServiceRuntimeProvider.WorkloadState.RUNNING);
            long durationMs = System.currentTimeMillis() - t0;

            jdbc.sql("update app_service set status = 'running', running_version_id = ?, image_ref = ?, endpoint_url = ?, "
                            + "build_log = ?, last_error = null, last_started_at = now(), last_access_at = now(), updated_at = now() where app_id = ?")
                    .params(ver.id(), res.imageRef(), res.endpointUrl(), truncate(res.buildLog(), 64_000), app.id()).update();
            jdbc.sql("update app_service_release set status = 'succeeded', image_ref = ?, artifact_dir = ?, duration_ms = ?, build_log = ?, finished_at = now() where id = ?")
                    .params(res.imageRef(), res.artifactDir(), durationMs, truncate(res.buildLog(), 64_000), relId).update();
            logEvent(true, "SERVICE_DEPLOY", app, "单体服务部署成功：" + app.name() + "（" + cur.runtime() + " / " + cur.framework() + "，" + durationMs + "ms）",
                    truncate(res.buildLog(), 12_000), Map.of("runtime", cur.runtime(), "framework", cur.framework(), "imageRef", res.imageRef(), "provider", provider.name(), "releaseId", relId, "durationMs", durationMs));
            return find(app.id()).orElseThrow();
        } catch (Exception e) {
            long durationMs = System.currentTimeMillis() - t0;
            String msg = deployErrorText(e);
            var diag = diagnoseFailure(msg, msg, cur, app);
            boolean stillAlive = freshIsRunning(app.id(), app.slug());
            jdbc.sql("update app_service set status = ?, last_error = ?, build_log = ?, updated_at = now() where app_id = ?")
                    .params(stillAlive ? "running" : "failed", msg, msg, app.id()).update();
            jdbc.sql("update app_service_release set status = 'failed', error = ?, build_log = ?, duration_ms = ?, error_category = ?, diagnosis_json = ?::jsonb, finished_at = now() where id = ?")
                    .params(msg, msg, durationMs, diag == null ? null : diag.category(), diag == null ? null : Json.write(diag.toMap()), relId).update();
            logEvent(false, "SERVICE_DEPLOY", app, "单体服务部署失败：" + app.name() + " · " + truncate(msg, 180),
                    msg, Map.of("runtime", cur.runtime(), "framework", cur.framework(), "provider", provider.name(), "releaseId", relId));
            throw e;
        } finally {
            GitService.deleteRecursively(tempSrc);
        }
    }

    private DeployDiagnosisService.Diagnosis diagnoseFailure(String error, String buildLog, ServiceRow cur, AppRow app) {
        try {
            DeployDiagnosisService svc = diagnosisService != null ? diagnosisService : new DeployDiagnosisService();
            String rtLogs = "";
            try { rtLogs = provider.logs(app.id(), app.slug(), 80); } catch (Exception ignored) {}
            return svc.diagnose(error, buildLog, rtLogs, cur.runtime(), cur.port(), cur.healthPath());
        } catch (Exception ignored) {
            return null;
        }
    }

    private ServiceRuntimeProvider.DeploySpec buildDeploySpec(AppRow app, ServiceRow s, VersionRow ver, Path sourceDir) throws Exception {
        return buildDeploySpec(app, s, ver, sourceDir, app.id(), app.slug());
    }

    private ServiceRuntimeProvider.DeploySpec buildDeploySpec(AppRow app, ServiceRow s, VersionRow ver, Path sourceDir,
                                                              String targetAppId, String targetSlug) throws Exception {
        Map<String, String> env = new LinkedHashMap<>();
        jdbc.sql("select env_key, value_enc from app_service_env where app_id = ?").param(app.id())
                .query((rs, i) -> Map.entry(rs.getString(1), rs.getString(2))).list()
                .forEach(e -> env.put(e.getKey(), crypto.decrypt(e.getValue())));

        if (s.pgEnabled()) {
            var p = dbService.ensureSchema(app.id(), s.pgSchema(), s.pgRole(), s.pgPasswordEnc());
            env.put("DATABASE_URL", p.databaseUrl());
            env.put("JDBC_DATABASE_URL", p.jdbcUrl());
            env.put("PG_SCHEMA", p.schema());
        }
        // 自动注入平台受控企业连接器网关地址与本应用专属签名令牌（零明文飞书密钥进容器）
        if (enterpriseConnectors != null) {
            String apiBase = resolveInternalConnectorApiBase();
            env.put("ZHIYE_CONNECTOR_API", apiBase);
            env.put("ZHIYE_CONNECTOR_TOKEN", enterpriseConnectors.issueAppConnectorToken(app.id()));
            String defaultBotId = enterpriseConnectors.defaultEnabledConnectorId(app.workspaceId(), "feishu_bot");
            if (!defaultBotId.isBlank()) {
                env.put("ZHIYE_FEISHU_BOT_ID", defaultBotId);
            }
        }
        if (appStorage != null && appStorage.isOn(app.id())) {
            String apiBase = resolveInternalConnectorApiBase().replaceFirst("/internal/app-connectors$", "");
            env.put("ZHIYE_STORAGE_API", apiBase + "/cloud/" + app.id());
            env.put("ZHIYE_STORAGE_TOKEN", appStorage.serviceToken(app.id()));
        }

        Path customDf = sourceDir.resolve("Dockerfile");
        String dockerfile = Files.isRegularFile(customDf)
                ? Files.readString(customDf, StandardCharsets.UTF_8)
                : DockerfileGenerator.generate(toSpec(s), props);

        return new ServiceRuntimeProvider.DeploySpec(
                targetAppId, targetSlug, ver.id(), s.runtime(), s.framework(), s.frontendDir(), s.backendDir(),
                s.buildCmd(), s.startCmd(), s.port(), s.healthPath(), s.memoryMb(), s.cpuMillicores(),
                s.pvcEnabled(), s.pvcSizeGi(), sourceDir, dockerfile, env);
    }

    /** 解析运行态容器回调织页连接器网关的完整 URL（K8s 走集群内部 Service，本地走回环端口）。 */
    String resolveInternalConnectorApiBase() {
        String configured = props.resolvedInternalApiBase();
        if (configured != null && !configured.isBlank()) {
            return configured + "/internal/app-connectors";
        }
        return (serverPort != null ? serverPort.selfBase() : "http://127.0.0.1:8080") + "/internal/app-connectors";
    }

    /** 返回脱敏的平台自动注入环境变量说明清单（仅键名与用途，绝不含任何密钥值）。 */
    private List<Map<String, String>> buildPlatformInjectedEnvSummary(AppRow app, ServiceRow s) {
        List<Map<String, String>> list = new ArrayList<>();
        list.add(Map.of("key", "PORT", "desc", "服务监听端口（平台动态分配）"));
        list.add(Map.of("key", "DATA_DIR", "desc", "应用持久化数据目录"));
        if (s != null && s.pgEnabled()) {
            list.add(Map.of("key", "DATABASE_URL", "desc", "独立托管 PostgreSQL 连接串"));
            list.add(Map.of("key", "JDBC_DATABASE_URL", "desc", "Java JDBC PostgreSQL 连接串"));
            list.add(Map.of("key", "PG_SCHEMA", "desc", "当前应用隔离 Schema 名称"));
        }
        if (enterpriseConnectors != null) {
            list.add(Map.of("key", "ZHIYE_CONNECTOR_API", "desc", "平台企业连接器网关（飞书机器人/多维表格/数据源免密代理）"));
            list.add(Map.of("key", "ZHIYE_CONNECTOR_TOKEN", "desc", "当前应用专属签名调用令牌（工作空间隔离，零明文密钥）"));
            String botId = app == null ? "" : enterpriseConnectors.defaultEnabledConnectorId(app.workspaceId(), "feishu_bot");
            if (!botId.isBlank()) {
                list.add(Map.of("key", "ZHIYE_FEISHU_BOT_ID", "desc", "默认飞书群机器人连接器 ID（已绑定目标群，免配群 ID）"));
            }
        }
        if (appStorage != null && appStorage.isOn(app.id())) {
            list.add(Map.of("key", "ZHIYE_STORAGE_API", "desc", "当前应用专属对象存储回调接口"));
            list.add(Map.of("key", "ZHIYE_STORAGE_TOKEN", "desc", "对象存储受控调用令牌（不暴露 S3 密钥）"));
        }
        return list;
    }

    private Optional<ServiceRuntimeDetector.Spec> detectFromCommit(String appId, String commit) throws Exception {
        var entries = git.listFiles(appId, commit);
        Set<String> paths = new LinkedHashSet<>();
        for (var e : entries) paths.add(e.path());
        return ServiceRuntimeDetector.detect(paths, p -> {
            try {
                return git.readFile(appId, commit, p).map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
            } catch (Exception ex) {
                return null;
            }
        });
    }

    private static ServiceRuntimeDetector.Spec toSpec(ServiceRow s) {
        return new ServiceRuntimeDetector.Spec(s.runtime(), s.framework(), s.frontendDir(), s.backendDir(),
                s.buildCmd(), s.startCmd(), s.port(), s.healthPath(), s.memoryMb(), s.cpuMillicores());
    }

    private String effectiveStatus(ServiceRow s) {
        if ("running".equals(s.status())) {
            AppRow app = apps.findById(s.appId()).orElse(null);
            if (app != null) {
                boolean liveUp = cachedIsRunning(app.id(), app.slug());
                boolean prevUp = s.previewVersionId() != null && cachedIsRunning(previewAppId(app.id()), previewSlug(app.slug()));
                if (!liveUp && !prevUp) {
                    return "sleeping";
                }
            }
        }
        return s.status();
    }

    private String effectivePreviewStatus(AppRow app, ServiceRow s) {
        if (s == null || s.previewStatus() == null) return null;
        if ("running".equals(s.previewStatus()) && app != null && s.previewVersionId() != null) {
            if (!cachedIsRunning(previewAppId(app.id()), previewSlug(app.slug()))) {
                return "sleeping";
            }
        }
        return s.previewStatus();
    }

    private AppRow requireServiceApp(String ws, String appId) {
        AppRow app = apps.find(ws, appId).orElseThrow(() -> ApiException.notFound("应用"));
        if (!app.isService()) throw ApiException.validation("该应用不是单体后端托管类型（projectKind=" + app.projectKind() + "）");
        return app;
    }

    private ReentrantLock lockFor(String appId) {
        return appLocks.computeIfAbsent(appId, k -> new ReentrantLock());
    }

    private void logEvent(boolean ok, String action, AppRow app, String summary, String detail, Map<String, Object> meta) {
        if (platformLogs == null || app == null) return;
        try {
            if (ok) {
                platformLogs.info("service_runtime", action, app.workspaceId(), null, app.id(), null, summary, detail, meta);
            } else {
                platformLogs.error("service_runtime", action, app.workspaceId(), null, app.id(), null, 500, null, summary, detail, meta);
            }
        } catch (Exception ignored) {}
    }

    /** 区分平台只读安全配置错误与真正的共享 NFS 瞬时只读故障，避免误导排查方向。 */
    static String deployErrorText(Exception e) {
        String raw = LogRedactor.redact(truncate(e.getMessage(), 4000));
        if (raw == null) return "";
        if (raw.contains("只读安全运行环境") || raw.contains("只读站点网关") || raw.contains("平台配置错误") || raw.contains("只读容器根文件系统") || raw.contains("非 NFS 瞬时故障")) {
            return raw;
        }
        if (raw.contains("Read-only file system") || raw.contains("EROFS")) {
            return "共享存储瞬时只读，构建暂存目录写入失败；请稍后重试，若持续出现请联系基础架构检查 NFS 存储。原始错误："
                    + raw;
        }
        return raw;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
