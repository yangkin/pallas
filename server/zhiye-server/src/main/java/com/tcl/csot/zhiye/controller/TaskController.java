package com.tcl.csot.zhiye.controller;

import com.tcl.csot.zhiye.util.Threads;

import com.tcl.csot.zhiye.entity.TaskRow;
import com.tcl.csot.zhiye.repository.TaskEventRepository;
import com.tcl.csot.zhiye.service.task.TaskEvents;
import com.tcl.csot.zhiye.service.task.TaskService;
import com.tcl.csot.zhiye.service.task.TaskSignals;

import com.tcl.csot.zhiye.service.app.Views;
import com.tcl.csot.zhiye.util.CurrentPrincipal;
import com.tcl.csot.zhiye.util.Db;
import com.tcl.csot.zhiye.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.exception.ApiException;
import org.springframework.http.ResponseEntity;

import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@RestController
@Profile("api")
@RequestMapping("/api/tasks")
public class TaskController {
    private static final Logger log = LoggerFactory.getLogger(TaskController.class);

    private final TaskService tasks;
    private final TaskEventRepository eventRepo;
    private final TaskEvents events;
    private final Views views;
    private final CurrentPrincipal principal;
    private final java.util.function.Function<String, String> appName;

    private final TaskSignals signals;
    private final com.tcl.csot.zhiye.repository.MessageRepository messages;
    private final com.tcl.csot.zhiye.config.ZhiyeProperties props;
    private final com.tcl.csot.zhiye.repository.TaskRepository taskRepo;
    private final com.tcl.csot.zhiye.storage.ObjectStore store;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.cloud.CloudService cloud;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.cloud.AccessService access;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.cloud.AppStorageService appStorage;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.source.DataSourceService dataSources;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.assistant.AppAssistantConfigService assistantConfigs;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.assistant.AppAssistantService appAssistantService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.task.TaskQueueService taskQueue;

    public TaskController(TaskService tasks, TaskEventRepository eventRepo, TaskEvents events, Views views, CurrentPrincipal principal,
                          com.tcl.csot.zhiye.repository.AppRepository apps, TaskSignals signals, com.tcl.csot.zhiye.repository.MessageRepository messages,
                          com.tcl.csot.zhiye.config.ZhiyeProperties props, com.tcl.csot.zhiye.repository.TaskRepository taskRepo,
                          com.tcl.csot.zhiye.storage.ObjectStore store) {
        this.taskRepo = taskRepo;
        this.store = store;
        this.signals = signals;
        this.messages = messages;
        this.props = props;
        this.tasks = tasks;
        this.eventRepo = eventRepo;
        this.events = events;
        this.views = views;
        this.principal = principal;
        this.appName = id -> apps.findById(id).map(com.tcl.csot.zhiye.entity.AppRow::name).orElse("");
    }

