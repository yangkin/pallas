package com.tcl.csot.zhiye.service.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 工作区创作者对话态专用：基于个人飞书授权（{@code user_access_token}）直接检索、读取飞书多维表格/知识库/云文档/电子表格，
 * 并在进入应用搭建时将选中的多维表格自动固化为受控连接器白名单（锁定具体 {@code appToken + tableId}）。
 * <p>安全边界：本服务仅存在于 {@code api} profile 并仅供当前登录工作区创作者在对话中使用，
 * 绝不暴露给已发布站点或第三方访客，杜绝跨文档越权。
 */
@Service
@Profile("api")
public class FeishuUserDocsService {
    private static final Logger log = LoggerFactory.getLogger(FeishuUserDocsService.class);
    private static final Pattern BASE_RE = Pattern.compile("/base/([A-Za-z0-9_-]+)");
    private static final Pattern WIKI_RE = Pattern.compile("/wiki/([A-Za-z0-9_-]+)");
    private static final Pattern DOCX_RE = Pattern.compile("/docx/([A-Za-z0-9_-]+)");
    private static final Pattern DOC_RE = Pattern.compile("/docs/([A-Za-z0-9_-]+)");
    private static final Pattern SHEET_RE = Pattern.compile("/sheets/([A-Za-z0-9_-]+)");
    private static final Pattern TABLE_RE = Pattern.compile("[?&]table=([A-Za-z0-9_-]+)");
    private static final Set<Integer> TOKEN_RETRY_CODES = Set.of(99991661, 99991663, 99991664, 99991668, 99991677);

    private final FeishuOAuthService feishuOAuth;
    private final EnterpriseConnectorService connectors;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public FeishuUserDocsService(FeishuOAuthService feishuOAuth, EnterpriseConnectorService connectors) {
        this.feishuOAuth = feishuOAuth;
        this.connectors = connectors;
    }

    public boolean isAuthorized(String ws) {
        return feishuOAuth.isWorkspaceAuthorized(ws);
    }

    /** 为创造/对话系统提示词生成「个人飞书已授权能力」引导，让用户可直接贴链接或按名搜文档，零预登记。 */
    public String promptGuideForChat(String ws) {
        if (!feishuOAuth.isWorkspaceAuthorized(ws)) return "";
        Map<String, Object> st = feishuOAuth.statusView(ws);
        String name = String.valueOf(st.getOrDefault("name", "飞书账号"));
        List<String> caps = new ArrayList<>();
        if (Boolean.TRUE.equals(st.get("canWriteBitable"))) caps.add("多维表格（可读写）");
        else if (Boolean.TRUE.equals(st.get("canReadBitable"))) caps.add("多维表格（只读，兼容星Claw默认权限）");
        if (Boolean.TRUE.equals(st.get("canReadWiki"))) caps.add("知识库 Wiki");
        if (Boolean.TRUE.equals(st.get("canReadDocx"))) caps.add("云文档 Docx");
        if (Boolean.TRUE.equals(st.get("canReadSheets"))) caps.add("电子表格 Sheets");
        if (Boolean.TRUE.equals(st.get("canSearchDrive"))) caps.add("云空间文档检索");
        boolean writable = Boolean.TRUE.equals(st.get("canWriteBitable"));

        return "\n\n【当前工作区已开启个人飞书授权（" + name + " · 权限：" + String.join("、", caps) + "，免给每张表添加文档应用）】\n"
                + "- **直接贴链接即可读（无需提前去生态页登记）**：如果用户在消息中贴了任何飞书链接（`/base/` 多维表格、`/wiki/` 知识库、`/docx/` 云文档、`/sheets/` 电子表格），**请直接调用 `feishu_read_doc`** 读取完整真实内容与字段！\n"
                + "- **按名称检索文档**：如果用户只说了文档或表格名称、没贴链接（例如「找一下我飞书里的 XX 台账/文档」），**请直接调用 `feishu_search`** 搜索匹配的飞书文档清单；唯一命中可直接续调 `feishu_read_doc`，有多个候选则列出让用户确认。\n"
                + "- **把未预先登记的多维表格做成应用/看板时（必做）**：进入 `[[build:日常开发]]` 或 `[[build:全栈应用]]` 之前，**必须先调用 `feishu_bind_bitable`** 将目标 `/base/` 或 `/wiki/` 多维表格固化为受控连接器白名单（拿到 `connectorId` 后在回答中写明 `connectorId` 与真实表头列名，应用运行态将自动通过 `window.zhiye.bitable.list(connectorId)` 安全读取，绝不越权暴露用户的其他文档）。\n"
                + (writable
                        ? "- 当前多维表格权限支持读写（`bitable:app`），应用内可按需支持查询与写回。\n"
                        : "- **只读提醒**：当前个人授权的多维表格为只读权限（`bitable:app:readonly`），做成应用时请生成查询/统计/看板/导出功能，**不要默认生成会报 403 的「新增/修改写回飞书」按钮**，并礼貌说明如需写回可在飞书应用补充开通 `bitable:app` 后重新授权。\n");
    }

