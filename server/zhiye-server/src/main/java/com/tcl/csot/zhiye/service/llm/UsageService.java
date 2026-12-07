package com.tcl.csot.zhiye.service.llm;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** 模型用量：记录全生命周期 model_usage（含 app/workspace/conversation/stage/缓存/推理明细），并累加 task.token_used。 */
@Service
public class UsageService {
    private static final Logger log = LoggerFactory.getLogger(UsageService.class);
    private final JdbcClient jdbc;

    public UsageService(JdbcClient jdbc) { this.jdbc = jdbc; }

    public void record(String taskId, String provider, String model, JsonNode usage) {
        record(null, null, taskId, null, null, null, provider, model, usage);
    }

    public void record(String appId, String workspaceId, String taskId, String conversationId,
                       String userId, String stage, String provider, String model, JsonNode usage) {
        if (usage == null || usage.isNull() || !usage.isObject()) return;
        int in = Math.max(0, usage.path("prompt_tokens").asInt(usage.path("input_tokens").asInt(0)));
        int out = Math.max(0, usage.path("completion_tokens").asInt(usage.path("output_tokens").asInt(0)));
        if (in == 0 && out == 0) return;

        int cached = Math.max(0, usage.path("prompt_tokens_details").path("cached_tokens")
                .asInt(usage.path("cache_read_input_tokens").asInt(0)));
        int reasoning = Math.max(0, usage.path("completion_tokens_details").path("reasoning_tokens")
                .asInt(usage.path("reasoning_tokens").asInt(0)));

        String effAppId = clean(appId);
        String effWsId = clean(workspaceId);
        String effTaskId = clean(taskId);
        String effConvId = clean(conversationId);
        String effUserId = clean(userId);
        String effStage = clean(stage);
        String effProvider = clean(provider);
        if (effProvider == null) effProvider = "unknown";

        if (effTaskId != null && (effAppId == null || effWsId == null || effStage == null || "unknown".equals(effStage))) {
            try {
                var taskMeta = jdbc.sql("select app_id, workspace_id, type from task where id = ?")
                        .param(effTaskId)
                        .query((rs, i) -> new String[]{rs.getString("app_id"), rs.getString("workspace_id"), rs.getString("type")})
                        .optional();
                if (taskMeta.isPresent()) {
                    String[] row = taskMeta.get();
                    if (effAppId == null) effAppId = clean(row[0]);
                    if (effWsId == null) effWsId = clean(row[1]);
                    if (effStage == null || "unknown".equals(effStage)) {
                        String tType = clean(row[2]);
                        if (tType != null) effStage = tType;
                    }
                }
            } catch (Exception e) {
                log.debug("回查 task 元数据跳过 taskId={}：{}", effTaskId, e.getMessage());
            }
        }
        if (effAppId != null && effWsId == null) {
            try {
                effWsId = jdbc.sql("select workspace_id from app where id = ?")
                        .param(effAppId).query(String.class).optional().map(UsageService::clean).orElse(null);
            } catch (Exception e) {
                log.debug("回查 app workspace_id 跳过 appId={}：{}", effAppId, e.getMessage());
            }
        }
        if (effStage == null) effStage = "unknown";

        int uncachedIn = Math.max(0, in - cached);
        // 缓存命中按 10% 估算输入成本，其余按标准输入/输出估算
        double cost = uncachedIn * 3e-6 + cached * 0.3e-6 + out * 15e-6;
        try {
            jdbc.sql("""
                    insert into model_usage
                      (task_id, app_id, workspace_id, conversation_id, user_id, stage, provider, model,
                       input_tokens, output_tokens, cached_tokens, reasoning_tokens, cost)
                    values (?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """)
                    .params(effTaskId, effAppId, effWsId, effConvId, effUserId, effStage, effProvider, model,
                            in, out, cached, reasoning, cost)
                    .update();
            if (effTaskId != null) {
                jdbc.sql("update task set token_used = token_used + ? where id = ?")
                        .params((long) in + out, effTaskId).update();
            }
        } catch (Exception e) {
            log.warn("写入模型用量失败 app={} task={} stage={}：{}", effAppId, effTaskId, effStage, e.getMessage());
        }
    }

    /** 对话转为应用时，把该会话建前澄清阶段消耗的 token 归属回填给新创建的应用 */
    public int backfillConversationApp(String conversationId, String appId) {
        String cid = clean(conversationId);
        String aid = clean(appId);
        if (cid == null || aid == null) return 0;
        try {
            return jdbc.sql("""
                    update model_usage
                    set app_id = ?,
                        stage = case when stage = 'chat' then 'pre_chat' else stage end
                    where conversation_id = ? and app_id is null
                    """).params(aid, cid).update();
        } catch (Exception e) {
            log.warn("回填会话模型用量归属失败 conv={} app={}：{}", cid, aid, e.getMessage());
            return 0;
        }
    }

    public long used(String taskId) {
        return jdbc.sql("select coalesce(sum(input_tokens + output_tokens), 0) from model_usage where task_id = ?")
                .param(taskId).query(Long.class).single();
    }

    /** 从 JSON 响应或 SSE 数据块里找 usage（顶层或 choices[0].usage） */
    public static JsonNode findUsage(JsonNode n) {
        if (n == null) return null;
        JsonNode u = n.get("usage");
        if (u != null && u.isObject()) return u;
        JsonNode ch = n.get("choices");
        if (ch != null && ch.isArray() && !ch.isEmpty()) {
            JsonNode cu = ch.get(0).get("usage");
            if (cu != null && cu.isObject()) return cu;
        }
        return null;
    }

    private static String clean(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
