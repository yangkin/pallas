package com.tcl.csot.zhiye.service.cloud;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.entity.VersionRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.util.Db;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;

/**
 * 独立云数据库业务数据快照与恢复服务（「恢复业务数据」）：
 * - 与「恢复到编辑区」「将线上切回旧版」严格解耦：仅备份和恢复云数据库记录，绝不改动代码版本、草稿或权限配置；
 * - 发布上线、线上切回旧版、以及执行业务数据恢复前自动生成安全备份快照，防止误操作丢数；
 * - 事务性恢复表数据并自动对齐 bigserial 序列，确保后续新增记录不会主键冲突。
 */
@Service
public class CloudDataSnapshotService {
    private static final Logger log = LoggerFactory.getLogger(CloudDataSnapshotService.class);
    private static final int MAX_SNAPSHOTS_PER_APP = 20;
    private static final long MAX_SNAPSHOT_TOTAL_ROWS = 10_000L;
    private static final int MAX_SNAPSHOT_BYTES = 15 * 1024 * 1024;

    public record AutoBackupOutcome(
            String status,
            String snapshotId,
            String snapshotLabel,
            Long totalRows,
            String reason,
            String nextAction
    ) {
        public static AutoBackupOutcome notApplicable(String reason) {
            return new AutoBackupOutcome("not_applicable", null, null, null, reason, null);
        }

        public static AutoBackupOutcome succeeded(String snapshotId, String label, long totalRows) {
            return new AutoBackupOutcome("succeeded", snapshotId, label, totalRows, null,
                    "如需撤销本次数据变更，可前往「云服务 → 数据库 → 数据快照」从该快照恢复。");
        }

        public static AutoBackupOutcome skippedOversize(String reason) {
            return new AutoBackupOutcome("skipped_oversize", null, null, null, reason,
                    "请前往「云服务 → 数据库」按表导出 CSV 做全量备份。");
        }

        public static AutoBackupOutcome failed(String reason) {
            return new AutoBackupOutcome("failed", null, null, null, reason,
                    "请检查云数据库表状态，或前往「云服务 → 数据库 → 数据快照」手动备份。");
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", status);
            m.put("snapshotId", snapshotId);
            m.put("snapshotLabel", snapshotLabel);
            m.put("totalRows", totalRows);
            m.put("reason", reason);
            m.put("nextAction", nextAction);
            return m;
        }
    }

    private final JdbcClient jdbc;
    private final AppRepository apps;
    private final VersionRepository versions;
    private final CloudService cloud;

    @Autowired(required = false)
    private com.tcl.csot.zhiye.service.ops.PlatformLogService platformLogs;
    @Autowired(required = false)
    private PlatformTransactionManager txManager;

    /** 仅用于集成测试可控时序：在加锁后、备份后/清表前回调 */
    private volatile Consumer<String> restorePhaseHook;

    public void setRestorePhaseHookForTest(Consumer<String> hook) {
        this.restorePhaseHook = hook;
    }

    public CloudDataSnapshotService(JdbcClient jdbc, AppRepository apps, VersionRepository versions, CloudService cloud) {
        this.jdbc = jdbc;
        this.apps = apps;
        this.versions = versions;
        this.cloud = cloud;
    }

