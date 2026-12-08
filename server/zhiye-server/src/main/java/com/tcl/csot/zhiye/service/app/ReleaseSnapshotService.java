package com.tcl.csot.zhiye.service.app;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.entity.TaskRow;
import com.tcl.csot.zhiye.entity.VersionRow;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.TaskRepository;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.service.cloud.AccessService;
import com.tcl.csot.zhiye.service.cloud.CloudPolicy;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.util.Db;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * 线上发布快照、版本权限/数据影响评估与配置漂移对比服务：
 * - 每次发布上线、审批生效或线上回退时写入一条不可变 app_release_snapshot；
 * - 为提审单、审批抽屉、线上切回旧版提供统一的代码版本、访问范围、权限变化、数据影响与验证结果视图。
 */
@Service
public class ReleaseSnapshotService {
    private static final Map<String, String> ACCESS_LABELS = Map.of(
            "public", "内网公开",
            "login", "员工登录",
            "members", "指定人员"
    );

    public record ReleaseSnapshot(
            String id,
            String appId,
            String versionId,
            int versionNumber,
            AccessService.Access access,
            Map<String, Map<String, String>> tableSchemas,
            Map<String, JsonNode> tablePolicies,
            String source,
            String actor,
            String note,
            String createdAt
    ) {}

    private final JdbcClient jdbc;
    private final AppRepository apps;
    private final VersionRepository versions;
    private final TaskRepository tasks;
    private final CloudService cloud;
    private final AccessService accessService;

    public ReleaseSnapshotService(JdbcClient jdbc, AppRepository apps, VersionRepository versions,
                                  TaskRepository tasks, CloudService cloud, AccessService accessService) {
        this.jdbc = jdbc;
        this.apps = apps;
        this.versions = versions;
        this.tasks = tasks;
        this.cloud = cloud;
        this.accessService = accessService;
    }

    /** 写入一条不可变线上发布快照（含自动备份结果） */
    public String record(String appId, VersionRow version, AccessService.Access access,
                         CloudService.PublishedSchemaSnapshot schemaSnap, String source, String actor, String note) {
        return record(appId, version, access, schemaSnap, source, actor, note, null);
    }

    public String record(String appId, VersionRow version, AccessService.Access access,
                         CloudService.PublishedSchemaSnapshot schemaSnap, String source, String actor, String note,
                         com.tcl.csot.zhiye.service.cloud.CloudDataSnapshotService.AutoBackupOutcome backup) {
        AccessService.Access acc = access == null ? accessService.get(appId) : access;
        Map<String, Map<String, String>> schemas = schemaSnap == null ? Map.of() : schemaSnap.schemas();
        Map<String, JsonNode> policies = schemaSnap == null ? Map.of() : schemaSnap.policies();
        String backupStatus = backup == null ? "not_applicable" : backup.status();
        String backupSnapId = backup == null ? null : backup.snapshotId();
        String backupDetailJson = backup == null ? null : Json.write(backup.toMap());
        String id = Ids.newId("rel");
        jdbc.sql("""
                insert into app_release_snapshot (
                    id, app_id, version_id, version_number,
                    access_level, access_members, access_admins, rbac_config,
                    table_schemas, table_policies, source, actor, note,
                    backup_status, backup_snapshot_id, backup_detail
                ) values (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?, ?, ?, ?, ?::jsonb)
                """).params(
                id, appId, version.id(), version.number(),
                acc.level(), Json.write(acc.members()), Json.write(acc.admins()), Json.write(acc.rbac()),
                Json.write(schemas), Json.write(policies),
                source == null ? "publish" : source, actor, note,
                backupStatus, backupSnapId, backupDetailJson
        ).update();
        return id;
    }

    /** 查找某个版本最近一次正式上线时的不可变快照（供「将线上切回旧版」恢复该版本当时的权限与表策略） */
    public Optional<ReleaseSnapshot> latestForVersion(String appId, String versionId) {
        if (appId == null || versionId == null || versionId.isBlank()) return Optional.empty();
        return jdbc.sql("""
                select * from app_release_snapshot
                where app_id = ? and version_id = ?
                order by created_at desc
                limit 1
                """).params(appId, versionId).query((rs, i) -> mapSnapshot(rs)).optional();
    }

    /** 某应用所有曾上线过的版本 ID 集合（用于版本列表标记「曾上线 / 可直接切回线上」） */
    public Set<String> previouslyPublishedVersionIds(String appId) {
        if (appId == null || appId.isBlank()) return Set.of();
        LinkedHashSet<String> set = new LinkedHashSet<>(jdbc.sql("""
                select distinct version_id from app_release_snapshot where app_id = ?
                union
                select distinct version_id from deployment where app_id = ?
                """).params(appId, appId).query(String.class).list());
        return set;
    }

