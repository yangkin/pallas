package com.tcl.csot.zhiye.service.help;

import com.tcl.csot.zhiye.repository.HelpRepository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.util.Db;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.service.dev.FaultState;
import com.tcl.csot.zhiye.client.UpstreamClient;
import com.tcl.csot.zhiye.service.llm.UsageService;
import com.tcl.csot.zhiye.storage.ObjectStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** 小织帮助助手：对话 CRUD、调用模型流式回答、问题上报。 */
@Service
public class HelpService {
    private static final Logger log = LoggerFactory.getLogger(HelpService.class);
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    public static final int DAILY_LIMIT = 60;
    public static final int MAX_CHARS = 2000;
    public static final int MAX_IMAGES = 3;
    public static final int CONTEXT_MESSAGES = 20;
    public static final int MAX_TOKENS = 1500;
    public static final int TITLE_CHARS = 20;
    /** 最近几条消息里的图片会带给模型（更早的只保留文字说明） */
    static final int IMAGE_WINDOW = 4;
    public static final String UPSTREAM_ERROR = "Pallas 暂时没连上，请稍后再试";

    private final HelpRepository repo;
    private final JdbcClient jdbc;
    private final ObjectStore store;
    private final UpstreamClient upstream;
    private final UsageService usage;
    private final FaultState faults;
    private final ZhiyeProperties props;
    /** 正在回答的对话 → 流状态（用于「停止回答」） */
    private final Map<String, Stream> active = new ConcurrentHashMap<>();
    /** 仅测试用：把小织的模型请求发到另一个 OpenAI 兼容地址（不经过 UpstreamClient），避免为测试单独起一个 Spring 上下文 */
    volatile String testBaseUrl;
    private final java.net.http.HttpClient testHttp = java.net.http.HttpClient.newHttpClient();

    @org.springframework.beans.factory.annotation.Autowired
    private com.tcl.csot.zhiye.service.llm.LlmRouter router;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private HelpKnowledgeService knowledge;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.workspace.WorkspaceMemoryService memories;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.common.RemoteStopService remoteStop;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.ops.PlatformLogService platformLogs;

    public HelpService(HelpRepository repo, JdbcClient jdbc, ObjectStore store, UpstreamClient upstream, UsageService usage,
                       FaultState faults, ZhiyeProperties props) {
        this.repo = repo;
        this.jdbc = jdbc;
        this.store = store;
        this.upstream = upstream;
        this.usage = usage;
        this.faults = faults;
        this.props = props;
    }