    /** 当前工作空间进行中的任务（每人同时只有 1 个），没有时返回 null */
    @GetMapping("/active")
    public Map<String, Object> active() {
        return tasks.activeInWorkspace(principal.workspaceId()).map(t -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("task", views.task(t));
            m.put("appId", t.appId());
            m.put("appName", appName.apply(t.appId()));
            return m;
        }).orElse(null);
    }

    /** 工具结果的完整详情（SSE 补发时省略的 detail） */
    @GetMapping("/{id}/events/{seq}/detail")
    public Map<String, Object> detail(@PathVariable String id, @PathVariable int seq) {
        TaskRow t = tasks.get(principal.workspaceId(), id);
        var e = eventRepo.get(t.id(), seq).filter(x -> x.payload() != null && (x.payload().has("detail") || "thinking".equals(x.type())))
                .orElseThrow(() -> ApiException.notFound("详情"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("seq", seq);
        m.put("type", e.type());
        if ("thinking".equals(e.type())) {
            m.put("detail", e.payload().path("text").asText(""));
            if (e.payload().has("durationMs")) m.put("durationMs", e.payload().get("durationMs"));
        } else m.put("detail", e.payload().get("detail"));
        m.put("detailTruncated", e.payload().path("detailTruncated").asBoolean(false));
        return m;
    }

    private static final java.util.regex.Pattern SHOT_ID_RE = java.util.regex.Pattern.compile("^[a-zA-Z0-9_-]{4,48}$");

    /** 任务自查截图真实图片（由 screenshot / verify_app 落盘至 ObjectStore，时间线直接展示图片而非纯文字） */
    @GetMapping("/{id}/shots/{shotId}")
    public ResponseEntity<byte[]> screenshot(@PathVariable String id, @PathVariable String shotId) throws Exception {
        TaskRow t = tasks.get(principal.workspaceId(), id);
        if (shotId == null || !SHOT_ID_RE.matcher(shotId).matches()) throw ApiException.notFound("截图");
        byte[] data = store.getBytes("task-shots/" + t.id() + "/" + shotId + ".jpg")
                .orElseThrow(() -> ApiException.notFound("截图"));
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .header("Cache-Control", "private, max-age=86400")
                .body(data);
    }

    /**
     * 方案 A 实时草稿预览（任务执行期间生效，采用随机任务令牌鉴权，兼容无 allow-same-origin 沙箱 iframe，任务结束立即失效）。
     */
    @GetMapping(value = {"/{id}/draft-preview/{token}", "/{id}/draft-preview/{token}/", "/{id}/draft-preview/{token}/**"})
    public ResponseEntity<byte[]> draftPreview(@PathVariable String id, @PathVariable String token,
                                               jakarta.servlet.http.HttpServletRequest req) throws Exception {
        TaskSignals.DraftPreview dp = resolveDraftPreview(id, token);
        if (dp == null || !Files.isDirectory(dp.workspace())) {
            return ResponseEntity.notFound().build();
        }
        String rawUri = req.getRequestURI();
        if (rawUri != null && (rawUri.contains("..") || rawUri.toLowerCase(Locale.ROOT).contains("%2e"))) {
            return ResponseEntity.status(403).build();
        }
        String uri;
        try {
            uri = com.tcl.csot.zhiye.util.RequestPaths.canonicalPath(req);
        } catch (IllegalArgumentException badEscape) {
            return ResponseEntity.badRequest().build();
        }
        String base = "/api/tasks/" + id + "/draft-preview/" + token;
        if (uri.equals(base)) {
            String qs = req.getQueryString();
            return ResponseEntity.status(302)
                    .header("Location", base + "/" + (qs != null && !qs.isBlank() ? "?" + qs : ""))
                    .header("Access-Control-Allow-Origin", "*")
                    .build();
        }
        String rel = uri.startsWith(base + "/") ? uri.substring(base.length() + 1) : "";
        if (rel.isEmpty() || rel.endsWith("/")) rel = rel + "index.html";

        Path root = resolveDraftPreviewRoot(dp);
        if (root == null) return ResponseEntity.notFound().build();
        for (String seg : rel.split("/")) {
            if (seg.equals("..") || LIVE_SKIP.contains(seg) || seg.toLowerCase(Locale.ROOT).startsWith(".env")) {
                return ResponseEntity.status(403).build();
            }
        }
        Path target = root.resolve(rel).normalize();
        Path realRoot = root.toRealPath();
        if (!Files.isRegularFile(target)) {
            return ResponseEntity.notFound().build();
        }
        Path realTarget = target.toRealPath();
        if (!realTarget.startsWith(realRoot)) {
            return ResponseEntity.status(403).build();
        }
        byte[] body = Files.readAllBytes(realTarget);
        String lowerRel = rel.toLowerCase(Locale.ROOT);
        if (lowerRel.endsWith(".html") || lowerRel.endsWith(".htm")) {
            body = injectDraftCloudSdkIfNeeded(id, realRoot, body);
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(draftMime(rel)))
                .header("Cache-Control", "no-store")
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "sandbox allow-scripts allow-forms allow-popups allow-downloads allow-modals")
                .header("Access-Control-Allow-Origin", "*")
                .header("Cross-Origin-Resource-Policy", "cross-origin")
                .body(body);
    }

    /** 实时草稿预览 HTML 自动注入 window.__ZHIYE_CLOUD__ 与预览 SDK，避免云服务/AI/云函数应用在草稿预览报 window.zhiye is undefined。 */
    private byte[] injectDraftCloudSdkIfNeeded(String taskId, Path realRoot, byte[] body) {
        if (cloud == null || body == null || body.length == 0) return body;
        TaskRow task = taskRepo.findById(taskId).orElse(null);
        if (task == null || task.appId() == null || task.appId().isBlank()) return body;
        String appId = task.appId();
        boolean cloudOn = cloud.isOn(appId);
        boolean storageOn = appStorage != null && appStorage.isOn(appId);
        boolean hasSources = dataSources != null && dataSources.hasBindings(appId);
        Map<String, Object> astCfg = null;
        if (assistantConfigs != null) {
            try {
                var cfg = assistantConfigs.runtimeConfigFresh(appId);
                if (cfg.enabled()) {
                    boolean hasFeishu = appAssistantService != null && appAssistantService.hasFeishuPushTarget(appId, cfg);
                    astCfg = cfg.clientView(hasFeishu);
                }
            } catch (Exception ignored) { }
        }
        if (!cloudOn && !storageOn && !hasSources && astCfg == null && !draftUsesZhiyeSdk(realRoot, body)) {
            return body;
        }
        String html = new String(body, java.nio.charset.StandardCharsets.UTF_8);
        if (html.contains("window.__ZHIYE_CLOUD__")) return body;
        String base = props.publicBaseUrl().replaceAll("/+$", "");
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("appId", appId);
        cfg.put("api", base + "/cloud/" + appId);
        cfg.put("token", cloud.mint(appId, 1800, "admin"));
        cfg.put("cloud", cloudOn);
        cfg.put("storage", storageOn);
        cfg.put("preview", "admin");
        if (access != null) {
            cfg.put("user", access.previewWho(appId, "admin").view());
        }
        if (astCfg != null) cfg.put("assistant", astCfg);
        String script = "<script>window.__ZHIYE_CLOUD__=" + com.tcl.csot.zhiye.filter.SiteFilter.safeInlineJson(cfg) + ";</script>"
                + "<script src=\"" + base + "/cloud/sdk.js\"></script>"
                + (astCfg != null ? "<script src=\"" + base + "/cloud/assistant.js\" defer></script>" : "");
        return injectScriptIntoHtml(html, script).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static boolean draftUsesZhiyeSdk(Path realRoot, byte[] htmlBytes) {
        String html = new String(htmlBytes, java.nio.charset.StandardCharsets.UTF_8);
        if (containsZhiyeSdkToken(html)) return true;
        if (realRoot == null || !Files.isDirectory(realRoot)) return false;
        long budget = 2L * 1024 * 1024;
        for (Path dir : List.of(realRoot, realRoot.resolve("assets"))) {
            if (!Files.isDirectory(dir)) continue;
            try (var stream = Files.list(dir)) {
                for (Path p : stream.toList()) {
                    if (!Files.isRegularFile(p)) continue;
                    String fn = p.getFileName().toString().toLowerCase(Locale.ROOT);
                    if (!fn.endsWith(".js") && !fn.endsWith(".mjs")) continue;
                    long sz = Files.size(p);
                    if (sz <= 0 || sz > budget) continue;
                    budget -= sz;
                    String js = Files.readString(p, java.nio.charset.StandardCharsets.UTF_8);
                    if (containsZhiyeSdkToken(js)) return true;
                }
            } catch (Exception ignored) { }
        }
        return false;
    }

    static boolean containsZhiyeSdkToken(String text) {
        if (text == null || text.isEmpty()) return false;
        return text.contains("zhiye.ai") || text.contains("zhiye.db") || text.contains("zhiye.fn")
                || text.contains("zhiye.storage") || text.contains("zhiye.source")
                || text.contains("zhiye.feishu") || text.contains("zhiye.bitable")
                || text.contains("zhiye.cloud") || text.contains("zhiye.auth")
                || text.contains("zhiye.assistant");
    }

    private static final java.util.regex.Pattern BODY_OPEN_RE = java.util.regex.Pattern.compile("(?i)<body(?:\\s[^>]*)?>");
    private static final java.util.regex.Pattern SCRIPT_OPEN_RE = java.util.regex.Pattern.compile("(?i)<script(?:\\s|>|/)");

    static String injectScriptIntoHtml(String html, String script) {
        String lower = html.toLowerCase(Locale.ROOT);
        int headClose = lower.indexOf("</head>");
        if (headClose >= 0) {
            return html.substring(0, headClose) + script + html.substring(headClose);
        }
        var scriptMatcher = SCRIPT_OPEN_RE.matcher(html);
        int firstScript = scriptMatcher.find() ? scriptMatcher.start() : -1;
        var bodyMatcher = BODY_OPEN_RE.matcher(html);
        if (bodyMatcher.find()) {
            if (firstScript >= 0 && firstScript < bodyMatcher.start()) {
                return html.substring(0, firstScript) + script + html.substring(firstScript);
            }
            return html.substring(0, bodyMatcher.end()) + script + html.substring(bodyMatcher.end());
        }
        if (firstScript >= 0) {
            return html.substring(0, firstScript) + script + html.substring(firstScript);
        }
        return script + html;
    }

    /** 兼容多副本 API：优先查本机内存，未命中时通过共享 PVC 的 draft-previews/{taskId}.meta 与数据库任务非终态校验 */
    private TaskSignals.DraftPreview resolveDraftPreview(String id, String token) {
        TaskSignals.DraftPreview local = signals.draftPreview(id, token);
        if (local != null) return local;
        if (id == null || token == null || token.isBlank() || !id.matches("^[A-Za-z0-9_-]{1,64}$")) return null;
        TaskRow row = taskRepo.findById(id).orElse(null);
        if (row == null || row.terminal()) return null;
        Path meta = props.runtimePath().resolve("draft-previews").resolve(id + ".meta");
        if (!Files.isRegularFile(meta)) return null;
        try {
            List<String> lines = Files.readAllLines(meta, java.nio.charset.StandardCharsets.UTF_8);
            if (lines.size() < 3) return null;
            byte[] expected = lines.get(0).trim().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] actual = token.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (!java.security.MessageDigest.isEqual(expected, actual)) return null;
            Path ws = Path.of(lines.get(2).trim());
            return new TaskSignals.DraftPreview(lines.get(0).trim(), lines.get(1).trim(), ws);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Path resolveDraftPreviewRoot(TaskSignals.DraftPreview dp) {
        if ("static".equals(dp.projectKind())) {
            return Files.isRegularFile(dp.workspace().resolve("index.html")) ? dp.workspace() : null;
        }
        // 在 .zhiye/dist-live / dist-preview / dist-shot 中挑选 index.html 最新修改的一份，避免旧 dist-live 遮蔽刚生成的 dist-preview
        Path newest = null;
        long newestMtime = Long.MIN_VALUE;
        for (String sub : List.of(".zhiye/dist-live", ".zhiye/dist-preview", ".zhiye/dist-shot")) {
            Path cand = dp.workspace().resolve(sub);
            Path idx = cand.resolve("index.html");
            if (!Files.isRegularFile(idx)) continue;
            try {
                long mt = Files.getLastModifiedTime(idx).toMillis();
                if (newest == null || mt > newestMtime) {
                    newest = cand;
                    newestMtime = mt;
                }
            } catch (Exception ignored) {
                if (newest == null) newest = cand;
            }
        }
        return newest;
    }

    private static String draftMime(String rel) {
        String p = rel.toLowerCase(Locale.ROOT);
        if (p.endsWith(".html") || p.endsWith(".htm")) return "text/html;charset=UTF-8";
        if (p.endsWith(".js") || p.endsWith(".mjs")) return "text/javascript;charset=UTF-8";
        if (p.endsWith(".css")) return "text/css;charset=UTF-8";
        if (p.endsWith(".json") || p.endsWith(".map")) return "application/json;charset=UTF-8";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".gif")) return "image/gif";
        if (p.endsWith(".webp")) return "image/webp";
        if (p.endsWith(".ico")) return "image/x-icon";
        if (p.endsWith(".woff2")) return "font/woff2";
        if (p.endsWith(".woff")) return "font/woff";
        if (p.endsWith(".ttf")) return "font/ttf";
        return "application/octet-stream";
    }

    /** 只读任务进度摘要：不触发 steer，也不入队待发送消息 */
    @GetMapping("/{id}/progress-summary")
    public Map<String, Object> progressSummary(@PathVariable String id) {
        TaskRow t = tasks.get(principal.workspaceId(), id);
        Map<String, Object> latestTool = null;
        var all = eventRepo.after(t.id(), 0);
        for (int i = all.size() - 1; i >= 0; i--) {
            var ev = all.get(i);
            if ("tool".equals(ev.type()) && ev.payload() != null) {
                String name = ev.payload().path("name").asText("");
                if ("todo_write".equals(name)) continue;
                latestTool = new LinkedHashMap<>();
                latestTool.put("name", name);
                latestTool.put("summary", ev.payload().path("summary").asText(name));
                latestTool.put("state", ev.payload().path("state").asText(""));
                if (ev.payload().has("ok")) latestTool.put("ok", ev.payload().path("ok").asBoolean(true));
                latestTool.put("createdAt", Db.iso(ev.createdAt()));
                break;
            }
        }
        int totalTodos = 0;
        int doneTodos = 0;
        String activeTodo = null;
        if (t.todos() != null && t.todos().isArray()) {
            for (JsonNode td : t.todos()) {
                totalTodos++;
                String st = td.path("status").asText("");
                if ("completed".equals(st)) doneTodos++;
                else if (activeTodo == null && "in_progress".equals(st)) activeTodo = td.path("content").asText("");
            }
        }
        String phase = (t.phaseLabel() == null || t.phaseLabel().isBlank()) ? t.status() : t.phaseLabel();
        StringBuilder sb = new StringBuilder();
        sb.append("当前状态：").append(phase).append("（").append(t.progress()).append("%）");
        if (totalTodos > 0) {
            sb.append("；待办 ").append(doneTodos).append('/').append(totalTodos).append(" 已完成");
            if (activeTodo != null && !activeTodo.isBlank()) sb.append("（进行中：").append(activeTodo).append('）');
        }
        if (latestTool != null) {
            sb.append("；最近步骤：").append(latestTool.get("summary"));
        }
        Map<String, Object> queueInfo = tasks.queueInfo(t);
        if (queueInfo != null) {
            sb.append("；当前排队第 ").append(queueInfo.get("queuePosition")).append('/')
                    .append(queueInfo.get("queueDepth")).append(" 位（预计等待约 ")
                    .append(queueInfo.get("estimatedWaitMinutes")).append(" 分钟）");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", t.id());
        out.put("status", t.status());
        out.put("phaseLabel", phase);
        out.put("progress", t.progress());
        out.put("todos", t.todos() != null && t.todos().isArray() ? t.todos() : List.of());
        if (latestTool != null) out.put("latestTool", latestTool);
        if (queueInfo != null) {
            out.put("queuePosition", queueInfo.get("queuePosition"));
            out.put("queueDepth", queueInfo.get("queueDepth"));
            out.put("estimatedWaitMinutes", queueInfo.get("estimatedWaitMinutes"));
        }
        out.put("summary", sb.toString());
        return out;
    }

    /** 对话中途补充要求：两阶段真实投递状态（先返回 received「已收到」+ steerId，待 runner 实际调用 session.steer 后通过 steer_applied SSE 转为 applied_current_turn「已用于本轮」；校验/保存期返回 queued_next_round；终态或不可插话返回 409） */
    @PostMapping("/{id}/steer")
    public Map<String, Object> steer(@PathVariable String id, @RequestBody JsonNode body) {
        String ws = principal.workspaceId();
        TaskRow t = tasks.get(ws, id);
        String text = body == null ? "" : body.path("text").asText(body.path("content").asText("")).trim();
        if (text.isEmpty()) throw ApiException.validation("请输入要补充的内容");
        if (text.length() > 2000) throw ApiException.validation("补充内容最多 2000 字");
        if (!Set.of("generate", "modify").contains(t.type()) || t.terminal() || "CANCELLING".equals(t.status()))
            throw ApiException.conflict("NOT_STEERABLE", "现在不能补充要求：只有 AI 正在编写时才可以");

        // 已进入校验/保存阶段：直接转入下一轮队列，并如实返回 queued_next_round
        if (Set.of("VERIFYING", "COMMITTING").contains(t.status())) {
            return queueSteerForNextRound(ws, t, text, body);
        }
        if (!"RUNNING".equals(t.status())) {
            throw ApiException.conflict("NOT_STEERABLE", "现在不能补充要求：AI 尚未进入编写阶段（正在准备或排队）");
        }

        String steerId = com.tcl.csot.zhiye.util.Ids.newId("str");
        boolean local = signals.isLocal(t.id());
        boolean ok;
        try {
            // 本地执行中：发送到活跃 runner 控制通道；跨实例执行中：经数据库 task_signal 转交
            // 两者在 runner 真实完成 session.steer 前均严格返回 received（已收到），绝不提前宣称已用于本轮
            ok = local
                    ? signals.steer(t.id(), text, steerId)
                    : taskRepo.postSignal(t.id(), "steer", null,
                            com.tcl.csot.zhiye.util.Json.obj().put("text", text).put("steerId", steerId));
        } catch (UnsupportedOperationException | IllegalStateException e) {
            throw ApiException.conflict("NOT_STEERABLE", "现在不能补充要求：" + e.getMessage());
        }
        if (!ok) {
            TaskRow latest = tasks.get(ws, id);
            if (taskQueue != null && Set.of("VERIFYING", "COMMITTING").contains(latest.status())) {
                return queueSteerForNextRound(ws, latest, text, body);
            }
            throw ApiException.conflict("NOT_STEERABLE", "现在不能补充要求：AI 不在编写阶段（正在准备、校验或保存）");
        }
        String deliveryStatus = TaskSignals.STEER_RECEIVED;
        String deliveryLabel = TaskSignals.steerDeliveryLabel(deliveryStatus);
        String deliveryDetail = TaskSignals.STEER_RECEIVED_DETAIL;
        var msg = messages.insertSteer(t.appId(), t.id(), text);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("steerId", steerId);
        ev.put("text", text);
        ev.put("messageId", msg.id());
        ev.put("deliveryStatus", deliveryStatus);
        ev.put("deliveryLabel", deliveryLabel);
        ev.put("deliveryDetail", deliveryDetail);
        events.emit(t.id(), "steer", ev);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("steerId", steerId);
        out.put("message", views.message(msg));
        out.put("task", views.task(tasks.get(ws, id)));
        out.put("deliveryStatus", deliveryStatus);
        out.put("deliveryLabel", deliveryLabel);
        out.put("deliveryDetail", deliveryDetail);
        return out;
    }

    private Map<String, Object> queueSteerForNextRound(String ws, TaskRow t, String text, JsonNode rawOptions) {
        if (taskQueue == null) {
            throw ApiException.conflict("NOT_STEERABLE", "现在不能补充要求：AI 不在编写阶段（正在校验或保存）");
        }
        Map<String, Object> queuedItem = taskQueue.enqueue(ws, t.id(), text, false, rawOptions);
        Object qid = queuedItem == null ? null : queuedItem.get("id");
        boolean persisted = qid != null && !String.valueOf(qid).isBlank();
        String deliveryStatus = persisted ? TaskSignals.STEER_QUEUED_NEXT_ROUND : TaskSignals.STEER_NOT_APPLIED;
        String deliveryLabel = TaskSignals.steerDeliveryLabel(deliveryStatus);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("text", text);
        if (persisted) ev.put("queuedId", String.valueOf(qid));
        ev.put("queued", persisted);
        ev.put("deliveryStatus", deliveryStatus);
        ev.put("deliveryLabel", deliveryLabel);
        events.emit(t.id(), "steer", ev);
        Map<String, Object> out = new LinkedHashMap<>();
        if (persisted) {
            out.put("queued", queuedItem);
            out.put("queuedId", String.valueOf(qid));
        }
        out.put("queuedPersisted", persisted);
        out.put("task", views.task(tasks.get(ws, t.id())));
        out.put("deliveryStatus", deliveryStatus);
        out.put("deliveryLabel", deliveryLabel);
        return out;
    }

    /** 确认卡：用户对 agent 请求的操作（如启用云服务）做出选择 */
    @PostMapping("/{id}/confirm")
    public Map<String, Object> confirm(@PathVariable String id, @RequestBody JsonNode body) {
        TaskRow t = tasks.get(principal.workspaceId(), id);
        String confirmId = body == null ? "" : body.path("confirmId").asText("");
        boolean accept = body != null && body.path("accept").asBoolean(false);
        // 「继续」确认可以带一句话（用户在输入框里说的「继续，顺便把…」）
        String text = body == null ? "" : body.path("text").asText(body.path("content").asText("")).trim();
        if (text.length() > 3000) throw ApiException.validation("补充内容最多 3000 字");
        if (confirmId.isEmpty()) throw ApiException.validation("缺少 confirmId");
        boolean ok;
        try {
            String extra = text.isEmpty() ? null : text;
            // 任务在另一个实例里跑：确认卡确实还在等，就经数据库转过去；同一张卡只转一次
            ok = !t.terminal() && (signals.isLocal(t.id()) ? signals.confirm(t.id(), confirmId, accept, extra)
                    : taskRepo.confirmPending(t.id(), confirmId) && taskRepo.postSignal(t.id(), "confirm", "confirm:" + confirmId,
                            com.tcl.csot.zhiye.util.Json.obj().put("confirmId", confirmId).put("accept", accept).put("text", extra)));
        } catch (UnsupportedOperationException | IllegalStateException e) {
            throw ApiException.conflict("CONFIRM_EXPIRED", "这个确认已经失效：" + e.getMessage());
        }
        if (!ok) throw ApiException.ofKey(org.springframework.http.HttpStatus.CONFLICT, "CONFIRM_EXPIRED", "zhiye.error.confirm-expired", "这个确认已经失效（任务已结束或已经选过）");
        // 随「继续」说的话记成补充要求，对话和进度里都能看到
        if (accept && !text.isEmpty()) {
            String steerId = com.tcl.csot.zhiye.util.Ids.newId("str");
            var msg = messages.insertSteer(t.appId(), t.id(), text);
            String ds = TaskSignals.STEER_RECEIVED;
            events.emit(t.id(), "steer", Map.of("steerId", steerId, "text", text, "messageId", msg.id(),
                    "deliveryStatus", ds, "deliveryLabel", TaskSignals.steerDeliveryLabel(ds),
                    "deliveryDetail", TaskSignals.STEER_RECEIVED_DETAIL));
        }
        return Map.of("ok", true, "accept", accept);
    }

    /** 任务进行中的工作区文件（代码页实时查看）；任务结束后 409，改用版本文件 */
    @GetMapping("/{id}/files")
    public List<Map<String, Object>> files(@PathVariable String id) throws Exception {
        Path root = liveWorkspace(id);
        List<Map<String, Object>> out = new ArrayList<>();
        if (root == null) return out;
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
                String n = dir.getFileName() == null ? "" : dir.getFileName().toString();
                if (!dir.equals(root) && LIVE_SKIP.contains(n)) return FileVisitResult.SKIP_SUBTREE;
                return out.size() >= 5000 ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                if (a.isRegularFile() && !LIVE_SKIP.contains(f.getFileName().toString()))
                    out.add(Map.of("path", root.relativize(f).toString().replace('\\', '/'), "size", a.size()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path f, java.io.IOException e) { return FileVisitResult.CONTINUE; }
        });
        out.sort(Comparator.comparing(m -> (String) m.get("path")));
        return out;
    }

    @GetMapping("/{id}/file")
    public ResponseEntity<byte[]> file(@PathVariable String id, @RequestParam String path) throws Exception {
        String rel = com.tcl.csot.zhiye.service.app.AppService.validCodePath(path);
        Path root = liveWorkspace(id);
        if (root == null) throw ApiException.notFound("文件");
        for (String part : rel.split("/")) if (LIVE_SKIP.contains(part)) throw ApiException.validation("不能读取 " + part + " 下的文件");
        Path f = root.resolve(rel).normalize();
        if (!Files.isRegularFile(f) || !f.toRealPath().startsWith(root.toRealPath())) throw ApiException.notFound("文件");
        if (Files.size(f) > (2 << 20)) throw ApiException.validation("文件太大，暂时无法查看");
        return ResponseEntity.ok().contentType(new MediaType("text", "plain", java.nio.charset.StandardCharsets.UTF_8))
                .header("Cache-Control", "no-store").body(Files.readAllBytes(f));
    }

    static final Set<String> LIVE_SKIP = Set.of(".git", "node_modules", ".zhiye", ".DS_Store");

    private Path liveWorkspace(String id) {
        TaskRow t = tasks.get(principal.workspaceId(), id);
        if (!t.active()) throw ApiException.conflict("TASK_FINISHED", "任务已结束，请查看版本中的文件");
        Path p = signals.workspace(t.id());
        if (p == null) p = props.runtimePath().resolve("workspaces/" + t.id());
        return Files.isDirectory(p) ? p : null;
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable String id) { return views.task(tasks.get(principal.workspaceId(), id)); }

    @PostMapping("/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable String id) { return views.task(tasks.cancel(principal.workspaceId(), id)); }

    @PostMapping("/{id}/resume")
    public Map<String, Object> resume(@PathVariable String id,
                                      @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                      @RequestBody(required = false) JsonNode body) {
        String note = body == null ? null : body.path("content").asText(body.path("note").asText("")).trim();
        if (note != null && note.length() > 2000) throw ApiException.validation("补充内容最多 2000 字");
        String userMessage = body == null ? null : body.path("userMessage").asText("").trim();
        if (userMessage != null && userMessage.length() > 2000) throw ApiException.validation("补充内容最多 2000 字");
        List<String> assetIds = com.tcl.csot.zhiye.service.chat.AskService.assetIds(body);
        return views.task(tasks.resume(principal.workspaceId(), id, key, note, assetIds, userMessage));
    }

    @PostMapping("/{id}/discard")
    public Map<String, Object> discard(@PathVariable String id) {
        return views.task(tasks.discard(principal.workspaceId(), id));
    }

    @PostMapping("/{id}/retry")
    public Map<String, Object> retry(@PathVariable String id,
                                     @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                     @RequestBody(required = false) JsonNode body) {
        String extraContent = body == null ? ""
                : body.path("content").asText(body.path("text").asText(body.path("note").asText(""))).trim();
        if (extraContent.length() > 12000) throw ApiException.validation("补充内容最多 12000 字");
        List<String> assetIds = null;
        if (body != null && body.path("assetIds").isArray()) {
            List<String> parsed = new ArrayList<>();
            for (JsonNode n : body.path("assetIds")) {
                if (n != null && n.isTextual() && !n.asText("").isBlank()) {
                    parsed.add(n.asText().trim());
                }
            }
            if (!parsed.isEmpty()) assetIds = parsed;
        }
        return views.task(tasks.retry(principal.workspaceId(), id, key, extraContent.isEmpty() ? null : extraContent, assetIds));
    }

    /** SSE：先补发 after / Last-Event-ID 之后的事件，再推送新事件；发出 finished 后关闭 */
    @GetMapping(value = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable String id, @RequestParam(required = false) Integer after,
                             @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        TaskRow t = tasks.get(principal.workspaceId(), id);
        int from = after == null ? 0 : after;
        if (lastEventId != null) {
            try { from = Math.max(from, Integer.parseInt(lastEventId.trim())); } catch (NumberFormatException ignored) { }
        }
        SseEmitter emitter = new SseEmitter(0L);
        final int start = from;
        AtomicBoolean closed = new AtomicBoolean(false);
        AtomicReference<Thread> workerRef = new AtomicReference<>();
        Runnable stopStream = () -> {
            if (closed.compareAndSet(false, true)) {
                Thread w = workerRef.get();
                if (w != null) w.interrupt();
            }
        };
        emitter.onCompletion(stopStream);
        emitter.onTimeout(stopStream);
        emitter.onError(ex -> stopStream.run());
        Thread worker = Threads.start("sse-" + id, () -> {
            if (closed.get()) return;
            stream(t.id(), start, emitter, closed);
        });
        workerRef.set(worker);
        if (closed.get()) worker.interrupt();
        return emitter;
    }

    static final int REPLAY_DETAIL_LIMIT = 200;

    private void stream(String taskId, int after, SseEmitter emitter, AtomicBoolean closed) {
        int last = after;
        long idleSince = System.currentTimeMillis();
        // 事件很多时，首次补发去掉工具详情（detailOmitted），展开时再按需加载
        boolean omitInReplay = eventRepo.count(taskId) > REPLAY_DETAIL_LIMIT;
        boolean replay = true;
        // 先订阅思考增量再读事件；客户端按 offset 去重（offset 等于已有文字长度时才追加）
        var deltas = events.subscribe(taskId);
        Map<Integer, Integer> sentLen = new HashMap<>();   // 每个思考块已发给客户端的文字长度（服务端去重）
        List<TaskEvents.ThinkingDelta> pending = new ArrayList<>();
        long lastDbVersion = Long.MIN_VALUE;
        long lastDbPollAt = 0L;
        boolean finished = false;
        try {
            while (!closed.get() && !Thread.currentThread().isInterrupted()) {
                boolean sentAnything = false;
                for (TaskEvents.ThinkingDelta d; (d = deltas.poll()) != null; ) pending.add(d);
                for (var it = pending.iterator(); it.hasNext(); ) {
                    if (closed.get()) break;
                    var d = it.next();
                    if (d.blockSeq() > last) continue; // 思考块事件还没发出：等它发出后再补
                    it.remove();
                    int have = sentLen.getOrDefault(d.blockSeq(), -1);
                    if (have < 0) continue; // 块已结束或不在本连接里
                    int end = d.offset() + d.delta().length();
                    if (end <= have) continue;
                    String delta = d.offset() >= have ? d.delta() : d.delta().substring(have - d.offset());
                    sentLen.put(d.blockSeq(), end);
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("type", "thinking_delta");
                    data.put("payload", Map.of("blockSeq", d.blockSeq(), "delta", delta));
                    emitter.send(SseEmitter.event().name("task").data(Json.write(data), MediaType.APPLICATION_JSON));
                    sentAnything = true;
                }
                if (closed.get()) break;

                long now = System.currentTimeMillis();
                long curDbVersion = events.dbVersion(taskId);
                // 仅在首次补发、本地 DB 版本变化或跨副本 1s 兜底周期到达时才查 PostgreSQL；纯 thinkingDelta 不触库
                boolean needDbPoll = replay || curDbVersion != lastDbVersion || (now - lastDbPollAt >= 1000L);
                List<TaskEventRepository.EventRow> batch = List.of();
                if (needDbPoll) {
                    lastDbVersion = curDbVersion;
                    lastDbPollAt = now;
                    batch = eventRepo.after(taskId, last);
                }
                for (var e : batch) {
                    if (closed.get()) break;
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("seq", e.seq());
                    data.put("type", e.type());
                    data.put("createdAt", Db.iso(e.createdAt()));
                    JsonNode payload = e.payload();
                    if ("thinking".equals(e.type()) && payload != null && !payload.path("done").asBoolean(false)) {
                        String live = events.liveThinking(taskId, e.seq());
                        ObjectNode p = payload.deepCopy();
                        if (live != null) p.put("text", live);
                        sentLen.put(e.seq(), p.path("text").asText("").length());
                        payload = p;
                    } else if ("thinking_end".equals(e.type())) {
                        sentLen.remove(e.payload().path("blockSeq").asInt());
                    }
                    if ("thinking".equals(e.type()) && payload != null && payload.path("done").asBoolean(false) && (replay && taskDone(taskId))) {
                        // 已结束的任务只显示「已思考 Ns」，文字展开时再从 detail 接口加载
                        ObjectNode p = Json.obj();
                        p.put("done", true);
                        if (payload.has("durationMs")) p.set("durationMs", payload.get("durationMs"));
                        p.put("textOmitted", true);
                        payload = p;
                    } else if (replay && omitInReplay && payload != null && payload.has("detail")
                            && !payload.path("detail").hasNonNull("imageUrl")) {
                        ObjectNode p = payload.deepCopy();
                        p.remove("detail");
                        p.put("detailOmitted", true);
                        payload = p;
                    }
                    data.put("payload", payload);
                    emitter.send(SseEmitter.event().id(String.valueOf(e.seq())).name("task").data(Json.write(data), MediaType.APPLICATION_JSON));
                    last = e.seq();
                    sentAnything = true;
                    if ("finished".equals(e.type())) finished = true;
                }
                replay = false;
                if (finished || closed.get()) break;
                if (sentAnything) idleSince = System.currentTimeMillis();
                else if (System.currentTimeMillis() - idleSince > 15_000) {
                    emitter.send(SseEmitter.event().comment("keepalive"));
                    idleSince = System.currentTimeMillis();
                }
                events.await(taskId, lastDbVersion, 1000L, deltas);
            }
            if (closed.compareAndSet(false, true)) {
                emitter.complete();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (closed.compareAndSet(false, true)) {
                try { emitter.complete(); } catch (Exception ignored) { }
            }
        } catch (Exception e) {
            if (closed.compareAndSet(false, true)) {
                try { emitter.completeWithError(e); } catch (Exception ignored) { }
            }
        } finally {
            events.unsubscribe(taskId, deltas);
            if (finished) {
                events.clearTask(taskId);
            }
        }
    }

    private boolean taskDone(String taskId) {
        return tasks.findById(taskId).map(TaskRow::terminal).orElse(true);
    }
}
