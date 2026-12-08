package com.tcl.csot.zhiye.controller;

import com.tcl.csot.zhiye.service.cloud.FunctionService;
import com.tcl.csot.zhiye.service.common.RuntimeMetricsService;
import com.tcl.csot.zhiye.service.runtime.KubernetesServiceRuntimeProvider;
import com.tcl.csot.zhiye.service.runtime.ScriptRunnerService;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.sql.DataSource;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.lang.management.ThreadMXBean;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 存活/就绪探针与集群内 Prometheus 指标端点（同时在 api:8080 与 site:8083 Profile 生效）：
 * - GET /api/health/live：零 DB 依赖，用于 livenessProbe / startupProbe；
 * - GET /api/health、/api/health/ready：执行轻量 SELECT 1 校验数据库连通性，用于 readinessProbe；
 * - GET /internal/metrics/prometheus：受 {@link com.tcl.csot.zhiye.filter.InternalEndpointFilter} 保护，
 *   仅允许集群内部直连采集（经由外部 Ingress 转发携带代理头时直接返回 404）。
 */
@RestController
public class HealthController {
    private final JdbcClient jdbc;
    private final DataSource dataSource;
    private final RuntimeMetricsService metrics;
    @Autowired(required = false) private FunctionService functionService;
    @Autowired(required = false) private ScriptRunnerService scriptRunnerService;
    @Autowired(required = false) private AppAssistantController appAssistantController;
    @Autowired(required = false) private KubernetesServiceRuntimeProvider k8sServiceRuntimeProvider;

    @Autowired
    public HealthController(
            @Autowired(required = false) JdbcClient jdbc,
            @Autowired(required = false) DataSource dataSource,
            @Autowired(required = false) RuntimeMetricsService metrics) {
        this.jdbc = jdbc;
        this.dataSource = dataSource;
        this.metrics = metrics;
    }

    @GetMapping("/api/health/live")
    public Map<String, Object> live() {
        return Map.of("status", "UP");
    }

    @GetMapping({"/api/health", "/api/health/ready"})
    public ResponseEntity<Map<String, Object>> ready() {
        Map<String, Object> body = new LinkedHashMap<>();
        if (jdbc == null) {
            body.put("status", "UP");
            body.put("db", "NOT_CONFIGURED");
            return ResponseEntity.ok(body);
        }
        try {
            jdbc.sql("SELECT 1").query(Integer.class).single();
            body.put("status", "UP");
            body.put("db", "UP");
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            body.put("status", "DOWN");
            body.put("db", "DOWN");
            String msg = e.getMessage();
            body.put("error", msg == null || msg.isBlank() ? e.getClass().getSimpleName() : e.getClass().getSimpleName() + ": " + msg);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
        }
    }

