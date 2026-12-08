package com.tcl.csot.zhiye.service.admin;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.config.AuthProperties;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.entity.SsoUser;
import com.tcl.csot.zhiye.entity.TaskRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.filter.SsoAuthFilter;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.TaskRepository;
import com.tcl.csot.zhiye.service.app.AppService;
import com.tcl.csot.zhiye.service.app.Views;
import com.tcl.csot.zhiye.service.task.TaskService;
import com.tcl.csot.zhiye.service.workspace.QuotaService;
import com.tcl.csot.zhiye.storage.ObjectStore;
import com.tcl.csot.zhiye.util.Db;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 平台管理侧治理与运维服务：
 * 1. 工作空间配额覆盖与重置（应用上限、每日任务上限、并发上限）
 * 2. 应用与已发布站点治理（强行下线站点、从回收站恢复、管理员下架删除）
 * 3. 任务队列干预（强行停止、失败任务运维重跑）
 * 4. 灵感社区治理（精选置顶、违规作品移除）
 * 5. 用户反馈分诊（待处理/跟进中/已解决/已忽略 + 管理员备注）
 * 6. 限流窗口清理与不可篡改管理操作审计日志
 */
@Service
public class AdminService {
    private static final Set<String> FEEDBACK_STATUSES = Set.of("open", "in_progress", "resolved", "ignored");
    private static final Set<String> USER_ROLES = Set.of("admin", "user");
    private static final Set<String> SITE_ACCESS_LEVELS = Set.of("public", "login", "members");

    private final JdbcClient jdbc;
    private final QuotaService quota;
    private final ZhiyeProperties props;
    private final AppRepository apps;
    private final TaskRepository tasks;
    private final AppService appService;
    private final TaskService taskService;
    private final Views views;
    private final ObjectStore store;
    private final AdminAuthService adminAuth;

    @Autowired(required = false)
    private com.tcl.csot.zhiye.service.repo.GitService git;

    @Autowired(required = false)
    private com.tcl.csot.zhiye.service.runtime.MonolithServiceManager monolithService;

    @Autowired(required = false)
    private com.tcl.csot.zhiye.service.app.PublishReviewService publishReviews;

    @Autowired(required = false)
    private com.tcl.csot.zhiye.service.cloud.DatabaseQuotaService dbQuota;

    @Autowired(required = false)
    private com.tcl.csot.zhiye.service.assistant.AppAssistantConfigService assistantConfigs;

    @Autowired(required = false)
    private org.springframework.transaction.support.TransactionTemplate txTemplate;

    @Autowired(required = false)
    private com.tcl.csot.zhiye.service.app.AppPublishLockService publishLocks;

    @Autowired(required = false)
    private com.tcl.csot.zhiye.service.cloud.CloudService cloudService;

    @Autowired
    public AdminService(JdbcClient jdbc,
                        QuotaService quota,
                        ZhiyeProperties props,
                        AppRepository apps,
                        TaskRepository tasks,
                        AppService appService,
                        TaskService taskService,
                        Views views,
                        ObjectStore store,
                        AdminAuthService adminAuth) {
        this.jdbc = jdbc;
        this.quota = quota;
        this.props = props;
        this.apps = apps;
        this.tasks = tasks;
        this.appService = appService;
        this.taskService = taskService;
        this.views = views;
        this.store = store;
        this.adminAuth = adminAuth;
    }

    public AdminService(JdbcClient jdbc,
                        QuotaService quota,
                        ZhiyeProperties props,
                        AuthProperties auth,
                        AppRepository apps,
                        TaskRepository tasks,
                        AppService appService,
                        TaskService taskService,
                        Views views,
                        ObjectStore store,
                        String allowLoginNamesRaw) {
        this(jdbc, quota, props, apps, tasks, appService, taskService, views, store,
                new AdminAuthService(jdbc, auth, allowLoginNamesRaw, "", ""));
    }

    /** 校验当前请求是否具备管理操作权限，并返回用于审计日志的操作者标识。 */
    public String requireActor(HttpServletRequest req, String fallbackWorkspaceId) {
        return adminAuth.requireAdminActor(req, fallbackWorkspaceId);
    }

    public String requireActor(SsoUser user, String fallbackWorkspaceId) {
        return adminAuth.requireAdminActor(user, fallbackWorkspaceId);
    }

    public String currentUserId(HttpServletRequest req) {
        return adminAuth.currentUserId(req);
    }

    /** 聚合返回管理控制台治理全貌数据 */
    public Map<String, Object> overview(String actor) {
        return overview(actor, null);
    }

    /** 聚合返回管理控制台治理全貌数据 */
    public Map<String, Object> overview(String actor, String currentUserId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("currentActor", actor);
        out.put("ssoRestricted", adminAuth.isSsoRestricted());
        out.put("defaultQuota", Map.of(
                "maxApps", props.workspace().maxApps(),
                "dailyTaskLimit", props.workspace().dailyTaskLimit(),
                "maxConcurrentTasks", props.workspace().maxConcurrentTasks(),
                "cloudDbQuotaMb", props.databaseQuota().cloudDefaultQuotaMb(),
                "serviceDbQuotaMb", props.databaseQuota().serviceDefaultQuotaMb()));

        out.put("customQuotas", queryCustomQuotas());
        out.put("users", queryUsers(currentUserId));
        var feedbacks = queryFeedbacks();
        out.put("feedbacks", feedbacks);
        out.put("feedbackOpenCount", feedbacks.stream()
                .filter(f -> "open".equals(f.get("status")) || "in_progress".equals(f.get("status")))
                .count());
        out.put("publishedApps", queryPublishedApps());
        out.put("monolithServices", queryMonolithServices());
        out.put("allApps", queryAllApps());
        out.put("workspaces", queryWorkspaces());
        out.put("deletedApps", queryDeletedApps());
        out.put("templates", queryTemplates());
        out.put("rateLimitStats", queryRateLimitStats());
        out.put("auditLogs", queryAuditLogs());
        out.put("pendingPublishReviewCount", publishReviews == null ? 0L : publishReviews.pendingCount());
        return out;
    }

