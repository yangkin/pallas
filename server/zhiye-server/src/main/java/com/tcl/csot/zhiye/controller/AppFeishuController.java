package com.tcl.csot.zhiye.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.service.connector.EnterpriseConnectorService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 网页应用前端免后端直连飞书接口（同时在 api 与 site Profile 生效）：
 * - 预览态：POST /cloud/{appId}/feishu/send-card 与 /cloud/{appId}/feishu/bitable/{list|create|update}
 * - 发布站点：POST /__zhiye/feishu/send-card 与 /__zhiye/feishu/bitable/{list|create|update}
 * - 严格按 appId 所属工作空间隔离企业连接器、执行限流并落库审计；
 * - Bitable 仅允许访问已绑定连接器自身锁定的表格（严禁传入外部 appToken/tableId 越权读取），所有密钥与 Token 永不进入前端或源码。
 */
@RestController
@RequestMapping({"/cloud/{appId}/feishu", "/__zhiye/feishu"})
public class AppFeishuController {
    private final EnterpriseConnectorService connectors;
    private final CloudService cloud;

    public AppFeishuController(EnterpriseConnectorService connectors, CloudService cloud) {
        this.connectors = connectors;
        this.cloud = cloud;
    }

    private String resolveAppId(String appId, HttpServletRequest req) {
        if (appId == null) {
            if (!(req.getAttribute(CloudDataController.ATTR_APP) instanceof String siteApp) || siteApp.isBlank()) {
                throw ApiException.notFound("应用");
            }
            return siteApp;
        }
        String header = req.getHeader("Authorization");
        String token = header != null && header.startsWith("Bearer ") ? header.substring(7) : header;
        if (!cloud.verifyToken(token).equals(appId)) {
            throw ApiException.notFound("应用");
        }
        return appId;
    }

    @PostMapping("/send-card")
    public Map<String, Object> sendCard(@PathVariable(required = false) String appId,
                                        @RequestBody(required = false) JsonNode body,
                                        HttpServletRequest req) {
        String resolvedAppId = resolveAppId(appId, req);
        Map<String, Object> raw = connectors.sendFeishuCardFromPayload(resolvedAppId, body);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", Boolean.TRUE.equals(raw.get("ok")));
        out.put("mode", raw.getOrDefault("mode", "live"));
        out.put("connectorId", raw.getOrDefault("connectorId", ""));
        out.put("connectorName", raw.getOrDefault("connectorName", ""));
        if (raw.containsKey("messageId")) out.put("messageId", raw.get("messageId"));
        return out;
    }

    @PostMapping("/bitable/{action}")
    @SuppressWarnings("unchecked")
    public Map<String, Object> bitable(@PathVariable(required = false) String appId,
                                       @PathVariable String action,
                                       @RequestBody(required = false) JsonNode body,
                                       HttpServletRequest req) {
        String resolvedAppId = resolveAppId(appId, req);
        String connId = body == null ? "" : body.path("connectorId").asText(body.path("connector_id").asText("")).trim();
        Map<String, Object> safeOpts = new LinkedHashMap<>();
        if (body != null) {
            if (body.has("pageSize") && !body.get("pageSize").isNull()) safeOpts.put("pageSize", body.get("pageSize").asInt(20));
            else if (body.has("page_size") && !body.get("page_size").isNull()) safeOpts.put("pageSize", body.get("page_size").asInt(20));
            String pageToken = body.path("pageToken").asText(body.path("page_token").asText("")).trim();
            if (!pageToken.isEmpty()) safeOpts.put("pageToken", pageToken);
        }
        return switch (action == null ? "" : action.trim().toLowerCase()) {
            case "list" -> connectors.bitableList(connId, resolvedAppId, safeOpts);
            case "create" -> {
                Map<String, Object> fields = body != null && body.has("fields") && body.get("fields").isObject()
                        ? com.tcl.csot.zhiye.util.Json.convert(body.get("fields"), Map.class) : Map.of();
                yield connectors.bitableCreate(connId, resolvedAppId, fields, Map.of());
            }
            case "update" -> {
                String recordId = body == null ? "" : body.path("recordId").asText(body.path("record_id").asText("")).trim();
                Map<String, Object> fields = body != null && body.has("fields") && body.get("fields").isObject()
                        ? com.tcl.csot.zhiye.util.Json.convert(body.get("fields"), Map.class) : Map.of();
                yield connectors.bitableUpdate(connId, resolvedAppId, recordId, fields, Map.of());
            }
            default -> throw ApiException.validation("不支持的多维表格操作：" + action);
        };
    }
}
