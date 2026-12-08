package com.tcl.csot.zhiye.service.task;

import com.tcl.csot.zhiye.repository.TaskEventRepository;
import com.tcl.csot.zhiye.util.Json;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** 写入任务事件并按 taskId 精确唤醒等待中的 SSE 连接（消除全局 notifyAll 惊群）。 */
@Component
public class TaskEvents {
    private static final class TaskSignal {
        final Object lock = new Object();
        final AtomicLong dbVersion = new AtomicLong(0L);
        final AtomicInteger waiters = new AtomicInteger(0);
        volatile boolean finished = false;
    }

    private final TaskEventRepository repo;
    private final ConcurrentHashMap<String, TaskSignal> signals = new ConcurrentHashMap<>();
    private final Object legacySignal = new Object();
    private final AtomicInteger legacyWaiters = new AtomicInteger(0);

    public TaskEvents(TaskEventRepository repo) { this.repo = repo; }

    public int emit(String taskId, String type, Object payload) {
        int seq = repo.append(taskId, type, payload == null ? Json.obj() : payload);
        boolean isFinished = "finished".equals(type);
        if (isFinished) {
            clearLiveThinking(taskId);
        }
        notifyDbChange(taskId, isFinished);
        return seq;
    }

    // ---------- 思考过程：一个思考块 = 一行事件，文字原地追加；增量只在内存里推给 SSE ----------
    public record ThinkingDelta(int blockSeq, int offset, String delta) {}

    private final ConcurrentHashMap<String, List<BlockingQueue<ThinkingDelta>>> subscribers = new ConcurrentHashMap<>();

    public BlockingQueue<ThinkingDelta> subscribe(String taskId) {
        var q = new LinkedBlockingQueue<ThinkingDelta>(10_000);
        subscribers.compute(taskId, (k, list) -> {
            List<BlockingQueue<ThinkingDelta>> target = list != null ? list : new CopyOnWriteArrayList<>();
            target.add(q);
            return target;
        });
        return q;
    }

    public void unsubscribe(String taskId, BlockingQueue<ThinkingDelta> q) {
        subscribers.computeIfPresent(taskId, (k, list) -> {
            list.remove(q);
            return list.isEmpty() ? null : list;
        });
        cleanupSignalIfIdle(taskId);
    }

    /** 进行中的思考块的完整文字（内存），SSE 发送未结束的思考块时用它，避免与增量之间出现缺口 */
    private final ConcurrentHashMap<String, StringBuilder> liveThinking = new ConcurrentHashMap<>();

    public String liveThinking(String taskId, int seq) {
        StringBuilder sb = liveThinking.get(taskId + "#" + seq);
        if (sb == null) return null;
        synchronized (sb) { return sb.toString(); }
    }

    public void endLiveThinking(String taskId, int seq) { liveThinking.remove(taskId + "#" + seq); }

    /** 清理已完成任务的内存思考缓冲及无等待者的信号对象，避免长期运行内存泄漏。 */
    public void clearTask(String taskId) {
        if (taskId == null) return;
        clearLiveThinking(taskId);
        TaskSignal s = signals.get(taskId);
        if (s != null) {
            s.finished = true;
        }
        cleanupSignalIfIdle(taskId);
    }

    private void clearLiveThinking(String taskId) {
        if (taskId == null) return;
        String prefix = taskId + "#";
        liveThinking.keySet().removeIf(k -> k.startsWith(prefix));
    }

    public void thinkingDelta(String taskId, ThinkingDelta d) {
        StringBuilder sb = liveThinking.computeIfAbsent(taskId + "#" + d.blockSeq(), k -> new StringBuilder());
        synchronized (sb) { sb.append(d.delta()); }
        var l = subscribers.get(taskId);
        if (l != null) {
            for (var q : l) q.offer(d);
        }
        // 纯思考增量不递增 dbVersion，仅唤醒监听该 taskId 的 SSE 线程，避免无谓查库
        TaskSignal s = taskId == null ? null : signals.get(taskId);
        if (s != null) {
            synchronized (s.lock) { s.lock.notifyAll(); }
        }
        notifyLegacy();
    }

