package com.tcl.csot.zhiye.service.common;

import com.tcl.csot.zhiye.util.Db;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * 跨副本流式停止信号服务（复用 PostgreSQL conversation_stop 表）：
 * 供工作台 Ask、应用内 AI 助手、帮助助手等 SSE 长流在多副本 zhiye-api / zhiye-site 部署下可靠传递「停止」信号。
 */
@Service
public class RemoteStopService {
    private final JdbcClient jdbc;

    public RemoteStopService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 开始一轮流式输出前清理旧停止标记，返回数据库时钟起点（避免多机时钟偏移）。 */
    public Instant clearAndMarkStart(String key) {
        if (jdbc == null || key == null || key.isBlank()) return Instant.now();
        try {
            jdbc.sql("delete from conversation_stop where conversation_id = ?").param(key).update();
            return jdbc.sql("select clock_timestamp() as ts")
                    .query((rs, i) -> Db.ts(rs, "ts"))
                    .single();
        } catch (Exception e) {
            return Instant.now();
        }
    }

    /** 写入跨副本停止信号（幂等 upsert）。 */
    public void signalStop(String key) {
        if (jdbc == null || key == null || key.isBlank()) return;
        try {
            jdbc.sql("insert into conversation_stop (conversation_id, requested_at) values (?, clock_timestamp()) "
                    + "on conflict (conversation_id) do update set requested_at = excluded.requested_at")
                    .param(key).update();
        } catch (Exception ignored) { }
    }

    /** 判断本轮开始之后是否收到来自任意副本的停止信号。 */
    public boolean isStopped(String key, Instant startedAt) {
        if (jdbc == null || key == null || key.isBlank() || startedAt == null) return false;
        try {
            return jdbc.sql("select requested_at from conversation_stop where conversation_id = ?")
                    .param(key)
                    .query((rs, i) -> Db.ts(rs, "requested_at"))
                    .optional()
                    .map(req -> req != null && !req.isBefore(startedAt))
                    .orElse(false);
        } catch (Exception e) {
            return false;
        }
    }
}
