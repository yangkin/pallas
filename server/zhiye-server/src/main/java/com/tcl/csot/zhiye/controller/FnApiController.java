package com.tcl.csot.zhiye.controller;

import com.tcl.csot.zhiye.service.cloud.AppAiService;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.service.cloud.FunctionService;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.service.source.DataSourceService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * 云函数里的 ctx.* 回调到这里（只接受本机、带本次调用的临时令牌）：
 * ctx.db 不受权限预设限制（身份带 via=fn:名称），字段规则与状态流转照样执行；ctx.source / ctx.ai 复用平台能力。
 */
@RestController
@RequestMapping("/fnapi")
public class FnApiController {
    private final FunctionService fns;
    private final CloudService cloud;
    private final DataSourceService sources;
    private final AppAiService ai;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.connector.EnterpriseConnectorService connectors;

    public FnApiController(FunctionService fns, CloudService cloud, DataSourceService sources, AppAiService ai) {
        this.fns = fns;
        this.cloud = cloud;
        this.sources = sources;
        this.ai = ai;
    }

    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    public ResponseEntity<Map<String, Object>> badData(org.springframework.dao.DataAccessException e) {
        ApiException bad = CloudService.badValue(e);
        if (bad == null) throw e;
        return ResponseEntity.status(bad.status()).body(Map.of("code", bad.code(), "message", bad.getMessage()));
    }

    private FunctionService.FnToken token(HttpServletRequest req) {
        String addr = req.getRemoteAddr();
        if (!("127.0.0.1".equals(addr) || "0:0:0:0:0:0:0:1".equals(addr) || "::1".equals(addr)))
            throw new ApiException(HttpStatus.FORBIDDEN, "FN_ONLY", "只供云函数调用");
        String h = req.getHeader("Authorization");
        var tok = fns.verify(h != null && h.startsWith("Bearer ") ? h.substring(7) : h);
        req.setAttribute(CloudDataController.ATTR_APP, tok.appId());
        return tok;
    }

    private static String table(JsonNode b) { return b.path("table").asText(null); }

    @PostMapping("/db/{op}")
    public Object db(@PathVariable String op, @RequestBody JsonNode b, HttpServletRequest req) {
        var t = token(req);
        CloudService.Cloud c = t.published() ? cloud.forPublishedSite(t.appId()) : cloud.forSite(t.appId());
        return executeDb(op, b, c, t.who());
    }

    /** 以调用者真实身份（不带 viaFunction 提权）访问云数据库：严格执行菜单与行级数据隔离 */
    @PostMapping("/userdb/{op}")
    public Object userDb(@PathVariable String op, @RequestBody JsonNode b, HttpServletRequest req) {
        var t = token(req);
        CloudService.Cloud c = t.published() ? cloud.forPublishedSite(t.appId()) : cloud.forSite(t.appId());
        return executeDb(op, b, c, t.callerWho());
    }

    private Object executeDb(String op, JsonNode b, CloudService.Cloud c, com.tcl.csot.zhiye.service.cloud.CloudPolicy.Who who) {
        return switch (op) {
            case "list" -> {
                Map<String, String> q = new LinkedHashMap<>();
                b.path("query").fields().forEachRemaining(e -> q.put(e.getKey(), e.getValue().isTextual() ? e.getValue().asText() : e.getValue().toString()));
                yield cloud.list(c, table(b), q, who);
            }
            case "get" -> Collections.singletonMap("row", cloud.get(c, table(b), b.path("id").asLong(), who).orElse(null));
            case "insert" -> cloud.insert(c, table(b), b.get("row"), who);
            case "insertMany" -> Map.of("inserted", cloud.insertMany(c, table(b), b.get("rows"), who));
            case "update" -> cloud.update(c, table(b), b.path("id").asLong(), b.get("row"), who);
            case "remove" -> { cloud.delete(c, table(b), b.path("id").asLong(), who); yield Map.of(); }
            case "increment" -> cloud.increment(c, table(b), b.path("id").asLong(), b, who);
            case "aggregate" -> Map.of("rows", cloud.aggregate(c, table(b), b.get("spec"), who));
            case "transaction" -> Collections.singletonMap("results", cloud.transaction(c, b.get("ops"), who));
            default -> throw ApiException.notFound("接口");
        };
    }