    public List<Map<String, Object>> history(String appId) {
        return jdbc.sql("""
                select id, app_id, version_id, version_number, access_level, source, actor, note,
                       backup_status, backup_snapshot_id, backup_detail, created_at
                from app_release_snapshot
                where app_id = ?
                order by created_at desc
                limit 30
                """).param(appId).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("versionId", rs.getString("version_id"));
            m.put("versionNumber", rs.getInt("version_number"));
            m.put("accessLevel", rs.getString("access_level"));
            String src = rs.getString("source");
            m.put("source", src);
            m.put("actionKind", src);
            m.put("triggerKind", "rollback".equals(src) ? "pre_rollback" : "pre_publish");
            m.put("actor", rs.getString("actor"));
            m.put("note", rs.getString("note"));
            m.put("backupStatus", rs.getString("backup_status"));
            m.put("backupSnapshotId", rs.getString("backup_snapshot_id"));
            String bd = rs.getString("backup_detail");
            m.put("backupDetail", bd == null ? null : Json.read(bd));
            m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
            return m;
        }).list();
    }

    private ReleaseSnapshot mapSnapshot(java.sql.ResultSet rs) throws java.sql.SQLException {
        AccessService.Access acc = new AccessService.Access(
                rs.getString("access_level"),
                Json.read(rs.getString("access_members"), new TypeReference<List<String>>() {}),
                Json.read(rs.getString("access_admins"), new TypeReference<List<String>>() {}),
                AccessService.parseRbacNode(Json.read(rs.getString("rbac_config")))
        );
        Map<String, Map<String, String>> schemas = new LinkedHashMap<>();
        JsonNode sNode = Json.read(rs.getString("table_schemas"));
        if (sNode != null && sNode.isObject()) {
            sNode.fields().forEachRemaining(e -> {
                Map<String, String> cols = new LinkedHashMap<>();
                if (e.getValue().isObject()) {
                    e.getValue().fields().forEachRemaining(ce -> cols.put(ce.getKey(), ce.getValue().asText()));
                }
                schemas.put(e.getKey(), cols);
            });
        }
        Map<String, JsonNode> policies = new LinkedHashMap<>();
        JsonNode pNode = Json.read(rs.getString("table_policies"));
        if (pNode != null && pNode.isObject()) {
            pNode.fields().forEachRemaining(e -> policies.put(e.getKey(), e.getValue()));
        }
        return new ReleaseSnapshot(
                rs.getString("id"),
                rs.getString("app_id"),
                rs.getString("version_id"),
                rs.getInt("version_number"),
                acc,
                schemas,
                policies,
                rs.getString("source"),
                rs.getString("actor"),
                rs.getString("note"),
                Db.iso(Db.ts(rs, "created_at"))
        );
    }

    /**
     * 构造某候选版本提审/发布快照（含代码版本、访问范围、菜单/角色、云表结构与策略、与线上差异、数据影响、验证结果与配置指纹）。
     */
    public Map<String, Object> buildReleaseManifest(AppRow app, VersionRow targetVersion, AccessService.Access candidateAccess) {
        AccessService.Access acc = candidateAccess == null ? accessService.get(app.id()) : candidateAccess;
        CloudPolicy.ParsedPolicies declared = cloud.readPoliciesMeta(app.id(), targetVersion.id());
        CloudService.PublishedSchemaSnapshot targetSchema = cloud.inspectVersionSchemaSnapshot(app.id(), targetVersion.id());

        VersionRow liveVer = app.publishedVersionId() == null ? null : versions.find(app.publishedVersionId()).orElse(null);
        boolean isUpgrade = liveVer != null;
        AccessService.Access liveAccess = isUpgrade ? accessService.getPublished(app.id()) : null;
        CloudService.PublishedSchemaSnapshot liveSchema = isUpgrade
                ? cloud.readPublishedSchemaSnapshot(app.id())
                : CloudService.PublishedSchemaSnapshot.EMPTY;

        boolean cloudEnabled = !app.isService() && cloud.isOn(app.id());
        List<String> physicalTables = cloudEnabled
                ? new ArrayList<>(cloud.inspectPhysicalTables(app.id()).keySet())
                : List.of();
        List<Map<String, Object>> currentSchemaIncompatibilities = cloudEnabled
                ? cloud.checkSchemaTypeCompatibility(app.id(), targetVersion.id())
                : List.of();
        boolean currentSchemaIncompatible = !currentSchemaIncompatibilities.isEmpty();
        Map<String, Long> rowCounts = cloudEnabled ? cloud.rowCounts(cloud.forSite(app.id())) : Map.of();
        Map<String, Object> diffVsLive = computeDiff(
                liveVer, liveAccess, liveSchema,
                targetVersion, acc, targetSchema, rowCounts
        );
        Map<String, Object> verifySummary = extractVerifySummary(targetVersion);
        String fingerprint = computeConfigFingerprint(targetVersion.id(), acc, targetSchema.schemas(), targetSchema.policies());

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("versionId", targetVersion.id());
        manifest.put("versionNumber", targetVersion.number());
        manifest.put("versionTitle", targetVersion.title());
        manifest.put("gitCommit", targetVersion.gitCommit());
        manifest.put("previousPublishedVersionId", liveVer == null ? null : liveVer.id());
        manifest.put("previousPublishedVersionNumber", liveVer == null ? null : liveVer.number());
        manifest.put("isUpgrade", isUpgrade);
        manifest.put("cloudEnabled", cloudEnabled);
        manifest.put("physicalTables", physicalTables);
        manifest.put("currentSchemaIncompatible", currentSchemaIncompatible);
        manifest.put("currentSchemaIncompatibilities", currentSchemaIncompatibilities);
        manifest.put("canApplyCurrent", !currentSchemaIncompatible);
        manifest.put("access", accessToMap(acc));
        manifest.put("declaredMenus", declared.menus());
        manifest.put("declaredRoles", declared.roles());
        manifest.put("tableSchemas", targetSchema.schemas());
        manifest.put("tablePolicies", targetSchema.policies());
        manifest.put("rowCounts", rowCounts);
        manifest.put("diffVsLive", diffVsLive);
        manifest.put("verifySummary", verifySummary);
        manifest.put("configFingerprint", fingerprint);
        manifest.put("legacyReconcileAudit", isUpgrade ? cloud.readPublishedReconcileAudit(app.id()) : null);
        return manifest;
    }

    /** 计算两个版本/配置之间的访问、权限、表结构和数据影响差异 */
    public Map<String, Object> computeDiff(VersionRow fromVer, AccessService.Access fromAcc, CloudService.PublishedSchemaSnapshot fromSchema,
                                           VersionRow toVer, AccessService.Access toAcc, CloudService.PublishedSchemaSnapshot toSchema,
                                           Map<String, Long> rowCounts) {
        boolean isUpgrade = fromVer != null;
        List<Map<String, Object>> accessChanges = new ArrayList<>();
        List<Map<String, Object>> permissionChanges = new ArrayList<>();
        List<Map<String, Object>> schemaChanges = new ArrayList<>();

        if (isUpgrade && fromAcc != null && toAcc != null) {
            if (!Objects.equals(fromAcc.level(), toAcc.level())) {
                accessChanges.add(changeItem("access_level", "访问级别变更",
                        accessLabel(fromAcc.level()), accessLabel(toAcc.level())));
            }
            diffLoginSet("指定访问成员", "access_members", fromAcc.members(), toAcc.members(), accessChanges);
            diffLoginSet("应用管理员", "access_admins", fromAcc.admins(), toAcc.admins(), accessChanges);
            diffRbac(fromAcc.rbac(), toAcc.rbac(), permissionChanges);
        } else if (toAcc != null) {
            accessChanges.add(changeItem("access_initial", "首次发布访问范围", "未发布",
                    accessLabel(toAcc.level()) + ("members".equals(toAcc.level()) ? "（" + toAcc.members().size() + " 人）" : "")));
        }

        Map<String, Map<String, String>> oldSchemas = fromSchema == null ? Map.of() : fromSchema.schemas();
        Map<String, Map<String, String>> newSchemas = toSchema == null ? Map.of() : toSchema.schemas();
        Map<String, JsonNode> oldPolicies = fromSchema == null ? Map.of() : fromSchema.policies();
        Map<String, JsonNode> newPolicies = toSchema == null ? Map.of() : toSchema.policies();

        int addedTableCount = 0;
        int addedColCount = 0;
        int tightenedRuleCount = 0;

        for (var e : newSchemas.entrySet()) {
            String tbl = e.getKey();
            Map<String, String> newCols = e.getValue();
            Map<String, String> oldCols = oldSchemas.get(tbl);
            if (oldCols == null) {
                if (isUpgrade) {
                    addedTableCount++;
                    schemaChanges.add(changeItem("table_added", "新增数据表 " + tbl, "无",
                            "新增 " + newCols.size() + " 个字段（" + String.join("、", newCols.keySet()) + "）"));
                }
            } else {
                for (var ce : newCols.entrySet()) {
                    if (!oldCols.containsKey(ce.getKey())) {
                        addedColCount++;
                        schemaChanges.add(changeItem("column_added", "表 " + tbl + " 新增字段 " + ce.getKey(),
                                "无", ce.getKey() + " (" + ce.getValue() + ")，旧记录默认为空"));
                    } else if (!Objects.equals(oldCols.get(ce.getKey()), ce.getValue())) {
                        schemaChanges.add(changeItem("column_type", "表 " + tbl + " 字段类型声明变化 " + ce.getKey(),
                                oldCols.get(ce.getKey()), ce.getValue()));
                    }
                }
                for (String oldCol : oldCols.keySet()) {
                    if (!newCols.containsKey(oldCol)) {
                        schemaChanges.add(changeItem("column_hidden", "表 " + tbl + " 移除字段声明 " + oldCol,
                                oldCol, "新版本界面不再使用（物理列与历史数据保留不删除）"));
                    }
                }
            }
            if (isUpgrade) {
                tightenedRuleCount += diffTablePolicy(tbl, oldPolicies.get(tbl), newPolicies.get(tbl), permissionChanges, schemaChanges);
            }
        }
        if (isUpgrade) {
            for (String oldTbl : oldSchemas.keySet()) {
                if (!newSchemas.containsKey(oldTbl)) {
                    schemaChanges.add(changeItem("table_removed_from_schema", "新版本不再使用表 " + oldTbl,
                            oldTbl, "历史业务表与数据保留在数据库中不被删除"));
                }
            }
        }

        long totalRows = 0L;
        List<Map<String, Object>> tableRowList = new ArrayList<>();
        for (var e : rowCounts.entrySet()) {
            long cnt = e.getValue() == null ? 0L : e.getValue();
            totalRows += cnt;
            tableRowList.add(Map.of("table", e.getKey(), "rowCount", cnt));
        }

        String impactLevel = "none";
        if (tightenedRuleCount > 0 || !permissionChanges.isEmpty()) impactLevel = "permission_or_validation_changed";
        else if (addedTableCount > 0 || addedColCount > 0) impactLevel = "additive_safe";
        else if (!accessChanges.isEmpty()) impactLevel = "access_changed";

        StringBuilder impactText = new StringBuilder();
        if (!isUpgrade) {
            if (totalRows > 0) {
                impactText.append("首次正式发布；云表当前含 ").append(totalRows).append(" 条记录（含预置/测试数据），发布后将保留并启用线上策略快照。");
            } else {
                impactText.append("首次正式发布；云表结构与权限策略将在上线后生效，之后草稿修改不再影响线上用户。");
            }
        } else {
            impactText.append("线上当前有 ").append(totalRows).append(" 条业务记录，本次升级不会删除或清空已有业务数据。");
            if (addedTableCount > 0 || addedColCount > 0) {
                impactText.append(" 新增 ").append(addedTableCount).append(" 张表 / ").append(addedColCount).append(" 个字段（可空追加，兼容已有记录）。");
            }
            if (tightenedRuleCount > 0) {
                impactText.append(" 发现 ").append(tightenedRuleCount).append(" 处字段校验收紧（如新增必填/范围规则），仅对上线后的新建和修改生效，已有记录保持完好。");
            }
            if (!permissionChanges.isEmpty()) {
                impactText.append(" 包含 ").append(permissionChanges.size()).append(" 项角色/表权限调整，请核对上方权限变化。");
            }
            if (addedTableCount == 0 && addedColCount == 0 && tightenedRuleCount == 0 && permissionChanges.isEmpty() && accessChanges.isEmpty()) {
                impactText.append(" 本次主要为页面与交互更新，表结构和权限规则无变化。");
            }
        }

        Map<String, Object> dataImpact = new LinkedHashMap<>();
        dataImpact.put("totalExistingRows", totalRows);
        dataImpact.put("tables", tableRowList);
        dataImpact.put("impactLevel", impactLevel);
        dataImpact.put("summary", impactText.toString());
        dataImpact.put("preservesExistingRows", true);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("isUpgrade", isUpgrade);
        out.put("fromVersionNumber", fromVer == null ? null : fromVer.number());
        out.put("toVersionNumber", toVer == null ? null : toVer.number());
        out.put("accessChanges", accessChanges);
        out.put("permissionChanges", permissionChanges);
        out.put("schemaChanges", schemaChanges);
        out.put("dataImpact", dataImpact);
        return out;
    }

    /** 检测提审后草稿配置是否发生漂移（访问范围、成员、管理员、RBAC、表策略、或应用已产生更新版本） */
    public Map<String, Object> computeDrift(AppRow app, String submittedVersionId, int submittedVersionNumber,
                                            JsonNode submittedSnapshotNode, String submittedFingerprint) {
        AccessService.Access liveDraftAccess = accessService.get(app.id());
        CloudService.PublishedSchemaSnapshot currentVerSchema = cloud.inspectVersionSchemaSnapshot(app.id(), submittedVersionId);
        String currentFingerprint = computeConfigFingerprint(submittedVersionId, liveDraftAccess,
                currentVerSchema.schemas(), currentVerSchema.policies());

        List<Map<String, Object>> changes = new ArrayList<>();
        AccessService.Access subAcc = parseAccessFromSnapshot(submittedSnapshotNode);
        if (subAcc != null) {
            if (!Objects.equals(subAcc.level(), liveDraftAccess.level())) {
                changes.add(driftItem("access_level", "访问级别已变更",
                        accessLabel(subAcc.level()), accessLabel(liveDraftAccess.level()), true));
            }
            diffLoginSetDrift("指定访问成员变更", "access_members", subAcc.members(), liveDraftAccess.members(), changes);
            diffLoginSetDrift("应用管理员变更", "access_admins", subAcc.admins(), liveDraftAccess.admins(), changes);
            List<Map<String, Object>> rbacDiffs = new ArrayList<>();
            diffRbac(subAcc.rbac(), liveDraftAccess.rbac(), rbacDiffs);
            for (var d : rbacDiffs) {
                changes.add(driftItem(String.valueOf(d.get("category")), String.valueOf(d.get("label")),
                        String.valueOf(d.get("before")), String.valueOf(d.get("after")), true));
            }
        }
        JsonNode subPolicies = submittedSnapshotNode == null ? null : submittedSnapshotNode.get("tablePolicies");
        if (subPolicies != null && subPolicies.isObject()) {
            Map<String, JsonNode> subPolMap = new LinkedHashMap<>();
            subPolicies.fields().forEachRemaining(e -> subPolMap.put(e.getKey(), e.getValue()));
            List<Map<String, Object>> pDiffs = new ArrayList<>();
            List<Map<String, Object>> sDiffs = new ArrayList<>();
            Set<String> allTables = new LinkedHashSet<>(subPolMap.keySet());
            allTables.addAll(currentVerSchema.policies().keySet());
            for (String tbl : allTables) {
                diffTablePolicy(tbl, subPolMap.get(tbl), currentVerSchema.policies().get(tbl), pDiffs, sDiffs);
            }
            for (var d : pDiffs) {
                changes.add(driftItem(String.valueOf(d.get("category")), String.valueOf(d.get("label")),
                        String.valueOf(d.get("before")), String.valueOf(d.get("after")), true));
            }
        }

        Map<String, Object> cloudAvail = evaluateSubmittedCloudAvailability(app, submittedVersionId, submittedSnapshotNode);
        boolean submittedCloudEnabled = Boolean.TRUE.equals(cloudAvail.get("submittedCloudEnabled"));
        boolean currentCloudEnabled = Boolean.TRUE.equals(cloudAvail.get("currentCloudEnabled"));
        boolean submittedCloudUnavailable = Boolean.TRUE.equals(cloudAvail.get("submittedCloudUnavailable"));
        @SuppressWarnings("unchecked")
        List<String> missingTables = cloudAvail.get("missingTables") instanceof List<?> ml
                ? (List<String>) ml : List.of();
        @SuppressWarnings("unchecked")
        List<String> incompatibleColumns = cloudAvail.get("incompatibleColumns") instanceof List<?> il
                ? (List<String>) il : List.of();
        List<Map<String, Object>> currentSchemaIncompatibilities = (!app.isService() && currentCloudEnabled)
                ? cloud.checkSchemaTypeCompatibility(app.id(), submittedVersionId)
                : List.of();
        boolean currentSchemaIncompatible = !currentSchemaIncompatibilities.isEmpty();
        boolean canApplyCurrent = !currentSchemaIncompatible;
        if (!app.isService() && submittedSnapshotNode != null && submittedCloudEnabled != currentCloudEnabled) {
            changes.add(driftItem("cloud_enabled", "云数据库启用状态变更",
                    submittedCloudEnabled ? "已启用" : "未启用",
                    currentCloudEnabled ? "已启用" : "未启用", true));
        }
        if (!missingTables.isEmpty()) {
            changes.add(driftItem("cloud_table_missing", "提审云表已缺失",
                    String.join("、", missingTables), "当前不可用（已关闭或被移除）", true));
        }
        if (!incompatibleColumns.isEmpty()) {
            changes.add(driftItem("cloud_column_incompatible", "提审云表物理字段类型冲突",
                    "提审声明类型", String.join("、", incompatibleColumns), true));
        } else if (currentSchemaIncompatible) {
            List<String> reasons = new ArrayList<>();
            for (Map<String, Object> it : currentSchemaIncompatibilities) {
                reasons.add(Objects.toString(it.get("reason"), it.get("table") + "." + it.get("column")));
            }
            changes.add(driftItem("current_schema_type_incompatible", "目标版本云表物理字段类型冲突",
                    "物理表列类型", String.join("、", reasons), true));
        }

        Map<String, Object> newerDraft = null;
        if (app.currentVersionId() != null && !app.currentVersionId().equals(submittedVersionId)) {
            VersionRow curVer = versions.find(app.currentVersionId()).orElse(null);
            if (curVer != null && curVer.number() != submittedVersionNumber) {
                newerDraft = Map.of("id", curVer.id(), "number", curVer.number(), "title", curVer.title());
            }
        }

        boolean hasReleaseConfigDrift = !changes.isEmpty()
                || submittedCloudUnavailable
                || currentSchemaIncompatible
                || (submittedFingerprint != null && !submittedFingerprint.isBlank() && !submittedFingerprint.equals(currentFingerprint));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hasDrift", hasReleaseConfigDrift);
        out.put("submittedFingerprint", submittedFingerprint);
        out.put("currentFingerprint", currentFingerprint);
        out.put("changes", changes);
        out.put("newerDraftVersion", newerDraft);
        out.put("currentDraftAccess", accessToMap(liveDraftAccess));
        out.put("submittedCloudEnabled", submittedCloudEnabled);
        out.put("currentCloudEnabled", currentCloudEnabled);
        out.put("submittedCloudUnavailable", submittedCloudUnavailable);
        out.put("cloudDriftReason", cloudAvail.get("cloudDriftReason"));
        out.put("missingTables", missingTables);
        out.put("incompatibleColumns", incompatibleColumns);
        out.put("currentSchemaIncompatible", currentSchemaIncompatible);
        out.put("currentSchemaIncompatibilities", currentSchemaIncompatibilities);
        out.put("canApplySubmitted", Boolean.TRUE.equals(cloudAvail.get("canApplySubmitted")));
        out.put("canApplyCurrent", canApplyCurrent);
        return out;
    }

    public boolean parseCloudEnabledFromSnapshot(JsonNode snapshot) {
        if (snapshot == null || !snapshot.isObject()) return false;
        if (snapshot.has("cloudEnabled") && snapshot.get("cloudEnabled").isBoolean()) {
            return snapshot.get("cloudEnabled").asBoolean(false);
        }
        JsonNode ts = snapshot.get("tableSchemas");
        return ts != null && ts.isObject() && ts.size() > 0;
    }

    public Map<String, Map<String, String>> parseTableSchemasFromSnapshot(JsonNode snapshot) {
        if (snapshot == null || !snapshot.isObject()) return Map.of();
        JsonNode ts = snapshot.get("tableSchemas");
        if (ts == null || !ts.isObject()) return Map.of();
        Map<String, Map<String, String>> out = new LinkedHashMap<>();
        ts.fields().forEachRemaining(e -> {
            Map<String, String> cols = new LinkedHashMap<>();
            if (e.getValue() != null && e.getValue().isObject()) {
                e.getValue().fields().forEachRemaining(ce -> cols.put(ce.getKey(), ce.getValue().asText()));
            }
            out.put(e.getKey(), cols);
        });
        return out;
    }

    /**
     * 校验审批选择「按提审配置发布（applyMode=submitted）」时，提审时的云数据库状态与物理表结构是否仍可安全原样生效。
     * - 仅草稿表策略/访问范围变更且云库仍启用、物理表完整 → available=true（可直接按提审快照精准生效）；
     * - 提审时云库已启用但当前被关闭，或必需物理表被删除/字段类型发生不兼容变更 → available=false，拒绝按提审快照发布。
     */
    public Map<String, Object> evaluateSubmittedCloudAvailability(AppRow app, String submittedVersionId, JsonNode submittedSnapshotNode) {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean currentCloudEnabled = app != null && !app.isService() && cloud.isOn(app.id());
        List<Map<String, Object>> currentSchemaIncompat = (app != null && !app.isService() && currentCloudEnabled)
                ? cloud.checkSchemaTypeCompatibility(app.id(), submittedVersionId)
                : List.of();
        boolean canApplyCurrent = currentSchemaIncompat.isEmpty();
        if (app == null || app.isService() || submittedSnapshotNode == null || !submittedSnapshotNode.isObject()) {
            out.put("available", true);
            out.put("submittedCloudUnavailable", false);
            out.put("submittedCloudEnabled", currentCloudEnabled);
            out.put("currentCloudEnabled", currentCloudEnabled);
            out.put("missingTables", List.of());
            out.put("incompatibleColumns", List.of());
            out.put("hasMissingTableOrDisabled", false);
            out.put("hasColumnTypeIncompatibility", false);
            out.put("currentSchemaIncompatible", !canApplyCurrent);
            out.put("currentSchemaIncompatibilities", currentSchemaIncompat);
            out.put("cloudDriftReason", null);
            out.put("canApplySubmitted", true);
            out.put("canApplyCurrent", canApplyCurrent);
            return out;
        }
        boolean submittedCloudEnabled = parseCloudEnabledFromSnapshot(submittedSnapshotNode);
        Map<String, Map<String, String>> submittedSchemas = parseTableSchemasFromSnapshot(submittedSnapshotNode);
        List<String> submittedPhysical = readStrList(submittedSnapshotNode.get("physicalTables"));
        boolean hasRecordedPhysical = submittedSnapshotNode.has("physicalTables") && submittedSnapshotNode.get("physicalTables").isArray();

        if (submittedCloudEnabled && !currentCloudEnabled) {
            List<String> missing = new ArrayList<>(submittedSchemas.keySet());
            String tblNote = missing.isEmpty() ? "" : "（含 " + missing.size() + " 张数据表：" + String.join("、", missing) + "）";
            String reason = "提审时云数据库处于启用状态" + tblNote
                    + "，但审批前已被关闭，无法按提审配置原样生效。请先刷新差异重新核对，并选择重新启用云数据库后再审，或改选「确认并按最新配置发布」。";
            out.put("available", false);
            out.put("submittedCloudUnavailable", true);
            out.put("submittedCloudEnabled", true);
            out.put("currentCloudEnabled", false);
            out.put("missingTables", missing);
            out.put("incompatibleColumns", List.of());
            out.put("hasMissingTableOrDisabled", true);
            out.put("hasColumnTypeIncompatibility", false);
            out.put("currentSchemaIncompatible", false);
            out.put("currentSchemaIncompatibilities", List.of());
            out.put("cloudDriftReason", reason);
            out.put("canApplySubmitted", false);
            out.put("canApplyCurrent", true);
            return out;
        }

        List<String> missingTables = new ArrayList<>();
        List<String> incompatibleColumns = new ArrayList<>();
        if (submittedCloudEnabled && currentCloudEnabled && !submittedSchemas.isEmpty()) {
            Map<String, Map<String, String>> physical = cloud.inspectPhysicalTables(app.id());
            Set<String> registered = cloud.registeredTableNames(app.id());
            for (var entry : submittedSchemas.entrySet()) {
                String tbl = entry.getKey();
                boolean existedAtSubmit = !hasRecordedPhysical || submittedPhysical.contains(tbl);
                Map<String, String> physCols = physical.get(tbl);
                if (existedAtSubmit && (physCols == null || !registered.contains(tbl))) {
                    missingTables.add(tbl);
                    continue;
                }
                if (physCols != null) {
                    for (var colEntry : entry.getValue().entrySet()) {
                        String col = colEntry.getKey();
                        String expectedType = CloudService.canonicalColumnType(colEntry.getValue());
                        String rawActual = physCols.get(col);
                        if (rawActual != null) {
                            String actualType = CloudService.canonicalColumnType(rawActual);
                            if (!Objects.equals(expectedType, actualType)) {
                                incompatibleColumns.add(tbl + "." + col + " (物理类型 " + actualType + " ≠ 声明类型 " + expectedType + ")");
                            }
                        }
                    }
                }
            }
        }

        if (!missingTables.isEmpty() || !incompatibleColumns.isEmpty()) {
            StringBuilder sb = new StringBuilder("提审时的云数据库表结构在审批前发生变化，无法按提审配置原样生效：");
            if (!missingTables.isEmpty()) {
                sb.append("缺失数据表 ").append(String.join("、", missingTables)).append("；");
            }
            if (!incompatibleColumns.isEmpty()) {
                sb.append("不兼容字段变更 ").append(String.join("、", incompatibleColumns)).append("；");
            }
            sb.append("请先刷新差异核对最新云表状态后再重新确认发布。");
            out.put("available", false);
            out.put("submittedCloudUnavailable", true);
            out.put("submittedCloudEnabled", submittedCloudEnabled);
            out.put("currentCloudEnabled", currentCloudEnabled);
            out.put("missingTables", missingTables);
            out.put("incompatibleColumns", incompatibleColumns);
            out.put("hasMissingTableOrDisabled", !missingTables.isEmpty());
            out.put("hasColumnTypeIncompatibility", !incompatibleColumns.isEmpty());
            out.put("currentSchemaIncompatible", !canApplyCurrent);
            out.put("currentSchemaIncompatibilities", currentSchemaIncompat);
            out.put("cloudDriftReason", sb.toString());
            out.put("canApplySubmitted", false);
            out.put("canApplyCurrent", canApplyCurrent);
            return out;
        }

        out.put("available", true);
        out.put("submittedCloudUnavailable", false);
        out.put("submittedCloudEnabled", submittedCloudEnabled);
        out.put("currentCloudEnabled", currentCloudEnabled);
        out.put("missingTables", List.of());
        out.put("incompatibleColumns", List.of());
        out.put("hasMissingTableOrDisabled", false);
        out.put("hasColumnTypeIncompatibility", false);
        out.put("currentSchemaIncompatible", !canApplyCurrent);
        out.put("currentSchemaIncompatibilities", currentSchemaIncompat);
        out.put("cloudDriftReason", null);
        out.put("canApplySubmitted", true);
        out.put("canApplyCurrent", canApplyCurrent);
        return out;
    }

    public AccessService.Access parseAccessFromSnapshot(JsonNode snapshot) {
        if (snapshot == null || !snapshot.isObject()) return null;
        JsonNode acc = snapshot.get("access");
        if (acc == null || !acc.isObject()) return null;
        String level = acc.path("level").asText("public");
        List<String> members = readStrList(acc.get("members"));
        List<String> admins = readStrList(acc.get("admins"));
        AccessService.RbacConfig rbac = AccessService.parseRbacNode(acc.get("rbac"));
        return new AccessService.Access(level, members, admins, rbac);
    }

    public Map<String, JsonNode> parseTablePoliciesFromSnapshot(JsonNode snapshot) {
        if (snapshot == null || !snapshot.isObject()) return Map.of();
        JsonNode tp = snapshot.get("tablePolicies");
        if (tp == null || !tp.isObject()) return Map.of();
        Map<String, JsonNode> out = new LinkedHashMap<>();
        tp.fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue()));
        return out;
    }

    /** 提取该版本对应任务的构建与自动化校验结果（供审批人直接查看验证结果） */
    public Map<String, Object> extractVerifySummary(VersionRow version) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (version == null) {
            out.put("status", "unknown");
            out.put("checks", List.of());
            out.put("summary", "无验证记录");
            return out;
        }
        TaskRow task = version.taskId() == null ? null : tasks.findById(version.taskId()).orElse(null);
        List<Map<String, Object>> checks = new ArrayList<>();
        if (task != null) {
            out.put("taskId", task.id());
            out.put("taskType", task.type());
            out.put("taskStatus", task.status());
            out.put("finishedAt", Db.iso(task.finishedAt()));
            // 优先从最新一条 verify 事件提取结构化检查明细
            List<String> payloads = jdbc.sql("""
                    select payload::text from task_event
                    where task_id = ? and type = 'verify'
                    order by seq desc
                    limit 1
                    """).param(task.id()).query(String.class).list();
            if (!payloads.isEmpty()) {
                JsonNode ev = Json.read(payloads.get(0));
                if (ev != null && ev.path("checks").isArray()) {
                    for (JsonNode c : ev.get("checks")) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("name", c.path("name").asText("检查项"));
                        item.put("ok", c.path("ok").asBoolean(false));
                        String msg = c.path("message").asText(c.path("summary").asText(""));
                        if (!msg.isBlank()) item.put("message", msg);
                        checks.add(item);
                    }
                }
            }
            if (checks.isEmpty() && "SUCCEEDED".equals(task.status())) {
                checks.add(Map.of("name", "构建与版本提交", "ok", true, "message", "版本 V" + version.number() + " 已通过校验并产出可发布构建"));
            }
        } else if (version.buildId() != null) {
            checks.add(Map.of("name", "发布产物就绪", "ok", true, "message", "已存在可用构建产物（" + version.source() + "）"));
        }
        boolean allOk = !checks.isEmpty() && checks.stream().allMatch(c -> Boolean.TRUE.equals(c.get("ok")));
        long passCount = checks.stream().filter(c -> Boolean.TRUE.equals(c.get("ok"))).count();
        out.put("status", checks.isEmpty() ? "unknown" : allOk ? "passed" : "warning");
        out.put("passedCount", passCount);
        out.put("totalCount", checks.size());
        out.put("checks", checks);
        out.put("summary", checks.isEmpty()
                ? "未找到关联任务校验记录，建议在预览中按角色核验后再审批"
                : allOk ? "全部 " + passCount + " 项自动化检查通过" : passCount + "/" + checks.size() + " 项检查通过");
        return out;
    }

    public static String computeConfigFingerprint(String versionId, AccessService.Access acc,
                                                  Map<String, Map<String, String>> schemas, Map<String, JsonNode> policies) {
        ObjectNode canonical = Json.obj();
        canonical.put("versionId", versionId == null ? "" : versionId);
        if (acc != null) {
            canonical.put("level", acc.level());
            List<String> m = new ArrayList<>(acc.members());
            Collections.sort(m);
            List<String> a = new ArrayList<>(acc.admins());
            Collections.sort(a);
            canonical.set("members", Json.M.valueToTree(m));
            canonical.set("admins", Json.M.valueToTree(a));
            canonical.set("rbac", Json.M.valueToTree(acc.rbac()));
        }
        canonical.set("schemas", Json.M.valueToTree(new TreeMap<>(schemas == null ? Map.of() : schemas)));
        canonical.set("policies", Json.M.valueToTree(new TreeMap<>(policies == null ? Map.of() : policies)));
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(Json.write(canonical).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static Map<String, Object> accessToMap(AccessService.Access acc) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("level", acc.level());
        m.put("members", acc.members());
        m.put("admins", acc.admins());
        m.put("rbac", acc.rbac());
        return m;
    }

    private static int diffTablePolicy(String tbl, JsonNode oldPol, JsonNode newPol,
                                       List<Map<String, Object>> permissionChanges, List<Map<String, Object>> schemaChanges) {
        int tightened = 0;
        CloudPolicy.TablePolicy op = CloudPolicy.TablePolicy.fromJson(oldPol);
        CloudPolicy.TablePolicy np = CloudPolicy.TablePolicy.fromJson(newPol);
        if (!Objects.equals(op.preset(), np.preset())) {
            permissionChanges.add(changeItem("table_preset", "表 " + tbl + " 行级数据范围变更",
                    presetLabel(op.preset()), presetLabel(np.preset())));
        }
        if (!Objects.equals(op.ownerField(), np.ownerField())) {
            permissionChanges.add(changeItem("table_owner_field", "表 " + tbl + " 行归属字段变更",
                    op.ownerField() == null ? "created_by（默认）" : op.ownerField(),
                    np.ownerField() == null ? "created_by（默认）" : np.ownerField()));
        }
        if (!new LinkedHashSet<>(op.allowMenus()).equals(new LinkedHashSet<>(np.allowMenus()))
                || !new LinkedHashSet<>(op.readMenus()).equals(new LinkedHashSet<>(np.readMenus()))
                || !new LinkedHashSet<>(op.writeMenus()).equals(new LinkedHashSet<>(np.writeMenus()))) {
            permissionChanges.add(changeItem("table_menus", "表 " + tbl + " 菜单访问门禁变更",
                    formatGate(op), formatGate(np)));
        }
        if (!new LinkedHashSet<>(op.allowRoles()).equals(new LinkedHashSet<>(np.allowRoles()))) {
            permissionChanges.add(changeItem("table_roles", "表 " + tbl + " 允许角色变更",
                    op.allowRoles().isEmpty() ? "不限角色" : String.join("、", op.allowRoles()),
                    np.allowRoles().isEmpty() ? "不限角色" : String.join("、", np.allowRoles())));
        }
        JsonNode oldTrans = oldPol == null ? null : oldPol.get("transitions");
        JsonNode newTrans = newPol == null ? null : newPol.get("transitions");
        if (!Objects.equals(oldTrans == null ? "" : Json.write(oldTrans), newTrans == null ? "" : Json.write(newTrans))) {
            permissionChanges.add(changeItem("table_transitions", "表 " + tbl + " 状态流转规则变更",
                    oldTrans == null ? "无状态流转限制" : "旧版状态流转规则",
                    newTrans == null ? "取消状态流转限制" : "新版状态流转规则"));
        }
        JsonNode oldFields = oldPol == null ? null : oldPol.get("fields");
        JsonNode newFields = newPol == null ? null : newPol.get("fields");
        Set<String> fieldKeys = new LinkedHashSet<>();
        if (oldFields != null && oldFields.isObject()) oldFields.fieldNames().forEachRemaining(fieldKeys::add);
        if (newFields != null && newFields.isObject()) newFields.fieldNames().forEachRemaining(fieldKeys::add);
        for (String fk : fieldKeys) {
            JsonNode of = oldFields == null ? null : oldFields.get(fk);
            JsonNode nf = newFields == null ? null : newFields.get(fk);
            String os = of == null ? "" : Json.write(of);
            String ns = nf == null ? "" : Json.write(nf);
            if (!os.equals(ns)) {
                boolean becameReq = (of == null || !of.path("required").asBoolean(false))
                        && (nf != null && nf.path("required").asBoolean(false));
                if (becameReq) tightened++;
                schemaChanges.add(changeItem("field_rule", "表 " + tbl + " 字段 " + fk + " 校验规则变化",
                        of == null ? "无规则" : os, nf == null ? "取消规则" : ns));
            }
        }
        return tightened;
    }

    private static void diffRbac(AccessService.RbacConfig oldR, AccessService.RbacConfig newR, List<Map<String, Object>> out) {
        AccessService.RbacConfig o = oldR == null ? AccessService.RbacConfig.EMPTY : oldR;
        AccessService.RbacConfig n = newR == null ? AccessService.RbacConfig.EMPTY : newR;
        Set<String> logins = new LinkedHashSet<>(o.memberGrants().keySet());
        logins.addAll(n.memberGrants().keySet());
        for (String login : logins) {
            AccessService.MemberGrant og = o.memberGrants().get(login);
            AccessService.MemberGrant ng = n.memberGrants().get(login);
            String os = formatGrant(og);
            String ns = formatGrant(ng);
            if (!os.equals(ns)) {
                out.add(changeItem("rbac_member", "成员「" + login + "」菜单/角色授权变更", os, ns));
            }
        }
        if (!Json.write(o.roles()).equals(Json.write(n.roles()))) {
            out.add(changeItem("rbac_roles", "角色组定义变更",
                    o.roles().size() + " 个角色组", n.roles().size() + " 个角色组"));
        }
    }

    private static void diffLoginSet(String label, String category, List<String> oldList, List<String> newList, List<Map<String, Object>> out) {
        Set<String> os = new LinkedHashSet<>(oldList == null ? List.of() : oldList);
        Set<String> ns = new LinkedHashSet<>(newList == null ? List.of() : newList);
        if (os.equals(ns)) return;
        List<String> added = ns.stream().filter(x -> !os.contains(x)).toList();
        List<String> removed = os.stream().filter(x -> !ns.contains(x)).toList();
        StringBuilder desc = new StringBuilder();
        if (!added.isEmpty()) desc.append("新增：").append(String.join("、", added));
        if (!removed.isEmpty()) {
            if (!desc.isEmpty()) desc.append("；");
            desc.append("移除：").append(String.join("、", removed));
        }
        out.add(changeItem(category, label + "变更",
                os.isEmpty() ? "空" : String.join("、", os),
                desc.toString()));
    }

    private static void diffLoginSetDrift(String label, String category, List<String> oldList, List<String> newList, List<Map<String, Object>> out) {
        Set<String> os = new LinkedHashSet<>(oldList == null ? List.of() : oldList);
        Set<String> ns = new LinkedHashSet<>(newList == null ? List.of() : newList);
        if (os.equals(ns)) return;
        out.add(driftItem(category, label,
                os.isEmpty() ? "无" : String.join("、", os),
                ns.isEmpty() ? "无" : String.join("、", ns), true));
    }

    private static String formatGrant(AccessService.MemberGrant g) {
        if (g == null || (g.menus().isEmpty() && g.roles().isEmpty())) return "未分配";
        List<String> parts = new ArrayList<>();
        if (!g.roles().isEmpty()) parts.add("角色[" + String.join("、", g.roles()) + "]");
        if (!g.menus().isEmpty()) parts.add("菜单[" + String.join("、", g.menus()) + "]");
        return String.join(" + ", parts);
    }

    private static String formatGate(CloudPolicy.TablePolicy tp) {
        List<String> parts = new ArrayList<>();
        if (!tp.allowMenus().isEmpty()) parts.add("读写:" + String.join("、", tp.allowMenus()));
        if (!tp.readMenus().isEmpty()) parts.add("读:" + String.join("、", tp.readMenus()));
        if (!tp.writeMenus().isEmpty()) parts.add("写:" + String.join("、", tp.writeMenus()));
        return parts.isEmpty() ? "不限菜单" : String.join("；", parts);
    }

    private static String presetLabel(String preset) {
        CloudPolicy.Preset p = CloudPolicy.PRESETS.get(preset);
        return p == null ? preset : p.label() + "（" + preset + "）";
    }

    public static String accessLabel(String level) {
        return ACCESS_LABELS.getOrDefault(level == null ? "public" : level, level == null ? "public" : level);
    }

    private static List<String> readStrList(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        List<String> out = new ArrayList<>();
        for (JsonNode n : arr) if (n.isTextual() && !n.asText().isBlank()) out.add(n.asText().trim());
        return out;
    }

    private static Map<String, Object> changeItem(String category, String label, String before, String after) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("category", category);
        m.put("label", label);
        m.put("before", before);
        m.put("after", after);
        return m;
    }

    private static Map<String, Object> driftItem(String category, String label, String before, String after, boolean affectsRelease) {
        Map<String, Object> m = changeItem(category, label, before, after);
        m.put("affectsRelease", affectsRelease);
        return m;
    }
}
