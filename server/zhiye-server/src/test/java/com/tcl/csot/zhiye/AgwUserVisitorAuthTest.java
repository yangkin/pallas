package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.tcl.csot.zhiye.service.cloud.CloudPolicy;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.service.cloud.FunctionService;
import com.tcl.csot.zhiye.service.connector.EnterpriseConnectorService;
import com.tcl.csot.zhiye.service.source.DataSourceService;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AGW 用户态数据源（agw_user）跨用户权限隔离端到端验证：
 * 1. 绑定 agw_user 数据源的应用在「内网公开」下禁止发布（409 ACCESS_MISMATCH），需改为「员工登录」或「指定人员」。
 * 2. 已发布站点中：张三（创建人）、李四（有权限访问者）、王五（无数据湖授权访问者）各自使用本人 SSO 工号换取 AGW 令牌；
 *    王五绝不会借用张三的身份越权查到数据。
 * 3. 即使站点访问级别被改回公开，未登录访问者调 /__zhiye/source/{key} 也会被 401 LOGIN_REQUIRED 拦截，不触达上游 AGW。
 * 4. 全栈服务内部网关（/internal/app-connectors/source/query）、云函数（/fnapi/source）与匿名预览均严格遵守按访问者本人鉴权。
 */
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/zhiye_test?currentSchema=ctx_agw_visitor_auth",
        "spring.flyway.schemas=ctx_agw_visitor_auth",
        "zhiye.auth.mode=sso",
        "zhiye.auth.sso.user-info-url={self}/test-sso/self",
        "zhiye.auth.sso.secure-cookie=false",
        "zhiye.workspace.max-apps=1000",
        "zhiye.sources.allow-loopback=true"
})
class AgwUserVisitorAuthTest extends IntegrationTest {

    private static HttpServer mockAgw;
    private static int mockAgwPort;
    private static final List<String> seenTokens = new CopyOnWriteArrayList<>();

