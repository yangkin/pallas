package com.tcl.csot.zhiye.service.ops;

import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.util.LogRedactor;
import com.tcl.csot.zhiye.util.Threads;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 全链路平台事件与诊断日志记录服务（写入 PostgreSQL `platform_event_log`）：
 * 覆盖云数据库 Schema/DDL 执行、模型网关调用与报错、全局 API 异常堆栈、沙箱启动故障及应用生命周期事件。
 * 写入全程 fail-safe，不影响主业务流程。
 */
@Service
public class PlatformLogService {
    private static final Logger log = LoggerFactory.getLogger(PlatformLogService.class);
    private static final int MAX_SUMMARY = 500;
    private static final int MAX_DETAIL = 32_000;

    private final JdbcClient jdbc;
    private final AtomicInteger ops = new AtomicInteger();
    private final AtomicBoolean cleaning = new AtomicBoolean(false);

    public PlatformLogService(@Autowired(required = false) JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void info(String category, String action, String workspaceId, String userId, String appId, String taskId,
                     String summary, String detail, Map<String, Object> meta) {
        record(category, "INFO", action, workspaceId, userId, appId, taskId, true, null, null, summary, detail, meta);
    }

    public void warn(String category, String action, String workspaceId, String userId, String appId, String taskId,
                     Integer statusCode, Integer durationMs, String summary, String detail, Map<String, Object> meta) {
        record(category, "WARN", action, workspaceId, userId, appId, taskId, false, statusCode, durationMs, summary, detail, meta);
    }

    public void error(String category, String action, String workspaceId, String userId, String appId, String taskId,
                      Integer statusCode, Integer durationMs, String summary, String detail, Map<String, Object> meta) {
        record(category, "ERROR", action, workspaceId, userId, appId, taskId, false, statusCode, durationMs, summary, detail, meta);
    }

    public void record(String category, String level, String action, String workspaceId, String userId, String appId,
                       String taskId, boolean ok, Integer statusCode, Integer durationMs, String summary, String detail,
                       Map<String, Object> meta) {
        if (jdbc == null) return;
        try {
            String ws = blankToNull(workspaceId);
            String uid = blankToNull(userId);
            String aid = blankToNull(appId);
            String tid = blankToNull(taskId);
            if (tid != null && (ws == null || aid == null || uid == null)) {
                try {
                    var resolved = jdbc.sql("""
                            select t.workspace_id, t.app_id, w.owner_user_id
                            from task t
                            left join workspace w on w.id = t.workspace_id
                            where t.id = ?
                            """).param(tid).query((rs, i) -> new String[]{
                            rs.getString("workspace_id"),
                            rs.getString("app_id"),
                            rs.getString("owner_user_id")
                    }).optional().orElse(null);
                    if (resolved != null) {
                        if (ws == null) ws = blankToNull(resolved[0]);
                        if (aid == null) aid = blankToNull(resolved[1]);
                        if (uid == null) uid = blankToNull(resolved[2]);
                    }
                } catch (Exception ignored) {
                    // 仅补充任务归属，不影响在精简测试库中写入事件
                }
            }
            String safeSummary = LogRedactor.redact(cleanText(summary, MAX_SUMMARY));
            String safeDetail = LogRedactor.redact(cleanText(detail, MAX_DETAIL));
            String metaJson = meta == null || meta.isEmpty() ? "{}" : LogRedactor.redact(cleanNullBytes(Json.write(meta)));
            jdbc.sql("""
                    insert into platform_event_log
                      (category, level, action, workspace_id, user_id, app_id, task_id, ok, status_code, duration_ms, summary, detail, meta)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                    """)
                    .params(
                            safeStr(category, "system"),
                            safeStr(level, ok ? "INFO" : "ERROR"),
                            safeStr(action, "EVENT"),
                            ws,
                            uid,
                            aid,
                            tid,
                            ok,
                            statusCode,
                            durationMs,
                            safeSummary == null ? "" : safeSummary,
                            safeDetail,
                            metaJson)
                    .update();
            if ((ops.incrementAndGet() & 255) == 0 && cleaning.compareAndSet(false, true)) {
                Threads.start("platform-log-cleanup", () -> {
                    try {
                        jdbc.sql("delete from platform_event_log where created_at < now() - interval '30 days'").update();
                    } catch (Exception ex) {
                        log.debug("异步清理过期平台事件日志失败：{}", ex.getMessage());
                    } finally {
                        cleaning.set(false);
                    }
                });
            }
        } catch (Exception e) {
            log.debug("写入平台事件日志失败（不影响主流程）：{}", e.getMessage());
        }
    }

    public static String stackTrace(Throwable t) {
        if (t == null) return null;
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        return cleanText(sw.toString(), MAX_DETAIL);
    }

    private static String safeStr(String s, String def) {
        return (s == null || s.isBlank()) ? def : s.trim();
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private static String cleanNullBytes(String s) {
        return s == null ? null : s.replace("\u0000", "");
    }

    private static String cleanText(String s, int max) {
        if (s == null) return null;
        String cleaned = cleanNullBytes(s).trim();
        if (cleaned.isEmpty()) return null;
        return cleaned.length() <= max ? cleaned : cleaned.substring(0, max) + "\n…（内容过长已截断）";
    }
}
