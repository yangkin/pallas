package com.tcl.csot.zhiye.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.service.connector.EnterpriseConnectorService;
import com.tcl.csot.zhiye.service.source.DataSourceService;
import com.tcl.csot.zhiye.util.Json;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 单体全栈应用受控连接器与数据源代理网关（同时在 api 与 site Profile 生效）：
 * - 无论应用由 api 实例（:8080）部署还是由 site 网关（:8083）按需冷启动拉起，
 *   均通过 HMAC 签名的 ZHIYE_CONNECTOR_TOKEN 访问 ${ZHIYE_CONNECTOR_API}/...，
 *   实现零明文密钥直连公域飞书多维表格、飞书机器人卡片与企业数据源。
 */
@RestController
public class InternalAppConnectorController {
    private final EnterpriseConnectorService connectors;
    private final DataSourceService sources;

    public InternalAppConnectorController(EnterpriseConnectorService connectors, DataSourceService sources) {
        this.connectors = connectors;
        this.sources = sources;
    }

    @GetMapping("/internal/app-connectors/list")
    public Map<String, Object> internalList(@RequestHeader(value = "Authorization", required = false) String auth) {
        String appId = connectors.verifyAppConnectorToken(auth);
        String ws = connectors.workspaceOfApp(appId);
        return Map.of("ok", true, "connectors", connectors.list(ws));
    }

    @PostMapping("/internal/app-connectors/feishu/send-card")
    public Map<String, Object> internalSendCard(@RequestHeader(value = "Authorization", required = false) String auth,
                                                @RequestBody(required = false) JsonNode b) {
        String appId = connectors.verifyAppConnectorToken(auth);
        return connectors.sendFeishuCardFromPayload(appId, b);
    }

    @PostMapping("/internal/app-connectors/bitable/{op}")
    @SuppressWarnings("unchecked")
    public Map<String, Object> internalBitable(@RequestHeader(value = "Authorization", required = false) String auth,
                                               @PathVariable String op,
                                               @RequestBody(required = false) JsonNode b) {
        String appId = connectors.verifyAppConnectorToken(auth);
        String connId = b == null ? "" : b.path("connectorId").asText("");
        Map<String, Object> opts = new java.util.LinkedHashMap<>();
        if (b != null && b.has("appToken")) opts.put("appToken", b.path("appToken").asText(""));
        if (b != null && b.has("tableId")) opts.put("tableId", b.path("tableId").asText(""));
        if (b != null && b.has("pageSize")) opts.put("pageSize", b.path("pageSize").asInt(20));
        else if (b != null && b.has("page_size")) opts.put("pageSize", b.path("page_size").asInt(20));
        if (b != null && b.has("pageToken")) opts.put("pageToken", b.path("pageToken").asText(""));
        else if (b != null && b.has("page_token")) opts.put("pageToken", b.path("page_token").asText(""));
        return switch (op) {
            case "list" -> connectors.bitableList(connId, appId, opts);
            case "create" -> connectors.bitableCreate(connId, appId,
                    b != null && b.has("fields") ? Json.convert(b.get("fields"), Map.class) : Map.of(), opts);
            case "update" -> connectors.bitableUpdate(connId, appId, b == null ? "" : b.path("recordId").asText(""),
                    b != null && b.has("fields") ? Json.convert(b.get("fields"), Map.class) : Map.of(), opts);
            default -> throw com.tcl.csot.zhiye.exception.ApiException.notFound("多维表格操作");
        };
    }

    @PostMapping("/internal/app-connectors/org/employees")
    public Map<String, Object> internalOrgEmployees(@RequestHeader(value = "Authorization", required = false) String auth,
                                                    @RequestBody(required = false) JsonNode b) {
        connectors.verifyAppConnectorToken(auth);
        return Map.of("ok", true, "employees", connectors.searchOrgEmployees(b == null ? "" : b.path("q").asText("")));
    }

    @PostMapping("/internal/app-connectors/source/query")
    public Map<String, Object> internalSourceQuery(@RequestHeader(value = "Authorization", required = false) String auth,
                                                   @RequestHeader(value = "X-Zhiye-User-Login", required = false) String userLoginHeader,
                                                   @RequestBody(required = false) JsonNode b) {
        String appId = connectors.verifyAppConnectorToken(auth);
        String key = b == null ? "" : b.path("key").asText(b.path("name").asText("")).trim();
        JsonNode params = b == null ? null : b.get("params");
        String callerLogin = (userLoginHeader != null && !userLoginHeader.isBlank())
                ? userLoginHeader.trim()
                : (b == null ? "" : b.path("userLogin").asText(b.path("loginName").asText("")).trim());
        return sources.query(appId, key, params, "service", callerLogin.isEmpty() ? null : callerLogin);
    }
}
