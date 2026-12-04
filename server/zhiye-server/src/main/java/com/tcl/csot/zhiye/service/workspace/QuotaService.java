package com.tcl.csot.zhiye.service.workspace;

import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.repository.TaskRepository;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** 个人（工作空间）配额：每日任务数、同时进行的任务数（每人 1 个）、应用数量（每人 10 个，已删除的不算）。 */
@Service
public class QuotaService {
    private final TaskRepository tasks;
    private final ZhiyeProperties props;
    private final JdbcClient jdbc;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.transaction.support.TransactionTemplate txTemplate;

    public QuotaService(TaskRepository tasks, ZhiyeProperties props, JdbcClient jdbc) {
        this.tasks = tasks;
        this.props = props;
        this.jdbc = jdbc;
    }

    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock> locks = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 同一工作空间的「检查配额 + 写入」串行执行：
     * 本机 ReentrantLock 叠加 PostgreSQL 事务级咨询锁（pg_advisory_xact_lock），保证多副本 zhiye-api 并发下严格互斥。
     */
    public <T> T withWorkspaceLock(String ws, java.util.function.Supplier<T> body) {
        var lock = locks.computeIfAbsent(ws, k -> new java.util.concurrent.locks.ReentrantLock());
        lock.lock();
        try {
            if (txTemplate != null && jdbc != null) {
                return txTemplate.execute(status -> {
                    jdbc.sql("select 1 from (select pg_advisory_xact_lock(hashtext(?))) t")
                            .param("zhiye_ws_quota:" + ws).query(Integer.class).single();
                    return body.get();
                });
            }
            return body.get();
        } finally {
            lock.unlock();
        }
    }

    public record Limits(int maxApps, int dailyTaskLimit, int maxConcurrentTasks,
                         int cloudDbQuotaMb, int serviceDbQuotaMb, boolean custom, String note) {}

    /** 查询指定工作空间生效的配额上限（优先读取 workspace_quota 覆盖值，缺省字段回落系统默认配额） */
    public Limits effectiveLimits(String ws) {
        int defApps = props.workspace().maxApps();
        int defDaily = props.workspace().dailyTaskLimit();
        int defConcurrent = props.workspace().maxConcurrentTasks();
        int defCloudDb = props.databaseQuota().cloudDefaultQuotaMb();
        int defSvcDb = props.databaseQuota().serviceDefaultQuotaMb();
        return jdbc.sql("""
                select max_apps, daily_task_limit, max_concurrent_tasks, cloud_db_quota_mb, service_db_quota_mb, note
                from workspace_quota where workspace_id = ?
                """)
                .param(ws)
                .query((rs, i) -> {
                    Integer ma = rs.getObject("max_apps", Integer.class);
                    Integer dt = rs.getObject("daily_task_limit", Integer.class);
                    Integer mc = rs.getObject("max_concurrent_tasks", Integer.class);
                    Integer cd = rs.getObject("cloud_db_quota_mb", Integer.class);
                    Integer sd = rs.getObject("service_db_quota_mb", Integer.class);
                    String note = rs.getString("note");
                    boolean custom = ma != null || dt != null || mc != null || cd != null || sd != null;
                    return new Limits(
                            ma != null ? ma : defApps,
                            dt != null ? dt : defDaily,
                            mc != null ? mc : defConcurrent,
                            cd != null ? cd : defCloudDb,
                            sd != null ? sd : defSvcDb,
                            custom,
                            note);
                })
                .optional()
                .orElse(new Limits(defApps, defDaily, defConcurrent, defCloudDb, defSvcDb, false, null));
    }

    /** 创建或导入应用前检查数量上限。导入中（尚未显示）的应用也计入，失败或取消的导入会被删除、不计入。 */
    public void checkCanCreateApp(String ws) {
        long n = jdbc.sql("select count(*) from app where workspace_id = ? and deleted_at is null").param(ws).query(Long.class).single();
        int max = effectiveLimits(ws).maxApps();
        if (n >= max)
            throw new ApiException(HttpStatus.CONFLICT, "APP_LIMIT", "每人最多 " + max + " 个应用（已删除的不算），请先删除不用的应用再创建");
    }

    /** 当前在用的应用数与上限 */
    public long[] appUsage(String ws) {
        long n = jdbc.sql("select count(*) from app where workspace_id = ? and deleted_at is null").param(ws).query(Long.class).single();
        return new long[]{n, effectiveLimits(ws).maxApps()};
    }

    public void checkCanStart(String ws, boolean writeTask) {
        Limits limits = effectiveLimits(ws);
        if (tasks.countCreatedToday(ws) >= limits.dailyTaskLimit())
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "今天的任务次数已用完，请明天再试");
        int max = limits.maxConcurrentTasks();
        if (tasks.countActiveAll(ws) >= max)
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TASK_LIMIT",
                    "每人同时只能运行 " + max + " 个任务，请等当前任务完成或停止后再试");
    }
}
