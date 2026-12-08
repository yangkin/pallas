package com.tcl.csot.zhiye.controller;

import com.tcl.csot.zhiye.util.Threads;

import com.tcl.csot.zhiye.service.conversation.ConversationService;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.service.chat.AskService;
import com.tcl.csot.zhiye.util.CurrentPrincipal;
import com.tcl.csot.zhiye.util.Json;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 创造页的独立会话：问答持久化、从对话创建应用。
 * 会话按匿名 workspace 隔离；回答沿用 AskService（无 appId，不能读项目文件）。
 */
@RestController
@RequestMapping("/api/conversations")
public class ConversationController {
    private final ConversationService conversations;
    private final AskService ask;
    private final CurrentPrincipal principal;
    /** 进行中的回答（每个会话同一时间一个）：用户点「停止」时置 stop，saved 表示完整回答已经落库 */
    private record Running(java.util.concurrent.atomic.AtomicBoolean stop, java.util.concurrent.atomic.AtomicBoolean saved) {}
    private final Map<String, Running> running = new java.util.concurrent.ConcurrentHashMap<>();
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.jdbc.core.simple.JdbcClient jdbc;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.common.RateLimitService rateLimit;

    public ConversationController(ConversationService conversations, AskService ask, CurrentPrincipal principal) {
        this.conversations = conversations;
        this.ask = ask;
        this.principal = principal;
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody(required = false) JsonNode body) {
        return conversations.create(principal.workspaceId(), body == null ? Json.obj() : body);
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return conversations.list(principal.workspaceId());
    }

    @GetMapping("/{id}")
    public Map<String, Object> detail(@PathVariable String id) {
        return conversations.detail(principal.workspaceId(), id);
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        conversations.delete(principal.workspaceId(), id);
        return Map.of("ok", true);
    }

    @PutMapping("/{id}/sources")
    public Map<String, Object> updateSources(@PathVariable String id, @RequestBody(required = false) JsonNode body) {
        return Map.of("sources", conversations.updateSources(principal.workspaceId(), id, body == null ? List.of() : list(body, "sourceIds")));
    }

    /** 右侧「文件」面板：AI 在这段会话里写出的文件（每个名称的最新版本） */
    @GetMapping("/{id}/files")
    public List<Map<String, Object>> files(@PathVariable String id) {
        return conversations.files(principal.workspaceId(), id);
    }

    @GetMapping("/{id}/files/{fileId}")
    public Map<String, Object> file(@PathVariable String id, @PathVariable String fileId) {
        return conversations.file(principal.workspaceId(), id, fileId);
    }

    @DeleteMapping("/{id}/files/{fileId}")
    public Map<String, Object> deleteFile(@PathVariable String id, @PathVariable String fileId) {
        conversations.deleteFile(principal.workspaceId(), id, fileId);
        return Map.of("ok", true);
    }

