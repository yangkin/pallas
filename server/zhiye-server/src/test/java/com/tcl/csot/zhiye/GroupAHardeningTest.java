package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.service.cloud.CloudDataSnapshotService;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

import java.net.URI;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Group A 边界加固集成测试：
 * - A1: 恢复期间并发写入（备份完成后、清表前可控时序窗口）——排队安全写入、锁超时明确拒绝 503 CLOUD_DATA_RESTORING、两次并发恢复唯一胜出（409 RESTORE_IN_PROGRESS）；
 * - A2: 老应用迁移实际授权核对——同角色 key（technician）V4 扩张菜单隔离、依据历史已审批发布单还原成员名单、同代码版本控制台改访问名单核查；
 * - A3: 发布/回退自动备份结果各自可见（succeeded / skipped_oversize / failed 且不污染外层事务）、双管理员并发审批唯一结果（409 ALREADY_REVIEWED）、打开差异后配置二次变化强制刷新确认。
 */
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/zhiye_test?currentSchema=ctx_group_a",
        "spring.flyway.schemas=ctx_group_a",
        "zhiye.auth.mode=sso",
        "zhiye.auth.sso.user-info-url={self}/test-sso/self",
        "zhiye.auth.sso.gateway-url={self}/test-sso",
        "zhiye.admin.allow-login-names=author,admin_two",
        "zhiye.publish.review-required=true",
        "zhiye.workspace.max-apps=1000"
})
class GroupAHardeningTest extends IntegrationTest {

    @Autowired CloudService cloudService;
    @Autowired CloudDataSnapshotService snapshotService;
    @Autowired JdbcClient jdbc;

    private static final String REPAIR_SCHEMA = """
            create table repair_orders (
              device_code text,
              fault_desc text,
              status text
            );
            create table repair_dispatch (
              order_code text,
              technician text
            );
            """;

    private static final String REPAIR_POLICIES_V3 = """
            {
              "menus": [
                { "key": "report", "label": "设备报修", "path": "/report" },
                { "key": "repair_bench", "label": "维修工作台", "path": "/bench" }
              ],
              "roles": [
                { "key": "reporter", "label": "报修人", "menus": ["report"] },
                { "key": "technician", "label": "维修员", "menus": ["repair_bench"] }
              ],
              "tables": {
                "repair_orders": { "preset": "shared", "allowMenus": ["report"] },
                "repair_dispatch": { "preset": "shared", "allowMenus": ["repair_bench"] }
              }
            }
            """;

    /** 同角色 key（technician），但 V4 给维修员多开了 report 菜单！ */
    private static final String REPAIR_POLICIES_V4_EXPANDED_TECH = """
            {
              "menus": [
                { "key": "report", "label": "设备报修", "path": "/report" },
                { "key": "repair_bench", "label": "维修工作台", "path": "/bench" }
              ],
              "roles": [
                { "key": "reporter", "label": "报修人", "menus": ["report"] },
                { "key": "technician", "label": "维修员", "menus": ["repair_bench", "report"] }
              ],
              "tables": {
                "repair_orders": { "preset": "shared", "allowMenus": ["report"] },
                "repair_dispatch": { "preset": "shared", "allowMenus": ["repair_bench"] }
              }
            }
            """;

    private Client loginSso(String login) {
        Client c = client();
        var r = c.send("POST", "/api/auth/sso/callback", Map.of("accessToken", "tok-" + login), Map.of());
        assertThat(r.status()).isEqualTo(200);
        return c;
    }

    private Client.Res enterSite(Client visitor, String host, String path) {
        var r = visitor.getWithHost(path, host);
        if (r.status() != 302) return r;
        URI start = URI.create(r.raw().headers().firstValue("Location").orElseThrow());
        var toSite = visitor.get(start.getRawPath() + "?" + start.getRawQuery());
        if (toSite.status() != 302) return toSite;
        URI finish = URI.create(toSite.raw().headers().firstValue("Location").orElseThrow());
        var back = visitor.getWithHost(finish.getRawPath() + "?" + finish.getRawQuery(), host);
        assertThat(back.status()).isEqualTo(302);
        return visitor.getWithHost(path, host);
    }

