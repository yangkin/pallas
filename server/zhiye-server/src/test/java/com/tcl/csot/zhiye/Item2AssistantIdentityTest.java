package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.tcl.csot.zhiye.service.cloud.CloudService;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Item 2：应用内 AI 助手数据面（发布态 /__zhiye/assistant/chat + /__zhiye/source/* 与预览态 /cloud/{id}/assistant/chat）
 * 调用企业数据源（agw_user / agw_key / bearer）的严格调用者身份隔离验收：
 * 1. 匿名访客调用 agw_user → 严格拦截 401 LOGIN_REQUIRED，假 AGW 收到 0 次含工作空间所有者凭据的请求；
 * 2. 员工 A（emp_a）调用 agw_user → 假 AGW 仅收到 emp_a 令牌，溯源展示 authIdentity="visitor" 与 emp_a；
 * 3. 员工 B（emp_b）调用 agw_user → 假 AGW 仅收到 emp_b 令牌（与 emp_a 及作者隔离），溯源展示 authIdentity="visitor" 与 emp_b；
 * 4. 应用凭据数据源（agw_key）→ 按独立应用凭据调用，溯源展示 authIdentity="app_credential"；
 * 5. 预览态 anon（preview_assistant_anon）与通用模拟成员 member（preview_assistant_member 无真实工号）调用 agw_user →
 *    严格拦截 401 LOGIN_REQUIRED，绝不回退借用工作空间所有者身份；指定真实员工预览 member:emp_a / member:emp_b 仅用对应员工本人令牌。
 */
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/zhiye_test?currentSchema=ctx_item2_identity",
        "spring.flyway.schemas=ctx_item2_identity",
        "zhiye.auth.mode=sso",
        "zhiye.auth.sso.user-info-url={self}/test-sso/self",
        "zhiye.auth.sso.secure-cookie=false",
        "zhiye.workspace.max-apps=1000",
        "zhiye.sources.allow-loopback=true"
})
class Item2AssistantIdentityTest extends IntegrationTest {
    static { System.setProperty("KIMI_API_KEY", System.getenv().getOrDefault("KIMI_API_KEY", "test-key")); }

    private record CapturedAgwRequest(String path, String metisKey, String authorization) {}