    private List<Map<String, Object>> queryCustomQuotas() {
        return jdbc.sql("""
                select q.workspace_id, q.max_apps, q.daily_task_limit, q.max_concurrent_tasks,
                       q.cloud_db_quota_mb, q.service_db_quota_mb,
                       q.note, q.updated_by, q.updated_at,
                       u.login_name, u.real_name,
                       (select count(*) from app a where a.workspace_id = q.workspace_id and a.deleted_at is null) as app_count,
                       (select count(*) from task t where t.workspace_id = q.workspace_id and t.created_at >= date_trunc('day', now())) as tasks_today,
                       (select count(*) from task t where t.workspace_id = q.workspace_id
                         and t.status in ('QUEUED','PREPARING','RUNNING','VERIFYING','COMMITTING','CANCELLING')) as active_tasks
                from workspace_quota q
                left join workspace w on w.id = q.workspace_id
                left join app_user u on u.id = w.owner_user_id
                order by q.updated_at desc
                limit 100
                """).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("workspaceId", rs.getString("workspace_id"));
            String login = rs.getString("login_name");
            String real = rs.getString("real_name");
            m.put("ownerLogin", login);
            m.put("ownerRealName", real);
            m.put("ownerBound", (login != null && !login.isBlank()) || (real != null && !real.isBlank()));
            m.put("ownerName", displayName(real, login, rs.getString("workspace_id")));
            m.put("maxApps", rs.getObject("max_apps", Integer.class));
            m.put("dailyTaskLimit", rs.getObject("daily_task_limit", Integer.class));
            m.put("maxConcurrentTasks", rs.getObject("max_concurrent_tasks", Integer.class));
            m.put("cloudDbQuotaMb", rs.getObject("cloud_db_quota_mb", Integer.class));
            m.put("serviceDbQuotaMb", rs.getObject("service_db_quota_mb", Integer.class));
            m.put("note", rs.getString("note"));
            m.put("updatedBy", rs.getString("updated_by"));
            m.put("updatedAt", Db.iso(Db.ts(rs, "updated_at")));
            m.put("appCount", rs.getInt("app_count"));
            m.put("tasksToday", rs.getInt("tasks_today"));
            m.put("activeTasks", rs.getInt("active_tasks"));
            return m;
        }).list();
    }

    private List<Map<String, Object>> queryFeedbacks() {
        return jdbc.sql("""
                select f.id, f.workspace_id, f.conversation_id, f.content,
                       jsonb_array_length(coalesce(f.asset_ids, '[]'::jsonb)) as asset_count,
                       f.status, f.admin_note, f.resolved_at, f.created_at,
                       u.login_name, u.real_name
                from help_feedback f
                left join workspace w on w.id = f.workspace_id
                left join app_user u on u.id = w.owner_user_id
                order by case f.status when 'open' then 0 when 'in_progress' then 1 when 'resolved' then 2 else 3 end,
                         f.created_at desc
                limit 100
                """).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("workspaceId", rs.getString("workspace_id"));
            String login = rs.getString("login_name");
            String real = rs.getString("real_name");
            m.put("ownerLogin", login);
            m.put("ownerRealName", real);
            m.put("ownerBound", (login != null && !login.isBlank()) || (real != null && !real.isBlank()));
            m.put("ownerName", displayName(real, login, rs.getString("workspace_id")));
            m.put("conversationId", rs.getString("conversation_id"));
            m.put("content", rs.getString("content"));
            m.put("assetCount", rs.getInt("asset_count"));
            m.put("status", rs.getString("status"));
            m.put("adminNote", rs.getString("admin_note"));
            m.put("resolvedAt", Db.iso(Db.ts(rs, "resolved_at")));
            m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
            return m;
        }).list();
    }

    private List<Map<String, Object>> queryDeletedApps() {
        return jdbc.sql("""
                select a.id, a.workspace_id, a.name, a.type, a.project_kind, a.phase, a.deleted_at, a.updated_at,
                       u.login_name, u.real_name,
                       (select count(*) from version v where v.app_id = a.id) as version_count
                from app a
                left join workspace w on w.id = a.workspace_id
                left join app_user u on u.id = w.owner_user_id
                where a.deleted_at is not null
                order by a.deleted_at desc
                limit 2000
                """).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("workspaceId", rs.getString("workspace_id"));
            String login = rs.getString("login_name");
            String real = rs.getString("real_name");
            m.put("ownerLogin", login);
            m.put("ownerRealName", real);
            m.put("ownerBound", (login != null && !login.isBlank()) || (real != null && !real.isBlank()));
            m.put("ownerName", displayName(real, login, rs.getString("workspace_id")));
            m.put("name", rs.getString("name"));
            m.put("type", rs.getString("type"));
            m.put("projectKind", rs.getString("project_kind"));
            m.put("phase", rs.getString("phase"));
            m.put("versionCount", rs.getInt("version_count"));
            m.put("deletedAt", Db.iso(Db.ts(rs, "deleted_at")));
            m.put("updatedAt", Db.iso(Db.ts(rs, "updated_at")));
            return m;
        }).list();
    }

    private List<Map<String, Object>> queryTemplates() {
        return jdbc.sql("""
                select id, workspace_id, name, description, app_type, project_kind, author,
                       clone_count, view_count, like_count, featured, pinned_order, created_at
                from template
                order by featured desc, pinned_order desc, created_at desc
                limit 200
                """).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("workspaceId", rs.getString("workspace_id"));
            m.put("name", rs.getString("name"));
            m.put("description", rs.getString("description"));
            m.put("type", rs.getString("app_type"));
            m.put("projectKind", rs.getString("project_kind"));
            m.put("author", rs.getString("author"));
            m.put("cloneCount", rs.getInt("clone_count"));
            m.put("viewCount", rs.getInt("view_count"));
            m.put("likeCount", rs.getInt("like_count"));
            m.put("featured", rs.getBoolean("featured"));
            m.put("pinnedOrder", rs.getInt("pinned_order"));
            m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
            return m;
        }).list();
    }

    private Map<String, Object> queryRateLimitStats() {
        long totalWindow = jdbc.sql("select count(*) from rate_limit_hit").query(Long.class).single();
        long activeWindow = jdbc.sql("select count(*) from rate_limit_hit where created_at >= now() - interval '10 minutes'")
                .query(Long.class).single();
        long rejected24h = jdbc.sql("select count(*) from rate_limit_event where outcome = 'rejected' and created_at >= now() - interval '24 hours'")
                .query(Long.class).single();
        long allowed24h = jdbc.sql("select count(*) from rate_limit_event where outcome = 'allowed' and created_at >= now() - interval '24 hours'")
                .query(Long.class).single();
        var buckets = jdbc.sql("""
                with w as (
                    select bucket, count(*) as active_hits, max(created_at) as last_w
                    from rate_limit_hit
                    group by bucket
                ),
                ev as (
                    select bucket,
                           count(*) filter (where outcome = 'rejected' and created_at >= now() - interval '24 hours') as rejected_24h,
                           count(*) filter (where outcome = 'allowed' and created_at >= now() - interval '24 hours') as allowed_24h,
                           count(*) filter (where outcome = 'rejected') as total_rejected,
                           max(created_at) filter (where outcome = 'rejected') as last_rejected_at,
                           max(created_at) as last_ev
                    from rate_limit_event
                    group by bucket
                ),
                b as (
                    select bucket from w
                    union
                    select bucket from ev
                )
                select b.bucket,
                       coalesce(w.active_hits, 0) as active_hits,
                       coalesce(ev.rejected_24h, 0) as rejected_24h,
                       coalesce(ev.allowed_24h, 0) as allowed_24h,
                       coalesce(ev.total_rejected, 0) as total_rejected,
                       greatest(w.last_w, ev.last_ev) as last_hit_at,
                       ev.last_rejected_at
                from b
                left join w on w.bucket = b.bucket
                left join ev on ev.bucket = b.bucket
                order by rejected_24h desc, active_hits desc, last_hit_at desc nulls last
                limit 30
                """).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("bucket", rs.getString("bucket"));
            m.put("activeHits", rs.getLong("active_hits"));
            m.put("rejected24h", rs.getLong("rejected_24h"));
            m.put("allowed24h", rs.getLong("allowed_24h"));
            m.put("hits24h", rs.getLong("rejected_24h"));
            m.put("totalHits", rs.getLong("active_hits"));
            m.put("totalRejected", rs.getLong("total_rejected"));
            m.put("lastHitAt", Db.iso(Db.ts(rs, "last_hit_at")));
            m.put("lastRejectedAt", Db.iso(Db.ts(rs, "last_rejected_at")));
            return m;
        }).list();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalHits", totalWindow);
        m.put("activeWindowHits", activeWindow);
        m.put("rejected24h", rejected24h);
        m.put("allowed24h", allowed24h);
        m.put("recentHits24h", rejected24h);
        m.put("buckets", buckets);
        return m;
    }

    private List<Map<String, Object>> queryAuditLogs() {
        return jdbc.sql("""
                select id, actor, action, target_type, target_id, detail, created_at
                from admin_audit_log
                order by created_at desc
                limit 200
                """).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("actor", rs.getString("actor"));
            m.put("action", rs.getString("action"));
            m.put("targetType", rs.getString("target_type"));
            m.put("targetId", rs.getString("target_id"));
            m.put("detail", Json.read(rs.getString("detail")));
            m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
            return m;
        }).list();
    }

    private List<Map<String, Object>> queryUsers(String currentUserId) {
        return jdbc.sql("""
                select u.id, u.login_name, u.real_name, u.email, u.role, u.created_at, u.last_login_at,
                       (select count(*) from workspace w where w.owner_user_id = u.id) as ws_count,
                       (select count(*) from app a join workspace w on w.id = a.workspace_id
                         where w.owner_user_id = u.id and a.deleted_at is null) as app_count
                from app_user u
                order by case when lower(u.role) = 'admin' then 0 else 1 end, u.last_login_at desc
                limit 200
                """).query((rs, i) -> {
            String id = rs.getString("id");
            String loginName = rs.getString("login_name");
            String dbRole = rs.getString("role") == null ? "user" : rs.getString("role").toLowerCase();
            boolean allowlisted = adminAuth.isAllowlistedLogin(loginName);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("loginName", loginName);
            m.put("realName", displayName(rs.getString("real_name"), loginName, id));
            m.put("email", rs.getString("email"));
            m.put("role", allowlisted ? "admin" : dbRole);
            m.put("dbRole", dbRole);
            m.put("allowlisted", allowlisted);
            m.put("self", currentUserId != null && currentUserId.equals(id));
            m.put("workspaceCount", rs.getInt("ws_count"));
            m.put("appCount", rs.getInt("app_count"));
            m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
            m.put("lastLoginAt", Db.iso(Db.ts(rs, "last_login_at")));
            return m;
        }).list();
    }

    private List<Map<String, Object>> queryPublishedApps() {
        return jdbc.sql("""
                select a.id, a.workspace_id, a.name, a.slug, a.type, a.project_kind,
                       a.published_version_id, a.updated_at,
                       coalesce(sa.level, 'public') as access_level,
                       u.login_name, u.real_name,
                       coalesce((select sum(pv) from app_pageview_daily p where p.app_id = a.id), 0) as total_pv,
                       coalesce((select sum(pv) from app_pageview_daily p where p.app_id = a.id and p.day = current_date), 0) as today_pv
                from app a
                left join workspace w on w.id = a.workspace_id
                left join app_user u on u.id = w.owner_user_id
                left join app_site_access sa on sa.app_id = a.id
                where a.deleted_at is null and a.published_version_id is not null
                order by total_pv desc, a.updated_at desc
                limit 2000
                """).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("workspaceId", rs.getString("workspace_id"));
            String login = rs.getString("login_name");
            String real = rs.getString("real_name");
            m.put("ownerLogin", login);
            m.put("ownerRealName", real);
            m.put("ownerBound", (login != null && !login.isBlank()) || (real != null && !real.isBlank()));
            m.put("ownerName", displayName(real, login, rs.getString("workspace_id")));
            m.put("name", rs.getString("name"));
            m.put("slug", rs.getString("slug"));
            m.put("type", rs.getString("type"));
            m.put("projectKind", rs.getString("project_kind"));
            m.put("accessLevel", rs.getString("access_level"));
            m.put("publishedVersionId", rs.getString("published_version_id"));
            m.put("totalPv", rs.getLong("total_pv"));
            m.put("todayPv", rs.getLong("today_pv"));
            m.put("updatedAt", Db.iso(Db.ts(rs, "updated_at")));
            return m;
        }).list();
    }

    private List<Map<String, Object>> queryAllApps() {
        return jdbc.sql("""
                with app_tok as (
                  select coalesce(mu.app_id, t.app_id) as app_id,
                         coalesce(sum(mu.input_tokens::bigint + mu.output_tokens::bigint), 0) as total_tokens
                  from model_usage mu
                  left join task t on t.id = mu.task_id
                  where coalesce(mu.app_id, t.app_id) is not null
                  group by coalesce(mu.app_id, t.app_id)
                )
                select a.id, a.workspace_id, a.name, a.slug, a.type, a.project_kind, a.phase,
                       a.published_version_id, a.updated_at, a.created_at,
                       coalesce(sa.level, 'public') as access_level,
                       u.login_name, u.real_name,
                       (select count(*) from version v where v.app_id = a.id) as version_count,
                       exists(select 1 from app_cloud ac where ac.app_id = a.id) as cloud_enabled,
                       coalesce((select sum(pv) from app_pageview_daily p where p.app_id = a.id), 0) as total_pv,
                       coalesce((select sum(pv) from app_pageview_daily p where p.app_id = a.id and p.day = current_date), 0) as today_pv,
                       coalesce(tok.total_tokens, 0) as total_tokens
                from app a
                left join workspace w on w.id = a.workspace_id
                left join app_user u on u.id = w.owner_user_id
                left join app_site_access sa on sa.app_id = a.id
                left join app_tok tok on tok.app_id = a.id
                where a.deleted_at is null
                order by a.updated_at desc
                limit 2000
                """).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("workspaceId", rs.getString("workspace_id"));
            String login = rs.getString("login_name");
            String real = rs.getString("real_name");
            m.put("ownerLogin", login);
            m.put("ownerRealName", real);
            m.put("ownerBound", (login != null && !login.isBlank()) || (real != null && !real.isBlank()));
            m.put("ownerName", displayName(real, login, rs.getString("workspace_id")));
            m.put("name", rs.getString("name"));
            m.put("slug", rs.getString("slug"));
            m.put("type", rs.getString("type"));
            m.put("projectKind", rs.getString("project_kind"));
            m.put("phase", rs.getString("phase"));
            m.put("published", rs.getString("published_version_id") != null);
            m.put("publishedVersionId", rs.getString("published_version_id"));
            m.put("accessLevel", rs.getString("access_level"));
            m.put("versionCount", rs.getInt("version_count"));
            m.put("cloudEnabled", rs.getBoolean("cloud_enabled"));
            m.put("totalPv", rs.getLong("total_pv"));
            m.put("todayPv", rs.getLong("today_pv"));
            m.put("totalTokens", rs.getLong("total_tokens"));
            m.put("updatedAt", Db.iso(Db.ts(rs, "updated_at")));
            m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
            return m;
        }).list();
    }

    private List<Map<String, Object>> queryWorkspaces() {
        return jdbc.sql("""
                select w.id, w.owner_user_id, w.created_at,
                       u.login_name, u.real_name,
                       (select count(*) from app a where a.workspace_id = w.id and a.deleted_at is null) as app_count,
                       (select count(*) from app a where a.workspace_id = w.id and a.deleted_at is null and a.published_version_id is not null) as published_count,
                       (select count(*) from app a where a.workspace_id = w.id and a.deleted_at is not null) as deleted_app_count,
                       (select count(*) from conversation c where c.workspace_id = w.id) as conv_count,
                       (select count(*) from data_source ds where ds.workspace_id = w.id and ds.deleted_at is null) as ds_count,
                       greatest(
                           w.created_at,
                           coalesce((select max(a.updated_at) from app a where a.workspace_id = w.id), w.created_at),
                           coalesce((select max(c.updated_at) from conversation c where c.workspace_id = w.id), w.created_at)
                       ) as last_active_at,
                       coalesce(
                           (select jsonb_agg(s.name)::text from (
                               select a.name from app a
                               where a.workspace_id = w.id and a.deleted_at is null
                               order by a.updated_at desc
                               limit 3
                           ) s),
                           '[]'
                       ) as sample_apps
                from workspace w
                left join app_user u on u.id = w.owner_user_id
                where w.owner_user_id is not null
                   or exists(select 1 from app a where a.workspace_id = w.id)
                   or exists(select 1 from conversation c where c.workspace_id = w.id)
                   or exists(select 1 from data_source ds where ds.workspace_id = w.id and ds.deleted_at is null)
                   or exists(select 1 from enterprise_connector ec where ec.workspace_id = w.id)
                order by case when w.owner_user_id is not null then 0 else 1 end,
                         app_count desc, published_count desc, last_active_at desc
                limit 2000
                """).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            String wsId = rs.getString("id");
            String ownerUserId = rs.getString("owner_user_id");
            String login = rs.getString("login_name");
            String real = rs.getString("real_name");
            m.put("workspaceId", wsId);
            m.put("ownerUserId", ownerUserId);
            m.put("ownerLogin", login);
            m.put("ownerRealName", real);
            m.put("ownerBound", ownerUserId != null || (login != null && !login.isBlank()) || (real != null && !real.isBlank()));
            m.put("ownerName", displayName(real, login, wsId));
            m.put("appCount", rs.getInt("app_count"));
            m.put("publishedCount", rs.getInt("published_count"));
            m.put("deletedAppCount", rs.getInt("deleted_app_count"));
            m.put("conversationCount", rs.getInt("conv_count"));
            m.put("dataSourceCount", rs.getInt("ds_count"));
            m.put("sampleApps", Json.read(rs.getString("sample_apps")));
            m.put("lastActiveAt", Db.iso(Db.ts(rs, "last_active_at")));
            m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
            return m;
        }).list();
    }

    /** 员工 / 工作空间 360° 细查档案（含近 30 日活跃趋势、应用类型分布、名下应用列表与任务/发布活动时间线） */
    public Map<String, Object> workspaceProfile(String wsId) {
        var wsOpt = jdbc.sql("""
                select w.id, w.owner_user_id, w.created_at,
                       u.login_name, u.real_name, u.email, u.last_login_at,
                       (select count(*) from app a where a.workspace_id = w.id and a.deleted_at is null) as app_count,
                       (select count(*) from app a where a.workspace_id = w.id and a.deleted_at is null and a.published_version_id is not null) as published_count,
                       (select count(*) from conversation c where c.workspace_id = w.id and c.deleted_at is null) as conv_count,
                       (select count(*) from data_source ds where ds.workspace_id = w.id and ds.deleted_at is null) as ds_count
                from workspace w
                left join app_user u on u.id = w.owner_user_id
                where w.id = ?
                """).param(wsId).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            String login = rs.getString("login_name");
            String real = rs.getString("real_name");
            String uid = rs.getString("owner_user_id");
            m.put("workspaceId", rs.getString("id"));
            m.put("ownerUserId", uid);
            m.put("ownerLogin", login);
            m.put("ownerRealName", real);
            m.put("ownerEmail", rs.getString("email"));
            m.put("ownerBound", uid != null || (login != null && !login.isBlank()) || (real != null && !real.isBlank()));
            m.put("ownerName", displayName(real, login, wsId));
            m.put("appCount", rs.getInt("app_count"));
            m.put("publishedCount", rs.getInt("published_count"));
            m.put("conversationCount", rs.getInt("conv_count"));
            m.put("dataSourceCount", rs.getInt("ds_count"));
            m.put("lastLoginAt", Db.iso(Db.ts(rs, "last_login_at")));
            m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
            return m;
        }).optional();
        if (wsOpt.isEmpty()) throw ApiException.notFound("工作空间");
        Map<String, Object> owner = wsOpt.get();

        ZoneId zone = ZoneId.of("Asia/Shanghai");
        LocalDate today = LocalDate.now(zone);
        LocalDate start30 = today.minusDays(29);
        OffsetDateTime startTs = start30.atStartOfDay(zone).toOffsetDateTime();
        OffsetDateTime endTs = today.plusDays(1).atStartOfDay(zone).toOffsetDateTime();

        Map<LocalDate, Long> tasksByDay = new HashMap<>();
        jdbc.sql("""
                select (created_at at time zone 'Asia/Shanghai')::date as d, count(*) as c
                from task where workspace_id = ? and created_at >= ? and created_at < ?
                group by 1
                """).params(wsId, startTs, endTs).query((rs, i) -> {
            tasksByDay.put(rs.getObject("d", LocalDate.class), rs.getLong("c"));
            return null;
        }).list();

        Map<LocalDate, Long> pvByDay = new HashMap<>();
        jdbc.sql("""
                select p.day as d, coalesce(sum(p.pv), 0) as c
                from app_pageview_daily p join app a on a.id = p.app_id
                where a.workspace_id = ? and a.deleted_at is null and p.day >= ? and p.day <= ?
                group by 1
                """).params(wsId, start30, today).query((rs, i) -> {
            pvByDay.put(rs.getObject("d", LocalDate.class), rs.getLong("c"));
            return null;
        }).list();

        List<Map<String, Object>> daily30d = new ArrayList<>(30);
        int activeDays30d = 0;
        long totalPv30d = 0;
        long totalTasks30d = 0;
        for (LocalDate d = start30; !d.isAfter(today); d = d.plusDays(1)) {
            long tc = tasksByDay.getOrDefault(d, 0L);
            long pc = pvByDay.getOrDefault(d, 0L);
            if (tc > 0 || pc > 0) activeDays30d++;
            totalTasks30d += tc;
            totalPv30d += pc;
            daily30d.add(Map.of("date", d.toString(), "tasks", tc, "pv", pc));
        }

        long okTasks30d = jdbc.sql("select count(*) from task where workspace_id = ? and created_at >= ? and created_at < ? and status = 'SUCCEEDED'")
                .params(wsId, startTs, endTs).query(Long.class).single();
        long termTasks30d = jdbc.sql("select count(*) from task where workspace_id = ? and created_at >= ? and created_at < ? and status in ('SUCCEEDED','FAILED','CANCELLED')")
                .params(wsId, startTs, endTs).query(Long.class).single();
        owner.put("activeDays30d", activeDays30d);
        owner.put("totalPv30d", totalPv30d);
        owner.put("totalTasks30d", totalTasks30d);
        owner.put("taskSuccessRate30d", termTasks30d == 0 ? 0.0 : Math.round((double) okTasks30d * 1000.0 / termTasks30d) / 10.0);

        List<Map<String, Object>> typeBreakdown = jdbc.sql("""
                select coalesce(nullif(type, ''), '通用应用') as k, count(*) as c
                from app where workspace_id = ? and deleted_at is null
                group by 1 order by 2 desc
                """).param(wsId).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", rs.getString("k"));
            m.put("count", rs.getLong("c"));
            return m;
        }).list();

        List<Map<String, Object>> wsApps = jdbc.sql("""
                select a.id, a.name, a.slug, a.type, a.phase,
                       (a.published_version_id is not null) as published,
                       coalesce((select sum(p.pv) from app_pageview_daily p where p.app_id = a.id), 0) as total_pv,
                       a.updated_at
                from app a
                where a.workspace_id = ? and a.deleted_at is null
                order by a.updated_at desc
                limit 30
                """).param(wsId).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("name", rs.getString("name"));
            m.put("slug", rs.getString("slug"));
            m.put("type", rs.getString("type"));
            m.put("phase", rs.getString("phase"));
            m.put("published", rs.getBoolean("published"));
            m.put("totalPv", rs.getLong("total_pv"));
            m.put("updatedAt", Db.iso(Db.ts(rs, "updated_at")));
            return m;
        }).list();

        List<Map<String, Object>> timeline = jdbc.sql("""
                select t.id, t.type, t.status, t.error_code, t.error_message,
                       t.app_id, coalesce(a.name, '') as app_name,
                       coalesce(extract(epoch from (t.finished_at - t.started_at)) * 1000, 0)::bigint as duration_ms,
                       t.created_at
                from task t
                left join app a on a.id = t.app_id
                where t.workspace_id = ?
                order by t.created_at desc
                limit 40
                """).param(wsId).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("kind", "task");
            m.put("taskType", rs.getString("type"));
            m.put("status", rs.getString("status"));
            m.put("errorCode", rs.getString("error_code"));
            m.put("errorMessage", rs.getString("error_message"));
            m.put("appId", rs.getString("app_id"));
            m.put("appName", rs.getString("app_name"));
            m.put("durationMs", rs.getLong("duration_ms"));
            m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
            return m;
        }).list();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("owner", owner);
        out.put("daily30d", daily30d);
        out.put("typeBreakdown", typeBreakdown);
        out.put("apps", wsApps);
        out.put("timeline", timeline);
        return out;
    }

    /** 设置或重置指定工作空间的自定义配额 */
    public Map<String, Object> updateQuota(String wsId, JsonNode body, String actor) {
        long exists = jdbc.sql("select count(*) from workspace where id = ?").param(wsId).query(Long.class).single();
        if (exists == 0) throw ApiException.notFound("工作空间");

        boolean reset = body.path("reset").asBoolean(false);
        Integer maxApps = optInt(body, "maxApps", 1, 500, "应用数量上限");
        Integer dailyTaskLimit = optInt(body, "dailyTaskLimit", 1, 5000, "每日任务上限");
        Integer maxConcurrentTasks = optInt(body, "maxConcurrentTasks", 1, 50, "同时运行任务上限");
        Integer cloudDbQuotaMb = optInt(body, "cloudDbQuotaMb", 10, 10240, "共享云库容量上限(MB)");
        Integer serviceDbQuotaMb = optInt(body, "serviceDbQuotaMb", 10, 51200, "托管数据库容量上限(MB)");
        String note = clip(body.path("note").asText("").trim(), 200);
        if (note.isEmpty()) note = null;

        if (reset || (maxApps == null && dailyTaskLimit == null && maxConcurrentTasks == null
                && cloudDbQuotaMb == null && serviceDbQuotaMb == null)) {
            jdbc.sql("delete from workspace_quota where workspace_id = ?").param(wsId).update();
            audit(actor, "QUOTA_RESET", "workspace", wsId, Map.of("reset", true));
        } else {
            jdbc.sql("""
                    insert into workspace_quota (workspace_id, max_apps, daily_task_limit, max_concurrent_tasks,
                                                 cloud_db_quota_mb, service_db_quota_mb, note, updated_by, updated_at)
                    values (?, ?, ?, ?, ?, ?, ?, ?, now())
                    on conflict (workspace_id) do update set
                      max_apps = excluded.max_apps,
                      daily_task_limit = excluded.daily_task_limit,
                      max_concurrent_tasks = excluded.max_concurrent_tasks,
                      cloud_db_quota_mb = excluded.cloud_db_quota_mb,
                      service_db_quota_mb = excluded.service_db_quota_mb,
                      note = excluded.note,
                      updated_by = excluded.updated_by,
                      updated_at = now()
                    """).params(wsId, maxApps, dailyTaskLimit, maxConcurrentTasks, cloudDbQuotaMb, serviceDbQuotaMb, note, actor).update();

            Map<String, Object> detail = new LinkedHashMap<>();
            if (maxApps != null) detail.put("maxApps", maxApps);
            if (dailyTaskLimit != null) detail.put("dailyTaskLimit", dailyTaskLimit);
            if (maxConcurrentTasks != null) detail.put("maxConcurrentTasks", maxConcurrentTasks);
            if (cloudDbQuotaMb != null) detail.put("cloudDbQuotaMb", cloudDbQuotaMb);
            if (serviceDbQuotaMb != null) detail.put("serviceDbQuotaMb", serviceDbQuotaMb);
            if (note != null) detail.put("note", note);
            audit(actor, "QUOTA_UPDATE", "workspace", wsId, detail);
        }

        var lim = quota.effectiveLimits(wsId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("workspaceId", wsId);
        out.put("maxApps", lim.maxApps());
        out.put("dailyTaskLimit", lim.dailyTaskLimit());
        out.put("maxConcurrentTasks", lim.maxConcurrentTasks());
        out.put("cloudDbQuotaMb", lim.cloudDbQuotaMb());
        out.put("serviceDbQuotaMb", lim.serviceDbQuotaMb());
        out.put("custom", lim.custom());
        out.put("note", lim.note());
        return out;
    }

    private <T> T withPublishLifecycleLock(String appId, String opLabel, java.util.function.Supplier<T> action) {
        if (publishLocks != null) {
            return publishLocks.withLock(appId, opLabel, action);
        }
        if (appService != null) {
            return appService.withPublishLifecycleLock(appId, opLabel, action);
        }
        return action.get();
    }

    private void firePublishLifecycleHook(String phase) {
        if (publishLocks != null) {
            publishLocks.fireLifecycleHook(phase);
        }
    }

    private <T> T executeInTx(java.util.function.Supplier<T> work) {
        if (txTemplate == null) return work.get();
        return txTemplate.execute(st -> work.get());
    }

    /** 强行下线已发布站点（统一受应用级发布生命周期锁保护；先停单体服务再原子提交 DB 与审计，防止与发布/回退并发错位） */
    public Map<String, Object> unpublishApp(String id, String actor) {
        AppRow pre = apps.findById(id).orElseThrow(() -> ApiException.notFound("应用"));
        if (pre.deletedAt() != null) throw ApiException.conflict("APP_DELETED", "应用已被删除，无需下线");
        return withPublishLifecycleLock(pre.id(), "管理员强制下线", () -> {
            AppRow app = apps.findById(id).orElseThrow(() -> ApiException.notFound("应用"));
            if (app.deletedAt() != null) throw ApiException.conflict("APP_DELETED", "应用已被删除，无需下线");
            String prevPubVid = app.publishedVersionId();
            firePublishLifecycleHook("admin_unpublish:after_lock");
            boolean stoppedService = false;
            if (app.isService() && monolithService != null) {
                try {
                    monolithService.adminStop(id);
                    stoppedService = true;
                } catch (Exception ignored) {}
            }
            try {
                firePublishLifecycleHook("admin_unpublish:after_stop_before_db");
                executeInTx(() -> {
                    apps.lock(id);
                    jdbc.sql("update app set published_version_id = null, updated_at = now() where id = ?").param(id).update();
                    jdbc.sql("update deployment set status = 'inactive' where app_id = ? and status = 'active'").param(id).update();
                    audit(actor, "APP_UNPUBLISH", "app", id, Map.of("name", app.name(), "workspaceId", app.workspaceId()));
                    return null;
                });
            } catch (RuntimeException | Error ex) {
                if (stoppedService && app.isService() && monolithService != null
                        && prevPubVid != null && !prevPubVid.isBlank()) {
                    monolithService.bestEffortRevertLiveDeploy(app, prevPubVid);
                }
                throw ex;
            }
            if (cloudService != null) {
                cloudService.invalidateMetaCache(id);
            }
            firePublishLifecycleHook("admin_unpublish:after_db");
            return Map.of("id", id, "name", app.name(), "published", false);
        });
    }

    /** 管理员治理操作：强行休眠 / 停止 / 唤醒指定单体服务 */
    public Map<String, Object> controlMonolithService(String appId, String action, String actor) throws Exception {
        if (monolithService == null) throw ApiException.validation("当前环境未启用单体服务托管");
        AppRow app = apps.findById(appId).filter(AppRow::isService).orElseThrow(() -> ApiException.notFound("单体服务"));
        Map<String, Object> res;
        String auditAction;
        switch (action) {
            case "sleep" -> { res = monolithService.adminSleep(appId); auditAction = "SERVICE_SLEEP"; }
            case "stop" -> { res = monolithService.adminStop(appId); auditAction = "SERVICE_STOP"; }
            case "start" -> { res = monolithService.adminStart(appId); auditAction = "SERVICE_START"; }
            default -> throw ApiException.validation("不支持的服务操作：" + action);
        }
        audit(actor, auditAction, "app", appId, Map.of("name", app.name(), "workspaceId", app.workspaceId(), "action", action));
        return res;
    }

    private List<Map<String, Object>> queryMonolithServices() {
        record RawServiceRow(String appId, String slug, String status, String prevEp, Map<String, Object> view) {}
        String providerName = monolithService == null ? "local" : monolithService.providerName();
        List<RawServiceRow> rows = jdbc.sql("""
                select s.app_id, a.name, a.slug, a.workspace_id, a.published_version_id,
                       s.runtime, s.framework, s.status, s.preview_endpoint_url, s.port, s.memory_mb, s.cpu_millicores,
                       s.idle_sleep_min, s.pg_enabled, s.pg_schema, s.pvc_enabled, s.pvc_size_gi,
                       s.last_access_at, s.last_started_at, s.last_error, s.updated_at,
                       u.login_name, u.real_name
                from app_service s
                join app a on a.id = s.app_id
                left join workspace w on w.id = a.workspace_id
                left join app_user u on u.id = w.owner_user_id
                where a.deleted_at is null
                order by case s.status when 'running' then 0 when 'failed' then 1 when 'building' then 2 when 'sleeping' then 3 else 4 end,
                         s.updated_at desc
                limit 200
                """).query((rs, i) -> {
            String appId = rs.getString("app_id");
            String slug = rs.getString("slug");
            String status = rs.getString("status");
            String prevEp = rs.getString("preview_endpoint_url");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("appId", appId);
            m.put("name", rs.getString("name"));
            m.put("slug", slug);
            m.put("workspaceId", rs.getString("workspace_id"));
            m.put("published", rs.getString("published_version_id") != null);
            String login = rs.getString("login_name");
            String real = rs.getString("real_name");
            m.put("ownerLogin", login);
            m.put("ownerRealName", real);
            m.put("ownerName", displayName(real, login, rs.getString("workspace_id")));
            m.put("runtime", rs.getString("runtime"));
            m.put("framework", rs.getString("framework"));
            m.put("provider", providerName);
            m.put("status", status);
            m.put("port", rs.getInt("port"));
            m.put("memoryMb", rs.getInt("memory_mb"));
            m.put("cpuMillicores", rs.getInt("cpu_millicores"));
            m.put("idleSleepMin", rs.getInt("idle_sleep_min"));
            m.put("pgEnabled", rs.getBoolean("pg_enabled"));
            m.put("pgSchema", rs.getString("pg_schema"));
            m.put("pvcEnabled", rs.getBoolean("pvc_enabled"));
            m.put("pvcSizeGi", rs.getInt("pvc_size_gi"));
            m.put("lastAccessAt", Db.iso(Db.ts(rs, "last_access_at")));
            m.put("lastStartedAt", Db.iso(Db.ts(rs, "last_started_at")));
            m.put("lastError", rs.getString("last_error"));
            m.put("updatedAt", Db.iso(Db.ts(rs, "updated_at")));
            return new RawServiceRow(appId, slug, status, prevEp, m);
        }).list();
        // JDBC 连接释放后再做运行态探活，避免在 ResultSet 回调里长时间占用数据库连接池
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (RawServiceRow r : rows) {
            if ("running".equals(r.status()) && monolithService != null
                    && !monolithService.isEffectivelyRunning(r.appId(), r.slug(), r.prevEp())) {
                r.view().put("status", "sleeping");
            }
            out.add(r.view());
        }
        return out;
    }

    /** 从回收站恢复被软删除的应用 */
    public Map<String, Object> restoreApp(String id, String actor) {
        AppRow app = apps.findById(id).orElseThrow(() -> ApiException.notFound("应用"));
        if (app.deletedAt() == null) throw ApiException.conflict("APP_NOT_DELETED", "应用未被删除，无需恢复");
        jdbc.sql("update app set deleted_at = null, updated_at = now() where id = ?").param(id).update();
        audit(actor, "APP_RESTORE", "app", id, Map.of("name", app.name(), "workspaceId", app.workspaceId()));
        return Map.of("id", id, "name", app.name(), "restored", true);
    }

    /** 管理员软删除应用（含下线站点与清草稿；统一受应用级发布生命周期锁保护，存在进行中任务时拒绝） */
    public Map<String, Object> deleteApp(String id, String actor) {
        AppRow pre = apps.findById(id).orElseThrow(() -> ApiException.notFound("应用"));
        if (pre.deletedAt() != null) return Map.of("id", id, "name", pre.name(), "deleted", true);
        return withPublishLifecycleLock(pre.id(), "删除应用", () -> {
            AppRow app = apps.findById(id).orElseThrow(() -> ApiException.notFound("应用"));
            if (app.deletedAt() != null) return Map.of("id", id, "name", app.name(), "deleted", true);
            appService.delete(app.workspaceId(), id);
            audit(actor, "APP_DELETE", "app", id, Map.of("name", app.name(), "workspaceId", app.workspaceId()));
            return Map.of("id", id, "name", app.name(), "deleted", true);
        });
    }

    /** 管理员强行停止进行中或排队中的任务 */
    public Map<String, Object> cancelTask(String id, String actor) {
        TaskRow t = tasks.findById(id).orElseThrow(() -> ApiException.notFound("任务"));
        TaskRow cancelled = taskService.cancel(t.workspaceId(), id);
        audit(actor, "TASK_CANCEL", "task", id, Map.of("appId", t.appId(), "workspaceId", t.workspaceId(), "status", cancelled.status()));
        return views.task(cancelled);
    }

    /** 管理员运维重跑失败或被取消的任务 */
    public Map<String, Object> retryTask(String id, String actor) {
        TaskRow t = tasks.findById(id).orElseThrow(() -> ApiException.notFound("任务"));
        TaskRow retried = taskService.retry(t.workspaceId(), id, "admin-" + UUID.randomUUID());
        audit(actor, "TASK_RETRY", "task", id, Map.of("newTaskId", retried.id(), "appId", t.appId(), "workspaceId", t.workspaceId()));
        return views.task(retried);
    }

    /** 设置或取消灵感社区作品的精选置顶权重 */
    public Map<String, Object> featureTemplate(String id, JsonNode body, String actor) {
        String name = jdbc.sql("select name from template where id = ?").param(id).query(String.class).optional()
                .orElseThrow(() -> ApiException.notFound("作品"));
        boolean featured = body.path("featured").asBoolean(true);
        int pinnedOrder = body.has("pinnedOrder") && !body.get("pinnedOrder").isNull()
                ? body.get("pinnedOrder").asInt(featured ? 10 : 0)
                : (featured ? 10 : 0);
        if (pinnedOrder < 0 || pinnedOrder > 999) {
            throw ApiException.validation("置顶权重需要在 0～999 之间");
        }
        jdbc.sql("update template set featured = ?, pinned_order = ? where id = ?")
                .params(featured, featured ? pinnedOrder : 0, id).update();
        audit(actor, "TEMPLATE_FEATURE", "template", id,
                Map.of("name", name, "featured", featured, "pinnedOrder", featured ? pinnedOrder : 0));
        return Map.of("id", id, "featured", featured, "pinnedOrder", featured ? pinnedOrder : 0);
    }

    /** 管理员从灵感社区删除违规或低质作品 */
    public Map<String, Object> deleteTemplate(String id, String actor) {
        var row = jdbc.sql("select name, object_key, preview_prefix from template where id = ?")
                .param(id)
                .query((rs, i) -> Map.of(
                        "name", rs.getString("name"),
                        "objectKey", rs.getString("object_key"),
                        "previewPrefix", rs.getString("preview_prefix") == null ? "" : rs.getString("preview_prefix")))
                .optional()
                .orElseThrow(() -> ApiException.notFound("作品"));
        jdbc.sql("delete from template where id = ?").param(id).update();
        try {
            if (!row.get("objectKey").isBlank()) store.delete(row.get("objectKey"));
            if (!row.get("previewPrefix").isBlank()) store.deletePrefix(row.get("previewPrefix") + "/");
        } catch (Exception ignore) { /* 对象存储文件不存在不影响记录删除 */ }
        audit(actor, "TEMPLATE_DELETE", "template", id, Map.of("name", row.get("name")));
        return Map.of("id", id, "deleted", true);
    }

    /** 分诊与处理用户反馈（同一事务完成状态更新与审计留痕，兼容 open/in_progress 下 resolved_at 为空） */
    @Transactional
    public Map<String, Object> triageFeedback(String id, JsonNode body, String actor) {
        long exists = jdbc.sql("select count(*) from help_feedback where id = ?").param(id).query(Long.class).single();
        if (exists == 0) throw ApiException.notFound("反馈");
        String status = body.path("status").asText("").trim();
        if (!FEEDBACK_STATUSES.contains(status)) {
            throw ApiException.validation("不支持的反馈状态：" + status);
        }
        String adminNote = body.has("adminNote") && !body.get("adminNote").isNull()
                ? clip(body.path("adminNote").asText("").trim(), 500)
                : null;
        if (adminNote != null && adminNote.isEmpty()) adminNote = null;

        boolean resolved = "resolved".equals(status) || "ignored".equals(status);
        jdbc.sql("""
                update help_feedback
                set status = ?, admin_note = ?, resolved_at = case when ? then coalesce(resolved_at, now()) else null end
                where id = ?
                """).params(status, adminNote, resolved, id).update();

        List<String> resolvedRows = jdbc.sql("select resolved_at from help_feedback where id = ?")
                .param(id).query((rs, i) -> Db.iso(Db.ts(rs, "resolved_at"))).list();
        String resolvedAt = resolvedRows.isEmpty() ? null : resolvedRows.get(0);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("status", status);
        if (adminNote != null) detail.put("adminNote", adminNote);
        audit(actor, "FEEDBACK_TRIAGE", "feedback", id, detail);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("status", status);
        out.put("adminNote", adminNote);
        out.put("resolvedAt", resolvedAt);
        return out;
    }

    /** 清理限流触发记录（全部或按指定 bucket） */
    public Map<String, Object> clearRateLimits(JsonNode body, String actor) {
        String bucket = body.path("bucket").asText("").trim();
        int cleared;
        if (bucket.isEmpty()) {
            cleared = jdbc.sql("delete from rate_limit_hit").update();
            if (dbQuota != null) dbQuota.clearWriteRateLimits(null);
        } else {
            cleared = jdbc.sql("delete from rate_limit_hit where bucket = ?").param(bucket).update();
        }
        audit(actor, "RATE_LIMIT_CLEAR", "rate_limit", bucket.isEmpty() ? "all" : bucket, Map.of("clearedCount", cleared));
        return Map.of("clearedCount", cleared, "bucket", bucket.isEmpty() ? "all" : bucket);
    }

    /** 管理员单应用数据库配额更新 / 手动限写与解封（含审计日志） */
    public Map<String, Object> updateAppDbQuota(String appId, JsonNode body, String actor) {
        if (dbQuota == null) throw ApiException.validation("数据库配额服务未就绪");
        boolean resetQuota = body.path("resetQuota").asBoolean(false);
        Integer quotaMb = optInt(body, "quotaMb", 10, 51200, "单应用数据库容量上限(MB)");
        Boolean writeBlocked = body.has("writeBlocked") && !body.get("writeBlocked").isNull()
                ? body.get("writeBlocked").asBoolean()
                : null;
        String reason = clip(body.path("reason").asText("").trim(), 200);
        if (reason.isEmpty()) reason = null;

        Map<String, Object> res = dbQuota.adminUpdateAppDbQuota(appId, quotaMb, resetQuota, writeBlocked, reason, actor);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("appName", res.get("appName"));
        if (quotaMb != null) detail.put("quotaMb", quotaMb);
        if (resetQuota) detail.put("resetQuota", true);
        if (writeBlocked != null) detail.put("writeBlocked", writeBlocked);
        if (reason != null) detail.put("reason", reason);
        String action = writeBlocked == null ? "DB_QUOTA_UPDATE"
                : (writeBlocked ? "DB_WRITE_BLOCK" : "DB_WRITE_UNBLOCK");
        audit(actor, action, "app", appId, detail);
        return res;
    }

    /** 授予或撤销 SSO 用户的平台管理员权限（禁止降级当前操作者本人或固定白名单账号） */
    public Map<String, Object> updateUserRole(String userId, JsonNode body, String actor, String currentUserId) {
        var row = jdbc.sql("select id, login_name, real_name, role from app_user where id = ?")
                .param(userId)
                .query((rs, i) -> Map.of(
                        "id", rs.getString("id"),
                        "loginName", rs.getString("login_name"),
                        "realName", displayName(rs.getString("real_name"), rs.getString("login_name"), rs.getString("id")),
                        "role", rs.getString("role") == null ? "user" : rs.getString("role").toLowerCase()))
                .optional()
                .orElseThrow(() -> ApiException.notFound("用户"));

        String role = body.path("role").asText("").trim().toLowerCase();
        if (!USER_ROLES.contains(role)) {
            throw ApiException.validation("不支持的角色类型：" + role);
        }
        if (currentUserId != null && currentUserId.equals(userId) && !"admin".equals(role)) {
            throw ApiException.conflict("SELF_DEMOTE_FORBIDDEN", "不能撤销当前登录账号自身的管理员权限");
        }
        if (adminAuth.isAllowlistedLogin(row.get("loginName")) && !"admin".equals(role)) {
            throw ApiException.conflict("ALLOWLIST_IMMUTABLE", "该账号属于系统配置白名单固定管理员，无法通过界面降级");
        }

        jdbc.sql("update app_user set role = ? where id = ?").params(role, userId).update();
        audit(actor, "ADMIN_ROLE_UPDATE", "user", userId, Map.of(
                "loginName", row.get("loginName"),
                "previousRole", row.get("role"),
                "role", role));
        return Map.of(
                "id", userId,
                "loginName", row.get("loginName"),
                "realName", row.get("realName"),
                "role", role);
    }

    /** 管理员调整已发布站点的访问权限级别（public / login / members） */
    public Map<String, Object> updateSiteAccess(String appId, JsonNode body, String actor) {
        AppRow app = apps.findById(appId).orElseThrow(() -> ApiException.notFound("应用"));
        if (app.deletedAt() != null) {
            throw ApiException.conflict("APP_DELETED", "应用已被删除，无法修改站点访问权限");
        }
        String level = body.path("level").asText("").trim().toLowerCase();
        if (!SITE_ACCESS_LEVELS.contains(level)) {
            throw ApiException.validation("不支持的站点访问级别：" + level);
        }
        jdbc.sql("""
                insert into app_site_access (app_id, level, updated_at)
                values (?, ?, now())
                on conflict (app_id) do update set
                    level = excluded.level,
                    published_level = case when app_site_access.published_level is not null then excluded.level else app_site_access.published_level end,
                    published_updated_at = case when app_site_access.published_level is not null then now() else app_site_access.published_updated_at end,
                    updated_at = now()
                """).params(appId, level).update();
        audit(actor, "SITE_ACCESS_UPDATE", "app", appId, Map.of(
                "name", app.name(),
                "workspaceId", app.workspaceId(),
                "accessLevel", level));
        return Map.of("id", appId, "name", app.name(), "accessLevel", level);
    }

    private record ResolvedTarget(String ref, String workspaceId, String label, String loginName, String realName,
                                  boolean willProvisionWorkspace, boolean sameWorkspace) {}

    private record OAuthSnapshot(boolean connected, String status, String brand, String feishuName) {}

    private record ConnectorMeta(String id, String workspaceId, String name, String kind, String mode,
                                 boolean enabled, String authMode, boolean fallbackToUserOAuth) {
        boolean isShared() { return workspaceId == null || workspaceId.isBlank(); }
        boolean requiresUserOAuth() {
            String m = authMode == null ? "" : authMode.trim().toLowerCase(Locale.ROOT);
            return "user_oauth".equals(m) || "oauth".equals(m) || "personal".equals(m) || "user".equals(m);
        }
    }

    private record TriggerRow(String id, String name, String kind, String cronExpr, String tableName,
                              boolean enabled, String actionType, JsonNode actionConfig,
                              String lastRunAt, String lastStatus, String lastError) {
        String connectorId() {
            return actionConfig == null ? "" : actionConfig.path("connectorId").asText("").trim();
        }
    }

    private record AssistantRef(boolean exists, boolean enabled, String name, String feishuConnectorId,
                                String presetId, boolean feishuPushEnabled) {}

    /**
     * 应用交接前 6 大类就绪度检查（只读，不创建目标工作空间、不修改任何记录）：
     * 1. code（代码与版本历史）
     * 2. liveSite（线上站点与访问权限）
     * 3. cloudData（云数据库与业务数据）
     * 4. dataSources（绑定数据源与凭证）
     * 5. feishuConnectors（飞书连接器与工作区个人授权）
     * 6. scheduledTasks（定时任务与自动化触发器）
     */
    public Map<String, Object> handoverPreview(String appId, String rawTarget, boolean includeDs) {
        AppRow app = apps.findById(appId).orElseThrow(() -> ApiException.notFound("应用"));
        if (app.deletedAt() != null) {
            throw ApiException.conflict("APP_DELETED", "应用已移入回收站，请先恢复后再评估交接");
        }
        String trimmedTarget = rawTarget == null ? "" : rawTarget.trim();
        ResolvedTarget target = trimmedTarget.isEmpty() ? null : resolveExistingTarget(trimmedTarget, app.workspaceId());
        return buildHandoverPreview(app, target, includeDs);
    }

    private ResolvedTarget resolveExistingTarget(String ref, String fromWs) {
        var wsRow = jdbc.sql("""
                select w.id, u.login_name, u.real_name
                from workspace w
                left join app_user u on u.id = w.owner_user_id
                where w.id = ?
                limit 1
                """).param(ref).query((rs, i) -> new String[]{
                rs.getString("id"), rs.getString("login_name"), rs.getString("real_name")
        }).optional();
        if (wsRow.isPresent()) {
            String[] r = wsRow.get();
            String wsId = r[0];
            return new ResolvedTarget(ref, wsId, formatOwnerLabel(r[2], r[1], wsId), r[1], r[2], false, wsId.equals(fromWs));
        }

        var userRow = jdbc.sql("""
                select id, login_name, real_name
                from app_user
                where id = ? or lower(login_name) = lower(?)
                order by last_login_at desc nulls last, created_at desc
                limit 1
                """).params(ref, ref).query((rs, i) -> new String[]{
                rs.getString("id"), rs.getString("login_name"), rs.getString("real_name")
        }).optional();
        if (userRow.isPresent()) {
            String[] u = userRow.get();
            String ownedWs = jdbc.sql("select id from workspace where owner_user_id = ? order by created_at asc limit 1")
                    .param(u[0]).query(String.class).optional().orElse(null);
            boolean willProvision = ownedWs == null;
            String label = formatOwnerLabel(u[2], u[1], ownedWs != null ? ownedWs : u[0]);
            return new ResolvedTarget(ref, ownedWs, label, u[1], u[2], willProvision, ownedWs != null && ownedWs.equals(fromWs));
        }
        throw ApiException.notFound("工作空间或员工账号 (" + ref + ")");
    }

    private Map<String, Object> buildHandoverPreview(AppRow app, ResolvedTarget target, boolean includeDs) {
        String appId = app.id();
        String fromWs = app.workspaceId();
        String toWs = target == null ? null : target.workspaceId();
        boolean sameWs = target != null && target.sameWorkspace();

        Map<String, Object> owner = workspaceOwnerDetail(fromWs);
        Map<String, Object> publishedVersion = loadVersionBrief(app.publishedVersionId());
        Map<String, Object> currentVersion = loadVersionBrief(app.currentVersionId());
        boolean hasDraftRow = Boolean.TRUE.equals(
                jdbc.sql("select exists(select 1 from draft where app_id = ?)").param(appId).query(Boolean.class).single());
        boolean hasUnpublishedDraft = hasDraftRow
                || (app.currentVersionId() != null && !Objects.equals(app.currentVersionId(), app.publishedVersionId()));
        Map<String, Object> pendingPublishRequest = jdbc.sql("""
                select id, version_id, version_number, status, created_at
                from publish_request
                where app_id = ? and status = 'pending'
                order by created_at desc
                limit 1
                """).param(appId).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("versionId", rs.getString("version_id"));
            m.put("versionNumber", rs.getInt("version_number"));
            m.put("status", rs.getString("status"));
            m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
            return m;
        }).optional().orElse(null);
        long activeTasks = jdbc.sql("""
                select count(*) from task
                where app_id = ? and status in ('QUEUED','PREPARING','RUNNING','VERIFYING','COMMITTING','CANCELLING')
                """).param(appId).query(Long.class).single();

        // 站点访问与备份联系人（app_site_access.admins + 最新 publish_request.contacts）
        boolean published = app.publishedVersionId() != null && !app.publishedVersionId().isBlank();
        var accessRow = jdbc.sql("""
                select level, members, admins, published_level, published_members, published_admins
                from app_site_access
                where app_id = ?
                """).param(appId).query((rs, i) -> {
            String draftLevel = rs.getString("level");
            List<String> draftMembers = parseStringListJson(rs.getString("members"));
            List<String> draftAdmins = parseStringListJson(rs.getString("admins"));
            String pubLevel = rs.getString("published_level");
            List<String> pubMembers = rs.getString("published_members") == null ? draftMembers : parseStringListJson(rs.getString("published_members"));
            List<String> pubAdmins = rs.getString("published_admins") == null ? draftAdmins : parseStringListJson(rs.getString("published_admins"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("effectiveLevel", published && pubLevel != null && !pubLevel.isBlank() ? pubLevel : (draftLevel == null ? "public" : draftLevel));
            m.put("effectiveMembers", published ? pubMembers : draftMembers);
            m.put("effectiveAdmins", published ? pubAdmins : draftAdmins);
            m.put("draftAdmins", draftAdmins);
            m.put("pubAdmins", pubAdmins);
            return m;
        }).optional().orElse(null);

        String accessLevel = accessRow == null ? "public" : String.valueOf(accessRow.get("effectiveLevel"));
        @SuppressWarnings("unchecked")
        List<String> effMembers = accessRow == null ? List.of() : (List<String>) accessRow.get("effectiveMembers");
        @SuppressWarnings("unchecked")
        List<String> effAdmins = accessRow == null ? List.of() : (List<String>) accessRow.get("effectiveAdmins");
        @SuppressWarnings("unchecked")
        List<String> draftAdmins = accessRow == null ? List.of() : (List<String>) accessRow.get("draftAdmins");

        String latestContactsRaw = jdbc.sql("""
                select contacts from publish_request
                where app_id = ? and contacts is not null and btrim(contacts) <> ''
                order by created_at desc
                limit 1
                """).param(appId).query(String.class).optional().orElse("");
        List<String> backupContacts = collectBackupContacts(draftAdmins, effAdmins, latestContactsRaw);

        List<Map<String, Object>> recoveryActions = new ArrayList<>();
        Map<String, Object> categories = new LinkedHashMap<>();

        // 1. code
        int versionCount = jdbc.sql("select count(*) from version where app_id = ?").param(appId).query(Integer.class).single();
        Map<String, Object> codeCat = new LinkedHashMap<>();
        codeCat.put("key", "code");
        codeCat.put("label", "应用代码与版本历史");
        codeCat.put("versionCount", versionCount);
        codeCat.put("currentVersionNumber", currentVersion == null ? null : currentVersion.get("number"));
        codeCat.put("hasUnpublishedDraft", hasUnpublishedDraft);
        codeCat.put("status", "ready_auto_transfer");
        codeCat.put("summary", "共 " + versionCount + " 个版本将完整随应用划转" + (hasUnpublishedDraft ? "（含未发布草稿）" : ""));
        categories.put("code", codeCat);

        // 2. liveSite
        String siteUrl = published ? views.siteUrl(app.slug()) : null;
        Map<String, Object> liveSiteCat = new LinkedHashMap<>();
        liveSiteCat.put("key", "liveSite");
        liveSiteCat.put("label", "线上站点与访问权限");
        liveSiteCat.put("published", published);
        liveSiteCat.put("siteUrl", siteUrl);
        liveSiteCat.put("accessLevel", accessLevel);
        liveSiteCat.put("memberCount", effMembers.size());
        liveSiteCat.put("adminCount", effAdmins.size());
        liveSiteCat.put("status", published ? "ready_preserved" : "not_published");
        liveSiteCat.put("summary", published
                ? ("已发布（" + siteUrl + "），访问级别 " + accessLevel + "，成员 " + effMembers.size() + " 人 / 管理员 " + effAdmins.size() + " 人，交接期间不中断")
                : "尚未发布线上站点");
        categories.put("liveSite", liveSiteCat);

        // 3. cloudData
        Map<String, Object> cloudCat = inspectCloudDataCategory(appId);
        categories.put("cloudData", cloudCat);

        // 4. dataSources
        List<Map<String, Object>> dsItems = new ArrayList<>();
        int dsNeedsReauthCount = 0;
        var boundSources = jdbc.sql("""
                select ds.id, ds.workspace_id, ds.key, ds.name, ds.provider, ds.external_id, ds.auth_type
                from app_data_source ads
                join data_source ds on ds.id = ads.source_id
                where ads.app_id = ? and ds.deleted_at is null
                order by ads.created_at asc, ds.key asc
                """).param(appId).query((rs, i) -> {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", rs.getString("id"));
            r.put("workspaceId", rs.getString("workspace_id"));
            r.put("key", rs.getString("key"));
            r.put("name", rs.getString("name"));
            r.put("provider", rs.getString("provider"));
            r.put("externalId", rs.getString("external_id"));
            r.put("authType", rs.getString("auth_type"));
            return r;
        }).list();

        for (Map<String, Object> ds : boundSources) {
            String dsId = String.valueOf(ds.get("id"));
            String dsWs = (String) ds.get("workspaceId");
            String dsKey = String.valueOf(ds.get("key"));
            String dsName = ds.get("name") == null || String.valueOf(ds.get("name")).isBlank() ? dsKey : String.valueOf(ds.get("name"));
            String provider = ds.get("provider") == null ? "manual" : String.valueOf(ds.get("provider"));
            String externalId = (String) ds.get("externalId");
            String authType = ds.get("authType") == null ? "none" : String.valueOf(ds.get("authType"));
            boolean shared = dsWs == null || dsWs.isBlank();
            boolean personalAuth = isPersonalDataSourceAuth(authType);

            String itemStatus;
            String disposition;
            String reason = null;
            List<String> affectedFeatures = List.of();
            String recoveryPath = "/ecosystem?tab=sources";

            if (shared) {
                disposition = "will_keep_shared";
                itemStatus = personalAuth ? "needs_recipient_reauth" : "will_keep_shared";
                if (personalAuth) {
                    reason = "该共享数据源采用个人/访问者身份鉴权（" + authType + "），接手人需确认本人具备调用权限";
                    affectedFeatures = List.of("外部数据源查询（" + dsName + " / " + dsKey + "）");
                }
            } else if (sameWs || (toWs != null && toWs.equals(dsWs))) {
                disposition = "will_keep_shared";
                itemStatus = personalAuth ? "needs_recipient_reauth" : "will_keep_shared";
                if (personalAuth) {
                    reason = "该数据源采用个人/访问者身份鉴权（" + authType + "），接手人需确认本人具备调用权限";
                    affectedFeatures = List.of("外部数据源查询（" + dsName + " / " + dsKey + "）");
                }
            } else {
                boolean usedByOtherInFrom = Boolean.TRUE.equals(jdbc.sql("""
                        select exists(
                            select 1 from app_data_source ads
                            join app other_app on other_app.id = ads.app_id
                            where ads.source_id = ?
                              and ads.app_id <> ?
                              and other_app.workspace_id = ?
                              and other_app.deleted_at is null
                        )
                        """).params(dsId, appId, fromWs).query(Boolean.class).single());
                boolean extConflict = toWs != null && externalId != null && !externalId.isBlank() && Boolean.TRUE.equals(jdbc.sql("""
                        select exists(
                            select 1 from data_source target_ds
                            where target_ds.workspace_id = ?
                              and target_ds.provider = ?
                              and target_ds.external_id = ?
                              and target_ds.deleted_at is null
                        )
                        """).params(toWs, provider, externalId).query(Boolean.class).single());
                boolean keyConflict = toWs != null && Boolean.TRUE.equals(jdbc.sql("""
                        select exists(
                            select 1 from data_source target_ds
                            where target_ds.workspace_id = ?
                              and target_ds.key = ?
                              and target_ds.deleted_at is null
                        )
                        """).params(toWs, dsKey).query(Boolean.class).single());

                if (includeDs && !usedByOtherInFrom && !keyConflict && !extConflict) {
                    disposition = "will_move_private";
                    itemStatus = personalAuth ? "needs_recipient_reauth" : "will_move_private";
                    if (personalAuth) {
                        reason = "独占数据源将随应用迁入，但采用个人/访问者身份鉴权（" + authType + "），接手人需重新确认授权";
                        affectedFeatures = List.of("外部数据源查询（" + dsName + " / " + dsKey + "）");
                    }
                } else if (includeDs && (extConflict || keyConflict)) {
                    disposition = "will_rebind_target";
                    itemStatus = personalAuth ? "needs_recipient_reauth" : "will_rebind_target";
                    if (personalAuth) {
                        reason = "将自动改绑至目标空间等价数据源，但采用个人/访问者身份鉴权（" + authType + "），接手人需确认授权";
                        affectedFeatures = List.of("外部数据源查询（" + dsName + " / " + dsKey + "）");
                    }
                } else {
                    disposition = "will_unbind_needs_rebind";
                    itemStatus = "will_unbind_needs_rebind";
                    reason = usedByOtherInFrom
                            ? "该私有数据源仍被原空间其他应用共用，单应用转移时将按安全边界自动解绑，接手人需重新配置并绑定"
                            : "未勾选迁移私有数据源，转移后将自动解绑，接手人需重新配置并绑定";
                    affectedFeatures = List.of("外部数据源查询（" + dsName + " / " + dsKey + "）");
                }
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", dsId);
            item.put("key", dsKey);
            item.put("name", dsName);
            item.put("scope", shared ? "shared" : "private");
            item.put("provider", provider);
            item.put("authType", authType);
            item.put("status", itemStatus);
            item.put("disposition", disposition);
            if (reason != null) item.put("reason", reason);
            if (!affectedFeatures.isEmpty()) {
                item.put("affectedFeatures", affectedFeatures);
                item.put("recoveryPath", recoveryPath);
                dsNeedsReauthCount++;
                addRecoveryAction(recoveryActions, "dataSources",
                        "重新配置数据源「" + dsName + "」(" + dsKey + ")",
                        affectedFeatures, reason, recoveryPath);
            }
            dsItems.add(item);
        }

        Map<String, Object> dsCat = new LinkedHashMap<>();
        dsCat.put("key", "dataSources");
        dsCat.put("label", "绑定数据源与凭证");
        dsCat.put("total", dsItems.size());
        dsCat.put("needsReauthCount", dsNeedsReauthCount);
        dsCat.put("items", dsItems);
        dsCat.put("status", dsItems.isEmpty() ? "none" : (dsNeedsReauthCount > 0 ? "needs_reauth" : "ready_preserved"));
        dsCat.put("summary", dsItems.isEmpty()
                ? "未绑定外部数据源"
                : (dsNeedsReauthCount > 0
                        ? ("共 " + dsItems.size() + " 个数据源，其中 " + dsNeedsReauthCount + " 个需接手人重新绑定或授权")
                        : ("共 " + dsItems.size() + " 个数据源，可完整保留或自动迁移/改绑")));
        categories.put("dataSources", dsCat);

        // 5. feishuConnectors + 6. scheduledTasks
        AssistantRef assistant = loadAssistantRef(appId);
        List<TriggerRow> triggers = loadAppTriggers(appId);
        OAuthSnapshot fromOAuth = loadFeishuOAuth(fromWs);
        OAuthSnapshot toOAuth = toWs == null ? new OAuthSnapshot(false, "none", null, null) : loadFeishuOAuth(toWs);

        Map<String, List<String>> connFeatures = new LinkedHashMap<>();
        Set<String> assistantConnIds = new LinkedHashSet<>();
        if (assistant.exists() && assistant.feishuConnectorId() != null && !assistant.feishuConnectorId().isBlank()) {
            String cid = assistant.feishuConnectorId().trim();
            assistantConnIds.add(cid);
            connFeatures.computeIfAbsent(cid, k -> new ArrayList<>())
                    .add("应用 AI 助手「" + assistant.name() + "」飞书消息推送");
        }
        for (TriggerRow tr : triggers) {
            String cid = tr.connectorId();
            if (!cid.isEmpty() && tr.enabled()) {
                String label = ("cron".equals(tr.kind()) ? "定时任务「" : "自动化触发器「") + tr.name() + "」";
                connFeatures.computeIfAbsent(cid, k -> new ArrayList<>()).add(label);
            }
        }

        List<Map<String, Object>> connItems = new ArrayList<>();
        int connNeedsReauthCount = 0;
        boolean hasUserOAuthConnector = false;
        for (var e : connFeatures.entrySet()) {
            String cid = e.getKey();
            List<String> feats = e.getValue();
            ConnectorMeta meta = loadConnectorMeta(cid);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("connectorId", cid);
            item.put("affectedFeatures", feats);
            item.put("referencedByAssistant", assistantConnIds.contains(cid));
            if (meta == null) {
                item.put("name", cid);
                item.put("kind", "unknown");
                item.put("scope", "missing");
                item.put("exists", false);
                item.put("enabled", false);
                item.put("status", "needs_reauth");
                String reason = "引用的飞书连接器不存在或已被删除，需重新绑定有效连接器";
                item.put("reason", reason);
                item.put("recoveryPath", "/ecosystem?tab=connectors");
                connNeedsReauthCount++;
                addRecoveryAction(recoveryActions, "feishuConnectors",
                        "重新绑定飞书连接器 (" + cid + ")", feats, reason, "/ecosystem?tab=connectors");
            } else {
                if (meta.requiresUserOAuth()) hasUserOAuthConnector = true;
                item.put("name", meta.name());
                item.put("kind", meta.kind());
                item.put("mode", meta.mode());
                item.put("scope", meta.isShared() ? "shared" : "private");
                item.put("workspaceId", meta.workspaceId());
                item.put("exists", true);
                item.put("enabled", meta.enabled());
                boolean accessibleInTarget = meta.isShared() || sameWs || (toWs != null && toWs.equals(meta.workspaceId()));
                if (!meta.enabled()) {
                    item.put("status", "needs_reauth");
                    String reason = "飞书连接器「" + meta.name() + "」当前已停用，需启用或更换连接器";
                    item.put("reason", reason);
                    item.put("recoveryPath", "/ecosystem?tab=connectors");
                    connNeedsReauthCount++;
                    addRecoveryAction(recoveryActions, "feishuConnectors",
                            "启用或更换飞书连接器「" + meta.name() + "」", feats, reason, "/ecosystem?tab=connectors");
                } else if (!accessibleInTarget) {
                    item.put("status", "needs_reauth");
                    item.put("willUnlinkAssistant", assistantConnIds.contains(cid));
                    String reason = "飞书连接器「" + meta.name() + "」属于原归属人私有凭证，单应用转移不会跨空间迁出；转移后需由接手人重新授权并绑定";
                    item.put("reason", reason);
                    item.put("recoveryPath", "/ecosystem?tab=connectors");
                    connNeedsReauthCount++;
                    addRecoveryAction(recoveryActions, "feishuConnectors",
                            "重新授权并绑定飞书连接器「" + meta.name() + "」", feats, reason, "/ecosystem?tab=connectors");
                } else if (meta.requiresUserOAuth() && !sameWs && !toOAuth.connected()) {
                    item.put("status", "needs_reauth");
                    String reason = "飞书连接器「" + meta.name() + "」使用个人 OAuth 授权，接收方工作空间尚未完成飞书个人授权";
                    item.put("reason", reason);
                    item.put("recoveryPath", "/ecosystem?tab=connectors");
                    connNeedsReauthCount++;
                    addRecoveryAction(recoveryActions, "feishuConnectors",
                            "完成接收方飞书个人 OAuth 授权", feats, reason, "/ecosystem?tab=connectors");
                } else {
                    item.put("status", "ready_preserved");
                }
            }
            connItems.add(item);
        }

        boolean oauthGap = !sameWs && fromOAuth.connected() && !toOAuth.connected();
        if (oauthGap && hasUserOAuthConnector && connNeedsReauthCount == 0) {
            connNeedsReauthCount++;
            addRecoveryAction(recoveryActions, "feishuConnectors",
                    "完成接收方飞书个人 OAuth 授权",
                    List.of("飞书多维表格/云文档个人身份访问"),
                    "原空间已绑定飞书个人 OAuth（" + (fromOAuth.feishuName() == null ? "已授权" : fromOAuth.feishuName()) + "），接收方尚未授权",
                    "/ecosystem?tab=connectors");
        }

        Map<String, Object> feishuCat = new LinkedHashMap<>();
        feishuCat.put("key", "feishuConnectors");
        feishuCat.put("label", "飞书连接器与个人授权");
        feishuCat.put("total", connItems.size());
        feishuCat.put("needsReauthCount", connNeedsReauthCount);
        feishuCat.put("items", connItems);
        feishuCat.put("sourceOAuth", oauthView(fromOAuth));
        feishuCat.put("targetOAuth", oauthView(toOAuth));
        feishuCat.put("oauthGap", oauthGap);
        feishuCat.put("status", connNeedsReauthCount > 0 ? "needs_reauth"
                : (connItems.isEmpty() ? (oauthGap ? "needs_reauth" : "none") : "ready_preserved"));
        if (connItems.isEmpty() && oauthGap) {
            String oauthReason = "原归属空间已开启飞书个人 OAuth 授权，但接收方尚未授权；如应用涉及个人飞书文档/多维表格读写，请接手人重新授权";
            feishuCat.put("summary", oauthReason);
            feishuCat.put("needsReauthCount", 1);
            addRecoveryAction(recoveryActions, "feishuConnectors",
                    "确认并重新授权飞书个人 OAuth",
                    List.of("飞书个人文档 / 多维表格读写"),
                    oauthReason,
                    "/ecosystem?tab=connectors");
        } else {
            feishuCat.put("summary", connItems.isEmpty()
                    ? "未绑定私有飞书连接器"
                    : (connNeedsReauthCount > 0
                            ? ("共引用 " + connItems.size() + " 个飞书连接器，其中 " + connNeedsReauthCount + " 个在转移后需重新授权或绑定")
                            : ("共引用 " + connItems.size() + " 个飞书连接器，均为共享或目标空间可用")));
        }
        categories.put("feishuConnectors", feishuCat);

        // 6. scheduledTasks
        List<Map<String, Object>> taskItems = new ArrayList<>();
        int taskNeedsReauthCount = 0;
        String triggerRecoveryPath = "/apps/" + appId + "?tab=cloud";
        boolean targetHasDefaultFeishuBot = hasAccessibleFeishuBot(toWs);
        for (TriggerRow tr : triggers) {
            String cid = tr.connectorId();
            ConnectorMeta cm = cid.isEmpty() ? null : loadConnectorMeta(cid);
            Map<String, Object> dep = null;
            if (!cid.isEmpty()) {
                dep = new LinkedHashMap<>();
                dep.put("connectorId", cid);
                dep.put("exists", cm != null);
                dep.put("name", cm == null ? cid : cm.name());
                dep.put("kind", cm == null ? "unknown" : cm.kind());
                dep.put("scope", cm == null ? "missing" : (cm.isShared() ? "shared" : "private"));
                dep.put("workspaceId", cm == null ? null : cm.workspaceId());
                dep.put("enabled", cm != null && cm.enabled());
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", tr.id());
            item.put("name", tr.name());
            item.put("triggerType", tr.kind());
            item.put("kind", tr.kind());
            item.put("cronExpr", tr.cronExpr());
            item.put("tableName", tr.tableName());
            item.put("actionType", tr.actionType());
            item.put("enabled", tr.enabled());
            item.put("lastRunAt", tr.lastRunAt());
            item.put("lastStatus", tr.lastStatus());
            item.put("lastError", tr.lastError());
            item.put("connectorDependency", dep);

            String featureLabel = ("cron".equals(tr.kind()) ? "定时任务「" : "自动化触发器「") + tr.name() + "」"
                    + (tr.cronExpr() != null && !tr.cronExpr().isBlank() ? " (" + tr.cronExpr() + ")" : "");
            if (!tr.enabled()) {
                item.put("status", "disabled");
            } else if (!cid.isEmpty()) {
                boolean okConn = cm != null && cm.enabled()
                        && (cm.isShared() || sameWs || (toWs != null && toWs.equals(cm.workspaceId())));
                if (!okConn) {
                    String reason = cm == null
                            ? "触发器引用的连接器（" + cid + "）不存在"
                            : (!cm.enabled()
                                    ? "触发器引用的连接器「" + cm.name() + "」已停用"
                                    : "触发器依赖原空间私有连接器「" + cm.name() + "」，单应用转移后原连接器仍留在原空间，定时推送将失败");
                    item.put("status", "needs_reauth");
                    item.put("affectedFeatures", List.of(featureLabel));
                    item.put("reason", reason);
                    item.put("recoveryPath", triggerRecoveryPath);
                    taskNeedsReauthCount++;
                    addRecoveryAction(recoveryActions, "scheduledTasks",
                            "重新绑定或停用触发器「" + tr.name() + "」",
                            List.of(featureLabel), reason, triggerRecoveryPath);
                } else {
                    item.put("status", "ready_preserved");
                }
            } else if ("feishu_card".equals(tr.actionType()) && !sameWs && !targetHasDefaultFeishuBot) {
                String reason = "触发器未指定固定连接器，且接收方空间与平台均无可用飞书机器人，执行推送将失败";
                item.put("status", "needs_reauth");
                item.put("affectedFeatures", List.of(featureLabel));
                item.put("reason", reason);
                item.put("recoveryPath", triggerRecoveryPath);
                taskNeedsReauthCount++;
                addRecoveryAction(recoveryActions, "scheduledTasks",
                        "为触发器「" + tr.name() + "」配置飞书机器人",
                        List.of(featureLabel), reason, triggerRecoveryPath);
            } else {
                item.put("status", "ready_preserved");
            }
            taskItems.add(item);
        }

        Map<String, Object> tasksCat = new LinkedHashMap<>();
        tasksCat.put("key", "scheduledTasks");
        tasksCat.put("label", "定时任务与自动化触发器");
        tasksCat.put("total", taskItems.size());
        tasksCat.put("enabledCount", triggers.stream().filter(TriggerRow::enabled).count());
        tasksCat.put("needsReauthCount", taskNeedsReauthCount);
        tasksCat.put("items", taskItems);
        tasksCat.put("status", taskItems.isEmpty() ? "none"
                : (taskNeedsReauthCount > 0 ? "needs_reauth"
                        : (triggers.stream().anyMatch(TriggerRow::enabled) ? "ready_preserved" : "disabled")));
        tasksCat.put("summary", taskItems.isEmpty()
                ? "未配置定时任务或自动化触发器"
                : (taskNeedsReauthCount > 0
                        ? ("共 " + taskItems.size() + " 个触发器，其中 " + taskNeedsReauthCount + " 个启用中的触发器依赖原空间私有连接器，需改绑或停用")
                        : ("共 " + taskItems.size() + " 个触发器，交接后保持正常")));
        categories.put("scheduledTasks", tasksCat);

        Map<String, Object> targetOwnerView = null;
        if (target != null) {
            targetOwnerView = new LinkedHashMap<>();
            targetOwnerView.put("ref", target.ref());
            targetOwnerView.put("workspaceId", target.workspaceId());
            targetOwnerView.put("label", target.label());
            targetOwnerView.put("loginName", target.loginName());
            targetOwnerView.put("realName", target.realName());
            targetOwnerView.put("willProvisionWorkspace", target.willProvisionWorkspace());
            targetOwnerView.put("sameWorkspace", target.sameWorkspace());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("appId", appId);
        out.put("appName", app.name());
        out.put("slug", app.slug());
        out.put("projectKind", app.projectKind());
        out.put("includeDataSources", includeDs);
        out.put("owner", owner);
        out.put("backupContacts", backupContacts);
        out.put("targetOwner", targetOwnerView);
        out.put("publishedVersion", publishedVersion);
        out.put("currentVersion", currentVersion);
        out.put("hasUnpublishedDraft", hasUnpublishedDraft);
        out.put("pendingPublishRequest", pendingPublishRequest);
        out.put("activeTaskCount", activeTasks);
        out.put("canTransfer", activeTasks == 0 && !sameWs);
        out.put("categories", categories);
        out.put("requiresReauth", !recoveryActions.isEmpty());
        out.put("recoveryActions", recoveryActions);
        return out;
    }

    /**
     * 接收方接手后实时体检校验（仅允许当前归属工作空间调用）：
     * 1. ownership（编辑器归属与版本）
     * 2. liveSite（已发布站点 / 版本与访问快照）
     * 3. cloudData（真实 Cloud DB 逐表只读探查 + 可选原子回滚写探针）
     * 4. dataSources（绑定数据源在当前空间可用性 + 交接解绑项是否已补绑）
     * 5. feishuConnectors（AI 助手 / 触发器飞书连接器及工作区个人 OAuth 就绪度）
     * 6. scheduledTasks（app_trigger 定时与事件触发器连接器依赖校验）
     */
    public Map<String, Object> verifyHandover(String ws, String appId, String actor, boolean testWrite) {
        AppRow app = apps.findById(appId)
                .filter(a -> a.deletedAt() == null && ws.equals(a.workspaceId()))
                .orElseThrow(() -> ApiException.notFound("应用"));

        Map<String, Object> checks = new LinkedHashMap<>();
        List<Map<String, Object>> recoveryActions = new ArrayList<>();

        // 读取最近一次转入当前工作空间的 APP_TRANSFER 审计记录，追踪交接时被自动解绑/剥离但尚未恢复的项
        JsonNode lastTransferDetail = jdbc.sql("""
                select detail::text from admin_audit_log
                where action = 'APP_TRANSFER'
                  and target_type = 'app'
                  and target_id = ?
                  and detail->>'toWorkspaceId' = ?
                order by created_at desc
                limit 1
                """).params(appId, ws).query(String.class).optional()
                .map(raw -> {
                    try { return Json.read(raw); } catch (Exception e) { return null; }
                }).orElse(null);

        // 1. ownership
        int versionCount = jdbc.sql("select count(*) from version where app_id = ?").param(appId).query(Integer.class).single();
        Map<String, Object> currentVer = loadVersionBrief(app.currentVersionId());
        Map<String, Object> pubVer = loadVersionBrief(app.publishedVersionId());
        Map<String, Object> ownerDetail = workspaceOwnerDetail(ws);
        Map<String, Object> ownershipCheck = new LinkedHashMap<>();
        ownershipCheck.put("ok", true);
        ownershipCheck.put("status", "ok");
        ownershipCheck.put("workspaceId", ws);
        ownershipCheck.put("owner", ownerDetail);
        ownershipCheck.put("versionCount", versionCount);
        ownershipCheck.put("currentVersion", currentVer);
        ownershipCheck.put("summary", "已确认当前工作空间持有编辑与管理归属（共 " + versionCount + " 个版本）");
        ownershipCheck.put("verificationScope", "db_record");
        ownershipCheck.put("verificationScopeLabel", "归属记录核验");
        ownershipCheck.put("nextManualStep", null);
        checks.put("ownership", ownershipCheck);

        // 2. liveSite
        boolean published = app.publishedVersionId() != null && !app.publishedVersionId().isBlank();
        String siteUrl = published ? views.siteUrl(app.slug()) : null;
        var accessRow = jdbc.sql("""
                select coalesce(nullif(published_level, ''), level, 'public') as lvl,
                       coalesce(published_members, members, '[]'::jsonb)::text as members_json,
                       coalesce(published_admins, admins, '[]'::jsonb)::text as admins_json
                from app_site_access where app_id = ?
                """).param(appId).query((rs, i) -> Map.<String, Object>of(
                "level", rs.getString("lvl") == null ? "public" : rs.getString("lvl"),
                "members", parseStringListJson(rs.getString("members_json")),
                "admins", parseStringListJson(rs.getString("admins_json"))
        )).optional().orElse(Map.<String, Object>of("level", "public", "members", List.of(), "admins", List.of()));
        String accessLevel = String.valueOf(accessRow.get("level"));
        @SuppressWarnings("unchecked")
        List<String> siteMembers = (List<String>) accessRow.get("members");
        @SuppressWarnings("unchecked")
        List<String> siteAdmins = (List<String>) accessRow.get("admins");
        long activeDeployments = published
                ? jdbc.sql("select count(*) from deployment where app_id = ? and status = 'active'").param(appId).query(Long.class).single()
                : 0L;

        Map<String, Object> liveSiteCheck = new LinkedHashMap<>();
        liveSiteCheck.put("ok", true);
        liveSiteCheck.put("status", published ? "ok" : "not_published");
        liveSiteCheck.put("published", published);
        liveSiteCheck.put("siteUrl", siteUrl);
        liveSiteCheck.put("publishedVersion", pubVer);
        liveSiteCheck.put("accessLevel", accessLevel);
        liveSiteCheck.put("memberCount", siteMembers.size());
        liveSiteCheck.put("adminCount", siteAdmins.size());
        liveSiteCheck.put("activeDeployments", activeDeployments);
        liveSiteCheck.put("summary", published
                ? ("线上站点可访问快照正常（" + siteUrl + "，访问级别 " + accessLevel + "）")
                : "应用尚未发布线上站点");
        liveSiteCheck.put("verificationScope", "config_only");
        liveSiteCheck.put("verificationScopeLabel", "仅配置检查");
        liveSiteCheck.put("nextManualStep", published
                ? "请打开线上链接用普通成员账号登录并走通一条核心业务（当前仅核验数据库发布快照与访问配置，未发起外部 HTTP 探测）"
                : "应用尚未上线；如需对外提供服务，请先在工作台预览核验后点击右上角「发布」");
        checks.put("liveSite", liveSiteCheck);

        // 3. cloudData（真实逐表读检查 + 可选原子回滚写探针）
        Map<String, Object> cloudCheck = new LinkedHashMap<>();
        var cloudRow = jdbc.sql("select status, schema_name from app_cloud where app_id = ?")
                .param(appId)
                .query((rs, i) -> new String[]{rs.getString("status"), rs.getString("schema_name")})
                .optional().orElse(null);
        boolean cloudOn = cloudRow != null && "on".equals(cloudRow[0]);
        boolean cloudReadOk = true;
        boolean cloudWriteOk = true;
        if (!cloudOn) {
            cloudCheck.put("ok", true);
            cloudCheck.put("enabled", false);
            cloudCheck.put("status", "not_enabled");
            cloudCheck.put("tableCount", 0);
            cloudCheck.put("totalRows", 0L);
            cloudCheck.put("tables", List.of());
            cloudCheck.put("summary", "未启用云数据库");
            cloudCheck.put("verificationScope", "config_only");
            cloudCheck.put("verificationScopeLabel", "仅配置检查");
            cloudCheck.put("nextManualStep", "当前未启用平台云数据库；如为全栈托管应用，请前往「服务托管 → PostgreSQL 控制台」核验表数据");
        } else {
            String schema = cloudRow[1];
            List<String> tableNames = jdbc.sql("select name from app_cloud_table where app_id = ? order by name")
                    .param(appId).query(String.class).list();
            List<Map<String, Object>> tblStats = new ArrayList<>();
            long totalRows = 0L;
            for (String tn : tableNames) {
                Map<String, Object> tm = new LinkedHashMap<>();
                tm.put("name", tn);
                if (schema != null && schema.matches("^[a-zA-Z0-9_]+$") && tn.matches("^[a-z_][a-z0-9_]{0,62}$")) {
                    try {
                        Long cnt = jdbc.sql("select count(*) from \"" + schema + "\".\"" + tn + "\"")
                                .query(Long.class).single();
                        long c = cnt == null ? 0L : cnt;
                        totalRows += c;
                        tm.put("rowCount", c);
                        tm.put("readable", true);
                    } catch (Exception e) {
                        cloudReadOk = false;
                        tm.put("rowCount", null);
                        tm.put("readable", false);
                        tm.put("error", e.getMessage());
                    }
                } else {
                    cloudReadOk = false;
                    tm.put("readable", false);
                    tm.put("error", "表名或 Schema 非法");
                }
                tblStats.add(tm);
            }
            cloudCheck.put("enabled", true);
            cloudCheck.put("schema", schema);
            cloudCheck.put("tableCount", tableNames.size());
            cloudCheck.put("totalRows", totalRows);
            cloudCheck.put("tables", tblStats);
            cloudCheck.put("readVerified", cloudReadOk);
            if (testWrite) {
                Map<String, Object> wp = probeCloudWrite(schema, tableNames);
                cloudWriteOk = Boolean.TRUE.equals(wp.get("ok"));
                cloudCheck.put("writeProbe", wp);
                cloudCheck.put("writeVerified", cloudWriteOk);
            }
            boolean allCloudOk = cloudReadOk && (!testWrite || cloudWriteOk);
            cloudCheck.put("ok", allCloudOk);
            cloudCheck.put("status", allCloudOk ? "ok" : "error");
            cloudCheck.put("summary", allCloudOk
                    ? ("云数据库读取校验通过（" + tableNames.size() + " 张表，共 " + totalRows + " 条记录"
                            + (testWrite ? "；写入探针已通过并原子回滚" : "") + "）")
                    : "云数据库读写校验存在异常，请检查表结构或数据库权限");
            if (testWrite) {
                cloudCheck.put("verificationScope", "live_read_write_probe");
                cloudCheck.put("verificationScopeLabel", cloudWriteOk ? "已执行实时读写探针（已回滚）" : "实时读写探针异常");
                Object wpObj = cloudCheck.get("writeProbe");
                String wpMode = wpObj instanceof Map<?, ?> wm ? Objects.toString(wm.get("mode"), "") : "";
                if (!allCloudOk) {
                    cloudCheck.put("nextManualStep", "请检查云数据库表结构、字段约束或数据库角色权限后重新运行写入探针");
                } else if ("table_privilege_fallback".equals(wpMode) || "schema_privilege".equals(wpMode)) {
                    cloudCheck.put("nextManualStep", "表存在自定义约束或尚无业务表，已核验数据库写权限；建议在线上用测试数据实测一次新增与删除");
                } else {
                    cloudCheck.put("nextManualStep", null);
                }
            } else {
                cloudCheck.put("verificationScope", "live_read_probe");
                cloudCheck.put("verificationScopeLabel", "已执行实时只读查表");
                cloudCheck.put("nextManualStep", allCloudOk
                        ? "如需验证写入链路，可点击「运行体检 + 写入探针（自动回滚）」执行零污染写入测试"
                        : "部分云表读取失败，请检查物理表状态与 Schema 权限");
            }
        }
        checks.put("cloudData", cloudCheck);

        // 4. dataSources
        List<Map<String, Object>> dsItems = new ArrayList<>();
        Set<String> healthyBoundKeys = new LinkedHashSet<>();
        int dsBroken = 0;
        var boundRows = jdbc.sql("""
                select ads.source_id, ds.workspace_id, ds.key, ds.name, ds.auth_type, ds.provider, ds.deleted_at
                from app_data_source ads
                left join data_source ds on ds.id = ads.source_id
                where ads.app_id = ?
                order by ads.created_at asc
                """).param(appId).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("source_id"));
            m.put("workspaceId", rs.getString("workspace_id"));
            m.put("key", rs.getString("key"));
            m.put("name", rs.getString("name"));
            m.put("authType", rs.getString("auth_type"));
            m.put("provider", rs.getString("provider"));
            m.put("deleted", rs.getTimestamp("deleted_at") != null || rs.getString("key") == null);
            return m;
        }).list();

        for (Map<String, Object> r : boundRows) {
            String dsId = String.valueOf(r.get("id"));
            String dsWs = (String) r.get("workspaceId");
            String dsKey = r.get("key") == null ? dsId : String.valueOf(r.get("key"));
            String dsName = r.get("name") == null || String.valueOf(r.get("name")).isBlank() ? dsKey : String.valueOf(r.get("name"));
            String authType = r.get("authType") == null ? "none" : String.valueOf(r.get("authType"));
            boolean deleted = Boolean.TRUE.equals(r.get("deleted"));
            boolean shared = dsWs == null || dsWs.isBlank();
            boolean inWs = shared || ws.equals(dsWs);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", dsId);
            item.put("key", dsKey);
            item.put("name", dsName);
            item.put("scope", shared ? "shared" : "private");
            item.put("authType", authType);
            if (deleted) {
                item.put("status", "needs_reauth");
                String reason = "绑定的数据源「" + dsName + "」已被删除，请重新绑定";
                item.put("reason", reason);
                item.put("affectedFeatures", List.of("外部数据源查询（" + dsName + " / " + dsKey + "）"));
                item.put("recoveryPath", "/ecosystem?tab=sources");
                dsBroken++;
                addRecoveryAction(recoveryActions, "dataSources",
                        "重新绑定数据源「" + dsName + "」(" + dsKey + ")",
                        List.of("外部数据源查询（" + dsName + " / " + dsKey + "）"), reason, "/ecosystem?tab=sources");
            } else if (!inWs) {
                item.put("status", "needs_reauth");
                String reason = "绑定的私有数据源「" + dsName + "」不属于当前工作空间，运行时无权调用";
                item.put("reason", reason);
                item.put("affectedFeatures", List.of("外部数据源查询（" + dsName + " / " + dsKey + "）"));
                item.put("recoveryPath", "/ecosystem?tab=sources");
                dsBroken++;
                addRecoveryAction(recoveryActions, "dataSources",
                        "重新绑定数据源「" + dsName + "」(" + dsKey + ")",
                        List.of("外部数据源查询（" + dsName + " / " + dsKey + "）"), reason, "/ecosystem?tab=sources");
            } else if ("agw_user".equalsIgnoreCase(authType) && "public".equals(accessLevel)) {
                item.put("status", "needs_reauth");
                String reason = "数据源「" + dsName + "」按访问者工号（agw_user）鉴权，但当前站点为内网公开，需开启员工登录";
                item.put("reason", reason);
                item.put("affectedFeatures", List.of("外部数据源查询（" + dsName + " / " + dsKey + "）"));
                item.put("recoveryPath", "/ecosystem?tab=sources");
                dsBroken++;
                addRecoveryAction(recoveryActions, "dataSources",
                        "核对 agw_user 数据源「" + dsName + "」鉴权配置",
                        List.of("外部数据源查询（" + dsName + " / " + dsKey + "）"), reason, "/ecosystem?tab=sources");
            } else {
                item.put("status", "ok");
                if ("agw_user".equalsIgnoreCase(authType)) {
                    item.put("note", "按访问者本人 AGW 工号鉴权，请确保接手人具备调用权限");
                }
                healthyBoundKeys.add(dsKey.toLowerCase(Locale.ROOT));
            }
            dsItems.add(item);
        }

        // 检查最近一次交接中自动解绑的私有数据源是否已在当前工作空间重新绑定
        if (lastTransferDetail != null && lastTransferDetail.path("unboundPrivateDataSources").isArray()) {
            for (JsonNode n : lastTransferDetail.get("unboundPrivateDataSources")) {
                String uk = n.asText("").trim();
                if (uk.isEmpty() || healthyBoundKeys.contains(uk.toLowerCase(Locale.ROOT))) continue;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("key", uk);
                item.put("name", uk);
                item.put("scope", "private");
                item.put("unboundDuringTransfer", true);
                item.put("status", "needs_reauth");
                String reason = "交接时原空间私有数据源「" + uk + "」因安全隔离已自动解绑，尚未在本空间重新绑定";
                item.put("reason", reason);
                List<String> feats = List.of("外部数据源查询（" + uk + "）");
                item.put("affectedFeatures", feats);
                item.put("recoveryPath", "/ecosystem?tab=sources");
                dsItems.add(item);
                dsBroken++;
                addRecoveryAction(recoveryActions, "dataSources",
                        "重新绑定已解绑数据源「" + uk + "」", feats, reason, "/ecosystem?tab=sources");
            }
        }

        Map<String, Object> dsCheck = new LinkedHashMap<>();
        dsCheck.put("ok", dsBroken == 0);
        dsCheck.put("status", dsBroken > 0 ? "needs_reauth" : (dsItems.isEmpty() ? "none" : "ok"));
        dsCheck.put("total", dsItems.size());
        dsCheck.put("needsReauthCount", dsBroken);
        dsCheck.put("items", dsItems);
        dsCheck.put("summary", dsBroken > 0
                ? ("存在 " + dsBroken + " 个数据源不可用或待重新绑定")
                : (dsItems.isEmpty() ? "未绑定外部数据源" : ("全部 " + dsItems.size() + " 个绑定数据源均可在当前空间正常调用")));
        dsCheck.put("verificationScope", "config_only");
        dsCheck.put("verificationScopeLabel", "仅配置检查");
        dsCheck.put("nextManualStep", dsBroken > 0
                ? "请前往「生态中心 → 数据源」重新绑定缺失或跨空间的数据源，并点击「测试调用」确认外部接口连通"
                : (dsItems.isEmpty()
                        ? "当前未绑定外部数据源，无需额外核验"
                        : "请在「生态中心 → 数据源」逐一执行测试调用，确认外部接口凭据与网络连通（当前仅核验归属与鉴权配置）"));
        checks.put("dataSources", dsCheck);

        // 5. feishuConnectors
        AssistantRef assistant = loadAssistantRef(appId);
        List<TriggerRow> triggers = loadAppTriggers(appId);
        OAuthSnapshot wsOAuth = loadFeishuOAuth(ws);
        List<Map<String, Object>> connItems = new ArrayList<>();
        int connBroken = 0;

        if (assistant.exists() && assistant.enabled()) {
            String cid = assistant.feishuConnectorId() == null ? "" : assistant.feishuConnectorId().trim();
            if (!cid.isEmpty()) {
                ConnectorMeta cm = loadConnectorMeta(cid);
                Map<String, Object> ci = evaluateLiveConnector(cid, cm, ws, wsOAuth,
                        List.of("应用 AI 助手「" + assistant.name() + "」飞书消息推送"), "app_assistant");
                connItems.add(ci);
                if ("needs_reauth".equals(ci.get("status"))) {
                    connBroken++;
                    addRecoveryAction(recoveryActions, "feishuConnectors",
                            "重新绑定 AI 助手飞书连接器（" + ci.get("name") + "）",
                            stringListOf(ci.get("affectedFeatures")),
                            String.valueOf(ci.get("reason")), "/ecosystem?tab=connectors");
                }
            } else if (assistant.feishuPushEnabled() && lastTransferDetail != null
                    && lastTransferDetail.path("unlinkedConnectors").isArray()) {
                for (JsonNode uc : lastTransferDetail.get("unlinkedConnectors")) {
                    if (!"app_assistant".equals(uc.path("source").asText(""))) continue;
                    String oldId = uc.path("connectorId").asText("");
                    String oldName = uc.path("name").asText(oldId);
                    String oldKind = uc.path("kind").asText("feishu_bot");
                    String reason = "交接时已自动剥离原归属人私有飞书连接器「" + oldName + "」，AI 助手飞书推送待接手人重新绑定";
                    List<String> feats = List.of("应用 AI 助手「" + assistant.name() + "」飞书消息推送");
                    Map<String, Object> ci = new LinkedHashMap<>();
                    ci.put("connectorId", oldId);
                    ci.put("name", oldName);
                    ci.put("kind", oldKind);
                    ci.put("scope", "private");
                    ci.put("source", "app_assistant");
                    ci.put("unlinkedDuringTransfer", true);
                    ci.put("status", "needs_reauth");
                    ci.put("reason", reason);
                    ci.put("affectedFeatures", feats);
                    ci.put("recoveryPath", "/ecosystem?tab=connectors");
                    connItems.add(ci);
                    connBroken++;
                    addRecoveryAction(recoveryActions, "feishuConnectors",
                            "重新绑定 AI 助手飞书连接器「" + oldName + "」",
                            feats, reason, "/ecosystem?tab=connectors");
                }
            }
        }

        // 汇总启用中触发器引用的连接器
        Map<String, List<String>> trigConnFeatures = new LinkedHashMap<>();
        for (TriggerRow tr : triggers) {
            if (!tr.enabled()) continue;
            String cid = tr.connectorId();
            if (!cid.isEmpty()) {
                String fl = ("cron".equals(tr.kind()) ? "定时任务「" : "自动化触发器「") + tr.name() + "」";
                trigConnFeatures.computeIfAbsent(cid, k -> new ArrayList<>()).add(fl);
            }
        }
        Set<String> seenConnIds = new LinkedHashSet<>();
        for (Map<String, Object> ci : connItems) {
            if (ci.get("connectorId") != null) seenConnIds.add(String.valueOf(ci.get("connectorId")));
        }
        for (var e : trigConnFeatures.entrySet()) {
            String cid = e.getKey();
            if (seenConnIds.contains(cid)) continue;
            ConnectorMeta cm = loadConnectorMeta(cid);
            Map<String, Object> ci = evaluateLiveConnector(cid, cm, ws, wsOAuth, e.getValue(), "app_trigger");
            connItems.add(ci);
            if ("needs_reauth".equals(ci.get("status"))) {
                connBroken++;
                addRecoveryAction(recoveryActions, "feishuConnectors",
                        "重新授权并绑定飞书连接器「" + ci.get("name") + "」",
                        e.getValue(), String.valueOf(ci.get("reason")), "/ecosystem?tab=connectors");
            }
        }

        Map<String, Object> feishuCheck = new LinkedHashMap<>();
        feishuCheck.put("ok", connBroken == 0);
        feishuCheck.put("status", connBroken > 0 ? "needs_reauth" : (connItems.isEmpty() ? "none" : "ok"));
        feishuCheck.put("total", connItems.size());
        feishuCheck.put("needsReauthCount", connBroken);
        feishuCheck.put("oauth", oauthView(wsOAuth));
        feishuCheck.put("items", connItems);
        feishuCheck.put("summary", connBroken > 0
                ? ("存在 " + connBroken + " 个飞书连接器待重新授权或绑定")
                : (connItems.isEmpty() ? "无待处理的飞书连接器引用" : ("全部 " + connItems.size() + " 个飞书连接器均已就绪")));
        feishuCheck.put("verificationScope", "config_only");
        feishuCheck.put("verificationScopeLabel", "仅配置检查");
        feishuCheck.put("nextManualStep", connBroken > 0
                ? "请前往「生态中心 → 企业连接器」重新授权或绑定飞书连接器，并向飞书群发送测试消息确认有效"
                : (connItems.isEmpty()
                        ? "当前无飞书连接器引用，无需额外核验"
                        : "请在生态中心向飞书群发送一条测试消息确认机器人凭据有效（当前仅核验绑定关系与 OAuth 配置）"));
        checks.put("feishuConnectors", feishuCheck);

        // 6. scheduledTasks
        List<Map<String, Object>> taskItems = new ArrayList<>();
        int taskBroken = 0;
        String triggerRecoveryPath = "/apps/" + appId + "?tab=cloud";
        boolean wsHasDefaultBot = hasAccessibleFeishuBot(ws);
        for (TriggerRow tr : triggers) {
            String cid = tr.connectorId();
            ConnectorMeta cm = cid.isEmpty() ? null : loadConnectorMeta(cid);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", tr.id());
            item.put("name", tr.name());
            item.put("triggerType", tr.kind());
            item.put("kind", tr.kind());
            item.put("cronExpr", tr.cronExpr());
            item.put("actionType", tr.actionType());
            item.put("enabled", tr.enabled());
            item.put("lastRunAt", tr.lastRunAt());
            item.put("lastStatus", tr.lastStatus());
            item.put("connectorId", cid.isEmpty() ? null : cid);
            String fl = ("cron".equals(tr.kind()) ? "定时任务「" : "自动化触发器「") + tr.name() + "」"
                    + (tr.cronExpr() != null && !tr.cronExpr().isBlank() ? " (" + tr.cronExpr() + ")" : "");
            if (!tr.enabled()) {
                item.put("status", "disabled");
            } else if (!cid.isEmpty()) {
                boolean valid = cm != null && cm.enabled() && (cm.isShared() || ws.equals(cm.workspaceId()));
                if (!valid) {
                    String reason = cm == null
                            ? "触发器引用的连接器（" + cid + "）不存在"
                            : (!cm.enabled()
                                    ? "触发器引用的连接器「" + cm.name() + "」已停用"
                                    : "触发器仍指向其他工作空间的私有连接器「" + cm.name() + "」，需改绑本空间连接器或停用该触发器");
                    item.put("status", "needs_reauth");
                    item.put("reason", reason);
                    item.put("affectedFeatures", List.of(fl));
                    item.put("recoveryPath", triggerRecoveryPath);
                    taskBroken++;
                    addRecoveryAction(recoveryActions, "scheduledTasks",
                            "改绑或停用触发器「" + tr.name() + "」", List.of(fl), reason, triggerRecoveryPath);
                } else {
                    item.put("status", "ok");
                }
            } else if ("feishu_card".equals(tr.actionType()) && !wsHasDefaultBot) {
                String reason = "触发器未指定连接器，且当前空间与平台均无可用飞书机器人";
                item.put("status", "needs_reauth");
                item.put("reason", reason);
                item.put("affectedFeatures", List.of(fl));
                item.put("recoveryPath", triggerRecoveryPath);
                taskBroken++;
                addRecoveryAction(recoveryActions, "scheduledTasks",
                        "为触发器「" + tr.name() + "」绑定飞书机器人", List.of(fl), reason, triggerRecoveryPath);
            } else {
                item.put("status", "ok");
            }
            taskItems.add(item);
        }

        Map<String, Object> tasksCheck = new LinkedHashMap<>();
        tasksCheck.put("ok", taskBroken == 0);
        tasksCheck.put("status", taskBroken > 0 ? "needs_reauth"
                : (taskItems.isEmpty() ? "none"
                        : (triggers.stream().anyMatch(TriggerRow::enabled) ? "ok" : "disabled")));
        tasksCheck.put("total", taskItems.size());
        tasksCheck.put("enabledCount", triggers.stream().filter(TriggerRow::enabled).count());
        tasksCheck.put("needsReauthCount", taskBroken);
        tasksCheck.put("items", taskItems);
        long enabledTaskCount = triggers.stream().filter(TriggerRow::enabled).count();
        tasksCheck.put("summary", taskBroken > 0
                ? ("存在 " + taskBroken + " 个启用中的触发器指向无效或跨空间连接器")
                : (taskItems.isEmpty() ? "未配置定时任务或触发器" : "全部启用中的触发器依赖均已就绪"));
        tasksCheck.put("verificationScope", "config_only");
        tasksCheck.put("verificationScopeLabel", "仅配置检查");
        tasksCheck.put("nextManualStep", taskBroken > 0
                ? "请前往「云服务 → 自动化触发器」改绑本空间连接器或停用失效触发器"
                : (enabledTaskCount > 0
                        ? "请在「云服务 → 自动化触发器」手动试跑一次关键任务，确认定时/事件动作实际执行成功"
                        : "当前无启用中的定时任务或触发器，无需额外核验"));
        checks.put("scheduledTasks", tasksCheck);

        boolean needsReauth = !recoveryActions.isEmpty();
        boolean cloudOk = cloudReadOk && (!testWrite || cloudWriteOk);
        boolean readyForProduction = !needsReauth && cloudOk;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", cloudOk);
        out.put("appId", appId);
        out.put("appName", app.name());
        out.put("readyForProduction", readyForProduction);
        out.put("needsReauth", needsReauth);
        out.put("verifiedAt", Instant.now().toString());
        out.put("actor", actor == null || actor.isBlank() ? ws : actor);
        out.put("checks", checks);
        out.put("recoveryActions", recoveryActions);
        if (testWrite && cloudCheck.containsKey("writeProbe")) {
            out.put("writeProbe", cloudCheck.get("writeProbe"));
        }
        return out;
    }

    private Map<String, Object> probeCloudWrite(String schema, List<String> tableNames) {
        Map<String, Object> probe = new LinkedHashMap<>();
        probe.put("requested", true);
        if (schema == null || !schema.matches("^[a-zA-Z0-9_]+$")) {
            probe.put("ok", false);
            probe.put("mode", "invalid_schema");
            probe.put("error", "云数据库 Schema 名称无效");
            return probe;
        }
        String targetTable = tableNames.stream()
                .filter(n -> n != null && n.matches("^[a-z_][a-z0-9_]{0,62}$"))
                .findFirst().orElse(null);
        if (targetTable == null) {
            Boolean canCreate = jdbc.sql("select has_schema_privilege(current_user, ?, 'CREATE')")
                    .param(schema).query(Boolean.class).single();
            probe.put("ok", Boolean.TRUE.equals(canCreate));
            probe.put("mode", "schema_privilege");
            probe.put("rolledBack", true);
            probe.put("detail", Boolean.TRUE.equals(canCreate) ? "当前尚无数据表，已确认具备 Schema 建表权限" : "缺少 Schema 建表权限");
            return probe;
        }
        String qualified = "\"" + schema + "\".\"" + targetTable + "\"";
        probe.put("table", targetTable);
        try {
            Long probeId;
            if (txTemplate != null && txTemplate.getTransactionManager() != null) {
                org.springframework.transaction.support.TransactionTemplate isolatedTx =
                        new org.springframework.transaction.support.TransactionTemplate(txTemplate.getTransactionManager());
                isolatedTx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                probeId = isolatedTx.execute(status -> {
                    jdbc.sql("set local lock_timeout = '2000ms'").update();
                    Long id = jdbc.sql("insert into " + qualified
                            + " (created_by, created_by_name, updated_by) values ('__handover_probe__', '交接校验探针', '__handover_probe__') returning id")
                            .query(Long.class).single();
                    status.setRollbackOnly();
                    return id;
                });
                probe.put("mode", "rolled_back_insert");
                probe.put("detail", "已在表 " + targetTable + " 执行写入探针并原子回滚，未污染业务数据");
            } else {
                probeId = jdbc.sql("insert into " + qualified
                        + " (created_by, created_by_name, updated_by) values ('__handover_probe__', '交接校验探针', '__handover_probe__') returning id")
                        .query(Long.class).single();
                if (probeId != null) {
                    jdbc.sql("delete from " + qualified + " where id = ?").param(probeId).update();
                }
                probe.put("mode", "insert_and_delete");
                probe.put("detail", "已在表 " + targetTable + " 执行写入探针并立即清理，未污染业务数据");
            }
            probe.put("ok", probeId != null);
            probe.put("rolledBack", true);
            return probe;
        } catch (Exception e) {
            try {
                Boolean canWrite = jdbc.sql("select has_table_privilege(current_user, ?, 'INSERT, UPDATE, DELETE')")
                        .param(qualified).query(Boolean.class).single();
                if (Boolean.TRUE.equals(canWrite)) {
                    probe.put("ok", true);
                    probe.put("mode", "table_privilege_fallback");
                    probe.put("rolledBack", true);
                    probe.put("detail", "表 " + targetTable + " 存在自定义约束，已通过数据库写权限校验（INSERT/UPDATE/DELETE）");
                    return probe;
                }
            } catch (Exception ignored) { }
            probe.put("ok", false);
            probe.put("mode", "rolled_back_insert");
            probe.put("rolledBack", true);
            probe.put("error", e.getMessage());
            return probe;
        }
    }

    private Map<String, Object> evaluateLiveConnector(String cid, ConnectorMeta cm, String ws, OAuthSnapshot wsOAuth,
                                                      List<String> features, String source) {
        Map<String, Object> ci = new LinkedHashMap<>();
        ci.put("connectorId", cid);
        ci.put("source", source);
        ci.put("affectedFeatures", features);
        if (cm == null) {
            ci.put("name", cid);
            ci.put("kind", "unknown");
            ci.put("scope", "missing");
            ci.put("status", "needs_reauth");
            ci.put("reason", "引用的飞书连接器不存在或已被删除");
            ci.put("recoveryPath", "/ecosystem?tab=connectors");
            return ci;
        }
        ci.put("name", cm.name());
        ci.put("kind", cm.kind());
        ci.put("scope", cm.isShared() ? "shared" : "private");
        ci.put("workspaceId", cm.workspaceId());
        ci.put("enabled", cm.enabled());
        if (!cm.enabled()) {
            ci.put("status", "needs_reauth");
            ci.put("reason", "飞书连接器「" + cm.name() + "」已停用");
            ci.put("recoveryPath", "/ecosystem?tab=connectors");
        } else if (!cm.isShared() && !ws.equals(cm.workspaceId())) {
            ci.put("status", "needs_reauth");
            ci.put("reason", "飞书连接器「" + cm.name() + "」属于其他工作空间的私有凭证，当前空间无权调用");
            ci.put("recoveryPath", "/ecosystem?tab=connectors");
        } else if (cm.requiresUserOAuth() && !wsOAuth.connected()) {
            ci.put("status", "needs_reauth");
            ci.put("reason", "飞书连接器「" + cm.name() + "」需要个人 OAuth 授权，当前工作空间尚未完成授权");
            ci.put("recoveryPath", "/ecosystem?tab=connectors");
        } else {
            ci.put("status", "ok");
        }
        return ci;
    }

    private Map<String, Object> inspectCloudDataCategory(String appId) {
        var cloudRow = jdbc.sql("select status, schema_name from app_cloud where app_id = ?")
                .param(appId)
                .query((rs, i) -> new String[]{rs.getString("status"), rs.getString("schema_name")})
                .optional().orElse(null);
        boolean enabled = cloudRow != null && "on".equals(cloudRow[0]);
        String schema = cloudRow == null ? null : cloudRow[1];
        int tableCount = 0;
        long totalRows = 0L;
        List<Map<String, Object>> tableSummaries = new ArrayList<>();
        if (enabled && schema != null && schema.matches("^[a-zA-Z0-9_]+$")) {
            List<String> names = jdbc.sql("select name from app_cloud_table where app_id = ? order by name")
                    .param(appId).query(String.class).list();
            tableCount = names.size();
            for (String tn : names) {
                long cnt = 0L;
                if (tn.matches("^[a-z_][a-z0-9_]{0,62}$")) {
                    try {
                        Long c = jdbc.sql("select count(*) from \"" + schema + "\".\"" + tn + "\"")
                                .query(Long.class).single();
                        cnt = c == null ? 0L : c;
                    } catch (Exception ignored) { }
                }
                totalRows += cnt;
                tableSummaries.add(Map.<String, Object>of("name", tn, "rowCount", cnt));
            }
        }
        Map<String, Object> cloudCat = new LinkedHashMap<>();
        cloudCat.put("key", "cloudData");
        cloudCat.put("label", "云数据库与业务数据");
        cloudCat.put("enabled", enabled);
        cloudCat.put("schema", schema);
        cloudCat.put("tableCount", tableCount);
        cloudCat.put("totalRows", totalRows);
        cloudCat.put("tables", tableSummaries);
        cloudCat.put("status", enabled ? "ready_preserved" : "not_enabled");
        cloudCat.put("summary", enabled
                ? ("已启用（" + tableCount + " 张表，共 " + totalRows + " 条业务记录），独立 Schema 数据原样保留")
                : "未启用云数据库");
        return cloudCat;
    }

    private Map<String, Object> workspaceOwnerDetail(String wsId) {
        return jdbc.sql("""
                select w.id, u.login_name, u.real_name
                from workspace w
                left join app_user u on u.id = w.owner_user_id
                where w.id = ?
                """).param(wsId).query((rs, i) -> {
            String login = rs.getString("login_name");
            String real = rs.getString("real_name");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("workspaceId", rs.getString("id"));
            m.put("loginName", login);
            m.put("realName", real);
            m.put("label", formatOwnerLabel(real, login, wsId));
            return m;
        }).optional().orElseGet(() -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("workspaceId", wsId);
            m.put("loginName", null);
            m.put("realName", null);
            m.put("label", wsId);
            return m;
        });
    }

    private Map<String, Object> loadVersionBrief(String versionId) {
        if (versionId == null || versionId.isBlank()) return null;
        return jdbc.sql("select id, number, title, created_at from version where id = ?")
                .param(versionId).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("number", rs.getInt("number"));
            m.put("title", rs.getString("title"));
            m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
            return m;
        }).optional().orElse(null);
    }

    private AssistantRef loadAssistantRef(String appId) {
        return jdbc.sql("""
                select enabled, name, feishu_connector_id, preset_id, capabilities::text as caps
                from app_assistant where app_id = ?
                """).param(appId).query((rs, i) -> {
            String name = rs.getString("name");
            String capsRaw = rs.getString("caps");
            boolean feishuPush = true;
            if (capsRaw != null && !capsRaw.isBlank()) {
                try {
                    JsonNode cn = Json.read(capsRaw);
                    if (cn != null && cn.has("feishuPush")) feishuPush = cn.path("feishuPush").asBoolean(true);
                } catch (Exception ignored) { }
            }
            return new AssistantRef(true, rs.getBoolean("enabled"),
                    (name == null || name.isBlank()) ? "Pallas 应用助手" : name,
                    rs.getString("feishu_connector_id"),
                    rs.getString("preset_id"),
                    feishuPush);
        }).optional().orElse(new AssistantRef(false, false, "Pallas 应用助手", null, null, false));
    }

    private List<TriggerRow> loadAppTriggers(String appId) {
        return jdbc.sql("""
                select id, name, kind, cron_expr, table_name, enabled, action_type,
                       action_config::text as action_config, last_run_at, last_status, last_error
                from app_trigger
                where app_id = ?
                order by created_at asc
                """).param(appId).query((rs, i) -> {
            String cfgRaw = rs.getString("action_config");
            JsonNode cfg = null;
            if (cfgRaw != null && !cfgRaw.isBlank()) {
                try { cfg = Json.read(cfgRaw); } catch (Exception ignored) { }
            }
            return new TriggerRow(
                    rs.getString("id"),
                    rs.getString("name"),
                    rs.getString("kind"),
                    rs.getString("cron_expr"),
                    rs.getString("table_name"),
                    rs.getBoolean("enabled"),
                    rs.getString("action_type"),
                    cfg,
                    Db.iso(Db.ts(rs, "last_run_at")),
                    rs.getString("last_status"),
                    rs.getString("last_error")
            );
        }).list();
    }

    private ConnectorMeta loadConnectorMeta(String connectorId) {
        return jdbc.sql("""
                select id, workspace_id, name, kind, mode, enabled, config_json::text as cfg
                from enterprise_connector
                where id = ?
                """).param(connectorId).query((rs, i) -> {
            String cfgRaw = rs.getString("cfg");
            String authMode = "";
            boolean fallback = false;
            if (cfgRaw != null && !cfgRaw.isBlank()) {
                try {
                    JsonNode cn = Json.read(cfgRaw);
                    if (cn != null) {
                        authMode = cn.path("authMode").asText("");
                        fallback = cn.path("fallbackToUserOAuth").asBoolean(false);
                    }
                } catch (Exception ignored) { }
            }
            return new ConnectorMeta(
                    rs.getString("id"),
                    rs.getString("workspace_id"),
                    rs.getString("name"),
                    rs.getString("kind"),
                    rs.getString("mode"),
                    rs.getBoolean("enabled"),
                    authMode,
                    fallback
            );
        }).optional().orElse(null);
    }

    private OAuthSnapshot loadFeishuOAuth(String wsId) {
        if (wsId == null || wsId.isBlank()) return new OAuthSnapshot(false, "none", null, null);
        return jdbc.sql("""
                select status, brand, app_id, tokens_enc, feishu_name, refresh_expires_at
                from workspace_feishu_oauth
                where workspace_id = ?
                """).param(wsId).query((rs, i) -> {
            String st = rs.getString("status");
            String aid = rs.getString("app_id");
            String tok = rs.getString("tokens_enc");
            Instant refExp = Db.ts(rs, "refresh_expires_at");
            boolean notExpired = refExp == null || refExp.isAfter(Instant.now());
            boolean connected = "active".equals(st) && aid != null && !aid.isBlank()
                    && tok != null && !tok.isBlank() && notExpired;
            String effectiveStatus = connected ? "active" : (st == null || st.isBlank() ? "none" : st);
            return new OAuthSnapshot(connected, effectiveStatus, rs.getString("brand"), rs.getString("feishu_name"));
        }).optional().orElse(new OAuthSnapshot(false, "none", null, null));
    }

    private boolean hasAccessibleFeishuBot(String wsId) {
        if (wsId == null || wsId.isBlank()) {
            return Boolean.TRUE.equals(jdbc.sql("""
                    select exists(
                        select 1 from enterprise_connector
                        where workspace_id is null and enabled = true and kind in ('feishu_bot', 'feishu_app')
                    )
                    """).query(Boolean.class).single());
        }
        return Boolean.TRUE.equals(jdbc.sql("""
                select exists(
                    select 1 from enterprise_connector
                    where (workspace_id is null or workspace_id = ?)
                      and enabled = true
                      and kind in ('feishu_bot', 'feishu_app')
                )
                """).param(wsId).query(Boolean.class).single());
    }

    private static Map<String, Object> oauthView(OAuthSnapshot snap) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("connected", snap.connected());
        m.put("status", snap.status());
        if (snap.brand() != null) m.put("brand", snap.brand());
        if (snap.feishuName() != null) m.put("feishuName", snap.feishuName());
        return m;
    }

    private static boolean isPersonalDataSourceAuth(String authType) {
        if (authType == null) return false;
        String t = authType.trim().toLowerCase(Locale.ROOT);
        return "agw_user".equals(t) || "oauth".equals(t) || "user_oauth".equals(t) || "feishu_oauth".equals(t);
    }

    private static List<String> parseStringListJson(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            List<String> parsed = Json.read(raw, new TypeReference<List<String>>() {});
            return parsed == null ? List.of() : parsed;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<String> collectBackupContacts(List<String> draftAdmins, List<String> effAdmins, String contactsRaw) {
        LinkedHashMap<String, String> seen = new LinkedHashMap<>();
        for (List<String> list : List.of(draftAdmins, effAdmins)) {
            if (list == null) continue;
            for (String a : list) {
                if (a != null && !a.isBlank()) {
                    String t = a.trim();
                    seen.putIfAbsent(t.toLowerCase(Locale.ROOT), t);
                }
            }
        }
        if (contactsRaw != null && !contactsRaw.isBlank()) {
            for (String part : contactsRaw.split("[,，;；、\\r\\n]+")) {
                String t = part.trim();
                if (!t.isEmpty()) seen.putIfAbsent(t.toLowerCase(Locale.ROOT), t);
            }
        }
        return new ArrayList<>(seen.values());
    }

    private static void addRecoveryAction(List<Map<String, Object>> actions, String category, String label,
                                          List<String> affectedFeatures, String reason, String recoveryPath) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("category", category);
        a.put("label", label);
        a.put("affectedFeatures", affectedFeatures == null ? List.of() : new ArrayList<>(affectedFeatures));
        a.put("reason", reason);
        a.put("recoveryPath", recoveryPath);
        actions.add(a);
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringListOf(Object raw) {
        if (raw instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object o : list) if (o != null) out.add(String.valueOf(o));
            return out;
        }
        return List.of();
    }

    private static String formatOwnerLabel(String real, String login, String fallback) {
        boolean hasReal = real != null && !real.isBlank();
        boolean hasLogin = login != null && !login.isBlank();
        if (hasReal && hasLogin && !real.trim().equalsIgnoreCase(login.trim())) {
            return real.trim() + " (" + login.trim() + ")";
        }
        if (hasReal) return real.trim();
        if (hasLogin) return login.trim();
        return fallback;
    }

    private void recordHandoverSystemMessage(String appId, String appName, String fromOwner, String toOwner,
                                             String actor, String note, Map<String, Object> handoverReport) {
        StringBuilder sb = new StringBuilder();
        sb.append("【应用交接通知】应用「").append(appName).append("」已由 ")
                .append(actor == null || actor.isBlank() ? "管理员" : actor)
                .append(" 从 ").append(fromOwner).append(" 划转至 ").append(toOwner).append("。");
        if (note != null && !note.isBlank()) {
            sb.append("\n交接备注：").append(note);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> cats = (Map<String, Object>) handoverReport.get("categories");
        if (cats != null) {
            sb.append("\n\n已完成交接：");
            for (String k : List.of("code", "liveSite", "cloudData")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> c = (Map<String, Object>) cats.get(k);
                if (c != null) {
                    sb.append("\n- ").append(c.get("label")).append("：").append(c.get("summary"));
                }
            }
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> actions = (List<Map<String, Object>>) handoverReport.get("recoveryActions");
        if (actions != null && !actions.isEmpty()) {
            sb.append("\n\n需接手人重新授权 / 处理项（").append(actions.size()).append(" 项）：");
            for (Map<String, Object> act : actions) {
                sb.append("\n- ").append(act.get("label"));
                List<String> feats = stringListOf(act.get("affectedFeatures"));
                if (!feats.isEmpty()) sb.append("（影响：").append(String.join("、", feats)).append("）");
                sb.append("：").append(act.get("reason")).append(" → 恢复入口：").append(act.get("recoveryPath"));
            }
        } else {
            sb.append("\n\n全部 6 类依赖已就绪，无需额外重新授权。");
        }
        sb.append("\n\n接手后可执行交接校验（POST /api/apps/").append(appId).append("/handover-verify）确认生产就绪状态。");
        jdbc.sql("insert into message (id, app_id, role, content, status) values (?, ?, 'system', ?, 'ok')")
                .params(Ids.newId("msg"), appId, sb.toString()).update();
    }

    /** 单应用归属转移：将指定应用及其版本历史、线上站点、云表、任务、素材与关联会话无损划转给目标工作空间（支持传 workspaceId、userId 或 SSO 登录工号） */
    @Transactional
    public Map<String, Object> transferApp(String appId, JsonNode body, String actor) {
        AppRow app = apps.findById(appId).orElseThrow(() -> ApiException.notFound("应用"));
        String rawTarget = body.path("targetWorkspaceId").asText("").trim();
        if (rawTarget.isEmpty()) {
            throw ApiException.validation("请选择目标接收工作空间或接手人工号");
        }
        String targetWs = resolveOrProvisionWorkspace(rawTarget);
        String fromWs = app.workspaceId();
        if (fromWs.equals(targetWs)) {
            throw ApiException.conflict("SAME_WORKSPACE", "目标工作空间与当前归属空间相同，无需转移");
        }

        boolean includeConv = !body.has("includeConversation") || body.path("includeConversation").asBoolean(true);
        boolean includeDs = !body.has("includeDataSources") || body.path("includeDataSources").asBoolean(true);
        String note = clip(body.path("note").asText("").trim(), 200);

        // 转移前采集 6 大类就绪度快照与原空间私有飞书连接器引用
        Map<String, Object> targetInfo = workspaceOwnerDetail(targetWs);
        ResolvedTarget resolvedTarget = new ResolvedTarget(
                rawTarget, targetWs, String.valueOf(targetInfo.get("label")),
                (String) targetInfo.get("loginName"), (String) targetInfo.get("realName"), false, false);
        Map<String, Object> prePreview = buildHandoverPreview(app, resolvedTarget, includeDs);
        AssistantRef preAssistant = loadAssistantRef(appId);
        List<Map<String, Object>> unlinkedConnectors = new ArrayList<>();
        if (preAssistant.exists() && preAssistant.feishuConnectorId() != null && !preAssistant.feishuConnectorId().isBlank()) {
            ConnectorMeta cm = loadConnectorMeta(preAssistant.feishuConnectorId().trim());
            if (cm != null && fromWs.equals(cm.workspaceId())) {
                Map<String, Object> uc = new LinkedHashMap<>();
                uc.put("connectorId", cm.id());
                uc.put("name", cm.name());
                uc.put("kind", cm.kind());
                uc.put("scope", "private");
                uc.put("source", "app_assistant");
                uc.put("affectedFeatures", List.of("应用 AI 助手「" + preAssistant.name() + "」飞书消息推送"));
                uc.put("reason", "原归属人私有飞书连接器已按安全边界自动剥离，需接手人重新绑定");
                uc.put("recoveryPath", "/ecosystem?tab=connectors");
                unlinkedConnectors.add(uc);
            }
        }

        List<String> unboundSources = transferSingleAppResources(appId, fromWs, targetWs, includeConv, includeDs);

        // 转移后评估受影响的启用中触发器与 6 大类最终状态
        List<TriggerRow> postTriggers = loadAppTriggers(appId);
        boolean targetHasDefaultBot = hasAccessibleFeishuBot(targetWs);
        String triggerRecoveryPath = "/apps/" + appId + "?tab=cloud";
        List<Map<String, Object>> affectedTriggers = new ArrayList<>();
        for (TriggerRow tr : postTriggers) {
            if (!tr.enabled()) continue;
            String cid = tr.connectorId();
            String fl = ("cron".equals(tr.kind()) ? "定时任务「" : "自动化触发器「") + tr.name() + "」"
                    + (tr.cronExpr() != null && !tr.cronExpr().isBlank() ? " (" + tr.cronExpr() + ")" : "");
            if (!cid.isEmpty()) {
                ConnectorMeta cm = loadConnectorMeta(cid);
                boolean valid = cm != null && cm.enabled() && (cm.isShared() || targetWs.equals(cm.workspaceId()));
                if (!valid) {
                    Map<String, Object> at = new LinkedHashMap<>();
                    at.put("id", tr.id());
                    at.put("name", tr.name());
                    at.put("triggerType", tr.kind());
                    at.put("cronExpr", tr.cronExpr());
                    at.put("connectorId", cid);
                    at.put("status", "needs_reauth");
                    at.put("affectedFeatures", List.of(fl));
                    at.put("reason", cm == null
                            ? "引用的连接器不存在"
                            : (!cm.enabled() ? "引用的连接器「" + cm.name() + "」已停用"
                                    : "仍指向原空间私有连接器「" + cm.name() + "」，需改绑本空间连接器或停用"));
                    at.put("recoveryPath", triggerRecoveryPath);
                    affectedTriggers.add(at);
                }
            } else if ("feishu_card".equals(tr.actionType()) && !targetHasDefaultBot) {
                Map<String, Object> at = new LinkedHashMap<>();
                at.put("id", tr.id());
                at.put("name", tr.name());
                at.put("triggerType", tr.kind());
                at.put("cronExpr", tr.cronExpr());
                at.put("connectorId", null);
                at.put("status", "needs_reauth");
                at.put("affectedFeatures", List.of(fl));
                at.put("reason", "未指定固定连接器，且目标空间与平台均无可用飞书机器人");
                at.put("recoveryPath", triggerRecoveryPath);
                affectedTriggers.add(at);
            }
        }

        String fromOwner = workspaceOwnerLabel(fromWs);
        String toOwner = workspaceOwnerLabel(targetWs);

        @SuppressWarnings("unchecked")
        Map<String, Object> preCats = (Map<String, Object>) prePreview.get("categories");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recoveryActions = (List<Map<String, Object>>) prePreview.get("recoveryActions");
        boolean requiresReauth = !recoveryActions.isEmpty() || !unboundSources.isEmpty()
                || !unlinkedConnectors.isEmpty() || !affectedTriggers.isEmpty();

        Map<String, Object> postCats = new LinkedHashMap<>();
        for (String key : List.of("code", "liveSite", "cloudData", "dataSources", "feishuConnectors", "scheduledTasks")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> pre = (Map<String, Object>) preCats.get(key);
            Map<String, Object> pc = new LinkedHashMap<>(pre);
            String preStatus = String.valueOf(pre.get("status"));
            pc.put("preStatus", preStatus);
            String postStatus = switch (key) {
                case "code" -> "transferred";
                case "liveSite" -> "ready_preserved".equals(preStatus) ? "preserved" : preStatus;
                case "cloudData" -> "ready_preserved".equals(preStatus) ? "preserved" : preStatus;
                case "dataSources" -> !unboundSources.isEmpty() || "needs_reauth".equals(preStatus)
                        ? "needs_reauth"
                        : ("none".equals(preStatus) ? "none" : "transferred");
                case "feishuConnectors" -> !unlinkedConnectors.isEmpty() || "needs_reauth".equals(preStatus)
                        ? "needs_reauth"
                        : ("none".equals(preStatus) ? "none" : "preserved");
                case "scheduledTasks" -> !affectedTriggers.isEmpty() || "needs_reauth".equals(preStatus)
                        ? "needs_reauth"
                        : ("none".equals(preStatus) || "disabled".equals(preStatus) ? preStatus : "preserved");
                default -> preStatus;
            };
            pc.put("postStatus", postStatus);
            pc.put("status", postStatus);
            postCats.put(key, pc);
        }

        Map<String, Object> handoverReport = new LinkedHashMap<>();
        handoverReport.put("appId", appId);
        handoverReport.put("appName", app.name());
        handoverReport.put("slug", app.slug());
        handoverReport.put("fromWorkspaceId", fromWs);
        handoverReport.put("toWorkspaceId", targetWs);
        handoverReport.put("fromOwner", fromOwner);
        handoverReport.put("toOwner", toOwner);
        handoverReport.put("actor", actor);
        handoverReport.put("transferredAt", Instant.now().toString());
        if (!note.isEmpty()) handoverReport.put("note", note);
        handoverReport.put("backupContacts", prePreview.get("backupContacts"));
        handoverReport.put("publishedVersion", prePreview.get("publishedVersion"));
        handoverReport.put("currentVersion", prePreview.get("currentVersion"));
        handoverReport.put("hasUnpublishedDraft", prePreview.get("hasUnpublishedDraft"));
        handoverReport.put("preCategories", preCats);
        handoverReport.put("postCategories", postCats);
        handoverReport.put("categories", postCats);
        handoverReport.put("requiresReauth", requiresReauth);
        handoverReport.put("recoveryActions", recoveryActions);
        handoverReport.put("unboundDataSources", unboundSources);
        handoverReport.put("unlinkedConnectors", unlinkedConnectors);
        handoverReport.put("affectedTriggers", affectedTriggers);

        recordHandoverSystemMessage(appId, app.name(), fromOwner, toOwner, actor, note, handoverReport);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("name", app.name());
        detail.put("slug", app.slug());
        detail.put("fromWorkspaceId", fromWs);
        detail.put("toWorkspaceId", targetWs);
        detail.put("fromOwner", fromOwner);
        detail.put("toOwner", toOwner);
        detail.put("includeConversation", includeConv);
        detail.put("includeDataSources", includeDs);
        detail.put("requiresReauth", requiresReauth);
        if (!unboundSources.isEmpty()) detail.put("unboundPrivateDataSources", unboundSources);
        if (!unlinkedConnectors.isEmpty()) detail.put("unlinkedConnectors", unlinkedConnectors);
        if (!affectedTriggers.isEmpty()) detail.put("affectedTriggerIds", affectedTriggers.stream().map(t -> t.get("id")).toList());
        if (!note.isEmpty()) detail.put("note", note);
        audit(actor, "APP_TRANSFER", "app", appId, detail);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", appId);
        out.put("name", app.name());
        out.put("fromWorkspaceId", fromWs);
        out.put("toWorkspaceId", targetWs);
        out.put("fromOwner", fromOwner);
        out.put("toOwner", toOwner);
        out.put("transferred", true);
        out.put("requiresReauth", requiresReauth);
        out.put("recoveryActions", recoveryActions);
        out.put("unlinkedConnectors", unlinkedConnectors);
        out.put("affectedTriggers", affectedTriggers);
        out.put("handoverReport", handoverReport);
        if (!unboundSources.isEmpty()) out.put("unboundDataSources", unboundSources);
        return out;
    }

    /** 人员离职 / 空间资产批量交接：支持整空间全量交接或勾选指定应用批量交接（支持传 workspaceId、userId 或 SSO 工号） */
    @Transactional
    public Map<String, Object> handoverWorkspace(JsonNode body, String actor) {
        String rawFrom = body.path("fromWorkspaceId").asText("").trim();
        String rawTo = body.path("toWorkspaceId").asText("").trim();
        if (rawFrom.isEmpty() || rawTo.isEmpty()) {
            throw ApiException.validation("请同时选择交出空间与接收空间");
        }
        String fromWs = resolveOrProvisionWorkspace(rawFrom);
        String toWs = resolveOrProvisionWorkspace(rawTo);
        if (fromWs.equals(toWs)) {
            throw ApiException.conflict("SAME_WORKSPACE", "交出空间与接收空间不能相同");
        }

        boolean includeTrash = body.path("includeTrash").asBoolean(false);
        boolean includeConversations = !body.has("includeConversations") || body.path("includeConversations").asBoolean(true);
        boolean includeDataSources = !body.has("includeDataSources") || body.path("includeDataSources").asBoolean(true);
        String note = clip(body.path("note").asText("").trim(), 200);

        Set<String> filterAppIds = new LinkedHashSet<>();
        if (body.has("appIds") && body.get("appIds").isArray()) {
            for (JsonNode n : body.get("appIds")) {
                String aid = n.asText("").trim();
                if (!aid.isEmpty()) filterAppIds.add(aid);
            }
        }

        List<Map<String, String>> sourceApps = jdbc.sql("""
                select id, name, deleted_at::text as deleted_at
                from app
                where workspace_id = ?
                order by updated_at desc
                """).param(fromWs).query((rs, i) -> Map.of(
                "id", rs.getString("id"),
                "name", rs.getString("name"),
                "deleted", rs.getString("deleted_at") != null ? "true" : "false"
        )).list();

        // 全空间离职交接时，先划转工作空间级助手预设与私有连接器，确保后续迁移应用时不误清同一空间内的预设/连接器引用
        if (filterAppIds.isEmpty()) {
            jdbc.sql("update workspace_assistant_preset set workspace_id = ? where workspace_id = ?").params(toWs, fromWs).update();
            jdbc.sql("update enterprise_connector set workspace_id = ? where workspace_id = ?").params(toWs, fromWs).update();
        }

        List<String> movedAppIds = new ArrayList<>();
        List<String> movedAppNames = new ArrayList<>();
        List<String> unboundSources = new ArrayList<>();
        for (Map<String, String> row : sourceApps) {
            String aid = row.get("id");
            boolean isDeleted = "true".equals(row.get("deleted"));
            if (!filterAppIds.isEmpty()) {
                if (!filterAppIds.contains(aid)) continue;
            } else if (isDeleted && !includeTrash) {
                continue;
            }
            unboundSources.addAll(transferSingleAppResources(aid, fromWs, toWs, includeConversations, includeDataSources));
            movedAppIds.add(aid);
            movedAppNames.add(row.get("name"));
        }

        int movedStandaloneConvs = 0;
        if (includeConversations && filterAppIds.isEmpty()) {
            movedStandaloneConvs = jdbc.sql("update conversation set workspace_id = ? where workspace_id = ?")
                    .params(toWs, fromWs).update();
            jdbc.sql("update help_conversation set workspace_id = ? where workspace_id = ?")
                    .params(toWs, fromWs).update();
        }

        int movedDataSources = 0;
        if (includeDataSources && filterAppIds.isEmpty()) {
            movedDataSources = jdbc.sql("""
                    update data_source ds
                    set workspace_id = ?
                    where ds.workspace_id = ?
                      and ds.deleted_at is null
                      and not exists (
                          select 1 from data_source target_ds
                          where target_ds.workspace_id = ?
                            and target_ds.key = ds.key
                            and target_ds.deleted_at is null
                      )
                      and (
                          ds.external_id is null
                          or not exists (
                              select 1 from data_source target_ds
                              where target_ds.workspace_id = ?
                                and target_ds.provider = ds.provider
                                and target_ds.external_id = ds.external_id
                                and target_ds.deleted_at is null
                          )
                      )
                    """).params(toWs, fromWs, toWs, toWs).update();
        }

        // 全空间离职交接时，同步划转剩余独立素材、上传包、社区作品、技能安装记录与长期记忆
        if (filterAppIds.isEmpty()) {
            jdbc.sql("update asset set workspace_id = ? where workspace_id = ?").params(toWs, fromWs).update();
            jdbc.sql("update upload set workspace_id = ? where workspace_id = ?").params(toWs, fromWs).update();
            jdbc.sql("update template set workspace_id = ? where workspace_id = ?").params(toWs, fromWs).update();
            jdbc.sql("update skillhub_install set workspace_id = ? where workspace_id = ?").params(toWs, fromWs).update();
            jdbc.sql("update workspace_memory set workspace_id = ? where workspace_id = ?").params(toWs, fromWs).update();
        }

        String fromOwner = workspaceOwnerLabel(fromWs);
        String toOwner = workspaceOwnerLabel(toWs);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("fromWorkspaceId", fromWs);
        detail.put("toWorkspaceId", toWs);
        detail.put("fromOwner", fromOwner);
        detail.put("toOwner", toOwner);
        detail.put("transferredAppsCount", movedAppIds.size());
        detail.put("appNames", movedAppNames.size() > 20 ? movedAppNames.subList(0, 20) : movedAppNames);
        detail.put("movedConversations", movedStandaloneConvs);
        detail.put("movedDataSources", movedDataSources);
        detail.put("includeTrash", includeTrash);
        if (!unboundSources.isEmpty()) detail.put("unboundPrivateDataSources", unboundSources);
        if (!note.isEmpty()) detail.put("note", note);
        audit(actor, "WORKSPACE_HANDOVER", "workspace", fromWs, detail);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fromWorkspaceId", fromWs);
        out.put("toWorkspaceId", toWs);
        out.put("fromOwner", fromOwner);
        out.put("toOwner", toOwner);
        out.put("transferredAppsCount", movedAppIds.size());
        out.put("movedConversations", movedStandaloneConvs);
        out.put("movedDataSources", movedDataSources);
        if (!unboundSources.isEmpty()) out.put("unboundDataSources", unboundSources);
        out.put("appNames", movedAppNames);
        return out;
    }

    /**
     * 解析目标空间标识：
     * 1. 若本身是已存在的 workspace.id（如 ws_xxx），直接返回；
     * 2. 若是 SSO 用户的 app_user.id 或 login_name（工号），查找其名下主工作空间；若该员工尚未初始化空间，则自动为其创建并绑定空间。
     */
    private String resolveOrProvisionWorkspace(String ref) {
        long wsExists = jdbc.sql("select count(*) from workspace where id = ?").param(ref).query(Long.class).single();
        if (wsExists > 0) return ref;

        var userOpt = jdbc.sql("""
                select id from app_user
                where id = ? or lower(login_name) = lower(?)
                order by last_login_at desc
                limit 1
                """).params(ref, ref).query(String.class).optional();
        if (userOpt.isPresent()) {
            String uid = userOpt.get();
            var ownedWs = jdbc.sql("select id from workspace where owner_user_id = ? order by created_at asc limit 1")
                    .param(uid).query(String.class).optional();
            if (ownedWs.isPresent()) return ownedWs.get();

            String newWsId = Ids.newId("ws");
            String token = Ids.token();
            jdbc.sql("insert into workspace (id, token_hash, owner_user_id) values (?, ?, ?)")
                    .params(newWsId, Ids.sha256(token), uid).update();
            return newWsId;
        }
        throw ApiException.notFound("工作空间或员工账号 (" + ref + ")");
    }

    private List<String> transferSingleAppResources(String appId, String fromWs, String toWs, boolean includeConv, boolean includeDs) {
        long activeTasks = jdbc.sql("""
                select count(*) from task
                where app_id = ? and status in ('QUEUED','PREPARING','RUNNING','VERIFYING','COMMITTING','CANCELLING')
                """).param(appId).query(Long.class).single();
        if (activeTasks > 0) {
            throw ApiException.conflict("TASK_ACTIVE", "应用仍有正在运行或排队的任务，请等待完成或先停止任务后再执行交接");
        }

        jdbc.sql("update app set workspace_id = ?, updated_at = now() where id = ?")
                .params(toWs, appId).update();
        jdbc.sql("""
                update task
                set workspace_id = ?,
                    idempotency_key = case
                        when idempotency_key is not null and idempotency_key not like (id || ':%')
                        then id || ':' || idempotency_key
                        else idempotency_key
                    end
                where app_id = ?
                """).params(toWs, appId).update();
        jdbc.sql("update task_message_queue set workspace_id = ? where app_id = ?")
                .params(toWs, appId).update();

        // 同步迁移该应用全部附属表的 workspace_id，避免转移后归属分裂（活体工作区/CI-CD/触发器/检查点/发布审核/脚本记录/社区源/沙箱账本）
        jdbc.sql("update app_live_workspace set workspace_id = ?, updated_at = now() where app_id = ?")
                .params(toWs, appId).update();
        jdbc.sql("update app_git_repo set workspace_id = ?, updated_at = now() where app_id = ?")
                .params(toWs, appId).update();
        jdbc.sql("update app_trigger set workspace_id = ?, updated_at = now() where app_id = ?")
                .params(toWs, appId).update();
        jdbc.sql("update app_checkpoint set workspace_id = ? where app_id = ?")
                .params(toWs, appId).update();
        jdbc.sql("update publish_request set workspace_id = ?, updated_at = now() where app_id = ?")
                .params(toWs, appId).update();
        jdbc.sql("update script_run set workspace_id = ? where app_id = ?")
                .params(toWs, appId).update();
        jdbc.sql("update sandbox_instance set workspace_id = ? where app_id = ?")
                .params(toWs, appId).update();
        jdbc.sql("update template set workspace_id = ? where source_app_id = ? and workspace_id = ?")
                .params(toWs, appId, fromWs).update();
        jdbc.sql("update feishu_control_session set workspace_id = ?, updated_at = now() where app_id = ? and workspace_id = ?")
                .params(toWs, appId, fromWs).update();

        // 清理 app_assistant 中指向原空间私有预设或原空间私有飞书机器人的跨空间引用（保留已物化的助手文案/人设/知识及平台共享连接器）
        jdbc.sql("""
                update app_assistant aa
                set preset_id = case
                        when aa.preset_id is not null and exists (
                            select 1 from workspace_assistant_preset p
                            where p.id = aa.preset_id and p.workspace_id = ?
                        ) then null else aa.preset_id end,
                    feishu_connector_id = case
                        when aa.feishu_connector_id is not null and exists (
                            select 1 from enterprise_connector c
                            where c.id = aa.feishu_connector_id and c.workspace_id = ?
                        ) then null else aa.feishu_connector_id end,
                    updated_at = now()
                where aa.app_id = ?
                """).params(fromWs, fromWs, appId).update();
        if (assistantConfigs != null) {
            assistantConfigs.invalidateCache(appId);
        }

        // 迁移直接挂载在 app_id 下、或通过 app.asset_ids / message.asset_ids 关联的素材
        jdbc.sql("""
                update asset
                set workspace_id = ?, app_id = coalesce(app_id, ?)
                where app_id = ?
                   or id in (
                       select jsonb_array_elements_text(coalesce(a.asset_ids, '[]'::jsonb))
                       from app a where a.id = ?
                   )
                   or id in (
                       select jsonb_array_elements_text(coalesce(m.asset_ids, '[]'::jsonb))
                       from message m where m.app_id = ? and m.asset_ids is not null
                   )
                """).params(toWs, appId, appId, appId, appId).update();

        if (includeConv) {
            jdbc.sql("""
                    update asset
                    set workspace_id = ?
                    where id in (
                        select jsonb_array_elements_text(coalesce(cm.asset_ids, '[]'::jsonb))
                        from conversation_message cm
                        join app_conversation ac on ac.conversation_id = cm.conversation_id
                        where ac.app_id = ? and cm.asset_ids is not null
                    )
                    """).params(toWs, appId).update();
            jdbc.sql("""
                    update conversation
                    set workspace_id = ?
                    where id in (select conversation_id from app_conversation where app_id = ?)
                    """).params(toWs, appId).update();
        }

        // 私有数据源权限边界与唯一索引防护：
        // 1) 仅当 includeDs=true 时，将仅被本应用独占且在目标空间既无同名 key 又无同 (provider, external_id) 冲突的私有源迁走；
        // 2) 若目标空间已存在等价数据源（同 provider+external_id 或同 key），自动将应用改绑至目标空间的等价源，既避免唯一索引 500 冲突又保持应用不断数；
        // 3) 对于其余无法迁走的原空间私有源，解除应用绑定，严禁接收方应用继续持有原空间凭证。
        if (includeDs) {
            jdbc.sql("""
                    update data_source ds
                    set workspace_id = ?
                    where ds.workspace_id = ?
                      and ds.deleted_at is null
                      and ds.id in (select source_id from app_data_source where app_id = ?)
                      and not exists (
                          select 1 from app_data_source ads
                          join app other_app on other_app.id = ads.app_id
                          where ads.source_id = ds.id
                            and ads.app_id <> ?
                            and other_app.workspace_id = ?
                            and other_app.deleted_at is null
                      )
                      and not exists (
                          select 1 from data_source target_ds
                          where target_ds.workspace_id = ?
                            and target_ds.key = ds.key
                            and target_ds.deleted_at is null
                      )
                      and (
                          ds.external_id is null
                          or not exists (
                              select 1 from data_source target_ds
                              where target_ds.workspace_id = ?
                                and target_ds.provider = ds.provider
                                and target_ds.external_id = ds.external_id
                                and target_ds.deleted_at is null
                          )
                      )
                    """).params(toWs, fromWs, appId, appId, fromWs, toWs, toWs).update();
        }

        // 若目标空间已有等价源（同 provider+external_id 或同 key），将应用平滑改绑至目标空间的对应源
        record OldSourceRef(String id, String key, String provider, String externalId) {}
        List<OldSourceRef> stillFromSources = jdbc.sql("""
                select ds.id, ds.key, ds.provider, ds.external_id
                from app_data_source ads
                join data_source ds on ds.id = ads.source_id
                where ads.app_id = ? and ds.workspace_id = ? and ds.deleted_at is null
                """).params(appId, fromWs)
                .query((rs, i) -> new OldSourceRef(rs.getString("id"), rs.getString("key"),
                        rs.getString("provider"), rs.getString("external_id")))
                .list();

        List<String> unboundPrivateKeys = new ArrayList<>();
        for (OldSourceRef oldSrc : stillFromSources) {
            java.util.Optional<String> matchingTargetId = java.util.Optional.empty();
            if (includeDs) {
                if (oldSrc.externalId() != null && !oldSrc.externalId().isBlank()) {
                    matchingTargetId = jdbc.sql("""
                            select id from data_source
                            where workspace_id = ? and provider = ? and external_id = ? and deleted_at is null
                            limit 1
                            """).params(toWs, oldSrc.provider(), oldSrc.externalId()).query(String.class).optional();
                }
                if (matchingTargetId.isEmpty()) {
                    matchingTargetId = jdbc.sql("""
                            select id from data_source
                            where workspace_id = ? and key = ? and deleted_at is null
                            limit 1
                            """).params(toWs, oldSrc.key()).query(String.class).optional();
                }
            }
            jdbc.sql("delete from app_data_source where app_id = ? and source_id = ?")
                    .params(appId, oldSrc.id()).update();
            if (matchingTargetId.isPresent()) {
                jdbc.sql("insert into app_data_source (app_id, source_id) values (?, ?) on conflict do nothing")
                        .params(appId, matchingTargetId.get()).update();
            } else {
                unboundPrivateKeys.add(oldSrc.key());
            }
        }
        return unboundPrivateKeys;
    }

    /** 彻底永久清除回收站中的应用及其全部关联版本、任务与云存储资源 */
    public Map<String, Object> purgeDeletedApp(String id, String actor) {
        AppRow app = apps.findById(id).orElseThrow(() -> ApiException.notFound("应用"));
        if (app.deletedAt() == null) {
            throw ApiException.conflict("APP_NOT_IN_TRASH", "仅允许彻底清除已移入回收站的应用，请先执行软删除");
        }
        long activeTasks = jdbc.sql("""
                select count(*) from task
                where app_id = ? and status in ('QUEUED','PREPARING','RUNNING','VERIFYING','COMMITTING','CANCELLING')
                """).param(id).query(Long.class).single();
        if (activeTasks > 0) {
            throw ApiException.conflict("TASK_ACTIVE", "该应用仍有运行中的任务，无法彻底清除");
        }

        var cloudRow = jdbc.sql("select schema_name, storage_prefix from app_cloud where app_id = ?")
                .param(id)
                .query((rs, i) -> Map.of(
                        "schemaName", rs.getString("schema_name") == null ? "" : rs.getString("schema_name"),
                        "storagePrefix", rs.getString("storage_prefix") == null ? "" : rs.getString("storage_prefix")))
                .optional();
        String independentStoragePrefix = jdbc.sql("select storage_prefix from app_storage where app_id = ?")
                .param(id)
                .query(String.class)
                .optional()
                .orElse("");

        // 在删除 version 前收集该应用引用的独立 build 记录，随后清理无其他应用引用的孤儿 build 与对象存储预览/发布产物
        List<String> candidateBuildIds = jdbc.sql("""
                select distinct build_id from version
                where app_id = ? and build_id is not null
                """).param(id).query(String.class).list();

        if (app.isService() && monolithService != null) {
            monolithService.destroyForApp(app, true);
        }

        jdbc.sql("delete from task_message_queue where app_id = ?").param(id).update();
        jdbc.sql("delete from draft where app_id = ?").param(id).update();
        jdbc.sql("delete from message where app_id = ?").param(id).update();
        jdbc.sql("delete from task_event where task_id in (select id from task where app_id = ?)").param(id).update();
        jdbc.sql("delete from checkpoint where task_id in (select id from task where app_id = ?)").param(id).update();
        jdbc.sql("delete from task_token where task_id in (select id from task where app_id = ?)").param(id).update();
        // 保留 model_usage 历史账本（删除 task 前补全 app_id / workspace_id / stage），确保平台累计 Token 账单准确无损
        jdbc.sql("""
                update model_usage mu
                set app_id = coalesce(mu.app_id, t.app_id),
                    workspace_id = coalesce(mu.workspace_id, t.workspace_id),
                    stage = case when mu.stage is null or mu.stage = '' or mu.stage = 'unknown'
                                 then coalesce(nullif(t.type, ''), 'unknown')
                                 else mu.stage end
                from task t
                where mu.task_id = t.id and t.app_id = ?
                  and (mu.app_id is null or mu.workspace_id is null or mu.stage = 'unknown')
                """).param(id).update();
        jdbc.sql("delete from deployment where app_id = ?").param(id).update();
        jdbc.sql("delete from version where app_id = ?").param(id).update();
        jdbc.sql("delete from task where app_id = ?").param(id).update();
        jdbc.sql("delete from skill_publication where app_id = ?").param(id).update();
        jdbc.sql("delete from data_source_call where app_id = ?").param(id).update();
        jdbc.sql("delete from app_cloud_table where app_id = ?").param(id).update();
        jdbc.sql("delete from app_cloud where app_id = ?").param(id).update();
        jdbc.sql("delete from app_storage where app_id = ?").param(id).update();
        jdbc.sql("delete from app_pageview_daily where app_id = ?").param(id).update();
        jdbc.sql("delete from asset where app_id = ?").param(id).update();
        jdbc.sql("delete from app where id = ?").param(id).update();

        List<String> cleanupWarnings = new ArrayList<>();
        int purgedBuilds = 0;
        for (String bid : candidateBuildIds) {
            long refs = jdbc.sql("select count(*) from version where build_id = ?").param(bid).query(Long.class).single();
            if (refs > 0) continue;
            var buildRow = jdbc.sql("select preview_prefix, publish_prefix from build where id = ?")
                    .param(bid)
                    .query((rs, i) -> Map.of(
                            "preview", rs.getString("preview_prefix") == null ? "" : rs.getString("preview_prefix"),
                            "publish", rs.getString("publish_prefix") == null ? "" : rs.getString("publish_prefix")))
                    .optional();
            jdbc.sql("delete from build where id = ?").param(bid).update();
            purgedBuilds++;
            if (buildRow.isPresent()) {
                for (String pfx : List.of(buildRow.get().get("preview"), buildRow.get().get("publish"))) {
                    if (pfx != null && !pfx.isBlank()) {
                        try { store.deletePrefix(pfx.endsWith("/") ? pfx : pfx + "/"); }
                        catch (Exception ex) { cleanupWarnings.add("build对象清理失败(" + pfx + "): " + ex.getMessage()); }
                    }
                }
            }
        }

        java.util.LinkedHashSet<String> storagePrefixes = new java.util.LinkedHashSet<>();
        if (cloudRow.isPresent()) {
            String schema = cloudRow.get().get("schemaName");
            if (schema != null && schema.matches("^app_[a-z0-9_]+$")) {
                try {
                    jdbc.sql("drop schema if exists " + schema + " cascade").update();
                } catch (Exception ex) {
                    cleanupWarnings.add("云数据库schema清理失败(" + schema + "): " + ex.getMessage());
                }
            }
            String prefix = cloudRow.get().get("storagePrefix");
            if (prefix != null && !prefix.isBlank()) storagePrefixes.add(prefix);
        }
        if (independentStoragePrefix != null && !independentStoragePrefix.isBlank()) {
            storagePrefixes.add(independentStoragePrefix);
        }
        for (String prefix : storagePrefixes) {
            try { store.deletePrefix(prefix); }
            catch (Exception ex) { cleanupWarnings.add("云存储清理失败(" + prefix + "): " + ex.getMessage()); }
        }
        try { store.deletePrefix("apps/" + id + "/"); }
        catch (Exception ex) { cleanupWarnings.add("应用存储清理失败: " + ex.getMessage()); }
        if (git != null) {
            try { git.deleteRepo(id); }
            catch (Exception ex) { cleanupWarnings.add("Git仓库清理失败: " + ex.getMessage()); }
        }

        Map<String, Object> auditDetail = new LinkedHashMap<>();
        auditDetail.put("name", app.name());
        auditDetail.put("workspaceId", app.workspaceId());
        auditDetail.put("purgedBuilds", purgedBuilds);
        if (!cleanupWarnings.isEmpty()) auditDetail.put("cleanupWarnings", cleanupWarnings);
        audit(actor, "APP_PURGE", "app", id, auditDetail);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("id", id);
        res.put("name", app.name());
        res.put("purged", true);
        res.put("purgedBuilds", purgedBuilds);
        if (!cleanupWarnings.isEmpty()) res.put("cleanupWarnings", cleanupWarnings);
        return res;
    }

    private void audit(String actor, String action, String targetType, String targetId, Map<String, Object> detail) {
        jdbc.sql("""
                insert into admin_audit_log (id, actor, action, target_type, target_id, detail)
                values (?, ?, ?, ?, ?, ?::jsonb)
                """).params(Ids.newId("aud"), actor, action, targetType, targetId, Json.write(detail == null ? Map.of() : detail)).update();
    }

    private static Integer optInt(JsonNode body, String field, int min, int max, String label) {
        if (!body.has(field) || body.get(field).isNull()) return null;
        if (!body.get(field).canConvertToInt() && !body.get(field).isInt()) {
            throw ApiException.validation(label + " 必须是整数");
        }
        int v = body.get(field).asInt();
        if (v < min || v > max) {
            throw ApiException.validation(label + " 需要在 " + min + "～" + max + " 之间");
        }
        return v;
    }

    private static String clip(String s, int maxLen) {
        return s.length() > maxLen ? s.substring(0, maxLen) : s;
    }

    private String workspaceOwnerLabel(String wsId) {
        return jdbc.sql("""
                select u.real_name, u.login_name
                from workspace w
                left join app_user u on u.id = w.owner_user_id
                where w.id = ?
                """).param(wsId).query((rs, i) -> {
            String real = rs.getString("real_name");
            String login = rs.getString("login_name");
            boolean hasReal = real != null && !real.isBlank();
            boolean hasLogin = login != null && !login.isBlank();
            if (hasReal && hasLogin && !real.trim().equalsIgnoreCase(login.trim())) {
                return real.trim() + " (" + login.trim() + ")";
            }
            if (hasReal) return real.trim();
            if (hasLogin) return login.trim();
            return wsId;
        }).optional().orElse(wsId);
    }

    private static String displayName(String realName, String loginName, String fallback) {
        if (realName != null && !realName.isBlank()) return realName.trim();
        if (loginName != null && !loginName.isBlank()) return loginName.trim();
        return fallback;
    }
}
