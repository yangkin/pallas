package com.tcl.csot.zhiye.controller;

import com.tcl.csot.zhiye.repository.ConversationRepository;

import com.tcl.csot.zhiye.util.CurrentPrincipal;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** 工作台用：查这个应用是从哪段对话创建的，以及那段对话的消息。 */
@RestController
public class AppConversationController {
    private final JdbcClient jdbc;
    private final ConversationRepository repo;
    private final CurrentPrincipal principal;

    public AppConversationController(JdbcClient jdbc, ConversationRepository repo, CurrentPrincipal principal) {
        this.jdbc = jdbc;
        this.repo = repo;
        this.principal = principal;
    }

    @GetMapping("/api/apps/{appId}/conversation")
    public Map<String, Object> conversation(@PathVariable String appId) {
        String ws = principal.workspaceId();
        Long owned = jdbc.sql("select count(*) from app where id = ? and workspace_id = ? and deleted_at is null")
                .params(appId, ws).query(Long.class).single();
        if (owned == null || owned == 0) return null;
        var convId = jdbc.sql("select conversation_id from app_conversation where app_id = ?")
                .param(appId).query(String.class).optional().orElse(null);
        if (convId == null) return null;
        var conv = repo.find(ws, convId);
        if (conv.isEmpty()) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", conv.get().id());
        m.put("title", conv.get().title());
        m.put("messages", repo.messages(convId).stream().map(msg -> {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("id", msg.id());
            x.put("role", msg.role());
            String content = "assistant".equals(msg.role())
                    ? com.tcl.csot.zhiye.service.conversation.ConversationService.stripBuildMarker(msg.content())
                    : msg.content();
            x.put("content", content);
            x.put("createdAt", msg.createdAt() == null ? null : msg.createdAt().toString());
            if (msg.thinking() != null && !msg.thinking().isBlank()) x.put("thinking", msg.thinking());
            if (msg.skillAppIds() != null && msg.skillAppIds().isArray() && !msg.skillAppIds().isEmpty()) {
                x.put("skillAppIds", msg.skillAppIds());
            }
            if (msg.assetIds() != null && msg.assetIds().isArray() && !msg.assetIds().isEmpty()) {
                java.util.List<Map<String, Object>> assets = new java.util.ArrayList<>();
                for (com.fasterxml.jackson.databind.JsonNode n : msg.assetIds()) {
                    String aid = n.asText();
                    if (aid == null || aid.isBlank()) continue;
                    Map<String, Object> a = new LinkedHashMap<>();
                    a.put("id", aid);
                    jdbc.sql("select name, mime from asset where id = ?").param(aid)
                            .query((rs, i) -> Map.of("name", rs.getString(1), "mime", rs.getString(2))).optional()
                            .ifPresentOrElse(meta -> { a.putAll(meta); assets.add(a); },
                                    () -> { a.put("name", aid); assets.add(a); });
                }
                if (!assets.isEmpty()) x.put("assets", assets);
            }
            return x;
        }).toList());
        return m;
    }
}
