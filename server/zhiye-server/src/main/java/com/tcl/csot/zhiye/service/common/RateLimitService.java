package com.tcl.csot.zhiye.service.common;

import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.util.Threads;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 基于 PostgreSQL 事务咨询锁（pg_advisory_xact_lock）的跨实例原子滑动窗口限流器，
 * 无需引入外部缓存中间件即可保证多副本并发请求下的严格计数。
 */
@Service
public class RateLimitService {
    private static final Logger log = LoggerFactory.getLogger(RateLimitService.class);
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final AtomicInteger ops = new AtomicInteger();
    private final AtomicBoolean cleaning = new AtomicBoolean(false);
    private final AtomicInteger maxSeenWindowSeconds = new AtomicInteger(600);

    public RateLimitService(JdbcClient jdbc, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
    }

    public void check(String bucket, int maxRequests, int windowSeconds, String code, String message) {
        if (bucket == null || bucket.isBlank() || maxRequests <= 0) return;
        int safeWindow = Math.max(1, windowSeconds);
        maxSeenWindowSeconds.accumulateAndGet(safeWindow, Math::max);
        boolean[] allowed = {false};
        long[] observedCount = {0};
        tx.executeWithoutResult(status -> {
            // 1) 按桶哈希加事务级咨询锁，保证同一桶内清理→计数→写入严格串行原子执行
            jdbc.sql("select pg_advisory_xact_lock(hashtext('rl:' || ?))").param(bucket).query((rs, i) -> 0).list();
            // 2) 单条原子 CTE 合并清理过期命中 + 统计窗口内命中数 + 条件写入，将事务内往返从 4 次降为 2 次
            jdbc.sql("""
                    with pruned as (
                        delete from rate_limit_hit
                         where bucket = ? and created_at < now() - make_interval(secs => ?)
                    ),
                    cur as (
                        select count(*) as cnt
                          from rate_limit_hit
                         where bucket = ? and created_at >= now() - make_interval(secs => ?)
                    ),
                    ins as (
                        insert into rate_limit_hit (bucket, created_at)
                        select ?, clock_timestamp()
                          from cur
                         where cur.cnt < ?
                        returning 1 as ok
                    )
                    select exists(select 1 from ins) as allowed,
                           (select cnt from cur) as current_count
                    """)
                    .params(bucket, safeWindow, bucket, safeWindow, bucket, maxRequests)
                    .query(rs -> {
                        allowed[0] = rs.getBoolean("allowed");
                        observedCount[0] = rs.getLong("current_count");
                    });
        });
        recordEvent(bucket, allowed[0] ? "allowed" : "rejected", allowed[0] ? null : code,
                safeWindow, maxRequests, observedCount[0]);
        if ((ops.incrementAndGet() & 127) == 0 && cleaning.compareAndSet(false, true)) {
            int hitRetentionSeconds = Math.max(600, Math.max(safeWindow, maxSeenWindowSeconds.get()));
            Threads.start("rate-limit-cleanup", () -> {
                try {
                    jdbc.sql("""
                            delete from rate_limit_hit
                             where ctid in (
                                 select ctid from rate_limit_hit
                                  where created_at < now() - make_interval(secs => ?)
                                  limit 5000
                             )
                            """).param(hitRetentionSeconds).update();
                    jdbc.sql("""
                            delete from rate_limit_event
                             where ctid in (
                                 select ctid from rate_limit_event
                                  where created_at < now() - interval '7 days'
                                  limit 5000
                             )
                            """).update();
                } catch (Exception ex) {
                    log.debug("异步清理限流历史记录失败：{}", ex.getMessage());
                } finally {
                    cleaning.set(false);
                }
            });
        }
        if (!allowed[0]) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, code, message);
        }
    }

    private void recordEvent(String bucket, String outcome, String code,
                             int windowSeconds, int maxRequests, long currentCount) {
        try {
            jdbc.sql("""
                    insert into rate_limit_event (bucket, outcome, code, window_seconds, max_requests, current_count, created_at)
                    values (?, ?, ?, ?, ?, ?, clock_timestamp())
                    """)
                    .params(bucket, outcome, code, Math.max(1, windowSeconds), maxRequests, currentCount)
                    .update();
        } catch (Exception e) {
            log.debug("记录限流事件失败：{}", e.getMessage());
        }
    }
}
