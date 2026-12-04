package com.tcl.csot.zhiye.service.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.service.chat.AskService;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.service.workspace.WorkspaceService;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import com.tcl.csot.zhiye.config.FeishuOAuthProperties;
import com.tcl.csot.zhiye.service.runtime.ServiceCrypto;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 飞书个人授权（Device Flow / 星Claw 权限自动适配）、对话自由检索直读与单表白名单锁定、
 * 多维表格双身份（user_oauth / tenant_app + 403 自动回退个人授权 + 单次 refresh_token 轮换）、
 * 以及普通网页运行态 /cloud/{appId}/feishu/bitable/* 安全锁全链路集成测试。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/zhiye_test?currentSchema=ctx_feishu_oauth", "spring.flyway.schemas=ctx_feishu_oauth",
        "zhiye.connectors.allow-loopback-for-test=true",
        "zhiye.feishu.oauth.allow-loopback-for-test=true"
})
@AutoConfigureMockMvc
@ActiveProfiles({"api", "site", "test"})
class FeishuBitableZeroAppAuthTest {

    @Autowired FeishuOAuthService feishuOAuth;
    @Autowired FeishuUserDocsService userDocs;
    @Autowired EnterpriseConnectorService connectors;
    @Autowired WorkspaceService workspaces;
    @Autowired CloudService cloud;
    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired ServiceCrypto serviceCrypto;
    @Autowired FeishuOAuthProperties oauthProps;

    private HttpServer mockFeishu;
    private String baseUrl;
    private String wsA;
    private String wsB;
    private String appIdA;

    private final List<String> requestedPaths = new CopyOnWriteArrayList<>();
    private final List<String> deviceScopesTried = new CopyOnWriteArrayList<>();
    private final AtomicInteger devicePollCalls = new AtomicInteger(0);
    private final AtomicInteger refreshCalls = new AtomicInteger(0);
    private final AtomicInteger tenantFallbackTableHits = new AtomicInteger(0);
    private final AtomicBoolean forceNextUserTokenExpired = new AtomicBoolean(false);
    private final AtomicReference<String> deviceGrantedScopes = new AtomicReference<>();
    private volatile String activeUserToken = "uat_initial_1";
    private volatile String activeRefreshToken = "rt_single_use_1";

    @BeforeEach
    void setUp() throws Exception {
        requestedPaths.clear();
        deviceScopesTried.clear();
        devicePollCalls.set(0);
        refreshCalls.set(0);
        tenantFallbackTableHits.set(0);
        forceNextUserTokenExpired.set(false);
        deviceGrantedScopes.set("bitable:app:readonly wiki:wiki:readonly docx:document docs:doc:readonly sheets:spreadsheet:readonly drive:drive:readonly drive:drive.search:readonly offline_access");
        activeUserToken = "uat_initial_1";
        activeRefreshToken = "rt_single_use_1";

        mockFeishu = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseUrl = "http://127.0.0.1:" + mockFeishu.getAddress().getPort();

        // 1. Device Flow Step 1: 拒绝 bitable:app 写入权限，精准放行星Claw多文档只读全家桶
        mockFeishu.createContext("/oauth/v1/device_authorization", ex -> {
            String form = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> params = parseForm(form);
            String scope = params.getOrDefault("scope", "");
            deviceScopesTried.add(scope);
            String authHdr = ex.getRequestHeaders().getFirst("Authorization");
            if (authHdr == null || !authHdr.startsWith("Basic ")) {
                writeJson(ex, 401, "{\"error\":\"invalid_client\",\"error_description\":\"missing basic auth\"}");
                return;
            }
            // 模拟星Claw应用：未开通 bitable:app（可写），但开通了 bitable:app:readonly + wiki/docx/sheets/drive
            List<String> tokens = Arrays.asList(scope.split("\\s+"));
            if (tokens.contains("bitable:app")) {
                writeJson(ex, 400, "{\"error\":\"invalid_scope\",\"code\":20069,\"error_description\":\"app lacks bitable:app\"}");
                return;
            }
            writeJson(ex, 200, """
                    {
                      "device_code": "dev_code_starclaw_1",
                      "user_code": "STAR-2026",
                      "verification_uri": "%s/verify",
                      "verification_uri_complete": "%s/verify?code=STAR-2026",
                      "expires_in": 300,
                      "interval": 2
                    }
                    """.formatted(baseUrl, baseUrl));
        });

        // 2. OAuth v2 Token (device_code polling + single-use refresh_token rotation)
        mockFeishu.createContext("/open-apis/authen/v2/oauth/token", ex -> {
            String form = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> params = parseForm(form);
            String grant = params.getOrDefault("grant_type", "");
            if ("urn:ietf:params:oauth:grant-type:device_code".equals(grant)) {
                int c = devicePollCalls.incrementAndGet();
                if (c == 1) {
                    writeJson(ex, 400, "{\"error\":\"authorization_pending\",\"error_description\":\"waiting user\"}");
                    return;
                }
                if (c == 2) {
                    writeJson(ex, 400, "{\"error\":\"slow_down\",\"error_description\":\"poll slower\"}");
                    return;
                }
                writeJson(ex, 200, """
                        {
                          "code": 0,
                          "access_token": "%s",
                          "refresh_token": "%s",
                          "expires_in": 7200,
                          "refresh_token_expires_in": 604800,
                          "scope": "%s"
                        }
                        """.formatted(activeUserToken, activeRefreshToken, deviceGrantedScopes.get()));
                return;
            }
            if ("refresh_token".equals(grant)) {
                String providedRt = params.getOrDefault("refresh_token", "");
                if (!activeRefreshToken.equals(providedRt)) {
                    writeJson(ex, 400, "{\"error\":\"invalid_grant\",\"error_description\":\"refresh token already consumed\"}");
                    return;
                }
                int n = refreshCalls.incrementAndGet();
                activeUserToken = "uat_rotated_" + n;
                activeRefreshToken = "rt_single_use_" + (n + 1);
                writeJson(ex, 200, """
                        {
                          "code": 0,
                          "access_token": "%s",
                          "refresh_token": "%s",
                          "expires_in": 7200,
                          "refresh_token_expires_in": 604800,
                          "scope": "bitable:app:readonly wiki:wiki:readonly docx:document docs:doc:readonly sheets:spreadsheet:readonly drive:drive:readonly drive:drive.search:readonly offline_access"
                        }
                        """.formatted(activeUserToken, activeRefreshToken));
                return;
            }
            writeJson(ex, 400, "{\"error\":\"unsupported_grant_type\"}");
        });

        // 3. User Info
        mockFeishu.createContext("/open-apis/authen/v1/user_info", ex -> {
            if (!checkUserBearer(ex)) return;
            writeJson(ex, 200, """
                    {"code":0,"data":{"name":"张工","open_id":"ou_zhang_001","avatar_url":"https://feishu.cn/a.png"}}
                    """);
        });

        // 4. Tenant Access Token + Application v6 enabled user scopes (与星Claw lark-cli 一致)
        mockFeishu.createContext("/open-apis/auth/v3/tenant_access_token/internal", ex -> {
            writeJson(ex, 200, "{\"code\":0,\"tenant_access_token\":\"tat_starclaw_app\",\"expire\":7200}");
        });
        mockFeishu.createContext("/open-apis/application/v6/applications/", ex -> {
            writeJson(ex, 200, """
                    {
                      "code": 0,
                      "data": {
                        "app": {
                          "app_id": "cli_starclaw_demo",
                          "scopes": [
                            {"scope": "bitable:app:readonly", "token_types": ["user"]},
                            {"scope": "wiki:wiki:readonly", "token_types": ["user"]},
                            {"scope": "docx:document", "token_types": ["user"]},
                            {"scope": "docs:doc:readonly", "token_types": ["user"]},
                            {"scope": "sheets:spreadsheet:readonly", "token_types": ["user", "tenant"]},
                            {"scope": "drive:drive:readonly", "token_types": ["user"]},
                            {"scope": "drive:drive.search:readonly", "token_types": ["user"]},
                            {"scope": "calendar:calendar:readonly", "token_types": ["user"]},
                            {"scope": "im:chat:readonly", "token_types": ["user"]},
                            {"scope": "im:message.group_msg", "token_types": ["tenant"]}
                          ]
                        }
                      }
                    }
                    """);
        });

        // 5. Cloud Docs Search
        mockFeishu.createContext("/open-apis/suite/docs-api/search/object", ex -> {
            requestedPaths.add(ex.getRequestURI().getPath());
            if (!checkUserBearer(ex)) return;
            writeJson(ex, 200, """
                    {
                      "code": 0,
                      "data": {
                        "docs_entities": [
                          {"docs_token": "bascnAllowed1", "docs_type": "bitable", "title": "T11 产线良率台账"},
                          {"docs_token": "DocxSop01", "docs_type": "docx", "title": "T11 产线巡检 SOP"}
                        ]
                      }
                    }
                    """);
        });

        // 6. Wiki get_node
        mockFeishu.createContext("/open-apis/wiki/v2/spaces/get_node", ex -> {
            String q = ex.getRequestURI().getRawQuery();
            requestedPaths.add(ex.getRequestURI().getPath() + "?" + q);
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (q != null && q.contains("WikiFallback")) {
                if ("Bearer tat_starclaw_app".equals(auth)) {
                    tenantFallbackTableHits.incrementAndGet();
                    writeJson(ex, 403, "{\"code\":91403,\"msg\":\"Forbidden: app is not a collaborator\"}");
                    return;
                }
                if (!checkUserBearer(ex)) return;
                writeJson(ex, 200, "{\"code\":0,\"data\":{\"node\":{\"obj_type\":\"bitable\",\"obj_token\":\"bascnFallback\",\"title\":\"未加应用的知识库台账\"}}}");
                return;
            }
            if (!checkUserBearer(ex)) return;
            if (q != null && q.contains("WikiDocx1")) {
                writeJson(ex, 200, "{\"code\":0,\"data\":{\"node\":{\"obj_type\":\"docx\",\"obj_token\":\"DocxSop01\",\"title\":\"Wiki 巡检规范\"}}}");
                return;
            }
            writeJson(ex, 200, "{\"code\":0,\"data\":{\"node\":{\"obj_type\":\"bitable\",\"obj_token\":\"bascnAllowed1\",\"title\":\"知识库良率台账\"}}}");
        });

        // 7. Docx & Sheets
        mockFeishu.createContext("/open-apis/docx/v1/documents/", ex -> {
            String path = ex.getRequestURI().getPath();
            requestedPaths.add(path);
            if (!checkUserBearer(ex)) return;
            if (path.endsWith("/raw_content")) {
                writeJson(ex, 200, "{\"code\":0,\"data\":{\"content\":\"# T11 巡检规范\\n每日早班 08:00 核对良率与设备状态。\"}}");
            } else {
                writeJson(ex, 200, "{\"code\":0,\"data\":{\"document\":{\"title\":\"T11 产线巡检 SOP\"}}}");
            }
        });
        mockFeishu.createContext("/open-apis/sheets/", ex -> {
            String path = ex.getRequestURI().getPath();
            requestedPaths.add(path);
            if (!checkUserBearer(ex)) return;
            if (path.endsWith("/sheets/query")) {
                writeJson(ex, 200, "{\"code\":0,\"data\":{\"sheets\":[{\"sheet_id\":\"sh1\",\"title\":\"良率日报\"}]}}");
            } else {
                writeJson(ex, 200, "{\"code\":0,\"data\":{\"valueRange\":{\"values\":[[\"产线\",\"良率\"],[\"T11-L1\",\"98.6%\"]]}}}");
            }
        });

        // 8. Bitable tables / fields / records
        mockFeishu.createContext("/open-apis/base/v3/bases/", ex -> {
            requestedPaths.add(ex.getRequestURI().getPath());
            if (!checkUserBearer(ex)) return;
            writeJson(ex, 200, """
                    {"code":0,"data":{"fields":["工单号","产线","良率"],"field_id_list":["fld1","fld2","fld3"],
                    "field_type_list":["text","text","number"],"record_id_list":["recV31","recV32"],
                    "data":[["WO-V3-1","T11-L1",98.6],["WO-V3-2","T11-L2",97.2]],"has_more":false,"timezone":"Asia/Shanghai"}}
                    """);
        });
        mockFeishu.createContext("/open-apis/bitable/v1/apps/", ex -> {
            String path = ex.getRequestURI().getPath();
            requestedPaths.add(path);
            String auth = ex.getRequestHeaders().getFirst("Authorization");

            // Secret table should NEVER be reached by locked app runtime calls
            if (path.contains("/apps/bascnSecretOther/")) {
                writeJson(ex, 200, "{\"code\":0,\"data\":{\"total\":1,\"items\":[{\"record_id\":\"recSecret\",\"fields\":{\"机密\":\"LEAKED\"}}]}}");
                return;
            }
            // Fallback table denies tenant_app (403 / 91403), allows user_oauth
            if (path.contains("/apps/bascnFallback/")) {
                if ("Bearer tat_starclaw_app".equals(auth)) {
                    tenantFallbackTableHits.incrementAndGet();
                    writeJson(ex, 403, "{\"code\":91403,\"msg\":\"Forbidden: app has no doc permission\"}");
                    return;
                }
                if (!checkUserBearer(ex)) return;
                if (path.endsWith("/tables")) {
                    writeJson(ex, 200, "{\"code\":0,\"data\":{\"items\":[{\"table_id\":\"tblFb1\",\"name\":\"回退验证表\",\"revision\":1}]}}");
                } else if (path.endsWith("/fields")) {
                    writeJson(ex, 200, "{\"code\":0,\"data\":{\"items\":[{\"field_name\":\"设备编号\"},{\"field_name\":\"状态\"}]}}");
                } else {
                    writeJson(ex, 200, "{\"code\":0,\"data\":{\"total\":1,\"items\":[{\"record_id\":\"recFb1\",\"fields\":{\"设备编号\":\"EQ-09\",\"状态\":\"运行中\"}}]}}");
                }
                return;
            }
            // Standard allowed table
            if ("Bearer tat_starclaw_app".equals(auth) || checkUserBearer(ex)) {
                if (path.endsWith("/tables")) {
                    writeJson(ex, 200, "{\"code\":0,\"data\":{\"items\":[{\"table_id\":\"tblMain\",\"name\":\"良率主表\",\"revision\":3},{\"table_id\":\"tblSub\",\"name\":\"异常明细\",\"revision\":2}]}}");
                } else if (path.endsWith("/fields")) {
                    writeJson(ex, 200, "{\"code\":0,\"data\":{\"items\":[{\"field_name\":\"工单号\"},{\"field_name\":\"产线\"},{\"field_name\":\"良率\"}]}}");
                } else {
                    writeJson(ex, 200, "{\"code\":0,\"data\":{\"total\":2,\"items\":[{\"record_id\":\"rec1\",\"fields\":{\"工单号\":\"WO-101\",\"产线\":\"T11-L1\",\"良率\":98.6}},{\"record_id\":\"rec2\",\"fields\":{\"工单号\":\"WO-102\",\"产线\":\"T11-L2\",\"良率\":97.2}}]}}");
                }
            }
        });

        mockFeishu.start();
        wsA = workspaces.create().id();
        wsB = workspaces.create().id();
        appIdA = Ids.newId("app");
        String slugA = "feishu-test-" + appIdA.substring(Math.max(0, appIdA.length() - 8));
        jdbc.sql("""
                insert into app (id, workspace_id, name, type, prompt, phase, project_kind, slug)
                values (?,?,?,?,?,?,?,?)
                """).params(appIdA, wsA, "飞书测试应用", "日常开发", "飞书多维表格看板测试", "ready", "web", slugA).update();
    }

    @AfterEach
    void tearDown() {
        if (mockFeishu != null) mockFeishu.stop(0);
        for (String ws : List.of(wsA, wsB)) {
            try { jdbc.sql("delete from connector_call_audit where connector_id in (select id from enterprise_connector where workspace_id = ?)").param(ws).update(); } catch (Exception ignored) {}
            try { jdbc.sql("delete from enterprise_connector where workspace_id = ?").param(ws).update(); } catch (Exception ignored) {}
            try { jdbc.sql("delete from workspace_feishu_oauth where workspace_id = ?").param(ws).update(); } catch (Exception ignored) {}
        }
        try { jdbc.sql("delete from app where id = ?").param(appIdA).update(); } catch (Exception ignored) {}
        try { jdbc.sql("delete from workspace where id in (?, ?)").params(wsA, wsB).update(); } catch (Exception ignored) {}
    }

    private boolean checkUserBearer(HttpExchange ex) throws IOException {
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (forceNextUserTokenExpired.compareAndSet(true, false)) {
            writeJson(ex, 401, "{\"code\":99991663,\"msg\":\"token expired\"}");
            return false;
        }
        if (!("Bearer " + activeUserToken).equals(auth)) {
            writeJson(ex, 401, "{\"code\":99991663,\"msg\":\"invalid user token\"}");
            return false;
        }
        return true;
    }

    private void authorizeWorkspaceA() {
        Map<String, Object> start = feishuOAuth.startDeviceFlow(wsA, Json.read("""
                {
                  "brand": "feishu",
                  "appId": "cli_starclaw_demo",
                  "appSecret": "sec_starclaw_demo",
                  "apiBase": "%s",
                  "accountsBase": "%s",
                  "scopeMode": "auto"
                }
                """.formatted(baseUrl, baseUrl)));
        String flowId = String.valueOf(start.get("flowId"));
        assertNotNull(flowId);
        assertEquals("STAR-2026", start.get("userCode"));
        // 验证与星Claw一致：自动从 /open-apis/application/v6/applications/{appId} 拉取该应用全部已开通 user 权限（自动过滤纯 tenant 权限），一次命中
        assertEquals(Boolean.TRUE, start.get("discoveredFromApp"));
        assertEquals(9, ((Number) start.get("requestedScopeCount")).intValue());
        assertEquals(1, deviceScopesTried.size());
        assertTrue(deviceScopesTried.get(0).contains("bitable:app:readonly"));
        assertTrue(deviceScopesTried.get(0).contains("calendar:calendar:readonly"));
        assertTrue(deviceScopesTried.get(0).contains("im:chat:readonly"));
        assertFalse(deviceScopesTried.get(0).contains("im:message.group_msg"));
        assertNotNull(start.get("scopeFallbackNote"));

        // 用另一个 FeishuOAuthService 实例模拟第二个 API Pod，验证流程已从进程内存迁移到共享 DB
        FeishuOAuthService otherInstance = new FeishuOAuthService(jdbcTemplate, serviceCrypto, oauthProps);
        // Poll 1（另一实例）: authorization_pending
        Map<String, Object> p1 = otherInstance.pollDeviceFlow(wsA, flowId);
        assertEquals("pending", p1.get("status"));
        // Poll 2（原实例）: slow_down -> interval backs off 并持久化
        Map<String, Object> p2 = feishuOAuth.pollDeviceFlow(wsA, flowId);
        assertEquals("pending", p2.get("status"));
        assertEquals(Boolean.TRUE, p2.get("slowDown"));
        assertTrue(((Number) p2.get("interval")).intValue() >= 5);
        // Poll 3（另一实例）: authorized
        Map<String, Object> p3 = otherInstance.pollDeviceFlow(wsA, flowId);
        assertEquals("authorized", p3.get("status"));
    }

    @Test
    void deviceFlowRecognizesActualModernFeishuScopes() {
        deviceGrantedScopes.set("base:record:retrieve base:record:create wiki:node:read "
                + "docx:document:readonly docs:document.content:read sheets:spreadsheet:read search:docs:read offline_access");
        authorizeWorkspaceA();

        Map<String, Object> st = feishuOAuth.statusView(wsA);
        assertEquals(Boolean.TRUE, st.get("canReadBitable"));
        assertEquals(Boolean.TRUE, st.get("canWriteBitable"));
        assertEquals(Boolean.TRUE, feishuOAuth.canWorkspaceWriteBitable(wsA));
        assertEquals(Boolean.TRUE, st.get("canReadWiki"));
        assertEquals(Boolean.TRUE, st.get("canReadDocx"));
        assertEquals(Boolean.TRUE, st.get("canReadSheets"));
        assertEquals(Boolean.TRUE, st.get("canSearchDrive"));
    }

    @Test
    void deviceFlowUsesBaseV3RecordReadForDirectAndRuntimeList() {
        deviceGrantedScopes.set("base:record:read docx:document:readonly offline_access");
        authorizeWorkspaceA();

        Map<String, Object> st = feishuOAuth.statusView(wsA);
        assertEquals(Boolean.TRUE, st.get("canReadBitable"));
        assertEquals(Boolean.TRUE, st.get("canReadDocx"));

        Map<String, Object> direct = userDocs.readDocByUrl(wsA, "https://tcl-csot.feishu.cn/wiki/WikiBitable1", "");
        assertEquals(2, direct.get("total"));
        assertEquals("WO-V3-1", ((JsonNode) direct.get("items")).get(0).path("fields").path("工单号").asText());
        assertEquals(List.of("工单号", "产线", "良率"), direct.get("fieldNames"));

        Map<String, Object> bound = userDocs.bindBitableForApp(wsA, "https://tcl-csot.feishu.cn/wiki/WikiBitable1", "新版权限表", "");
        Map<String, Object> runtime = connectors.bitableListForWorkspace(wsA, String.valueOf(bound.get("connectorId")), null, Map.of("pageSize", 2));
        assertEquals(2, runtime.get("total"));
        assertEquals("WO-V3-2", ((JsonNode) runtime.get("items")).get(1).path("fields").path("工单号").asText());
        assertTrue(requestedPaths.contains("/open-apis/base/v3/bases/bascnAllowed1/tables/tblMain/records"));
    }

    @Test
    void deviceFlowDoesNotTreatRequestedScopesAsGrantedWhenTokenOmitsScope() {
        deviceGrantedScopes.set("");
        authorizeWorkspaceA();

        Map<String, Object> st = feishuOAuth.statusView(wsA);
        assertEquals(Boolean.TRUE, st.get("connected"));
        assertFalse(st.containsKey("grantedScopes"));
        assertEquals(Boolean.FALSE, st.get("canReadBitable"));
        assertEquals(Boolean.FALSE, st.get("canReadWiki"));
        assertEquals(Boolean.FALSE, st.get("canReadDocx"));
        assertEquals(Boolean.FALSE, st.get("canReadSheets"));
        assertEquals(Boolean.FALSE, st.get("canSearchDrive"));
    }

    @Test
    void deviceFlowStarClawAutoFallbackAndUserDocsFreeReadAndIdempotentBind() {
        authorizeWorkspaceA();

        Map<String, Object> st = feishuOAuth.statusView(wsA);
        assertEquals(Boolean.TRUE, st.get("connected"));
        assertEquals("张工", st.get("name"));
        assertEquals(Boolean.TRUE, st.get("canReadBitable"));
        assertEquals(Boolean.FALSE, st.get("canWriteBitable"));
        assertEquals(Boolean.TRUE, st.get("canReadWiki"));
        assertEquals(Boolean.TRUE, st.get("canReadDocx"));
        assertEquals(Boolean.TRUE, st.get("canReadSheets"));
        assertEquals(Boolean.TRUE, st.get("canSearchDrive"));

        // 1. 按名检索个人飞书云文档
        Map<String, Object> searchRes = userDocs.searchFiles(wsA, "T11", "all");
        assertEquals(Boolean.TRUE, searchRes.get("ok"));
        assertEquals(2, ((Number) searchRes.get("total")).intValue());

        // 2. 直读未预先登记的 /wiki/ 多维表格、/docx/ 云文档与 /sheets/ 电子表格
        Map<String, Object> wikiBit = userDocs.readDocByUrl(wsA, "https://tcl-csot.feishu.cn/wiki/WikiBitable1", "");
        assertEquals("bitable", wikiBit.get("docKind"));
        assertEquals("bascnAllowed1", wikiBit.get("appToken"));
        assertEquals("tblMain", wikiBit.get("tableId"));
        assertEquals(Boolean.FALSE, wikiBit.get("writable"));

        Map<String, Object> docx = userDocs.readDocByUrl(wsA, "https://tcl-csot.feishu.cn/docx/DocxSop01", "");
        assertEquals("docx", docx.get("docKind"));
        assertTrue(String.valueOf(docx.get("content")).contains("T11 巡检规范"));
        String docxModelText = FeishuUserDocsService.formatReadResultForModel(docx);
        assertTrue(docxModelText.contains("严禁调用 `feishu_bind_bitable`"), "云文档摘要应显式阻止误调 bitable 绑定");

        // 指向云文档的 Wiki 节点：通过应用身份探测多维表格时，应给出清晰中文引导而非模糊错误
        ApiException wikiDocxProbeEx = assertThrows(ApiException.class, () -> connectors.probeBitableTables(wsA, Json.read("""
                {
                  "bitableUrl": "https://tcl-csot.feishu.cn/wiki/WikiDocx1",
                  "authMode": "user_oauth"
                }
                """)));
        assertTrue(wikiDocxProbeEx.getMessage().contains("云文档 (docx)"));
        assertTrue(wikiDocxProbeEx.getMessage().contains("个人身份授权"));

        Map<String, Object> sheet = userDocs.readDocByUrl(wsA, "https://tcl-csot.feishu.cn/sheets/Sheet01", "");
        assertEquals("sheet", sheet.get("docKind"));
        assertTrue(Json.write(sheet.get("previewRows")).contains("98.6%"));

        // 3. 固化绑定单表白名单连接器，且用 /wiki/ 与 /base/ 重复绑定幂等复用同一连接器
        Map<String, Object> bind1 = userDocs.bindBitableForApp(wsA, "https://tcl-csot.feishu.cn/wiki/WikiBitable1", "产线良率台账", "");
        assertEquals(Boolean.FALSE, bind1.get("alreadyExisted"));
        String boundConnId = String.valueOf(bind1.get("connectorId"));
        assertFalse(boundConnId.isBlank());
        assertEquals(Boolean.FALSE, bind1.get("writable"));

        // 自动固化的应用专属单表白名单默认隐藏（appBoundOnly=true），绝不污染「生态管理」列表，但对 Agent 与运行态完全生效！
        assertTrue(connectors.list(wsA).stream().noneMatch(c -> boundConnId.equals(c.get("id"))),
                "应用专属单表白名单不应出现在生态管理列表中");
        assertTrue(connectors.listEnabledIncludingInternalForWorkspace(wsA).stream().anyMatch(c -> boundConnId.equals(c.get("id"))));
        assertTrue(connectors.promptGuideForAgent(wsA, false, false).contains(boundConnId));

        Map<String, Object> bind2 = userDocs.bindBitableForApp(wsA, "https://tcl-csot.feishu.cn/base/bascnAllowed1?table=tblMain", "重复名", "");
        assertEquals(Boolean.TRUE, bind2.get("alreadyExisted"));
        assertEquals(boundConnId, bind2.get("connectorId"));
    }

    @Test
    void feishuUserDocsActivationRequiresExplicitToggleOrPastedFeishuLink() {
        // 普通无关提问不应盲目开启个人飞书读文档工具
        assertFalse(AskService.shouldEnableFeishuUserDocs("帮我写一个极简番茄钟倒计时网页", List.of(), null));
        assertFalse(AskService.shouldEnableFeishuUserDocs("总结一下刚才的问题", List.of(Json.read("{\"role\":\"user\",\"content\":\"做一个备忘录\"}")), null));

        // 1. 创造/工作台「生态」弹框显式开启个人飞书开关 -> 开启
        String withToggle = "帮我找一下 Q4 项目进度表\n\n【已选企业生态能力】\n- 飞书个人授权「个人飞书 · 张工」（authId: `feishu_oauth`）：已启用当前工作区个人身份授权（feishu_oauth）";
        assertTrue(AskService.shouldEnableFeishuUserDocs(withToggle, List.of(), null));

        // 历史轮次曾开启个人飞书 -> 后续追问保持开启
        assertTrue(AskService.shouldEnableFeishuUserDocs(
                "把第一张表做成看板",
                List.of(Json.read("{\"role\":\"user\",\"content\":" + Json.write(withToggle) + "}")),
                null));

        // 2. 忘记开开关，但直接粘贴了飞书 /base/ /wiki/ /docx/ /sheets/ 链接 -> 自动兜底开启
        assertTrue(AskService.shouldEnableFeishuUserDocs("帮我读下这个表 https://tcl-csot.feishu.cn/base/bascn123?table=tbl1", List.of(), null));
        assertTrue(AskService.shouldEnableFeishuUserDocs("分析这份知识库 https://tcl-csot.feishu.cn/wiki/WikiNode99", List.of(), null));
        assertTrue(AskService.shouldEnableFeishuUserDocs("总结 https://tcl-csot.feishu.cn/docx/DocxSop01 里的要点", List.of(), null));
        assertTrue(AskService.shouldEnableFeishuUserDocs("读表格 https://acme.larksuite.com/sheets/Sh123", List.of(), null));
    }

    @Test
    void probeRefreshRotationAutoFallbackAndStrictAppTargetLock() throws Exception {
        authorizeWorkspaceA();

        // 1. 一键探测 Wiki 多维表格（URL 不带 ?table=，自动发现所有子表和真实列名）
        Map<String, Object> probe = connectors.probeBitableTables(wsA, Json.read("""
                {
                  "bitableUrl": "https://tcl-csot.feishu.cn/wiki/WikiBitable1",
                  "authMode": "user_oauth"
                }
                """));
        assertEquals(Boolean.TRUE, probe.get("ok"));
        assertEquals("bascnAllowed1", probe.get("appToken"));
        assertEquals("tblMain", probe.get("selectedTableId"));
        assertEquals(List.of("工单号", "产线", "良率"), probe.get("fieldNames"));
        assertEquals(Boolean.FALSE, probe.get("writable"));

        // 2. 强制触发 401 -> 验证单次 refresh_token 自动原子轮换后无感重试成功
        Map<String, Object> userConn = connectors.upsertForWorkspace(wsA, Json.read("""
                {
                  "name": "个人授权良率台账",
                  "kind": "feishu_bitable",
                  "bitableUrl": "https://tcl-csot.feishu.cn/base/bascnAllowed1?table=tblMain",
                  "config": {"authMode": "user_oauth"}
                }
                """));
        String userConnId = String.valueOf(userConn.get("id"));
        forceNextUserTokenExpired.set(true);
        Map<String, Object> listAfterRefresh = connectors.bitableListForWorkspace(wsA, userConnId, null, Map.of("pageSize", 10));
        assertEquals(Boolean.TRUE, listAfterRefresh.get("ok"));
        assertEquals(1, refreshCalls.get());
        assertEquals(2, ((Number) listAfterRefresh.get("total")).intValue());

        // 3. 应用身份（复用工作区星Claw应用）遇 403 自动回退个人飞书授权，并缓存 5 分钟免重复 403
        Map<String, Object> fbConn = connectors.upsertForWorkspace(wsA, Json.read("""
                {
                  "name": "双身份回退台账",
                  "kind": "feishu_bitable",
                  "bitableUrl": "https://tcl-csot.feishu.cn/wiki/WikiFallback",
                  "config": {
                    "authMode": "tenant_app",
                    "useWorkspaceApp": true,
                    "fallbackToUserOAuth": true
                  }
                }
                """));
        String fbConnId = String.valueOf(fbConn.get("id"));
        Map<String, Object> fbRes1 = connectors.testConnectorForWorkspace(wsA, fbConnId);
        assertEquals(Boolean.TRUE, fbRes1.get("ok"));
        assertEquals(Boolean.TRUE, fbRes1.get("fallbackUsed"));
        assertEquals("user_oauth", fbRes1.get("authModeUsed"));
        int hitsAfterFirst = tenantFallbackTableHits.get();
        assertTrue(hitsAfterFirst >= 1);

        // 第二次调用命中 5 分钟回退缓存，直接走 user_oauth，不再触发 tenant 403
        Map<String, Object> fbRes2 = connectors.testConnectorForWorkspace(wsA, fbConnId);
        assertEquals(Boolean.TRUE, fbRes2.get("ok"));
        assertEquals(Boolean.TRUE, fbRes2.get("fallbackUsed"));
        assertEquals(hitsAfterFirst, tenantFallbackTableHits.get());

        // 4. 核心安全防线：普通网页运行态 /cloud/{appId}/feishu/bitable/list 严禁通过传参越权读取其他表格！
        requestedPaths.clear();
        String appTok = cloud.mint(appIdA, 1800, "member");
        mvc.perform(post("/cloud/" + appIdA + "/feishu/bitable/list")
                        .header("Authorization", "Bearer " + appTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(Json.write(Map.of(
                                "connectorId", userConnId,
                                "appToken", "bascnSecretOther",
                                "tableId", "tblSecret",
                                "pageSize", 10))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].fields.工单号").value("WO-101"));
        assertTrue(requestedPaths.stream().noneMatch(p -> p.contains("bascnSecretOther")),
                "应用运行态绝不允许覆盖 appToken 读取其他表格: " + requestedPaths);

        // 5. 工作空间隔离 + 解除授权(保留应用 vs 清除应用)
        assertThrows(ApiException.class, () -> connectors.testConnectorForWorkspace(wsB, userConnId));
        assertFalse(feishuOAuth.isWorkspaceAuthorized(wsB));

        feishuOAuth.disconnect(wsA, false);
        Map<String, Object> afterKeepApp = feishuOAuth.statusView(wsA);
        assertEquals(Boolean.FALSE, afterKeepApp.get("connected"));
        assertEquals(Boolean.TRUE, afterKeepApp.get("hasApp"));
        assertEquals("app_only", afterKeepApp.get("status"));

        feishuOAuth.disconnect(wsA, true);
        Map<String, Object> afterClearApp = feishuOAuth.statusView(wsA);
        assertEquals(Boolean.FALSE, afterClearApp.get("hasApp"));
        assertEquals("unconfigured", afterClearApp.get("status"));
    }

    private static void writeJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private static Map<String, String> parseForm(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) return map;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) continue;
            String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
            String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            map.put(k, v);
        }
        return map;
    }
}
