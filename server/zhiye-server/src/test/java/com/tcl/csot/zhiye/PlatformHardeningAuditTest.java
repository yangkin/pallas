package com.tcl.csot.zhiye;

import com.sun.net.httpserver.HttpServer;
import com.tcl.csot.zhiye.config.FeishuOAuthProperties;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.filter.SiteFilter;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.service.cloud.CloudPolicy;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.service.common.RemoteStopService;
import com.tcl.csot.zhiye.service.connector.FeishuOAuthService;
import com.tcl.csot.zhiye.service.runtime.DeployLogBroadcaster;
import com.tcl.csot.zhiye.service.runtime.MonolithServiceManager;
import com.tcl.csot.zhiye.service.runtime.ServiceCrypto;
import com.tcl.csot.zhiye.service.runtime.ServiceProxyHandler;
import com.tcl.csot.zhiye.service.workspace.QuotaService;
import com.tcl.csot.zhiye.service.workspace.WorkspaceService;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 全栈高危漏洞与多副本一致性加固回归测试：
 * 1. 飞书个人授权多副本并发刷新（PostgreSQL SELECT ... FOR UPDATE 严格单次轮换，不误标 expired）
 * 2. SiteFilter 内联 JSON XSS 转义与 RFC 3986 路径解码（保留 '+'，拦截非法 '%'）
 * 3. RemoteStopService 跨副本停止信号
 * 4. DeployLogBroadcaster 跨副本 PostgreSQL 日志持久化与回放
 * 5. QuotaService PostgreSQL 事务级咨询锁跨副本互斥
 * 6. CloudService 强类型筛选校验返回 400（而非 PostgreSQL 500）
 * 7. ServiceProxyHandler 超限 413 拒绝与 SSE 流式响应头透传
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/zhiye_test?currentSchema=ctx_audit_hardening",
        "spring.flyway.schemas=ctx_audit_hardening",
        "zhiye.feishu.oauth.allow-loopback-for-test=true"
})
@ActiveProfiles({"api", "site", "test"})
class PlatformHardeningAuditTest {

    @Autowired JdbcClient jdbc;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired TransactionTemplate txTemplate;
    @Autowired WorkspaceService workspaces;
    @Autowired AppRepository apps;
    @Autowired ServiceCrypto crypto;
    @Autowired FeishuOAuthProperties oauthProps;
    @Autowired RemoteStopService remoteStop;
    @Autowired DeployLogBroadcaster deployLogs;
    @Autowired QuotaService quota;
    @Autowired CloudService cloud;
    @Autowired MonolithServiceManager monolith;
    @Autowired ServiceProxyHandler proxyHandler;