    // ==================== 1. 按关键词检索个人飞书云文档 / 多维表格 / 知识库 ====================

    public Map<String, Object> searchFiles(String ws, String query, String typeFilter) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            throw ApiException.validation("请提供要检索的飞书文档或表格名称关键词");
        }
        List<String> docTypes = resolveSearchTypes(typeFilter);
        FeishuOAuthService.UserTokenResult tok = feishuOAuth.getValidAccessToken(ws, false);

        // 优先走飞书官方云文档搜索接口 POST /open-apis/suite/docs-api/search/object
        try {
            Map<String, Object> reqBody = new LinkedHashMap<>();
            reqBody.put("search_key", q);
            reqBody.put("count", 15);
            reqBody.put("offset", 0);
            if (!docTypes.isEmpty()) reqBody.put("docs_types", docTypes);

            ApiCallResult res = callWithRefresh(ws, tok, t -> postJson(
                    t.apiBase() + "/open-apis/suite/docs-api/search/object",
                    Json.write(reqBody),
                    t.accessToken()));
            if (res.ok()) {
                JsonNode entities = res.parsed().path("data").path("docs_entities");
                List<Map<String, Object>> items = new ArrayList<>();
                if (entities.isArray()) {
                    for (JsonNode e : entities) {
                        String token = e.path("docs_token").asText("");
                        String type = e.path("docs_type").asText("");
                        String title = e.path("title").asText(token);
                        if (token.isBlank()) continue;
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("token", token);
                        item.put("docsType", type);
                        item.put("title", title);
                        item.put("url", buildFeishuUrl(type, token));
                        items.add(item);
                    }
                }
                if (!items.isEmpty()) {
                    return Map.of("ok", true, "query", q, "total", items.size(), "items", items);
                }
            }
        } catch (Exception ex) {
            log.debug("Feishu suite search fallback to drive files ws={}: {}", ws, ex.getMessage());
        }

        // 回退方案：列出云空间根目录文件并按关键词过滤（兼容仅开通 drive:drive:readonly 的应用）
        ApiCallResult listRes = callWithRefresh(ws, tok, t -> getJson(
                t.apiBase() + "/open-apis/drive/v1/files?page_size=50",
                t.accessToken()));
        if (!listRes.ok()) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "FEISHU_SEARCH_FAILED",
                    "检索飞书文档失败：" + extractErr(listRes) + "。若未开通云空间搜索权限，请直接粘贴飞书文档或表格链接即可读取。");
        }
        String lowerQ = q.toLowerCase(Locale.ROOT);
        List<Map<String, Object>> matched = new ArrayList<>();
        JsonNode files = listRes.parsed().path("data").path("files");
        if (files.isArray()) {
            for (JsonNode f : files) {
                String name = f.path("name").asText("");
                String type = f.path("type").asText("");
                String token = f.path("token").asText("");
                if (token.isBlank()) continue;
                if (!docTypes.isEmpty() && !docTypes.contains(type)) continue;
                if (name.toLowerCase(Locale.ROOT).contains(lowerQ)) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("token", token);
                    item.put("docsType", type);
                    item.put("title", name);
                    item.put("url", firstNonBlank(f.path("url").asText(""), buildFeishuUrl(type, token)));
                    matched.add(item);
                }
            }
        }
        return Map.of("ok", true, "query", q, "total", matched.size(), "items", matched);
    }

    // ==================== 2. 按链接直读飞书多维表格 / Wiki / 云文档 / 电子表格 ====================

    public Map<String, Object> readDocByUrl(String ws, String rawUrl, String tableIdHint) {
        String url = rawUrl == null ? "" : rawUrl.trim();
        if (url.isEmpty()) throw ApiException.validation("请提供飞书文档或多维表格链接");

        FeishuOAuthService.UserTokenResult tok = feishuOAuth.getValidAccessToken(ws, false);
        String explicitTable = firstNonBlank(tableIdHint, extractGroup(TABLE_RE, url));

        String baseTok = extractGroup(BASE_RE, url);
        if (!baseTok.isEmpty()) {
            return readBitable(ws, tok, baseTok, explicitTable, url, null);
        }
        String wikiTok = extractGroup(WIKI_RE, url);
        if (!wikiTok.isEmpty()) {
            ApiCallResult wikiRes = callWithRefresh(ws, tok, t -> getJson(
                    t.apiBase() + "/open-apis/wiki/v2/spaces/get_node?token=" + URLEncoder.encode(wikiTok, StandardCharsets.UTF_8),
                    t.accessToken()));
            if (!wikiRes.ok()) {
                throw new ApiException(HttpStatus.BAD_GATEWAY, "FEISHU_WIKI_READ_FAILED",
                        "解析飞书知识库节点失败：" + extractErr(wikiRes) + "（请确认你对该知识库页面有查看权限，且应用已开通 wiki:wiki:readonly）");
            }
            JsonNode node = wikiRes.parsed().path("data").path("node");
            String objType = node.path("obj_type").asText("");
            String objToken = node.path("obj_token").asText("");
            String title = node.path("title").asText("");
            if (objToken.isBlank()) {
                throw ApiException.validation("无法解析该飞书知识库链接的目标文档");
            }
            return switch (objType) {
                case "bitable" -> readBitable(ws, tok, objToken, explicitTable, url, title);
                case "docx", "doc" -> readDocx(ws, tok, objToken, title, url);
                case "sheet" -> readSheet(ws, tok, objToken, title, url);
                default -> Map.of(
                        "ok", true,
                        "docKind", objType,
                        "title", title,
                        "objToken", objToken,
                        "url", url,
                        "summary", "该知识库节点类型为「" + objType + "」（标题：" + title + "），当前支持直读多维表格（bitable）、云文档（docx）与电子表格（sheet）。");
            };
        }
        String docxTok = firstNonBlank(extractGroup(DOCX_RE, url), extractGroup(DOC_RE, url));
        if (!docxTok.isEmpty()) {
            return readDocx(ws, tok, docxTok, "", url);
        }
        String sheetTok = extractGroup(SHEET_RE, url);
        if (!sheetTok.isEmpty()) {
            return readSheet(ws, tok, sheetTok, "", url);
        }
        throw ApiException.validation("无法识别该飞书链接格式，请粘贴包含 /base/、/wiki/、/docx/ 或 /sheets/ 的完整飞书链接");
    }

    private Map<String, Object> readBitable(String ws, FeishuOAuthService.UserTokenResult tok,
                                            String appToken, String tableIdHint, String sourceUrl, String titleHint) {
        ApiCallResult tablesRes = callWithRefresh(ws, tok, t -> getJson(
                t.apiBase() + "/open-apis/bitable/v1/apps/" + appToken + "/tables?page_size=50",
                t.accessToken()));
        if (!tablesRes.ok()) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "FEISHU_BITABLE_READ_FAILED",
                    "读取飞书多维表格结构失败：" + extractErr(tablesRes));
        }
        List<Map<String, Object>> tables = new ArrayList<>();
        JsonNode tItems = tablesRes.parsed().path("data").path("items");
        if (tItems.isArray()) {
            for (JsonNode it : tItems) {
                String tid = it.path("table_id").asText("");
                if (tid.isBlank()) continue;
                tables.add(Map.of("tableId", tid, "name", it.path("name").asText(tid)));
            }
        }
        String selectedTableId = firstNonBlank(tableIdHint, tables.isEmpty() ? "" : String.valueOf(tables.get(0).get("tableId")));
        String selectedTableName = tables.stream()
                .filter(t -> selectedTableId.equals(t.get("tableId")))
                .map(t -> String.valueOf(t.get("name")))
                .findFirst().orElse(titleHint != null && !titleHint.isBlank() ? titleHint : selectedTableId);
        if (selectedTableId.isBlank()) {
            throw ApiException.validation("该多维表格暂无可用数据表");
        }

        boolean useBaseV3 = FeishuBaseV3Support.supportsRecordRead(tok.grantedScopes());
        ApiCallResult recRes = callWithRefresh(ws, tok, t -> getJson(
                t.apiBase() + (useBaseV3
                        ? FeishuBaseV3Support.recordListPath(appToken, selectedTableId, 30, 0)
                        : "/open-apis/bitable/v1/apps/" + appToken + "/tables/" + selectedTableId + "/records?page_size=30"),
                t.accessToken()));
        if (!recRes.ok()) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "FEISHU_BITABLE_READ_FAILED",
                    "读取多维表格记录失败：" + extractErr(recRes)
                            + "（请确认应用已开通 base:record:read、base:record:retrieve 或旧版 bitable:app:readonly，并已重新授权）");
        }
        JsonNode data = useBaseV3 ? FeishuBaseV3Support.normalizeRecordData(recRes.parsed(), 0) : recRes.parsed().path("data");
        JsonNode items = data.path("items");
        int total = data.path("total").asInt(items.isArray() ? items.size() : 0);
        LinkedHashSet<String> fieldNames = new LinkedHashSet<>();
        if (items.isArray()) {
            for (JsonNode it : items) {
                JsonNode f = it.path("fields");
                if (f.isObject()) f.fieldNames().forEachRemaining(fieldNames::add);
            }
        }
        // 空表（0 条记录）时补调 fields 接口读取真实表头，避免 AI 误判为无结构或报错
        if (fieldNames.isEmpty()) {
            try {
                ApiCallResult fRes = callWithRefresh(ws, tok, t -> getJson(
                        t.apiBase() + "/open-apis/bitable/v1/apps/" + appToken + "/tables/" + selectedTableId + "/fields?page_size=50",
                        t.accessToken()));
                if (fRes.ok()) {
                    JsonNode fItems = fRes.parsed().path("data").path("items");
                    if (fItems.isArray()) {
                        for (JsonNode f : fItems) {
                            String fn = f.path("field_name").asText("").trim();
                            if (!fn.isBlank()) fieldNames.add(fn);
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("docKind", "bitable");
        out.put("title", firstNonBlank(titleHint, selectedTableName));
        out.put("url", sourceUrl);
        out.put("appToken", appToken);
        out.put("tableId", selectedTableId);
        out.put("tableName", selectedTableName);
        out.put("tables", tables);
        out.put("total", total);
        out.put("fieldNames", new ArrayList<>(fieldNames));
        out.put("writable", feishuOAuth.canWorkspaceWriteBitable(ws));
        out.put("items", items);
        return out;
    }

    private Map<String, Object> readDocx(String ws, FeishuOAuthService.UserTokenResult tok,
                                         String docToken, String titleHint, String sourceUrl) {
        String title = titleHint == null ? "" : titleHint;
        try {
            ApiCallResult meta = callWithRefresh(ws, tok, t -> getJson(
                    t.apiBase() + "/open-apis/docx/v1/documents/" + docToken, t.accessToken()));
            if (meta.ok()) {
                String t2 = meta.parsed().path("data").path("document").path("title").asText("");
                if (!t2.isBlank()) title = t2;
            }
        } catch (Exception ignored) {}

        ApiCallResult raw = callWithRefresh(ws, tok, t -> getJson(
                t.apiBase() + "/open-apis/docx/v1/documents/" + docToken + "/raw_content", t.accessToken()));
        if (!raw.ok()) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "FEISHU_DOCX_READ_FAILED",
                    "读取飞书云文档失败：" + extractErr(raw) + "（请确认你对该文档有查看权限，且应用已开通 docx:document 或 docx:document:readonly）");
        }
        String content = raw.parsed().path("data").path("content").asText("");
        boolean truncated = content.length() > 12000;
        if (truncated) content = content.substring(0, 12000) + "\n…（文档较长已截断）";

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("docKind", "docx");
        out.put("title", title.isBlank() ? docToken : title);
        out.put("docToken", docToken);
        out.put("url", sourceUrl);
        out.put("truncated", truncated);
        out.put("content", content);
        return out;
    }

    private Map<String, Object> readSheet(String ws, FeishuOAuthService.UserTokenResult tok,
                                          String sheetToken, String titleHint, String sourceUrl) {
        ApiCallResult meta = callWithRefresh(ws, tok, t -> getJson(
                t.apiBase() + "/open-apis/sheets/v3/spreadsheets/" + sheetToken + "/sheets/query", t.accessToken()));
        if (!meta.ok()) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "FEISHU_SHEET_READ_FAILED",
                    "读取飞书电子表格失败：" + extractErr(meta) + "（请确认应用已开通 sheets:spreadsheet:readonly）");
        }
        JsonNode sheets = meta.parsed().path("data").path("sheets");
        List<Map<String, Object>> sheetList = new ArrayList<>();
        String firstSheetId = "";
        String firstSheetTitle = "";
        if (sheets.isArray()) {
            for (JsonNode s : sheets) {
                String sid = s.path("sheet_id").asText("");
                String stitle = s.path("title").asText(sid);
                if (sid.isBlank()) continue;
                if (firstSheetId.isBlank()) {
                    firstSheetId = sid;
                    firstSheetTitle = stitle;
                }
                sheetList.add(Map.of("sheetId", sid, "title", stitle));
            }
        }
        JsonNode values = Json.M.createArrayNode();
        if (!firstSheetId.isBlank()) {
            final String sheetRange = URLEncoder.encode(firstSheetId + "!A1:Z30", StandardCharsets.UTF_8);
            ApiCallResult valRes = callWithRefresh(ws, tok, t -> getJson(
                    t.apiBase() + "/open-apis/sheets/v2/spreadsheets/" + sheetToken + "/values/" + sheetRange,
                    t.accessToken()));
            if (valRes.ok()) {
                values = valRes.parsed().path("data").path("valueRange").path("values");
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("docKind", "sheet");
        out.put("title", firstNonBlank(titleHint, firstSheetTitle, sheetToken));
        out.put("sheetToken", sheetToken);
        out.put("url", sourceUrl);
        out.put("sheets", sheetList);
        out.put("previewRows", values);
        return out;
    }

    // ==================== 3. 安全收口：将对话中选中的多维表格固化为应用白名单连接器 ====================

    public Map<String, Object> bindBitableForApp(String ws, String bitableUrl, String nameHint, String tableIdHint) {
        if (bitableUrl == null || bitableUrl.isBlank()) {
            throw ApiException.validation("请提供要绑定的飞书多维表格链接（/base/ 或 /wiki/）");
        }
        Map<String, Object> read = readDocByUrl(ws, bitableUrl, tableIdHint);
        if (!"bitable".equals(read.get("docKind"))) {
            throw ApiException.validation("该链接指向的是「" + read.get("docKind") + "」，仅多维表格支持绑定为实时数据源连接器");
        }
        String appToken = String.valueOf(read.getOrDefault("appToken", ""));
        String tableId = String.valueOf(read.getOrDefault("tableId", ""));
        String tableName = String.valueOf(read.getOrDefault("tableName", ""));
        String wikiToken = extractGroup(WIKI_RE, bitableUrl);
        String displayName = firstNonBlank(nameHint, tableName, "飞书多维表格 · " + appToken);

        // 幂等复用：检查当前工作区全部启用连接器（含应用专属隐藏单表白名单），指向同一 (appToken/wikiToken, tableId) 直接复用
        for (Map<String, Object> existing : connectors.listEnabledIncludingInternalForWorkspace(ws)) {
            if (!"feishu_bitable".equals(String.valueOf(existing.get("kind")))) continue;
            if (!ws.equals(existing.get("workspaceId"))) continue;
            JsonNode cfg = existing.get("config") instanceof JsonNode jn ? jn : Json.M.valueToTree(existing.get("config"));
            String exApp = firstNonBlank(cfg.path("bitableAppToken").asText(""), cfg.path("appToken").asText(""));
            String exWiki = cfg.path("wikiToken").asText("").trim();
            String exTbl = firstNonBlank(cfg.path("bitableTableId").asText(""), cfg.path("tableId").asText(""));
            boolean sameTarget = (appToken.equals(exApp) || (!wikiToken.isEmpty() && wikiToken.equals(exWiki)))
                    && tableId.equals(exTbl);
            if (sameTarget) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("alreadyExisted", true);
                out.put("connectorId", existing.get("id"));
                out.put("name", existing.get("name"));
                out.put("appToken", appToken);
                out.put("tableId", tableId);
                out.put("writable", Boolean.TRUE.equals(existing.get("writable")));
                out.put("fieldNames", read.get("fieldNames"));
                return out;
            }
        }

        ObjectNode req = Json.obj();
        req.put("name", displayName);
        req.put("kind", "feishu_bitable");
        ObjectNode cfg = req.putObject("config");
        cfg.put("authMode", EnterpriseConnectorService.AUTH_USER_OAUTH);
        cfg.put("appBoundOnly", true);
        cfg.put("appToken", appToken);
        cfg.put("bitableAppToken", appToken);
        if (!wikiToken.isEmpty()) cfg.put("wikiToken", wikiToken);
        cfg.put("tableId", tableId);
        cfg.put("bitableTableId", tableId);
        cfg.put("bitableUrl", bitableUrl.trim());
        Map<String, Object> saved = connectors.upsertForWorkspace(ws, req);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("alreadyExisted", false);
        out.put("connectorId", saved.get("id"));
        out.put("name", saved.get("name"));
        out.put("appToken", appToken);
        out.put("tableId", tableId);
        out.put("writable", Boolean.TRUE.equals(saved.get("writable")));
        out.put("fieldNames", read.get("fieldNames"));
        return out;
    }

    // ==================== 模型可读摘要格式化 ====================

    @SuppressWarnings("unchecked")
    public static String formatSearchResultForModel(Map<String, Object> res) {
        List<Map<String, Object>> items = (List<Map<String, Object>>) res.getOrDefault("items", List.of());
        String q = String.valueOf(res.getOrDefault("query", ""));
        if (items.isEmpty()) {
            return "在你的飞书云空间中未检索到包含「" + q + "」的文档或表格。可直接把目标飞书文档/多维表格链接粘贴到输入框中读取。";
        }
        StringBuilder sb = new StringBuilder("检索到 " + items.size() + " 篇与「" + q + "」相关的飞书文档：\n");
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> it = items.get(i);
            sb.append(i + 1).append(". **").append(it.get("title")).append("**")
                    .append("（类型：`").append(it.get("docsType")).append("`）— ")
                    .append(it.get("url")).append('\n');
        }
        return sb.toString().trim();
    }

    @SuppressWarnings("unchecked")
    public static String formatReadResultForModel(Map<String, Object> res) {
        String kind = String.valueOf(res.getOrDefault("docKind", ""));
        String title = String.valueOf(res.getOrDefault("title", ""));
        if ("bitable".equals(kind)) {
            List<String> fields = (List<String>) res.getOrDefault("fieldNames", List.of());
            List<Map<String, Object>> tables = (List<Map<String, Object>>) res.getOrDefault("tables", List.of());
            boolean writable = Boolean.TRUE.equals(res.get("writable"));
            StringBuilder sb = new StringBuilder();
            sb.append("飞书多维表格「").append(title).append("」读取成功：\n");
            sb.append("- appToken: `").append(res.get("appToken")).append("`，当前数据表：`")
                    .append(res.get("tableName")).append("`（tableId: `").append(res.get("tableId")).append("`）\n");
            sb.append("- 写权限：").append(writable ? "可读写（bitable:app）" : "仅只读（bitable:app:readonly，建应用请做查询/看板/导出，勿生成写回按钮）").append('\n');
            if (tables.size() > 1) {
                sb.append("- 全部子表：");
                for (int i = 0; i < tables.size(); i++) {
                    if (i > 0) sb.append("、");
                    sb.append(tables.get(i).get("name")).append("(").append(tables.get(i).get("tableId")).append(")");
                }
                sb.append('\n');
            }
            if (!fields.isEmpty()) sb.append("- 真实表头字段：").append(String.join("、", fields)).append('\n');
            int total = res.get("total") instanceof Number n ? n.intValue() : 0;
            sb.append("- 记录总数：").append(total);
            if (total == 0) {
                sb.append("（当前为空表，没有业务数据行；如果用户要做看板，请如实提示当前表为空并设计优雅空状态/表头结构，绝不编造假业务数据）");
            }
            sb.append('\n');
            String json = Json.write(res.get("items"));
            if (json.length() > 8000) json = json.substring(0, 8000) + "\n…（已截断）";
            sb.append("样本记录：\n```json\n").append(json).append("\n```");
            return sb.toString();
        }
        if ("docx".equals(kind)) {
            String content = String.valueOf(res.getOrDefault("content", "")).trim();
            if (content.isEmpty()) {
                return "飞书云文档「" + title + "」当前正文为空（无数据内容）。注意：这是云文档（非多维表格），严禁调用 feishu_bind_bitable 或生成 window.zhiye.bitable 代码，也不要编造假数据，请如实告知用户文档为空。";
            }
            return "飞书云文档「" + title + "」正文内容：\n\n" + content
                    + "\n\n---\n【类型提示】该链接为飞书云文档（非多维表格），严禁调用 `feishu_bind_bitable` 或生成 `window.zhiye.bitable` 实时接口；"
                    + "如果用户要求做看板：若文档正文包含真实指标/表格数值，可直接提炼真实内容做静态可视化展示页；若纯文字 SOP/纪要且无统计数据，请如实告知用户该文档无表格数据，并建议改为「文档可视化汇报页 / SOP 交互指南 / 结构化知识卡片」，绝不伪造假数据。";
        }
        if ("sheet".equals(kind)) {
            Object rawRows = res.get("previewRows");
            String rowsJson = Json.write(rawRows);
            boolean emptyRows = rowsJson == null || rowsJson.equals("[]") || rowsJson.equals("null");
            if (emptyRows) {
                return "飞书电子表格「" + title + "」当前为空表（无单元格数据）。注意：这是电子表格（非多维表格），严禁调用 feishu_bind_bitable 或编造假数据，请如实告知用户。";
            }
            if (rowsJson.length() > 8000) rowsJson = rowsJson.substring(0, 8000) + "\n…（已截断）";
            return "飞书电子表格「" + title + "」前 30 行预览：\n```json\n" + rowsJson + "\n```\n"
                    + "【类型提示】这是飞书电子表格（非多维表格），严禁调用 `feishu_bind_bitable` 或 `window.zhiye.bitable`；如需做看板请基于上述真实数据生成展示页。";
        }
        return String.valueOf(res.getOrDefault("summary", Json.write(res)));
    }

    // ==================== 内部 HTTP 与刷新重试 ====================

    private record ApiCallResult(int status, JsonNode parsed, String rawBody) {
        boolean ok() {
            return status < 400 && (parsed == null || parsed.path("code").asInt(0) == 0);
        }
        boolean needsTokenRefresh() {
            if (status == 401) return true;
            int c = parsed != null ? parsed.path("code").asInt(0) : 0;
            return TOKEN_RETRY_CODES.contains(c);
        }
    }

    @FunctionalInterface
    private interface TokenCaller {
        ApiCallResult call(FeishuOAuthService.UserTokenResult tok) throws Exception;
    }

    private ApiCallResult callWithRefresh(String ws, FeishuOAuthService.UserTokenResult initialTok, TokenCaller fn) {
        try {
            ApiCallResult r = fn.call(initialTok);
            if (r.needsTokenRefresh()) {
                FeishuOAuthService.UserTokenResult refreshed = feishuOAuth.getValidAccessToken(ws, true);
                r = fn.call(refreshed);
            }
            return r;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "FEISHU_USER_DOC_FAILED", "调用飞书文档接口失败：" + e.getMessage());
        }
    }

    private ApiCallResult getJson(String url, String token) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(12))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/json")
                .GET().build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        return new ApiCallResult(resp.statusCode(), safeJson(resp.body()), resp.body());
    }

    private ApiCallResult postJson(String url, String body, String token) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(12))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        return new ApiCallResult(resp.statusCode(), safeJson(resp.body()), resp.body());
    }

    private static List<String> resolveSearchTypes(String filter) {
        if (filter == null || filter.isBlank() || "all".equalsIgnoreCase(filter.trim())) {
            return List.of("bitable", "docx", "doc", "sheet", "wiki");
        }
        List<String> out = new ArrayList<>();
        for (String part : filter.toLowerCase(Locale.ROOT).split("[,\\s]+")) {
            String p = part.trim();
            if (Set.of("bitable", "docx", "doc", "sheet", "wiki", "mindnote", "slides").contains(p)) out.add(p);
        }
        return out.isEmpty() ? List.of("bitable", "docx", "doc", "sheet", "wiki") : out;
    }

    private static String buildFeishuUrl(String type, String token) {
        return switch (type == null ? "" : type.toLowerCase(Locale.ROOT)) {
            case "bitable" -> "https://feishu.cn/base/" + token;
            case "wiki" -> "https://feishu.cn/wiki/" + token;
            case "sheet" -> "https://feishu.cn/sheets/" + token;
            case "doc" -> "https://feishu.cn/docs/" + token;
            default -> "https://feishu.cn/docx/" + token;
        };
    }

    private static String extractGroup(Pattern p, String s) {
        if (s == null) return "";
        Matcher m = p.matcher(s);
        return m.find() ? m.group(1) : "";
    }

    private static JsonNode safeJson(String body) {
        if (body == null || body.isBlank()) return Json.obj();
        try { return Json.read(body); } catch (Exception e) { return Json.obj(); }
    }

    private static String extractErr(ApiCallResult res) {
        int code = res.parsed() != null ? res.parsed().path("code").asInt(0) : 0;
        String msg = res.parsed() != null ? res.parsed().path("msg").asText("") : "";
        if (!msg.isBlank()) return code != 0 ? (msg + "（code=" + code + "）") : msg;
        return "HTTP " + res.status();
    }

    private static String firstNonBlank(String... vs) {
        for (String v : vs) if (v != null && !v.isBlank()) return v.trim();
        return "";
    }
}
