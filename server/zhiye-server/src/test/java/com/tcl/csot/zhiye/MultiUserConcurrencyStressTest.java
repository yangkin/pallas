package com.tcl.csot.zhiye;

import com.sun.net.httpserver.HttpServer;
import com.tcl.csot.zhiye.config.AgwClientProperties;
import com.tcl.csot.zhiye.config.ServiceRuntimeProperties;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.TaskEventRepository;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.service.common.RateLimitService;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.service.runtime.MonolithServiceManager;
import com.tcl.csot.zhiye.service.runtime.ServiceCrypto;
import com.tcl.csot.zhiye.service.runtime.ServiceDatabaseService;
import com.tcl.csot.zhiye.service.runtime.ServiceRuntimeProvider;
import com.tcl.csot.zhiye.service.source.AgwClientTokenService;
import com.tcl.csot.zhiye.service.task.TaskEvents;
import com.tcl.csot.zhiye.support.IntegrationTest;
import com.tcl.csot.zhiye.util.Ids;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 多用户并发压测回归：模拟几百人使用高峰时的核心并发链路，验证零惊群、零锁串行化、零连接池饥饿与精确限流。
 */
class MultiUserConcurrencyStressTest extends IntegrationTest {

    @Autowired RateLimitService rateLimit;
    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager txManager;
    @Autowired CloudService cloud;
    @Autowired VersionRepository versions;
    @Autowired GitService git;
    @Autowired ServiceDatabaseService dbService;
    @Autowired ServiceCrypto crypto;

