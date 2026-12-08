package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import com.tcl.csot.zhiye.config.AgwClientProperties;
import com.tcl.csot.zhiye.config.SourceProperties;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.service.cloud.CloudDataSnapshotService;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.service.cloud.PreviewGrantService;
import com.tcl.csot.zhiye.service.common.RateLimitService;
import com.tcl.csot.zhiye.service.connector.AutomationTriggerService;
import com.tcl.csot.zhiye.service.mcp.McpRegistryService;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.service.runtime.ServiceCrypto;
import com.tcl.csot.zhiye.service.source.AgwClientTokenService;
import com.tcl.csot.zhiye.service.source.DataSourceService;
import com.tcl.csot.zhiye.service.workspace.WorkspaceService;
import com.tcl.csot.zhiye.storage.ObjectStore;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.*;

/**
 * Track 2 数据库稳定性、流式快照、多副本并发与安全加固综合回归测试：
 * 1) CloudService：共享云表 statement_timeout → 503 CLOUD_BUSY、危险扩展名上传拦截、prod/k8s 密钥强校验（≥24 字符）
 * 2) CloudDataSnapshotService：流式字节上限早退（skipped_oversize / PRE_RESTORE_BACKUP_OVERSIZE）与分批 restore（含混合列集与时间类型）
 * 3) RateLimitService：单条原子 CTE 精确限流与事件留痕
 * 4) AgwClientTokenService：按用户细粒度 ReentrantLock（慢用户绝不阻塞快用户）
 * 5) DataSourceService：主机级熔断器（5 次连续失败熔断 503 SOURCE_CIRCUIT_OPEN）与已缓存模式 401 拒绝风暴（仅重试 1 次）
 * 6) McpRegistryService：allowedHosts 白名单强制拦截（403 MCP_HOST_FORBIDDEN）与破坏性工具只读门禁（403 MCP_TOOL_MUTATION_BLOCKED）
 * 7) AutomationTriggerService：最低 5 分钟 Cron 频率限制与连续失败 5 次自动暂停及重新启用清零
 */
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/zhiye_test?currentSchema=ctx_cap_hardening",
        "spring.flyway.schemas=ctx_cap_hardening",
        "zhiye.workspace.max-apps=1000"
})
class CapacityDbAndSecurityHardeningTest extends IntegrationTest {

    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager txManager;
    @Autowired WorkspaceService workspaces;
    @Autowired AppRepository apps;
    @Autowired CloudService cloudService;
    @Autowired CloudDataSnapshotService snapshotService;
    @Autowired RateLimitService rateLimitService;
    @Autowired McpRegistryService mcpRegistry;
    @Autowired ServiceCrypto serviceCrypto;
    @Autowired AutomationTriggerService triggers;

    private final List<String> cleanupSchemas = new ArrayList<>();
    private final List<String> cleanupApps = new ArrayList<>();
    private final List<String> cleanupWs = new ArrayList<>();
    private final List<String> cleanupMcps = new ArrayList<>();

    @AfterEach
    void cleanup() {
        cloudService.setQueryStatementTimeoutMsForTest(10_000);
        cloudService.setWriteLockTimeoutMsForTest(4000);
        snapshotService.setMaxSnapshotBytesForTest(0);
        for (String id : cleanupMcps) {
            try { mcpRegistry.delete(id); } catch (Exception ignored) { }
        }
        cleanupMcps.clear();
        for (String schema : cleanupSchemas) {
            try { jdbc.sql("drop schema if exists \"" + schema + "\" cascade").update(); } catch (Exception ignored) { }
        }
        cleanupSchemas.clear();
        for (String appId : cleanupApps) {
            try {
                jdbc.sql("delete from app_trigger_run where app_id = ?").param(appId).update();
                jdbc.sql("delete from app_trigger where app_id = ?").param(appId).update();
                jdbc.sql("delete from app_cloud_data_snapshot where app_id = ?").param(appId).update();
                jdbc.sql("delete from app_cloud_table where app_id = ?").param(appId).update();
                jdbc.sql("delete from app_cloud where app_id = ?").param(appId).update();
                jdbc.sql("delete from app where id = ?").param(appId).update();
            } catch (Exception ignored) { }
        }
        cleanupApps.clear();
        for (String ws : cleanupWs) {
            try { jdbc.sql("delete from workspace where id = ?").param(ws).update(); } catch (Exception ignored) { }
        }
        cleanupWs.clear();
    }