    public List<Map<String, Object>> list(String ws, String appId) {
        requireApp(ws, appId);
        return jdbc.sql("""
                select id, app_id, version_id, version_number, trigger_kind, label, table_counts, total_rows, created_by, created_at
                from app_cloud_data_snapshot
                where app_id = ?
                order by created_at desc
                limit 30
                """).param(appId).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("appId", rs.getString("app_id"));
            m.put("versionId", rs.getString("version_id"));
            int vn = rs.getInt("version_number");
            m.put("versionNumber", rs.wasNull() ? null : vn);
            m.put("triggerKind", rs.getString("trigger_kind"));
            m.put("label", rs.getString("label"));
            m.put("tableCounts", Json.read(rs.getString("table_counts")));
            m.put("totalRows", rs.getLong("total_rows"));
            m.put("createdBy", rs.getString("created_by"));
            m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
            return m;
        }).list();
    }

    public Map<String, Object> createManual(String ws, String appId, String rawLabel, String actor) {
        AppRow app = requireApp(ws, appId);
        String label = rawLabel == null || rawLabel.isBlank() ? "手动数据备份" : rawLabel.trim();
        if (label.length() > 80) label = label.substring(0, 80);
        return capture(app, "manual", label, actor, true, false, null);
    }

    /** 内部自动备份（发布前/线上回退前）：在独立 REQUIRES_NEW 事务中执行，避免 SQL 异常污染外层发布/回退事务，并返回明确状态 */
    public AutoBackupOutcome captureAutoWithOutcome(String appId, String triggerKind, String label, String actor) {
        if (!cloud.isOn(appId)) {
            return AutoBackupOutcome.notApplicable("该应用未启用云数据库，无需创建业务数据快照");
        }
        AppRow app = apps.findById(appId).orElse(null);
        if (app == null) {
            return AutoBackupOutcome.notApplicable("应用不存在");
        }
        java.util.function.Supplier<AutoBackupOutcome> work = () -> {
            try {
                Map<String, Object> snap = capture(app, triggerKind, label, actor, true, false, null);
                if (snap == null || snap.get("id") == null) {
                    return AutoBackupOutcome.failed("自动备份未返回可用快照");
                }
                long rows = snap.get("totalRows") instanceof Number n ? n.longValue() : 0L;
                AutoBackupOutcome ok = AutoBackupOutcome.succeeded(String.valueOf(snap.get("id")), label, rows);
                if (platformLogs != null) {
                    platformLogs.info("cloud_schema", "CLOUD_AUTO_BACKUP_OK", app.workspaceId(), actor, appId, null,
                            "自动备份成功（" + label + "，快照 " + ok.snapshotId() + "，共 " + rows + " 条记录）",
                            null, ok.toMap());
                }
                return ok;
            } catch (ApiException e) {
                if ("SNAPSHOT_OVERSIZE".equals(e.code())) {
                    AutoBackupOutcome skipped = AutoBackupOutcome.skippedOversize(e.getMessage());
                    log.warn("自动备份因超限跳过 app={} kind={}: {}", appId, triggerKind, e.getMessage());
                    if (platformLogs != null) {
                        platformLogs.warn("cloud_schema", "CLOUD_AUTO_BACKUP_SKIPPED", app.workspaceId(), actor, appId, null,
                                null, null, "自动备份超限跳过（" + label + "）：" + e.getMessage(), null, skipped.toMap());
                    }
                    return skipped;
                }
                AutoBackupOutcome failed = AutoBackupOutcome.failed(e.getMessage());
                log.warn("自动备份失败 app={} kind={}: {}", appId, triggerKind, e.getMessage());
                if (platformLogs != null) {
                    platformLogs.warn("cloud_schema", "CLOUD_AUTO_BACKUP_FAILED", app.workspaceId(), actor, appId, null,
                            null, null, "自动备份失败（" + label + "）：" + e.getMessage(), null, failed.toMap());
                }
                return failed;
            } catch (Exception e) {
                String reason = briefError(e);
                AutoBackupOutcome failed = AutoBackupOutcome.failed("自动备份异常：" + reason);
                log.warn("自动创建业务数据快照失败 app={} kind={}: {}", appId, triggerKind, reason);
                if (platformLogs != null) {
                    platformLogs.warn("cloud_schema", "CLOUD_AUTO_BACKUP_FAILED", app.workspaceId(), actor, appId, null,
                            null, null, "自动备份失败（" + label + "）：" + reason, null, failed.toMap());
                }
                return failed;
            }
        };
        if (txManager != null) {
            TransactionTemplate tt = new TransactionTemplate(txManager);
            tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            AutoBackupOutcome res = tt.execute(st -> work.get());
            return res == null ? AutoBackupOutcome.failed("自动备份事务未返回结果") : res;
        }
        return work.get();
    }

    /** 兼容旧调用：返回自动备份快照 Map（跳过或失败时返回 null） */
    public Map<String, Object> captureAuto(String appId, String triggerKind, String label, String actor) {
        AutoBackupOutcome out = captureAutoWithOutcome(appId, triggerKind, label, actor);
        return "succeeded".equals(out.status()) ? out.toMap() : null;
    }

    /** 预估当前应用发布/回退前自动备份状态（供回退预检弹窗诚实展示，不盲目承诺一定会备份成功） */
    public Map<String, Object> estimateAutoBackup(String appId) {
        if (!cloud.isOn(appId)) {
            return Map.of("status", "not_applicable", "totalRows", 0L, "maxRows", MAX_SNAPSHOT_TOTAL_ROWS,
                    "message", "该应用未启用云数据库，无需备份业务数据。");
        }
        Map<String, Long> counts = cloud.rowCounts(cloud.forSite(appId));
        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        if (total > MAX_SNAPSHOT_TOTAL_ROWS) {
            return Map.of("status", "may_skip_oversize", "totalRows", total, "maxRows", MAX_SNAPSHOT_TOTAL_ROWS,
                    "message", "当前云表共 " + total + " 条记录，已超过自动快照 " + MAX_SNAPSHOT_TOTAL_ROWS + " 行上限，切回时自动备份将超限跳过，建议先按表导出 CSV 备份。");
        }
        return Map.of("status", "will_backup", "totalRows", total, "maxRows", MAX_SNAPSHOT_TOTAL_ROWS,
                "message", "切回前系统将自动备份当前 " + total + " 条业务记录（备份结果会在切回后明确展示）。");
    }

    /**
     * 恢复业务数据前的强前置备份：必须成功生成并验证可用的恢复前快照，任何超限或读取/写入异常都立即抛出，
     * 由调用方中止恢复，确保原表业务数据完全不被清空或改写。
     */
    private Map<String, Object> captureRequiredForRestore(AppRow app, String label, String actor, String preserveSnapId) {
        try {
            Map<String, Object> snap = capture(app, "pre_restore", label, actor, true, true, preserveSnapId);
            if (snap == null || snap.get("id") == null) {
                throw new ApiException(HttpStatus.CONFLICT, "PRE_RESTORE_BACKUP_FAILED",
                        "恢复前自动备份未生成可用快照，系统未执行恢复，原表业务数据已完全保留。");
            }
            String backupId = String.valueOf(snap.get("id"));
            Boolean verified = jdbc.sql("""
                    select exists(
                        select 1 from app_cloud_data_snapshot
                        where id = ? and app_id = ? and data_json is not null
                    )
                    """).params(backupId, app.id()).query(Boolean.class).single();
            if (!Boolean.TRUE.equals(verified)) {
                throw new ApiException(HttpStatus.CONFLICT, "PRE_RESTORE_BACKUP_FAILED",
                        "恢复前自动备份快照校验未通过，系统未执行恢复，原表业务数据已完全保留。");
            }
            return snap;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("恢复前自动备份异常，已中止恢复 app={}: {}", app.id(), e.getMessage());
            throw new ApiException(HttpStatus.CONFLICT, "PRE_RESTORE_BACKUP_FAILED",
                    "恢复前自动备份失败（" + briefError(e) + "）。系统未执行恢复，原表业务数据已完全保留。");
        }
    }

    private Map<String, Object> capture(AppRow app, String triggerKind, String label, String actor,
                                        boolean failIfOversize, boolean strictForRestore, String preserveSnapId) {
        if (!cloud.isOn(app.id())) {
            throw new ApiException(HttpStatus.CONFLICT, "CLOUD_DISABLED", "该应用尚未启用云数据库，没有可备份的业务数据");
        }
        CloudService.Cloud c = cloud.forSite(app.id());
        // 读取物理 schema 下所有已登记云表（覆盖草稿与线上共同存在的全部表）
        List<String> tableNames = jdbc.sql("select name from app_cloud_table where app_id = ? order by name")
                .param(app.id()).query(String.class).list();
        Map<String, Long> counts = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> data = new LinkedHashMap<>();
        long totalRows = 0L;
        for (String name : tableNames) {
            String q = "\"" + c.schema() + "\".\"" + name + "\"";
            Long cnt;
            try {
                cnt = jdbc.sql("select count(*) from " + q).query(Long.class).single();
            } catch (Exception e) {
                if (strictForRestore) {
                    throw new ApiException(HttpStatus.CONFLICT, "PRE_RESTORE_BACKUP_FAILED",
                            "恢复前自动备份失败（读取数据表 " + name + " 失败：" + briefError(e) + "）。系统未执行恢复，原表业务数据已完全保留。");
                }
                continue;
            }
            long n = cnt == null ? 0L : cnt;
            totalRows += n;
            if (totalRows > MAX_SNAPSHOT_TOTAL_ROWS) {
                if (strictForRestore) {
                    throw new ApiException(HttpStatus.CONFLICT, "PRE_RESTORE_BACKUP_OVERSIZE",
                            "恢复前自动备份失败：当前业务数据超过 " + MAX_SNAPSHOT_TOTAL_ROWS + " 行上限，无法生成恢复前快照。系统未执行恢复，原表业务数据已完全保留；请先按表导出 CSV 备份。");
                }
                if (failIfOversize) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "SNAPSHOT_OVERSIZE",
                            "业务数据超过 " + MAX_SNAPSHOT_TOTAL_ROWS + " 行，暂不支持页面快照，请使用 CSV 导出备份");
                }
                log.info("跳过超大自动快照 app={} totalRows={}", app.id(), totalRows);
                return null;
            }
            List<Map<String, Object>> rows;
            try {
                rows = jdbc.sql("select * from " + q + " order by id asc")
                        .query((rs, i) -> readRowRaw(rs)).list();
            } catch (Exception e) {
                if (strictForRestore) {
                    throw new ApiException(HttpStatus.CONFLICT, "PRE_RESTORE_BACKUP_FAILED",
                            "恢复前自动备份失败（导出数据表 " + name + " 记录失败：" + briefError(e) + "）。系统未执行恢复，原表业务数据已完全保留。");
                }
                throw e;
            }
            counts.put(name, (long) rows.size());
            data.put(name, rows);
        }
        String dataJson = Json.write(data);
        if (dataJson.getBytes(StandardCharsets.UTF_8).length > MAX_SNAPSHOT_BYTES) {
            if (strictForRestore) {
                throw new ApiException(HttpStatus.CONFLICT, "PRE_RESTORE_BACKUP_OVERSIZE",
                        "恢复前自动备份失败：当前业务数据体积超过 15 MB 上限，无法生成恢复前快照。系统未执行恢复，原表业务数据已完全保留；请先按表导出 CSV 备份。");
            }
            if (failIfOversize) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "SNAPSHOT_OVERSIZE",
                        "快照体积超过 15 MB 上限，请按表导出 CSV 备份");
            }
            return null;
        }
        String verId = app.publishedVersionId() != null ? app.publishedVersionId() : app.currentVersionId();
        Integer verNum = verId == null ? null : versions.find(verId).map(VersionRow::number).orElse(null);
        String snapId = Ids.newId("dsnap");
        jdbc.sql("""
                insert into app_cloud_data_snapshot (id, app_id, version_id, version_number, trigger_kind, label, table_counts, total_rows, data_json, created_by)
                values (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?::jsonb, ?)
                """).params(snapId, app.id(), verId, verNum, triggerKind, label, Json.write(counts), totalRows, dataJson, actor).update();
        pruneOld(app.id(), snapId, preserveSnapId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", snapId);
        out.put("appId", app.id());
        out.put("versionId", verId);
        out.put("versionNumber", verNum);
        out.put("triggerKind", triggerKind);
        out.put("label", label);
        out.put("tableCounts", counts);
        out.put("totalRows", totalRows);
        out.put("createdBy", actor);
        return out;
    }

    private static String briefError(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        String msg = cur.getMessage();
        if (msg == null || msg.isBlank()) msg = t.getClass().getSimpleName();
        msg = msg.replaceAll("\\s+", " ").trim();
        return msg.length() > 160 ? msg.substring(0, 160) + "…" : msg;
    }

    /**
     * 恢复业务数据：必须先成功生成可用的恢复前快照，再事务性将目标快照中的表数据写回云数据库。
     * 若恢复前备份超限或异常，立即停止且绝不清表或回写；成功恢复时绝不修改草稿或线上代码版本及权限规则。
     */
    @Transactional
    public Map<String, Object> restore(String ws, String appId, String snapId, String actor) {
        AppRow app = requireApp(ws, appId);
        if (!cloud.isOn(appId)) {
            throw new ApiException(HttpStatus.CONFLICT, "CLOUD_DISABLED", "该应用尚未启用云数据库");
        }
        // 1. 应用级非阻塞事务咨询锁：防止同一应用同时发起两次恢复导致互相覆盖或结果不可追溯
        Boolean acquired = jdbc.sql("select pg_try_advisory_xact_lock(hashtext('cloud_restore:' || ?))")
                .param(appId).query(Boolean.class).single();
        if (!Boolean.TRUE.equals(acquired)) {
            throw new ApiException(HttpStatus.CONFLICT, "RESTORE_IN_PROGRESS",
                    "当前应用正在执行另一笔业务数据恢复，请等待其完成后刷新查看最终结果，无需重复发起。");
        }

        var snapOpt = jdbc.sql("""
                select id, label, trigger_kind, version_number, table_counts, total_rows, data_json, created_at
                from app_cloud_data_snapshot
                where id = ? and app_id = ?
                """).params(snapId, appId).query((rs, i) -> Map.<String, Object>of(
                "id", rs.getString("id"),
                "label", rs.getString("label"),
                "triggerKind", rs.getString("trigger_kind"),
                "tableCounts", rs.getString("table_counts"),
                "totalRows", rs.getLong("total_rows"),
                "dataJson", rs.getString("data_json"),
                "createdAt", Db.iso(Db.ts(rs, "created_at"))
        )).optional();
        Map<String, Object> snap = snapOpt.orElseThrow(() -> ApiException.notFound("业务数据快照"));

        CloudService.Cloud c = cloud.forSite(appId);
        JsonNode dataNode = Json.read(String.valueOf(snap.get("dataJson")));

        // 2. 在恢复前备份读取之前，按表名字典序对所有已存在的物理表统一加 ACCESS EXCLUSIVE 锁，
        // 彻底封死「备份完成后、清表前」并发写入导致记录静默丢失的窗口（且确定性排序避免死锁）。
        TreeSet<String> lockTables = new TreeSet<>(jdbc.sql("select name from app_cloud_table where app_id = ? order by name")
                .param(appId).query(String.class).list());
        if (dataNode != null && dataNode.isObject()) {
            dataNode.fieldNames().forEachRemaining(n -> {
                if (n.matches("[a-z_][a-z0-9_]{0,62}")) lockTables.add(n);
            });
        }
        try {
            jdbc.sql("set local lock_timeout = '5s'").update();
            for (String tbl : lockTables) {
                if (!existingPhysicalColumns(c.schema(), tbl).isEmpty()) {
                    jdbc.sql("lock table \"" + c.schema() + "\".\"" + tbl + "\" in access exclusive mode").update();
                }
            }
        } catch (org.springframework.dao.DataAccessException e) {
            ApiException mapped = CloudService.badValue(e);
            if (mapped != null) throw mapped;
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "CLOUD_DATA_RESTORING",
                    "当前有活跃业务写入占用数据表，暂时无法锁定恢复，请稍后重试（原表数据已完全保留）。");
        }
        Consumer<String> hook = this.restorePhaseHook;
        if (hook != null) hook.accept("after_lock_before_backup");

        // 3. 前置硬门禁：必须成功生成可用的恢复前快照，否则直接中止恢复，事务回滚并释放表锁，原表数据保持完好
        Map<String, Object> preBackup = captureRequiredForRestore(app, "恢复业务数据前自动备份", actor, snapId);
        if (hook != null) hook.accept("after_backup_before_truncate");

        Map<String, Long> restoredCounts = new LinkedHashMap<>();
        long restoredTotal = 0L;

        if (dataNode != null && dataNode.isObject()) {
            List<String> sortedTables = new ArrayList<>();
            dataNode.fieldNames().forEachRemaining(sortedTables::add);
            Collections.sort(sortedTables);
            for (String tableName : sortedTables) {
                JsonNode rowsArr = dataNode.get(tableName);
                if (!tableName.matches("[a-z_][a-z0-9_]{0,62}") || rowsArr == null || !rowsArr.isArray()) continue;
                Map<String, String> pgCols = existingPhysicalColumns(c.schema(), tableName);
                if (pgCols.isEmpty()) continue;

                String q = "\"" + c.schema() + "\".\"" + tableName + "\"";
                jdbc.sql("truncate table " + q + " restart identity").update();

                long inserted = 0L;
                long maxId = 0L;
                for (JsonNode rowNode : rowsArr) {
                    if (!rowNode.isObject()) continue;
                    StringBuilder cols = new StringBuilder();
                    StringBuilder marks = new StringBuilder();
                    List<Object> params = new ArrayList<>();
                    var rit = rowNode.fields();
                    while (rit.hasNext()) {
                        var ce = rit.next();
                        String col = ce.getKey();
                        String pgType = pgCols.get(col);
                        if (pgType == null) continue;
                        if (cols.length() > 0) { cols.append(", "); marks.append(", "); }
                        cols.append("\"").append(col).append("\"");
                        JsonNode val = ce.getValue();
                        if (val == null || val.isNull()) {
                            marks.append("null");
                        } else {
                            marks.append("?::").append(pgType);
                            String strVal = (val.isObject() || val.isArray()) ? Json.write(val) : val.asText();
                            params.add(strVal);
                            if ("id".equals(col)) {
                                try { maxId = Math.max(maxId, Long.parseLong(strVal)); } catch (Exception ignored) { }
                            }
                        }
                    }
                    if (cols.length() > 0) {
                        jdbc.sql("insert into " + q + " (" + cols + ") values (" + marks + ")")
                                .params(params.toArray()).update();
                        inserted++;
                    }
                }
                if (maxId > 0) {
                    jdbc.sql("select setval(pg_get_serial_sequence(?, 'id'), ?, true)")
                            .params(q, maxId).query(Long.class).optional();
                }
                restoredCounts.put(tableName, inserted);
                restoredTotal += inserted;
            }
        }

        if (platformLogs != null) {
            platformLogs.info("cloud_schema", "CLOUD_DATA_RESTORE", ws, actor, appId, null,
                    "已从业务数据快照「" + snap.get("label") + "」恢复 " + restoredTotal + " 条业务记录（代码版本与权限规则保持不变）",
                    null, Map.of("snapshotId", snapId, "restoredCounts", restoredCounts, "preBackupId", preBackup == null ? "" : String.valueOf(preBackup.get("id"))));
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("snapshotId", snapId);
        res.put("snapshotLabel", snap.get("label"));
        res.put("restoredCounts", restoredCounts);
        res.put("restoredTotal", restoredTotal);
        res.put("preBackupSnapshotId", preBackup == null ? null : preBackup.get("id"));
        return res;
    }

    private Map<String, String> existingPhysicalColumns(String schema, String table) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.sql("""
                select column_name, data_type, udt_name
                from information_schema.columns
                where table_schema = ? and table_name = ?
                order by ordinal_position
                """).params(schema, table).query(rs -> {
            String col = rs.getString(1);
            String dt = rs.getString(2);
            String udt = rs.getString(3);
            out.put(col, safeCastType(dt, udt));
        });
        return out;
    }

    private static String safeCastType(String dataType, String udtName) {
        String dt = dataType == null ? "" : dataType.toLowerCase(Locale.ROOT);
        if ("jsonb".equals(dt) || "jsonb".equals(udtName)) return "jsonb";
        if ("bigint".equals(dt) || "int8".equals(udtName)) return "bigint";
        if ("integer".equals(dt) || "int4".equals(udtName)) return "int";
        if ("boolean".equals(dt) || "bool".equals(udtName)) return "boolean";
        if ("numeric".equals(dt)) return "numeric";
        if ("real".equals(dt) || "float4".equals(udtName)) return "real";
        if ("double precision".equals(dt) || "float8".equals(udtName)) return "double precision";
        if ("date".equals(dt)) return "date";
        if (dt.contains("with time zone") || "timestamptz".equals(udtName)) return "timestamptz";
        if (dt.contains("timestamp")) return "timestamp";
        return "text";
    }

    private static Map<String, Object> readRowRaw(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        var md = rs.getMetaData();
        for (int i = 1; i <= md.getColumnCount(); i++) {
            String name = md.getColumnLabel(i);
            Object v = rs.getObject(i);
            if (v instanceof java.sql.Timestamp ts) v = ts.toInstant().toString();
            else if (v instanceof java.sql.Date d) v = d.toLocalDate().toString();
            else if (v != null && v.getClass().getName().equals("org.postgresql.util.PGobject")) {
                String sv = String.valueOf(v);
                if (sv.startsWith("{") || sv.startsWith("[")) v = Json.read(sv);
                else v = sv;
            }
            m.put(name, v);
        }
        return m;
    }

    private void pruneOld(String appId, String keepId1, String keepId2) {
        jdbc.sql("""
                delete from app_cloud_data_snapshot
                where id in (
                    select id from app_cloud_data_snapshot
                    where app_id = ?
                      and id <> coalesce(?, '')
                      and id <> coalesce(?, '')
                    order by created_at desc
                    offset ?
                )
                """).params(appId, keepId1, keepId2, MAX_SNAPSHOTS_PER_APP).update();
    }

    private AppRow requireApp(String ws, String appId) {
        return apps.find(ws, appId).orElseThrow(() -> ApiException.notFound("应用"));
    }
}
