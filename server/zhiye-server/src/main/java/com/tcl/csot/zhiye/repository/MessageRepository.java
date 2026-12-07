package com.tcl.csot.zhiye.repository;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.util.Db;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public class MessageRepository {
    public record MessageRow(String id, String appId, String role, String content, JsonNode elementContext,
                             String taskId, String status, java.time.Instant createdAt, JsonNode assetIds, JsonNode skillAppIds,
                             boolean steer, String thinking) {
        public MessageRow(String id, String appId, String role, String content, JsonNode elementContext,
                          String taskId, String status, java.time.Instant createdAt, JsonNode assetIds, JsonNode skillAppIds,
                          boolean steer) {
            this(id, appId, role, content, elementContext, taskId, status, createdAt, assetIds, skillAppIds, steer, null);
        }
    }

    private final JdbcClient jdbc;

    public MessageRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

    private static MessageRow map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new MessageRow(rs.getString("id"), rs.getString("app_id"), rs.getString("role"), rs.getString("content"),
                Json.read(rs.getString("element_context")), rs.getString("task_id"), rs.getString("status"), Db.ts(rs, "created_at"),
                Json.read(rs.getString("asset_ids")), Json.read(rs.getString("skill_app_ids")), rs.getBoolean("steer"),
                rs.getString("thinking"));
    }

    public MessageRow insert(String appId, String role, String content, JsonNode elementContext, String taskId, String status) {
        return insert(appId, role, content, elementContext, taskId, status, null);
    }

    public MessageRow insert(String appId, String role, String content, JsonNode elementContext, String taskId, String status,
                             List<String> assetIds) {
        return insert(appId, role, content, elementContext, taskId, status, assetIds, null);
    }

    public MessageRow insert(String appId, String role, String content, JsonNode elementContext, String taskId, String status,
                             List<String> assetIds, List<String> skillAppIds) {
        return insert(appId, role, content, elementContext, taskId, status, assetIds, skillAppIds, null);
    }

    public MessageRow insertAssistant(String appId, String content, String thinking, String taskId, String status) {
        return insert(appId, "assistant", content, null, taskId, status, null, null, thinking);
    }

    public MessageRow insert(String appId, String role, String content, JsonNode elementContext, String taskId, String status,
                             List<String> assetIds, List<String> skillAppIds, String thinking) {
        String id = Ids.newId("msg");
        String cleanThinking = thinking == null || thinking.isBlank() ? null
                : (thinking.length() > 20000 ? thinking.substring(0, 20000) : thinking);
        jdbc.sql("insert into message (id, app_id, role, content, element_context, task_id, status, asset_ids, skill_app_ids, thinking) values (?,?,?,?,?::jsonb,?,?,?::jsonb,?::jsonb,?)")
                .params(id, appId, role, content, elementContext == null || elementContext.isNull() ? null : Json.write(elementContext), taskId, status,
                        assetIds == null || assetIds.isEmpty() ? null : Json.write(assetIds),
                        skillAppIds == null || skillAppIds.isEmpty() ? null : Json.write(skillAppIds),
                        cleanThinking)
                .update();
        return find(id).orElseThrow();
    }

    /** 任务进行中用户补充的话（steer），显示在对话里 */
    public MessageRow insertSteer(String appId, String taskId, String content) {
        String id = Ids.newId("msg");
        jdbc.sql("insert into message (id, app_id, role, content, task_id, status, steer) values (?,?,'user',?,?,'ok',true)")
                .params(id, appId, content, taskId).update();
        return find(id).orElseThrow();
    }

    public Optional<MessageRow> find(String id) {
        return jdbc.sql("select * from message where id = ?").param(id).query(MessageRepository::map).optional();
    }

    public Optional<MessageRow> findUserByTask(String taskId) {
        return jdbc.sql("select * from message where task_id = ? and role = 'user' and not steer order by created_at limit 1").param(taskId)
                .query(MessageRepository::map).optional();
    }

    public List<MessageRow> list(String appId) {
        return jdbc.sql("select * from message where app_id = ? order by created_at, id").param(appId).query(MessageRepository::map).list();
    }

    public void setStatusByTask(String taskId, String status) {
        jdbc.sql("update message set status = ? where task_id = ? and role = 'user' and not steer").params(status, taskId).update();
    }

    public void setStatus(String id, String status) {
        jdbc.sql("update message set status = ? where id = ?").params(status, id).update();
    }

    /** 仅在消息尚未关联任何任务且仍为 ok 时标记为 cancelled，避免 SSE 断开误覆盖已启动修改任务的消息 */
    public int markCancelledIfUnlinked(String id) {
        if (id == null || id.isBlank()) return 0;
        return jdbc.sql("update message set status = 'cancelled' where id = ? and task_id is null and status = 'ok'")
                .param(id).update();
    }

    /** 仅在消息尚未关联任何任务且仍为 ok 时标记为 failed，避免竞态误覆盖已关联任务的用户消息 */
    public int markFailedIfUnlinked(String id) {
        if (id == null || id.isBlank()) return 0;
        return jdbc.sql("update message set status = 'failed' where id = ? and task_id is null and status = 'ok'")
                .param(id).update();
    }

    public void attachTask(String id, String taskId, String status) {
        if (id == null || id.isBlank() || taskId == null || taskId.isBlank()) return;
        jdbc.sql("update message set task_id = ?, status = ? where id = ?").params(taskId, status, id).update();
    }

    public void retarget(String oldTaskId, String newTaskId) {
        jdbc.sql("update message set task_id = ?, status = 'pending' where task_id = ? and role = 'user' and not steer").params(newTaskId, oldTaskId).update();
    }

    /** 原地替换指定任务关联的系统提示消息（保留原 created_at，避免放弃提示跑到后续聊天下面；content 为空则删除） */
    public void replaceSystemForTask(String appId, String taskId, String content) {
        if (content == null || content.isBlank()) {
            jdbc.sql("delete from message where app_id = ? and task_id = ? and role = 'system'")
                    .params(appId, taskId).update();
            return;
        }
        int updated = jdbc.sql("""
                update message
                   set content = ?
                 where id = (
                     select id from message
                      where app_id = ? and task_id = ? and role = 'system'
                      order by created_at desc limit 1
                 )
                """).params(content, appId, taskId).update();
        if (updated == 0) {
            insert(appId, "system", content, null, taskId, "ok");
        }
    }

    /** 成功之后清掉同一应用里遗留的失败提示（重试成功的场景） */
    public int deleteFailures(String appId) {
        return jdbc.sql("""
                delete from message
                 where app_id = ? and role = 'system'
                   and (content like '生成失败：%' or content like '创造计划生成失败：%' or content like '修改失败：%'
                        or content like 'Pallas 的回复被用户取消%'
                        or content like '织页的回复被用户取消%')
                """).param(appId).update();
    }
}
