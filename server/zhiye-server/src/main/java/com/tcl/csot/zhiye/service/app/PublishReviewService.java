package com.tcl.csot.zhiye.service.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.entity.SsoUser;
import com.tcl.csot.zhiye.entity.VersionRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.DraftRepository;
import com.tcl.csot.zhiye.repository.TaskRepository;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.service.cloud.AccessService;
import com.tcl.csot.zhiye.service.ops.PlatformLogService;
import com.tcl.csot.zhiye.util.Db;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * 应用发布审核服务（Vibe Coding 应用登记表）：
 * - 用户发起发布时填写《Vibe Coding 应用登记表》（9 项必填 + 2 项选填），生成 pending 审核单；
 * - 管理员在平台管理控制台审批：通过后立即触发正式发布上线（含单体服务切流或静态/云应用发布）；驳回后原线上状态不受影响，用户可查看驳回意见并修改重提；
 * - 全流程写入 admin_audit_log 与 platform_log 不可篡改审计记录。
 */
@Service
public class PublishReviewService {
    private static final Set<String> VALID_STATUSES = Set.of("pending", "approved", "rejected", "cancelled");

    private final JdbcClient jdbc;
    private final AppRepository apps;
    private final VersionRepository versions;
    private final TaskRepository tasks;
    private final DraftRepository drafts;
    private final AccessService accessService;
    private final ZhiyeProperties props;
    private final Views views;
    private final AppService appService;

    @Autowired(required = false)
    private PlatformLogService platformLogs;
    @Autowired(required = false)
    private com.tcl.csot.zhiye.config.AuthProperties authProps;
    @Autowired(required = false)
    private com.tcl.csot.zhiye.service.admin.AdminAuthService adminAuth;
    @Autowired(required = false)
    private ReleaseSnapshotService releaseSnapshots;
    @Autowired(required = false)
    private org.springframework.transaction.PlatformTransactionManager txManager;
    @Autowired(required = false)
    private AppPublishLockService publishLocks;
    @Autowired(required = false)
    private com.tcl.csot.zhiye.service.cloud.CloudService cloudService;

    public PublishReviewService(JdbcClient jdbc,
                                AppRepository apps,
                                VersionRepository versions,
                                TaskRepository tasks,
                                DraftRepository drafts,
                                AccessService accessService,
                                ZhiyeProperties props,
                                @Lazy Views views,
                                @Lazy AppService appService) {
        this.jdbc = jdbc;
        this.apps = apps;
        this.versions = versions;
        this.tasks = tasks;
        this.drafts = drafts;
        this.accessService = accessService;
        this.props = props;
        this.views = views;
        this.appService = appService;
    }

    public boolean isReviewRequired() {
        return props.publish().reviewRequired();
    }

    public long pendingCount() {
        return jdbc.sql("select count(*) from publish_request where status = 'pending'").query(Long.class).single();
    }