    private Map<String, Object> regForm(String appName, String solution) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("appName", appName);
        f.put("department", "设备工程部");
        f.put("businessBg", "设备报修并发恢复与审批边界验收。");
        f.put("painPoints", "防丢数、防越权、防并发重复审批。");
        f.put("solution", solution);
        f.put("expectedBenefit", "生产安全可控。");
        f.put("targetUsers", "部门或中心");
        f.put("deployMode", "托管部署");
        f.put("contacts", "author");
        f.put("expectedUntil", "2027-12-31");
        f.put("techAndData", "云数据库 + 角色菜单隔离。");
        return f;
    }

    private String createCloudApp(Client author, String name, String schema, String policies) {
        JsonNode app = author.ok(author.post("/api/apps", Map.of("prompt", name, "name", name)));
        String appId = app.path("id").asText();
        assertThat(author.waitTask(app.path("activeTask").path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode gen = author.ok(author.post("/api/apps/" + appId + "/generate", Map.of()));
        assertThat(author.waitTask(gen.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        String v1Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();
        JsonNode save = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v1Id,
                "files", List.of(
                        Map.of("path", "cloud/schema.sql", "content", schema),
                        Map.of("path", "cloud/policies.json", "content", policies)
                )
        )));
        assertThat(author.waitTask(save.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        author.ok(author.post("/api/apps/" + appId + "/cloud/enable", Map.of()));
        return appId;
    }

    @Test
    void a1_concurrentWriteDuringRestoreNeverVanishesAndDoubleRestoreRejected() throws Exception {
        Client author = loginSso("author");
        String appId = createCloudApp(author, "并发恢复防丢数验证", REPAIR_SCHEMA, """
                { "tables": { "repair_orders": { "preset": "shared" }, "repair_dispatch": { "preset": "shared" } } }
                """);
        author.ok(author.post("/api/apps/" + appId + "/cloud/console/repair_orders/rows",
                Map.of("device_code", "BASE-01", "fault_desc", "基线工单", "status", "待接单")));
        String snapId = author.ok(author.post("/api/apps/" + appId + "/cloud/console/snapshots",
                Map.of("label", "基线1条"))).path("id").asText();
        author.ok(author.post("/api/apps/" + appId + "/cloud/console/repair_orders/rows",
                Map.of("device_code", "BEFORE-RESTORE", "fault_desc", "恢复前已有工单", "status", "待接单")));

        // 发布上线以便用真实 /__zhiye/db 并发写入
        JsonNode preq = author.ok(author.post("/api/apps/" + appId + "/publish-requests", Map.of("form", regForm("并发恢复验证", "共享报修表"))));
        JsonNode pub = author.ok(author.post("/api/admin/publish-requests/" + preq.path("id").asText() + "/approve", Map.of("comment", "ok")));
        String host = pub.path("siteUrl").asText().replace("http://", "").replace("/", "").replace(":8083", ":" + port);
        Map<String, String> siteHeaders = Map.of("Host", host, "X-Zhiye-Request", "1");

        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            // 场景 1：精准打到「备份完成后、清表前」窗口，同时发起 1 次报修写入 + 1 次重复恢复！
            CountDownLatch atWindow = new CountDownLatch(1);
            CountDownLatch releaseRestore = new CountDownLatch(1);
            snapshotService.setRestorePhaseHookForTest(phase -> {
                if ("after_backup_before_truncate".equals(phase)) {
                    atWindow.countDown();
                    try { releaseRestore.await(8, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                }
            });

            Future<Client.Res> restore1 = pool.submit(() ->
                    author.post("/api/apps/" + appId + "/cloud/console/snapshots/" + snapId + "/restore", Map.of()));
            assertThat(atWindow.await(8, TimeUnit.SECONDS)).isTrue();

            // 窗口内并发发起第 2 次恢复：必须立即被咨询锁拦截返回 409 RESTORE_IN_PROGRESS
            Client.Res restore2 = author.post("/api/apps/" + appId + "/cloud/console/snapshots/" + snapId + "/restore", Map.of());
            assertThat(restore2.status()).isEqualTo(409);
            assertThat(restore2.json().path("code").asText()).isEqualTo("RESTORE_IN_PROGRESS");

            // 窗口内并发发起报修人提交新工单（CONCURRENT-OK）：因表锁保护，排队等待恢复提交后安全落库，绝不静默丢失！
            Client reporter = client();
            Future<Client.Res> writeDuringWindow = pool.submit(() ->
                    reporter.send("POST", "/__zhiye/db/repair_orders",
                            Map.of("device_code", "CONCURRENT-OK", "fault_desc", "恢复窗口内提交", "status", "待接单"), siteHeaders));
            Thread.sleep(250);
            assertThat(writeDuringWindow.isDone()).isFalse(); // 确认已被 ACCESS EXCLUSIVE 锁挡在窗口外

            releaseRestore.countDown();
            Client.Res r1 = restore1.get(10, TimeUnit.SECONDS);
            Client.Res w1 = writeDuringWindow.get(10, TimeUnit.SECONDS);
            assertThat(r1.status()).isEqualTo(200);
            assertThat(r1.json().path("preBackupSnapshotId").asText()).isNotBlank();
            assertThat(w1.status()).isEqualTo(200);

            // 核对去向：恢复后保留了基线 BASE-01 + 并发安全写入的 CONCURRENT-OK，且 BEFORE-RESTORE 可在 preBackup 中追溯！
            JsonNode rowsAfter = author.ok(author.get("/api/apps/" + appId + "/cloud/console/repair_orders/rows"));
            assertThat(rowsAfter.path("total").asInt()).isEqualTo(2);
            assertThat(rowsAfter.path("rows").toString()).contains("BASE-01").contains("CONCURRENT-OK");
            String preBackupId = r1.json().path("preBackupSnapshotId").asText();
            String preBackupJson = jdbc.sql("select data_json::text from app_cloud_data_snapshot where id = ?")
                    .param(preBackupId).query(String.class).single();
            assertThat(preBackupJson).contains("BEFORE-RESTORE");

            // 场景 2：当恢复耗时超过写入 lock_timeout 时，并发写入返回明确 503 CLOUD_DATA_RESTORING 提示用户稍后重试
            CountDownLatch atWindow2 = new CountDownLatch(1);
            CountDownLatch release2 = new CountDownLatch(1);
            cloudService.setWriteLockTimeoutMsForTest(250);
            snapshotService.setRestorePhaseHookForTest(phase -> {
                if ("after_backup_before_truncate".equals(phase)) {
                    atWindow2.countDown();
                    try { release2.await(8, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                }
            });
            Future<Client.Res> slowRestore = pool.submit(() ->
                    author.post("/api/apps/" + appId + "/cloud/console/snapshots/" + snapId + "/restore", Map.of()));
            assertThat(atWindow2.await(8, TimeUnit.SECONDS)).isTrue();
            Client.Res rejectedWrite = reporter.send("POST", "/__zhiye/db/repair_orders",
                    Map.of("device_code", "CONCURRENT-TIMEOUT", "fault_desc", "超时应提示稍后重试", "status", "待接单"), siteHeaders);
            assertThat(rejectedWrite.status()).isEqualTo(503);
            assertThat(rejectedWrite.json().path("code").asText()).isEqualTo("CLOUD_DATA_RESTORING");
            assertThat(rejectedWrite.json().path("message").asText()).contains("稍后重试");
            release2.countDown();
            assertThat(slowRestore.get(10, TimeUnit.SECONDS).status()).isEqualTo(200);
        } finally {
            snapshotService.setRestorePhaseHookForTest(null);
            cloudService.setWriteLockTimeoutMsForTest(4000);
            pool.shutdownNow();
        }
    }

    @Test
    void a2_legacyMigrationHandlesSameRoleKeyExpansionApprovedHistoryAndSameVersionConsoleEdit() {
        Client author = loginSso("author");
        Client tech = loginSso("tech_li");
        Client newGuy = loginSso("tech_wang");

        // === 子场景 A：V3 与 V4 同名角色 technician，V4 给 technician 多开了 report 菜单，且有 V3 已审批发布单 ===
        String appId = createCloudApp(author, "老应用同名角色核对", REPAIR_SCHEMA, REPAIR_POLICIES_V3);
        String v2Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();
        author.ok(author.put("/api/apps/" + appId + "/access", Map.of(
                "level", "members",
                "members", List.of("reporter_zhang", "tech_li"),
                "admins", List.of(),
                "rbac", Map.of("menus", List.of(), "roles", List.of(),
                        "memberGrants", Map.of(
                                "reporter_zhang", Map.of("menus", List.of(), "roles", List.of("reporter")),
                                "tech_li", Map.of("menus", List.of(), "roles", List.of("technician"))
                        ))
        )));
        // 模拟 V3 曾通过老版 publish_request（无 submitted_snapshot，仅有 access_level + form_json.accessMembers）审批上线
        JsonNode prV2 = author.ok(author.post("/api/apps/" + appId + "/publish-requests", Map.of("form", regForm("老应用同名角色核对", "V2上线"))));
        String prV2Id = prV2.path("id").asText();
        author.ok(author.post("/api/admin/publish-requests/" + prV2Id + "/approve", Map.of("comment", "ok")));
        // 抹去 V75 快照列以模拟 pre-V75 老审批单
        jdbc.sql("update publish_request set submitted_snapshot = null, effective_snapshot = null where id = ?").param(prV2Id).update();

        // 推进到 V3 草稿：同名角色 technician 扩张了 report 菜单，且控制台新增成员 tech_wang + 覆盖了自定义角色 technician
        JsonNode saveV3 = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v2Id,
                "files", List.of(Map.of("path", "cloud/policies.json", "content", REPAIR_POLICIES_V4_EXPANDED_TECH))
        )));
        assertThat(author.waitTask(saveV3.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        String v3Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();

        author.ok(author.put("/api/apps/" + appId + "/access", Map.of(
                "level", "members",
                "members", List.of("reporter_zhang", "tech_li", "tech_wang"),
                "admins", List.of(),
                "rbac", Map.of(
                        "menus", List.of(),
                        "roles", List.of(Map.of("key", "technician", "label", "维修员", "menus", List.of("repair_bench", "report"))),
                        "memberGrants", Map.of(
                                "reporter_zhang", Map.of("menus", List.of(), "roles", List.of("reporter")),
                                "tech_li", Map.of("menus", List.of(), "roles", List.of("technician"))
                        ))
        )));
        // 模拟老库升级前：无 app_release_snapshot，published_cloud_state = uninitialized
        jdbc.sql("delete from app_release_snapshot where app_id = ?").param(appId).update();
        jdbc.sql("update app set published_version_id = ?, current_version_id = ?, published_cloud_state = 'uninitialized', published_reconcile_audit = null where id = ?")
                .params(v2Id, v3Id, appId).update();
        jdbc.sql("update app_cloud_table set published_columns = null, published_policy = null where app_id = ?").param(appId).update();
        cloudService.invalidateMetaCache(appId);

        Map<String, Object> audit = cloudService.reconcileLegacyPublishedApp(appId);
        assertThat(audit).isNotNull();
        // 1. 依据历史已审批发布单还原了成员名单：tech_wang 被隔离在线上之外！
        String slug = jdbc.sql("select slug from app where id = ?").param(appId).query(String.class).single();
        String host = slug + ".localhost:" + port;
        Map<String, String> siteHeaders = Map.of("Host", host, "X-Zhiye-Request", "1");
        assertThat(enterSite(newGuy, host, "/").status()).isEqualTo(403);
        assertThat(enterSite(tech, host, "/").status()).isEqualTo(200);
        // 2. 同名角色 technician 在线上严格保持 [repair_bench]，不能访问 V4 给它多开的 report / repair_orders！
        JsonNode techMe = tech.ok(tech.send("GET", "/__zhiye/me", null, siteHeaders));
        assertThat(techMe.path("user").path("menus").toString()).contains("repair_bench").doesNotContain("report");
        assertThat(tech.send("GET", "/__zhiye/db/repair_orders", null, siteHeaders).status()).isEqualTo(403);
        // 3. 审计结果清晰区分「有依据」「待确认差异」「实际生效值」「需人工核对」
        JsonNode accessView = author.ok(author.get("/api/apps/" + appId + "/access")).path("legacyReconcileAudit");
        assertThat(accessView.path("effectivePublished").path("basisSource").asText()).isEqualTo("approved_publish_request_partial");
        assertThat(accessView.path("verifiedBasis").toString())
                .contains("access_restored_from_approved_request")
                .contains("same_role_restored_from_git:technician");
        assertThat(accessView.path("pendingDiffs").toString())
                .contains("tech_wang")
                .contains("technician");
        assertThat(accessView.path("manualReviewItems").toString())
                .contains("same_role_console_override_uncertain:technician")
                .contains("site_access_history_unavailable");

        // === 子场景 B：代码版本号未变（published == current），但在控制台改过访问名单且无历史审批快照 ===
        String app2 = createCloudApp(author, "同版本改名单核对", REPAIR_SCHEMA, REPAIR_POLICIES_V3);
        String verId = author.ok(author.get("/api/apps/" + app2)).path("currentVersion").path("id").asText();
        author.ok(author.put("/api/apps/" + app2 + "/access", Map.of(
                "level", "members", "members", List.of("reporter_zhang", "extra_console_user"), "admins", List.of()
        )));
        jdbc.sql("delete from app_release_snapshot where app_id = ?").param(app2).update();
        jdbc.sql("delete from publish_request where app_id = ?").param(app2).update();
        jdbc.sql("insert into deployment (id, app_id, version_id, build_id, status, url, created_at) "
                + "values (?, ?, ?, 'b', 'active', 'http://x/', now() - interval '2 hours')")
                .params("dep_same_" + app2, app2, verId).update();
        jdbc.sql("update app_site_access set updated_at = now() where app_id = ?").param(app2).update();
        jdbc.sql("update app set published_version_id = ?, current_version_id = ?, published_cloud_state = 'uninitialized', published_reconcile_audit = null where id = ?")
                .params(verId, verId, app2).update();
        cloudService.invalidateMetaCache(app2);

        Map<String, Object> sameAudit = cloudService.reconcileLegacyPublishedApp(app2);
        assertThat(sameAudit).isNotNull();
        assertThat(sameAudit.get("sameCodeVersionAccessChanged")).isEqualTo(true);
        assertThat(sameAudit.get("manualReviewItems").toString()).contains("same_version_console_access_edited").contains("extra_console_user");
    }

    @Test
    void a3_backupOutcomesVisibleAndConcurrentAdminReviewsPlusSecondDriftProtected() throws Exception {
        Client admin1 = loginSso("author");
        Client admin2 = loginSso("admin_two");
        String appId = createCloudApp(admin1, "备份可见与并发审批验证", REPAIR_SCHEMA, """
                { "tables": { "repair_orders": { "preset": "shared" }, "repair_dispatch": { "preset": "shared" } } }
                """);
        String v2Id = admin1.ok(admin1.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();
        admin1.ok(admin1.post("/api/apps/" + appId + "/cloud/console/repair_orders/rows",
                Map.of("device_code", "BK-01", "fault_desc", "测试", "status", "待接单")));

        // 首次上线 V2
        JsonNode pr1 = admin1.ok(admin1.post("/api/apps/" + appId + "/publish-requests", Map.of("form", regForm("备份可见验证", "首次上线"))));
        String pr1Id = pr1.path("id").asText();

        // 1. 双管理员并发处理同一张发布单（一个通过，一个驳回）：只有一个最终结果，另一方收到 409 ALREADY_REVIEWED
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            Future<Client.Res> fApprove = pool.submit(() -> {
                go.await();
                return admin1.post("/api/admin/publish-requests/" + pr1Id + "/approve", Map.of("comment", "admin1 approve"));
            });
            Future<Client.Res> fReject = pool.submit(() -> {
                go.await();
                return admin2.post("/api/admin/publish-requests/" + pr1Id + "/reject", Map.of("comment", "admin2 reject"));
            });
            go.countDown();
            Client.Res rA = fApprove.get(10, TimeUnit.SECONDS);
            Client.Res rR = fReject.get(10, TimeUnit.SECONDS);
            List<Integer> statuses = List.of(rA.status(), rR.status());
            assertThat(statuses).containsExactlyInAnyOrder(200, 409);
            Client.Res loser = rA.status() == 409 ? rA : rR;
            assertThat(loser.json().path("code").asText()).isEqualTo("ALREADY_REVIEWED");
            // 若驳回先胜出，补提一次正常上线 V2
            if (rR.status() == 200) {
                JsonNode pr1b = admin1.ok(admin1.post("/api/apps/" + appId + "/publish-requests", Map.of("form", regForm("备份可见验证", "首次上线重提"))));
                admin1.ok(admin1.post("/api/admin/publish-requests/" + pr1b.path("id").asText() + "/approve", Map.of("comment", "ok")));
            }
        } finally {
            pool.shutdownNow();
        }

        // 2. 升级到 V3：验证「打开差异后配置再次变化」强制要求刷新重新确认 + 备份状态 succeeded 可见
        JsonNode saveV3 = admin1.ok(admin1.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v2Id,
                "files", List.of(Map.of("path", "src/v.ts", "content", "export const V = 3;\n"))
        )));
        assertThat(admin1.waitTask(saveV3.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        admin1.ok(admin1.put("/api/apps/" + appId + "/access", Map.of("level", "members", "members", List.of("u1"), "admins", List.of())));
        JsonNode pr2 = admin1.ok(admin1.post("/api/apps/" + appId + "/publish-requests", Map.of("form", regForm("备份可见验证", "升级 V3"))));
        String pr2Id = pr2.path("id").asText();

        // 第一次变化（加 u2）
        admin1.ok(admin1.put("/api/apps/" + appId + "/access", Map.of("level", "members", "members", List.of("u1", "u2"), "admins", List.of())));
        JsonNode detailAfter1 = admin1.ok(admin1.get("/api/admin/publish-requests/" + pr2Id));
        String fp1 = detailAfter1.path("configDrift").path("currentFingerprint").asText();
        assertThat(fp1).isNotBlank();

        // 管理员打开抽屉看到 fp1 后，作者再次修改（加 u3）！
        admin1.ok(admin1.put("/api/apps/" + appId + "/access", Map.of("level", "members", "members", List.of("u1", "u2", "u3"), "admins", List.of())));
        // 用旧指纹 fp1 确认按最新配置发布：必须被 409 REVIEW_CONFIG_DRIFT 拦下！
        Client.Res staleConfirm = admin1.post("/api/admin/publish-requests/" + pr2Id + "/approve",
                Map.of("comment", "stale", "applyMode", "current", "expectedFingerprint", fp1));
        assertThat(staleConfirm.status()).isEqualTo(409);
        assertThat(staleConfirm.json().path("code").asText()).isEqualTo("REVIEW_CONFIG_DRIFT");

        // 刷新单条详情拿到最新指纹 fp2 再确认 → 成功，且返回 autoBackup.status == "succeeded" + effective_snapshot 与线上完全一致
        JsonNode detailAfter2 = admin1.ok(admin1.get("/api/admin/publish-requests/" + pr2Id));
        String fp2 = detailAfter2.path("configDrift").path("currentFingerprint").asText();
        assertThat(fp2).isNotEqualTo(fp1);
        JsonNode okPub = admin1.ok(admin1.post("/api/admin/publish-requests/" + pr2Id + "/approve",
                Map.of("comment", "fresh confirm", "applyMode", "current", "expectedFingerprint", fp2)));
        assertThat(okPub.path("autoBackup").path("status").asText()).isEqualTo("succeeded");
        assertThat(okPub.path("autoBackup").path("snapshotId").asText()).isNotBlank();
        assertThat(okPub.path("request").path("effectiveSnapshot").path("access").path("members").toString()).contains("u3");

        // 3. 切回 V2 时模拟自动备份超限（>10,000 行）→ rollback-live 成功且明确返回 autoBackup.status == "skipped_oversize"
        String schemaName = cloudService.forSite(appId).schema();
        jdbc.sql("insert into \"" + schemaName + "\".\"repair_orders\" (device_code, fault_desc, status) "
                + "select 'OV-' || g, 'bulk', '待接单' from generate_series(1, 10001) g").update();
        JsonNode rbPrev = admin1.ok(admin1.get("/api/apps/" + appId + "/versions/" + v2Id + "/rollback-preview"));
        assertThat(rbPrev.path("estimatedBackupStatus").asText()).isEqualTo("may_skip_oversize");
        JsonNode rbSkip = admin1.ok(admin1.post("/api/apps/" + appId + "/versions/" + v2Id + "/rollback-live", Map.of()));
        assertThat(rbSkip.path("autoBackup").path("status").asText()).isEqualTo("skipped_oversize");
        assertThat(rbSkip.path("autoBackup").path("nextAction").asText()).contains("CSV");

        // 4. 清理超限行，切回 V3 时模拟自动备份数据库异常 → 独立 REQUIRES_NEW 事务不污染外层回退，明确返回 autoBackup.status == "failed"
        jdbc.sql("delete from \"" + schemaName + "\".\"repair_orders\" where device_code like 'OV-%'").update();
        String v3Id = admin1.ok(admin1.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();
        jdbc.sql("""
                create or replace function fail_auto_bk_fn() returns trigger as $$
                begin
                  if new.trigger_kind = 'pre_rollback' then
                    raise exception 'simulated auto backup IO error';
                  end if;
                  return new;
                end;
                $$ language plpgsql
                """).update();
        jdbc.sql("drop trigger if exists trg_fail_auto_bk on app_cloud_data_snapshot").update();
        jdbc.sql("create trigger trg_fail_auto_bk before insert on app_cloud_data_snapshot "
                + "for each row execute function fail_auto_bk_fn()").update();
        try {
            JsonNode rbFail = admin1.ok(admin1.post("/api/apps/" + appId + "/versions/" + v3Id + "/rollback-live", Map.of()));
            assertThat(rbFail.path("ok").asBoolean()).isTrue();
            assertThat(rbFail.path("autoBackup").path("status").asText()).isEqualTo("failed");
            assertThat(rbFail.path("autoBackup").path("reason").asText()).contains("simulated auto backup IO error");
        } finally {
            jdbc.sql("drop trigger if exists trg_fail_auto_bk on app_cloud_data_snapshot").update();
            jdbc.sql("drop function if exists fail_auto_bk_fn()").update();
        }

        // 核对 release history 永久记录了三种备份状态
        JsonNode rels = admin1.ok(admin1.get("/api/apps/" + appId + "/releases"));
        String relsStr = rels.toString();
        assertThat(relsStr).contains("succeeded").contains("skipped_oversize").contains("failed");
    }
}