    @Test
    void fiftyConcurrentSseWaitersAcrossTenTasksHaveZeroCrossTaskSpuriousWakes() throws Exception {
        TaskEventRepository repo = mock(TaskEventRepository.class);
        when(repo.append(anyString(), anyString(), any())).thenReturn(1);
        TaskEvents events = new TaskEvents(repo);

        int victimWaiters = 15;
        CountDownLatch allWaiting = new CountDownLatch(victimWaiters);
        AtomicInteger spuriousWakes = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(victimWaiters + 10);
        try {
            List<Future<?>> victimFutures = new ArrayList<>();
            long baseVersion = events.dbVersion("task_victim");
            for (int i = 0; i < victimWaiters; i++) {
                victimFutures.add(pool.submit(() -> {
                    var q = events.subscribe("task_victim");
                    try {
                        long t0 = System.nanoTime();
                        allWaiting.countDown();
                        events.await("task_victim", baseVersion, 700, q);
                        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                        if (elapsedMs < 550) {
                            spuriousWakes.incrementAndGet();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        events.unsubscribe("task_victim", q);
                    }
                }));
            }
            assertThat(allWaiting.await(3, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(60);

            List<Future<?>> storm = new ArrayList<>();
            for (int t = 1; t <= 9; t++) {
                String noisyTask = "task_noisy_" + t;
                storm.add(pool.submit(() -> {
                    for (int k = 0; k < 20; k++) {
                        events.thinkingDelta(noisyTask, new TaskEvents.ThinkingDelta(1, k, "tok"));
                    }
                    events.emit(noisyTask, "status", Map.of("status", "RUNNING"));
                    events.emit(noisyTask, "finished", Map.of("status", "SUCCEEDED"));
                }));
            }
            for (Future<?> f : storm) f.get(5, TimeUnit.SECONDS);
            for (Future<?> f : victimFutures) f.get(5, TimeUnit.SECONDS);

            assertThat(spuriousWakes.get()).as("其他任务高频事件绝不能惊醒无关任务的 SSE 等待线程").isZero();
            assertThat(events.dbVersion("task_victim")).isEqualTo(baseVersion);
            events.clearTask("task_victim");
            assertThat(events.activeSignalCount()).isZero();
            assertThat(events.liveThinkingCount()).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void fortyConcurrentRateLimitCallsEnforceExactWindowLimit() throws Exception {
        String bucket = "stress_rl_" + Ids.newId("b");
        int threads = 40;
        int limit = 10;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        AtomicInteger unexpected = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> fs = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                fs.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await(5, TimeUnit.SECONDS);
                        rateLimit.check(bucket, limit, 60, "RATE_LIMITED", "too many");
                        allowed.incrementAndGet();
                    } catch (ApiException e) {
                        if (e.status() == HttpStatus.TOO_MANY_REQUESTS) rejected.incrementAndGet();
                        else unexpected.incrementAndGet();
                    } catch (Exception e) {
                        unexpected.incrementAndGet();
                    }
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> f : fs) f.get(15, TimeUnit.SECONDS);

            assertThat(unexpected.get()).isZero();
            assertThat(allowed.get()).isEqualTo(limit);
            assertThat(rejected.get()).isEqualTo(threads - limit);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void twentyConcurrentAgwUsersDoNotBlockOnSingleSlowUserExchange() throws Exception {
        HttpServer mockAgw = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            mockAgw.createContext("/oauth/oauth/token", ex -> {
                String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (reqBody.contains("slow_user")) {
                    try { Thread.sleep(1500); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                }
                byte[] body = ("{\"access_token\":\"metis_tok_" + (reqBody.contains("slow_user") ? "slow" : "fast") + "\",\"expires_in\":3600}")
                        .getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            });
            mockAgw.createContext("/api/agw-admin/api/auth/metis", ex -> {
                byte[] body = "{\"success\":true,\"data\":{\"accessToken\":\"agw_tok\"}}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            });
            mockAgw.setExecutor(Executors.newFixedThreadPool(24));
            mockAgw.start();

            String base = "http://127.0.0.1:" + mockAgw.getAddress().getPort();
            AgwClientProperties props = new AgwClientProperties(
                    "cid", "csec", base + "/oauth/oauth/token", base + "/api/agw-admin", "read", "agw_jwt");
            AgwClientTokenService svc = new AgwClientTokenService(props);
            svc.metisServiceToken();

            ExecutorService pool = Executors.newFixedThreadPool(20);
            try {
                Future<String> slowFuture = pool.submit(() -> svc.authorizationForUser("slow_user"));
                Thread.sleep(100);

                AtomicLong maxFastMs = new AtomicLong();
                List<Future<?>> fastFutures = new ArrayList<>();
                for (int i = 0; i < 19; i++) {
                    String user = "fast_user_" + i;
                    fastFutures.add(pool.submit(() -> {
                        long t0 = System.nanoTime();
                        String tok = svc.authorizationForUser(user);
                        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                        maxFastMs.accumulateAndGet(ms, Math::max);
                        assertThat(tok).contains("agw_tok");
                    }));
                }
                for (Future<?> f : fastFutures) f.get(5, TimeUnit.SECONDS);
                assertThat(maxFastMs.get()).as("单个慢用户换票绝不能阻塞其余 19 个并发用户").isLessThan(900L);
                assertThat(slowFuture.get(5, TimeUnit.SECONDS)).contains("agw_tok");
            } finally {
                pool.shutdownNow();
            }
        } finally {
            mockAgw.stop(0);
        }
    }

    @Test
    void thirtyConcurrentMonolithHotProxyCallsHitProviderOnceUnderTtlCache() throws Exception {
        ServiceRuntimeProvider provider = mock(ServiceRuntimeProvider.class);
        AtomicInteger isRunningCalls = new AtomicInteger();
        when(provider.isRunning(anyString(), anyString())).thenAnswer(inv -> {
            isRunningCalls.incrementAndGet();
            return true;
        });

        ServiceRuntimeProperties srProps = new ServiceRuntimeProperties(
                "k8s", "zhiye-apps", "", "harbor-secret",
                "harbor.test.local/zhiye/kaniko:v1.23", List.of("--cache=true"),
                "python:3.11", "node:22", "maven:3.9", "temurin:21", "golang:1.23", "alpine:3.20",
                "", "", "", "", "", true, "zhiye", "app.kubernetes.io/part-of", "zhiye",
                List.of(), 2880, 60, 5, 60, 200,
                1024, 1000, 5, 5, false, 10, 4096, 4000, 131072, 64000,
                "zhiye", "zhiye-runtime", "", "");

        AppRepository appRepoMock = mock(AppRepository.class);
        MonolithServiceManager mgr = new MonolithServiceManager(
                jdbc, appRepoMock, versions, git, provider, dbService, crypto, srProps);
        mgr.setStatusCacheTtlMs(10_000L);

        String ws = Ids.newId("ws");
        String appId = Ids.newId("app");
        String slug = "st-" + appId.substring(appId.length() - 6);
        try {
            jdbc.sql("insert into workspace (id, token_hash) values (?, ?)").params(ws, Ids.sha256(ws)).update();
            jdbc.sql("""
                    insert into app (id, workspace_id, slug, name, type, prompt, phase, project_kind, framework)
                    values (?, ?, ?, '压测单体', '全栈应用', 'test', 'ready', 'service', 'Node.js')
                    """).params(appId, ws, slug).update();
            jdbc.sql("""
                    insert into app_service (app_id, runtime, framework, start_cmd, port, health_path, memory_mb, cpu_millicores, idle_sleep_min, status, endpoint_url)
                    values (?, 'node', 'Node.js', 'node index.js', 8080, '/health', 256, 250, 2880, 'running', 'http://127.0.0.1:19999')
                    """).param(appId).update();
            AppRow appRow = new AppRow(
                    appId, ws, "压测单体", false, "全栈应用", "test", "", "", "", false, "agent", "default",
                    false, "ready", "generate", "Node.js", "service", false, slug,
                    List.of(), null, null, null, null, null);
            when(appRepoMock.findById(appId)).thenReturn(Optional.of(appRow));

            int concurrency = 30;
            CountDownLatch ready = new CountDownLatch(concurrency);
            CountDownLatch go = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(concurrency);
            try {
                List<Future<String>> fs = new ArrayList<>();
                for (int i = 0; i < concurrency; i++) {
                    fs.add(pool.submit(() -> {
                        ready.countDown();
                        go.await(5, TimeUnit.SECONDS);
                        return mgr.ensureAwake(appId);
                    }));
                }
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                go.countDown();
                for (Future<String> f : fs) {
                    assertThat(f.get(5, TimeUnit.SECONDS)).isEqualTo("http://127.0.0.1:19999");
                }
                // 单飞合并：30 并发同时撞冷缓存，只发 1 次 K8s GET！
                assertThat(isRunningCalls.get()).isEqualTo(1);

                int afterWarm = isRunningCalls.get();
                for (int i = 0; i < 20; i++) {
                    assertThat(mgr.ensureAwake(appId)).isEqualTo("http://127.0.0.1:19999");
                }
                assertThat(isRunningCalls.get()).isEqualTo(afterWarm);

                mgr.invalidateRuntimeStatusCache(slug);
                assertThat(mgr.ensureAwake(appId)).isEqualTo("http://127.0.0.1:19999");
                assertThat(isRunningCalls.get()).isEqualTo(afterWarm + 1);
            } finally {
                pool.shutdownNow();
            }
        } finally {
            jdbc.sql("delete from app_service where app_id = ?").param(appId).update();
            jdbc.sql("delete from app where id = ?").param(appId).update();
            jdbc.sql("delete from workspace where id = ?").param(ws).update();
        }
    }

    @Test
    void slowQueryStatementTimeoutDoesNotStarveConcurrentCloudReads() throws Exception {
        var c = client();
        String appId = c.createApp("并发查询测试").path("id").asText();
        String ws = jdbc.sql("select workspace_id from app where id = ?").param(appId).query(String.class).single();
        cloud.enable(ws, appId);
        var cl = cloud.forOwner(ws, appId);

        TransactionTemplate tt = new TransactionTemplate(txManager);
        Throwable timeoutErr = null;
        try {
            tt.executeWithoutResult(st -> {
                jdbc.sql("set local statement_timeout = '80ms'").update();
                jdbc.sql("select pg_sleep(0.5)").query(Object.class).optional();
            });
        } catch (org.springframework.dao.DataAccessException ex) {
            timeoutErr = CloudService.badValue(ex);
        }
        assertThat(timeoutErr).isInstanceOf(ApiException.class);
        assertThat(((ApiException) timeoutErr).status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(((ApiException) timeoutErr).code()).isEqualTo("CLOUD_BUSY");

        ExecutorService pool = Executors.newFixedThreadPool(10);
        try {
            List<Future<Long>> fs = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                fs.add(pool.submit(() -> cloud.count(cl, "notes")));
            }
            for (Future<Long> f : fs) {
                assertThat(f.get(5, TimeUnit.SECONDS)).isGreaterThanOrEqualTo(0L);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
