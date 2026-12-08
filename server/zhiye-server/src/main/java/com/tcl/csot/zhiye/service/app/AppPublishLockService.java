package com.tcl.csot.zhiye.service.app;

import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.util.Ids;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 统一的应用级线上状态生命周期互斥锁服务：
 * - 全局严格锁层级：AppPublishLock → CloudService.schemaLock → DB 事务，杜绝交叉加锁死锁；
 * - 覆盖所有会改变应用线上运行态的操作：publish / adminApprove / promote / rollbackLive / unpublish /
 *   adminUnpublish / delete / cloudEnable / cloudDisable / legacyReconcile；
 * - 同 JVM 并发通过可重入 ReentrantLock.tryLock 零连接开销即时互斥，跨实例通过 app_publish_lock 原子租约表
 *   （独立 REQUIRES_NEW 短事务）互斥，确保线上服务进程、published_version_id、deployment、权限快照与审计记录完全一致。
 */
@Service
public class AppPublishLockService {
    private static final class PublishLockEntry {
        final ReentrantLock lock = new ReentrantLock();
        volatile String activeOp;
    }

    private final JdbcClient jdbc;
    @Autowired(required = false)
    private PlatformTransactionManager txManager;

    private final ConcurrentHashMap<String, PublishLockEntry> locks = new ConcurrentHashMap<>();
    /** 仅用于集成测试的可控时序回调钩子（例如命中 deploy/stop 完成与 DB 提交之间的竞态窗口） */
    private volatile Consumer<String> lifecycleHook;

    @Autowired
    public AppPublishLockService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public AppPublishLockService(JdbcClient jdbc, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.txManager = txManager;
    }

    public void setLifecycleHookForTest(Consumer<String> hook) {
        this.lifecycleHook = hook;
    }

    public void fireLifecycleHook(String phase) {
        Consumer<String> hook = this.lifecycleHook;
        if (hook != null) {
            hook.accept(phase);
        }
    }

    public static ApiException publishInProgress(String runningOp) {
        String op = (runningOp == null || runningOp.isBlank()) ? "上线/回退/下线" : runningOp;
        return new ApiException(HttpStatus.CONFLICT, "PUBLISH_IN_PROGRESS",
                "该应用正在执行另一项上线/回退/下线操作（" + op + "），请稍后刷新查看最新线上状态后重试");
    }

    /**
     * 失败快速拒绝模式（供所有主动变更操作使用：publish / adminApprove / rollbackLive / unpublish /
     * adminUnpublish / delete / cloudEnable / cloudDisable）：
     * - 同线程可重入；
     * - 已被其他线程或实例持有时立即抛出 409 PUBLISH_IN_PROGRESS 并指明当前活跃操作名称。
     */
    public <T> T withLock(String appId, String operationLabel, Supplier<T> action) {
        if (appId == null || appId.isBlank()) return action.get();
        PublishLockEntry entry = locks.computeIfAbsent(appId, k -> new PublishLockEntry());
        if (entry.lock.isHeldByCurrentThread()) {
            return action.get();
        }
        if (!entry.lock.tryLock()) {
            throw publishInProgress(entry.activeOp);
        }
        String op = (operationLabel == null || operationLabel.isBlank()) ? "发布变更" : operationLabel;
        String ownerToken = Ids.newId("plk");
        boolean dbLeaseAcquired = false;
        try {
            dbLeaseAcquired = acquireDbLease(appId, ownerToken, op, true);
            if (!dbLeaseAcquired) {
                String holderOp = readDbLeaseOp(appId);
                throw publishInProgress(holderOp);
            }
            entry.activeOp = op;
            return action.get();
        } finally {
            entry.activeOp = null;
            if (dbLeaseAcquired) {
                releaseDbLease(appId, ownerToken);
            }
            entry.lock.unlock();
        }
    }

    /**
     * 非阻塞跳过模式（供只读路径或启动时触发的老应用首次访问惰性对齐使用）：
     * - 始终在获取 schemaLock 之前尝试获取 AppPublishLock，严禁反转锁顺序；
     * - 若当前线程已持有锁（可重入）直接执行；
     * - 若其他线程或实例正在执行发布/回退/下线/删应用/云服务切换，立即执行 onBusy 干净跳过或延后，绝不阻塞或覆盖进行中的发布态。
     */
    public <T> T withLockOrSkip(String appId, String operationLabel, Supplier<T> action, Supplier<T> onBusy) {
        if (appId == null || appId.isBlank()) return action.get();
        PublishLockEntry entry = locks.computeIfAbsent(appId, k -> new PublishLockEntry());
        if (entry.lock.isHeldByCurrentThread()) {
            return action.get();
        }
        if (!entry.lock.tryLock()) {
            return onBusy == null ? null : onBusy.get();
        }
        String op = (operationLabel == null || operationLabel.isBlank()) ? "老应用线上快照对齐" : operationLabel;
        String ownerToken = Ids.newId("plk");
        boolean dbLeaseAcquired = false;
        try {
            dbLeaseAcquired = acquireDbLease(appId, ownerToken, op, false);
            if (!dbLeaseAcquired) {
                return onBusy == null ? null : onBusy.get();
            }
            entry.activeOp = op;
            return action.get();
        } finally {
            entry.activeOp = null;
            if (dbLeaseAcquired) {
                releaseDbLease(appId, ownerToken);
            }
            entry.lock.unlock();
        }
    }

    public boolean isHeldByCurrentThread(String appId) {
        if (appId == null || appId.isBlank()) return false;
        PublishLockEntry entry = locks.get(appId);
        return entry != null && entry.lock.isHeldByCurrentThread();
    }

    private boolean acquireDbLease(String appId, String ownerToken, String op, boolean throwNotFoundOnFkError) {
        Supplier<Boolean> work = () -> {
            int updated = jdbc.sql("""
                    insert into app_publish_lock (app_id, owner_token, operation, acquired_at, expires_at)
                    values (?, ?, ?, now(), now() + interval '15 minutes')
                    on conflict (app_id) do update
                      set owner_token = excluded.owner_token,
                          operation = excluded.operation,
                          acquired_at = now(),
                          expires_at = excluded.expires_at
                      where app_publish_lock.expires_at < now()
                    """).params(appId, ownerToken, op).update();
            return updated > 0;
        };
        try {
            if (txManager != null) {
                TransactionTemplate tt = new TransactionTemplate(txManager);
                tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                Boolean ok = tt.execute(st -> work.get());
                return Boolean.TRUE.equals(ok);
            }
            return Boolean.TRUE.equals(work.get());
        } catch (DataIntegrityViolationException e) {
            if (throwNotFoundOnFkError) {
                throw ApiException.notFound("应用");
            }
            return false;
        }
    }

    private String readDbLeaseOp(String appId) {
        try {
            Supplier<String> work = () -> jdbc.sql("select operation from app_publish_lock where app_id = ?")
                    .param(appId).query(String.class).optional().orElse(null);
            if (txManager != null) {
                TransactionTemplate tt = new TransactionTemplate(txManager);
                tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                return tt.execute(st -> work.get());
            }
            return work.get();
        } catch (Exception ignored) {
            return null;
        }
    }

    private void releaseDbLease(String appId, String ownerToken) {
        try {
            Runnable work = () -> jdbc.sql("delete from app_publish_lock where app_id = ? and owner_token = ?")
                    .params(appId, ownerToken).update();
            if (txManager != null) {
                TransactionTemplate tt = new TransactionTemplate(txManager);
                tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                tt.executeWithoutResult(st -> work.run());
            } else {
                work.run();
            }
        } catch (Exception ignored) { }
    }
}