    @Test
    void cloudQueryStatementTimeoutMapsTo503CloudBusyAndUploadGuardBlocksDangerousTypes() throws Exception {
        Client c = client();
        String appId = c.createApp("语句超时与上传校验应用").path("id").asText();
        c.ok(c.post("/api/apps/" + appId + "/cloud/enable", Map.of()));
        CloudService.Cloud cloud = cloudService.forSite(appId);
        String schema = cloud.schema();
        cleanupSchemas.add(schema);

        // 1. 危险文件扩展名拦截（.exe / .sh / .svg → 400），保留 .csv 与 .html（200）
        byte[] sample = "payload".getBytes(StandardCharsets.UTF_8);
        for (String badFile : List.of("evil.exe", "deploy.SH", "icon.svg", "archive.jar")) {
            Client.Res rejected = c.upload("/api/apps/" + appId + "/cloud/console/files",
                    badFile, "application/octet-stream", sample, Map.of());
            assertThat(rejected.status()).as("应拒绝危险文件: " + badFile).isEqualTo(400);
            assertThat(rejected.body()).contains("不支持上传该类型的文件");
        }
        assertThat(c.upload("/api/apps/" + appId + "/cloud/console/files",
                "metrics.csv", "text/csv", "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8), Map.of()).status()).isEqualTo(200);
        assertThat(c.upload("/api/apps/" + appId + "/cloud/console/files",
                "report.html", "text/html", "<h1>ok</h1>".getBytes(StandardCharsets.UTF_8), Map.of()).status()).isEqualTo(200);

        // 2. 共享云表查询 statement_timeout 生效，超时触发 PG 57014 并映射为 503 CLOUD_BUSY
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<?> lockFuture = pool.submit(() -> {
            TransactionTemplate tt = new TransactionTemplate(txManager);
            tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            tt.executeWithoutResult(st -> {
                jdbc.sql("lock table \"" + schema + "\".\"notes\" in access exclusive mode").update();
                locked.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
        });

        try {
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            cloudService.setQueryStatementTimeoutMsForTest(80);

            Client.Res busyRes = c.get("/api/apps/" + appId + "/cloud/console/notes/rows");
            assertThat(busyRes.status()).isEqualTo(503);
            assertThat(busyRes.code()).isEqualTo("CLOUD_BUSY");

            assertThatThrownBy(() -> cloudService.count(cloud, "notes"))
                    .isInstanceOf(DataAccessException.class)
                    .satisfies(ex -> {
                        ApiException mapped = CloudService.badValue((DataAccessException) ex);
                        assertThat(mapped).isNotNull();
                        assertThat(mapped.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                        assertThat(mapped.code()).isEqualTo("CLOUD_BUSY");
                    });
        } finally {
            release.countDown();
            lockFuture.get(5, TimeUnit.SECONDS);
            pool.shutdownNow();
            cloudService.setQueryStatementTimeoutMsForTest(10_000);
        }
    }

    @Test
    void unifiedProdSecretValidationRejectsWeakOrShortAndAcceptsStrongAcrossAllThreeServices() {
        JdbcClient mockJdbc = mock(JdbcClient.class);
        ObjectStore mockStore = mock(ObjectStore.class);
        AppRepository mockApps = mock(AppRepository.class);
        VersionRepository mockVers = mock(VersionRepository.class);
        GitService mockGit = mock(GitService.class);

        for (String profile : List.of("prod", "k8s")) {
            MockEnvironment env = new MockEnvironment();
            env.setActiveProfiles(profile);

            for (String weak : List.of(
                    "",
                    "   ",
                    "zhiye-cloud-dev-secret",
                    "zhiye-dev-cloud-secret-change-me",
                    "dev",
                    "changeme",
                    "secret",
                    "too-short-secret-23char")) {
                assertThatThrownBy(() -> new CloudService(mockJdbc, mockStore, mockApps, mockVers, mockGit, weak, env))
                        .as("CloudService 应在 %s 下拒绝弱密钥: %s", profile, weak)
                        .isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(() -> new ServiceCrypto(weak, env))
                        .as("ServiceCrypto 应在 %s 下拒绝弱密钥: %s", profile, weak)
                        .isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(() -> new PreviewGrantService(weak, env))
                        .as("PreviewGrantService 应在 %s 下拒绝弱密钥: %s", profile, weak)
                        .isInstanceOf(IllegalStateException.class);
            }

            // 恰好 24 字符与 29 字符（含已有单测密钥）均应通过
            for (String strong : List.of("valid-24-char-prod-key99", "strong-prod-secret-xyz-123456")) {
                CloudService cs = new CloudService(mockJdbc, mockStore, mockApps, mockVers, mockGit, strong, env);
                assertThat(cs.sign("ping")).isNotBlank();
                ServiceCrypto sc = new ServiceCrypto(strong, env);
                assertThat(sc.decrypt(sc.encrypt("ok"))).isEqualTo("ok");
                PreviewGrantService pg = new PreviewGrantService(strong, env);
                assertThat(pg.verify(pg.signSegment("bld_ok1", "member"))).isNotNull();
            }
        }
    }

    @Test
    void snapshotStreamingOversizeAbortsEarlyAndBatchRestoreHandlesMixedColumnsAndTimestamps() {
        String wsId = workspaces.create().id();
        cleanupWs.add(wsId);
        String appId = Ids.newId("app");
        cleanupApps.add(appId);
        apps.insert(new AppRow(
                appId, wsId, "流式快照与批量恢复应用", false, "web", "", "", "", "", false, "agent", "default",
                false, "ready", "generate", "React", "static", true, "snap-" + appId.substring(appId.length() - 6),
                List.of(), null, null, null, null, null
        ));

        String schema = "app_" + appId.replaceAll("[^a-zA-Z0-9]", "_");
        cleanupSchemas.add(schema);
        jdbc.sql("create schema if not exists \"" + schema + "\"").update();
        String q = "\"" + schema + "\".\"mixed_metrics\"";
        jdbc.sql("""
                create table %s (
                    id bigserial primary key,
                    title text,
                    qty int,
                    note text,
                    extra jsonb,
                    local_ts timestamp,
                    exact_tstz timestamptz,
                    shift_date date,
                    created_at timestamptz default now(),
                    updated_at timestamptz default now(),
                    created_by text,
                    created_by_name text,
                    updated_by text
                )
                """.formatted(q)).update();
        jdbc.sql("insert into app_cloud (app_id, status, schema_name, storage_prefix, token_hash) values (?, 'on', ?, ?, '')")
                .params(appId, schema, "cloud/" + appId + "/").update();
        Map<String, String> colMap = new LinkedHashMap<>();
        colMap.put("title", "text");
        colMap.put("qty", "int");
        colMap.put("note", "text");
        colMap.put("extra", "jsonb");
        colMap.put("local_ts", "timestamp");
        colMap.put("exact_tstz", "timestamptz");
        colMap.put("shift_date", "date");
        jdbc.sql("insert into app_cloud_table (app_id, name, columns, policy) values (?, 'mixed_metrics', ?::jsonb, '{\"preset\":\"shared\"}'::jsonb)")
                .params(appId, Json.write(colMap)).update();

        // === A. 流式字节上限早退测试 ===
        jdbc.sql("insert into " + q + " (title, qty, note) values ('base-1', 1, 'small'), ('base-2', 2, 'small')").update();
        snapshotService.setMaxSnapshotBytesForTest(4096);
        Map<String, Object> baseline = snapshotService.createManual(wsId, appId, "small-baseline", "tester");
        String baselineId = String.valueOf(baseline.get("id"));
        assertThat(baseline.get("totalRows")).isEqualTo(2L);

        // 写入约 15 KB 数据（超过测试字节上限 4096 B，但远低于 10,000 行上限）
        String bigNote = "X".repeat(450);
        for (int i = 1; i <= 30; i++) {
            jdbc.sql("insert into " + q + " (title, qty, note) values (?, ?, ?)").params("bulk-" + i, i, bigNote).update();
        }
        CloudDataSnapshotService.AutoBackupOutcome autoOut =
                snapshotService.captureAutoWithOutcome(appId, "pre_publish", "oversize-auto", "tester");
        assertThat(autoOut.status()).isEqualTo("skipped_oversize");

        // 恢复前强制备份命中流式字节上限时必须抛 409 PRE_RESTORE_BACKUP_OVERSIZE，原表 32 行丝毫未动
        assertThatThrownBy(() -> snapshotService.restore(wsId, appId, baselineId, "tester"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException ae = (ApiException) ex;
                    assertThat(ae.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(ae.code()).isEqualTo("PRE_RESTORE_BACKUP_OVERSIZE");
                });
        assertThat(jdbc.sql("select count(*) from " + q).query(Long.class).single()).isEqualTo(32L);

        // === B. 批量 restore 测试（620 行，跨 500 行分片，混合列集 + null + jsonb + timestamp/timestamptz/date） ===
        snapshotService.setMaxSnapshotBytesForTest(0);
        jdbc.sql("delete from " + q).update();
        jdbc.sql("insert into " + q + " (title, qty) values ('pre-existing-before-batch-restore', 99)").update();

        Instant expectedInstant = OffsetDateTime.parse("2026-12-08T12:30:45+08:00").toInstant();
        ArrayNode rowsArr = Json.M.createArrayNode();
        for (int i = 1; i <= 620; i++) {
            ObjectNode row = Json.obj();
            row.put("id", i);
            row.put("title", "row-" + i);
            row.put("qty", i);
            if (i <= 200) {
                if (i % 2 == 0) row.putNull("note");
                else row.put("note", "memo-" + i);
                row.set("extra", Json.obj().put("seq", i));
                row.put("local_ts", "2026-12-08T09:30:15");
                row.put("exact_tstz", expectedInstant.toString());
                row.put("shift_date", "2026-12-08");
            } else if (i <= 410) {
                // 刻意省略 note / extra，验证异构列集自动切分批次
                row.put("local_ts", "2026-12-08T10:00:00");
                row.put("shift_date", "2026-12-09");
            } else {
                row.set("extra", Json.obj().put("batch", 2).put("idx", i));
                row.put("local_ts", "2026-12-08T11:45:00");
                row.put("exact_tstz", expectedInstant.toString());
                row.put("shift_date", "2026-12-10");
            }
            rowsArr.add(row);
        }
        ObjectNode rootData = Json.obj();
        rootData.set("mixed_metrics", rowsArr);

        String batchSnapId = Ids.newId("dsnap");
        jdbc.sql("""
                insert into app_cloud_data_snapshot (
                    id, app_id, trigger_kind, label, table_counts, total_rows, data_json, format_version, captured_zone, created_by
                ) values (?, ?, 'manual', 'batch-620', '{"mixed_metrics":620}'::jsonb, 620, ?::jsonb, 2, 'Asia/Shanghai', 'tester')
                """).params(batchSnapId, appId, Json.write(rootData)).update();

        Map<String, Object> restored = snapshotService.restore(wsId, appId, batchSnapId, "tester");
        assertThat(restored.get("ok")).isEqualTo(true);
        assertThat(restored.get("restoredTotal")).isEqualTo(620L);
        assertThat(restored.get("preBackupSnapshotId")).isNotNull();
        assertThat(jdbc.sql("select count(*) from " + q).query(Long.class).single()).isEqualTo(620L);

        // 核对各分段行内容、null 与精确时间类型
        Map<String, Object> row1 = jdbc.sql("select title, qty, note, local_ts, exact_tstz, shift_date from " + q + " where id = 1")
                .query((rs, idx) -> Map.<String, Object>of(
                        "title", rs.getString("title"),
                        "qty", rs.getInt("qty"),
                        "note", rs.getString("note"),
                        "local_ts", rs.getObject("local_ts", LocalDateTime.class),
                        "exact_tstz", rs.getObject("exact_tstz", OffsetDateTime.class).toInstant(),
                        "shift_date", rs.getObject("shift_date", LocalDate.class)
                )).single();
        assertThat(row1.get("title")).isEqualTo("row-1");
        assertThat(row1.get("note")).isEqualTo("memo-1");
        assertThat(row1.get("local_ts")).isEqualTo(LocalDateTime.of(2026, 12, 8, 9, 30, 15));
        assertThat(row1.get("exact_tstz")).isEqualTo(expectedInstant);
        assertThat(row1.get("shift_date")).isEqualTo(LocalDate.of(2026, 12, 8));

        Boolean row2NoteIsNull = jdbc.sql("select note is null from " + q + " where id = 2").query(Boolean.class).single();
        assertThat(row2NoteIsNull).isTrue();
        Boolean row250OmittedNulls = jdbc.sql("select note is null and extra is null from " + q + " where id = 250").query(Boolean.class).single();
        assertThat(row250OmittedNulls).isTrue();
        String row250Title = jdbc.sql("select title from " + q + " where id = 250").query(String.class).single();
        assertThat(row250Title).isEqualTo("row-250");
        LocalDate row620Date = jdbc.sql("select shift_date from " + q + " where id = 620")
                .query((rs, idx) -> rs.getObject(1, LocalDate.class)).single();
        assertThat(row620Date).isEqualTo(LocalDate.of(2026, 12, 10));

        // 验证 bigserial 序列已对齐到 >= 620，后续新增不会主键冲突
        Long nextId = jdbc.sql("insert into " + q + " (title, qty) values ('after-batch', 777) returning id")
                .query(Long.class).single();
        assertThat(nextId).isGreaterThan(620L);
    }

    @Test
    void rateLimitAtomicCteEnforcesExactLimitAndRecordsEvents() {
        String bucket = "cap-cte-rl-" + UUID.randomUUID();
        for (int i = 0; i < 3; i++) {
            rateLimitService.check(bucket, 3, 60, "RL_EXCEEDED", "too many");
        }
        assertThatThrownBy(() -> rateLimitService.check(bucket, 3, 60, "RL_EXCEEDED", "too many"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException ae = (ApiException) ex;
                    assertThat(ae.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                    assertThat(ae.code()).isEqualTo("RL_EXCEEDED");
                });
        assertThat(jdbc.sql("select count(*) from rate_limit_event where bucket = ? and outcome = 'allowed'")
                .param(bucket).query(Long.class).single()).isEqualTo(3L);
        assertThat(jdbc.sql("select count(*) from rate_limit_event where bucket = ? and outcome = 'rejected'")
                .param(bucket).query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    void agwTokenServicePerKeyLocksPreventSlowUserFromBlockingOtherUsers() throws Exception {
        CountDownLatch slowUserEntered = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth/oauth/token", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (body.contains("username=slow_alice")) {
                slowUserEntered.countDown();
                try { Thread.sleep(700); } catch (InterruptedException ignored) { }
                respondJson(ex, 200, "{\"access_token\":\"metis-alice\",\"expires_in\":300}");
            } else {
                respondJson(ex, 200, "{\"access_token\":\"metis-bob\",\"expires_in\":300}");
            }
        });
        server.createContext("/api/agw-admin/api/auth/metis", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String tok = body.contains("metis-alice") ? "agw-alice-jwt" : "agw-bob-jwt";
            respondJson(ex, 200, "{\"success\":true,\"data\":{\"accessToken\":\"" + tok + "\"}}");
        });
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            String root = "http://127.0.0.1:" + server.getAddress().getPort();
            AgwClientTokenService tokenSvc = new AgwClientTokenService(
                    new AgwClientProperties("cid", "csec", root + "/oauth/oauth/token", root + "/api/agw-admin", null));

            Future<String> aliceFuture = pool.submit(() -> tokenSvc.authorizationForUser("slow_alice"));
            assertThat(slowUserEntered.await(3, TimeUnit.SECONDS)).isTrue();

            long t0 = System.nanoTime();
            String bobToken = tokenSvc.authorizationForUser("fast_bob");
            long bobElapsedMs = (System.nanoTime() - t0) / 1_000_000;

            assertThat(bobToken).isEqualTo("agw-bob-jwt");
            assertThat(bobElapsedMs).as("慢用户换票不应阻塞其他用户的并发换票").isLessThan(450L);
            assertThat(aliceFuture.get(5, TimeUnit.SECONDS)).isEqualTo("agw-alice-jwt");
        } finally {
            pool.shutdownNow();
            server.stop(0);
        }
    }

    @Test
    void dataSourceCircuitBreakerFastFailsAfter5ErrorsAndCachedMode401DoesNotStorm() throws Exception {
        AtomicInteger cbHits = new AtomicInteger();
        AtomicInteger agwHits = new AtomicInteger();
        AtomicBoolean agwForce401 = new AtomicBoolean(false);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/flaky", ex -> {
            cbHits.incrementAndGet();
            respondJson(ex, 503, "{\"error\":\"upstream down\"}");
        });
        server.createContext("/agw-api/cached-check", ex -> {
            agwHits.incrementAndGet();
            String authz = ex.getRequestHeaders().getFirst("Authorization");
            String proj = ex.getRequestHeaders().getFirst("X-Project-Id");
            if (!agwForce401.get() && "Bearer fresh-token".equals(authz) && "proj-1".equals(proj)) {
                respondJson(ex, 200, "{\"ok\":true}");
            } else {
                respondJson(ex, 401, "{\"error\":\"unauthorized\"}");
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            JdbcClient mockJdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
            when(mockJdbc.sql(contains("select u.login_name")).param(anyString()).query(String.class).optional())
                    .thenReturn(Optional.of("emp001"));
            when(mockJdbc.sql(contains("insert into data_source_call")).params(any(Object[].class)).update()).thenReturn(1);

            AgwClientTokenService mockTokens = mock(AgwClientTokenService.class);
            when(mockTokens.dataAuthMode()).thenReturn("auto");
            when(mockTokens.metisAccessTokenForUser("emp001")).thenReturn("fresh-token");
            when(mockTokens.authorizationForUser("emp001")).thenReturn("jwt-token");

            SourceProperties sp = new SourceProperties(List.of(), true, 5, 2 * 1024 * 1024, null);
            DataSourceService ds = new DataSourceService(mockJdbc, mock(AppRepository.class), mock(CloudService.class), sp, mockTokens);

            // 1. 连续 5 次 503 失败后触发熔断，第 6 次立即快速失败 503 SOURCE_CIRCUIT_OPEN（不再访问上游）
            DataSourceService.Source flakySrc = new DataSourceService.Source(
                    "src_flaky", "ws_1", "flaky_api", "Flaky", "", "GET",
                    "http://127.0.0.1:" + port + "/flaky",
                    List.of(), null, "none", null, null, null, null, "manual", null);
            for (int i = 0; i < 5; i++) {
                assertThatThrownBy(() -> ds.call(flakySrc, Json.obj(), null, "test"))
                        .isInstanceOf(ApiException.class)
                        .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("SOURCE_UPSTREAM"));
            }
            assertThat(cbHits.get()).isEqualTo(5);

            assertThatThrownBy(() -> ds.call(flakySrc, Json.obj(), null, "test"))
                    .isInstanceOf(ApiException.class)
                    .satisfies(ex -> {
                        ApiException ae = (ApiException) ex;
                        assertThat(ae.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                        assertThat(ae.code()).isEqualTo("SOURCE_CIRCUIT_OPEN");
                    });
            assertThat(cbHits.get()).as("熔断开启后不应再发起上游 HTTP 请求").isEqualTo(5);

            // 重置熔断器后恢复探测
            ds.resetCircuitBreakersForTest();

            // 2. 已缓存命中模式的主机后续遇到 401：仅失效令牌并重试该模式 1 次（总计 2 次请求，不再遍历全部 5 种头）
            DataSourceService.Source agwSrc = new DataSourceService.Source(
                    "src_agw", "ws_1", "agw_cached", "AGW Cached", "", "GET",
                    "http://127.0.0.1:" + port + "/agw-api/cached-check",
                    List.of(), null, "agw_user", "proj-1", null, null, null, "agw", "p:a1");
            Map<String, Object> first = ds.call(agwSrc, Json.obj(), null, "test");
            assertThat(first.get("status")).isEqualTo(200);

            agwForce401.set(true);
            agwHits.set(0);
            assertThatThrownBy(() -> ds.call(agwSrc, Json.obj(), null, "test"))
                    .isInstanceOf(ApiException.class)
                    .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("SOURCE_UPSTREAM"));
            assertThat(agwHits.get()).as("已缓存模式遇到 401 仅应请求 2 次（首试 + 刷新令牌复试 1 次）").isEqualTo(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void mcpRegistryEnforcesAllowedHostsAndBlocksDestructiveToolCalls() {
        // 1. allowedHosts 白名单：拒绝白名单外主机（403 MCP_HOST_FORBIDDEN），放行匹配通配符或精确域名的主机
        McpRegistryService restrictedMcp = new McpRegistryService(jdbc, serviceCrypto);
        SourceProperties restrictedProps = new SourceProperties(
                List.of("*.csot.tcl.com", "mcp.internal.local"), false, 10, 2 * 1024 * 1024, null);
        ReflectionTestUtils.setField(restrictedMcp, "sourceProps", restrictedProps);

        assertThatThrownBy(() -> restrictedMcp.validateMcpEndpointUrl("https://evil.example.com/mcp", false))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException ae = (ApiException) ex;
                    assertThat(ae.status()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(ae.code()).isEqualTo("MCP_HOST_FORBIDDEN");
                });
        restrictedMcp.validateMcpEndpointUrl("https://ai.csot.tcl.com/mcp", false);
        restrictedMcp.validateMcpEndpointUrl("https://mcp.internal.local/rpc", false);

        // 2. 只读/破坏性工具门禁：拦截 destructive 动词前缀和 destructiveHint=true
        String srvKey = "mcp-guard-" + Ids.newId("m").substring(2, 8);
        Map<String, Object> created = mcpRegistry.create(Json.M.valueToTree(Map.of(
                "serverKey", srvKey,
                "name", "破坏性门禁测试MCP",
                "transport", "http",
                "endpointUrl", "https://mcp.example.local/rpc",
                "tools", List.of(
                        Map.of("name", "delete_records", "description", "删除记录"),
                        Map.of("name", "run_maintenance", "description", "执行变更",
                                "annotations", Map.of("destructiveHint", true, "readOnlyHint", false))
                )
        )), "admin-test");
        cleanupMcps.add(String.valueOf(created.get("id")));

        for (String blockedTool : List.of("delete_records", "drop_table", "exec_sql_write", "run_maintenance")) {
            assertThatThrownBy(() -> mcpRegistry.callTool(srvKey, blockedTool, Json.obj(), "t1", "a1"))
                    .isInstanceOf(ApiException.class)
                    .satisfies(ex -> {
                        ApiException ae = (ApiException) ex;
                        assertThat(ae.status()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ae.code()).isEqualTo("MCP_TOOL_MUTATION_BLOCKED");
                    });
        }
    }

    @Test
    void automationTriggerEnforcesMinFiveMinuteCronAndAutoPausesAfterFiveFailures() {
        String wsId = workspaces.create().id();
        cleanupWs.add(wsId);
        String appId = Ids.newId("app");
        cleanupApps.add(appId);
        apps.insert(new AppRow(
                appId, wsId, "触发器频率与熔断测试应用", false, "web", "", "", "", "", false, "agent", "default",
                false, "ready", "generate", "React", "static", true, "atg-" + appId.substring(appId.length() - 6),
                List.of(), null, null, null, null, null
        ));

        // 1. 频率高于每 5 分钟一次的 Cron 全部拒绝 400 VALIDATION
        for (String tooFrequent : List.of("* * * * *", "*/1 * * * *", "*/2 * * * *", "*/3 * * * *", "*/4 * * * *", "0-59 * * * *")) {
            assertThatThrownBy(() -> triggers.createOrUpdate(wsId, appId, Json.read("""
                    {"name":"高频Cron","kind":"cron","cronExpr":"%s","actionType":"cloud_function"}
                    """.formatted(tooFrequent))))
                    .isInstanceOf(ApiException.class)
                    .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(HttpStatus.BAD_REQUEST));
        }

        // */5 * * * * 合法通过
        Map<String, Object> created = triggers.createOrUpdate(wsId, appId, Json.read("""
                {
                  "name": "合法5分钟触发器",
                  "kind": "cron",
                  "cronExpr": "*/5 * * * *",
                  "actionType": "cloud_function",
                  "actionConfig": {}
                }
                """));
        String triggerId = String.valueOf(created.get("id"));
        assertThat(created.get("enabled")).isEqualTo(true);

        // 2. 连续失败 4 次仍保持启用，第 5 次失败自动暂停（enabled=false, consecutive_failures=5, paused_reason 非空）
        for (int i = 1; i <= 4; i++) {
            assertThatThrownBy(() -> triggers.runNow(wsId, appId, triggerId, Json.obj()))
                    .isInstanceOf(ApiException.class);
            Map<String, Object> row = triggers.list(wsId, appId).get(0);
            assertThat(row.get("enabled")).isEqualTo(true);
            assertThat(row.get("consecutiveFailures")).isEqualTo(i);
            assertThat(row.get("pausedReason")).isNull();
        }

        assertThatThrownBy(() -> triggers.runNow(wsId, appId, triggerId, Json.obj()))
                .isInstanceOf(ApiException.class);
        Map<String, Object> paused = triggers.list(wsId, appId).get(0);
        assertThat(paused.get("enabled")).isEqualTo(false);
        assertThat(paused.get("consecutiveFailures")).isEqualTo(5);
        assertThat(String.valueOf(paused.get("pausedReason"))).contains("连续失败 5 次已自动暂停");

        // 3. 用户重新启用后，consecutive_failures 与 paused_reason 清零
        Map<String, Object> reEnabled = triggers.createOrUpdate(wsId, appId, Json.read("""
                {
                  "id": "%s",
                  "name": "合法5分钟触发器",
                  "kind": "cron",
                  "cronExpr": "*/5 * * * *",
                  "enabled": true,
                  "actionType": "cloud_function",
                  "actionConfig": {}
                }
                """.formatted(triggerId)));
        assertThat(reEnabled.get("enabled")).isEqualTo(true);
        assertThat(reEnabled.get("consecutiveFailures")).isEqualTo(0);
        assertThat(reEnabled.get("pausedReason")).isNull();
    }

    private static void respondJson(com.sun.net.httpserver.HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
