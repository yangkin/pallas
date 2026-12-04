package com.tcl.csot.zhiye.service.runtime;

import com.tcl.csot.zhiye.util.Db;
import com.tcl.csot.zhiye.util.Threads;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 实时构建与部署日志 SSE 广播器（支持单机零延迟推送与多副本 PostgreSQL 持久化回放/追尾）：
 * - 为每个应用保留最近 240 条部署流水事件（stage / log / done / error）
 * - 支持多标签页、多副本实时订阅（GET /api/apps/{appId}/service/deploy-logs/stream）
 */
@Component
public class DeployLogBroadcaster {
    private static final int MAX_HISTORY = 240;
    private static final long SSE_TIMEOUT_MS = 180_000L;
    private static final long POLL_INTERVAL_MS = 350L;
    private static final long KEEPALIVE_INTERVAL_MS = 15_000L;

    public record DeployEvent(String type, String stage, String line, String ts) {}
    private record SequencedEvent(long seq, DeployEvent event) {}

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> subscribers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Deque<DeployEvent>> history = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> wakeSignals = new ConcurrentHashMap<>();
    @Autowired(required = false)
    private JdbcClient jdbc;

    public DeployLogBroadcaster() {}

    public DeployLogBroadcaster(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public static String canonicalAppId(String appId) {
        if (appId == null) return "";
        return appId.endsWith("-prev") ? appId.substring(0, appId.length() - 5) : appId;
    }

    private Object wakeSignal(String key) {
        return wakeSignals.computeIfAbsent(key, k -> new Object());
    }

    public void reset(String appId, String slot, String versionId) {
        String key = canonicalAppId(appId);
        Deque<DeployEvent> dq = history.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (dq) {
            dq.clear();
        }
        if (jdbc != null && !key.isEmpty()) {
            try {
                jdbc.sql("delete from app_deploy_log_event where app_id = ?").param(key).update();
            } catch (Exception ignored) { }
        }
        emitStage(key, "prepare", "[deploy] 开始部署槽位=" + slot + (versionId == null ? "" : " version=" + versionId));
    }

    public void emitStage(String appId, String stage, String line) {
        broadcast(canonicalAppId(appId), new DeployEvent("stage", stage, line, Instant.now().toString()));
    }

    public void emitLog(String appId, String line) {
        if (line == null) return;
        broadcast(canonicalAppId(appId), new DeployEvent("log", "build", line, Instant.now().toString()));
    }

    public void emitDone(String appId, String summary) {
        broadcast(canonicalAppId(appId), new DeployEvent("done", "ready", summary, Instant.now().toString()));
    }

    public void emitError(String appId, String error) {
        broadcast(canonicalAppId(appId), new DeployEvent("error", "failed", error, Instant.now().toString()));
    }

    public List<DeployEvent> recent(String appId) {
        String key = canonicalAppId(appId);
        if (jdbc != null && !key.isEmpty()) {
            try {
                List<SequencedEvent> rows = loadRecentFromDb(key);
                if (!rows.isEmpty()) {
                    List<DeployEvent> out = new ArrayList<>(rows.size());
                    for (SequencedEvent r : rows) out.add(r.event());
                    return out;
                }
            } catch (Exception ignored) { }
        }
        Deque<DeployEvent> dq = history.get(key);
        if (dq == null) return List.of();
        synchronized (dq) {
            return new ArrayList<>(dq);
        }
    }

    public SseEmitter subscribe(String appId) {
        String key = canonicalAppId(appId);
        if (jdbc != null && !key.isEmpty()) {
            return subscribeCrossReplica(key);
        }
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        var list = subscribers.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());
        for (DeployEvent ev : recent(key)) {
            try {
                emitter.send(SseEmitter.event().name(ev.type()).data(ev));
            } catch (Exception e) {
                list.remove(emitter);
                return emitter;
            }
        }
        return emitter;
    }