    @PostMapping("/storage/put")
    public Map<String, Object> put(@RequestBody JsonNode b, HttpServletRequest req) throws Exception {
        var t = token(req);
        byte[] data = Base64.getDecoder().decode(b.path("dataB64").asText(""));
        return cloud.putFile(cloud.forSite(t.appId()), b.path("path").asText(null), data);
    }

    @PostMapping("/storage/get")
    public Map<String, Object> get(@RequestBody JsonNode b, HttpServletRequest req) throws Exception {
        var t = token(req);
        var bytes = cloud.readFile(cloud.forSite(t.appId()), b.path("path").asText(null));
        return Collections.singletonMap("dataB64", bytes.map(x -> Base64.getEncoder().encodeToString(x)).orElse(null));
    }

    @PostMapping("/source")
    public Map<String, Object> source(@RequestBody JsonNode b, HttpServletRequest req) {
        var t = token(req);
        var who = t.who();
        boolean isTrigger = who != null && who.userId() != null && who.userId().startsWith("trigger:");
        String callerLogin = (isTrigger || who == null || who.anonymous()) ? null : who.loginName();
        return sources.query(t.appId(), b.path("name").asText(""), b.get("params"), isTrigger ? "fn_trigger" : "fn", callerLogin);
    }

    @PostMapping("/ai")
    public Map<String, Object> ai(@RequestBody JsonNode b, HttpServletRequest req) {
        var t = token(req);
        return ai.chat(t.appId(), t.who(), b, "fn_ai");
    }

    @PostMapping("/feishu/send-card")
    public Map<String, Object> feishuSendCard(@RequestBody JsonNode b, HttpServletRequest req) {
        var t = token(req);
        if (connectors == null) throw ApiException.notFound("企业连接器服务");
        List<Map<String, String>> fields = new ArrayList<>();
        if (b.has("fields") && b.get("fields").isArray()) {
            b.get("fields").forEach(n -> fields.add(Map.of("label", n.path("label").asText(""), "value", n.path("value").asText(""))));
        }
        List<Map<String, Object>> buttons = new ArrayList<>();
        if (b.has("buttons") && b.get("buttons").isArray()) {
            b.get("buttons").forEach(n -> buttons.add(com.tcl.csot.zhiye.util.Json.convert(n, Map.class)));
        }
        return connectors.sendFeishuCard(
                b.path("connectorId").asText(""), t.appId(),
                b.path("title").asText("Pallas 云函数通知"), b.path("content").asText(""),
                b.path("templateColor").asText("blue"), fields, buttons);
    }

    @PostMapping("/bitable/{op}")
    @SuppressWarnings("unchecked")
    public Map<String, Object> bitable(@PathVariable String op, @RequestBody JsonNode b, HttpServletRequest req) {
        var t = token(req);
        if (connectors == null) throw ApiException.notFound("企业连接器服务");
        String connId = b.path("connectorId").asText("");
        Map<String, Object> opts = new LinkedHashMap<>();
        if (b.has("appToken")) opts.put("appToken", b.path("appToken").asText(""));
        if (b.has("tableId")) opts.put("tableId", b.path("tableId").asText(""));
        if (b.has("pageSize")) opts.put("pageSize", b.path("pageSize").asInt(20));
        else if (b.has("page_size")) opts.put("pageSize", b.path("page_size").asInt(20));
        if (b.has("pageToken")) opts.put("pageToken", b.path("pageToken").asText(""));
        else if (b.has("page_token")) opts.put("pageToken", b.path("page_token").asText(""));
        return switch (op) {
            case "list" -> connectors.bitableList(connId, t.appId(), opts);
            case "create" -> connectors.bitableCreate(connId, t.appId(),
                    b.has("fields") ? com.tcl.csot.zhiye.util.Json.convert(b.get("fields"), Map.class) : Map.of(), opts);
            case "update" -> connectors.bitableUpdate(connId, t.appId(), b.path("recordId").asText(""),
                    b.has("fields") ? com.tcl.csot.zhiye.util.Json.convert(b.get("fields"), Map.class) : Map.of(), opts);
            default -> throw ApiException.notFound("多维表格操作");
        };
    }

    @PostMapping("/org/employees")
    public Map<String, Object> orgEmployees(@RequestBody JsonNode b, HttpServletRequest req) {
        token(req);
        if (connectors == null) return Map.of("employees", List.of());
        return Map.of("employees", connectors.searchOrgEmployees(b.path("q").asText("")));
    }
}
