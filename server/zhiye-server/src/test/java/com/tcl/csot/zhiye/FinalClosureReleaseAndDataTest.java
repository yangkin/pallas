package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.entity.VersionRow;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.service.app.AppService;
import com.tcl.csot.zhiye.service.cloud.CloudDataSnapshotService;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.service.cloud.LegacyReleaseReconciler;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.service.runtime.MonolithServiceManager;
import com.tcl.csot.zhiye.storage.ObjectStore;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.TestPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 最终收口轮 Track 1 综合集成测试（隔离 Schema: ctx_final_closure）：
 * 1. 全栈单体服务统一发布与秒级回滚规则：拒绝仅预览构建（rollbackable=false, formallyPublished=false, 409 VERSION_NOT_PUBLISHED），
 *    回滚到曾正式发布的 V2 时同步切换实际运行服务、published_version_id、线上访问/RBAC 权限、deployment 与 app_release_snapshot；
 * 2. 应用级发布生命周期并发互斥锁：确定性 Latch 竞态验证 adminApprove(V4) vs rollbackLive(V2) 与 adminApprove(V4) vs unpublish()
 *    （含全栈 service 应用在 deploy 后、DB 提交前窗口），严格唯一胜出，败者 409 PUBLISH_IN_PROGRESS；
 * 3. 云服务隔离边界 1（默认空 notes 表）：线上 V3 发布默认空 notes 后，V4 草稿引入正式 repair_orders 并同步，线上 V3 notes 仍可完整读写；
 * 4. 云服务隔离边界 2（提审后云状态变更）：提审后关闭云库或删除必需物理表 → applyMode="submitted" 返回 409 SUBMITTED_CLOUD_CONFIG_UNAVAILABLE
 *    且 configDrift 暴露结构化字段；仅修改草稿表策略时 applyMode="submitted" 精确按提审策略生效；
 * 5. 业务数据快照时间戳往返（显式 Asia/Shanghai 时区）：v2 快照精确保持 timestamp 墙钟、timestamptz 瞬时与 date，
 *    同时兼容 legacy v1（format_version=1 含 Z 偏移）自动还原本地墙钟并标记 legacyTimestampCompatApplied=true；
 * 6. 真实 pre-V75 老库 Flyway 迁移（target 74 → latest 含 V75..V79）：不手动重置 published_cloud_state，
 *    验证 V79 自动重置同版本发布后改过访问配置的老应用并由 LegacyReleaseReconciler 生成 same_version_console_access_edited 审计清单；
 * 7. AdminService.verifyHandover 精确暴露 verificationScope / verificationScopeLabel / nextManualStep（区分 config_only 与 live_read_write_probe）。
 */
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/zhiye_test?currentSchema=ctx_final_closure",
        "spring.flyway.schemas=ctx_final_closure",
        "zhiye.auth.mode=sso",
        "zhiye.auth.sso.user-info-url={self}/test-sso/self",
        "zhiye.auth.sso.gateway-url={self}/test-sso",
        "zhiye.admin.allow-login-names=author,admin_two",
        "zhiye.publish.review-required=true",
        "zhiye.workspace.max-apps=1000"
})
class FinalClosureReleaseAndDataTest extends IntegrationTest {

    @Autowired AppService appService;
    @Autowired AppRepository apps;
    @Autowired VersionRepository versions;
    @Autowired GitService git;
    @Autowired ObjectStore store;
    @Autowired Environment env;
    @Autowired CloudService cloudService;
    @Autowired CloudDataSnapshotService snapshotService;
    @Autowired MonolithServiceManager monolithService;
    @Autowired JdbcClient jdbc;

    @Value("${spring.datasource.username:zhiye}")
    String dbUser;

    @Value("${spring.datasource.password:zhiye}")
    String dbPass;

    private final List<String> createdServiceAppIds = new CopyOnWriteArrayList<>();

    @AfterEach
    void cleanupServiceApps() {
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

    private Client.Res enterSite(Client visitor, String host, String path) {
        var r = visitor.getWithHost(path, host);
        if (r.status() != 302) return r;
        URI start = URI.create(r.raw().headers().firstValue("Location").orElseThrow());
        var toSite = visitor.get(start.getRawPath() + (start.getRawQuery() == null ? "" : "?" + start.getRawQuery()));
        if (toSite.status() != 302) return toSite;
        URI finish = URI.create(toSite.raw().headers().firstValue("Location").orElseThrow());
        if (finish.getRawPath().startsWith("/login")) return toSite;
        var back = visitor.getWithHost(finish.getRawPath() + (finish.getRawQuery() == null ? "" : "?" + finish.getRawQuery()), host);
        assertThat(back.status()).isEqualTo(302);
        return visitor.getWithHost(path, host);
    }

    private Map<String, Object> regForm(String appName, String solution) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("appName", appName);
        f.put("department", "数字化与工业智能中心");
        f.put("businessBg", "最终收口轮发布、回滚与数据安全边界验收。");
        f.put("painPoints", "防预览绕过、防并发状态错位、防时间戳偏移。");
        f.put("solution", solution);
        f.put("expectedBenefit", "生产上线与回退完全可控可追溯。");
        f.put("targetUsers", "部门或中心");
        f.put("deployMode", "托管部署");
        f.put("contacts", "author");
        f.put("expectedUntil", "2027-12-31");
        f.put("techAndData", "隔离发布快照 + 应用级并发锁。");
        return f;
    }