    private SseEmitter subscribeCrossReplica(String key) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        AtomicBoolean closed = new AtomicBoolean(false);
        Object sig = wakeSignal(key);
        Runnable stop = () -> {
            closed.set(true);
            synchronized (sig) { sig.notifyAll(); }
        };
        emitter.onCompletion(stop);
        emitter.onTimeout(stop);
        emitter.onError(e -> stop.run());

        Threads.start("deploy-sse-" + key, () -> {
            long lastSeq = 0L;
            long lastSendMs = System.currentTimeMillis();
            long deadline = lastSendMs + SSE_TIMEOUT_MS;
            try {
                List<SequencedEvent> initial = loadRecentFromDb(key);
                for (SequencedEvent se : initial) {
                    if (closed.get()) return;
                    emitter.send(SseEmitter.event().id(String.valueOf(se.seq())).name(se.event().type()).data(se.event()));
                    lastSeq = se.seq();
                    lastSendMs = System.currentTimeMillis();
                }
                while (!closed.get() && System.currentTimeMillis() < deadline) {
                    List<SequencedEvent> next = loadAfterSeq(key, lastSeq);
                    if (!next.isEmpty()) {
                        for (SequencedEvent se : next) {
                            if (closed.get()) return;
                            emitter.send(SseEmitter.event().id(String.valueOf(se.seq())).name(se.event().type()).data(se.event()));
                            lastSeq = se.seq();
                            lastSendMs = System.currentTimeMillis();
                        }
                        continue;
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastSendMs >= KEEPALIVE_INTERVAL_MS) {
                        emitter.send(SseEmitter.event().comment("keepalive"));
                        lastSendMs = now;
                    }
                    synchronized (sig) {
                        if (!closed.get()) sig.wait(POLL_INTERVAL_MS);
                    }
                }
                if (!closed.get()) emitter.complete();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
                // 客户端主动断开或连接超时
            } finally {
                closed.set(true);
            }
        });
        return emitter;
    }

    private List<SequencedEvent> loadRecentFromDb(String key) {
        List<SequencedEvent> desc = jdbc.sql("""
                select seq, event_type, stage, line, created_at
                  from app_deploy_log_event
                 where app_id = ?
                 order by seq desc
                 limit ?
                """).params(key, MAX_HISTORY).query((rs, i) -> new SequencedEvent(
                rs.getLong("seq"),
                new DeployEvent(rs.getString("event_type"), rs.getString("stage"), rs.getString("line"), Db.iso(Db.ts(rs, "created_at")))
        )).list();
        Collections.reverse(desc);
        return desc;
    }

    private List<SequencedEvent> loadAfterSeq(String key, long afterSeq) {
        return jdbc.sql("""
                select seq, event_type, stage, line, created_at
                  from app_deploy_log_event
                 where app_id = ? and seq > ?
                 order by seq asc
                 limit 100
                """).params(key, afterSeq).query((rs, i) -> new SequencedEvent(
                rs.getLong("seq"),
                new DeployEvent(rs.getString("event_type"), rs.getString("stage"), rs.getString("line"), Db.iso(Db.ts(rs, "created_at")))
        )).list();
    }

    private void broadcast(String key, DeployEvent ev) {
        Deque<DeployEvent> dq = history.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (dq) {
            if (dq.size() >= MAX_HISTORY) dq.removeFirst();
            dq.addLast(ev);
        }
        if (jdbc != null && !key.isEmpty()) {
            try {
                jdbc.sql("insert into app_deploy_log_event (app_id, event_type, stage, line) values (?, ?, ?, ?)")
                        .params(key, ev.type(), ev.stage(), ev.line()).update();
            } catch (Exception ignored) { }
            Object sig = wakeSignals.get(key);
            if (sig != null) {
                synchronized (sig) { sig.notifyAll(); }
            }
        }
        var list = subscribers.get(key);
        if (list == null || list.isEmpty()) return;
        List<SseEmitter> dead = new ArrayList<>();
        for (SseEmitter em : list) {
            try {
                em.send(SseEmitter.event().name(ev.type()).data(ev));
            } catch (Exception e) {
                dead.add(em);
            }
        }
        if (!dead.isEmpty()) list.removeAll(dead);
    }
}
