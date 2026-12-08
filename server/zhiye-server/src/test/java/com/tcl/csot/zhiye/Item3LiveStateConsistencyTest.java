package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.entity.VersionRow;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.service.app.AppPublishLockService;
import com.tcl.csot.zhiye.service.app.AppService;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.service.cloud.LegacyReleaseReconciler;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.service.runtime.MonolithServiceManager;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import com.tcl.csot.zhiye.util.Ids;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Track A (Item 3) 线上运行态全链路一致性综合集成测试（隔离 Schema: ctx_item3_live）：
 * 1. 统一应用级发布生命周期锁（AppPublishLockService）：确定性 Latch 竞态验证
 *    adminApprove vs AdminService.unpublishApp / AppService.delete / CloudService.disable，
 *    以及 AdminService.unpublishApp vs rollbackLive，败者统一返回 409 PUBLISH_IN_PROGRESS 且无半成品状态；
 * 2. 老应用首次访问惰性对齐（reconcileLegacyPublishedApp）与并发 publish/approve 严格遵循
 *    AppPublishLock → schemaLock → DB 事务统一锁层级，零死锁、零锁反转、绝不覆盖新发布快照；
 * 3. 全栈单体服务在运行态切流后、DB 元数据提交失败时（含首次发布与升级发布），
 *    自动将实际 HTTP 运行进程回切至旧版（或首次发布停服清孤儿），且 DB 指针、审核单、权限、发布快照与审计日志 100% 一致；
 * 4. 审批「按最新配置发布（applyMode=current）」与「按提审快照发布（applyMode=submitted）」均校验物理 PG 列类型兼容性，
 *    不兼容时返回 409 SCHEMA_TYPE_INCOMPATIBLE 且 configDrift / releasePreview 明确暴露冲突字段并禁用按最新配置发布，修复后放行。
 */
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/zhiye_test?currentSchema=ctx_item3_live",
        "spring.flyway.schemas=ctx_item3_live",
        "zhiye.auth.mode=sso",
        "zhiye.auth.sso.user-info-url={self}/test-sso/self",
        "zhiye.auth.sso.gateway-url={self}/test-sso",
        "zhiye.admin.allow-login-names=author,admin_two",
        "zhiye.publish.review-required=true",
        "zhiye.workspace.max-apps=1000"
})
class Item3LiveStateConsistencyTest extends IntegrationTest {

    @Autowired AppPublishLockService publishLockService;
    @Autowired AppService appService;
    @Autowired AppRepository apps;
    @Autowired VersionRepository versions;
    @Autowired GitService git;
    @Autowired CloudService cloudService;
    @Autowired LegacyReleaseReconciler legacyReleaseReconciler;
    @Autowired MonolithServiceManager monolithService;
    @Autowired JdbcClient jdbc;

    private final List<String> createdServiceAppIds = new CopyOnWriteArrayList<>();

    @AfterEach
    void cleanup() {
        publishLockService.setLifecycleHookForTest(null);
        appService.setPublishLifecycleHookForTest(null);
        for (String appId : createdServiceAppIds) {
            try {
                apps.findById(appId).ifPresent(a -> monolithService.destroyForApp(a, true));
            } catch (Exception ignored) { }
        }
        createdServiceAppIds.clear();
    }

    private Client loginSso(String login) {
        Client c = client();
        var r = c.send("POST", "/api/auth/sso/callback", Map.of("accessToken", "tok-" + login), Map.of());
        assertThat(r.status()).isEqualTo(200);
        return c;
    }

    private String workspaceIdOf(Client c, String loginName) {
        c.ok(c.get("/api/apps"));
        return jdbc.sql("""
                select w.id from workspace w
                join app_user u on u.id = w.owner_user_id
                where lower(u.login_name) = lower(?)
                order by w.created_at asc
                limit 1
                """).param(loginName).query(String.class).single();
    }