    private String submitAndApprove(Client author, String appId, String appName, String solution) {
        JsonNode pr = author.ok(author.post("/api/apps/" + appId + "/publish-requests",
                Map.of("form", regForm(appName, solution))));
        String reqId = pr.path("id").asText();
        author.ok(author.post("/api/admin/publish-requests/" + reqId + "/approve", Map.of("comment", "approved")));
        return reqId;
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

    private String createNodeServiceApp(String wsId, String name) {
        // 重复在复用 schema 上跑全量回归时，仅在当前用例尚未创建服务时清理历史残留记录，避免触发单空间 5 服务配额
        if (createdServiceAppIds.isEmpty()) {
            jdbc.sql("delete from app_service where app_id in (select id from app where workspace_id = ? and slug like 'fc-svc-%')").param(wsId).update();
            jdbc.sql("update app set deleted_at = now() where workspace_id = ? and slug like 'fc-svc-%' and deleted_at is null").param(wsId).update();
        }
        String appId = Ids.newId("app");
        String slug = "fc-svc-" + appId.substring(Math.max(0, appId.length() - 6)).toLowerCase(Locale.ROOT);
        apps.insert(new AppRow(
                appId, wsId, name, true, "全栈应用", name, name, "", "lavender",
                false, "适中", "auto", false, "ready", "generate", "Node.js",
                "service", true, slug, List.of(), null, null, null, null, null
        ));
        createdServiceAppIds.add(appId);
        return appId;
    }

    private VersionRow commitNodeVersion(String appId, int num, String marker) throws Exception {
        Path tmp = Files.createTempDirectory("zhiye-fc-node-");
        try {
            if (num == 1) git.initEmpty(appId);
            git.checkout(appId, null, tmp, "service");
            Files.writeString(tmp.resolve("package.json"), """
                    {
                      "name": "fc-service-demo",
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
            var cr = git.commitWorkspace(appId, tmp, "commit " + marker, "fc-" + num);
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
    void t1_fullstackRollbackRejectsPreviewOnlyAndSyncsUnifiedReleaseState() throws Exception {
        Client author = loginSso("author");
        String wsId = workspaceIdOf(author, "author");
        String appId = createNodeServiceApp(wsId, "全栈统一回滚验收");

        // V1 初始提交
        commitNodeVersion(appId, 1, "svc-v1");

        // V2 正式审批上线（访问范围：members = [alice]）
        VersionRow v2 = commitNodeVersion(appId, 2, "svc-v2");
        author.ok(author.put("/api/apps/" + appId + "/access", Map.of(
                "level", "members", "members", List.of("alice"), "admins", List.of())));
        monolithService.deployPreview(apps.findById(appId).orElseThrow(), v2);
        submitAndApprove(author, appId, "全栈统一回滚验收", "V2 正式上线");

        // V3 正式审批上线（访问范围：members = [alice, bob]）
        VersionRow v3 = commitNodeVersion(appId, 3, "svc-v3");
        author.ok(author.put("/api/apps/" + appId + "/access", Map.of(
                "level", "members", "members", List.of("alice", "bob"), "admins", List.of())));
        monolithService.deployPreview(apps.findById(appId).orElseThrow(), v3);
        submitAndApprove(author, appId, "全栈统一回滚验收", "V3 正式上线");

        // V4 仅预览构建成功（从未正式上线）
        VersionRow v4 = commitNodeVersion(appId, 4, "svc-v4-preview");
        monolithService.deployPreview(apps.findById(appId).orElseThrow(), v4);

        // 检查 preview promote 在 reviewRequired=true 时仍被 403 PUBLISH_REVIEW_REQUIRED 拦截
        Client.Res promoteBlocked = author.post("/api/apps/" + appId + "/service/promote", Map.of());
        assertThat(promoteBlocked.status()).isEqualTo(403);
        assertThat(promoteBlocked.code()).isEqualTo("PUBLISH_REVIEW_REQUIRED");

        // 检查 GET /api/apps/{appId}/service/releases
        JsonNode rels = author.ok(author.get("/api/apps/" + appId + "/service/releases"));
        JsonNode v4Rel = null;
        JsonNode v3LiveRel = null;
        JsonNode v2LiveRel = null;
        for (JsonNode r : rels) {
            String vid = r.path("versionId").asText();
            if (v4.id().equals(vid) && "succeeded".equals(r.path("status").asText())) v4Rel = r;
            if (v3.id().equals(vid) && "live".equals(r.path("slot").asText()) && "succeeded".equals(r.path("status").asText())) v3LiveRel = r;
            if (v2.id().equals(vid) && "live".equals(r.path("slot").asText()) && "succeeded".equals(r.path("status").asText())) v2LiveRel = r;
        }
        assertThat(v4Rel).isNotNull();
        assertThat(v4Rel.path("formallyPublished").asBoolean()).isFalse();
        assertThat(v4Rel.path("rollbackable").asBoolean()).isFalse();
        assertThat(v4Rel.path("rollbackBlockedReason").asText()).contains("仅预览构建");

        assertThat(v3LiveRel).isNotNull();
        assertThat(v3LiveRel.path("formallyPublished").asBoolean()).isTrue();
        assertThat(v3LiveRel.path("isCurrentLive").asBoolean()).isTrue();
        assertThat(v3LiveRel.path("rollbackable").asBoolean()).isFalse();

        assertThat(v2LiveRel).isNotNull();
        assertThat(v2LiveRel.path("formallyPublished").asBoolean()).isTrue();
        assertThat(v2LiveRel.path("isCurrentLive").asBoolean()).isFalse();
        assertThat(v2LiveRel.path("rollbackable").asBoolean()).isTrue();

        // 1) 调用旧秒级回滚接口尝试切到仅预览的 V4 → 必须被 409 VERSION_NOT_PUBLISHED 拒绝！
        Client.Res rejectV4 = author.post("/api/apps/" + appId + "/service/releases/" + v4Rel.path("id").asText() + "/rollback", Map.of());
        assertThat(rejectV4.status()).isEqualTo(409);
        assertThat(rejectV4.code()).isEqualTo("VERSION_NOT_PUBLISHED");
        assertThat(rejectV4.json().path("message").asText()).contains("发布");
        assertThat(apps.findById(appId).orElseThrow().publishedVersionId()).isEqualTo(v3.id());

        // 2) 调用旧秒级回滚接口切回曾正式发布的 V2 → 统一更新运行服务、published_version_id、线上访问权限、deployment、app_release_snapshot
        JsonNode rbRes = author.ok(author.post("/api/apps/" + appId + "/service/releases/" + v2LiveRel.path("id").asText() + "/rollback", Map.of()));
        assertThat(rbRes.path("runningVersionId").asText()).isEqualTo(v2.id());
        assertThat(rbRes.path("publishedVersionId").asText()).isEqualTo(v2.id());
        assertThat(rbRes.path("releaseSnapshotId").asText()).isNotBlank();

        var liveSvc = monolithService.find(appId).orElseThrow();
        assertThat(liveSvc.runningVersionId()).isEqualTo(v2.id());
        assertThat(httpGetText(liveSvc.endpointUrl() + "/api/version")).isEqualTo("svc-v2");
        assertThat(apps.findById(appId).orElseThrow().publishedVersionId()).isEqualTo(v2.id());

        String activeDepVer = jdbc.sql("select version_id from deployment where app_id = ? and status = 'active'")
                .param(appId).query(String.class).single();
        assertThat(activeDepVer).isEqualTo(v2.id());

        String pubMembersJson = jdbc.sql("select published_members::text from app_site_access where app_id = ?")
                .param(appId).query(String.class).single();
        assertThat(pubMembersJson).contains("alice").doesNotContain("bob");

        JsonNode releaseHistory = author.ok(author.get("/api/apps/" + appId + "/releases"));
        assertThat(releaseHistory.get(0).path("versionId").asText()).isEqualTo(v2.id());
        assertThat(releaseHistory.get(0).path("source").asText()).isEqualTo("rollback");
    }

    @Test
    void t2_appWidePublishConcurrencySerializesApproveVsRollbackAndUnpublishIncludingFullstack() throws Exception {
        Client author = loginSso("author");
        Client admin2 = loginSso("admin_two");
        String wsId = workspaceIdOf(author, "author");

        // === 子场景 A：全栈单体服务 adminApprove(V4) vs rollbackLive(V2) ===
        String svcAppId = createNodeServiceApp(wsId, "全栈并发发布锁验收");
        VersionRow v2 = commitNodeVersion(svcAppId, 1, "race-v2");
        author.ok(author.put("/api/apps/" + svcAppId + "/access", Map.of(
                "level", "members", "members", List.of("user_v2"), "admins", List.of())));
        monolithService.deployPreview(apps.findById(svcAppId).orElseThrow(), v2);
        submitAndApprove(author, svcAppId, "全栈并发发布锁验收", "V1(V2)上线");

        VersionRow v3 = commitNodeVersion(svcAppId, 2, "race-v3");
        author.ok(author.put("/api/apps/" + svcAppId + "/access", Map.of(
                "level", "members", "members", List.of("user_v3"), "admins", List.of())));
        monolithService.deployPreview(apps.findById(svcAppId).orElseThrow(), v3);
        submitAndApprove(author, svcAppId, "全栈并发发布锁验收", "V2(V3)上线");

        VersionRow v4 = commitNodeVersion(svcAppId, 3, "race-v4");
        author.ok(author.put("/api/apps/" + svcAppId + "/access", Map.of(
                "level", "members", "members", List.of("user_v4"), "admins", List.of())));
        monolithService.deployPreview(apps.findById(svcAppId).orElseThrow(), v4);
        String prV4Id = author.ok(author.post("/api/apps/" + svcAppId + "/publish-requests",
                Map.of("form", regForm("全栈并发发布锁验收", "V4上线")))).path("id").asText();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch inFlight = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicBoolean armed = new AtomicBoolean(true);
            appService.setPublishLifecycleHookForTest(phase -> {
                if ("publish:after_deploy_before_db".equals(phase) && armed.compareAndSet(true, false)) {
                    inFlight.countDown();
                    try { release.await(15, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                }
            });

            Future<Client.Res> approveFut = pool.submit(() ->
                    admin2.post("/api/admin/publish-requests/" + prV4Id + "/approve", Map.of("comment", "approve v4")));
            assertThat(inFlight.await(20, TimeUnit.SECONDS)).as("应命中 deploy 后 DB 提交前窗口").isTrue();

            // 竞态 1：rollbackLive(V2) 必须立刻收到 409 PUBLISH_IN_PROGRESS
            Client.Res rbRace = author.post("/api/apps/" + svcAppId + "/versions/" + v2.id() + "/rollback-live", Map.of());
            assertThat(rbRace.status()).isEqualTo(409);
            assertThat(rbRace.code()).isEqualTo("PUBLISH_IN_PROGRESS");
            assertThat(rbRace.json().path("message").asText()).contains("正在执行另一项上线/回退/下线操作");

            // 竞态 2：unpublish() 同样必须立刻收到 409 PUBLISH_IN_PROGRESS
            Client.Res unpubRace = author.post("/api/apps/" + svcAppId + "/unpublish", Map.of());
            assertThat(unpubRace.status()).isEqualTo(409);
            assertThat(unpubRace.code()).isEqualTo("PUBLISH_IN_PROGRESS");

            release.countDown();
            Client.Res approveRes = approveFut.get(20, TimeUnit.SECONDS);
            assertThat(approveRes.status()).isEqualTo(200);

            // 校验最终一致性：运行服务 == published_version_id == active deployment == published_members == 最新 release snapshot
            var liveSvc = monolithService.find(svcAppId).orElseThrow();
            assertThat(liveSvc.runningVersionId()).isEqualTo(v4.id());
            assertThat(httpGetText(liveSvc.endpointUrl() + "/api/version")).isEqualTo("race-v4");
            assertThat(apps.findById(svcAppId).orElseThrow().publishedVersionId()).isEqualTo(v4.id());
            String activeDep = jdbc.sql("select version_id from deployment where app_id = ? and status = 'active'")
                    .param(svcAppId).query(String.class).single();
            assertThat(activeDep).isEqualTo(v4.id());
            String pubMem = jdbc.sql("select published_members::text from app_site_access where app_id = ?")
                    .param(svcAppId).query(String.class).single();
            assertThat(pubMem).contains("user_v4").doesNotContain("user_v2");
            JsonNode relHist = author.ok(author.get("/api/apps/" + svcAppId + "/releases"));
            assertThat(relHist.get(0).path("versionId").asText()).isEqualTo(v4.id());
            Long leftoverLocks = jdbc.sql("select count(*) from app_publish_lock where app_id = ?")
                    .param(svcAppId).query(Long.class).single();
            assertThat(leftoverLocks).isEqualTo(0L);

            // === 子场景 B：反向竞态 unpublish() 持有锁时 adminApprove(V5) 收到 409 PUBLISH_IN_PROGRESS，且审核单保持 pending ===
            VersionRow v5 = commitNodeVersion(svcAppId, 4, "race-v5");
            String prV5Id = author.ok(author.post("/api/apps/" + svcAppId + "/publish-requests",
                    Map.of("form", regForm("全栈并发发布锁验收", "V5上线")))).path("id").asText();

            CountDownLatch unpubLatch = new CountDownLatch(1);
            CountDownLatch releaseUnpub = new CountDownLatch(1);
            AtomicBoolean armedUnpub = new AtomicBoolean(true);
            appService.setPublishLifecycleHookForTest(phase -> {
                if ("unpublish:after_stop_before_db".equals(phase) && armedUnpub.compareAndSet(true, false)) {
                    unpubLatch.countDown();
                    try { releaseUnpub.await(15, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                }
            });

            Future<Client.Res> unpubFut = pool.submit(() -> author.post("/api/apps/" + svcAppId + "/unpublish", Map.of()));
            assertThat(unpubLatch.await(15, TimeUnit.SECONDS)).isTrue();

            Client.Res approveLost = admin2.post("/api/admin/publish-requests/" + prV5Id + "/approve", Map.of("comment", "race"));
            assertThat(approveLost.status()).isEqualTo(409);
            assertThat(approveLost.code()).isEqualTo("PUBLISH_IN_PROGRESS");

            releaseUnpub.countDown();
            assertThat(unpubFut.get(15, TimeUnit.SECONDS).status()).isEqualTo(204);
            assertThat(apps.findById(svcAppId).orElseThrow().publishedVersionId()).isNull();
            assertThat(jdbc.sql("select status from publish_request where id = ?").param(prV5Id).query(String.class).single())
                    .isEqualTo("pending");
            assertThat(v5.id()).isNotBlank();
        } finally {
            appService.setPublishLifecycleHookForTest(null);
            pool.shutdownNow();
        }
    }

    @Test
    void t3_cloudIsolationBoundary1DefaultEmptyNotesSurvivesFormalDraftSchemaSync() {
        Client author = loginSso("author");
        String appId = createStaticApp(author, "默认空notes隔离验收");
        String v1Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();

        // 启用云服务（无 cloud/schema.sql → 创建默认空 notes 表，0 行）
        author.ok(author.post("/api/apps/" + appId + "/cloud/enable", Map.of()));
        assertThat(cloudService.tables(appId, false)).extracting(m -> m.get("name")).containsExactly("notes");

        // 正式发布 V1（notes 当前 0 行！）
        submitAndApprove(author, appId, "默认空notes隔离验收", "V1 使用默认 notes 上线");
        assertThat(cloudService.tables(appId, true)).extracting(m -> m.get("name")).containsExactly("notes");

        // V2 草稿新增正式 cloud/schema.sql（repair_orders，不含 notes）并自动触发 applySchema
        saveCode(author, appId, v1Id, List.of(
                Map.of("path", "cloud/schema.sql", "content", """
                        create table repair_orders (
                          device_code text,
                          fault_desc text
                        );
                        """),
                Map.of("path", "cloud/policies.json", "content", """
                        { "tables": { "repair_orders": { "preset": "shared" } } }
                        """)
        ));

        // 草稿表清单仅展示正式表 repair_orders（不被占位 notes 干扰）
        assertThat(cloudService.tables(appId, false)).extracting(m -> m.get("name")).containsExactly("repair_orders");
        // 线上已发布表清单仍完整保留 notes！
        assertThat(cloudService.tables(appId, true)).extracting(m -> m.get("name")).containsExactly("notes");

        // 线上站点对 V1 的 notes 执行真实 POST + GET 读写 → 全部成功！
        String slug = jdbc.sql("select slug from app where id = ?").param(appId).query(String.class).single();
        String host = slug + ".localhost:" + port;
        Map<String, String> siteHeaders = Map.of("Host", host, "X-Zhiye-Request", "1");
        assertThat(enterSite(author, host, "/").status()).isEqualTo(200);
        Client.Res postNote = author.send("POST", "/__zhiye/db/notes",
                Map.of("title", "线上备忘", "content", "V1 仍可写入"), siteHeaders);
        assertThat(postNote.status()).isIn(200, 201);
        JsonNode listNotes = author.ok(author.send("GET", "/__zhiye/db/notes", null, siteHeaders));
        assertThat(listNotes.path("rows").toString()).contains("线上备忘").contains("V1 仍可写入");
    }

    @Test
    void t4_cloudIsolationBoundary2SubmittedCloudStateChangedBeforeApproval() {
        Client author = loginSso("author");
        String appId = createStaticApp(author, "提审云状态漂移验收");
        String v1Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();
        saveCode(author, appId, v1Id, List.of(
                Map.of("path", "cloud/schema.sql", "content", """
                        create table work_orders (
                          code text,
                          title text
                        );
                        """),
                Map.of("path", "cloud/policies.json", "content", """
                        { "tables": { "work_orders": { "preset": "shared" } } }
                        """)
        ));
        author.ok(author.post("/api/apps/" + appId + "/cloud/enable", Map.of()));
        author.ok(author.put("/api/apps/" + appId + "/access", Map.of("level", "login", "members", List.of(), "admins", List.of())));

        // 提审时云库启用，work_orders 策略为 shared
        String prId = author.ok(author.post("/api/apps/" + appId + "/publish-requests",
                Map.of("form", regForm("提审云状态漂移验收", "带云表提审")))).path("id").asText();

        // 场景 A：审批前关闭云数据库 → configDrift 暴露结构化字段，applyMode="submitted" 拒绝 409 SUBMITTED_CLOUD_CONFIG_UNAVAILABLE
        author.ok(author.post("/api/apps/" + appId + "/cloud/disable", Map.of()));
        JsonNode driftAfterDisable = author.ok(author.get("/api/admin/publish-requests/" + prId)).path("configDrift");
        assertThat(driftAfterDisable.path("hasDrift").asBoolean()).isTrue();
        assertThat(driftAfterDisable.path("submittedCloudEnabled").asBoolean()).isTrue();
        assertThat(driftAfterDisable.path("currentCloudEnabled").asBoolean()).isFalse();
        assertThat(driftAfterDisable.path("submittedCloudUnavailable").asBoolean()).isTrue();
        assertThat(driftAfterDisable.path("canApplySubmitted").asBoolean()).isFalse();
        assertThat(driftAfterDisable.path("canApplyCurrent").asBoolean()).isTrue();
        assertThat(driftAfterDisable.path("cloudDriftReason").asText()).contains("关闭");
        assertThat(driftAfterDisable.path("missingTables").toString()).contains("work_orders");

        Client.Res rejectedDisabled = author.post("/api/admin/publish-requests/" + prId + "/approve",
                Map.of("comment", "try submitted", "applyMode", "submitted"));
        assertThat(rejectedDisabled.status()).isEqualTo(409);
        assertThat(rejectedDisabled.code()).isEqualTo("SUBMITTED_CLOUD_CONFIG_UNAVAILABLE");

        // 场景 B：重新启用云库，但物理表被删除 → 同样拒绝 409 SUBMITTED_CLOUD_CONFIG_UNAVAILABLE
        author.ok(author.post("/api/apps/" + appId + "/cloud/enable", Map.of()));
        String schema = cloudService.forSite(appId).schema();
        jdbc.sql("drop table \"" + schema + "\".\"work_orders\"").update();
        JsonNode driftAfterDrop = author.ok(author.get("/api/admin/publish-requests/" + prId)).path("configDrift");
        assertThat(driftAfterDrop.path("submittedCloudUnavailable").asBoolean()).isTrue();
        assertThat(driftAfterDrop.path("missingTables").toString()).contains("work_orders");
        Client.Res rejectedDropped = author.post("/api/admin/publish-requests/" + prId + "/approve",
                Map.of("comment", "try submitted dropped", "applyMode", "submitted"));
        assertThat(rejectedDropped.status()).isEqualTo(409);
        assertThat(rejectedDropped.code()).isEqualTo("SUBMITTED_CLOUD_CONFIG_UNAVAILABLE");

        // 场景 C：恢复物理表，仅修改草稿表策略 shared → own → applyMode="submitted" 成功并精确应用提审时的 shared 策略！
        author.ok(author.post("/api/apps/" + appId + "/cloud/enable", Map.of()));
        cloudService.setPreset(appId, "work_orders", "own");
        JsonNode driftPolicyOnly = author.ok(author.get("/api/admin/publish-requests/" + prId)).path("configDrift");
        assertThat(driftPolicyOnly.path("hasDrift").asBoolean()).isTrue();
        assertThat(driftPolicyOnly.path("submittedCloudUnavailable").asBoolean()).isFalse();
        assertThat(driftPolicyOnly.path("canApplySubmitted").asBoolean()).isTrue();

        JsonNode okApproved = author.ok(author.post("/api/admin/publish-requests/" + prId + "/approve",
                Map.of("comment", "apply submitted policy", "applyMode", "submitted")));
        assertThat(okApproved.path("applyMode").asText()).isEqualTo("submitted");
        String pubPolicy = jdbc.sql("select published_policy::text from app_cloud_table where app_id = ? and name = 'work_orders'")
                .param(appId).query(String.class).single();
        String draftPolicy = jdbc.sql("select policy::text from app_cloud_table where app_id = ? and name = 'work_orders'")
                .param(appId).query(String.class).single();
        assertThat(Json.read(pubPolicy).path("preset").asText()).isEqualTo("shared");
        assertThat(Json.read(draftPolicy).path("preset").asText()).isEqualTo("own");
    }

    @Test
    void t5_snapshotTimestampRoundTripV2AndLegacyV1CompatUnderAsiaShanghai() {
        TimeZone originalTz = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
        try {
            Client author = loginSso("author");
            String wsId = workspaceIdOf(author, "author");
            String appId = createStaticApp(author, "时间戳快照往返验收");
            String v1Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();
            saveCode(author, appId, v1Id, List.of(
                    Map.of("path", "cloud/schema.sql", "content", """
                            create table shift_logs (
                              title text,
                              local_ts timestamp,
                              exact_tstz timestamptz,
                              shift_date date
                            );
                            """),
                    Map.of("path", "cloud/policies.json", "content", """
                            { "tables": { "shift_logs": { "preset": "shared" } } }
                            """)
            ));
            author.ok(author.post("/api/apps/" + appId + "/cloud/enable", Map.of()));
            String schema = cloudService.forSite(appId).schema();
            String q = "\"" + schema + "\".\"shift_logs\"";

            Instant expectedInstant = OffsetDateTime.parse("2026-12-08T12:30:45+08:00").toInstant();
            jdbc.sql("insert into " + q + " (title, local_ts, exact_tstz, shift_date) values (?, '2026-12-08 12:30:45'::timestamp, '2026-12-08T12:30:45+08:00'::timestamptz, '2026-12-08'::date)")
                    .param("白班交接").update();

            // 1. 拍摄 v2 快照，验证存储格式为无 Z 墙钟 ISO + format_version = 2
            Map<String, Object> v2Snap = snapshotService.createManual(wsId, appId, "v2-tz-baseline", "author");
            String v2SnapId = String.valueOf(v2Snap.get("id"));
            assertThat(v2Snap.get("formatVersion")).isEqualTo(2);
            String rawV2Json = jdbc.sql("select data_json::text from app_cloud_data_snapshot where id = ?")
                    .param(v2SnapId).query(String.class).single();
            JsonNode rowV2 = Json.read(rawV2Json).path("shift_logs").get(0);
            assertThat(rowV2.path("local_ts").asText()).isEqualTo("2026-12-08T12:30:45");
            assertThat(rowV2.path("local_ts").asText()).doesNotEndWith("Z");
            assertThat(rowV2.path("shift_date").asText()).isEqualTo("2026-12-08");
            assertThat(Instant.parse(rowV2.path("exact_tstz").asText())).isEqualTo(expectedInstant);

            // 篡改/清空数据后恢复 v2 快照
            jdbc.sql("delete from " + q).update();
            Map<String, Object> restoreV2 = snapshotService.restore(wsId, appId, v2SnapId, "author");
            assertThat(restoreV2.get("ok")).isEqualTo(true);
            assertThat(restoreV2.get("legacyTimestampCompatApplied")).isEqualTo(false);

            LocalDateTime restoredLocal = jdbc.sql("select local_ts from " + q + " limit 1")
                    .query((rs, i) -> rs.getObject(1, LocalDateTime.class)).single();
            OffsetDateTime restoredTstz = jdbc.sql("select exact_tstz from " + q + " limit 1")
                    .query((rs, i) -> rs.getObject(1, OffsetDateTime.class)).single();
            LocalDate restoredDate = jdbc.sql("select shift_date from " + q + " limit 1")
                    .query((rs, i) -> rs.getObject(1, LocalDate.class)).single();
            assertThat(restoredLocal).isEqualTo(LocalDateTime.of(2026, 12, 8, 12, 30, 45));
            assertThat(restoredTstz.toInstant()).isEqualTo(expectedInstant);
            assertThat(restoredDate).isEqualTo(LocalDate.of(2026, 12, 8));

            // 2. 写入一条模拟旧版 bug 的 legacy v1 快照（format_version=1，把 12:30 存成了 04:30Z）
            String legacySnapId = Ids.newId("dsnap");
            String legacyDataJson = Json.write(Map.of(
                    "shift_logs", List.of(Map.of(
                            "id", 1,
                            "title", "老快照记录",
                            "local_ts", "2026-12-08T04:30:00Z",
                            "exact_tstz", "2026-12-08T04:30:00Z",
                            "shift_date", "2026-12-08"
                    ))
            ));
            jdbc.sql("""
                    insert into app_cloud_data_snapshot (
                        id, app_id, trigger_kind, label, table_counts, total_rows, data_json, format_version, captured_zone, created_by
                    ) values (?, ?, 'manual', 'legacy-v1', '{"shift_logs":1}'::jsonb, 1, ?::jsonb, 1, null, 'author')
                    """).params(legacySnapId, appId, legacyDataJson).update();

            Map<String, Object> restoreV1 = snapshotService.restore(wsId, appId, legacySnapId, "author");
            assertThat(restoreV1.get("ok")).isEqualTo(true);
            assertThat(restoreV1.get("legacyTimestampCompatApplied")).isEqualTo(true);
            assertThat(restoreV1.get("compatZone")).isEqualTo("Asia/Shanghai");

            LocalDateTime recoveredLocal = jdbc.sql("select local_ts from " + q + " limit 1")
                    .query((rs, i) -> rs.getObject(1, LocalDateTime.class)).single();
            assertThat(recoveredLocal).isEqualTo(LocalDateTime.of(2026, 12, 8, 12, 30, 0));
        } finally {
            TimeZone.setDefault(originalTz);
        }
    }

    @Test
    void t6_realPreV75LegacyDbMigrationAutoAuditsSameVersionAccessEditAndDivergedApp() throws Exception {
        String tempSchema = "ctx_legacy_v74_mig";
        String divCloudSchema = "app_mig_div_legacy_test";
        String sameAppId = "app_mig_same_" + UUID.randomUUID().toString().substring(0, 8);
        String divAppId = "app_mig_div_" + UUID.randomUUID().toString().substring(0, 8);
        String url = "jdbc:postgresql://127.0.0.1:5433/zhiye_test?currentSchema=" + tempSchema;
        DriverManagerDataSource migDs = new DriverManagerDataSource(url, dbUser, dbPass);
        JdbcClient migJdbc = JdbcClient.create(migDs);

        try {
            jdbc.sql("drop schema if exists " + tempSchema + " cascade").update();
            jdbc.sql("drop schema if exists " + divCloudSchema + " cascade").update();
            jdbc.sql("create schema " + tempSchema).update();

            // 1. 仅迁移到 V74（模拟真实 pre-V75 老库）
            Flyway.configure()
                    .dataSource(migDs)
                    .schemas(tempSchema)
                    .defaultSchema(tempSchema)
                    .locations("classpath:db/migration")
                    .target("74")
                    .load()
                    .migrate();

            String wsId = "ws_mig_1";
            migJdbc.sql("insert into workspace (id, token_hash) values (?, ?)").params(wsId, "tok_hash_mig_1").update();

            // 准备真实 Git 提交（同版本应用 + V3/V4 分叉应用）
            git.initEmpty(sameAppId);
            Path tmpSame = Files.createTempDirectory("zhiye-mig-same-");
            String sameCommit;
            String sameTree;
            try {
                git.checkout(sameAppId, null, tmpSame, "static");
                Files.writeString(tmpSame.resolve("index.html"), "<h1>Same V1</h1>", StandardCharsets.UTF_8);
                var cr = git.commitWorkspace(sameAppId, tmpSame, "same v1", "mig");
                sameCommit = cr.commit();
                sameTree = cr.tree();
            } finally {
                GitService.deleteRecursively(tmpSame);
            }

            git.initEmpty(divAppId);
            Path tmpDiv = Files.createTempDirectory("zhiye-mig-div-");
            String v3Commit, v3Tree, v4Commit, v4Tree;
            try {
                git.checkout(divAppId, null, tmpDiv, "static");
                Files.createDirectories(tmpDiv.resolve("cloud"));
                Files.writeString(tmpDiv.resolve("cloud/schema.sql"), "create table tickets (title text);\n", StandardCharsets.UTF_8);
                Files.writeString(tmpDiv.resolve("cloud/policies.json"),
                        "{\"tables\":{\"tickets\":{\"preset\":\"shared\"}}}", StandardCharsets.UTF_8);
                var cr3 = git.commitWorkspace(divAppId, tmpDiv, "div v3", "mig");
                v3Commit = cr3.commit();
                v3Tree = cr3.tree();

                Files.writeString(tmpDiv.resolve("cloud/schema.sql"),
                        "create table tickets (title text, secret_note text);\ncreate table draft_only (x text);\n", StandardCharsets.UTF_8);
                var cr4 = git.commitWorkspace(divAppId, tmpDiv, "div v4", "mig");
                v4Commit = cr4.commit();
                v4Tree = cr4.tree();
            } finally {
                GitService.deleteRecursively(tmpDiv);
            }

            // 插入老应用 A：同版本发布（published == current == ver_same_1），但发布 2 小时后在控制台改过 app_site_access
            migJdbc.sql("""
                    insert into app (id, workspace_id, name, type, phase, slug, current_version_id, published_version_id)
                    values (?, ?, '老同版本改名单应用', '开发网站', 'ready', ?, 'ver_same_1', 'ver_same_1')
                    """).params(sameAppId, wsId, "mig-same-" + sameAppId.substring(sameAppId.length() - 6)).update();
            migJdbc.sql("""
                    insert into version (id, app_id, number, title, source, git_commit, git_tree)
                    values ('ver_same_1', ?, 1, 'V1', 'generate', ?, ?)
                    """).params(sameAppId, sameCommit, sameTree).update();
            migJdbc.sql("""
                    insert into deployment (id, app_id, version_id, status, url, created_at)
                    values ('dep_same_1', ?, 'ver_same_1', 'active', 'http://same.localhost/', now() - interval '2 hours')
                    """).param(sameAppId).update();
            migJdbc.sql("""
                    insert into app_site_access (app_id, level, members, admins, updated_at)
                    values (?, 'members', '["alice","console_added_bob"]'::jsonb, '[]'::jsonb, now() - interval '5 minutes')
                    """).param(sameAppId).update();

            // 插入老应用 B：V3 在线、V4 草稿分叉且草稿新增表/列
            jdbc.sql("create schema " + divCloudSchema).update();
            migJdbc.sql("""
                    insert into app (id, workspace_id, name, type, phase, slug, current_version_id, published_version_id)
                    values (?, ?, '老分叉应用', '开发网站', 'ready', ?, 'ver_div_4', 'ver_div_3')
                    """).params(divAppId, wsId, "mig-div-" + divAppId.substring(divAppId.length() - 6)).update();
            migJdbc.sql("""
                    insert into version (id, app_id, number, title, source, git_commit, git_tree)
                    values ('ver_div_3', ?, 3, 'V3', 'generate', ?, ?),
                           ('ver_div_4', ?, 4, 'V4', 'modify', ?, ?)
                    """).params(divAppId, v3Commit, v3Tree, divAppId, v4Commit, v4Tree).update();
            migJdbc.sql("""
                    insert into app_cloud (app_id, status, schema_name, storage_prefix, token_hash, enabled_at)
                    values (?, 'on', ?, 'cloud/mig/', '', now())
                    """).params(divAppId, divCloudSchema).update();
            migJdbc.sql("""
                    insert into app_cloud_table (app_id, name, columns, policy)
                    values (?, 'tickets', '{"title":"text","secret_note":"text"}'::jsonb, '{"preset":"shared"}'::jsonb),
                           (?, 'draft_only', '{"x":"text"}'::jsonb, '{"preset":"shared"}'::jsonb)
                    """).params(divAppId, divAppId).update();
            migJdbc.sql("""
                    insert into app_site_access (app_id, level, members, admins, updated_at)
                    values (?, 'members', '["alice","bob"]'::jsonb, '[]'::jsonb, now())
                    """).param(divAppId).update();

            // 2. 执行真实增量迁移 V74 → 最新（V75, V76, V77, V78, V79），绝不手动重置 published_cloud_state！
            Flyway.configure()
                    .dataSource(migDs)
                    .schemas(tempSchema)
                    .defaultSchema(tempSchema)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            String sameState = migJdbc.sql("select published_cloud_state from app where id = ?")
                    .param(sameAppId).query(String.class).single();
            String divState = migJdbc.sql("select published_cloud_state from app where id = ?")
                    .param(divAppId).query(String.class).single();
            assertThat(sameState).as("V79 应自动把同版本发布后改过访问配置的老应用重置为 uninitialized").isEqualTo("uninitialized");
            assertThat(divState).as("V76 应保留分叉老应用为 uninitialized").isEqualTo("uninitialized");

            // 3. 运行 LegacyReleaseReconciler 自动对齐逻辑
            CloudService migCloud = new CloudService(migJdbc, store, new AppRepository(migJdbc), new VersionRepository(migJdbc), git);
            LegacyReleaseReconciler reconciler = new LegacyReleaseReconciler(migCloud, env);
            List<Map<String, Object>> audits = reconciler.reconcileNow();
            assertThat(audits).hasSize(2);

            String sameAuditRaw = migJdbc.sql("select published_reconcile_audit::text from app where id = ?")
                    .param(sameAppId).query(String.class).single();
            JsonNode sameAudit = Json.read(sameAuditRaw);
            assertThat(sameAudit.path("sameCodeVersionAccessChanged").asBoolean()).isTrue();
            assertThat(sameAudit.path("requiresManualReview").asBoolean()).isTrue();
            assertThat(sameAudit.path("effectivePublished").path("level").asText()).isEqualTo("members");
            assertThat(sameAudit.path("effectivePublished").path("members").toString()).contains("console_added_bob");
            assertThat(sameAudit.path("manualReviewItems").toString())
                    .contains("same_version_console_access_edited")
                    .contains("console_added_bob");

            String divAuditRaw = migJdbc.sql("select published_reconcile_audit::text from app where id = ?")
                    .param(divAppId).query(String.class).single();
            JsonNode divAudit = Json.read(divAuditRaw);
            assertThat(divAudit.path("reconstructedFromGit").asBoolean()).isTrue();
            assertThat(divAudit.path("isolatedDraftDiffs").toString()).contains("draft_only").contains("secret_note");
        } finally {
            git.deleteRepo(sameAppId);
            git.deleteRepo(divAppId);
            jdbc.sql("drop schema if exists " + divCloudSchema + " cascade").update();
            jdbc.sql("drop schema if exists " + tempSchema + " cascade").update();
        }
    }

    @Test
    void t7_verifyHandoverExposesHonestVerificationScopeAndManualGuidance() {
        Client author = loginSso("author");
        String appId = createStaticApp(author, "交接体检深度标注验收");
        String v1Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();
        saveCode(author, appId, v1Id, List.of(
                Map.of("path", "cloud/schema.sql", "content", "create table items (title text);\n"),
                Map.of("path", "cloud/policies.json", "content", "{\"tables\":{\"items\":{\"preset\":\"shared\"}}}")
        ));
        author.ok(author.post("/api/apps/" + appId + "/cloud/enable", Map.of()));
        submitAndApprove(author, appId, "交接体检深度标注验收", "V1 上线");

        // 1. 只读体检
        JsonNode ro = author.ok(author.post("/api/apps/" + appId + "/handover-verify", Map.of("testWrite", false)));
        assertThat(ro.path("ok").asBoolean()).isTrue();
        assertThat(ro.path("checks").path("ownership").path("verificationScope").asText()).isEqualTo("db_record");
        assertThat(ro.path("checks").path("ownership").path("verificationScopeLabel").asText()).isEqualTo("归属记录核验");
        assertThat(ro.path("checks").path("cloudData").path("verificationScope").asText()).isEqualTo("live_read_probe");
        assertThat(ro.path("checks").path("cloudData").path("verificationScopeLabel").asText()).contains("只读");
        assertThat(ro.path("checks").path("liveSite").path("verificationScope").asText()).isEqualTo("config_only");
        assertThat(ro.path("checks").path("liveSite").path("verificationScopeLabel").asText()).isEqualTo("仅配置检查");
        assertThat(ro.path("checks").path("liveSite").path("nextManualStep").asText()).isNotBlank();
        assertThat(ro.path("checks").path("dataSources").path("verificationScope").asText()).isEqualTo("config_only");
        assertThat(ro.path("checks").path("feishuConnectors").path("verificationScope").asText()).isEqualTo("config_only");
        assertThat(ro.path("checks").path("scheduledTasks").path("verificationScope").asText()).isEqualTo("config_only");

        // 2. 写入探针体检（自动回滚，零业务数据污染）
        JsonNode rw = author.ok(author.post("/api/apps/" + appId + "/handover-verify", Map.of("testWrite", true)));
        assertThat(rw.path("ok").asBoolean()).isTrue();
        assertThat(rw.path("readyForProduction").asBoolean()).isTrue();
        assertThat(rw.path("checks").path("cloudData").path("verificationScope").asText()).isEqualTo("live_read_write_probe");
        assertThat(rw.path("checks").path("cloudData").path("verificationScopeLabel").asText()).contains("读写探针");
        assertThat(rw.path("writeProbe").path("ok").asBoolean()).isTrue();
        assertThat(rw.path("writeProbe").path("rolledBack").asBoolean()).isTrue();

        String schema = cloudService.forSite(appId).schema();
        Long remaining = jdbc.sql("select count(*) from \"" + schema + "\".\"items\"").query(Long.class).single();
        assertThat(remaining).isEqualTo(0L);
    }
}