    private static HttpServer mockAgw;
    private static int mockAgwPort;
    private static final List<CapturedAgwRequest> seenRequests = new CopyOnWriteArrayList<>();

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
            mockAgw.createContext("/agw-api/hr/user-ledger", ex -> {
                String metis = ex.getRequestHeaders().getFirst("x-metis-key");
                String auth = ex.getRequestHeaders().getFirst("Authorization");
                seenRequests.add(new CapturedAgwRequest("/agw-api/hr/user-ledger", metis, auth));
                String tok = (metis != null && !metis.isBlank()) ? metis : String.valueOf(auth);
                if ("metis-tok-ws_owner".equals(tok)) {
                    respond(ex, 200, "{\"viewer\":\"ws_owner\",\"rows\":[{\"id\":1,\"owner\":\"ws_owner\",\"secret\":\"OWNER_ONLY\"}],\"total\":1}");
                } else if ("metis-tok-emp_a".equals(tok)) {
                    respond(ex, 200, "{\"viewer\":\"emp_a\",\"rows\":[{\"id\":2,\"owner\":\"emp_a\",\"dept\":\"FAB_A\"}],\"total\":1}");
                } else if ("metis-tok-emp_b".equals(tok)) {
                    respond(ex, 200, "{\"viewer\":\"emp_b\",\"rows\":[{\"id\":3,\"owner\":\"emp_b\",\"dept\":\"FAB_B\"}],\"total\":1}");
                } else {
                    respond(ex, 401, "{\"code\":\"UNAUTHORIZED\",\"message\":\"unknown token: " + tok + "\"}");
                }
            });
            mockAgw.createContext("/agw-api/shared/kpi", ex -> {
                String metis = ex.getRequestHeaders().getFirst("x-metis-key");
                String auth = ex.getRequestHeaders().getFirst("Authorization");
                seenRequests.add(new CapturedAgwRequest("/agw-api/shared/kpi", metis, auth));
                if ("Bearer agw-app-key-999".equals(auth)) {
                    respond(ex, 200, "{\"mode\":\"app_credential\",\"rows\":[{\"metric\":\"yield\",\"value\":98.5}],\"total\":1}");
                } else {
                    respond(ex, 401, "{\"code\":\"UNAUTHORIZED\",\"message\":\"invalid app key\"}");
                }
            });
            mockAgw.start();
            mockAgwPort = mockAgw.getAddress().getPort();
        }
        String root = "http://127.0.0.1:" + mockAgwPort;
        registry.add("zhiye.agw.client.client-id", () -> "pallas-item2");
        registry.add("zhiye.agw.client.client-secret", () -> "pallas-item2-secret");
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
    @Autowired DataSourceService dataSources;

    @BeforeEach
    void clearCaptured() {
        seenRequests.clear();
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

    private static String pathOf(String url) {
        URI u = URI.create(url);
        return u.getRawPath() + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());
    }

    private Client.Res enterSite(Client visitor, String host, String path) {
        var first = visitor.getWithHost(path, host);
        if (first.status() != 302) return first;
        var toSite = visitor.get(pathOf(first.raw().headers().firstValue("Location").orElseThrow()));
        assertThat(toSite.status()).isEqualTo(302);
        var back = visitor.getWithHost(pathOf(toSite.raw().headers().firstValue("Location").orElseThrow()), host);
        assertThat(back.status()).isEqualTo(302);
        return visitor.getWithHost(path, host);
    }

    private static List<Map.Entry<String, JsonNode>> parseSseEvents(String sseBody) {
        List<Map.Entry<String, JsonNode>> events = new ArrayList<>();
        String currentEvent = "";
        for (String rawLine : sseBody.replace("\r\n", "\n").split("\n")) {
            if (rawLine.isEmpty()) {
                currentEvent = "";
                continue;
            }
            if (rawLine.startsWith("event:")) {
                currentEvent = rawLine.substring(6).trim();
            } else if (rawLine.startsWith("data:")) {
                String json = rawLine.substring(5).trim();
                if (!json.isEmpty()) {
                    try {
                        events.add(Map.entry(currentEvent, Json.read(json)));
                    } catch (Exception ignored) { }
                }
            }
        }
        return events;
    }

    private static JsonNode findEvent(List<Map.Entry<String, JsonNode>> events, String name) {
        return events.stream()
                .filter(e -> name.equals(e.getKey()))
                .map(Map.Entry::getValue)
                .reduce((a, b) -> b)
                .orElseThrow(() -> new AssertionError("Missing SSE event: " + name + ", all=" + events));
    }

    @Test
    void enforcesStrictCallerIdentityAcrossPublishedSiteAndPreviewAssistant() {
        Client owner = login("ws_owner");
        String wsOwner = owner.ok(owner.get("/api/workspace")).path("id").asText();

        // 导入 agw_user 数据源与独立 agw_key 应用凭据数据源
        Map<String, Object> userSrcDef = new LinkedHashMap<>();
        userSrcDef.put("key", "hr_user_ledger");
        userSrcDef.put("name", "员工本人台账");
        userSrcDef.put("description", "按当前登录员工本人身份鉴权");
        userSrcDef.put("method", "GET");
        userSrcDef.put("url", "http://127.0.0.1:" + mockAgwPort + "/agw-api/hr/user-ledger");
        userSrcDef.put("params", List.of());
        userSrcDef.put("authType", "agw_user");
        userSrcDef.put("authHeader", "hr-proj-01");
        String userSrcId = String.valueOf(
                dataSources.importExternal(wsOwner, "agw", "hr-proj-01:ledger", Json.M.valueToTree(userSrcDef)).get("id"));

        Map<String, Object> appKeySrcDef = new LinkedHashMap<>();
        appKeySrcDef.put("key", "shared_kpi");
        appKeySrcDef.put("name", "产线公共良率");
        appKeySrcDef.put("description", "按独立应用凭据鉴权");
        appKeySrcDef.put("method", "GET");
        appKeySrcDef.put("url", "http://127.0.0.1:" + mockAgwPort + "/agw-api/shared/kpi");
        appKeySrcDef.put("params", List.of());
        appKeySrcDef.put("authType", "agw_key");
        appKeySrcDef.put("secret", "agw-app-key-999");
        String appKeySrcId = String.valueOf(
                dataSources.importExternal(wsOwner, "agw", "kpi-proj-01:shared", Json.M.valueToTree(appKeySrcDef)).get("id"));

        // 创建应用、绑定两个数据源、启用 AI 助手并按 login 模式发布
        JsonNode app = owner.createApp("员工台账与良率看板");
        String appId = app.path("id").asText();
        assertThat(owner.waitTask(owner.ok(owner.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");
        owner.ok(owner.post("/api/apps/" + appId + "/sources", Map.of("sourceId", userSrcId)));
        owner.ok(owner.post("/api/apps/" + appId + "/sources", Map.of("sourceId", appKeySrcId)));
        owner.ok(owner.send("PUT", "/api/apps/" + appId + "/assistant", Map.of("enabled", true), Map.of()));
        owner.ok(owner.put("/api/apps/" + appId + "/access",
                Map.of("level", "login", "members", List.of(), "admins", List.of())));
        JsonNode pub = owner.ok(owner.post("/api/apps/" + appId + "/publish", Map.of()));
        String host = pub.path("siteUrl").asText().replace("http://", "").replace("/", "").replace(":8083", ":" + port);
        Map<String, String> siteHeaders = Map.of(
                "Host", host,
                "X-Zhiye-Request", "1",
                "Accept", "text/event-stream");

        // ==================== A. 发布站点：emp_a 与 emp_b 严格隔离 ====================
        Client empA = login("emp_a");
        assertThat(enterSite(empA, host, "/").status()).isEqualTo(200);
        seenRequests.clear();

        // A1) 员工 A 调 /__zhiye/assistant/chat -> AGW 仅收到 emp_a 令牌，溯源 authIdentity="visitor" & emp_a
        var empAAst = empA.send("POST", "/__zhiye/assistant/chat",
                Map.of("runId", "item2-emp-a", "message", "查询我的台账 [source_query:hr_user_ledger]"), siteHeaders);
        assertThat(empAAst.status()).isEqualTo(200);
        assertThat(seenRequests).hasSize(1);
        assertThat(seenRequests.get(0).metisKey()).isEqualTo("metis-tok-emp_a");
        assertThat(empAAst.body()).contains("emp_a").doesNotContain("OWNER_ONLY").doesNotContain("ws_owner");
        JsonNode provA = findEvent(parseSseEvents(empAAst.body()), "provenance");
        List<JsonNode> provASources = new ArrayList<>();
        provA.path("sources").forEach(provASources::add);
        assertThat(provASources).anySatisfy(s -> {
            assertThat(s.path("name").asText()).contains("员工本人台账");
            assertThat(s.path("authIdentity").asText()).isEqualTo("visitor");
            assertThat(s.path("authLabel").asText()).contains("emp_a");
        });
        seenRequests.clear();

        // A2) 员工 B 调 /__zhiye/assistant/chat -> AGW 仅收到 emp_b 令牌（绝不混入 emp_a 或 ws_owner）
        Client empB = login("emp_b");
        assertThat(enterSite(empB, host, "/").status()).isEqualTo(200);
        var empBAst = empB.send("POST", "/__zhiye/assistant/chat",
                Map.of("runId", "item2-emp-b", "message", "查询我的台账 [source_query:hr_user_ledger]"), siteHeaders);
        assertThat(empBAst.status()).isEqualTo(200);
        assertThat(seenRequests).hasSize(1);
        assertThat(seenRequests.get(0).metisKey()).isEqualTo("metis-tok-emp_b");
        assertThat(empBAst.body()).contains("emp_b").doesNotContain("FAB_A").doesNotContain("OWNER_ONLY");
        JsonNode provB = findEvent(parseSseEvents(empBAst.body()), "provenance");
        List<JsonNode> provBSources = new ArrayList<>();
        provB.path("sources").forEach(provBSources::add);
        assertThat(provBSources).anySatisfy(s -> {
            assertThat(s.path("name").asText()).contains("员工本人台账");
            assertThat(s.path("authIdentity").asText()).isEqualTo("visitor");
            assertThat(s.path("authLabel").asText()).contains("emp_b");
        });
        seenRequests.clear();

        // A3) 应用凭据数据源（agw_key）：走独立应用凭据 Authorization: Bearer agw-app-key-999，溯源为 app_credential
        var appKeyRes = empA.send("POST", "/__zhiye/assistant/chat",
                Map.of("runId", "item2-app-key", "message", "查询公共良率 [source_query:shared_kpi]"), siteHeaders);
        assertThat(appKeyRes.status()).isEqualTo(200);
        assertThat(seenRequests).hasSize(1);
        assertThat(seenRequests.get(0).path()).isEqualTo("/agw-api/shared/kpi");
        assertThat(seenRequests.get(0).authorization()).isEqualTo("Bearer agw-app-key-999");
        assertThat(seenRequests.get(0).metisKey()).isNull();
        JsonNode provKey = findEvent(parseSseEvents(appKeyRes.body()), "provenance");
        List<JsonNode> provKeySources = new ArrayList<>();
        provKey.path("sources").forEach(provKeySources::add);
        assertThat(provKeySources).anySatisfy(s -> {
            assertThat(s.path("name").asText()).contains("产线公共良率");
            assertThat(s.path("authIdentity").asText()).isEqualTo("app_credential");
        });
        seenRequests.clear();

        // ==================== B. 发布站点匿名兜底防线（即使站点被改成 public） ====================
        jdbc.sql("update app_site_access set level = 'public', published_level = 'public' where app_id = ?")
                .param(appId).update();
        Client anon = new Client(port);

        // B1) 匿名直调 /__zhiye/source/hr_user_ledger -> 401 LOGIN_REQUIRED，AGW 0 请求
        var anonDirect = anon.send("POST", "/__zhiye/source/hr_user_ledger", Map.of(),
                Map.of("Host", host, "X-Zhiye-Request", "1"));
        assertThat(anonDirect.status()).isEqualTo(401);
        assertThat(anonDirect.code()).isEqualTo("LOGIN_REQUIRED");
        assertThat(seenRequests).isEmpty();

        // B2) 匿名调 /__zhiye/assistant/chat 查询 agw_user -> 严格拦截 LOGIN_REQUIRED，AGW 0 请求（绝不借用 ws_owner！）
        var anonAst = anon.send("POST", "/__zhiye/assistant/chat",
                Map.of("runId", "item2-anon-site", "message", "查询台账 [source_query:hr_user_ledger]"), siteHeaders);
        assertThat(anonAst.status()).isEqualTo(200);
        assertThat(seenRequests).isEmpty();
        assertThat(anonAst.body())
                .contains("LOGIN_REQUIRED")
                .contains("requiresLogin")
                .doesNotContain("OWNER_ONLY")
                .doesNotContain("ws_owner");
        List<Map.Entry<String, JsonNode>> anonEvents = parseSseEvents(anonAst.body());
        JsonNode anonStep = findEvent(anonEvents, "step_done");
        assertThat(anonStep.path("ok").asBoolean()).isFalse();

        // B3) 匿名在 public 站点查询应用凭据数据源（agw_key）仍按应用凭据正常运行
        var anonAppKey = anon.send("POST", "/__zhiye/assistant/chat",
                Map.of("runId", "item2-anon-appkey", "message", "查询公共良率 [source_query:shared_kpi]"), siteHeaders);
        assertThat(anonAppKey.status()).isEqualTo(200);
        assertThat(seenRequests).hasSize(1);
        assertThat(seenRequests.get(0).authorization()).isEqualTo("Bearer agw-app-key-999");
        seenRequests.clear();

        // ==================== C. 工作台预览态（/cloud/{id}/assistant/chat） ====================
        // C1) 预览 anon（preview_assistant_anon）调 agw_user -> 拒绝 LOGIN_REQUIRED，AGW 0 请求
        String prevAnonTok = cloud.mint(appId, 300, "anon");
        var prevAnon = owner.send("POST", "/cloud/" + appId + "/assistant/chat",
                Map.of("runId", "item2-prev-anon", "message", "查询台账 [source_query:hr_user_ledger]"),
                Map.of("Authorization", "Bearer " + prevAnonTok, "Accept", "text/event-stream"));
        assertThat(prevAnon.status()).isEqualTo(200);
        assertThat(seenRequests).isEmpty();
        assertThat(prevAnon.body()).contains("LOGIN_REQUIRED").doesNotContain("OWNER_ONLY");
        assertThat(findEvent(parseSseEvents(prevAnon.body()), "step_done").path("ok").asBoolean()).isFalse();

        // C2) 预览通用模拟成员 member（preview_assistant_member 无真实工号）调 agw_user -> 拒绝 LOGIN_REQUIRED，AGW 0 请求
        String prevMemberTok = cloud.mint(appId, 300, "member");
        var prevMember = owner.send("POST", "/cloud/" + appId + "/assistant/chat",
                Map.of("runId", "item2-prev-member", "message", "查询台账 [source_query:hr_user_ledger]"),
                Map.of("Authorization", "Bearer " + prevMemberTok, "Accept", "text/event-stream"));
        assertThat(prevMember.status()).isEqualTo(200);
        assertThat(seenRequests).isEmpty();
        assertThat(prevMember.body()).contains("LOGIN_REQUIRED").doesNotContain("OWNER_ONLY");
        assertThat(findEvent(parseSseEvents(prevMember.body()), "step_done").path("ok").asBoolean()).isFalse();

        // C3) 预览指定真实员工 member:emp_a -> AGW 仅收到 metis-tok-emp_a，溯源显示 visitor & emp_a
        String prevEmpATok = cloud.mint(appId, 300, "member:emp_a");
        var prevEmpA = owner.send("POST", "/cloud/" + appId + "/assistant/chat",
                Map.of("runId", "item2-prev-emp-a", "message", "查询台账 [source_query:hr_user_ledger]"),
                Map.of("Authorization", "Bearer " + prevEmpATok, "Accept", "text/event-stream"));
        assertThat(prevEmpA.status()).isEqualTo(200);
        assertThat(seenRequests).hasSize(1);
        assertThat(seenRequests.get(0).metisKey()).isEqualTo("metis-tok-emp_a");
        assertThat(prevEmpA.body()).contains("emp_a").doesNotContain("OWNER_ONLY");
        seenRequests.clear();

        // C4) 预览作者 admin（preview_assistant_admin）-> 显式使用作者身份 ws_owner
        String prevAdminTok = cloud.mint(appId, 300, "admin");
        var prevAdmin = owner.send("POST", "/cloud/" + appId + "/assistant/chat",
                Map.of("runId", "item2-prev-admin", "message", "查询台账 [source_query:hr_user_ledger]"),
                Map.of("Authorization", "Bearer " + prevAdminTok, "Accept", "text/event-stream"));
        assertThat(prevAdmin.status()).isEqualTo(200);
        assertThat(seenRequests).hasSize(1);
        assertThat(seenRequests.get(0).metisKey()).isEqualTo("metis-tok-ws_owner");
        assertThat(prevAdmin.body()).contains("ws_owner");
    }
}
