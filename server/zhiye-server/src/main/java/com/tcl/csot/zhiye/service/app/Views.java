package com.tcl.csot.zhiye.service.app;

import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.repository.DraftRepository;
import com.tcl.csot.zhiye.repository.MessageRepository;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.util.Db;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.repository.TaskRepository;
import com.tcl.csot.zhiye.entity.TaskRow;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.entity.VersionRow;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.*;

/** 把数据库行转换成 docs/api-contract.md 中的数据类型。 */
@Component
public class Views {
    private final ZhiyeProperties props;
    private final VersionRepository versions;
    private final TaskRepository tasks;
    private final DraftRepository drafts;
    private final JdbcClient jdbc;
    @org.springframework.beans.factory.annotation.Autowired @org.springframework.context.annotation.Lazy
    private com.tcl.csot.zhiye.service.skillhub.SkillHubService skillHub;
    @org.springframework.beans.factory.annotation.Autowired(required = false) @org.springframework.context.annotation.Lazy
    private com.tcl.csot.zhiye.service.runtime.MonolithServiceManager monolithService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.runtime.ServiceCrypto serviceCrypto;
    @org.springframework.beans.factory.annotation.Autowired(required = false) @org.springframework.context.annotation.Lazy
    private PublishReviewService publishReviews;
    @org.springframework.beans.factory.annotation.Autowired(required = false) @org.springframework.context.annotation.Lazy
    private ReleaseSnapshotService releaseSnapshots;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.cloud.PreviewGrantService previewGrant;

    public Views(ZhiyeProperties props, VersionRepository versions, TaskRepository tasks, DraftRepository drafts, JdbcClient jdbc) {
        this.props = props;
        this.versions = versions;
        this.tasks = tasks;
        this.drafts = drafts;
        this.jdbc = jdbc;
    }

    public String previewUrl(String buildId) {
        return previewUrl(buildId, "admin");
    }

    public String previewUrl(String buildId, String maxRole) {
        if (buildId == null || buildId.isBlank()) return null;
        String base = props.site().buildPreviewBase();
        String root = base == null || base.isBlank() ? props.site().previewBase() : base;
        String role = (maxRole == null || maxRole.isBlank()) ? "admin" : maxRole;
        String seg = previewGrant != null ? previewGrant.signSegment(buildId, role) : buildId;
        return root.replaceAll("/+$", "") + "/p/" + seg + "/index.html";
    }

    public String siteUrl(String slug) {
        return props.site().siteScheme() + "://" + slug + "." + props.site().siteHostSuffix() + "/";
    }