    private final List<String> cleanupWs = new ArrayList<>();
    private final List<String> cleanupApps = new ArrayList<>();
    private final List<String> cleanupStopKeys = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (String key : cleanupStopKeys) {
            jdbc.sql("delete from conversation_stop where conversation_id = ?").param(key).update();
        }
        cleanupStopKeys.clear();
        for (String appId : cleanupApps) {
            jdbc.sql("delete from app_deploy_log_event where app_id = ?").param(appId).update();
            jdbc.sql("delete from app_service where app_id = ?").param(appId).update();
            jdbc.sql("delete from app_cloud_table where app_id = ?").param(appId).update();
            jdbc.sql("delete from app_cloud where app_id = ?").param(appId).update();
            jdbc.sql("delete from app where id = ?").param(appId).update();
        }
        cleanupApps.clear();
        for (String ws : cleanupWs) {
            jdbcTemplate.update("DELETE FROM workspace_feishu_oauth WHERE workspace_id = ?", ws);
            jdbc.sql("delete from workspace where id = ?").param(ws).update();
        }
        cleanupWs.clear();
    }

    @Test
    void feishuOAuthMultiReplicaRefreshRotatesRefreshTokenExactlyOnce() throws Exception {
        AtomicInteger refreshCalls = new AtomicInteger();
        Set<String> consumedRefreshTokens = ConcurrentHashMap.newKeySet();
        HttpServer mockFeishu = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockFeishu.createContext("/open-apis/authen/v2/oauth/token", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int seq = refreshCalls.incrementAndGet();
            String rt = "";
            for (String p : body.split("&")) {
                if (p.startsWith("refresh_token=")) rt = p.substring("refresh_token=".length());
            }
            // 模拟真实飞书单次消费轮换：同一个 refresh_token 第二次提交直接返回 400 invalid_grant
            if (!consumedRefreshTokens.add(rt)) {
                byte[] err = "{\"code\":20003,\"error\":\"invalid_grant\",\"error_description\":\"refresh_token already used\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(400, err.length);
                ex.getResponseBody().write(err);
                ex.close();
                return;
            }
            try { Thread.sleep(80); } catch (InterruptedException ignored) {}
            String respJson = """
                    {"code":0,"access_token":"u-fresh-%d","refresh_token":"rt-rotated-%d","expires_in":7200,"refresh_token_expires_in":604800,"scope":"bitable:app:readonly"}
                    """.formatted(seq, seq);
            byte[] resp = respJson.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        mockFeishu.start();
        try {
            String ws = workspaces.create().id();
            cleanupWs.add(ws);
            String apiBase = "http://127.0.0.1:" + mockFeishu.getAddress().getPort();
            String tokEnc = crypto.encrypt(Json.write(Map.of("accessToken", "u-stale", "refreshToken", "rt-initial")));
            String secEnc = crypto.encrypt("cli-secret-1");
            jdbcTemplate.update("""
                    INSERT INTO workspace_feishu_oauth
                      (workspace_id, brand, app_id, app_secret_enc, api_base, accounts_base,
                       feishu_name, granted_scopes, tokens_enc, access_expires_at, refresh_expires_at, status)
                    VALUES (?, 'feishu', 'cli_test', ?, ?, ?, '测试同学', 'bitable:app:readonly', ?, ?, ?, 'active')
                    """, ws, secEnc, apiBase, apiBase, tokEnc,
                    Timestamp.from(Instant.now().minusSeconds(60)),
                    Timestamp.from(Instant.now().plusSeconds(3600)));

            // 模拟 2 个完全独立的副本实例（拥有各自的 JVM 内存锁）共享同一 PostgreSQL
            FeishuOAuthService replicaA = new FeishuOAuthService(jdbcTemplate, crypto, oauthProps);
            FeishuOAuthService replicaB = new FeishuOAuthService(jdbcTemplate, crypto, oauthProps);
            ReflectionTestUtils.setField(replicaA, "txTemplate", txTemplate);
            ReflectionTestUtils.setField(replicaB, "txTemplate", txTemplate);

            ExecutorService pool = Executors.newFixedThreadPool(6);
            CyclicBarrier barrier = new CyclicBarrier(6);
            List<Future<FeishuOAuthService.UserTokenResult>> futures = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                FeishuOAuthService svc = (i % 2 == 0) ? replicaA : replicaB;
                futures.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return svc.getValidAccessToken(ws, true);
                }));
            }
            for (Future<FeishuOAuthService.UserTokenResult> f : futures) {
                FeishuOAuthService.UserTokenResult r = f.get(10, TimeUnit.SECONDS);
                assertEquals("u-fresh-1", r.accessToken());
            }
            pool.shutdownNow();

            assertEquals(1, refreshCalls.get(), "跨副本并发刷新只能调用飞书换票接口 1 次");
            String status = jdbcTemplate.queryForObject(
                    "SELECT status FROM workspace_feishu_oauth WHERE workspace_id = ?", String.class, ws);
            assertEquals("active", status, "有效授权绝不能被并发竞态误写为 expired");
        } finally {
            mockFeishu.stop(0);
        }
    }

    @Test
    void siteFilterInlineJsonEscapesScriptBreakoutAndDecodeUriPathPreservesPlus() {
        String raw = SiteFilter.safeInlineJson(Map.of(
                "name", "助手</script><script>alert(1)</script>",
                "welcome", "a > b && c < d\u2028line2"));
        assertFalse(raw.contains("</script>"), "内联 JSON 必须转义 </script> 防止 XSS");
        assertFalse(raw.contains("<"), "内联 JSON 不能包含原始 <");
        assertFalse(raw.contains(">"), "内联 JSON 不能包含原始 >");
        assertEquals("助手</script><script>alert(1)</script>", Json.read(raw).path("name").asText());

        // RFC 3986 路径解码：保留 '+'，正确解码合法 UTF-8 %XX，非法 '%' 抛出 IllegalArgumentException
        assertEquals("/assets/C++_guide.pdf", SiteFilter.decodeUriPath("/assets/C++_guide.pdf"));
        assertEquals("/docs/中文+v2.pdf", SiteFilter.decodeUriPath("/docs/%E4%B8%AD%E6%96%87+v2.pdf"));
        assertThrows(IllegalArgumentException.class, () -> SiteFilter.decodeUriPath("/api/search/50%"));
        assertThrows(IllegalArgumentException.class, () -> SiteFilter.decodeUriPath("/%zz"));
    }

    @Test
    void remoteStopAndCrossReplicaDeployLogsAndAdvisoryQuotaLockWork() throws Exception {
        // 1. 跨副本停止信号
        String stopKey = "ask:ws_test:" + Ids.newId("app");
        cleanupStopKeys.add(stopKey);
        Instant startedAt = remoteStop.clearAndMarkStart(stopKey);
        assertFalse(remoteStop.isStopped(stopKey, startedAt));
        remoteStop.signalStop(stopKey);
        assertTrue(remoteStop.isStopped(stopKey, startedAt));
        Instant nextStart = remoteStop.clearAndMarkStart(stopKey);
        assertFalse(remoteStop.isStopped(stopKey, nextStart));

        // 2. 跨副本部署日志持久化和另一实例读取
        String appId = Ids.newId("app");
        cleanupApps.add(appId);
        DeployLogBroadcaster replicaWriter = new DeployLogBroadcaster(jdbc);
        DeployLogBroadcaster replicaReader = new DeployLogBroadcaster(jdbc);
        replicaWriter.reset(appId, "live", "ver_1");
        replicaWriter.emitLog(appId, "step 1 build ok");
        replicaWriter.emitDone(appId, "ready");
        List<DeployLogBroadcaster.DeployEvent> replayed = replicaReader.recent(appId);
        assertEquals(3, replayed.size());
        assertEquals("stage", replayed.get(0).type());
        assertEquals("step 1 build ok", replayed.get(1).line());
        assertEquals("done", replayed.get(2).type());

        // 3. QuotaService 跨实例 PostgreSQL 咨询锁互斥
        String ws = workspaces.create().id();
        cleanupWs.add(ws);
        QuotaService qReplicaA = new QuotaService(null, null, jdbc);
        QuotaService qReplicaB = new QuotaService(null, null, jdbc);
        ReflectionTestUtils.setField(qReplicaA, "txTemplate", txTemplate);
        ReflectionTestUtils.setField(qReplicaB, "txTemplate", txTemplate);

        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CyclicBarrier barrier = new CyclicBarrier(6);
        List<Future<Integer>> fs = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            QuotaService q = (i % 2 == 0) ? qReplicaA : qReplicaB;
            fs.add(pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return q.withWorkspaceLock(ws, () -> {
                    int cur = inFlight.incrementAndGet();
                    maxInFlight.accumulateAndGet(cur, Math::max);
                    try { Thread.sleep(30); } catch (InterruptedException ignored) {}
                    inFlight.decrementAndGet();
                    return 1;
                });
            }));
        }
        for (Future<Integer> f : fs) assertEquals(1, f.get(10, TimeUnit.SECONDS));
        pool.shutdownNow();
        assertEquals(1, maxInFlight.get(), "跨实例同一工作空间咨询锁必须严格串行互斥");
    }

    @Test
    void cloudServiceValidatesTypedFilterValuesAs400InsteadOf500() {
        String ws = workspaces.create().id();
        cleanupWs.add(ws);
        String appId = Ids.newId("app");
        cleanupApps.add(appId);
        apps.insert(new AppRow(
                appId, ws, "筛选校验应用", false, "web", "", "", "", "", false, "agent", "default",
                false, "ready", "generate", "React", "static", true, "flt-" + appId.substring(appId.length() - 6),
                List.of(), null, null, null, null, null
        ));
        String schema = "app_" + appId.replaceAll("[^a-zA-Z0-9]", "_");
        jdbc.sql("create schema if not exists \"" + schema + "\"").update();
        jdbc.sql("create table if not exists \"" + schema + "\".\"orders\" (id bigserial primary key, qty int, active boolean, day date, created_at timestamptz default now(), updated_at timestamptz default now(), created_by text, created_by_name text, updated_by text)").update();
        jdbc.sql("insert into app_cloud (app_id, status, schema_name, storage_prefix, token_hash) values (?, 'on', ?, ?, '')")
                .params(appId, schema, "cloud/" + appId + "/").update();
        jdbc.sql("insert into app_cloud_table (app_id, name, columns, policy) values (?, 'orders', ?::jsonb, '{}'::jsonb)")
                .params(appId, Json.write(Map.of("qty", "int", "active", "boolean", "day", "date"))).update();

        var c = new CloudService.Cloud(appId, "on", schema, "cloud/" + appId + "/", new CloudService.Instant0(""));
        var who = CloudPolicy.Who.ANON;

        for (Map<String, String> badQuery : List.of(
                Map.of("qty__gte", "abc"),
                Map.of("qty", ""),
                Map.of("active", "maybe"),
                Map.of("day", "not-a-date"),
                Map.of("after", "not-a-num"))) {
            ApiException ex = assertThrows(ApiException.class, () -> cloud.list(c, "orders", badQuery, who),
                    "非法筛选参数应返回 400 VALIDATION: " + badQuery);
            assertEquals(HttpStatus.BAD_REQUEST, ex.status());
        }

        // 合法筛选正常返回
        Map<String, Object> ok = cloud.list(c, "orders", Map.of("qty__gte", "1", "active", "true", "day", "2026-12-04"), who);
        assertEquals(0L, ok.get("total"));
        jdbc.sql("drop schema if exists \"" + schema + "\" cascade").update();
    }

    @Test
    void serviceProxyHandlerRejectsOversizedBodyAndStreamsSse() throws Exception {
        HttpServer mockBackend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockBackend.createContext("/api/stream", ex -> {
            ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            ex.sendResponseHeaders(200, 0);
            try (OutputStream out = ex.getResponseBody()) {
                out.write("data: chunk1\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(60);
                out.write("data: chunk2\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (InterruptedException ignored) { }
        });
        mockBackend.start();
        try {
            String ws = workspaces.create().id();
            cleanupWs.add(ws);
            String appId = Ids.newId("app");
            cleanupApps.add(appId);
            String slug = "prx-" + appId.substring(appId.length() - 6);
            AppRow app = new AppRow(
                    appId, ws, "代理流式测试", false, "web", "", "", "", "", false, "agent", "default",
                    false, "ready", "generate", "Node.js", "service", true, slug,
                    List.of(), null, null, null, null, null);
            apps.insert(app);
            String endpoint = "http://127.0.0.1:" + mockBackend.getAddress().getPort();
            jdbc.sql("""
                    insert into app_service (app_id, runtime, framework, port, status, endpoint_url, updated_at)
                    values (?, 'node', 'express', ?, 'running', ?, now())
                    """).params(appId, mockBackend.getAddress().getPort(), endpoint).update();

            // 1. Content-Length 超过 64MB 直接返回 413
            MockHttpServletRequest hugeReq = new MockHttpServletRequest("POST", "/api/upload");
            hugeReq.addHeader("Content-Length", String.valueOf(70L * 1024 * 1024));
            MockHttpServletResponse hugeRes = new MockHttpServletResponse();
            // 直接使用 stub manager 返回 mock endpoint
            MonolithServiceManager stubMgr = org.mockito.Mockito.mock(MonolithServiceManager.class);
            org.mockito.Mockito.when(stubMgr.ensureAwake(appId)).thenReturn(endpoint);
            ServiceProxyHandler handler = new ServiceProxyHandler(stubMgr, null);

            handler.proxy(app, "/api/upload", hugeReq, hugeRes, null, false, false, null);
            assertEquals(413, hugeRes.getStatus());

            // 2. SSE 流式响应设置 X-Accel-Buffering: no 并完整透传多个事件块
            MockHttpServletRequest sseReq = new MockHttpServletRequest("GET", "/api/stream");
            MockHttpServletResponse sseRes = new MockHttpServletResponse();
            handler.proxy(app, "/api/stream", sseReq, sseRes, null, false, false, null);
            assertEquals(200, sseRes.getStatus());
            assertEquals("no", sseRes.getHeader("X-Accel-Buffering"));
            String body = sseRes.getContentAsString();
            assertTrue(body.contains("data: chunk1"));
            assertTrue(body.contains("data: chunk2"));
        } finally {
            mockBackend.stop(0);
        }
    }
}