    private Map<String, Object> regForm(String appName, String solution) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("appName", appName);
        f.put("department", "数字化与工业智能中心");
        f.put("businessBg", "Item 3 线上运行态一致性与物理列兼容校验验收。");
        f.put("painPoints", "防止并发变更错位、提交失败进程漂移、物理字段类型冲突。");
        f.put("solution", solution);
        f.put("expectedBenefit", "生产线上态、运行进程、权限快照与审计记录完全一致。");
        f.put("targetUsers", "部门或中心");
        f.put("deployMode", "托管部署");
        f.put("contacts", "author");
        f.put("expectedUntil", "2027-12-31");
        f.put("techAndData", "统一 AppPublishLockService + 物理列兼容检查。");
        return f;
    }

    private String createStaticApp(Client author, String name) {
        JsonNode app = author.ok(author.post("/api/apps", Map.of("prompt", name, "name", name)));
        String appId = app.path("id").asText();
        assertThat(author.waitTask(app.path("activeTask").path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode gen = author.ok(author.post("/api/apps/" + appId + "/generate", Map.of()));
        assertThat(author.waitTask(gen.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        return appId;
    }

    private String saveCode(Client author, String appId, String baseVersionId, List<Map<String, String>> files) {
        JsonNode save = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", baseVersionId,
                "files", files
        )));
        assertThat(author.waitTask(save.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        return author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();
    }

    private String submitReview(Client author, String appId, String appName, String solution) {
        JsonNode pr = author.ok(author.post("/api/apps/" + appId + "/publish-requests",
                Map.of("form", regForm(appName, solution))));
        return pr.path("id").asText();
    }

    private String submitAndApprove(Client author, String appId, String appName, String solution) {
        String reqId = submitReview(author, appId, appName, solution);
        author.ok(author.post("/api/admin/publish-requests/" + reqId + "/approve", Map.of("comment", "approved")));
        return reqId;
    }

    private String createNodeServiceApp(String wsId, String name) {
        if (createdServiceAppIds.isEmpty()) {
            jdbc.sql("delete from app_service where app_id in (select id from app where workspace_id = ? and slug like 'it3-svc-%')").param(wsId).update();
            jdbc.sql("update app set deleted_at = now() where workspace_id = ? and slug like 'it3-svc-%' and deleted_at is null").param(wsId).update();
        }
        String appId = Ids.newId("app");
        String slug = "it3-svc-" + appId.substring(Math.max(0, appId.length() - 6)).toLowerCase(Locale.ROOT);
        apps.insert(new AppRow(
                appId, wsId, name, true, "全栈应用", name, name, "", "lavender",
                false, "适中", "auto", false, "ready", "generate", "Node.js",
                "service", true, slug, List.of(), null, null, null, null, null
        ));
        createdServiceAppIds.add(appId);
        return appId;
    }

    private VersionRow commitNodeVersion(String appId, int num, String marker) throws Exception {
        Path tmp = Files.createTempDirectory("zhiye-it3-node-");
        try {
            if (num == 1) git.initEmpty(appId);
            git.checkout(appId, null, tmp, "service");
            Files.writeString(tmp.resolve("package.json"), """
                    {
                      "name": "it3-service-demo",
                      "version": "1.0.0",
                      "scripts": { "start": "node server.js" }
                    }
                    """, StandardCharsets.UTF_8);
            Files.writeString(tmp.resolve("server.js"), """
                    const http = require('http');
                    const port = Number(process.env.PORT || 8080);
                    const server = http.createServer((req, res) => {
                      if (req.url === '/api/version') {
                        res.writeHead(200, { 'Content-Type': 'text/plain' });
                        res.end('%s');
                        return;
                      }
                      res.writeHead(200, { 'Content-Type': 'application/json' });
                      res.end(JSON.stringify({ ok: true, version: '%s' }));
                    });
                    server.listen(port, '127.0.0.1');
                    """.formatted(marker, marker), StandardCharsets.UTF_8);
            var cr = git.commitWorkspace(appId, tmp, "commit " + marker, "it3-" + num);
            VersionRow v = versions.insert(appId, "V" + num + " " + marker, "generate", cr.commit(), cr.tree(), null, null, null, null);
            jdbc.sql("update app set current_version_id = ?, phase = 'ready', updated_at = now() where id = ?")
                    .params(v.id(), appId).update();
            return v;
        } finally {
            GitService.deleteRecursively(tmp);
        }
    }

    private static String httpGetText(String url) throws Exception {
        HttpClient hc = HttpClient.newHttpClient();
        HttpResponse<String> resp = hc.send(
                HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).as("GET " + url).isEqualTo(200);
        return resp.body();
    }

    @Test
    void t1_crossOperationRacesWithAdminForceUnpublishDeleteAndCloudToggle() throws Exception {
        Client author = loginSso("author");
        Client admin2 = loginSso("admin_two");
        String appId = createStaticApp(author, "统一锁跨操作竞态验收");
        String v1Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();

        String v2Id = saveCode(author, appId, v1Id, List.of(
                Map.of("path", "cloud/schema.sql", "content", "create table repair_orders (title text);\n"),
                Map.of("path", "cloud/policies.json", "content", "{\"tables\":{\"repair_orders\":{\"preset\":\"shared\"}}}")
        ));
        author.ok(author.post("/api/apps/" + appId + "/cloud/enable", Map.of()));
        author.ok(author.put("/api/apps/" + appId + "/access", Map.of(
                "level", "members", "members", List.of("alice"), "admins", List.of())));
        submitAndApprove(author, appId, "统一锁跨操作竞态验收", "V2 初始上线");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // === (a) adminApprove(V3) in-flight vs AdminService.unpublishApp ===
            String v3Id = saveCode(author, appId, v2Id, List.of(
                    Map.of("path", "src/marker.ts", "content", "export const VER = 'V3';\n")
            ));
            author.ok(author.put("/api/apps/" + appId + "/access", Map.of(
                    "level", "members", "members", List.of("alice", "bob"), "admins", List.of())));
            String prV3Id = submitReview(author, appId, "统一锁跨操作竞态验收", "V3 上线");

            CountDownLatch approveEnteredA = new CountDownLatch(1);
            CountDownLatch releaseApproveA = new CountDownLatch(1);
            AtomicBoolean armedA = new AtomicBoolean(true);
            publishLockService.setLifecycleHookForTest(phase -> {
                if ("publish:after_deploy_before_db".equals(phase) && armedA.compareAndSet(true, false)) {
                    approveEnteredA.countDown();
                    try { releaseApproveA.await(15, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                }
            });

            Future<Client.Res> approveAFut = pool.submit(() ->
                    admin2.post("/api/admin/publish-requests/" + prV3Id + "/approve", Map.of("comment", "approve v3")));
            assertThat(approveEnteredA.await(15, TimeUnit.SECONDS)).as("应命中 V3 publish:after_deploy_before_db").isTrue();

            Client.Res forceUnpubLost = admin2.post("/api/admin/apps/" + appId + "/unpublish", Map.of());
            assertThat(forceUnpubLost.status()).isEqualTo(409);
            assertThat(forceUnpubLost.code()).isEqualTo("PUBLISH_IN_PROGRESS");
            assertThat(forceUnpubLost.json().path("message").asText()).contains("审批发布上线");

            releaseApproveA.countDown();
            assertThat(approveAFut.get(15, TimeUnit.SECONDS).status()).isEqualTo(200);
            publishLockService.setLifecycleHookForTest(null);

            assertThat(apps.findById(appId).orElseThrow().publishedVersionId()).isEqualTo(v3Id);
            assertThat(jdbc.sql("select version_id from deployment where app_id = ? and status = 'active'")
                    .param(appId).query(String.class).single()).isEqualTo(v3Id);
            assertThat(jdbc.sql("select published_members::text from app_site_access where app_id = ?")
                    .param(appId).query(String.class).single()).contains("alice", "bob");
            assertThat(jdbc.sql("select count(*) from admin_audit_log where target_id = ? and action = 'PUBLISH_APPROVE'")
                    .param(prV3Id).query(Long.class).single()).isEqualTo(1L);
            assertThat(jdbc.sql("select count(*) from admin_audit_log where target_id = ? and action = 'APP_UNPUBLISH'")
                    .param(appId).query(Long.class).single()).isEqualTo(0L);
            assertThat(jdbc.sql("select count(*) from app_publish_lock where app_id = ?")
                    .param(appId).query(Long.class).single()).isEqualTo(0L);

            // === (b) adminApprove(V4) in-flight vs AppService.delete ===
            String v4Id = saveCode(author, appId, v3Id, List.of(
                    Map.of("path", "src/marker.ts", "content", "export const VER = 'V4';\n")
            ));
            String prV4Id = submitReview(author, appId, "统一锁跨操作竞态验收", "V4 上线");

            CountDownLatch approveEnteredB = new CountDownLatch(1);
            CountDownLatch releaseApproveB = new CountDownLatch(1);
            AtomicBoolean armedB = new AtomicBoolean(true);
            publishLockService.setLifecycleHookForTest(phase -> {
                if ("publish:after_lock".equals(phase) && armedB.compareAndSet(true, false)) {
                    approveEnteredB.countDown();
                    try { releaseApproveB.await(15, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                }
            });

            Future<Client.Res> approveBFut = pool.submit(() ->
                    admin2.post("/api/admin/publish-requests/" + prV4Id + "/approve", Map.of("comment", "approve v4")));
            assertThat(approveEnteredB.await(15, TimeUnit.SECONDS)).as("应命中 V4 publish:after_lock").isTrue();

            Client.Res deleteLost = author.delete("/api/apps/" + appId);
            assertThat(deleteLost.status()).isEqualTo(409);
            assertThat(deleteLost.code()).isEqualTo("PUBLISH_IN_PROGRESS");

            releaseApproveB.countDown();
            assertThat(approveBFut.get(15, TimeUnit.SECONDS).status()).isEqualTo(200);
            publishLockService.setLifecycleHookForTest(null);

            AppRow afterB = apps.findById(appId).orElseThrow();
            assertThat(afterB.deletedAt()).as("并发删除被拒绝后应用不得处于半删除状态").isNull();
            assertThat(afterB.publishedVersionId()).isEqualTo(v4Id);
            assertThat(jdbc.sql("select count(*) from app_publish_lock where app_id = ?")
                    .param(appId).query(Long.class).single()).isEqualTo(0L);

            // === (c) adminApprove(V5) in-flight vs CloudService.disable ===
            String v5Id = saveCode(author, appId, v4Id, List.of(
                    Map.of("path", "src/marker.ts", "content", "export const VER = 'V5';\n")
            ));
            String prV5Id = submitReview(author, appId, "统一锁跨操作竞态验收", "V5 上线");

            CountDownLatch approveEnteredC = new CountDownLatch(1);
            CountDownLatch releaseApproveC = new CountDownLatch(1);
            AtomicBoolean armedC = new AtomicBoolean(true);
            publishLockService.setLifecycleHookForTest(phase -> {
                if ("publish:after_lock".equals(phase) && armedC.compareAndSet(true, false)) {
                    approveEnteredC.countDown();
                    try { releaseApproveC.await(15, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                }
            });

            Future<Client.Res> approveCFut = pool.submit(() ->
                    admin2.post("/api/admin/publish-requests/" + prV5Id + "/approve", Map.of("comment", "approve v5")));
            assertThat(approveEnteredC.await(15, TimeUnit.SECONDS)).as("应命中 V5 publish:after_lock").isTrue();

            Client.Res cloudDisableLost = author.post("/api/apps/" + appId + "/cloud/disable", Map.of());
            assertThat(cloudDisableLost.status()).isEqualTo(409);
            assertThat(cloudDisableLost.code()).isEqualTo("PUBLISH_IN_PROGRESS");

            releaseApproveC.countDown();
            assertThat(approveCFut.get(15, TimeUnit.SECONDS).status()).isEqualTo(200);
            publishLockService.setLifecycleHookForTest(null);

            assertThat(apps.findById(appId).orElseThrow().publishedVersionId()).isEqualTo(v5Id);
            assertThat(cloudService.isOn(appId)).as("审批发布进行中被拒绝的关闭云服务不得生效").isTrue();
            assertThat(cloudService.tables(appId, true)).extracting(m -> m.get("name")).containsExactly("repair_orders");
            assertThat(jdbc.sql("select count(*) from app_publish_lock where app_id = ?")
                    .param(appId).query(Long.class).single()).isEqualTo(0L);

            // === (d) AdminService.unpublishApp in-flight vs rollbackLive ===
            CountDownLatch unpubEnteredD = new CountDownLatch(1);
            CountDownLatch releaseUnpubD = new CountDownLatch(1);
            AtomicBoolean armedD = new AtomicBoolean(true);
            publishLockService.setLifecycleHookForTest(phase -> {
                if ("admin_unpublish:after_stop_before_db".equals(phase) && armedD.compareAndSet(true, false)) {
                    unpubEnteredD.countDown();
                    try { releaseUnpubD.await(15, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                }
            });

            Future<Client.Res> adminUnpubFut = pool.submit(() ->
                    admin2.post("/api/admin/apps/" + appId + "/unpublish", Map.of()));
            assertThat(unpubEnteredD.await(15, TimeUnit.SECONDS)).as("应命中 admin_unpublish:after_stop_before_db").isTrue();

            Client.Res rollbackLost = author.post("/api/apps/" + appId + "/versions/" + v3Id + "/rollback-live", Map.of());
            assertThat(rollbackLost.status()).isEqualTo(409);
            assertThat(rollbackLost.code()).isEqualTo("PUBLISH_IN_PROGRESS");
            assertThat(rollbackLost.json().path("message").asText()).contains("管理员强制下线");

            releaseUnpubD.countDown();
            assertThat(adminUnpubFut.get(15, TimeUnit.SECONDS).status()).isEqualTo(200);
            publishLockService.setLifecycleHookForTest(null);

            assertThat(apps.findById(appId).orElseThrow().publishedVersionId()).isNull();
            assertThat(jdbc.sql("select count(*) from deployment where app_id = ? and status = 'active'")
                    .param(appId).query(Long.class).single()).isEqualTo(0L);
            assertThat(jdbc.sql("select count(*) from admin_audit_log where target_id = ? and action = 'APP_UNPUBLISH'")
                    .param(appId).query(Long.class).single()).isEqualTo(1L);
            assertThat(jdbc.sql("select count(*) from app_publish_lock where app_id = ?")
                    .param(appId).query(Long.class).single()).isEqualTo(0L);
        } finally {
            publishLockService.setLifecycleHookForTest(null);
            pool.shutdownNow();
        }
    }

    @Test
    void t2_legacyFirstAccessReconcileCoordinatesWithConcurrentPublishWithoutDeadlock() throws Exception {
        Client author = loginSso("author");
        Client admin2 = loginSso("admin_two");
        String appId = createStaticApp(author, "老应用惰性对齐锁协同验收");
        String v1Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();

        // V2 正式发布：仅含 tickets(title)
        String v2Id = saveCode(author, appId, v1Id, List.of(
                Map.of("path", "cloud/schema.sql", "content", "create table tickets (title text);\n"),
                Map.of("path", "cloud/policies.json", "content", "{\"tables\":{\"tickets\":{\"preset\":\"shared\"}}}")
        ));
        author.ok(author.post("/api/apps/" + appId + "/cloud/enable", Map.of()));
        submitAndApprove(author, appId, "老应用惰性对齐锁协同验收", "V2 上线");

        // V3 草稿分叉：新增 tickets.draft_note 与新表 draft_only
        String v3Id = saveCode(author, appId, v2Id, List.of(
                Map.of("path", "cloud/schema.sql", "content",
                        "create table tickets (title text, draft_note text);\ncreate table draft_only (x text);\n"),
                Map.of("path", "cloud/policies.json", "content",
                        "{\"tables\":{\"tickets\":{\"preset\":\"shared\"},\"draft_only\":{\"preset\":\"shared\"}}}")
        ));
        String prV3Id = submitReview(author, appId, "老应用惰性对齐锁协同验收", "V3 升级上线");

        // 模拟遗留未初始化分叉老应用状态
        jdbc.sql("delete from app_release_snapshot where app_id = ?").param(appId).update();
        jdbc.sql("update app_cloud_table set published_columns = null, published_policy = null where app_id = ?").param(appId).update();
        jdbc.sql("update app set published_cloud_state = 'uninitialized', published_reconcile_audit = null where id = ?").param(appId).update();
        cloudService.invalidateMetaCache(appId);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // === 子场景 A：reconcileLegacyPublishedApp 先持锁，并发 adminApprove 立即收到 409 PUBLISH_IN_PROGRESS，零死锁 ===
            CountDownLatch recEntered = new CountDownLatch(1);
            CountDownLatch releaseRec = new CountDownLatch(1);
            AtomicBoolean armedRec = new AtomicBoolean(true);
            publishLockService.setLifecycleHookForTest(phase -> {
                if ("legacy_reconcile:after_lock".equals(phase) && armedRec.compareAndSet(true, false)) {
                    recEntered.countDown();
                    try { releaseRec.await(15, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                }
            });

            Future<Map<String, Object>> recFut = pool.submit(() -> legacyReleaseReconciler.reconcileApp(appId));
            assertThat(recEntered.await(15, TimeUnit.SECONDS)).as("应命中 legacy_reconcile:after_lock").isTrue();

            Client.Res approveLost = admin2.post("/api/admin/publish-requests/" + prV3Id + "/approve", Map.of("comment", "race"));
            assertThat(approveLost.status()).isEqualTo(409);
            assertThat(approveLost.code()).isEqualTo("PUBLISH_IN_PROGRESS");
            assertThat(approveLost.json().path("message").asText()).contains("老应用线上快照对齐");

            releaseRec.countDown();
            Map<String, Object> recAudit = recFut.get(15, TimeUnit.SECONDS);
            publishLockService.setLifecycleHookForTest(null);

            assertThat(recAudit).isNotNull();
            assertThat(jdbc.sql("select published_cloud_state from app where id = ?").param(appId).query(String.class).single())
                    .isEqualTo("reconciled_from_git");
            assertThat(cloudService.tables(appId, true)).extracting(m -> m.get("name")).containsExactly("tickets");
            assertThat(jdbc.sql("select status from publish_request where id = ?").param(prV3Id).query(String.class).single())
                    .isEqualTo("pending");

            // === 子场景 B：adminApprove(V3) 先持锁，并发首次访问 reconcileLegacyPublishedApp 干净跳过，绝不死锁且不覆盖新发布快照 ===
            jdbc.sql("delete from app_release_snapshot where app_id = ?").param(appId).update();
            jdbc.sql("update app_cloud_table set published_columns = null, published_policy = null where app_id = ?").param(appId).update();
            jdbc.sql("update app set published_cloud_state = 'uninitialized', published_reconcile_audit = null where id = ?").param(appId).update();
            cloudService.invalidateMetaCache(appId);

            CountDownLatch pubEntered = new CountDownLatch(1);
            CountDownLatch releasePub = new CountDownLatch(1);
            AtomicBoolean armedPub = new AtomicBoolean(true);
            publishLockService.setLifecycleHookForTest(phase -> {
                if ("publish:after_lock".equals(phase) && armedPub.compareAndSet(true, false)) {
                    pubEntered.countDown();
                    try { releasePub.await(15, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                }
            });

            Future<Client.Res> approveFut = pool.submit(() ->
                    admin2.post("/api/admin/publish-requests/" + prV3Id + "/approve", Map.of("comment", "approve v3")));
            assertThat(pubEntered.await(15, TimeUnit.SECONDS)).as("应命中 publish:after_lock").isTrue();

            // 并发惰性对齐必须非阻塞干净跳过（5 秒内必返回 null，绝不与 publish 互相等待死锁）
            Future<Map<String, Object>> skippedRecFut = pool.submit(() -> cloudService.reconcileLegacyPublishedApp(appId));
            Map<String, Object> skippedRes = skippedRecFut.get(5, TimeUnit.SECONDS);
            assertThat(skippedRes).as("活跃发布期间惰性对齐应安全跳过").isNull();

            releasePub.countDown();
            Client.Res approveRes = approveFut.get(15, TimeUnit.SECONDS);
            publishLockService.setLifecycleHookForTest(null);
            assertThat(approveRes.status()).isEqualTo(200);

            assertThat(apps.findById(appId).orElseThrow().publishedVersionId()).isEqualTo(v3Id);
            assertThat(jdbc.sql("select published_cloud_state from app where id = ?").param(appId).query(String.class).single())
                    .isEqualTo("initialized");
            assertThat(cloudService.tables(appId, true)).extracting(m -> m.get("name"))
                    .containsExactlyInAnyOrder("tickets", "draft_only");

            // 发布完成后再次触发 reconcileLegacyPublishedApp，见已 initialized 立即返回且不覆盖 V3 快照
            assertThat(cloudService.reconcileLegacyPublishedApp(appId)).isNull();
            assertThat(cloudService.tables(appId, true)).extracting(m -> m.get("name"))
                    .containsExactlyInAnyOrder("tickets", "draft_only");
            assertThat(jdbc.sql("select count(*) from app_publish_lock where app_id = ?")
                    .param(appId).query(Long.class).single()).isEqualTo(0L);
        } finally {
            publishLockService.setLifecycleHookForTest(null);
            pool.shutdownNow();
        }
    }

    @Test
    void t3_fullstackPostDeployMetadataCommitFailureRevertsRunningServiceAndKeepsAllStateConsistent() throws Exception {
        Client author = loginSso("author");
        Client admin2 = loginSso("admin_two");
        String wsId = workspaceIdOf(author, "author");

        // === 子场景 A：V2 已线上运行，审批 V3 在 deploy 完成后、DB 元数据提交前注入异常 → 实测 HTTP 进程自动回切回 svc-v2 ===
        String appId = createNodeServiceApp(wsId, "全栈提交失败自动回切验收");
        commitNodeVersion(appId, 1, "svc-v1");
        VersionRow v2 = commitNodeVersion(appId, 2, "svc-v2");
        author.ok(author.put("/api/apps/" + appId + "/access", Map.of(
                "level", "members", "members", List.of("alice"), "admins", List.of())));
        monolithService.deployPreview(apps.findById(appId).orElseThrow(), v2);
        submitAndApprove(author, appId, "全栈提交失败自动回切验收", "V2 正式上线");

        var v2LiveSvc = monolithService.find(appId).orElseThrow();
        assertThat(v2LiveSvc.runningVersionId()).isEqualTo(v2.id());
        assertThat(httpGetText(v2LiveSvc.endpointUrl() + "/api/version")).isEqualTo("svc-v2");

        // 准备 V3（新访问成员 alice + bob）并提交审批单
        VersionRow v3 = commitNodeVersion(appId, 3, "svc-v3");
        author.ok(author.put("/api/apps/" + appId + "/access", Map.of(
                "level", "members", "members", List.of("alice", "bob"), "admins", List.of())));
        monolithService.deployPreview(apps.findById(appId).orElseThrow(), v3);
        String prV3Id = submitReview(author, appId, "全栈提交失败自动回切验收", "V3 升级上线");

        AtomicBoolean sawV3RunningBeforeFailure = new AtomicBoolean(false);
        publishLockService.setLifecycleHookForTest(phase -> {
            if ("publish:after_deploy_before_db".equals(phase)) {
                try {
                    var midSvc = monolithService.find(appId).orElseThrow();
                    String body = httpGetText(midSvc.endpointUrl() + "/api/version");
                    if ("svc-v3".equals(body) && v3.id().equals(midSvc.runningVersionId())) {
                        sawV3RunningBeforeFailure.set(true);
                    }
                } catch (Exception e) {
                    throw new RuntimeException("探活 V3 失败", e);
                }
                throw new IllegalStateException("simulated metadata commit failure after fullstack deploy");
            }
        });

        Client.Res failedApprove = admin2.post("/api/admin/publish-requests/" + prV3Id + "/approve", Map.of("comment", "approve v3"));
        publishLockService.setLifecycleHookForTest(null);

        assertThat(sawV3RunningBeforeFailure.get()).as("故障注入点应晚于 V3 实际运行切流").isTrue();
        assertThat(failedApprove.status()).isGreaterThanOrEqualTo(500);

        // 校验运行进程与全部 DB 元数据 100% 保持在 V2！
        var revertedSvc = monolithService.find(appId).orElseThrow();
        assertThat(revertedSvc.runningVersionId()).isEqualTo(v2.id());
        assertThat(revertedSvc.status()).isEqualTo("running");
        assertThat(httpGetText(revertedSvc.endpointUrl() + "/api/version"))
                .as("实际运行的 HTTP 后端服务必须已回切至 svc-v2")
                .isEqualTo("svc-v2");
        assertThat(apps.findById(appId).orElseThrow().publishedVersionId()).isEqualTo(v2.id());
        assertThat(jdbc.sql("select version_id from deployment where app_id = ? and status = 'active'")
                .param(appId).query(String.class).single()).isEqualTo(v2.id());
        assertThat(jdbc.sql("select status from publish_request where id = ?")
                .param(prV3Id).query(String.class).single()).isEqualTo("pending");
        String pubMembers = jdbc.sql("select published_members::text from app_site_access where app_id = ?")
                .param(appId).query(String.class).single();
        assertThat(pubMembers).contains("alice").doesNotContain("bob");
        String latestSnapVer = jdbc.sql("select version_id from app_release_snapshot where app_id = ? order by created_at desc limit 1")
                .param(appId).query(String.class).single();
        assertThat(latestSnapVer).isEqualTo(v2.id());
        assertThat(jdbc.sql("select count(*) from app_release_snapshot where app_id = ? and version_id = ?")
                .params(appId, v3.id()).query(Long.class).single()).isEqualTo(0L);
        assertThat(jdbc.sql("select count(*) from admin_audit_log where target_id = ? and action = 'PUBLISH_APPROVE'")
                .param(prV3Id).query(Long.class).single()).isEqualTo(0L);
        assertThat(jdbc.sql("select count(*) from app_publish_lock where app_id = ?")
                .param(appId).query(Long.class).single()).isEqualTo(0L);

        // === 子场景 B：首次发布（prevPubVid == null）在 deploy 后 DB 提交失败 → 必须停止孤儿线上服务 ===
        String firstAppId = createNodeServiceApp(wsId, "全栈首发布失败停孤儿验收");
        VersionRow firstV1 = commitNodeVersion(firstAppId, 1, "first-v1");
        String firstSlug = apps.findById(firstAppId).orElseThrow().slug();
        String prFirstId = submitReview(author, firstAppId, "全栈首发布失败停孤儿验收", "首次发布 V1");

        AtomicBoolean sawFirstV1Live = new AtomicBoolean(false);
        publishLockService.setLifecycleHookForTest(phase -> {
            if ("publish:after_deploy_before_db".equals(phase)) {
                try {
                    var midSvc = monolithService.find(firstAppId).orElseThrow();
                    if ("first-v1".equals(httpGetText(midSvc.endpointUrl() + "/api/version"))) {
                        sawFirstV1Live.set(true);
                    }
                } catch (Exception e) {
                    throw new RuntimeException("探活 first-v1 失败", e);
                }
                throw new IllegalStateException("simulated first publish DB commit failure");
            }
        });

        Client.Res firstFailed = admin2.post("/api/admin/publish-requests/" + prFirstId + "/approve", Map.of("comment", "first fail"));
        publishLockService.setLifecycleHookForTest(null);

        assertThat(sawFirstV1Live.get()).isTrue();
        assertThat(firstFailed.status()).isGreaterThanOrEqualTo(500);
        assertThat(firstV1.id()).isNotBlank();
        assertThat(monolithService.isRunningNow(firstAppId, firstSlug))
                .as("首次发布提交失败后不得残留孤儿运行实例").isFalse();
        var firstSvc = monolithService.find(firstAppId).orElseThrow();
        assertThat(firstSvc.runningVersionId()).isNull();
        assertThat(firstSvc.status()).isEqualTo("stopped");
        assertThat(apps.findById(firstAppId).orElseThrow().publishedVersionId()).isNull();
        assertThat(jdbc.sql("select status from publish_request where id = ?")
                .param(prFirstId).query(String.class).single()).isEqualTo("pending");
        assertThat(jdbc.sql("select count(*) from app_publish_lock where app_id = ?")
                .param(firstAppId).query(Long.class).single()).isEqualTo(0L);
    }

    @Test
    void t4_fieldTypeIncompatibilityBlocksApplyCurrentUntilResolved() {
        Client author = loginSso("author");
        Client admin2 = loginSso("admin_two");
        String appId = createStaticApp(author, "物理列类型兼容校验验收");
        String v1Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();

        // V2 创建物理表 repair_orders(title text, priority int) 并正式上线
        String v2Id = saveCode(author, appId, v1Id, List.of(
                Map.of("path", "cloud/schema.sql", "content", """
                        create table repair_orders (
                          title text,
                          priority int
                        );
                        """),
                Map.of("path", "cloud/policies.json", "content", """
                        { "tables": { "repair_orders": { "preset": "shared" } } }
                        """)
        ));
        author.ok(author.post("/api/apps/" + appId + "/cloud/enable", Map.of()));
        author.ok(author.put("/api/apps/" + appId + "/access", Map.of(
                "level", "login", "members", List.of(), "admins", List.of())));
        submitAndApprove(author, appId, "物理列类型兼容校验验收", "V2 创建 repair_orders(priority int)");

        // V3 草稿将 priority 改为不兼容类型 text（物理列仍为 integer）
        String v3Id = saveCode(author, appId, v2Id, List.of(
                Map.of("path", "cloud/schema.sql", "content", """
                        create table repair_orders (
                          title text,
                          priority text
                        );
                        """)
        ));

        // 1. releasePreview 立即暴露 currentSchemaIncompatible=true / canApplyCurrent=false
        JsonNode reqListPreview = author.ok(author.get("/api/apps/" + appId + "/publish-requests")).path("releasePreview");
        assertThat(reqListPreview.path("currentSchemaIncompatible").asBoolean()).isTrue();
        assertThat(reqListPreview.path("canApplyCurrent").asBoolean()).isFalse();
        assertThat(reqListPreview.path("currentSchemaIncompatibilities").toString())
                .contains("repair_orders").contains("priority").contains("int").contains("text");

        // 2. 提交 V3 发布审核，检查 configDrift 并验证 applyMode="current" 与 applyMode="submitted" 均被 409 SCHEMA_TYPE_INCOMPATIBLE 拦截
        String prV3Id = submitReview(author, appId, "物理列类型兼容校验验收", "V3 修改 priority 为 text");
        JsonNode detailV3 = admin2.ok(admin2.get("/api/admin/publish-requests/" + prV3Id));
        JsonNode driftV3 = detailV3.path("configDrift");
        assertThat(driftV3.path("currentSchemaIncompatible").asBoolean()).isTrue();
        assertThat(driftV3.path("canApplyCurrent").asBoolean()).isFalse();
        assertThat(driftV3.path("currentSchemaIncompatibilities").toString())
                .contains("repair_orders").contains("priority").contains("int").contains("text");
        String fpV3 = driftV3.path("currentFingerprint").asText();

        Client.Res rejectCurrent = admin2.post("/api/admin/publish-requests/" + prV3Id + "/approve", Map.of(
                "comment", "try current", "applyMode", "current", "expectedFingerprint", fpV3));
        assertThat(rejectCurrent.status()).isEqualTo(409);
        assertThat(rejectCurrent.code()).isEqualTo("SCHEMA_TYPE_INCOMPATIBLE");
        assertThat(rejectCurrent.json().path("message").asText())
                .contains("repair_orders").contains("priority").contains("int").contains("text");

        Client.Res rejectSubmitted = admin2.post("/api/admin/publish-requests/" + prV3Id + "/approve", Map.of(
                "comment", "try submitted", "applyMode", "submitted"));
        assertThat(rejectSubmitted.status()).isEqualTo(409);
        assertThat(rejectSubmitted.code()).isEqualTo("SCHEMA_TYPE_INCOMPATIBLE");
        assertThat(apps.findById(appId).orElseThrow().publishedVersionId()).isEqualTo(v2Id);

        // 3. 恢复方式 A：撤回 V3，在 V4 将 cloud/schema.sql 改回兼容的 priority int，刷新指纹后按最新配置审批成功
        author.ok(author.post("/api/apps/" + appId + "/publish-requests/" + prV3Id + "/cancel", Map.of()));
        String v4Id = saveCode(author, appId, v3Id, List.of(
                Map.of("path", "cloud/schema.sql", "content", """
                        create table repair_orders (
                          title text,
                          priority int
                        );
                        """)
        ));
        String prV4Id = submitReview(author, appId, "物理列类型兼容校验验收", "V4 恢复兼容 priority int");
        author.ok(author.put("/api/apps/" + appId + "/access", Map.of(
                "level", "members", "members", List.of("alice"), "admins", List.of())));
        JsonNode driftV4 = admin2.ok(admin2.get("/api/admin/publish-requests/" + prV4Id)).path("configDrift");
        assertThat(driftV4.path("currentSchemaIncompatible").asBoolean()).isFalse();
        assertThat(driftV4.path("canApplyCurrent").asBoolean()).isTrue();
        String fpV4 = driftV4.path("currentFingerprint").asText();

        JsonNode okV4 = admin2.ok(admin2.post("/api/admin/publish-requests/" + prV4Id + "/approve", Map.of(
                "comment", "approve compatible v4", "applyMode", "current", "expectedFingerprint", fpV4)));
        assertThat(okV4.path("ok").asBoolean()).isTrue();
        assertThat(apps.findById(appId).orElseThrow().publishedVersionId()).isEqualTo(v4Id);

        // 4. 恢复方式 B：V5 再次声明 priority text 被拦截后，通过物理表列类型迁移使其兼容，刷新指纹后原申请单 applyMode="current" 成功放行
        String v5Id = saveCode(author, appId, v4Id, List.of(
                Map.of("path", "cloud/schema.sql", "content", """
                        create table repair_orders (
                          title text,
                          priority text
                        );
                        """)
        ));
        String prV5Id = submitReview(author, appId, "物理列类型兼容校验验收", "V5 声明 priority text");
        Client.Res rejectV5 = admin2.post("/api/admin/publish-requests/" + prV5Id + "/approve", Map.of(
                "comment", "blocked before alter", "applyMode", "current"));
        assertThat(rejectV5.status()).isEqualTo(409);
        assertThat(rejectV5.code()).isEqualTo("SCHEMA_TYPE_INCOMPATIBLE");

        String schema = cloudService.forSite(appId).schema();
        jdbc.sql("alter table \"" + schema + "\".\"repair_orders\" alter column \"priority\" type text using priority::text").update();

        JsonNode driftV5AfterAlter = admin2.ok(admin2.get("/api/admin/publish-requests/" + prV5Id)).path("configDrift");
        assertThat(driftV5AfterAlter.path("currentSchemaIncompatible").asBoolean()).isFalse();
        assertThat(driftV5AfterAlter.path("canApplyCurrent").asBoolean()).isTrue();
        String fpV5 = driftV5AfterAlter.path("currentFingerprint").asText();

        JsonNode okV5 = admin2.ok(admin2.post("/api/admin/publish-requests/" + prV5Id + "/approve", Map.of(
                "comment", "approve after physical migration", "applyMode", "current", "expectedFingerprint", fpV5)));
        assertThat(okV5.path("ok").asBoolean()).isTrue();
        assertThat(apps.findById(appId).orElseThrow().publishedVersionId()).isEqualTo(v5Id);
    }
}