    public void updatePayload(String taskId, int seq, Object payload) {
        repo.updatePayload(taskId, seq, payload);
        notifyDbChange(taskId, false);
    }

    public void status(String taskId, String status, String label, int progress) {
        emit(taskId, "status", Map.of("status", status, "phaseLabel", label, "progress", progress));
    }

    /** 返回该任务本地观察到的 DB 事件版本号（仅 emit/updatePayload/status 递增，thinkingDelta 不递增）。 */
    public long dbVersion(String taskId) {
        if (taskId == null) return 0L;
        TaskSignal s = signals.get(taskId);
        return s == null ? 0L : s.dbVersion.get();
    }

    /** 按 taskId 等待新事件或思考增量（最多 timeoutMs），仅该任务事件会唤醒当前线程。 */
    public void await(String taskId, long lastSeenDbVersion, long timeoutMs) throws InterruptedException {
        await(taskId, lastSeenDbVersion, timeoutMs, null);
    }

    /** 按 taskId 等待新事件或思考增量；若队列中已有待发增量或 dbVersion 已变化则立即返回，防止丢失唤醒。 */
    public void await(String taskId, long lastSeenDbVersion, long timeoutMs, BlockingQueue<ThinkingDelta> deltas)
            throws InterruptedException {
        if (taskId == null) {
            await(timeoutMs);
            return;
        }
        TaskSignal s = signals.compute(taskId, (k, existing) -> {
            TaskSignal ts = existing != null ? existing : new TaskSignal();
            ts.waiters.incrementAndGet();
            return ts;
        });
        try {
            synchronized (s.lock) {
                if (s.dbVersion.get() != lastSeenDbVersion) return;
                if (deltas != null && !deltas.isEmpty()) return;
                if (timeoutMs > 0) {
                    s.lock.wait(timeoutMs);
                }
            }
        } finally {
            signals.computeIfPresent(taskId, (k, cur) -> {
                int rem = cur.waiters.decrementAndGet();
                if (rem <= 0 && !hasSubscribers(k) && (cur.finished || cur.dbVersion.get() == 0L)) {
                    return null;
                }
                return cur;
            });
        }
    }

    /** @deprecated 使用按任务隔离的 {@link #await(String, long, long)} 替代，避免全局惊群。 */
    @Deprecated
    public void await(long timeoutMs) throws InterruptedException {
        legacyWaiters.incrementAndGet();
        try {
            synchronized (legacySignal) { legacySignal.wait(timeoutMs); }
        } finally {
            legacyWaiters.decrementAndGet();
        }
    }

    public int activeSignalCount() { return signals.size(); }

    public int liveThinkingCount() { return liveThinking.size(); }

    private void notifyDbChange(String taskId, boolean markFinished) {
        if (taskId != null) {
            TaskSignal s = signals.computeIfAbsent(taskId, k -> new TaskSignal());
            if (markFinished) {
                s.finished = true;
            }
            s.dbVersion.incrementAndGet();
            synchronized (s.lock) { s.lock.notifyAll(); }
            if (markFinished) {
                cleanupSignalIfIdle(taskId);
            }
        }
        notifyLegacy();
    }

    private void notifyLegacy() {
        if (legacyWaiters.get() > 0) {
            synchronized (legacySignal) { legacySignal.notifyAll(); }
        }
    }

    private boolean hasSubscribers(String taskId) {
        var l = subscribers.get(taskId);
        return l != null && !l.isEmpty();
    }

    private void cleanupSignalIfIdle(String taskId) {
        if (taskId == null) return;
        signals.computeIfPresent(taskId, (k, cur) ->
                cur.waiters.get() <= 0 && !hasSubscribers(k) ? null : cur);
    }
}