    public Map<String, Object> versionRef(VersionRow v) {
        if (v == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", v.id());
        m.put("number", v.number());
        m.put("title", v.title());
        m.put("createdAt", Db.iso(v.createdAt()));
        return m;
    }

    public Map<String, Object> taskRef(TaskRow t) {
        if (t == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", t.id());
        m.put("type", t.type());
        m.put("status", t.status());
        m.put("todos", t.todos() == null ? Json.M.createArrayNode() : t.todos());
        return m;
    }

    public Map<String, Object> task(TaskRow t) {
        Map<String, Object> m = taskRef(t);
        m.put("appId", t.appId());
        m.put("phaseLabel", t.phaseLabel());
        m.put("progress", t.progress());
        m.put("error", t.errorCode() == null ? null : Map.of("code", t.errorCode(), "message", Objects.toString(t.errorMessage(), "")));
        m.put("resultVersionId", t.resultVersionId());
        if (t.result() != null && !t.result().isNull()) m.put("result", t.result());
        JsonNode in = t.input();
        m.put("instruction", in == null ? null : in.path("content").asText(null));
        m.put("rawUserContent", in == null ? null : in.path("rawUserContent").asText(null));
        m.put("model", in == null ? null : in.path("model").asText(null));
        m.put("modelBilling", in == null ? null : in.path("modelBilling").asText(null));
        m.put("tokenUsed", t.tokenUsed());
        boolean discarded = t.result() != null && t.result().path("discarded").asBoolean(false);
        m.put("discarded", discarded);
        m.put("resumable", "CANCELLED".equals(t.status()) && !discarded && tasks.checkpoint(t.id()).isPresent());
        boolean cloneRetryable = "clone".equals(t.type())
                && ("FAILED".equals(t.status()) || "CANCELLED".equals(t.status()))
                && !discarded
                && t.resultVersionId() == null;
        m.put("retryable", cloneRetryable || ("FAILED".equals(t.status()) && !discarded && !"import".equals(t.type()) && !"clone".equals(t.type())));
        m.put("createdAt", Db.iso(t.createdAt()));
        m.put("startedAt", Db.iso(t.startedAt()));
        m.put("finishedAt", Db.iso(t.finishedAt()));
        if ("QUEUED".equals(t.status()) && tasks != null) {
            int pos = tasks.queuePosition(t.id());
            if (pos > 0) {
                int depth = Math.max(pos, tasks.countQueued());
                int concurrency = (props != null && props.task() != null) ? Math.max(1, props.task().concurrency()) : 4;
                int estMin = Math.max(1, (int) Math.ceil(pos * 2.0 / concurrency));
                m.put("queuePosition", pos);
                m.put("queueDepth", depth);
                m.put("estimatedWaitMinutes", estMin);
            }
        }
        return m;
    }

    public Map<String, Object> summary(AppRow a) {
        return summaryWithDraft(a, drafts.exists(a.id()));
    }

    private Map<String, Object> summaryWithDraft(AppRow a, boolean hasDraft) {
        VersionRow cur = a.currentVersionId() == null ? null : versions.find(a.currentVersionId()).orElse(null);
        VersionRow pub = a.publishedVersionId() == null ? null
                : (a.publishedVersionId().equals(a.currentVersionId()) ? cur : versions.find(a.publishedVersionId()).orElse(null));
        boolean cloudEnabled = !a.isSkill() && !a.isService() && jdbc.sql("select exists(select 1 from app_cloud where app_id = ? and status = 'on')")
                .params(a.id()).query(Boolean.class).single();
        TaskRow activeTask = tasks.activeForApp(a.id()).orElse(null);
        TaskRow latestTask = jdbc.sql("select * from task where app_id = ? order by created_at desc limit 1")
                .param(a.id()).query(TaskRow::map).optional().orElse(null);
        Map<String, Object> rev = (publishReviews != null && !a.isSkill() && !a.isScript())
                ? publishReviews.summaryForApp(a.id()) : null;
        Map<String, Object> sh = skillHub == null ? null : skillHub.summary(a);
        return buildSummary(a, cur, pub, hasDraft, cloudEnabled, activeTask, latestTask, rev, sh);
    }

    /** 批量构造应用列表摘要：将 version / draft / app_cloud / activeTask / latestTask / publish_request / skill_publication 合并为批量 SQL，消除 /api/apps 的 N+1 查询。 */
    public List<Map<String, Object>> summaries(List<AppRow> rows) {
        if (rows == null || rows.isEmpty()) return List.of();
        if (rows.size() == 1) return List.of(summary(rows.get(0)));

        List<String> appIds = rows.stream().map(AppRow::id).toList();
        LinkedHashSet<String> versionIdsSet = new LinkedHashSet<>();
        for (AppRow a : rows) {
            if (a.currentVersionId() != null && !a.currentVersionId().isBlank()) versionIdsSet.add(a.currentVersionId());
            if (a.publishedVersionId() != null && !a.publishedVersionId().isBlank()) versionIdsSet.add(a.publishedVersionId());
        }
        List<String> versionIds = new ArrayList<>(versionIdsSet);

        Map<String, VersionRow> verById = new HashMap<>();
        if (!versionIds.isEmpty()) {
            jdbc.sql("select * from version where id in (:ids)")
                    .param("ids", versionIds).query(VersionRow::map).list()
                    .forEach(v -> verById.put(v.id(), v));
        }

        Set<String> draftAppIds = new HashSet<>(jdbc.sql("select app_id from draft where app_id in (:ids)")
                .param("ids", appIds).query(String.class).list());

        Set<String> cloudAppIds = new HashSet<>(jdbc.sql("select app_id from app_cloud where app_id in (:ids) and status = 'on'")
                .param("ids", appIds).query(String.class).list());

        Map<String, TaskRow> activeTaskByApp = new HashMap<>();
        jdbc.sql("select * from task where app_id in (:ids) and status in ('QUEUED','PREPARING','RUNNING','VERIFYING','COMMITTING','CANCELLING')")
                .param("ids", appIds).query(TaskRow::map).list()
                .forEach(t -> activeTaskByApp.putIfAbsent(t.appId(), t));

        Map<String, TaskRow> latestTaskByApp = new HashMap<>();
        jdbc.sql("select distinct on (app_id) * from task where app_id in (:ids) order by app_id, created_at desc")
                .param("ids", appIds).query(TaskRow::map).list()
                .forEach(t -> latestTaskByApp.put(t.appId(), t));

        Map<String, Map<String, Object>> reviewByApp = new HashMap<>();
        if (publishReviews != null) {
            List<String> reviewAppIds = rows.stream().filter(a -> !a.isSkill() && !a.isScript()).map(AppRow::id).toList();
            if (!reviewAppIds.isEmpty()) {
                jdbc.sql("""
                        select app_id, id, version_id, version_number, status, review_comment, reviewer_actor, reviewed_at, created_at
                        from publish_request
                        where app_id in (:ids)
                        order by created_at desc
                        """).param("ids", reviewAppIds).query(rs -> {
                    String aid = rs.getString("app_id");
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", rs.getString("id"));
                    item.put("versionId", rs.getString("version_id"));
                    item.put("versionNumber", rs.getInt("version_number"));
                    item.put("status", rs.getString("status"));
                    item.put("reviewComment", rs.getString("review_comment"));
                    item.put("reviewerActor", rs.getString("reviewer_actor"));
                    item.put("reviewedAt", Db.iso(Db.ts(rs, "reviewed_at")));
                    item.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
                    Map<String, Object> bucket = reviewByApp.computeIfAbsent(aid, k -> {
                        Map<String, Object> b = new LinkedHashMap<>();
                        b.put("pending", null);
                        b.put("latest", null);
                        return b;
                    });
                    if (bucket.get("latest") == null) bucket.put("latest", item);
                    if (bucket.get("pending") == null && "pending".equals(item.get("status"))) bucket.put("pending", item);
                });
            }
        }

        Map<String, Object[]> skillPubByApp = new HashMap<>();
        if (skillHub != null) {
            List<String> skillAppIds = rows.stream().filter(AppRow::isSkill).map(AppRow::id).toList();
            if (!skillAppIds.isEmpty()) {
                jdbc.sql("""
                        select distinct on (app_id) app_id, created_at, url, review_status
                        from skill_publication
                        where app_id in (:ids)
                        order by app_id, created_at desc
                        """).param("ids", skillAppIds).query(rs -> {
                    skillPubByApp.put(rs.getString("app_id"), new Object[]{
                            Db.iso(Db.ts(rs, "created_at")),
                            rs.getString("url"),
                            rs.getString("review_status")
                    });
                });
            }
        }

        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (AppRow a : rows) {
            VersionRow cur = a.currentVersionId() == null ? null : verById.get(a.currentVersionId());
            VersionRow pub = a.publishedVersionId() == null ? null : verById.get(a.publishedVersionId());
            boolean cloudEnabled = !a.isSkill() && !a.isService() && cloudAppIds.contains(a.id());
            Map<String, Object> rev = (!a.isSkill() && !a.isScript()) ? reviewByApp.get(a.id()) : null;
            Map<String, Object> sh = null;
            if (skillHub != null && a.isSkill()) {
                sh = new LinkedHashMap<>();
                sh.put("enabled", skillHub.enabled());
                Object[] last = skillPubByApp.get(a.id());
                sh.put("lastPublishedAt", last == null ? null : last[0]);
                sh.put("url", last == null ? null : last[1]);
                sh.put("status", last == null ? null : last[2]);
            }
            out.add(buildSummary(a, cur, pub, draftAppIds.contains(a.id()), cloudEnabled,
                    activeTaskByApp.get(a.id()), latestTaskByApp.get(a.id()), rev, sh));
        }
        return out;
    }

    private Map<String, Object> latestTaskBrief(TaskRow t) {
        if (t == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", t.id());
        m.put("type", t.type());
        m.put("status", t.status());
        m.put("errorCode", t.errorCode());
        m.put("errorMessage", t.errorMessage());
        m.put("resultVersionId", t.resultVersionId());
        m.put("discarded", t.result() != null && t.result().path("discarded").asBoolean(false));
        m.put("createdAt", Db.iso(t.createdAt()));
        m.put("finishedAt", Db.iso(t.finishedAt()));
        return m;
    }

    private Map<String, Object> buildSummary(AppRow a, VersionRow cur, VersionRow pub, boolean hasDraft, boolean cloudEnabled,
                                             TaskRow activeTask, TaskRow latestTask, Map<String, Object> rev, Map<String, Object> skillhubSummary) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.id());
        m.put("name", a.name());
        m.put("type", a.type());
        m.put("description", a.description());
        m.put("favorite", a.favorite());
        m.put("phase", a.phase());
        m.put("source", a.source());
        m.put("framework", a.framework());
        m.put("projectKind", a.projectKind());
        m.put("createdAt", Db.iso(a.createdAt()));
        m.put("updatedAt", Db.iso(a.updatedAt()));
        m.put("currentVersion", versionRef(cur));
        m.put("publishedVersionId", a.publishedVersionId());
        m.put("publishedVersion", versionRef(pub));
        m.put("hasUnpublishedChanges", a.publishedVersionId() != null && a.currentVersionId() != null
                && !a.publishedVersionId().equals(a.currentVersionId()));
        String svcPreview = a.isService() ? siteUrl(a.slug()) + (serviceCrypto == null ? "" : "?_zhiye_preview=" + serviceCrypto.signPreviewToken(a.id())) : null;
        m.put("previewUrl", cur == null || a.isSkill() ? null : a.isService() ? svcPreview : previewUrl(cur.buildId()));
        m.put("siteUrl", a.publishedVersionId() == null || a.isSkill() ? null : siteUrl(a.slug()));
        m.put("hasDraft", hasDraft);
        m.put("visualEditable", a.visualEditable());
        m.put("cloudEnabled", cloudEnabled);
        m.put("activeTask", taskRef(activeTask));
        m.put("latestTask", latestTaskBrief(latestTask));
        m.put("skillhub", skillhubSummary);
        Map<String, Object> serviceSummary = a.isService() && monolithService != null ? monolithService.summaryForApp(a.id()) : null;
        m.put("service", serviceSummary);
        m.put("liveHealth", resolveLiveHealth(a, serviceSummary));
        if (rev != null) {
            m.put("pendingPublishRequest", rev.get("pending"));
            m.put("latestPublishRequest", rev.get("latest"));
        } else {
            m.put("pendingPublishRequest", null);
            m.put("latestPublishRequest", null);
        }
        return m;
    }

    /**
     * 将「发布状态」与「真实运行健康状态」严格分开：
     * - 未发布返回 null；
     * - 单体托管服务结合实时进程/容器探活（liveReady + effectiveStatus）返回 healthy / sleeping / unhealthy；
     * - 仅有发布记录而无实时运行健康探测（如静态/云服务站点）返回 unknown（source=publish_record），由前端展示「线上 Vn 已发布」而非冒充「可用」。
     */
    private Map<String, Object> resolveLiveHealth(AppRow a, Map<String, Object> serviceSummary) {
        if (a.publishedVersionId() == null || a.publishedVersionId().isBlank() || a.isSkill()) {
            return null;
        }
        Map<String, Object> h = new LinkedHashMap<>();
        if (a.isService() && serviceSummary != null) {
            boolean liveReady = Boolean.TRUE.equals(serviceSummary.get("liveReady"));
            String st = String.valueOf(serviceSummary.getOrDefault("status", ""));
            String lastErr = serviceSummary.get("lastError") == null ? null : String.valueOf(serviceSummary.get("lastError"));
            h.put("source", "service_runtime");
            if (liveReady && "running".equals(st)) {
                h.put("status", "healthy");
                h.put("message", "线上服务运行正常");
            } else if ("sleeping".equals(st) || (!liveReady && "running".equals(st))) {
                h.put("status", "sleeping");
                h.put("message", "线上服务休眠中，访问时自动唤醒");
            } else if ("failed".equals(st) || "error".equals(st) || "stopped".equals(st)) {
                h.put("status", "unhealthy");
                h.put("message", "stopped".equals(st)
                        ? "线上服务已停止"
                        : (lastErr != null && !lastErr.isBlank() ? lastErr : "线上服务运行异常"));
            } else {
                h.put("status", "unknown");
                h.put("source", "publish_record");
                h.put("message", "已发布，暂无运行健康探测结果");
            }
            return h;
        }
        h.put("status", "unknown");
        h.put("source", "publish_record");
        h.put("message", "仅有发布记录，暂无实时运行健康探测");
        return h;
    }

    public Map<String, Object> detail(AppRow a) {
        Optional<DraftRepository.DraftRow> draft = drafts.find(a.id());
        Map<String, Object> m = summaryWithDraft(a, draft.isPresent());
        m.put("prompt", a.prompt());
        m.put("planDoc", a.planDoc());
        m.put("draftBaseVersionId", draft.map(DraftRepository.DraftRow::baseVersionId).orElse(null));
        m.put("style", a.style());
        m.put("materials", a.materials());
        m.put("mode", a.mode());
        m.put("model", a.model());
        List<Map<String, Object>> assets = new ArrayList<>();
        if (a.assetIds() != null && !a.assetIds().isEmpty()) {
            List<String> distinctIds = a.assetIds().stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
            if (!distinctIds.isEmpty()) {
                Map<String, Map<String, Object>> byId = new HashMap<>();
                jdbc.sql("select * from asset where id in (:ids) and workspace_id = :ws")
                        .param("ids", distinctIds).param("ws", a.workspaceId())
                        .query(rs -> { byId.put(rs.getString("id"), asset(rs)); });
                for (String id : a.assetIds()) {
                    Map<String, Object> item = byId.get(id);
                    if (item != null) assets.add(item);
                }
            }
        }
        m.put("assets", assets);
        // 应用上挂载的技能：持久保存，生成/修改/问答都会带上；已删除的技能不再返回
        List<Map<String, Object>> skills = new ArrayList<>();
        String ids = jdbc.sql("select skill_app_ids::text from app where id = ?").param(a.id()).query(String.class).optional().orElse(null);
        if (ids != null) {
            List<String> orderedSkillIds = new ArrayList<>();
            for (com.fasterxml.jackson.databind.JsonNode n : com.tcl.csot.zhiye.util.Json.read(ids)) {
                String sid = n.asText();
                if (!sid.isBlank()) orderedSkillIds.add(sid);
            }
            if (!orderedSkillIds.isEmpty()) {
                Map<String, Map<String, Object>> skillById = new HashMap<>();
                jdbc.sql("select id, name from app where id in (:ids) and workspace_id = :ws and deleted_at is null")
                        .param("ids", orderedSkillIds.stream().distinct().toList()).param("ws", a.workspaceId())
                        .query(rs -> {
                            String sid = rs.getString("id");
                            skillById.put(sid, Map.<String, Object>of("id", sid, "name", rs.getString("name")));
                        });
                for (String sid : orderedSkillIds) {
                    Map<String, Object> sk = skillById.get(sid);
                    if (sk != null) skills.add(sk);
                }
            }
        }
        m.put("skills", skills);
        return m;
    }

    public Map<String, Object> asset(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("name", rs.getString("name"));
        m.put("mime", rs.getString("mime"));
        m.put("size", rs.getLong("size"));
        m.put("url", "/api/assets/" + rs.getString("id") + "/content");
        m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
        return m;
    }

    public Map<String, Object> version(VersionRow v, AppRow a) {
        Integer restoredFromNumber = v.restoredFromId() == null ? null
                : versions.find(v.restoredFromId()).map(VersionRow::number).orElse(null);
        boolean wasPublished = v.id().equals(a.publishedVersionId())
                || (releaseSnapshots != null && releaseSnapshots.previouslyPublishedVersionIds(a.id()).contains(v.id()));
        return buildVersion(v, a, restoredFromNumber, wasPublished);
    }

    /** 批量构造版本列表视图：优先复用列表内版本号，仅对缺失的 restored_from_id 发起一次批量查询，消除 N+1。 */
    public List<Map<String, Object>> versions(AppRow a, List<VersionRow> rows) {
        if (rows == null || rows.isEmpty()) return List.of();
        Map<String, Integer> numberById = new HashMap<>(rows.size() * 2);
        for (VersionRow v : rows) numberById.put(v.id(), v.number());
        List<String> missingIds = rows.stream()
                .map(VersionRow::restoredFromId)
                .filter(id -> id != null && !id.isBlank() && !numberById.containsKey(id))
                .distinct()
                .toList();
        if (!missingIds.isEmpty()) {
            jdbc.sql("select id, number from version where id in (:ids)")
                    .param("ids", missingIds)
                    .query(rs -> { numberById.put(rs.getString("id"), rs.getInt("number")); });
        }
        Set<String> prevPubIds = releaseSnapshots == null ? Set.of() : releaseSnapshots.previouslyPublishedVersionIds(a.id());
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (VersionRow v : rows) {
            Integer restoredNum = v.restoredFromId() == null ? null : numberById.get(v.restoredFromId());
            boolean wasPub = v.id().equals(a.publishedVersionId()) || prevPubIds.contains(v.id());
            out.add(buildVersion(v, a, restoredNum, wasPub));
        }
        return out;
    }

    private Map<String, Object> buildVersion(VersionRow v, AppRow a, Integer restoredFromNumber, boolean wasPublished) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", v.id());
        m.put("appId", v.appId());
        m.put("number", v.number());
        m.put("title", v.title());
        m.put("source", v.source());
        m.put("createdAt", Db.iso(v.createdAt()));
        m.put("favorite", v.favorite());
        m.put("note", v.note());
        m.put("isCurrent", v.id().equals(a.currentVersionId()));
        m.put("isPublished", v.id().equals(a.publishedVersionId()));
        m.put("wasPublished", wasPublished);
        m.put("restoredFromNumber", restoredFromNumber);
        m.put("previewUrl", a.isSkill() ? null : previewUrl(v.buildId()));
        return m;
    }