    @DynamicPropertySource
    static void registerMockAgw(DynamicPropertyRegistry registry) throws IOException {
        if (mockAgw == null) {
            mockAgw = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            mockAgw.createContext("/oauth/oauth/token", ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String user = "client";
                for (String pair : body.split("&")) {
                    String[] kv = pair.split("=", 2);
                    if (kv.length == 2 && "username".equals(kv[0])) {
                        user = URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
                    }
                }
                respond(ex, 200, "{\"access_token\":\"metis-tok-" + user + "\",\"expires_in\":3600}");
            });
            mockAgw.createContext("/api/agw-admin/api/auth/metis", ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String code = Json.read(body).path("code").asText("");
                respond(ex, 200, "{\"code\":\"ok\",\"success\":true,\"data\":{\"accessToken\":\"agw-jwt-" + code + "\"}}");
            });
            mockAgw.createContext("/agw-api/finance/ledger", ex -> {
                String auth = ex.getRequestHeaders().getFirst("x-metis-key");
                if (auth == null || auth.isBlank()) auth = ex.getRequestHeaders().getFirst("Authentication");
                if (auth == null || auth.isBlank()) auth = ex.getRequestHeaders().getFirst("Authorization");
                seenTokens.add(String.valueOf(auth));
                if ("metis-tok-alice".equals(auth)) {
                    respond(ex, 200, "{\"viewer\":\"alice\",\"scope\":\"FIN_HQ\",\"amount\":9999}");
                } else if ("metis-tok-bob".equals(auth)) {
                    respond(ex, 200, "{\"viewer\":\"bob\",\"scope\":\"T11_FIN\",\"amount\":320}");
                } else if ("metis-tok-carol".equals(auth)) {
                    respond(ex, 403, "{\"code\":\"FORBIDDEN\",\"message\":\"用户 carol 未申请财务数据湖授权\"}");
                } else {
                    respond(ex, 401, "{\"code\":\"UNAUTHORIZED\",\"message\":\"unknown token: " + auth + "\"}");
                }
            });
            mockAgw.start();
            mockAgwPort = mockAgw.getAddress().getPort();
        }
        String root = "http://127.0.0.1:" + mockAgwPort;
        registry.add("zhiye.agw.client.client-id", () -> "pallas-test");
        registry.add("zhiye.agw.client.client-secret", () -> "pallas-secret");
        registry.add("zhiye.agw.client.token-url", () -> root + "/oauth/oauth/token");
        registry.add("zhiye.agw.client.base-url", () -> root + "/api/agw-admin");
    }

    @AfterAll
    static void stopMockAgw() {
        if (mockAgw != null) {
            mockAgw.stop(0);
            mockAgw = null;
        }
    }

    @Autowired JdbcClient jdbc;
    @Autowired CloudService cloud;
    @Autowired FunctionService functions;
    @Autowired EnterpriseConnectorService connectors;
    @Autowired DataSourceService dataSources;

    @BeforeEach
    void clearTokens() {
        seenTokens.clear();
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private Client login(String who) {
        Client c = new Client(port);
        c.ok(c.send("POST", "/api/auth/sso/callback", Map.of("accessToken", "tok-" + who), Map.of()));
        return c;
    }

    private static String location(Client.Res r) {
        return r.raw().headers().firstValue("Location").orElseThrow();
    }

    private static String pathOf(String url) {
        URI u = URI.create(url);
        return u.getRawPath() + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());
    }

    private Client.Res enterSite(Client visitor, String host, String path) {
        var first = visitor.getWithHost(path, host);
        if (first.status() != 302) return first;
        var toSite = visitor.get(pathOf(location(first)));
        assertThat(toSite.status()).isEqualTo(302);
        var back = visitor.getWithHost(pathOf(location(toSite)), host);
        assertThat(back.status()).isEqualTo(302);
        return visitor.getWithHost(path, host);
    }

    @Test
    void publishedSiteFunctionsAndServiceEnforceCurrentVisitorAgwIdentity() {
        Client alice = login("alice");
        String wsAlice = alice.ok(alice.get("/api/workspace")).path("id").asText();

        // 1. 张三（alice）通过 AGW 导入一个 agw_user 财务数据湖查询数据源并绑定到应用
        Map<String, Object> srcDef = Map.of(
                "key", "finance_ledger",
                "name", "财务数据湖明细",
                "description", "按当前登录员工数据湖权限查询财务明细",
                "method", "GET",
                "url", "http://127.0.0.1:" + mockAgwPort + "/agw-api/finance/ledger",
                "params", List.of(),
                "authType", "agw_user",
                "authHeader", "fin-proj-01"
        );
        Map<String, Object> createdSrc = dataSources.importExternal(wsAlice, "agw", "fin-proj-01:ledger", Json.M.valueToTree(srcDef));
        String sourceId = String.valueOf(createdSrc.get("id"));

        // 创建人试调用：使用 alice 自己的身份
        JsonNode testRes = alice.ok(alice.post("/api/sources/" + sourceId + "/test", Map.of()));
        assertThat(testRes.path("data").path("viewer").asText()).isEqualTo("alice");
        assertThat(seenTokens).containsExactly("metis-tok-alice");
        seenTokens.clear();

        JsonNode app = alice.createApp("财务域多技能数据看板");
        String appId = app.path("id").asText();
        assertThat(alice.waitTask(alice.ok(alice.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");
        alice.ok(alice.post("/api/apps/" + appId + "/sources", Map.of("sourceId", sourceId)));

        // 2. 发布前校验：绑定了 agw_user 数据源时，「内网公开」禁止发布
        JsonNode accessView = alice.ok(alice.get("/api/apps/" + appId + "/access"));
        assertThat(accessView.path("sourcesNeedingLogin").toString()).contains("财务数据湖明细");
        var blockedPub = alice.post("/api/apps/" + appId + "/publish", Map.of());
        assertThat(blockedPub.status()).isEqualTo(409);
        assertThat(blockedPub.code()).isEqualTo("ACCESS_MISMATCH");
        assertThat(blockedPub.body()).contains("财务数据湖明细");

        // 切换为「员工登录」后允许发布
        alice.ok(alice.put("/api/apps/" + appId + "/access", Map.of("level", "login", "members", List.of(), "admins", List.of())));
        JsonNode pub = alice.ok(alice.post("/api/apps/" + appId + "/publish", Map.of()));
        String host = pub.path("siteUrl").asText().replace("http://", "").replace("/", "").replace(":8083", ":" + port);

        // 3. 已发布站点跨用户隔离：alice / bob / carol 各自拿自己的工号调 AGW，绝不借用创建人 alice 的令牌
        Map<String, String> siteHeaders = Map.of("Host", host, "X-Zhiye-Request", "1");

        // 3a) 张三（创建人）访问 -> metis-tok-alice
        assertThat(enterSite(alice, host, "/").status()).isEqualTo(200);
        var qAlice = alice.send("POST", "/__zhiye/source/finance_ledger", Map.of(), siteHeaders);
        assertThat(qAlice.status()).isEqualTo(200);
        assertThat(qAlice.json().path("data").path("viewer").asText()).isEqualTo("alice");

        // 3b) 李四（有 T11 财务权限的访问者）访问 -> 必须收到 metis-tok-bob，返回 bob 的数据
        Client bob = login("bob");
        assertThat(enterSite(bob, host, "/").status()).isEqualTo(200);
        var qBob = bob.send("POST", "/__zhiye/source/finance_ledger", Map.of(), siteHeaders);
        assertThat(qBob.status()).isEqualTo(200);
        assertThat(qBob.json().path("data").path("viewer").asText()).isEqualTo("bob");
        assertThat(qBob.json().path("data").path("scope").asText()).isEqualTo("T11_FIN");

        // 3c) 王五（未申请财务数据湖权限的访问者）访问 -> 必须收到 metis-tok-carol 并被上游 403 拒绝，绝不能借用 alice 越权！
        Client carol = login("carol");
        assertThat(enterSite(carol, host, "/").status()).isEqualTo(200);
        var qCarol = carol.send("POST", "/__zhiye/source/finance_ledger", Map.of(), siteHeaders);
        assertThat(qCarol.status()).isEqualTo(502);
        assertThat(qCarol.body()).contains("用户 carol 未申请财务数据湖授权");
        assertThat(qCarol.body()).doesNotContain("FIN_HQ").doesNotContain("9999");

        assertThat(seenTokens).containsExactly("metis-tok-alice", "metis-tok-bob", "metis-tok-carol");
        seenTokens.clear();

        // 4. 预览接口：作者预览（admin）使用 alice；匿名预览（anon）直接 401 且不触发上游调用
        String previewAdminToken = cloud.mint(appId, 300, "admin");
        var prevAdmin = alice.send("POST", "/cloud/" + appId + "/source/finance_ledger", Map.of(),
                Map.of("Authorization", "Bearer " + previewAdminToken));
        assertThat(prevAdmin.status()).isEqualTo(200);
        assertThat(prevAdmin.json().path("data").path("viewer").asText()).isEqualTo("alice");
        assertThat(seenTokens).containsExactly("metis-tok-alice");
        seenTokens.clear();

        String previewAnonToken = cloud.mint(appId, 300, "anon");
        var prevAnon = alice.send("POST", "/cloud/" + appId + "/source/finance_ledger", Map.of(),
                Map.of("Authorization", "Bearer " + previewAnonToken));
        assertThat(prevAnon.status()).isEqualTo(401);
        assertThat(prevAnon.code()).isEqualTo("LOGIN_REQUIRED");
        assertThat(seenTokens).isEmpty();

        // 5. 全栈服务内部连接器网关（/internal/app-connectors/source/query）：
        //    传 X-Zhiye-User-Login: bob -> 用 bob；缺失用户头 -> 直接 401 拒绝，绝不借用 alice！
        String connToken = connectors.issueAppConnectorToken(appId);
        var svcBob = alice.send("POST", "/internal/app-connectors/source/query",
                Map.of("key", "finance_ledger", "params", Map.of()),
                Map.of("Authorization", "Bearer " + connToken, "X-Zhiye-User-Login", "bob"));
        assertThat(svcBob.status()).isEqualTo(200);
        assertThat(svcBob.json().path("data").path("viewer").asText()).isEqualTo("bob");
        assertThat(seenTokens).containsExactly("metis-tok-bob");
        seenTokens.clear();

        var svcNoUser = alice.send("POST", "/internal/app-connectors/source/query",
                Map.of("key", "finance_ledger", "params", Map.of()),
                Map.of("Authorization", "Bearer " + connToken));
        assertThat(svcNoUser.status()).isEqualTo(401);
        assertThat(svcNoUser.code()).isEqualTo("LOGIN_REQUIRED");
        assertThat(seenTokens).isEmpty();

        // 6. 云函数代理（/fnapi/source）：访问者 bob 用 bob、匿名 401、后台定时触发器用创建人 alice
        String fnBobToken = mintFnToken(appId, "query_fin", new CloudPolicy.Who("u_bob", "bob", "李四", false));
        var fnBob = alice.send("POST", "/fnapi/source", Map.of("name", "finance_ledger", "params", Map.of()),
                Map.of("Authorization", "Bearer " + fnBobToken));
        assertThat(fnBob.status()).isEqualTo(200);
        assertThat(fnBob.json().path("data").path("viewer").asText()).isEqualTo("bob");

        String fnAnonToken = mintFnToken(appId, "query_fin", CloudPolicy.Who.ANON);
        var fnAnon = alice.send("POST", "/fnapi/source", Map.of("name", "finance_ledger", "params", Map.of()),
                Map.of("Authorization", "Bearer " + fnAnonToken));
        assertThat(fnAnon.status()).isEqualTo(401);
        assertThat(fnAnon.code()).isEqualTo("LOGIN_REQUIRED");

        String fnTriggerToken = mintFnToken(appId, "query_fin", new CloudPolicy.Who("trigger:trg_1", "automation", "自动化触发器", false, "fn:query_fin"));
        var fnTrigger = alice.send("POST", "/fnapi/source", Map.of("name", "finance_ledger", "params", Map.of()),
                Map.of("Authorization", "Bearer " + fnTriggerToken));
        assertThat(fnTrigger.status()).isEqualTo(200);
        assertThat(fnTrigger.json().path("data").path("viewer").asText()).isEqualTo("alice");
        assertThat(seenTokens).containsExactly("metis-tok-bob", "metis-tok-alice");
        seenTokens.clear();

        // 7. 兜底防线：即使数据库里站点访问级别被改成 public，匿名请求 /__zhiye/source/finance_ledger 仍 401 且不触达上游 AGW
        jdbc.sql("update app_site_access set level = 'public' where app_id = ?").param(appId).update();
        Client anon = new Client(port);
        var anonSiteQuery = anon.send("POST", "/__zhiye/source/finance_ledger", Map.of(), siteHeaders);
        assertThat(anonSiteQuery.status()).isEqualTo(401);
        assertThat(anonSiteQuery.code()).isEqualTo("LOGIN_REQUIRED");
        assertThat(seenTokens).isEmpty();
    }

    private String mintFnToken(String appId, String fn, CloudPolicy.Who caller) {
        try {
            var m = FunctionService.class.getDeclaredMethod("mint", String.class, String.class, CloudPolicy.Who.class);
            m.setAccessible(true);
            return (String) m.invoke(functions, appId, fn, caller);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