    /** 供 Views.summary 附带当前应用的待审/最近审核状态摘要。 */
    public Map<String, Object> summaryForApp(String appId) {
        List<Map<String, Object>> rows = jdbc.sql("""
                select id, version_id, version_number, status, review_comment, reviewer_actor, reviewed_at, created_at
                from publish_request
                where app_id = ?
                order by created_at desc
                limit 5
                """).param(appId).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("versionId", rs.getString("version_id"));
            m.put("versionNumber", rs.getInt("version_number"));
            m.put("status", rs.getString("status"));
            m.put("reviewComment", rs.getString("review_comment"));
            m.put("reviewerActor", rs.getString("reviewer_actor"));
            m.put("reviewedAt", Db.iso(Db.ts(rs, "reviewed_at")));
            m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
            return m;
        }).list();
        Map<String, Object> pending = rows.stream().filter(r -> "pending".equals(r.get("status"))).findFirst().orElse(null);
        Map<String, Object> latest = rows.isEmpty() ? null : rows.get(0);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pending", pending);
        out.put("latest", latest);
        return out;
    }

    /** 用户侧获取当前应用的审核状态、历史记录与登记表预填默认值。 */
    public Map<String, Object> listForApp(String ws, String appId, SsoUser user) {
        AppRow app = apps.find(ws, appId).orElseThrow(() -> ApiException.notFound("应用"));
        List<Map<String, Object>> history = jdbc.sql("""
                select * from publish_request
                where app_id = ? and workspace_id = ?
                order by created_at desc
                limit 20
                """).params(app.id(), ws).query((rs, i) -> mapRequest(rs)).list();
        enrichAccessMembers(history);

        Map<String, Object> pending = history.stream().filter(r -> "pending".equals(r.get("status"))).findFirst().orElse(null);
        Map<String, Object> latest = history.isEmpty() ? null : history.get(0);

        Map<String, Object> defaults = buildDefaults(app, latest, user);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reviewRequired", isReviewRequired());
        out.put("currentPending", pending);
        out.put("latestRequest", latest);
        out.put("history", history);
        out.put("defaults", defaults);
        if (releaseSnapshots != null && app.currentVersionId() != null) {
            versions.find(app.currentVersionId()).ifPresent(v ->
                    out.put("releasePreview", releaseSnapshots.buildReleaseManifest(app, v, accessService.get(app.id()))));
        }
        return out;
    }

    /** 提交《Vibe Coding 应用登记表》发起发布审核申请。 */
    @Transactional
    public Map<String, Object> submit(String ws, String appId, JsonNode body, SsoUser user) {
        AppRow app = apps.find(ws, appId).orElseThrow(() -> ApiException.notFound("应用"));
        if (app.isSkill()) throw AppService.skillNotPublishable();
        if (app.isScript()) throw AppService.scriptNotPublishable();
        if (tasks.activeForApp(app.id()).isPresent()) throw ApiException.busy();
        if (drafts.exists(app.id())) throw ApiException.draftPending();

        String vid = body == null ? null : body.path("versionId").asText(null);
        if (vid == null || vid.isBlank()) vid = app.currentVersionId();
        if (vid == null || vid.isBlank()) throw ApiException.conflict("INVALID_PHASE", "请先完成应用生成后再提交发布申请");
        VersionRow ver = versions.find(vid).filter(v -> v.appId().equals(app.id()))
                .orElseThrow(() -> ApiException.notFound("版本"));

        // 静态/云应用与 AGW 用户态数据源前置校验，避免无效单流入管理员队列
        AccessService.Access acc = accessService.get(app.id());
        String accessLevel = acc.level();
        List<String> sourcesNeedLogin = acc.needsLogin() ? List.of() : accessService.sourcesNeedingLogin(app.id());
        if (!sourcesNeedLogin.isEmpty()) {
            throw ApiException.conflict("ACCESS_MISMATCH", "数据源 " + String.join("、", sourcesNeedLogin)
                    + " 按当前登录员工身份鉴权，请先在访问范围中改为「员工登录」或「指定人员」后再提交发布审核");
        }
        if (!app.isService()) {
            if (versions.build(ver.buildId()).isEmpty()) {
                throw ApiException.conflict("BUILD_MISSING", "当前版本缺少构建产物，无法提交发布申请");
            }
            List<String> needLogin = acc.needsLogin() ? List.of() : accessService.tablesNeedingLogin(app.id());
            if (!needLogin.isEmpty()) {
                throw ApiException.conflict("ACCESS_MISMATCH", "数据表 " + String.join("、", needLogin)
                        + " 的权限需要登录身份，请先在访问范围中改为「员工登录」后再提交发布审核");
            }
        }

        // 防止同应用并发提交多条 pending 申请（加应用行锁 + 数据库部分唯一索引 uq_publish_request_app_pending 双重保障）
        apps.lock(app.id());
        long existingPending = jdbc.sql("select count(*) from publish_request where app_id = ? and status = 'pending'")
                .param(app.id()).query(Long.class).single();
        if (existingPending > 0) {
            throw ApiException.conflict("PUBLISH_REVIEW_PENDING", "该应用已有待审核的发布申请，请等待管理员审批或先撤回原申请");
        }

        JsonNode form = body != null && body.has("form") && body.get("form").isObject() ? body.get("form") : (body == null ? Json.obj() : body);
        String appName = requireField(form, "appName", "应用名称", 80);
        String department = requireField(form, "department", "应用所属部门", 120);
        String businessBg = requireField(form, "businessBg", "业务背景", 2000);
        String painPoints = optField(form, "painPoints", 2000);
        String solution = requireField(form, "solution", "解决方案", 3000);
        String expectedBenefit = requireField(form, "expectedBenefit", "预期收益", 2000);
        String targetUsers = requireField(form, "targetUsers", "预期用户与范围", 200);
        String deployMode = requireField(form, "deployMode", "部署方式", 100);
        String contacts = requireField(form, "contacts", "主备联系人", 200);
        String expectedUntil = requireDate(form, "expectedUntil", "预计使用周期");
        String techAndData = optField(form, "techAndData", 4000);

        Map<String, Object> formMap = new LinkedHashMap<>();
        formMap.put("appName", appName);
        formMap.put("department", department);
        formMap.put("businessBg", businessBg);
        formMap.put("painPoints", painPoints);
        formMap.put("solution", solution);
        formMap.put("expectedBenefit", expectedBenefit);
        formMap.put("targetUsers", targetUsers);
        formMap.put("deployMode", deployMode);
        formMap.put("contacts", contacts);
        formMap.put("expectedUntil", expectedUntil);
        formMap.put("techAndData", techAndData);
        formMap.put("accessLevel", accessLevel);
        formMap.put("accessMembers", acc.members());
        formMap.put("accessAdmins", acc.admins());

        Map<String, Object> submittedManifest = releaseSnapshots == null ? null
                : releaseSnapshots.buildReleaseManifest(app, ver, acc);
        String submittedSnapshotJson = submittedManifest == null ? null : Json.write(submittedManifest);
        String configFingerprint = submittedManifest == null ? null : Objects.toString(submittedManifest.get("configFingerprint"), null);

        String id = Ids.newId("preq");
        String submitterId = user != null ? user.id() : null;
        String submitterName = resolveSubmitterName(user, ws, contacts);

        jdbc.sql("""
                insert into publish_request (
                    id, app_id, workspace_id, version_id, version_number, access_level, status,
                    app_name, department, business_bg, pain_points, solution, expected_benefit,
                    target_users, deploy_mode, contacts, expected_until, tech_and_data, form_json,
                    submitted_snapshot, config_fingerprint,
                    submitter_id, submitter_name
                ) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?::jsonb,?,?,?)
                """).params(
                id, app.id(), ws, ver.id(), ver.number(), accessLevel, "pending",
                appName, department, businessBg, painPoints, solution, expectedBenefit,
                targetUsers, deployMode, contacts, expectedUntil, techAndData, Json.write(formMap),
                submittedSnapshotJson, configFingerprint,
                submitterId, submitterName
        ).update();

        if (platformLogs != null) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("requestId", id);
            meta.put("versionId", ver.id());
            meta.put("department", department);
            meta.put("contacts", contacts);
            meta.put("accessLevel", accessLevel);
            meta.put("accessMembers", acc.members());
            platformLogs.info("lifecycle", "PUBLISH_REVIEW_SUBMIT", ws, null, app.id(), null,
                    "提交发布审核申请（V" + ver.number() + " · " + appName + " · 部门：" + department + "）",
                    null, meta);
        }
        return getById(id);
    }

    /** 申请人撤回自己的待审核申请。 */
    public Map<String, Object> cancel(String ws, String appId, String reqId) {
        AppRow app = apps.find(ws, appId).orElseThrow(() -> ApiException.notFound("应用"));
        int updated = jdbc.sql("""
                update publish_request
                set status = 'cancelled', updated_at = now()
                where id = ? and app_id = ? and workspace_id = ? and status = 'pending'
                """).params(reqId, app.id(), ws).update();
        if (updated == 0) {
            throw ApiException.conflict("INVALID_STATE", "该发布申请不存在或已处理，无法撤回");
        }
        if (platformLogs != null) {
            platformLogs.info("lifecycle", "PUBLISH_REVIEW_CANCEL", ws, null, app.id(), null,
                    "撤回发布审核申请 " + reqId, null, Map.of("requestId", reqId));
        }
        return getById(reqId);
    }

    /** 管理员查看发布审核队列（支持按状态筛选与关键词搜索）。 */
    public Map<String, Object> adminList(String status, String q) {
        String st = status == null || status.isBlank() || "all".equalsIgnoreCase(status) ? null : status.trim().toLowerCase(Locale.ROOT);
        if (st != null && !VALID_STATUSES.contains(st)) {
            throw ApiException.validation("不支持的审核状态：" + status);
        }
        String kw = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);

        List<Map<String, Object>> all = jdbc.sql("""
                select pr.*, a.name as current_app_name, a.type as app_type, a.framework, a.project_kind,
                       a.slug, a.published_version_id, a.current_version_id,
                       v.build_id as version_build_id, v.title as version_title,
                       u.login_name as owner_login, u.real_name as owner_real_name
                from publish_request pr
                join app a on a.id = pr.app_id
                left join version v on v.id = pr.version_id
                left join workspace w on w.id = pr.workspace_id
                left join app_user u on u.id = w.owner_user_id
                order by case pr.status when 'pending' then 0 when 'rejected' then 1 when 'approved' then 2 else 3 end,
                         pr.created_at desc
                limit 200
                """).query((rs, i) -> {
            Map<String, Object> m = mapRequest(rs);
            String appId = rs.getString("app_id");
            String kind = rs.getString("project_kind");
            String slug = rs.getString("slug");
            String buildId = rs.getString("version_build_id");
            String pubVid = rs.getString("published_version_id");
            m.put("currentAppName", rs.getString("current_app_name"));
            m.put("appType", rs.getString("app_type"));
            m.put("framework", rs.getString("framework"));
            m.put("projectKind", kind);
            m.put("slug", slug);
            m.put("versionTitle", rs.getString("version_title"));
            m.put("isPublished", pubVid != null && !pubVid.isBlank());
            m.put("siteUrl", pubVid != null && !pubVid.isBlank() ? views.siteUrl(slug) : null);
            String previewUrl = null;
            if ("service".equals(kind)) {
                previewUrl = "/apps/" + appId;
            } else if (buildId != null && !buildId.isBlank()) {
                previewUrl = views.previewUrl(buildId, "member");
            }
            m.put("previewUrl", previewUrl);
            m.put("ownerLogin", rs.getString("owner_login"));
            m.put("ownerRealName", rs.getString("owner_real_name"));
            return m;
        }).list();
        enrichAccessMembers(all);

        long pendingCount = all.stream().filter(x -> "pending".equals(x.get("status"))).count();
        long approvedCount = all.stream().filter(x -> "approved".equals(x.get("status"))).count();
        long rejectedCount = all.stream().filter(x -> "rejected".equals(x.get("status"))).count();
        long cancelledCount = all.stream().filter(x -> "cancelled".equals(x.get("status"))).count();

        List<Map<String, Object>> filtered = all.stream().filter(x -> {
            if (st != null && !st.equals(x.get("status"))) return false;
            if (kw.isEmpty()) return true;
            String hay = String.join(" ",
                    Objects.toString(x.get("appName"), ""),
                    Objects.toString(x.get("currentAppName"), ""),
                    Objects.toString(x.get("department"), ""),
                    Objects.toString(x.get("contacts"), ""),
                    Objects.toString(x.get("submitterName"), ""),
                    Objects.toString(x.get("businessBg"), ""),
                    Objects.toString(x.get("id"), ""),
                    memberSearchText(x)
            ).toLowerCase(Locale.ROOT);
            return hay.contains(kw);
        }).toList();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pendingCount", pendingCount);
        out.put("approvedCount", approvedCount);
        out.put("rejectedCount", rejectedCount);
        out.put("cancelledCount", cancelledCount);
        out.put("total", all.size());
        out.put("items", filtered);
        return out;
    }

    /** 查询单条发布审核单最新详情（含实时 configDrift，供管理员抽屉刷新与并发冲突恢复） */
    public Map<String, Object> adminGet(String reqId) {
        return getById(reqId);
    }

    /** 管理员审核通过并立即正式发布上线（兼容旧调用）。 */
    public Map<String, Object> adminApprove(String reqId, String comment, String actor) {
        return adminApprove(reqId, comment, actor, null, null);
    }

    private static String reviewStatusLabel(Object status) {
        String s = Objects.toString(status, "");
        return switch (s) {
            case "approved" -> "已通过";
            case "rejected" -> "已驳回";
            case "cancelled" -> "已撤回";
            case "pending" -> "待审核";
            default -> s;
        };
    }

    /**
     * 管理员审核通过并立即正式发布上线：
     * - 先获取应用级发布生命周期互斥锁（与 rollbackLive / unpublish / publish 严格串行，且在事务提交后释放）；
     * - 再通过 SELECT ... FOR UPDATE 串行锁定同一张发布单，确保并发审批/驳回只有唯一最终结果；
     * - 校验提审期间访问范围、成员/管理员名单、RBAC、云数据库启用状态/物理表结构及表策略是否发生漂移；
     * - 若选择按提审配置发布（applyMode=submitted）但云数据库被关闭或物理表结构不可用，明确返回 409 SUBMITTED_CLOUD_CONFIG_UNAVAILABLE；
     * - 只要传入 expectedFingerprint（包括打开抽屉时无漂移的场景），一律核验是否与当前最新指纹一致，防止打开后二次漂移；
     * - 按审批人确认的配置（提审快照或已验指纹的最新草稿具体策略）精确发布上线，并将实际生效快照与自动备份结果写入审计记录。
     */
    private <T> T withPublishLock(String appId, String opLabel, java.util.function.Supplier<T> action) {
        if (publishLocks != null) {
            return publishLocks.withLock(appId, opLabel, action);
        }
        return appService.withPublishLifecycleLock(appId, opLabel, action);
    }

    private record PreparedApproval(
            Map<String, Object> existing,
            String ws,
            String appId,
            String versionId,
            AppRow app,
            VersionRow ver,
            boolean hasDrift,
            boolean useSubmitted,
            boolean explicitEmptySchema,
            AccessService.Access effectiveAccess,
            Map<String, JsonNode> effectivePolicies,
            Map<String, Object> effectiveManifest,
            String cleanComment,
            String releaseNote
    ) {}

    public Map<String, Object> adminApprove(String reqId, String comment, String actor, String applyMode, String expectedFingerprint) {
        String[] pre = jdbc.sql("select app_id, status, reviewer_actor from publish_request where id = ?")
                .param(reqId)
                .query((rs, i) -> new String[]{rs.getString("app_id"), rs.getString("status"), rs.getString("reviewer_actor")})
                .optional()
                .orElseThrow(() -> ApiException.notFound("发布审核申请"));
        if (!"pending".equals(pre[1])) {
            String by = pre[2] == null ? "" : pre[2].trim();
            throw ApiException.conflict("ALREADY_REVIEWED",
                    "该发布申请已" + (by.isEmpty() ? "" : "由「" + by + "」") + "处理完成（当前状态："
                            + reviewStatusLabel(pre[1]) + "），请刷新查看最终结果。");
        }
        String preAppId = pre[0];
        return withPublishLock(preAppId, "审批发布上线", () -> {
            AppRow preApp = apps.findById(preAppId).orElseThrow(() -> ApiException.notFound("应用"));
            if (preApp.isService()) {
                return adminApproveServiceAppLocked(reqId, comment, actor, applyMode, expectedFingerprint);
            }
            if (txManager != null) {
                var tt = new org.springframework.transaction.support.TransactionTemplate(txManager);
                return tt.execute(st -> adminApproveLocked(reqId, comment, actor, applyMode, expectedFingerprint));
            }
            return adminApproveLocked(reqId, comment, actor, applyMode, expectedFingerprint);
        });
    }

    /**
     * 全栈单体应用审批上线：
     * - 校验审核单与漂移后，在 DB 元数据事务之外执行运行态 deploy；
     * - 随后在同一原子 DB 事务内完成 publishInternal、publish_request 状态更新与 admin_audit_log 落库；
     * - 若 deploy 后元数据提交发生任意异常，事务完全回滚（审核单保持 pending、无伪造发布快照与审计记录），
     *   且 AppService 自动将线上运行服务切回原版本（或首发布直接停服）。
     */
    private Map<String, Object> adminApproveServiceAppLocked(String reqId, String comment, String actor, String applyMode, String expectedFingerprint) {
        Map<String, Object> existing = jdbc.sql("select * from publish_request where id = ?").param(reqId)
                .query((rs, i) -> mapRequest(rs)).optional()
                .orElseThrow(() -> ApiException.notFound("发布审核申请"));
        if (!"pending".equals(existing.get("status"))) {
            String by = Objects.toString(existing.get("reviewerActor"), "").trim();
            throw ApiException.conflict("ALREADY_REVIEWED",
                    "该发布申请已" + (by.isEmpty() ? "" : "由「" + by + "」") + "处理完成（当前状态："
                            + reviewStatusLabel(existing.get("status")) + "），请刷新查看最终结果。");
        }
        enrichAccessMembers(List.of(existing));
        PreparedApproval prep = prepareApproval(existing, comment, applyMode, expectedFingerprint);

        String accessPatchJson = Json.write(Map.of(
                "accessLevel", prep.effectiveAccess().level(),
                "accessMembers", prep.effectiveAccess().members(),
                "accessAdmins", prep.effectiveAccess().admins()));
        String effectiveSnapJson = prep.effectiveManifest() == null || prep.effectiveManifest().isEmpty()
                ? null : Json.write(prep.effectiveManifest());
        String siteUrl = views.siteUrl(prep.app().slug());

        Map<String, Object> pubRes = appService.publishApprovedWithMetadataCallback(
                prep.ws(), prep.appId(), prep.versionId(),
                prep.effectiveAccess(), prep.effectivePolicies(),
                "approve", actor, prep.releaseNote(), prep.explicitEmptySchema(),
                outcome -> {
                    Map<String, Object> locked = jdbc.sql("select status, reviewer_actor from publish_request where id = ? for update")
                            .param(reqId)
                            .query((rs, i) -> Map.<String, Object>of(
                                    "status", Objects.toString(rs.getString("status"), ""),
                                    "reviewerActor", Objects.toString(rs.getString("reviewer_actor"), "")))
                            .optional()
                            .orElseThrow(() -> ApiException.notFound("发布审核申请"));
                    if (!"pending".equals(locked.get("status"))) {
                        String by = Objects.toString(locked.get("reviewerActor"), "").trim();
                        throw ApiException.conflict("ALREADY_REVIEWED",
                                "该发布申请已" + (by.isEmpty() ? "" : "由「" + by + "」") + "处理完成（当前状态："
                                        + reviewStatusLabel(locked.get("status")) + "），请刷新查看最终结果。");
                    }
                    int updated = jdbc.sql("""
                            update publish_request
                            set status = 'approved', reviewer_actor = ?, review_comment = ?, reviewed_at = now(),
                                published_site_url = ?, access_level = ?,
                                form_json = coalesce(form_json, '{}'::jsonb) || ?::jsonb,
                                effective_snapshot = coalesce(?::jsonb, submitted_snapshot),
                                updated_at = now()
                            where id = ? and status = 'pending'
                            """).params(actor, prep.cleanComment(), siteUrl, prep.effectiveAccess().level(),
                            accessPatchJson, effectiveSnapJson, reqId).update();
                    if (updated != 1) {
                        throw ApiException.conflict("ALREADY_REVIEWED", "该发布申请已被其他管理员处理，请刷新列表查看最终结果。");
                    }
                    Object autoBackupMap = outcome.autoBackup() == null ? null : outcome.autoBackup().toMap();
                    writeApproveAudit(actor, reqId, prep, siteUrl, outcome.releaseSnapshotId(), autoBackupMap);
                });

        return finalizeApproveResponse(reqId, actor, prep, pubRes);
    }

    private Map<String, Object> adminApproveLocked(String reqId, String comment, String actor, String applyMode, String expectedFingerprint) {
        // 1. 行级锁锁定该发布单，防止两位管理员并发重复审批或审批与驳回交叉覆盖
        Map<String, Object> locked = jdbc.sql("select * from publish_request where id = ? for update").param(reqId)
                .query((rs, i) -> mapRequest(rs)).optional()
                .orElseThrow(() -> ApiException.notFound("发布审核申请"));
        if (!"pending".equals(locked.get("status"))) {
            String by = Objects.toString(locked.get("reviewerActor"), "").trim();
            throw ApiException.conflict("ALREADY_REVIEWED",
                    "该发布申请已" + (by.isEmpty() ? "" : "由「" + by + "」") + "处理完成（当前状态："
                            + reviewStatusLabel(locked.get("status")) + "），请刷新查看最终结果。");
        }
        enrichAccessMembers(List.of(locked));
        PreparedApproval prep = prepareApproval(locked, comment, applyMode, expectedFingerprint);

        // 真正执行发布上线（严格按确认后的访问与策略快照生效）
        Map<String, Object> pubRes = appService.publishApproved(
                prep.ws(), prep.appId(), prep.versionId(),
                prep.effectiveAccess(), prep.effectivePolicies(),
                "approve", actor, prep.releaseNote(), prep.explicitEmptySchema());
        String siteUrl = Objects.toString(pubRes.get("siteUrl"), "");
        Object autoBackup = pubRes.get("autoBackup");
        Object releaseSnapshotId = pubRes.get("releaseSnapshotId");

        String accessPatchJson = Json.write(Map.of(
                "accessLevel", prep.effectiveAccess().level(),
                "accessMembers", prep.effectiveAccess().members(),
                "accessAdmins", prep.effectiveAccess().admins()));
        String effectiveSnapJson = prep.effectiveManifest() == null || prep.effectiveManifest().isEmpty()
                ? null : Json.write(prep.effectiveManifest());

        int updated = jdbc.sql("""
                update publish_request
                set status = 'approved', reviewer_actor = ?, review_comment = ?, reviewed_at = now(),
                    published_site_url = ?, access_level = ?,
                    form_json = coalesce(form_json, '{}'::jsonb) || ?::jsonb,
                    effective_snapshot = coalesce(?::jsonb, submitted_snapshot),
                    updated_at = now()
                where id = ? and status = 'pending'
                """).params(actor, prep.cleanComment(), siteUrl, prep.effectiveAccess().level(),
                accessPatchJson, effectiveSnapJson, reqId).update();
        if (updated != 1) {
            throw ApiException.conflict("ALREADY_REVIEWED", "该发布申请已被其他管理员处理，请刷新列表查看最终结果。");
        }

        writeApproveAudit(actor, reqId, prep, siteUrl, releaseSnapshotId, autoBackup);
        return finalizeApproveResponse(reqId, actor, prep, pubRes);
    }

    @SuppressWarnings("unchecked")
    private PreparedApproval prepareApproval(Map<String, Object> existing, String comment, String applyMode, String expectedFingerprint) {
        String ws = String.valueOf(existing.get("workspaceId"));
        String appId = String.valueOf(existing.get("appId"));
        String versionId = String.valueOf(existing.get("versionId"));

        Map<String, Object> drift = existing.get("configDrift") instanceof Map<?, ?> dm ? (Map<String, Object>) dm : null;
        boolean hasDrift = drift != null && Boolean.TRUE.equals(drift.get("hasDrift"));
        String currentFp = drift == null ? null : Objects.toString(drift.get("currentFingerprint"), null);
        String mode = applyMode == null ? "" : applyMode.trim().toLowerCase(Locale.ROOT);
        String expFp = expectedFingerprint == null ? "" : expectedFingerprint.trim();

        AppRow app = apps.findById(appId).orElseThrow(() -> ApiException.notFound("应用"));
        VersionRow ver = versions.find(versionId).orElseThrow(() -> ApiException.notFound("版本"));

        // 若前端携带了打开抽屉时的指纹，而配置在审批点击前发生了二次变化（哪怕非 submitted 模式），立即拦截要求刷新差异后重新确认
        if (!"submitted".equals(mode) && !expFp.isEmpty() && currentFp != null && !currentFp.isBlank()
                && !currentFp.equals(expFp)) {
            throw new ApiException(HttpStatus.CONFLICT, "REVIEW_CONFIG_DRIFT",
                    "配置在你打开审核抽屉后再次发生了变化，请刷新差异列表重新核对后再确认发布。");
        }

        // 选择「按最新配置发布」时必须先重新校验目标版本 cloud/schema.sql 与现有物理 PG 列类型兼容性
        if ("current".equals(mode) && !app.isService() && cloudService != null && cloudService.isOn(appId)) {
            List<Map<String, Object>> incompat = cloudService.checkSchemaTypeCompatibility(appId, versionId);
            if (!incompat.isEmpty()) {
                throw com.tcl.csot.zhiye.service.cloud.CloudService.schemaTypeIncompatibleException(ver.number(), incompat);
            }
        }

        if (hasDrift) {
            if (!"submitted".equals(mode) && !"current".equals(mode)) {
                if (!app.isService() && cloudService != null && cloudService.isOn(appId)) {
                    boolean canApplySub = drift != null && Boolean.TRUE.equals(drift.get("canApplySubmitted"));
                    List<Map<String, Object>> incompat = cloudService.checkSchemaTypeCompatibility(appId, versionId);
                    if (!incompat.isEmpty() && !canApplySub) {
                        throw com.tcl.csot.zhiye.service.cloud.CloudService.schemaTypeIncompatibleException(ver.number(), incompat);
                    }
                }
                List<String> changeLabels = new ArrayList<>();
                if (drift.get("changes") instanceof List<?> cl) {
                    for (Object o : cl) {
                        if (o instanceof Map<?, ?> cm && cm.get("label") != null) changeLabels.add(String.valueOf(cm.get("label")));
                    }
                }
                throw new ApiException(HttpStatus.CONFLICT, "REVIEW_CONFIG_DRIFT",
                        "审批期间该应用的访问范围或权限配置已发生变化"
                                + (changeLabels.isEmpty() ? "" : "（" + String.join("、", changeLabels) + "）")
                                + "。请核对差异并明确选择「按提审时快照发布」或「确认按最新配置发布」。");
            }
            if ("current".equals(mode) && currentFp != null && !currentFp.isBlank()
                    && (expFp.isEmpty() || !currentFp.equals(expFp))) {
                throw new ApiException(HttpStatus.CONFLICT, "REVIEW_CONFIG_DRIFT",
                        "配置在你打开审核抽屉后再次发生了变化，请刷新差异列表重新核对后再确认发布。");
            }
        }

        JsonNode submittedSnapNode = existing.get("submittedSnapshot") instanceof JsonNode sn ? sn : null;
        boolean useSubmitted = "submitted".equals(mode) || (!"current".equals(mode) && !hasDrift && submittedSnapNode != null);

        AccessService.Access effectiveAccess;
        Map<String, JsonNode> effectivePolicies = null;
        Map<String, Object> effectiveManifest;
        boolean explicitEmptySchema = false;

        if (useSubmitted && releaseSnapshots != null && submittedSnapNode != null) {
            Map<String, Object> cloudAvail = releaseSnapshots.evaluateSubmittedCloudAvailability(app, versionId, submittedSnapNode);
            if (!Boolean.TRUE.equals(cloudAvail.get("available"))) {
                if (Boolean.TRUE.equals(cloudAvail.get("hasMissingTableOrDisabled"))) {
                    String reason = Objects.toString(cloudAvail.get("cloudDriftReason"),
                            "提审时的云数据库配置在审批前已不可用，无法按提审快照原样发布，请刷新差异后重新确认。");
                    throw new ApiException(HttpStatus.CONFLICT, "SUBMITTED_CLOUD_CONFIG_UNAVAILABLE", reason);
                }
                List<Map<String, Object>> incompat = (!app.isService() && cloudService != null && cloudService.isOn(appId))
                        ? cloudService.checkSchemaTypeCompatibility(appId, versionId) : List.of();
                if (!incompat.isEmpty()) {
                    throw com.tcl.csot.zhiye.service.cloud.CloudService.schemaTypeIncompatibleException(ver.number(), incompat);
                }
                String reason = Objects.toString(cloudAvail.get("cloudDriftReason"),
                        "提审时的云表字段类型与现有物理表不兼容，请先修正 cloud/schema.sql 或迁移物理表后再重新审批。");
                throw new ApiException(HttpStatus.CONFLICT, "SCHEMA_TYPE_INCOMPATIBLE", reason);
            }
            boolean submittedCloudEnabled = releaseSnapshots.parseCloudEnabledFromSnapshot(submittedSnapNode);
            if (!app.isService() && submittedCloudEnabled && cloudService != null && cloudService.isOn(appId)) {
                List<Map<String, Object>> incompat = cloudService.checkSchemaTypeCompatibility(appId, versionId);
                if (!incompat.isEmpty()) {
                    throw com.tcl.csot.zhiye.service.cloud.CloudService.schemaTypeIncompatibleException(ver.number(), incompat);
                }
            }
            explicitEmptySchema = !app.isService() && !submittedCloudEnabled;
            AccessService.Access parsed = releaseSnapshots.parseAccessFromSnapshot(submittedSnapNode);
            effectiveAccess = parsed != null ? parsed : accessService.get(appId);
            Map<String, JsonNode> parsedPols = releaseSnapshots.parseTablePoliciesFromSnapshot(submittedSnapNode);
            if (!parsedPols.isEmpty()) effectivePolicies = parsedPols;
            effectiveManifest = Json.M.convertValue(submittedSnapNode, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } else {
            if (!app.isService() && cloudService != null && cloudService.isOn(appId)) {
                List<Map<String, Object>> incompat = cloudService.checkSchemaTypeCompatibility(appId, versionId);
                if (!incompat.isEmpty()) {
                    throw com.tcl.csot.zhiye.service.cloud.CloudService.schemaTypeIncompatibleException(ver.number(), incompat);
                }
            }
            effectiveAccess = accessService.get(appId);
            effectiveManifest = releaseSnapshots != null ? releaseSnapshots.buildReleaseManifest(app, ver, effectiveAccess) : Map.of();
            // 显式锁定与已校验指纹一致的具体表策略，避免 publishApproved 再次回读变化中的草稿表策略
            if (releaseSnapshots != null && !effectiveManifest.isEmpty()) {
                JsonNode effNode = Json.M.valueToTree(effectiveManifest);
                String lockedFp = Objects.toString(effectiveManifest.get("configFingerprint"), "");
                if (!expFp.isEmpty() && !lockedFp.isEmpty() && !lockedFp.equals(expFp)) {
                    throw new ApiException(HttpStatus.CONFLICT, "REVIEW_CONFIG_DRIFT",
                            "配置在审批提交瞬间再次发生变化，请刷新审核单重新确认最新差异。");
                }
                Map<String, JsonNode> lockedPols = releaseSnapshots.parseTablePoliciesFromSnapshot(effNode);
                if (!lockedPols.isEmpty()) effectivePolicies = lockedPols;
            }
        }

        String cleanComment = comment == null ? "" : comment.trim();
        if (cleanComment.length() > 1000) cleanComment = cleanComment.substring(0, 1000);
        String releaseNote = "审批通过上线" + (hasDrift ? ("submitted".equals(mode) ? "（按提审快照生效）" : "（已确认按最新配置生效）") : "");
        return new PreparedApproval(existing, ws, appId, versionId, app, ver, hasDrift, useSubmitted,
                explicitEmptySchema, effectiveAccess, effectivePolicies, effectiveManifest, cleanComment, releaseNote);
    }

    private void writeApproveAudit(String actor, String reqId, PreparedApproval prep, String siteUrl,
                                   Object releaseSnapshotId, Object autoBackup) {
        Map<String, Object> auditDetail = new LinkedHashMap<>();
        auditDetail.put("appId", prep.appId());
        auditDetail.put("appName", Objects.toString(prep.existing().get("appName"), ""));
        auditDetail.put("department", Objects.toString(prep.existing().get("department"), ""));
        auditDetail.put("versionId", prep.versionId());
        auditDetail.put("siteUrl", siteUrl);
        auditDetail.put("accessLevel", prep.effectiveAccess().level());
        auditDetail.put("accessMembers", prep.effectiveAccess().members());
        auditDetail.put("driftDetected", prep.hasDrift());
        auditDetail.put("applyMode", prep.useSubmitted() ? "submitted" : "current");
        if (releaseSnapshotId != null) auditDetail.put("releaseSnapshotId", releaseSnapshotId);
        if (autoBackup != null) auditDetail.put("autoBackup", autoBackup);
        auditDetail.put("comment", prep.cleanComment());
        audit(actor, "PUBLISH_APPROVE", "publish_request", reqId, auditDetail);
    }

    private Map<String, Object> finalizeApproveResponse(String reqId, String actor, PreparedApproval prep, Map<String, Object> pubRes) {
        String siteUrl = Objects.toString(pubRes.get("siteUrl"), "");
        Object autoBackup = pubRes.get("autoBackup");
        Object releaseSnapshotId = pubRes.get("releaseSnapshotId");
        if (platformLogs != null) {
            Map<String, Object> logMeta = new LinkedHashMap<>();
            logMeta.put("requestId", reqId);
            logMeta.put("actor", actor);
            logMeta.put("siteUrl", siteUrl);
            logMeta.put("versionId", prep.versionId());
            logMeta.put("driftDetected", prep.hasDrift());
            logMeta.put("applyMode", prep.useSubmitted() ? "submitted" : "current");
            if (autoBackup != null) logMeta.put("autoBackup", autoBackup);
            platformLogs.info("lifecycle", "APP_PUBLISH", prep.ws(), null, prep.appId(), null,
                    "管理员审核通过并正式发布（" + prep.existing().get("appName") + " V" + prep.existing().get("versionNumber") + " → " + siteUrl + "）",
                    null, logMeta);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("request", getById(reqId));
        out.put("siteUrl", siteUrl);
        out.put("versionId", prep.versionId());
        out.put("releaseSnapshotId", releaseSnapshotId);
        out.put("autoBackup", autoBackup);
        out.put("applyMode", prep.useSubmitted() ? "submitted" : "current");
        return out;
    }

    /** 管理员驳回发布申请（行锁防并发覆盖；必须说明原因，不影响原有线上状态）。 */
    @Transactional
    public Map<String, Object> adminReject(String reqId, String comment, String actor) {
        String cleanComment = comment == null ? "" : comment.trim();
        if (cleanComment.isEmpty()) {
            throw ApiException.validation("请填写驳回原因，便于申请人按意见修改后重新提交");
        }
        if (cleanComment.length() > 1000) cleanComment = cleanComment.substring(0, 1000);

        Map<String, Object> existing = jdbc.sql("select * from publish_request where id = ? for update").param(reqId)
                .query((rs, i) -> mapRequest(rs)).optional()
                .orElseThrow(() -> ApiException.notFound("发布审核申请"));
        if (!"pending".equals(existing.get("status"))) {
            String by = Objects.toString(existing.get("reviewerActor"), "").trim();
            throw ApiException.conflict("ALREADY_REVIEWED",
                    "该发布申请已" + (by.isEmpty() ? "" : "由「" + by + "」") + "处理完成（当前状态："
                            + reviewStatusLabel(existing.get("status")) + "），无法再驳回。");
        }

        int updated = jdbc.sql("""
                update publish_request
                set status = 'rejected', reviewer_actor = ?, review_comment = ?, reviewed_at = now(), updated_at = now()
                where id = ? and status = 'pending'
                """).params(actor, cleanComment, reqId).update();
        if (updated != 1) {
            throw ApiException.conflict("ALREADY_REVIEWED", "该发布申请已被其他管理员处理，请刷新列表查看最终结果。");
        }

        String ws = String.valueOf(existing.get("workspaceId"));
        String appId = String.valueOf(existing.get("appId"));
        audit(actor, "PUBLISH_REJECT", "publish_request", reqId, Map.of(
                "appId", appId,
                "appName", Objects.toString(existing.get("appName"), ""),
                "department", Objects.toString(existing.get("department"), ""),
                "comment", cleanComment));

        if (platformLogs != null) {
            platformLogs.warn("lifecycle", "PUBLISH_REVIEW_REJECT", ws, null, appId, null,
                    null, null,
                    "管理员驳回发布申请（" + existing.get("appName") + " V" + existing.get("versionNumber") + "）：" + cleanComment,
                    null, Map.of("requestId", reqId, "actor", actor, "comment", cleanComment));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("request", getById(reqId));
        return out;
    }

    private Map<String, Object> getById(String id) {
        Map<String, Object> m = jdbc.sql("select * from publish_request where id = ?").param(id)
                .query((rs, i) -> mapRequest(rs)).optional()
                .orElseThrow(() -> ApiException.notFound("发布审核申请"));
        enrichAccessMembers(List.of(m));
        return m;
    }

    /**
     * 为发布审核单补充「指定人员 / 管理员 / RBAC / 差异与漂移」完整信息：
     * - 严格保留提审时的快照（submittedSnapshot / form_json），绝不再悄悄覆盖为最新草稿；
     * - 对 pending 审核单单独计算 configDrift，明示提审后发生的所有访问范围/权限/版本变化，供审批人二次确认；
     * - 批量反查 app_user 与 platform_login_allowlist，无 N+1 查询，并标记非平台白名单的「仅应用访客」员工。
     */
    @SuppressWarnings("unchecked")
    private void enrichAccessMembers(List<Map<String, Object>> items) {
        if (items == null || items.isEmpty()) return;
        Set<String> needLiveAppIds = new LinkedHashSet<>();
        Set<String> allAppIds = new LinkedHashSet<>();
        for (Map<String, Object> it : items) {
            String appId = Objects.toString(it.get("appId"), "");
            if (!appId.isBlank()) {
                allAppIds.add(appId);
                boolean hasSnap = Boolean.TRUE.equals(it.get("_hasAccessSnapshot")) || it.get("submittedSnapshot") != null;
                if (!hasSnap) needLiveAppIds.add(appId);
            }
        }
        Map<String, AccessService.Access> liveAccessByApp = new HashMap<>();
        if (!needLiveAppIds.isEmpty()) {
            jdbc.sql("select app_id, level, members, admins from app_site_access where app_id in (:ids)")
                    .param("ids", List.copyOf(needLiveAppIds))
                    .query(rs -> {
                        String aid = rs.getString("app_id");
                        List<String> m = Json.read(rs.getString("members"), new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
                        List<String> a = Json.read(rs.getString("admins"), new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
                        liveAccessByApp.put(aid, new AccessService.Access(rs.getString("level"), m == null ? List.of() : m, a == null ? List.of() : a));
                    });
        }
        Map<String, Map<String, Object>> authorByApp = new HashMap<>();
        if (!allAppIds.isEmpty()) {
            jdbc.sql("""
                    select a.id as app_id, u.login_name, u.real_name
                    from app a
                    join workspace w on w.id = a.workspace_id
                    join app_user u on u.id = w.owner_user_id
                    where a.id in (:ids)
                    """).param("ids", List.copyOf(allAppIds)).query(rs -> {
                String login = rs.getString("login_name");
                if (login != null && !login.isBlank()) {
                    Map<String, Object> au = new LinkedHashMap<>();
                    au.put("loginName", login);
                    au.put("realName", rs.getString("real_name"));
                    authorByApp.put(rs.getString("app_id"), au);
                }
            });
        }

        Set<String> allLowerLogins = new LinkedHashSet<>();
        for (Map<String, Object> it : items) {
            String appId = Objects.toString(it.get("appId"), "");
            boolean pending = "pending".equals(it.get("status"));
            boolean hasSnap = Boolean.TRUE.equals(it.get("_hasAccessSnapshot"));
            JsonNode subSnap = it.get("submittedSnapshot") instanceof JsonNode sn ? sn : null;
            JsonNode effSnap = it.get("effectiveSnapshot") instanceof JsonNode en ? en : null;
            JsonNode displaySnap = (!pending && effSnap != null) ? effSnap : subSnap;

            List<String> members;
            List<String> admins;
            if (displaySnap != null && displaySnap.has("access")) {
                JsonNode accN = displaySnap.get("access");
                members = jsonStringList(accN.get("members"));
                admins = jsonStringList(accN.get("admins"));
                if (accN.has("rbac")) it.put("accessRbac", accN.get("rbac"));
                if (displaySnap.has("declaredMenus")) it.put("accessDeclaredMenus", displaySnap.get("declaredMenus"));
                if (displaySnap.has("diffVsLive")) it.put("diffVsLive", displaySnap.get("diffVsLive"));
                if (displaySnap.has("verifySummary")) it.put("verifySummary", displaySnap.get("verifySummary"));
            } else if (hasSnap) {
                members = stringList(it.get("_snapshotMembers"));
                admins = stringList(it.get("_snapshotAdmins"));
            } else {
                AccessService.Access live = liveAccessByApp.get(appId);
                if (live != null) {
                    members = live.members();
                    admins = live.admins();
                } else {
                    members = stringList(it.get("_snapshotMembers"));
                    admins = stringList(it.get("_snapshotAdmins"));
                }
            }

            // 对待审核单计算提审后是否发生配置漂移（绝不静默覆盖提审快照）
            if (pending && releaseSnapshots != null && !appId.isBlank()) {
                apps.findById(appId).ifPresent(appRow -> {
                    String verId = Objects.toString(it.get("versionId"), "");
                    int verNum = it.get("versionNumber") instanceof Number n ? n.intValue() : 0;
                    String fp = Objects.toString(it.get("configFingerprint"), "");
                    Map<String, Object> drift = releaseSnapshots.computeDrift(appRow, verId, verNum, subSnap, fp);
                    it.put("configDrift", drift);
                    if (drift.get("currentDraftAccess") instanceof Map<?, ?> cda) {
                        for (String l : stringList(cda.get("members"))) allLowerLogins.add(l.toLowerCase(Locale.ROOT));
                        for (String l : stringList(cda.get("admins"))) allLowerLogins.add(l.toLowerCase(Locale.ROOT));
                    }
                });
            }

            it.put("accessMembers", members);
            it.put("accessAdmins", admins);
            it.put("accessAuthor", authorByApp.get(appId));
            it.remove("_hasAccessSnapshot");
            it.remove("_snapshotMembers");
            it.remove("_snapshotAdmins");
            for (String l : members) allLowerLogins.add(l.toLowerCase(Locale.ROOT));
            for (String l : admins) allLowerLogins.add(l.toLowerCase(Locale.ROOT));
        }

        boolean allowlistActive = authProps != null && authProps.ssoEnabled() && authProps.loginAllowlistEnabled();
        Map<String, String> realNameByLower = new HashMap<>();
        Set<String> adminUserLowers = new HashSet<>();
        Set<String> allowlistedLowers = new HashSet<>();
        if (!allLowerLogins.isEmpty()) {
            List<String> lowers = List.copyOf(allLowerLogins);
            jdbc.sql("select lower(login_name) as k, real_name, role from app_user where lower(login_name) in (:logins)")
                    .param("logins", lowers).query(rs -> {
                String k = rs.getString("k");
                String rn = rs.getString("real_name");
                if (rn != null && !rn.isBlank()) realNameByLower.put(k, rn);
                if ("admin".equals(rs.getString("role"))) adminUserLowers.add(k);
            });
            jdbc.sql("select lower(login_name) as k, real_name, enabled from platform_login_allowlist where lower(login_name) in (:logins)")
                    .param("logins", lowers).query(rs -> {
                String k = rs.getString("k");
                String rn = rs.getString("real_name");
                if (rn != null && !rn.isBlank()) realNameByLower.putIfAbsent(k, rn);
                if (rs.getBoolean("enabled")) allowlistedLowers.add(k);
            });
        }

        for (Map<String, Object> it : items) {
            it.put("accessMemberDetails", buildMemberDetails(stringList(it.get("accessMembers")), realNameByLower, allowlistActive, allowlistedLowers, adminUserLowers));
            it.put("accessAdminDetails", buildMemberDetails(stringList(it.get("accessAdmins")), realNameByLower, allowlistActive, allowlistedLowers, adminUserLowers));
            if (it.get("configDrift") instanceof Map<?, ?> rawDrift && rawDrift.get("currentDraftAccess") instanceof Map<?, ?> cda) {
                Map<String, Object> driftMap = (Map<String, Object>) rawDrift;
                driftMap.put("currentDraftMemberDetails", buildMemberDetails(stringList(cda.get("members")), realNameByLower, allowlistActive, allowlistedLowers, adminUserLowers));
                driftMap.put("currentDraftAdminDetails", buildMemberDetails(stringList(cda.get("admins")), realNameByLower, allowlistActive, allowlistedLowers, adminUserLowers));
            }
        }
    }

    private List<Map<String, Object>> buildMemberDetails(List<String> logins, Map<String, String> realNameByLower,
                                                         boolean allowlistActive, Set<String> allowlistedLowers, Set<String> adminUserLowers) {
        if (logins == null || logins.isEmpty()) return List.of();
        List<Map<String, Object>> out = new ArrayList<>(logins.size());
        for (String login : logins) {
            String lower = login.toLowerCase(Locale.ROOT);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("loginName", login);
            String rn = realNameByLower.get(lower);
            d.put("realName", rn != null && !rn.isBlank() ? rn : null);
            if (allowlistActive) {
                boolean allowed = allowlistedLowers.contains(lower)
                        || adminUserLowers.contains(lower)
                        || (adminAuth != null && adminAuth.isAllowlistedLogin(login));
                d.put("inPlatformAllowlist", allowed);
            }
            out.add(d);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object obj) {
        if (!(obj instanceof List<?> raw) || raw.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(raw.size());
        for (Object x : raw) {
            if (x != null && !String.valueOf(x).isBlank()) out.add(String.valueOf(x));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static String memberSearchText(Map<String, Object> item) {
        StringBuilder sb = new StringBuilder();
        for (String m : stringList(item.get("accessMembers"))) sb.append(' ').append(m);
        for (String a : stringList(item.get("accessAdmins"))) sb.append(' ').append(a);
        Object details = item.get("accessMemberDetails");
        if (details instanceof List<?> list) {
            for (Object d : list) {
                if (d instanceof Map<?, ?> dm && dm.get("realName") != null) sb.append(' ').append(dm.get("realName"));
            }
        }
        return sb.toString();
    }

    private Map<String, Object> buildDefaults(AppRow app, Map<String, Object> latest, SsoUser user) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("appName", latest != null && nonBlank(latest.get("appName")) ? latest.get("appName") : app.name());
        d.put("department", latest != null ? Objects.toString(latest.get("department"), "") : "");
        d.put("businessBg", latest != null ? Objects.toString(latest.get("businessBg"), "") : "");
        d.put("painPoints", latest != null ? Objects.toString(latest.get("painPoints"), "") : "");
        d.put("solution", latest != null ? Objects.toString(latest.get("solution"), "") : "");
        d.put("expectedBenefit", latest != null ? Objects.toString(latest.get("expectedBenefit"), "") : "");
        d.put("targetUsers", latest != null && nonBlank(latest.get("targetUsers")) ? latest.get("targetUsers") : "个人使用");
        d.put("deployMode", latest != null && nonBlank(latest.get("deployMode")) ? latest.get("deployMode") : "托管部署");
        String defaultContact = userDisplayName(user);
        d.put("contacts", latest != null && nonBlank(latest.get("contacts")) ? latest.get("contacts") : defaultContact);
        String defaultDate = LocalDate.now().plusYears(1).toString();
        d.put("expectedUntil", latest != null && nonBlank(latest.get("expectedUntil")) ? latest.get("expectedUntil") : defaultDate);
        d.put("techAndData", latest != null ? Objects.toString(latest.get("techAndData"), "") : "");
        d.put("suggestedTechAndData", buildSuggestedTechAndData(app));
        return d;
    }

    private String buildSuggestedTechAndData(AppRow app) {
        List<String> parts = new ArrayList<>();
        parts.add("应用形态：" + app.type() + "（" + (app.framework() != null && !app.framework().isBlank() ? app.framework() : app.projectKind()) + "）");
        if (app.isService()) {
            Boolean pgOn = jdbc.sql("select pg_enabled from app_service where app_id = ?").param(app.id())
                    .query(Boolean.class).optional().orElse(false);
            parts.add("运行与存储：单体容器/隔离进程托管" + (Boolean.TRUE.equals(pgOn) ? " + 独立托管 PostgreSQL Schema" : " + /data 本地持久化"));
        } else {
            Boolean cloudOn = jdbc.sql("select exists(select 1 from app_cloud where app_id = ? and status = 'on')")
                    .param(app.id()).query(Boolean.class).single();
            parts.add("运行与存储：静态前端站点" + (Boolean.TRUE.equals(cloudOn) ? " + 平台云数据库与 Deno 云函数" : "（无后端数据库）"));
        }
        List<String> dsNames = jdbc.sql("""
                select ds.name from app_data_source ads
                join data_source ds on ds.id = ads.source_id
                where ads.app_id = ?
                """).param(app.id()).query(String.class).list();
        if (!dsNames.isEmpty()) {
            parts.add("已绑定数据源：" + String.join("、", dsNames));
        }
        return String.join("\n", parts);
    }

    private static String userDisplayName(SsoUser user) {
        if (user == null) return "";
        if (user.realName() != null && !user.realName().isBlank()) return user.realName();
        return user.loginName() == null ? "" : user.loginName();
    }

    private String resolveSubmitterName(SsoUser user, String ws, String fallbackContacts) {
        String uName = userDisplayName(user);
        if (!uName.isBlank()) return uName;
        Optional<String> owner = jdbc.sql("""
                select coalesce(nullif(u.real_name,''), nullif(u.login_name,''))
                from workspace w join app_user u on u.id = w.owner_user_id
                where w.id = ?
                """).param(ws).query(String.class).optional();
        return owner.filter(s -> !s.isBlank()).orElse(fallbackContacts);
    }

    private static Map<String, Object> mapRequest(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("appId", rs.getString("app_id"));
        m.put("workspaceId", rs.getString("workspace_id"));
        m.put("versionId", rs.getString("version_id"));
        m.put("versionNumber", rs.getInt("version_number"));
        m.put("accessLevel", rs.getString("access_level"));
        m.put("status", rs.getString("status"));
        m.put("appName", rs.getString("app_name"));
        m.put("department", rs.getString("department"));
        m.put("businessBg", rs.getString("business_bg"));
        m.put("painPoints", rs.getString("pain_points"));
        m.put("solution", rs.getString("solution"));
        m.put("expectedBenefit", rs.getString("expected_benefit"));
        m.put("targetUsers", rs.getString("target_users"));
        m.put("deployMode", rs.getString("deploy_mode"));
        m.put("contacts", rs.getString("contacts"));
        m.put("expectedUntil", rs.getString("expected_until"));
        m.put("techAndData", rs.getString("tech_and_data"));
        m.put("submitterId", rs.getString("submitter_id"));
        m.put("submitterName", rs.getString("submitter_name"));
        m.put("reviewerActor", rs.getString("reviewer_actor"));
        m.put("reviewComment", rs.getString("review_comment"));
        m.put("reviewedAt", Db.iso(Db.ts(rs, "reviewed_at")));
        m.put("publishedSiteUrl", rs.getString("published_site_url"));
        m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
        m.put("updatedAt", Db.iso(Db.ts(rs, "updated_at")));
        String formJson = rs.getString("form_json");
        if (formJson != null && !formJson.isBlank()) {
            try {
                JsonNode fj = Json.M.readTree(formJson);
                if (fj != null && fj.has("accessMembers")) {
                    m.put("_hasAccessSnapshot", true);
                    m.put("_snapshotMembers", jsonStringList(fj.get("accessMembers")));
                    m.put("_snapshotAdmins", jsonStringList(fj.get("accessAdmins")));
                }
            } catch (Exception ignored) { }
        }
        try {
            String subSnap = rs.getString("submitted_snapshot");
            if (subSnap != null && !subSnap.isBlank()) m.put("submittedSnapshot", Json.M.readTree(subSnap));
            String effSnap = rs.getString("effective_snapshot");
            if (effSnap != null && !effSnap.isBlank()) m.put("effectiveSnapshot", Json.M.readTree(effSnap));
            String fp = rs.getString("config_fingerprint");
            if (fp != null && !fp.isBlank()) m.put("configFingerprint", fp);
        } catch (Exception ignored) { }
        return m;
    }

    private static List<String> jsonStringList(JsonNode arr) {
        if (arr == null || !arr.isArray() || arr.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(arr.size());
        for (JsonNode n : arr) {
            if (n.isTextual() && !n.asText().isBlank()) out.add(n.asText());
        }
        return out;
    }

    private static String requireField(JsonNode form, String key, String label, int maxLen) {
        String v = form == null ? "" : form.path(key).asText("").trim();
        if (v.isEmpty()) throw ApiException.validation("请填写必填项「" + label + "」");
        if (v.length() > maxLen) throw ApiException.validation("「" + label + "」最多 " + maxLen + " 字");
        return v;
    }

    private static String optField(JsonNode form, String key, int maxLen) {
        String v = form == null ? "" : form.path(key).asText("").trim();
        if (v.length() > maxLen) throw ApiException.validation("选填说明内容过长（最多 " + maxLen + " 字）");
        return v;
    }

    private static String requireDate(JsonNode form, String key, String label) {
        String v = form == null ? "" : form.path(key).asText("").trim();
        if (v.isEmpty()) throw ApiException.validation("请选择必填项「" + label + "」");
        try {
            return LocalDate.parse(v).toString();
        } catch (DateTimeParseException e) {
            throw ApiException.validation("「" + label + "」日期格式无效，请使用 YYYY-MM-DD");
        }
    }

    private static boolean nonBlank(Object v) {
        return v != null && !String.valueOf(v).isBlank();
    }

    private void audit(String actor, String action, String targetType, String targetId, Map<String, Object> detail) {
        jdbc.sql("""
                insert into admin_audit_log (id, actor, action, target_type, target_id, detail)
                values (?, ?, ?, ?, ?, ?::jsonb)
                """).params(Ids.newId("aud"), actor, action, targetType, targetId, Json.write(detail == null ? Map.of() : detail)).update();
    }
}
