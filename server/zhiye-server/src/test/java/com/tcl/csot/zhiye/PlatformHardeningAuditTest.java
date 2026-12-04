package com.tcl.csot.zhiye;

import com.sun.net.httpserver.HttpServer;
import com.tcl.csot.zhiye.config.AuthProperties;
import com.tcl.csot.zhiye.config.FeishuOAuthProperties;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.entity.VersionRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.filter.SiteFilter;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.service.admin.AdminAuthService;
import com.tcl.csot.zhiye.service.cloud.CloudPolicy;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.service.common.RemoteStopService;
import com.tcl.csot.zhiye.service.connector.AutomationTriggerService;
import com.tcl.csot.zhiye.service.connector.EnterpriseConnectorService;
import com.tcl.csot.zhiye.service.connector.FeishuControlPlaneService;
import com.tcl.csot.zhiye.service.connector.FeishuOAuthService;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.service.runtime.DeployLogBroadcaster;
import com.tcl.csot.zhiye.service.runtime.LocalServiceRuntimeProvider;
import com.tcl.csot.zhiye.service.runtime.MonolithServiceManager;
import com.tcl.csot.zhiye.service.runtime.ScriptRunnerService;
import com.tcl.csot.zhiye.service.runtime.ServiceCrypto;
import com.tcl.csot.zhiye.service.runtime.ServiceProxyHandler;
import com.tcl.csot.zhiye.service.task.TaskSignals;
import com.tcl.csot.zhiye.service.workspace.QuotaService;
import com.tcl.csot.zhiye.service.workspace.WorkspaceService;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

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
@AutoConfigureMockMvc
@ActiveProfiles({"api", "site", "test"})
class PlatformHardeningAuditTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired TransactionTemplate txTemplate;
    @Autowired WorkspaceService workspaces;
    @Autowired AppRepository apps;
    @Autowired VersionRepository versions;
    @Autowired GitService git;
    @Autowired ServiceCrypto crypto;
    @Autowired FeishuOAuthProperties oauthProps;
    @Autowired RemoteStopService remoteStop;
    @Autowired DeployLogBroadcaster deployLogs;
    @Autowired QuotaService quota;
    @Autowired CloudService cloud;
    @Autowired MonolithServiceManager monolith;
    @Autowired ServiceProxyHandler proxyHandler;
    @Autowired FeishuControlPlaneService feishuControlPlane;
    @Autowired EnterpriseConnectorService connectors;
    @Autowired AutomationTriggerService triggers;
    @Autowired ScriptRunnerService scriptRunner;
    @Autowired TaskSignals signals;
    @Autowired AuthProperties authProps;
    @Autowired com.tcl.csot.zhiye.controller.TaskController taskController;

    private final List<String> cleanupWs = new ArrayList<>();
    private final List<String> cleanupApps = new ArrayList<>();
    private final List<String> cleanupStopKeys = new ArrayList<>();
    private final List<String> cleanupConnectors = new ArrayList<>();
    private final List<String> cleanupFeishuSessions = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (String sid : cleanupFeishuSessions) {
            jdbc.sql("delete from feishu_control_session where id = ?").param(sid).update();
        }
        cleanupFeishuSessions.clear();
        for (String cid : cleanupConnectors) {
            jdbc.sql("delete from connector_call_audit where connector_id = ?").param(cid).update();
            jdbc.sql("delete from enterprise_connector where id = ?").param(cid).update();
        }
        cleanupConnectors.clear();
        for (String key : cleanupStopKeys) {
            jdbc.sql("delete from conversation_stop where conversation_id = ?").param(key).update();
        }
        cleanupStopKeys.clear();
        for (String appId : cleanupApps) {
            jdbc.sql("update app set current_version_id = null, published_version_id = null where id = ?").param(appId).update();
            jdbc.sql("delete from script_run where app_id = ?").param(appId).update();
            jdbc.sql("delete from app_trigger_run where app_id = ?").param(appId).update();
            jdbc.sql("delete from app_trigger where app_id = ?").param(appId).update();
            jdbc.sql("delete from app_deploy_log_event where app_id = ?").param(appId).update();
            jdbc.sql("delete from app_service where app_id = ?").param(appId).update();
            jdbc.sql("delete from app_cloud_table where app_id = ?").param(appId).update();
            jdbc.sql("delete from app_cloud where app_id = ?").param(appId).update();
            jdbc.sql("delete from version where app_id = ?").param(appId).update();
            jdbc.sql("delete from app where id = ?").param(appId).update();
            try { git.deleteRepo(appId); } catch (Exception ignored) { }
        }
        cleanupApps.clear();
        for (String ws : cleanupWs) {
            jdbc.sql("delete from asset where workspace_id = ?").param(ws).update();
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

    @Test
    void feishuPublicWebhooksFailClosedVerifyTokenOrSignatureAndBlockReplay() throws Exception {
        // 1. 默认未配置令牌/签名密钥时，公网 Webhook 严格 Fail-Closed 返回 401
        mvc.perform(post("/api/webhooks/feishu/events")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"url_verification\",\"challenge\":\"chk_1\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("FEISHU_WEBHOOK_UNCONFIGURED"));

        mvc.perform(post("/api/webhooks/feishu/card-action")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":{\"value\":{\"action\":\"approve_publish\",\"sessionId\":\"fses_any\"}}}"))
                .andExpect(status().isUnauthorized());

        // 2. 配置 Verification Token 与 Encrypt Key 后：错误令牌 401、合法令牌 200、合法签名 200、过期时间戳 401
        ReflectionTestUtils.setField(feishuControlPlane, "webhookVerificationToken", "vtok-secret-2026");
        ReflectionTestUtils.setField(feishuControlPlane, "webhookEncryptKey", "ekey-secret-2026");
        try {
            mvc.perform(post("/api/webhooks/feishu/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"type\":\"url_verification\",\"challenge\":\"chk_2\",\"token\":\"wrong\"}"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("INVALID_FEISHU_WEBHOOK"));

            mvc.perform(post("/api/webhooks/feishu/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"type\":\"url_verification\",\"challenge\":\"chk_ok\",\"token\":\"vtok-secret-2026\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.challenge").value("chk_ok"));

            String rawBody = "{\"type\":\"url_verification\",\"challenge\":\"chk_sig\"}";
            String ts = String.valueOf(Instant.now().getEpochSecond());
            String nonce = "nonce-abc";
            String sig = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((ts + nonce + "ekey-secret-2026" + rawBody).getBytes(StandardCharsets.UTF_8)));

            mvc.perform(post("/api/webhooks/feishu/events")
                            .header("X-Lark-Request-Timestamp", ts)
                            .header("X-Lark-Request-Nonce", nonce)
                            .header("X-Lark-Signature", sig)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(rawBody))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.challenge").value("chk_sig"));

            String staleTs = String.valueOf(Instant.now().getEpochSecond() - 600);
            String staleSig = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((staleTs + nonce + "ekey-secret-2026" + rawBody).getBytes(StandardCharsets.UTF_8)));
            mvc.perform(post("/api/webhooks/feishu/events")
                            .header("X-Lark-Request-Timestamp", staleTs)
                            .header("X-Lark-Request-Nonce", nonce)
                            .header("X-Lark-Signature", staleSig)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(rawBody))
                    .andExpect(status().isUnauthorized());

            // 3. 审批会话不可重放（驳回后再次提交 approve_publish 必须报 409）
            String ws = workspaces.create().id();
            cleanupWs.add(ws);
            String appId = Ids.newId("app");
            cleanupApps.add(appId);
            apps.insert(new AppRow(
                    appId, ws, "审批重放测试", false, "web", "", "", "", "", false, "agent", "default",
                    false, "ready", "generate", "React", "static", true, "rpl-" + appId.substring(appId.length() - 6),
                    List.of(), null, null, null, null, null));
            Map<String, Object> reqRes = feishuControlPlane.handleFeishuEvent(
                    Json.read("{\"text\":\"@Pallas 发布 审批重放测试\",\"appId\":\"" + appId + "\"}"), ws);
            String sid = String.valueOf(reqRes.get("sessionId"));
            cleanupFeishuSessions.add(sid);

            Map<String, Object> rej = feishuControlPlane.handleCardAction(
                    Json.read("{\"action\":{\"value\":{\"action\":\"reject\",\"sessionId\":\"" + sid + "\"}}}"));
            assertEquals("rejected", rej.get("cardStatus"));

            ApiException replay = assertThrows(ApiException.class, () -> feishuControlPlane.handleCardAction(
                    Json.read("{\"action\":{\"value\":{\"action\":\"approve_publish\",\"sessionId\":\"" + sid + "\"}}}")));
            assertEquals(HttpStatus.CONFLICT, replay.status());
        } finally {
            ReflectionTestUtils.setField(feishuControlPlane, "webhookVerificationToken", "");
            ReflectionTestUtils.setField(feishuControlPlane, "webhookEncryptKey", "");
        }
    }

    @Test
    void enterpriseConnectorBlocksSsrfAllowedHostsBypassAndGlobalSecretExfil() {
        // 1. 元数据/回环/链路本地地址即便被塞进 config.allowedHosts 也必须拦截
        for (String badUrl : List.of(
                "http://100.100.100.200/latest/meta-data/",
                "http://169.254.169.254/latest/meta-data/",
                "http://0.0.0.0:8080/internal",
                "http://[::1]:8080/api/admin",
                "http://[fe80::1]/meta")) {
            var evilCfg = Json.obj();
            evilCfg.putArray("allowedHosts")
                    .add("100.100.100.200").add("169.254.169.254").add("0.0.0.0").add("::1").add("fe80::1");
            assertThrows(ApiException.class, () -> EnterpriseConnectorService.validateOutboundUrl(badUrl, evilCfg),
                    "SSRF 必须无条件拦截受限地址：" + badUrl);
        }

        // 2. 普通工作空间创建连接器不能通过 config.allowedHosts 绕过白名单，也不能填非法 apiBase
        String ws = workspaces.create().id();
        cleanupWs.add(ws);
        assertThrows(ApiException.class, () -> connectors.upsertForWorkspace(ws, Json.read("""
                {
                  "name": "SSRF 尝试",
                  "kind": "feishu_bot",
                  "config": {"allowedHosts": ["evil.example.com"]},
                  "secrets": {"webhookUrl": "https://evil.example.com/hook"}
                }
                """)));
        assertThrows(ApiException.class, () -> connectors.upsertForWorkspace(ws, Json.read("""
                {
                  "name": "非法 apiBase",
                  "kind": "feishu_bitable",
                  "config": {"apiBase": "https://evil.example.com", "allowedHosts": ["evil.example.com"]}
                }
                """)));

        // 3. 普通工作空间探测平台全局连接器时，严禁覆盖 apiBase 窃取平台 appSecret
        Map<String, Object> globalConn = connectors.upsert(null, Json.read("""
                {
                  "name": "平台全局飞书应用",
                  "kind": "feishu_bitable",
                  "platformWide": true,
                  "config": {"appId": "cli_platform_global"},
                  "secrets": {"appSecret": "corp-platform-secret-never-leak"}
                }
                """));
        String globalId = String.valueOf(globalConn.get("id"));
        cleanupConnectors.add(globalId);

        ApiException ex = assertThrows(ApiException.class, () -> connectors.probeBitableTables(ws, Json.read("""
                {
                  "connectorId": "%s",
                  "bitableUrl": "https://tcl-csot.feishu.cn/base/bascnTest123?table=tbl1",
                  "apiBase": "https://evil.example.com",
                  "config": {"allowedHosts": ["evil.example.com"]}
                }
                """.formatted(globalId))));
        assertEquals(HttpStatus.FORBIDDEN, ex.status());
    }

    @Test
    void scriptRunnerScrubsPlatformSecretsFromSubprocessEnv() throws Exception {
        String ws = workspaces.create().id();
        cleanupWs.add(ws);
        String appId = Ids.newId("app");
        cleanupApps.add(appId);
        apps.insert(new AppRow(
                appId, ws, "环境变量隔离脚本", false, "web", "", "", "", "", false, "agent", "default",
                false, "ready", "generate", "Node.js", "script", true, "scr-" + appId.substring(appId.length() - 6),
                List.of(), null, null, null, null, null));

        Path tmp = Files.createTempDirectory("zhiye-scr-audit-");
        try {
            git.initEmpty(appId);
            git.checkout(appId, null, tmp, "script");
            Files.writeString(tmp.resolve("dump_env.mjs"),
                    "console.log(JSON.stringify(Object.keys(process.env).sort()));", StandardCharsets.UTF_8);
            var cr = git.commitWorkspace(appId, tmp, "init env check", "audit");
            VersionRow v1 = versions.insert(appId, "V1", "generate", cr.commit(), cr.tree(), null, null, null, null);
            jdbc.sql("update app set current_version_id = ? where id = ?").params(v1.id(), appId).update();
        } finally {
            GitService.deleteRecursively(tmp);
        }

        Map<String, Object> run = scriptRunner.run(ws, appId, null, "dump_env.mjs", "", "", Map.of("SAFE_CUSTOM", "ok"), 10);
        assertEquals(0, run.get("exitCode"));
        String stdout = String.valueOf(run.get("stdout")).trim();
        var keys = Json.read(stdout);
        List<String> keyList = new ArrayList<>();
        keys.forEach(n -> keyList.add(n.asText()));

        assertTrue(keyList.contains("SAFE_CUSTOM"));
        assertTrue(keyList.contains("ZHIYE_APP_ID"));
        for (String k : keyList) {
            String upper = k.toUpperCase(Locale.ROOT);
            assertFalse(upper.contains("PASSWORD") || upper.contains("SECRET") || upper.contains("API_KEY")
                            || upper.contains("TOKEN") || upper.startsWith("SPRING_") || upper.startsWith("KIMI_"),
                    "脚本子进程绝不应继承平台敏感环境变量：" + k);
        }
    }

    @Test
    void assetContentAndDraftPreviewEnforceSandboxCspAndSafeDecoding() throws Exception {
        // 1. /api/assets/{id}/content 对 HTML 与 SVG 强制 attachment 下载并附带 CSP sandbox
        var wsObj = workspaces.create();
        cleanupWs.add(wsObj.id());
        jakarta.servlet.http.Cookie wsCookie = new jakarta.servlet.http.Cookie("zhiye_ws", wsObj.token());

        MockMultipartFile htmlFile = new MockMultipartFile("file", "xss.html", "text/html",
                "<script>alert(1)</script>".getBytes(StandardCharsets.UTF_8));
        String uploadRes = mvc.perform(multipart("/api/assets").file(htmlFile).cookie(wsCookie))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String htmlId = Json.read(uploadRes).path("id").asText();

        mvc.perform(get("/api/assets/" + htmlId + "/content").cookie(wsCookie))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.startsWith("attachment")))
                .andExpect(header().string("Content-Security-Policy", org.hamcrest.Matchers.containsString("sandbox")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));

        MockMultipartFile svgFile = new MockMultipartFile("file", "icon.svg", "image/svg+xml",
                "<svg xmlns='http://www.w3.org/2000/svg' onload='alert(1)'/>".getBytes(StandardCharsets.UTF_8));
        String svgRes = mvc.perform(multipart("/api/assets").file(svgFile).cookie(wsCookie))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String svgId = Json.read(svgRes).path("id").asText();

        mvc.perform(get("/api/assets/" + svgId + "/content").cookie(wsCookie))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.startsWith("attachment")))
                .andExpect(header().string("Content-Security-Policy", org.hamcrest.Matchers.containsString("sandbox")));

        // 1b. 内联 PDF 放行 Chrome PDFium（object-src 'self'，仍保持 default-src 'none' 无脚本），强制下载时仍用 sandbox
        MockMultipartFile pdfFile = new MockMultipartFile("file", "manual.pdf", "application/pdf",
                "%PDF-1.4\n%%EOF\n".getBytes(StandardCharsets.UTF_8));
        String pdfRes = mvc.perform(multipart("/api/assets").file(pdfFile).cookie(wsCookie))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String pdfId = Json.read(pdfRes).path("id").asText();

        mvc.perform(get("/api/assets/" + pdfId + "/content").cookie(wsCookie))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.startsWith("inline")))
                .andExpect(header().string("Content-Security-Policy", "default-src 'none'; object-src 'self'; style-src 'unsafe-inline'"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));

        mvc.perform(get("/api/assets/" + pdfId + "/content?download=1").cookie(wsCookie))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.startsWith("attachment")))
                .andExpect(header().string("Content-Security-Policy", "default-src 'none'; sandbox"));

        // 2. /api/tasks/{id}/draft-preview/{token}/** 必须下发 CSP sandbox（不含 allow-same-origin），且畸形 % 路径返回 400
        Path draftWs = Files.createTempDirectory("zhiye-draft-csp-");
        String taskId = "tsk_csp_" + Ids.newId("t").substring(2, 8);
        String tok = "tok_csp_123456";
        try {
            Files.writeString(draftWs.resolve("index.html"), "<!doctype html><html><body>hi</body></html>", StandardCharsets.UTF_8);
            signals.registerDraftPreview(taskId, tok, "static", draftWs);

            String csp = mvc.perform(get("/api/tasks/" + taskId + "/draft-preview/" + tok + "/"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getHeader("Content-Security-Policy");
            assertNotNull(csp);
            assertTrue(csp.contains("sandbox") && csp.contains("allow-scripts"));
            assertFalse(csp.contains("allow-same-origin"), "主域草稿预览绝不能开放 allow-same-origin");

            MockHttpServletRequest badPctReq = new MockHttpServletRequest("GET", "/api/tasks/" + taskId + "/draft-preview/" + tok + "/%ZZ");
            assertEquals(400, taskController.draftPreview(taskId, tok, badPctReq).getStatusCode().value());

            // 文件名带 '+' 必须按字面保留，不能被 URLDecoder 转为空格
            Files.writeString(draftWs.resolve("a+b.txt"), "plus-ok", StandardCharsets.UTF_8);
            MockHttpServletRequest plusReq = new MockHttpServletRequest("GET", "/api/tasks/" + taskId + "/draft-preview/" + tok + "/a+b.txt");
            var plusRes = taskController.draftPreview(taskId, tok, plusReq);
            assertEquals(200, plusRes.getStatusCode().value());
            assertEquals("plus-ok", new String(Objects.requireNonNull(plusRes.getBody()), StandardCharsets.UTF_8));
        } finally {
            signals.remove(taskId);
            GitService.deleteRecursively(draftWs);
        }
    }

    @Test
    void automationTriggerRejectsCrossAppIdorOverwrite() {
        String wsA = workspaces.create().id();
        String wsB = workspaces.create().id();
        cleanupWs.add(wsA);
        cleanupWs.add(wsB);

        String appA = Ids.newId("app");
        String appB = Ids.newId("app");
        cleanupApps.add(appA);
        cleanupApps.add(appB);
        apps.insert(new AppRow(appA, wsA, "应用A", false, "web", "", "", "", "", false, "agent", "default",
                false, "ready", "generate", "React", "static", true, "ta-" + appA.substring(appA.length() - 6),
                List.of(), null, null, null, null, null));
        apps.insert(new AppRow(appB, wsB, "应用B", false, "web", "", "", "", "", false, "agent", "default",
                false, "ready", "generate", "React", "static", true, "tb-" + appB.substring(appB.length() - 6),
                List.of(), null, null, null, null, null));

        Map<String, Object> created = triggers.createOrUpdate(wsA, appA, Json.read("""
                {"name":"A的合法触发器","kind":"cron","cronExpr":"0 9 * * *","actionType":"feishu_card"}
                """));
        String trgId = String.valueOf(created.get("id"));

        ApiException ex = assertThrows(ApiException.class, () -> triggers.createOrUpdate(wsB, appB, Json.read("""
                {"id":"%s","name":"B尝试越权劫持","kind":"cron","cronExpr":"* * * * *","actionType":"feishu_card"}
                """.formatted(trgId))));
        assertEquals(HttpStatus.FORBIDDEN, ex.status());

        List<Map<String, Object>> listA = triggers.list(wsA, appA);
        assertEquals(1, listA.size());
        assertEquals("A的合法触发器", listA.get(0).get("name"));
    }

    @Test
    void internalEndpointFilterBlocksForwardedTrafficAndMinorHardeningChecks() throws Exception {
        // 1. 经由外部 Ingress/反向代理转发到 /internal/**、/fnapi/**、/llm/**（含百分号编码与矩阵参数混淆）必须直接 404
        mvc.perform(get("/internal/app-connectors/list").header("X-Forwarded-For", "10.0.0.1"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/fnapi/db/list").header("X-Forwarded-Host", "pallas.csot.tcl.com")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());
        var internalFilter = new com.tcl.csot.zhiye.filter.InternalEndpointFilter();
        for (String obfuscated : List.of(
                "/%69nternal/app-connectors/list",
                "/internal;x=1/app-connectors/list",
                "//internal/app-connectors/list",
                "/foo/../internal/app-connectors/list",
                "/fnapi;x=1/db/query",
                "/%66napi/db/query",
                "/llm;x=1/v1/models",
                "/%6clm/v1/models")) {
            MockHttpServletRequest fReq = new MockHttpServletRequest("GET", obfuscated);
            fReq.addHeader("X-Forwarded-For", "203.0.113.10");
            MockHttpServletResponse fRes = new MockHttpServletResponse();
            final boolean[] passed = {false};
            internalFilter.doFilter(fReq, fRes, (rq, rs) -> passed[0] = true);
            assertEquals(404, fRes.getStatus(), "代理混淆路径必须被拦截 404: " + obfuscated);
            assertFalse(passed[0], "被拦截的混淆路径不应放行到后端控制器: " + obfuscated);
        }
        // SsoAuthFilter/RequestPaths 必须识别 /%61pi 与 /api;x=1 混淆，且不允许混淆路径命中公开白名单
        for (String apiBypass : List.of("/%61pi/apps", "/api;x=1/apps", "/api/webhooks;x=1/feishu/events")) {
            MockHttpServletRequest aReq = new MockHttpServletRequest("GET", apiBypass);
            assertTrue(com.tcl.csot.zhiye.util.RequestPaths.matchesProtectedPrefix(aReq, "/api"),
                    "必须识别为受保护 /api 前缀: " + apiBypass);
        }
        assertTrue(com.tcl.csot.zhiye.util.RequestPaths.hasObfuscation(new MockHttpServletRequest("GET", "/api/webhooks;x=1/feishu/events")));
        assertTrue(com.tcl.csot.zhiye.util.RequestPaths.hasObfuscation(new MockHttpServletRequest("GET", "/api/webhooks/../apps")));

        // 2. AdminAuthService 登录名白名单忽略大小写
        AdminAuthService authSvc = new AdminAuthService(jdbc, authProps, "Admin,YangKai37", "", "");
        assertTrue(authSvc.isAllowlistedLogin("yangkai37"));
        assertTrue(authSvc.isAllowlistedLogin("YANGKAI37"));
        assertTrue(authSvc.isAllowlistedLogin("admin"));
        assertFalse(authSvc.isAllowlistedLogin("someoneelse"));

        // 3. ServiceProxyHandler.tryServeStatic 阻止指向静态目录外的符号链接
        Path outside = Files.createTempFile("zhiye-static-secret-", ".txt");
        Path staticDir = Files.createTempDirectory("zhiye-static-dir-");
        try {
            Files.writeString(outside, "TOP_SECRET", StandardCharsets.UTF_8);
            Files.createSymbolicLink(staticDir.resolve("leak.txt"), outside);
            LocalServiceRuntimeProvider stubLocal = org.mockito.Mockito.mock(LocalServiceRuntimeProvider.class);
            MonolithServiceManager stubMgr = org.mockito.Mockito.mock(MonolithServiceManager.class);
            String appId = Ids.newId("app");
            org.mockito.Mockito.when(stubLocal.staticDir(appId, false)).thenReturn(staticDir);
            org.mockito.Mockito.when(stubMgr.ensureAwake(appId)).thenThrow(new IllegalStateException("offline"));
            ServiceProxyHandler h = new ServiceProxyHandler(stubMgr, stubLocal);

            AppRow fakeApp = new AppRow(appId, "ws_x", "sym", false, "web", "", "", "", "", false, "agent", "default",
                    false, "ready", "generate", "Node.js", "service", true, "sym-test",
                    List.of(), null, null, null, null, null);
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/leak.txt");
            MockHttpServletResponse res = new MockHttpServletResponse();
            h.proxy(fakeApp, "/leak.txt", req, res, null, false, false, null);
            assertEquals(503, res.getStatus(), "符号链接逃逸文件绝不能被静态直出");
            assertFalse(res.getContentAsString().contains("TOP_SECRET"));
        } finally {
            Files.deleteIfExists(outside);
            GitService.deleteRecursively(staticDir);
        }

        // 4. CloudService.increment 忽略 null 的 min/max，非法非数字 min 返回 400
        String ws = workspaces.create().id();
        cleanupWs.add(ws);
        String appId = Ids.newId("app");
        cleanupApps.add(appId);
        apps.insert(new AppRow(appId, ws, "增量校验", false, "web", "", "", "", "", false, "agent", "default",
                false, "ready", "generate", "React", "static", true, "inc-" + appId.substring(appId.length() - 6),
                List.of(), null, null, null, null, null));
        String schema = "app_" + appId.replaceAll("[^a-zA-Z0-9]", "_");
        jdbc.sql("create schema if not exists \"" + schema + "\"").update();
        jdbc.sql("create table if not exists \"" + schema + "\".\"stock\" (id bigserial primary key, qty int, created_at timestamptz default now(), updated_at timestamptz default now(), created_by text, created_by_name text, updated_by text)").update();
        jdbc.sql("insert into app_cloud (app_id, status, schema_name, storage_prefix, token_hash) values (?, 'on', ?, ?, '')")
                .params(appId, schema, "cloud/" + appId + "/").update();
        jdbc.sql("insert into app_cloud_table (app_id, name, columns, policy) values (?, 'stock', ?::jsonb, '{}'::jsonb)")
                .params(appId, Json.write(Map.of("qty", "int"))).update();
        try {
            var c = new CloudService.Cloud(appId, "on", schema, "cloud/" + appId + "/", new CloudService.Instant0(""));
            Map<String, Object> row = cloud.insert(c, "stock", Json.read("{\"qty\":10}"), CloudPolicy.Who.ANON);
            long rowId = ((Number) row.get("id")).longValue();
            Map<String, Object> incOk = cloud.increment(c, "stock", rowId,
                    Json.read("{\"column\":\"qty\",\"delta\":5,\"min\":null,\"max\":null}"), CloudPolicy.Who.ANON);
            assertEquals(15, ((Number) incOk.get("qty")).intValue());

            ApiException badMin = assertThrows(ApiException.class, () -> cloud.increment(c, "stock", rowId,
                    Json.read("{\"column\":\"qty\",\"delta\":1,\"min\":\"abc\"}"), CloudPolicy.Who.ANON));
            assertEquals(HttpStatus.BAD_REQUEST, badMin.status());
        } finally {
            jdbc.sql("drop schema if exists \"" + schema + "\" cascade").update();
        }
    }
}