    public Map<String, Object> message(MessageRepository.MessageRow r) {
        Map<String, Map<String, Object>> assetMeta = new HashMap<>();
        if (r.assetIds() != null && !r.assetIds().isEmpty()) {
            List<String> ids = new ArrayList<>();
            for (JsonNode n : r.assetIds()) {
                String aid = n.asText();
                if (!aid.isEmpty()) ids.add(aid);
            }
            loadAssetMeta(ids, assetMeta);
        }
        Map<String, String> versionByTask = new HashMap<>();
        if ("assistant".equals(r.role()) && r.taskId() != null) {
            tasks.findById(r.taskId()).map(TaskRow::resultVersionId)
                    .ifPresent(vid -> versionByTask.put(r.taskId(), vid));
        }
        return buildMessage(r, assetMeta, versionByTask);
    }

    /** 批量构造消息列表视图：将附件元信息与助手任务产出版本合并为最多 2 条批量 SQL，消除 N+1。 */
    public List<Map<String, Object>> messages(List<MessageRepository.MessageRow> rows) {
        if (rows == null || rows.isEmpty()) return List.of();
        if (rows.size() == 1) return List.of(message(rows.get(0)));
        Set<String> assetIds = new LinkedHashSet<>();
        Set<String> taskIds = new LinkedHashSet<>();
        for (MessageRepository.MessageRow r : rows) {
            if (r.assetIds() != null && !r.assetIds().isEmpty()) {
                for (JsonNode n : r.assetIds()) {
                    String aid = n.asText();
                    if (!aid.isEmpty()) assetIds.add(aid);
                }
            }
            if ("assistant".equals(r.role()) && r.taskId() != null && !r.taskId().isBlank()) {
                taskIds.add(r.taskId());
            }
        }
        Map<String, Map<String, Object>> assetMeta = new HashMap<>();
        if (!assetIds.isEmpty()) loadAssetMeta(List.copyOf(assetIds), assetMeta);
        Map<String, String> versionByTask = new HashMap<>();
        if (!taskIds.isEmpty()) {
            jdbc.sql("select id, result_version_id from task where id in (:ids)")
                    .param("ids", List.copyOf(taskIds))
                    .query(rs -> {
                        String vid = rs.getString("result_version_id");
                        if (vid != null) versionByTask.put(rs.getString("id"), vid);
                    });
        }
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (MessageRepository.MessageRow r : rows) {
            out.add(buildMessage(r, assetMeta, versionByTask));
        }
        return out;
    }