    // ---------- 视图 ----------
    public Map<String, Object> view(HelpRepository.Conversation c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.id());
        m.put("title", c.title());
        m.put("createdAt", Db.iso(c.createdAt()));
        m.put("updatedAt", Db.iso(c.updatedAt()));
        return m;
    }

    public Map<String, Object> view(String ws, HelpRepository.Message msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", msg.id());
        m.put("role", msg.role());
        m.put("content", msg.content());
        m.put("status", msg.status());
        m.put("createdAt", Db.iso(msg.createdAt()));
        List<Map<String, Object>> assets = new ArrayList<>();
        for (String id : msg.assetIds()) {
            jdbc.sql("select id, name, mime, size from asset where id = ? and workspace_id = ?").params(id, ws).query((rs, i) -> {
                Map<String, Object> a = new LinkedHashMap<>();
                a.put("id", rs.getString("id"));
                a.put("name", rs.getString("name"));
                a.put("mime", rs.getString("mime"));
                a.put("size", rs.getLong("size"));
                a.put("url", "/api/assets/" + rs.getString("id") + "/content");
                return a;
            }).optional().ifPresent(assets::add);
        }
        m.put("assets", assets);
        return m;
    }

    // ---------- 对话 ----------
    public List<Map<String, Object>> list(String ws) { return repo.list(ws).stream().map(this::view).toList(); }

    public Map<String, Object> create(String ws) { return view(repo.create(ws)); }

    public HelpRepository.Conversation get(String ws, String id) {
        return repo.find(ws, id).orElseThrow(() -> ApiException.notFound("对话"));
    }

    public List<Map<String, Object>> messages(String ws, String id) {
        get(ws, id);
        return repo.messages(id).stream().map(m -> view(ws, m)).toList();
    }

    public void delete(String ws, String id) {
        if (!repo.softDelete(ws, id)) throw ApiException.notFound("对话");
        stop(ws, id, true);
    }

    /** 停止正在进行的回答（同时写入跨副本停止信号，确保多副本部署下也能中断另一节点上的流） */
    public boolean stop(String ws, String id, boolean skipCheck) {
        if (!skipCheck) get(ws, id);
        if (remoteStop != null) remoteStop.signalStop("help:" + id);
        Stream s = active.get(id);
        if (s == null) return false;
        s.cancel();
        return true;
    }

    public static String title(String content) {
        String t = content == null ? "" : content.replaceAll("\\s+", " ").trim();
        if (t.isEmpty()) return "图片提问";
        int n = t.codePointCount(0, t.length());
        return n <= TITLE_CHARS ? t : t.substring(0, t.offsetByCodePoints(0, TITLE_CHARS));
    }

    // ---------- 校验 ----------
    private record Image(String id, String dataUrl) {}

    private String content(String content, boolean allowEmpty) {
        String c = content == null ? "" : content.strip();
        if (c.codePointCount(0, c.length()) > MAX_CHARS) throw ApiException.validation("消息最多 " + MAX_CHARS + " 个字");
        if (c.isEmpty() && !allowEmpty) throw ApiException.validation("请输入内容");
        return c;
    }

    private List<String> assetIds(String ws, List<String> ids) {
        if (ids == null) return List.of();
        List<String> out = new ArrayList<>(new LinkedHashSet<>(ids));
        if (out.size() > MAX_IMAGES) throw ApiException.validation("最多附 " + MAX_IMAGES + " 张图片");
        for (String id : out) {
            String mime = jdbc.sql("select mime from asset where id = ? and workspace_id = ?").params(id, ws).query(String.class).optional()
                    .orElseThrow(() -> ApiException.validation("图片不存在或已失效，请重新上传"));
            if (!mime.startsWith("image/")) throw ApiException.validation("只能附图片");
        }
        return out;
    }

    private String dataUrl(String ws, String assetId) {
        try {
            var row = jdbc.sql("select mime, object_key from asset where id = ? and workspace_id = ?").params(assetId, ws)
                    .query((rs, i) -> new String[]{rs.getString(1), rs.getString(2)}).optional();
            if (row.isEmpty()) return null;
            byte[] data = store.getBytes(row.get()[1]).orElse(null);
            return HelpImages.dataUrl(row.get()[0], data);
        } catch (Exception e) {
            log.warn("读取帮助图片 {} 失败：{}", assetId, e.getMessage());
            return null;
        }
    }

    private void checkRate(String ws) {
        Instant dayStart = LocalDate.now(ZONE).atStartOfDay(ZONE).toInstant();
        if (repo.userMessagesSince(ws, dayStart) >= DAILY_LIMIT)
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "今天已经问了 " + DAILY_LIMIT + " 个问题啦，Pallas 要休息一下，明天再来吧");
    }

    // ---------- 发送消息 ----------
    /** 发送前的准备（校验、保存用户消息、组装模型请求）；在请求线程里执行，出错直接返回 JSON 错误 */
    public Prepared prepare(String ws, String conversationId, String rawContent, List<String> rawAssetIds) {
        var conv = get(ws, conversationId);
        String c = content(rawContent, true);
        List<String> ids = assetIds(ws, rawAssetIds);
        if (c.isEmpty() && ids.isEmpty()) throw ApiException.validation("请输入内容");
        if (!upstream.hasKey()) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "HELP_UNAVAILABLE", "Pallas 暂时离线");
        checkRate(ws);
        // 五星模式下用这个人的模型路由（用量计入个人额度）；取不到（未登录等）在请求线程里直接报错
        com.tcl.csot.zhiye.service.llm.LlmRoute route = router.forWorkspace(ws, com.tcl.csot.zhiye.service.llm.LlmRouter.AUTO);
        Stream old = active.get(conversationId);
        if (old != null) old.cancel();

        var userMsg = repo.addMessage(conversationId, "user", c, ids, "done");
        repo.titleIfDefault(conversationId, title(c));
        repo.touch(conversationId);
        String title = repo.find(ws, conversationId).map(HelpRepository.Conversation::title).orElse(conv.title());

        List<HelpRepository.Message> ctx = repo.recent(conversationId, CONTEXT_MESSAGES);
        // 仅对当前消息及已成功获得回复的历史消息携带图片；避免上一条因模型不支持图片失败的孤立截图污染后续所有轮次
        Set<Integer> imageIndices = new HashSet<>();
        for (int i = 0; i < ctx.size(); i++) {
            var m = ctx.get(i);
            if (!"user".equals(m.role()) || m.assetIds().isEmpty() || i < ctx.size() - IMAGE_WINDOW) continue;
            boolean isCurrent = (i == ctx.size() - 1);
            boolean answered = (i + 1 < ctx.size()) && "assistant".equals(ctx.get(i + 1).role());
            if (isCurrent || answered) imageIndices.add(i);
        }
        boolean needsVision = !imageIndices.isEmpty();
        if (needsVision && !route.local() && !route.multimodal()) {
            com.tcl.csot.zhiye.service.llm.LlmRoute vision = router.visionFor(route.account());
            if (vision != null) route = vision;
        }
        boolean allowImages = route.multimodal();
        ObjectNode body = Json.obj();
        body.put("model", route.model());
        body.put("stream", true);
        body.put("max_tokens", MAX_TOKENS);
        if (testBaseUrl == null && com.tcl.csot.zhiye.service.llm.LlmDiagnostics.supportsThinkingDisable(route)) {
            body.putObject("thinking").put("type", "disabled");
        } else {
            body.put("reasoning_effort", "low");
        }
        body.putObject("stream_options").put("include_usage", true);
        ArrayNode msgs = body.putArray("messages");
        if (memories != null) memories.learnFromPrompt(ws, c);
        String sysPrompt = (knowledge != null ? knowledge.buildBotSystemPrompt() : HelpPrompt.SYSTEM)
                + (memories != null ? memories.promptSection(ws) : "");
        msgs.addObject().put("role", "system").put("content", sysPrompt);
        // 上游要求对话以 user 开头
        int start = 0;
        while (start < ctx.size() && !"user".equals(ctx.get(start).role())) start++;
        boolean attachedAnyImage = false;
        for (int i = start; i < ctx.size(); i++) {
            var m = ctx.get(i);
            boolean withImages = allowImages && imageIndices.contains(i);
            if ("assistant".equals(m.role())) {
                String text = m.content() + ("stopped".equals(m.status()) ? "\n（回答被用户中途停止）" : "");
                msgs.addObject().put("role", "assistant").put("content", text);
            } else if (withImages) {
                ObjectNode u = msgs.addObject().put("role", "user");
                ArrayNode parts = u.putArray("content");
                int attached = 0;
                for (String id : m.assetIds()) {
                    String url = dataUrl(ws, id);
                    if (url == null) continue;
                    parts.addObject().put("type", "image_url").putObject("image_url").put("url", url);
                    attached++;
                    attachedAnyImage = true;
                }
                String text = m.content().isEmpty() ? "请看看这张截图。" : m.content();
                if (attached < m.assetIds().size()) text += "\n（有 " + (m.assetIds().size() - attached) + " 张图片无法读取）";
                parts.addObject().put("type", "text").put("text", text);
            } else {
                String text = m.content();
                if (!m.assetIds().isEmpty()) {
                    String note = !allowImages && i >= ctx.size() - IMAGE_WINDOW
                            ? "（附了 " + m.assetIds().size() + " 张截图；当前模型不支持图片识别）"
                            : "（附了 " + m.assetIds().size() + " 张截图）";
                    text = (text.isEmpty() ? "" : text + "\n") + note;
                }
                msgs.addObject().put("role", "user").put("content", text);
            }
        }
        Instant startedAt = remoteStop != null ? remoteStop.clearAndMarkStart("help:" + conversationId) : Instant.now();
        Stream s = new Stream(ws, conversationId, startedAt);
        active.put(conversationId, s);
        boolean currentImageOnly = c.isEmpty() && !ids.isEmpty();
        return new Prepared(s, view(ws, userMsg), title, Json.write(body).getBytes(StandardCharsets.UTF_8), route,
                attachedAnyImage, currentImageOnly);
    }

    public record Prepared(Stream stream, Map<String, Object> userMessage, String title, byte[] body,
                           com.tcl.csot.zhiye.service.llm.LlmRoute route, boolean hasImages, boolean imageOnly) {
        public Prepared(Stream stream, Map<String, Object> userMessage, String title, byte[] body,
                        com.tcl.csot.zhiye.service.llm.LlmRoute route) {
            this(stream, userMessage, title, body, route, false, false);
        }
    }

    /** SSE 输出 */
    public interface Sink {
        void event(String name, Object data) throws Exception;
        /** 保持连接（顺便发现客户端已断开） */
        void ping() throws Exception;
    }

    /** 一次回答的状态 */
    public static final class Stream {
        final String ws;
        final String conversationId;
        final Instant startedAt;
        private volatile boolean cancelled;
        private volatile InputStream in;

        Stream(String ws, String conversationId, Instant startedAt) {
            this.ws = ws;
            this.conversationId = conversationId;
            this.startedAt = startedAt;
        }

        public void cancel() {
            cancelled = true;
            InputStream s = in;
            if (s != null) try { s.close(); } catch (Exception ignored) { }
        }

        public boolean cancelled() { return cancelled; }
    }

    /** 在后台线程里调用上游并把增量写给客户端；最后保存助手消息（done / stopped / error） */
    public void run(Prepared p, Sink sink) {
        Stream s = p.stream();
        StringBuilder text = new StringBuilder();
        String error = null;
        com.tcl.csot.zhiye.service.llm.LlmRoute route = p.route();
        long t0 = System.currentTimeMillis();
        try {
            if (faults.llmError()) throw new java.io.IOException("注入的模型故障");
            if (s.cancelled()) throw new java.io.IOException("已停止");
            byte[] reqBytes = p.body();
            boolean imagesStripped = false;
            boolean lengthRetried = false;
            for (int attempt = 0; attempt < 3; attempt++) {
                JsonNode roundUsage = null;
                HttpResponse<InputStream> res = callUpstreamWithThinkingFallback(route, reqBytes);
                try (InputStream in = res.body()) {
                    s.in = in;
                    if (s.cancelled()) throw new java.io.IOException("已停止");
                    if (res.statusCode() >= 400) {
                        byte[] all = in.readAllBytes();
                        String raw = new String(all, StandardCharsets.UTF_8);
                        String scrubbed = com.tcl.csot.zhiye.service.llm.LlmDiagnostics.scrubErrorBody(raw, 1500);
                        // 1) 多模态 400 自动回退视觉模型；若无可用视觉模型则降级纯文本或给出诚实提示，避免截图消息静默无回复
                        if (p.hasImages() && !imagesStripped && res.statusCode() == 400
                                && com.tcl.csot.zhiye.service.llm.LlmDiagnostics.isVisionUnsupportedError(raw)) {
                            if (!route.local() && router != null && attempt == 0) {
                                com.tcl.csot.zhiye.service.llm.LlmRoute vision = router.visionFor(route.account(), Set.of(route.model()));
                                if (vision != null && !vision.model().equals(route.model())) {
                                    log.info("Pallas 助手：模型 {} 不支持图片，自动回退视觉模型 {}", route.model(), vision.model());
                                    route = vision;
                                    reqBytes = replaceModelInBody(reqBytes, route.model());
                                    continue;
                                }
                            }
                            recordHelpLog("WARN", "HELP_VISION_UNSUPPORTED", s.ws, 400, (int) (System.currentTimeMillis() - t0),
                                    "Pallas 助手模型不支持图片识别（" + route.model() + "）", scrubbed,
                                    Map.of("model", route.model(), "imageOnly", p.imageOnly()));
                            if (p.imageOnly()) {
                                String reply = "当前模型（`" + route.model() + "`）暂不支持直接识别截图。你可以把页面上的报错文字、所在页面和操作步骤发给我，我继续帮你排查～";
                                text.append(reply);
                                try { sink.event("delta", Map.of("text", reply)); } catch (Exception ignored) { }
                                error = null;
                                break;
                            }
                            imagesStripped = true;
                            reqBytes = stripImagesFromBody(reqBytes);
                            continue;
                        }
                        if ((res.statusCode() == 401 || com.tcl.csot.zhiye.service.llm.LlmDiagnostics.isModelUnavailable(res.statusCode(), raw))
                                && !route.local() && router != null) {
                            router.evict(route.account());
                        }
                        log.warn("Pallas 助手：上游模型返回 {}（model={}）：{}", res.statusCode(), route.model(),
                                scrubbed.length() > 300 ? scrubbed.substring(0, 300) : scrubbed);
                        recordHelpLog("ERROR", "HELP_UPSTREAM_ERROR", s.ws, res.statusCode(), (int) (System.currentTimeMillis() - t0),
                                "Pallas 助手上游报错 HTTP " + res.statusCode() + "（" + route.model() + "）", scrubbed,
                                Map.of("model", route.model(), "provider", route.provider(), "hasImages", p.hasImages()));
                        String code = com.tcl.csot.zhiye.client.KimiClient.codeFor(res.statusCode(), raw);
                        if ("PROVIDER_QUOTA".equals(code)) {
                            error = com.tcl.csot.zhiye.service.llm.QuotaText.exhausted(router.fivestar(), raw);
                        } else if ("PROVIDER_RATE_LIMIT".equals(code)) {
                            error = com.tcl.csot.zhiye.service.llm.QuotaText.rateLimited();
                        } else if (com.tcl.csot.zhiye.service.llm.LlmDiagnostics.isModelUnavailable(res.statusCode(), raw)) {
                            error = "当前所选模型（" + route.model() + "）暂未开通或已下线，请切换其他可用模型后重试。";
                        } else {
                            error = UPSTREAM_ERROR;
                        }
                        break;
                    }
                    BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                    String line;
                    long lastPing = System.currentTimeMillis();
                    long lastStopCheck = 0L;
                    boolean sawDone = false;
                    String finishReason = "";
                    String streamErr = null;
                    int thinkingLen = 0;
                    Set<String> deltaKeys = new TreeSet<>();
                    while (!s.cancelled() && (line = r.readLine()) != null) {
                        long nowMs = System.currentTimeMillis();
                        if (remoteStop != null && nowMs - lastStopCheck >= 250L) {
                            lastStopCheck = nowMs;
                            if (remoteStop.isStopped("help:" + s.conversationId, s.startedAt)) {
                                s.cancel();
                                break;
                            }
                        }
                        line = line.trim();
                        if (!line.startsWith("data:")) continue;
                        String data = line.substring(5).trim();
                        if (data.equals("[DONE]")) { sawDone = true; break; }
                        if (data.isEmpty()) continue;
                        JsonNode n;
                        try { n = Json.M.readTree(data); } catch (Exception e) { continue; }
                        JsonNode errNode = n.get("error");
                        if (errNode != null && !errNode.isNull()) {
                            streamErr = errNode.isTextual() ? errNode.asText() : errNode.path("message").asText(errNode.toString());
                            break;
                        }
                        JsonNode u = UsageService.findUsage(n);
                        if (u != null) roundUsage = u;
                        JsonNode choice0 = n.path("choices").path(0);
                        String fr = choice0.path("finish_reason").asText("");
                        if (!fr.isEmpty() && !"null".equals(fr)) finishReason = fr;
                        JsonNode delta = choice0.path("delta");
                        if (delta != null && delta.isObject() && deltaKeys.size() < 16) {
                            delta.fieldNames().forEachRemaining(k -> {
                                if (deltaKeys.size() < 16 && !delta.path(k).isNull()) deltaKeys.add(k);
                            });
                        }
                        String th = com.tcl.csot.zhiye.service.llm.LlmDiagnostics.extractDeltaThinking(delta);
                        if (!th.isEmpty()) thinkingLen += th.length();
                        String piece = com.tcl.csot.zhiye.service.llm.LlmDiagnostics.extractDeltaText(delta.get("content"));
                        if (!piece.isEmpty()) {
                            if (text.length() == 0 && piece.isBlank()) continue;
                            text.append(piece);
                            try { sink.event("delta", Map.of("text", piece)); } catch (Exception e) { s.cancel(); break; }
                            lastPing = System.currentTimeMillis();
                        } else if (System.currentTimeMillis() - lastPing > 1000) {
                            // 推理阶段没有正文：定期发注释，及时发现客户端断开
                            try { sink.ping(); } catch (Exception e) { s.cancel(); break; }
                            lastPing = System.currentTimeMillis();
                        }
                    }
                    if (!s.cancelled() && streamErr != null) {
                        recordHelpLog("ERROR", "HELP_STREAM_ERROR", s.ws, 502, (int) (System.currentTimeMillis() - t0),
                                "Pallas 助手流内报错（" + route.model() + "）", streamErr,
                                Map.of("model", route.model(), "partialLen", text.length()));
                        error = UPSTREAM_ERROR;
                        break;
                    }
                    if (!s.cancelled() && text.toString().isBlank()) {
                        if (!lengthRetried && ("length".equalsIgnoreCase(finishReason) || thinkingLen > 0)) {
                            lengthRetried = true;
                            reqBytes = bumpMaxTokensInBody(reqBytes, MAX_TOKENS * 2);
                            log.warn("Pallas 助手首轮空正文（finish={}, thinkingLen={}），提升 max_tokens 重试一次", finishReason, thinkingLen);
                            continue;
                        }
                        String diag = "finish_reason=" + finishReason + ", thinkingLen=" + thinkingLen
                                + ", sawDone=" + sawDone + ", deltaKeys=[" + String.join(",", deltaKeys) + "]";
                        recordHelpLog("ERROR", "HELP_EMPTY_ANSWER", s.ws, 200, (int) (System.currentTimeMillis() - t0),
                                "Pallas 助手返回空正文（" + route.model() + "）", diag,
                                Map.of("model", route.model(), "hasImages", p.hasImages()));
                        error = UPSTREAM_ERROR;
                    } else if (!s.cancelled() && !sawDone && finishReason.isEmpty()) {
                        recordHelpLog("WARN", "HELP_STREAM_EOF_PARTIAL", s.ws, 200, (int) (System.currentTimeMillis() - t0),
                                "Pallas 助手响应提前断流（保留已生成正文）", "partialLen=" + text.length(),
                                Map.of("model", route.model()));
                        error = "回答在生成过程中连接中断，以上内容可能不完整，请重试。";
                    }
                    break;
                } finally {
                    if (roundUsage != null) {
                        try { usage.record(null, s.ws, null, s.conversationId, null, "help", route.provider(), route.model(), roundUsage); } catch (Exception ignored) { }
                    }
                }
            }
        } catch (Exception e) {
            if (!s.cancelled()) {
                log.warn("Pallas 助手：调用模型失败：{}", e.toString());
                recordHelpLog("ERROR", "HELP_STREAM_FAILED", s.ws, 502, (int) (System.currentTimeMillis() - t0),
                        "Pallas 助手调用异常：" + e.getMessage(), e.toString(),
                        Map.of("model", route.model(), "hasImages", p.hasImages()));
                error = UPSTREAM_ERROR;
            }
        } finally {
            active.remove(s.conversationId, s);
        }
        String status = s.cancelled() ? "stopped" : error != null ? "error" : "done";
        HelpRepository.Message saved = null;
        try {
            if (repo.find(s.ws, s.conversationId).isPresent() && (!"error".equals(status) || !text.toString().isBlank())) {
                saved = repo.addMessage(s.conversationId, "assistant", text.toString(), List.of(), status);
                repo.touch(s.conversationId);
            }
        } catch (Exception e) {
            log.warn("Pallas 助手：保存回答失败：{}", e.toString());
        }
        try {
            if ("error".equals(status)) sink.event("error", Map.of("message", error));
            else {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("messageId", saved == null ? null : saved.id());
                d.put("status", status);
                d.put("title", p.title());
                sink.event("done", d);
            }
        } catch (Exception ignored) { /* 客户端已断开 */ }
    }

    private HttpResponse<InputStream> callUpstreamWithThinkingFallback(com.tcl.csot.zhiye.service.llm.LlmRoute route, byte[] body) throws Exception {
        HttpResponse<InputStream> res = callUpstream(route, body);
        if (testBaseUrl == null && (res.statusCode() == 400 || res.statusCode() == 422)) {
            JsonNode tree = null;
            try { tree = Json.M.readTree(body); } catch (Exception ignored) { }
            if (tree instanceof ObjectNode obj && obj.has("thinking")) {
                byte[] errBytes;
                try (InputStream ignored = res.body()) { errBytes = ignored.readAllBytes(); }
                String errRaw = new String(errBytes, StandardCharsets.UTF_8);
                if (!com.tcl.csot.zhiye.service.llm.LlmDiagnostics.isVisionUnsupportedError(errRaw)) {
                    obj.remove("thinking");
                    obj.put("reasoning_effort", "low");
                    return callUpstream(route, Json.write(obj).getBytes(StandardCharsets.UTF_8));
                }
                return new BufferedErrorResponse(res, errBytes);
            }
        }
        return res;
    }

    private static byte[] replaceModelInBody(byte[] body, String model) {
        try {
            if (Json.M.readTree(body) instanceof ObjectNode obj) {
                obj.put("model", model);
                return Json.write(obj).getBytes(StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) { }
        return body;
    }

    private static byte[] bumpMaxTokensInBody(byte[] body, int nextMax) {
        try {
            if (Json.M.readTree(body) instanceof ObjectNode obj) {
                obj.put("max_tokens", nextMax);
                return Json.write(obj).getBytes(StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) { }
        return body;
    }

    private static byte[] stripImagesFromBody(byte[] body) {
        try {
            if (Json.M.readTree(body) instanceof ObjectNode obj && obj.get("messages") instanceof ArrayNode msgs) {
                for (JsonNode m : msgs) {
                    if (!(m instanceof ObjectNode mo) || !(mo.get("content") instanceof ArrayNode parts)) continue;
                    StringBuilder sb = new StringBuilder();
                    int imgCount = 0;
                    for (JsonNode pt : parts) {
                        if ("image_url".equals(pt.path("type").asText())) imgCount++;
                        else if ("text".equals(pt.path("type").asText())) {
                            if (sb.length() > 0) sb.append('\n');
                            sb.append(pt.path("text").asText(""));
                        }
                    }
                    if (imgCount > 0) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append("（附了 ").append(imgCount).append(" 张截图；当前模型不支持图片识别，请在回答开头先简短说明无法查看截图，再基于文字内容尽力回答）");
                        mo.put("content", sb.toString());
                    }
                }
                return Json.write(obj).getBytes(StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) { }
        return body;
    }

    private void recordHelpLog(String level, String action, String ws, Integer status, Integer durMs,
                               String summary, String detail, Map<String, Object> meta) {
        if (platformLogs == null) return;
        try {
            if ("WARN".equals(level)) platformLogs.warn("help_assistant", action, ws, null, null, null, status, durMs, summary, detail, meta);
            else platformLogs.error("help_assistant", action, ws, null, null, null, status, durMs, summary, detail, meta);
        } catch (Exception ignored) { }
    }

    private static final class BufferedErrorResponse implements HttpResponse<InputStream> {
        private final HttpResponse<InputStream> delegate;
        private final byte[] bytes;
        BufferedErrorResponse(HttpResponse<InputStream> delegate, byte[] bytes) { this.delegate = delegate; this.bytes = bytes; }
        @Override public int statusCode() { return delegate.statusCode(); }
        @Override public java.net.http.HttpRequest request() { return delegate.request(); }
        @Override public Optional<HttpResponse<InputStream>> previousResponse() { return delegate.previousResponse(); }
        @Override public java.net.http.HttpHeaders headers() { return delegate.headers(); }
        @Override public InputStream body() { return new java.io.ByteArrayInputStream(bytes); }
        @Override public Optional<javax.net.ssl.SSLSession> sslSession() { return delegate.sslSession(); }
        @Override public java.net.URI uri() { return delegate.uri(); }
        @Override public java.net.http.HttpClient.Version version() { return delegate.version(); }
    }

    private HttpResponse<InputStream> callUpstream(com.tcl.csot.zhiye.service.llm.LlmRoute route, byte[] body) throws Exception {
        String base = testBaseUrl;
        if (base == null) return upstream.send(route, "POST", "/chat/completions", body);
        return testHttp.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/chat/completions"))
                .header("Content-Type", "application/json").POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(body)).build(),
                HttpResponse.BodyHandlers.ofInputStream());
    }

    // ---------- 问题上报 ----------
    public Map<String, Object> feedback(String ws, String rawContent, List<String> rawAssetIds, String conversationId) {
        String c = content(rawContent, true);
        List<String> ids = assetIds(ws, rawAssetIds);
        if (c.isEmpty() && ids.isEmpty()) throw ApiException.validation("请描述遇到的问题");
        if (conversationId != null && !conversationId.isBlank()) get(ws, conversationId);
        else conversationId = null;
        String id = repo.addFeedback(ws, conversationId, c, ids);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        String reply = "已记录你的反馈，编号 **" + id + "**。谢谢你帮 Pallas 变得更好～";
        out.put("reply", reply);
        if (conversationId != null) {
            var u = repo.addMessage(conversationId, "user", "【问题上报】" + c, ids, "feedback");
            var a = repo.addMessage(conversationId, "assistant", reply, List.of(), "feedback");
            repo.titleIfDefault(conversationId, title("问题上报：" + c));
            repo.touch(conversationId);
            out.put("messages", List.of(view(ws, u), view(ws, a)));
        }
        return out;
    }
}
