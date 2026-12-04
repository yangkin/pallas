package com.tcl.csot.zhiye.service.connector;

import com.sun.net.httpserver.HttpServer;
import com.tcl.csot.zhiye.service.workspace.WorkspaceService;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 飞书多维表格分页透传测试：云端表播种函数依赖 page_token 翻页，
 * 服务端必须把 pageToken/page_token 拼进飞书 records 接口，否则函数会反复请求第一页直到超时。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/zhiye_test?currentSchema=ctx_feishu_bitable", "spring.flyway.schemas=ctx_feishu_bitable",
        "zhiye.connectors.allow-loopback-for-test=true"
})
@ActiveProfiles({"api", "site", "test"})
class FeishuBitablePaginationTest {

    @Autowired EnterpriseConnectorService connectors;
    @Autowired WorkspaceService workspaces;
    @Autowired JdbcClient jdbc;

    private HttpServer mockFeishu;
    private final List<String> recordQueries = new CopyOnWriteArrayList<>();
    private String wsId;
    private String connId;

    @BeforeEach
    void setUp() throws Exception {
        recordQueries.clear();
        mockFeishu = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockFeishu.createContext("/open-apis/auth/v3/tenant_access_token/internal", ex -> {
            byte[] resp = "{\"code\":0,\"tenant_access_token\":\"tok-test\",\"expire\":7200}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        mockFeishu.createContext("/open-apis/bitable/v1/apps/bascnTest/tables/tblTest/records", ex -> {
            String query = ex.getRequestURI().getRawQuery();
            recordQueries.add(query == null ? "" : query);
            String body;
            if (query != null && query.contains("page_token=pg2")) {
                body = """
                        {"code":0,"data":{"total":3,"has_more":false,"page_token":"","items":[
                          {"record_id":"rec3","fields":{"item":"C"}}]}}
                        """;
            } else {
                body = """
                        {"code":0,"data":{"total":3,"has_more":true,"page_token":"pg2","items":[
                          {"record_id":"rec1","fields":{"item":"A"}},
                          {"record_id":"rec2","fields":{"item":"B"}}]}}
                        """;
            }
            byte[] resp = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        mockFeishu.start();

        wsId = workspaces.create().id();
        Map<String, Object> conn = connectors.upsertForWorkspace(wsId, Json.read("""
                {
                  "name": "分页测试多维表格",
                  "kind": "feishu_bitable",
                  "config": {
                    "apiBase": "http://127.0.0.1:%d",
                    "bitableAppToken": "bascnTest",
                    "bitableTableId": "tblTest"
                  },
                  "secrets": {"appId": "cli_test", "appSecret": "secret_test"}
                }
                """.formatted(mockFeishu.getAddress().getPort())));
        connId = String.valueOf(conn.get("id"));
    }

    @AfterEach
    void tearDown() {
        if (mockFeishu != null) mockFeishu.stop(0);
        try { jdbc.sql("delete from connector_call_audit where connector_id = ?").param(connId).update(); } catch (Exception ignored) {}
        try { jdbc.sql("delete from enterprise_connector where id = ?").param(connId).update(); } catch (Exception ignored) {}
        try { jdbc.sql("delete from workspace where id = ?").param(wsId).update(); } catch (Exception ignored) {}
    }

    @Test
    void forwardsPageSizeAndPageToken() {
        Map<String, Object> first = connectors.bitableListForWorkspace(wsId, connId, null, Map.of("pageSize", 2));
        assertEquals(Boolean.TRUE, first.get("ok"));
        assertEquals(3, ((Number) first.get("total")).intValue());
        assertEquals(1, recordQueries.size());
        assertTrue(recordQueries.get(0).contains("page_size=2"), recordQueries.get(0));
        assertFalse(recordQueries.get(0).contains("page_token="), recordQueries.get(0));

        Map<String, Object> second = connectors.bitableListForWorkspace(wsId, connId, null,
                Map.of("page_size", 2, "page_token", "pg2"));
        assertEquals(Boolean.TRUE, second.get("ok"));
        assertEquals(2, recordQueries.size());
        assertTrue(recordQueries.get(1).contains("page_size=2"), recordQueries.get(1));
        assertTrue(recordQueries.get(1).contains("page_token=pg2"), recordQueries.get(1));
        assertTrue(Json.write(second.get("data")).contains("has_more"));
    }
}