    /**
     * 会话里问一句：先落 user 消息，流式回答，完整结束后落 assistant 消息。
     * 用户点「停止」（POST …/ask/stop）后不再往下推送，也不落完整回答，只保存用户已经看到的那部分（去掉 [[build]] 标记，避免停了还被当成「开始做」）。
     */
    @PostMapping(value = "/{id}/ask", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter ask(@PathVariable String id, @RequestBody JsonNode body) {
        String ws = principal.workspaceId();
        if (rateLimit != null) rateLimit.check("ws-ask:" + ws, 60, 60, "RATE_LIMITED", "提问太频繁，请稍后再试");
        ConversationService.Prepared p = conversations.prepareAsk(ws, id, body);
        SseEmitter emitter = new SseEmitter(0L);
        Running run = new Running(new java.util.concurrent.atomic.AtomicBoolean(), new java.util.concurrent.atomic.AtomicBoolean());
        Running old = running.put(id, run);
        if (old != null) old.stop().set(true);
        java.time.Instant startedAt = clearRemoteStop(id);
        StringBuilder shown = new StringBuilder(), thought = new StringBuilder();
        long[] lastSendAt = { System.currentTimeMillis() };
        long[] lastStopPollAt = { 0L };
        final String modelRef = body.path("model").asText("");
        final String billingType = body.path("billingType").asText("");
        final boolean waitingMaterials = com.tcl.csot.zhiye.repository.ConversationRepository.WAIT_MATERIALS.equals(p.buildWaitState());
        final boolean buildAuthorized = p.buildAuthorized() && !waitingMaterials;
        final boolean stripBuildMarkers = !buildAuthorized;
        final String blockedReasonCode = waitingMaterials
                ? "waiting_materials"
                : (AskService.isDeferredBuildRequest(p.content())
                        ? "deferred_build"
                        : (AskService.isHesitationOrOptionQuestion(p.content())
                                ? "hesitation_or_option_question"
                                : (AskService.isAdvisoryQuestion(p.content()) ? "advisory_question" : "unauthorized_build")));
        final java.util.concurrent.atomic.AtomicBoolean rogueBuildStripped = new java.util.concurrent.atomic.AtomicBoolean(false);
        final StringBuilder markerHold = new StringBuilder();
        Threads.start("conv-ask", () -> {
            try {
                ask.answer(ws, p.content(), p.skillAppIds(), null, p.history(), p.type(), p.assets(), java.util.List.of(), p.sourceContext(),
                        modelRef, billingType, null, id, waitingMaterials,
                        () -> run.stop().get(),
                        (reply) -> {
                            if (run.stop().get() || remoteStopped(id, startedAt)) {
                                run.stop().set(true);
                                return;
                            }
                            run.saved().set(true);
                            String rawReply = reply.content();
                            if (stripBuildMarkers && ConversationService.containsBuildMarker(rawReply)) {
                                rogueBuildStripped.set(true);
                            }
                            String contentToSave = stripBuildMarkers
                                    ? ConversationService.stripAllBuildMarkers(rawReply)
                                    : rawReply;
                            if (stripBuildMarkers && contentToSave.isBlank() && rawReply != null && !rawReply.isBlank()) {
                                contentToSave = waitingMaterials
                                        ? "已记录当前内容，等待你补充后续材料。准备好后请说「材料齐了，开始做」。"
                                        : "当前尚未收到明确的创建授权，暂未启动应用创建。如需开始搭建，请明确说「开始做」或「直接生成」。";
                            }
                            conversations.saveAssistant(ws, id, contentToSave, reply.thinking());
                        },
                        (name, data) -> {
                            long now = System.currentTimeMillis();
                            if (now - lastStopPollAt[0] >= 250) {
                                lastStopPollAt[0] = now;
                                if (remoteStopped(id, startedAt)) run.stop().set(true);
                            }
                            if (run.stop().get()) throw new java.io.IOException("用户停止了回答");
                            Object outboundData = data;
                            JsonNode dataTree = Json.M.valueToTree(data);
                            String text = dataTree.path("text").asText("");
                            if (stripBuildMarkers && "delta".equals(name)) {
                                String combined = markerHold.toString() + text;
                                markerHold.setLength(0);
                                if (ConversationService.containsBuildMarker(combined)) {
                                    rogueBuildStripped.set(true);
                                }
                                String cleaned = ConversationService.stripAllBuildMarkersInline(combined);
                                int holdFrom = trailingPartialBuildMarkerIndex(cleaned);
                                if (holdFrom >= 0) {
                                    markerHold.append(cleaned, holdFrom, cleaned.length());
                                    cleaned = cleaned.substring(0, holdFrom);
                                }
                                if (cleaned.isEmpty()) return;
                                text = cleaned;
                                outboundData = Json.obj().put("text", cleaned);
                            } else if (stripBuildMarkers && "reset_delta".equals(name)) {
                                markerHold.setLength(0);
                            } else if ("done".equals(name)) {
                                if (stripBuildMarkers && !markerHold.isEmpty()) {
                                    String held = markerHold.toString();
                                    markerHold.setLength(0);
                                    if (ConversationService.containsBuildMarker(held)) {
                                        rogueBuildStripped.set(true);
                                    }
                                    String tail = ConversationService.stripAllBuildMarkersInline(held);
                                    if (!tail.isEmpty()) {
                                        try {
                                            emitter.send(SseEmitter.event().name("delta").data(Json.write(Json.obj().put("text", tail)), MediaType.APPLICATION_JSON));
                                            lastSendAt[0] = System.currentTimeMillis();
                                            shown.append(tail);
                                        } catch (java.io.IOException | IllegalStateException gone) {
                                            run.stop().set(true);
                                            throw gone;
                                        }
                                    }
                                }
                                com.fasterxml.jackson.databind.node.ObjectNode doneObj = dataTree != null && dataTree.isObject()
                                        ? ((com.fasterxml.jackson.databind.node.ObjectNode) dataTree).deepCopy()
                                        : Json.obj();
                                doneObj.put("buildAuthorized", buildAuthorized);
                                doneObj.put("buildWaitState", p.buildWaitState());
                                if (!buildAuthorized && rogueBuildStripped.get()) {
                                    doneObj.put("buildBlockedReason", blockedReasonCode);
                                }
                                outboundData = doneObj;
                            }
                            try {
                                if (now - lastSendAt[0] > 300) {
                                    // 长时间停顿后先发注释心跳触发内核 RST 检测，再发真实事件，避免断开后的末段内容落库
                                    emitter.send(SseEmitter.event().comment("hb"));
                                    try { Thread.sleep(5); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                                }
                                emitter.send(SseEmitter.event().name(name).data(Json.write(outboundData), MediaType.APPLICATION_JSON));
                                lastSendAt[0] = System.currentTimeMillis();
                            } catch (java.io.IOException | IllegalStateException gone) {
                                // 浏览器断开：点了停止（多实例时停止请求可能落在别的实例上）、关了页面或网络断了
                                run.stop().set(true);
                                throw gone;
                            }
                            // 发出去了才算用户看到的；工具轮次触发 reset_delta 时同步清空暂存文本
                            if ("delta".equals(name)) shown.append(text);
                            else if ("reset_delta".equals(name)) shown.setLength(0);
                            else if ("thinking".equals(name) && thought.length() < 20000) thought.append(text);
                        });
                if (run.stop().get() && !run.saved().get() && !shown.toString().isBlank())
                    conversations.saveAssistant(ws, id, ConversationService.stripAllBuildMarkers(shown.toString()) + "\n\n（已停止回答）", thought.toString());
                emitter.complete();
            } catch (Exception e) {
                emitter.completeWithError(e);
            } finally {
                running.remove(id, run);
            }
        });
        return emitter;
    }

    /** 停止回答。finished=true 表示回答其实已经完整结束并保存（停止来晚了），前端应重新加载会话显示完整回答 */
    @PostMapping("/{id}/ask/stop")
    public Map<String, Object> stop(@PathVariable String id) {
        conversations.require(principal.workspaceId(), id);
        if (jdbc != null) {
            jdbc.sql("insert into conversation_stop (conversation_id, requested_at) values (?, clock_timestamp()) "
                    + "on conflict (conversation_id) do update set requested_at = excluded.requested_at")
                    .param(id).update();
        }
        Running run = running.get(id);
        // 回答不在本实例上：已写入跨实例 stop 信号，同时看数据库里最后一条是不是已经存好的回答
        if (run == null) return Map.of("finished", conversations.lastIsAssistant(principal.workspaceId(), id));
        if (run.saved().get()) return Map.of("finished", true);
        run.stop().set(true);
        return Map.of("finished", false);
    }

    private java.time.Instant clearRemoteStop(String id) {
        if (jdbc == null) return java.time.Instant.now();
        jdbc.sql("delete from conversation_stop where conversation_id = ?").param(id).update();
        return jdbc.sql("select clock_timestamp() as ts").query((rs, i) -> com.tcl.csot.zhiye.util.Db.ts(rs, "ts")).single();
    }

    private boolean remoteStopped(String id, java.time.Instant startedAt) {
        if (jdbc == null) return false;
        return jdbc.sql("select requested_at from conversation_stop where conversation_id = ?")
                .param(id).query((rs, i) -> com.tcl.csot.zhiye.util.Db.ts(rs, "requested_at"))
                .optional().map(req -> !req.isBefore(startedAt)).orElse(false);
    }

    /** 聊清楚后开始做：把整段对话（含 assistant 结论）整理成需求 */
    @PostMapping("/{id}/build")
    public Map<String, Object> build(@PathVariable String id, @RequestBody(required = false) JsonNode body,
                                     @RequestHeader(value = "Idempotency-Key", required = false) String key) throws Exception {
        JsonNode b = body == null ? Json.obj() : body;
        ConversationService.BuildRequest req = new ConversationService.BuildRequest(
                text(b, "type"), text(b, "mode"), text(b, "model"),
                list(b, "assetIds"), list(b, "skillAppIds"), list(b, "sourceIds"), text(b, "billingType"),
                b.has("assistantEnabled") ? b.path("assistantEnabled").asBoolean(false) : null,
                text(b, "assistantPresetId"), text(b, "triggerSource"));
        return conversations.build(principal.workspaceId(), id, req, key);
    }

    private static final java.util.regex.Pattern PARTIAL_BUILD_MARKER_TAIL =
            java.util.regex.Pattern.compile("\\[(?:\\[(?:b(?:u(?:i(?:l(?:d(?::[^\\]\\r\\n]*)?)?)?)?)?)?)?\\]?$", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** 查找流式片段末尾尚未闭合的 `[[build...` 前缀起点；无则返回 -1。 */
    private static int trailingPartialBuildMarkerIndex(String text) {
        if (text == null || text.isEmpty()) return -1;
        int start = Math.max(0, text.length() - 64);
        int idx = text.lastIndexOf('[');
        if (idx < start) return -1;
        if (idx > 0 && text.charAt(idx - 1) == '[') idx--;
        String tail = text.substring(idx);
        return PARTIAL_BUILD_MARKER_TAIL.matcher(tail).matches() ? idx : -1;
    }

    private static String text(JsonNode b, String key) {
        String v = b.path(key).asText("");
        return v.isBlank() ? null : v;
    }

    private static List<String> list(JsonNode b, String key) {
        if (!b.has(key) || !b.get(key).isArray()) return null;
        return java.util.stream.StreamSupport.stream(b.get(key).spliterator(), false)
                .map(JsonNode::asText).filter(s -> !s.isBlank()).toList();
    }
}