    @GetMapping(value = "/internal/metrics/prometheus", produces = "text/plain; version=0.0.4; charset=utf-8")
    public String internalPrometheus() {
        StringBuilder sb = new StringBuilder(1024);

        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        long heapUsed = Math.max(0L, heap.getUsed());
        long heapMax = Math.max(0L, heap.getMax());
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        double uptimeSec = ManagementFactory.getRuntimeMXBean().getUptime() / 1000.0;

        sb.append("# HELP zhiye_jvm_heap_used_bytes JVM heap memory currently used in bytes\n");
        sb.append("# TYPE zhiye_jvm_heap_used_bytes gauge\n");
        sb.append("zhiye_jvm_heap_used_bytes ").append(heapUsed).append('\n');

        sb.append("# HELP zhiye_jvm_heap_max_bytes JVM maximum heap memory in bytes\n");
        sb.append("# TYPE zhiye_jvm_heap_max_bytes gauge\n");
        sb.append("zhiye_jvm_heap_max_bytes ").append(heapMax).append('\n');

        sb.append("# HELP zhiye_jvm_threads_live Current number of live JVM threads\n");
        sb.append("# TYPE zhiye_jvm_threads_live gauge\n");
        sb.append("zhiye_jvm_threads_live ").append(threads.getThreadCount()).append('\n');

        sb.append("# HELP zhiye_jvm_threads_daemon Current number of live daemon JVM threads\n");
        sb.append("# TYPE zhiye_jvm_threads_daemon gauge\n");
        sb.append("zhiye_jvm_threads_daemon ").append(threads.getDaemonThreadCount()).append('\n');

        sb.append("# HELP zhiye_process_uptime_seconds JVM process uptime in seconds\n");
        sb.append("# TYPE zhiye_process_uptime_seconds gauge\n");
        sb.append("zhiye_process_uptime_seconds ").append(String.format(Locale.ROOT, "%.3f", uptimeSec)).append('\n');

        HikariDataSource hikari = unwrapHikari(dataSource);
        if (hikari != null) {
            HikariPoolMXBean pool = hikari.getHikariPoolMXBean();
            int active = pool != null ? pool.getActiveConnections() : 0;
            int idle = pool != null ? pool.getIdleConnections() : 0;
            int pending = pool != null ? pool.getThreadsAwaitingConnection() : 0;
            int total = pool != null ? pool.getTotalConnections() : 0;
            int max = hikari.getMaximumPoolSize();

            sb.append("# HELP zhiye_db_pool_active Active HikariCP database connections\n");
            sb.append("# TYPE zhiye_db_pool_active gauge\n");
            sb.append("zhiye_db_pool_active ").append(active).append('\n');

            sb.append("# HELP zhiye_db_pool_idle Idle HikariCP database connections\n");
            sb.append("# TYPE zhiye_db_pool_idle gauge\n");
            sb.append("zhiye_db_pool_idle ").append(idle).append('\n');

            sb.append("# HELP zhiye_db_pool_pending Threads awaiting a HikariCP database connection\n");
            sb.append("# TYPE zhiye_db_pool_pending gauge\n");
            sb.append("zhiye_db_pool_pending ").append(pending).append('\n');

            sb.append("# HELP zhiye_db_pool_total Total HikariCP database connections\n");
            sb.append("# TYPE zhiye_db_pool_total gauge\n");
            sb.append("zhiye_db_pool_total ").append(total).append('\n');

            sb.append("# HELP zhiye_db_pool_max Configured maximum HikariCP pool size\n");
            sb.append("# TYPE zhiye_db_pool_max gauge\n");
            sb.append("zhiye_db_pool_max ").append(max).append('\n');
        }

        if (functionService != null) {
            sb.append("# HELP zhiye_functions_active Active concurrent Deno cloud function invocations\n");
            sb.append("# TYPE zhiye_functions_active gauge\n");
            sb.append("zhiye_functions_active ").append(functionService.activeInvocations()).append('\n');
            sb.append("# HELP zhiye_functions_max Configured max concurrent Deno cloud function invocations\n");
            sb.append("# TYPE zhiye_functions_max gauge\n");
            sb.append("zhiye_functions_max ").append(functionService.maxConcurrency()).append('\n');
            sb.append("# HELP zhiye_functions_rejected_total Total cloud function invocations rejected due to concurrency limit\n");
            sb.append("# TYPE zhiye_functions_rejected_total counter\n");
            sb.append("zhiye_functions_rejected_total ").append(functionService.rejectedInvocations()).append('\n');
        }
        if (scriptRunnerService != null) {
            sb.append("# HELP zhiye_scripts_active Active concurrent script runs\n");
            sb.append("# TYPE zhiye_scripts_active gauge\n");
            sb.append("zhiye_scripts_active ").append(scriptRunnerService.activeRuns()).append('\n');
            sb.append("# HELP zhiye_scripts_max Configured max concurrent script runs\n");
            sb.append("# TYPE zhiye_scripts_max gauge\n");
            sb.append("zhiye_scripts_max ").append(scriptRunnerService.maxConcurrency()).append('\n');
            sb.append("# HELP zhiye_scripts_rejected_total Total script runs rejected due to concurrency limit\n");
            sb.append("# TYPE zhiye_scripts_rejected_total counter\n");
            sb.append("zhiye_scripts_rejected_total ").append(scriptRunnerService.rejectedRuns()).append('\n');
        }
        if (appAssistantController != null) {
            sb.append("# HELP zhiye_assistant_streams_active Active concurrent app assistant SSE streams\n");
            sb.append("# TYPE zhiye_assistant_streams_active gauge\n");
            sb.append("zhiye_assistant_streams_active ").append(appAssistantController.activeChats()).append('\n');
            sb.append("# HELP zhiye_assistant_streams_max Configured max concurrent app assistant SSE streams\n");
            sb.append("# TYPE zhiye_assistant_streams_max gauge\n");
            sb.append("zhiye_assistant_streams_max ").append(appAssistantController.maxConcurrency()).append('\n');
        }
        if (k8sServiceRuntimeProvider != null) {
            sb.append("# HELP zhiye_kaniko_builds_active Active concurrent Kaniko service image builds\n");
            sb.append("# TYPE zhiye_kaniko_builds_active gauge\n");
            sb.append("zhiye_kaniko_builds_active ").append(k8sServiceRuntimeProvider.activeBuilds()).append('\n');
            sb.append("# HELP zhiye_kaniko_builds_max Configured max concurrent Kaniko service image builds\n");
            sb.append("# TYPE zhiye_kaniko_builds_max gauge\n");
            sb.append("zhiye_kaniko_builds_max ").append(k8sServiceRuntimeProvider.maxBuildConcurrency()).append('\n');
        }

        if (metrics != null) {
            String platformMetrics = metrics.prometheusCached();
            if (platformMetrics != null && !platformMetrics.isEmpty()) {
                sb.append(platformMetrics);
                if (!platformMetrics.endsWith("\n")) {
                    sb.append('\n');
                }
            }
        }
        return sb.toString();
    }

    private static HikariDataSource unwrapHikari(DataSource ds) {
        if (ds == null) return null;
        if (ds instanceof HikariDataSource h) return h;
        try {
            if (ds.isWrapperFor(HikariDataSource.class)) {
                return ds.unwrap(HikariDataSource.class);
            }
        } catch (Exception ignored) {
        }
        return null;
    }
}