    private void loadAssetMeta(List<String> ids, Map<String, Map<String, Object>> target) {
        if (ids == null || ids.isEmpty()) return;
        List<String> distinct = ids.stream().distinct().toList();
        jdbc.sql("select id, name, mime from asset where id in (:ids)")
                .param("ids", distinct)
                .query(rs -> {
                    Map<String, Object> meta = new LinkedHashMap<>();
                    meta.put("name", rs.getString("name"));
                    meta.put("mime", rs.getString("mime"));
                    target.put(rs.getString("id"), meta);
                });
    }

    private Map<String, Object> buildMessage(MessageRepository.MessageRow r,
                                             Map<String, Map<String, Object>> assetMeta,
                                             Map<String, String> versionByTask) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("role", r.role());
        m.put("content", r.content());
        if (r.thinking() != null && !r.thinking().isBlank()) m.put("thinking", r.thinking());
        m.put("elementContext", r.elementContext());
        m.put("assetIds", r.assetIds() == null ? java.util.List.of() : r.assetIds());
        // 附件名和类型一并返回，消息上直接显示 / 预览
        if (r.assetIds() != null && !r.assetIds().isEmpty()) {
            List<Map<String, Object>> files = new ArrayList<>();
            for (JsonNode n : r.assetIds()) {
                String aid = n.asText();
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("id", aid);
                Map<String, Object> meta = assetMeta.get(aid);
                if (meta != null) f.putAll(meta);
                else f.put("name", aid);
                files.add(f);
            }
            m.put("assets", files);
        }
        m.put("skillAppIds", r.skillAppIds() == null ? java.util.List.of() : r.skillAppIds());
        m.put("steer", r.steer());
        m.put("taskId", r.taskId());
        // 助手消息关联它产生的版本（「查看改动」「回到此版本」用）
        m.put("versionId", "assistant".equals(r.role()) && r.taskId() != null ? versionByTask.get(r.taskId()) : null);
        m.put("status", r.status());
        m.put("createdAt", Db.iso(r.createdAt()));
        return m;
    }

    public Map<String, Object> draft(DraftRepository.DraftRow d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("baseVersionId", d.baseVersionId());
        m.put("patches", d.patches() == null ? Json.M.createArrayNode() : d.patches());
        m.put("updatedAt", Db.iso(d.updatedAt()));
        return m;
    }
}
