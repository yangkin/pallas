package com.tcl.csot.zhiye;

import com.tcl.csot.zhiye.config.ServiceRuntimeProperties;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.entity.VersionRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.handler.GlobalExceptionHandler;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.TaskEventRepository;
import com.tcl.csot.zhiye.repository.TaskRepository;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.service.app.Views;
import com.tcl.csot.zhiye.service.cloud.CloudPolicy;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.service.cloud.FunctionService;
import com.tcl.csot.zhiye.service.llm.UsageHook;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.service.runtime.KubernetesServiceRuntimeProvider;
import com.tcl.csot.zhiye.service.runtime.MonolithServiceManager;
import com.tcl.csot.zhiye.service.runtime.ScriptRunnerService;
import com.tcl.csot.zhiye.service.runtime.ServiceCrypto;
import com.tcl.csot.zhiye.service.runtime.ServiceDatabaseService;
import com.tcl.csot.zhiye.service.runtime.ServiceRuntimeProvider;
import com.tcl.csot.zhiye.service.task.TaskEvents;
import com.tcl.csot.zhiye.service.task.TaskService;
import com.tcl.csot.zhiye.support.IntegrationTest;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.util.ServerPort;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 容量与并发稳定性加固测试：
 * 1. TaskEvents 按 taskId 精确唤醒隔离与 thinkingDelta 不触发 DB 版本递增；
 * 2. FunctionService 并发信号量限流（429 FN_CONCURRENCY_LIMIT）、失败释放许可及 ZHIYE_DENO_DIR 覆盖；
 * 3. ScriptRunnerService 并发信号量限流（429 SCRIPT_CONCURRENCY_LIMIT）、许可释放及 Node 堆内存上限注入；
 * 4. MonolithServiceManager 运行态短 TTL 缓存失效、platformActiveUsage 计入预览槽位、Kaniko 并发构建信号量（429 SERVICE_BUILD_BUSY）、GlobalExceptionHandler 429/503 Retry-After；
 * 5. TaskRepository / TaskService / Views 全局任务队列位置、深度、等待估算及 maxQueueDepth 硬上限（429 TASK_QUEUE_FULL）。
 */
@EnableKubernetesMockClient(crud = true)
class CapacityRuntimeHardeningTest extends IntegrationTest {
    KubernetesClient k8sClient;

    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired TaskRepository taskRepo;
    @Autowired TaskService taskService;
    @Autowired Views views;
    @Autowired AppRepository apps;
    @Autowired VersionRepository versions;
    @Autowired GitService git;
    @Autowired ZhiyeProperties zhiyeProps;
    @Autowired ServiceDatabaseService dbService;
    @Autowired ServiceCrypto crypto;
    @Autowired MonolithServiceManager monolithManager;
    @Autowired FunctionService functionService;

    @Test
    void taskEventsIsolatesWakeByTaskIdAndSeparatesThinkingDeltaFromDbVersion() throws Exception {
        TaskEventRepository repo = mock(TaskEventRepository.class);
        when(repo.append(anyString(), anyString(), any())).thenReturn(1);
        TaskEvents events = new TaskEvents(repo);

        long v0 = events.dbVersion("task_a");
        assertThat(v0).isZero();

        // thinkingDelta 不递增 dbVersion，但写入内存思考缓冲
        events.thinkingDelta("task_a", new TaskEvents.ThinkingDelta(1, 0, "hello "));
        assertThat(events.dbVersion("task_a")).isEqualTo(v0);
        assertThat(events.liveThinking("task_a", 1)).isEqualTo("hello ");

        // emit 与 updatePayload 必须递增 dbVersion
        events.emit("task_a", "status", Map.of("status", "RUNNING"));
        long v1 = events.dbVersion("task_a");
        assertThat(v1).isGreaterThan(v0);

        events.updatePayload("task_a", 1, Map.of("text", "hello"));
        long v2 = events.dbVersion("task_a");
        assertThat(v2).isGreaterThan(v1);

        // 按 taskId 唤醒隔离：task_b 的 emit / thinkingDelta 绝不唤醒等待 task_a 的线程
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch woke = new CountDownLatch(1);
        Thread waiter = new Thread(() -> {
            started.countDown();
            try {
                events.await("task_a", v2, 2000L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                woke.countDown();
            }
        }, "test-task-a-waiter");
        waiter.setDaemon(true);
        waiter.start();
        assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(60L);

        events.emit("task_b", "status", Map.of("status", "RUNNING"));
        events.thinkingDelta("task_b", new TaskEvents.ThinkingDelta(1, 0, "other"));
        assertThat(woke.await(180L, TimeUnit.MILLISECONDS))
                .as("向 task_b 发事件不应惊醒等待 task_a 的线程")
                .isFalse();

        // 向 task_a 发送纯 thinkingDelta：立即唤醒 task_a 等待线程，同时 dbVersion 保持不变
        events.thinkingDelta("task_a", new TaskEvents.ThinkingDelta(1, 6, "world"));
        assertThat(woke.await(500L, TimeUnit.MILLISECONDS))
                .as("向 task_a 发 thinkingDelta 应立即唤醒等待线程")
                .isTrue();
        assertThat(events.dbVersion("task_a")).isEqualTo(v2);
        waiter.join(1000L);

        // finished / clearTask 清理内存缓冲与空闲信号，无内存泄漏
        events.emit("task_a", "finished", Map.of("status", "SUCCEEDED"));
        events.clearTask("task_a");
        events.clearTask("task_b");
        assertThat(events.liveThinking("task_a", 1)).isNull();
        assertThat(events.activeSignalCount()).isZero();
    }

    @Test
    void functionServiceConcurrencySemaphoreRejectsOverflowReleasesOnFailureAndHonorsDenoDir(@TempDir Path tempDir) throws Exception {
        // 1. DENO_DIR 覆盖优先级：属性配置 > ZHIYE_DENO_DIR > 默认 runtime/deno-cache
        Path defaultDir = tempDir.resolve("default-deno");
        assertThat(FunctionService.resolveDenoDir("", "/tmp/env-deno-cache", defaultDir))
                .isEqualTo(Path.of("/tmp/env-deno-cache"));
        assertThat(FunctionService.resolveDenoDir("/tmp/prop-deno-cache", "/tmp/env-deno-cache", defaultDir))
                .isEqualTo(Path.of("/tmp/prop-deno-cache"));
        assertThat(FunctionService.resolveDenoDir("", "", defaultDir))
                .isEqualTo(defaultDir);

        try {
            functionService.setDenoDirOverrideForTest(tempDir.resolve("custom-deno-dir").toString());
            assertThat(functionService.resolveDenoDir()).isEqualTo(tempDir.resolve("custom-deno-dir"));
        } finally {
            functionService.setDenoDirOverrideForTest("");
        }

        // 2. 使用可控假 deno 脚本验证并发信号量拒绝（429 FN_CONCURRENCY_LIMIT）及失败后准确释放许可
        Path fakeDeno = tempDir.resolve("fake-deno.sh");
        Files.writeString(fakeDeno, "#!/bin/sh\nsleep 0.6\nexit 1\n", StandardCharsets.UTF_8);
        assertThat(fakeDeno.toFile().setExecutable(true)).isTrue();

        VersionRepository mockVersions = mock(VersionRepository.class);
        GitService mockGit = mock(GitService.class);
        AppRepository mockApps = mock(AppRepository.class);
        CloudService mockCloud = mock(CloudService.class);
        UsageHook mockUsage = mock(UsageHook.class);
        JdbcClient mockJdbc = mock(JdbcClient.class);

        VersionRow ver = new VersionRow("ver_fn1", "app_fn1", 1, "V1", "code", "commit_1", "tree_1",
                null, null, null, null, false, null, Instant.now());
        when(mockVersions.find("ver_fn1")).thenReturn(Optional.of(ver));
        when(mockGit.readFile("app_fn1", "commit_1", "functions/demo.ts"))
                .thenReturn(Optional.of("export default async () => ({ ok: true });".getBytes(StandardCharsets.UTF_8)));
        when(mockCloud.readPoliciesMeta("app_fn1", "ver_fn1")).thenReturn(CloudPolicy.ParsedPolicies.EMPTY);
        when(mockCloud.sign(anyString())).thenReturn("sig");

        FunctionService fn = new FunctionService(zhiyeProps, new ServerPort(), mockGit, mockVersions, mockApps,
                mockCloud, mockJdbc, mockUsage, fakeDeno.toString());
        fn.setConcurrencyForTest(1, 80L);
        fn.setDenoDirOverrideForTest(tempDir.resolve("fn-deno-cache").toString());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Throwable> f1 = pool.submit(() -> {
                try {
                    fn.call("app_fn1", "ver_fn1", "demo", Json.obj(), CloudPolicy.Who.ANON);
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            });

            long deadline = System.currentTimeMillis() + 3000L;
            while (fn.activeInvocations() < 1 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }
            assertThat(fn.activeInvocations()).isEqualTo(1);

            // 第二个并发请求超时拿不到许可 → 429 FN_CONCURRENCY_LIMIT
            assertThatThrownBy(() -> fn.call("app_fn1", "ver_fn1", "demo", Json.obj(), CloudPolicy.Who.ANON))
                    .isInstanceOf(ApiException.class)
                    .satisfies(ex -> {
                        ApiException ae = (ApiException) ex;
                        assertThat(ae.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                        assertThat(ae.code()).isEqualTo("FN_CONCURRENCY_LIMIT");
                    });
            assertThat(fn.rejectedInvocations()).isEqualTo(1L);

            // 第一个请求以失败结束（fake-deno exit 1 -> FN_CRASHED）后，许可必须干净释放
            Throwable err1 = f1.get(5, TimeUnit.SECONDS);
            assertThat(err1).isInstanceOf(ApiException.class);
            assertThat(((ApiException) err1).code()).isEqualTo("FN_CRASHED");
            assertThat(fn.activeInvocations()).isZero();

            // 后续请求可重新拿到许可执行（不会误报 FN_CONCURRENCY_LIMIT）
            assertThatThrownBy(() -> fn.call("app_fn1", "ver_fn1", "demo", Json.obj(), CloudPolicy.Who.ANON))
                    .isInstanceOf(ApiException.class)
                    .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("FN_CRASHED"));
            assertThat(fn.activeInvocations()).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void scriptRunnerServiceConcurrencySemaphoreAndNodeHeapLimit() throws Exception {
        String wsId = Ids.newId("ws");
        String appId = Ids.newId("app");
        String slug = "scr-" + appId.substring(appId.length() - 6);
        ScriptRunnerService runner = new ScriptRunnerService(apps, versions, git, zhiyeProps, jdbc);
        runner.setConcurrencyForTest(1, 80L);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            jdbc.sql("insert into workspace (id, token_hash) values (?, ?)").params(wsId, Ids.sha256(wsId)).update();
            git.initEmpty(appId);
            Path tmp = Files.createTempDirectory("cap-script-");
            VersionRow ver;
            try {
                git.checkout(appId, null, tmp, "script");
                Files.writeString(tmp.resolve("work.mjs"), """
                        const delay = Number(process.argv[2] || '0');
                        setTimeout(() => {
                          console.log('NODE_OPTS=' + (process.env.NODE_OPTIONS || ''));
                        }, delay);
                        """, StandardCharsets.UTF_8);
                var cr = git.commitWorkspace(appId, tmp, "script v1", "t_scr");
                apps.insert(new AppRow(appId, wsId, "并发限流脚本测试", false, "日常开发", "", "test", "", "",
                        false, "agent", "auto", false, "ready", "import", "Node.js 脚本", "script",
                        true, slug, List.of(), null, null, null, null, null));
                ver = versions.insert(appId, "V1", "import", cr.commit(), cr.tree(), null, null, null, null);
                jdbc.sql("update app set current_version_id = ? where id = ?").params(ver.id(), appId).update();
            } finally {
                GitService.deleteRecursively(tmp);
            }

            Future<Map<String, Object>> f1 = pool.submit(() ->
                    runner.run(wsId, appId, ver.id(), "work.mjs", "600", null, null, 5));

            long deadline = System.currentTimeMillis() + 3000L;
            while (runner.activeRuns() < 1 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }
            assertThat(runner.activeRuns()).isEqualTo(1);

            // 第二个并发请求超出上限 → 429 SCRIPT_CONCURRENCY_LIMIT
            assertThatThrownBy(() -> runner.run(wsId, appId, ver.id(), "work.mjs", "0", null, null, 5))
                    .isInstanceOf(ApiException.class)
                    .satisfies(ex -> {
                        ApiException ae = (ApiException) ex;
                        assertThat(ae.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                        assertThat(ae.code()).isEqualTo("SCRIPT_CONCURRENCY_LIMIT");
                    });
            assertThat(runner.rejectedRuns()).isEqualTo(1L);

            // 第一个脚本执行成功并自动注入 NODE_OPTIONS=--max-old-space-size=256
            Map<String, Object> r1 = f1.get(10, TimeUnit.SECONDS);
            assertThat(r1.get("exitCode")).isEqualTo(0);
            assertThat(String.valueOf(r1.get("stdout"))).contains("--max-old-space-size=256");
            assertThat(runner.activeRuns()).isZero();

            // 许可已释放，后续脚本可正常执行
            Map<String, Object> r2 = runner.run(wsId, appId, ver.id(), "work.mjs", "0", null, null, 5);
            assertThat(r2.get("exitCode")).isEqualTo(0);
            assertThat(runner.activeRuns()).isZero();
        } finally {
            pool.shutdownNow();
            runner.shutdownIoPool();
            jdbc.sql("delete from script_run where app_id = ?").param(appId).update();
            jdbc.sql("update app set current_version_id = null, published_version_id = null where id = ?").param(appId).update();
            jdbc.sql("delete from version where app_id = ?").param(appId).update();
            jdbc.sql("delete from app where id = ?").param(appId).update();
            jdbc.sql("delete from workspace where id = ?").param(wsId).update();
            git.deleteRepo(appId);
        }
    }

    @Test
    void monolithStatusCachePreviewQuotaKanikoSemaphoreAndRetryAfter(@TempDir Path srcDir) throws Exception {
        // 1. MonolithServiceManager 运行状态短 TTL 缓存避免重复 K8s GET，并支持手动失效与 sleep 失效
        AtomicInteger isRunningCalls = new AtomicInteger(0);
        ServiceRuntimeProvider spyProvider = new ServiceRuntimeProvider() {
            @Override public String name() { return "k8s"; }
            @Override public DeployResult deploy(DeploySpec spec) { throw new UnsupportedOperationException(); }
            @Override public String wake(DeploySpec spec, String imageRef) { throw new UnsupportedOperationException(); }
            @Override public void sleep(String appId, String slug) { }
            @Override public void stop(String appId, String slug) { }
            @Override public void destroy(String appId, String slug) { }
            @Override public String logs(String appId, String slug, int tail) { return ""; }
            @Override public boolean isRunning(String appId, String slug) {
                isRunningCalls.incrementAndGet();
                return true;
            }
        };
        ServiceRuntimeProperties noHarborProps = k8sProps("");
        MonolithServiceManager cachedMgr = new MonolithServiceManager(
                jdbc, apps, versions, git, spyProvider, dbService, crypto, noHarborProps);
        cachedMgr.setStatusCacheTtlMs(5000L);

        for (int i = 0; i < 5; i++) {
            assertThat(cachedMgr.isRunningNow("app_c1", "slug-c1")).isTrue();
        }
        assertThat(isRunningCalls.get()).as("5 秒 TTL 内 5 次探活应只打 1 次 provider").isEqualTo(1);

        cachedMgr.invalidateRuntimeStatusCache("slug-c1");
        assertThat(cachedMgr.isRunningNow("app_c1", "slug-c1")).isTrue();
        assertThat(isRunningCalls.get()).as("主动失效后应重新探测 provider").isEqualTo(2);

        // 验证 sleep 操作自动失效缓存
        String sleepWs = Ids.newId("ws");
        String sleepApp = Ids.newId("app");
        String sleepSlug = "slp-" + sleepApp.substring(sleepApp.length() - 6);
        try {
            jdbc.sql("insert into workspace (id, token_hash) values (?, ?)").params(sleepWs, Ids.sha256(sleepWs)).update();
            jdbc.sql("""
                    insert into app (id, workspace_id, slug, name, type, prompt, phase, project_kind, framework)
                    values (?, ?, ?, '缓存休眠测试', '全栈应用', 'test', 'ready', 'service', 'Node.js')
                    """).params(sleepApp, sleepWs, sleepSlug).update();
            jdbc.sql("""
                    insert into app_service (app_id, runtime, framework, start_cmd, port, health_path, memory_mb, cpu_millicores, idle_sleep_min, status)
                    values (?, 'node', 'Node.js', 'node index.js', 8080, '/health', 512, 500, 2880, 'running')
                    """).param(sleepApp).update();

            int beforeSleepCalls = isRunningCalls.get();
            assertThat(cachedMgr.isRunningNow(sleepApp, sleepSlug)).isTrue();
            assertThat(isRunningCalls.get()).isEqualTo(beforeSleepCalls + 1);
            // 再次调用命中缓存
            assertThat(cachedMgr.isRunningNow(sleepApp, sleepSlug)).isTrue();
            assertThat(isRunningCalls.get()).isEqualTo(beforeSleepCalls + 1);
            // 执行 sleep → 缓存失效 → 下次 isRunningNow 重新查 provider
            cachedMgr.sleep(sleepWs, sleepApp);
            assertThat(cachedMgr.isRunningNow(sleepApp, sleepSlug)).isTrue();
            assertThat(isRunningCalls.get()).isGreaterThan(beforeSleepCalls + 1);
        } finally {
            jdbc.sql("delete from app_service where app_id = ?").param(sleepApp).update();
            jdbc.sql("delete from app where id = ?").param(sleepApp).update();
            jdbc.sql("delete from workspace where id = ?").param(sleepWs).update();
        }

        // 2. platformActiveUsage 与 workspaceActiveUsage 同时计入线上槽位与活跃预览槽位
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            try {
                int[] beforePlat = monolithManager.platformActiveUsage("");
                String ws = Ids.newId("ws");
                String appA = Ids.newId("app");
                String appB = Ids.newId("app");
                jdbc.sql("insert into workspace (id, token_hash) values (?, ?)").params(ws, Ids.sha256(ws)).update();
                jdbc.sql("""
                        insert into app (id, workspace_id, slug, name, type, prompt, phase, project_kind, framework)
                        values (?, ?, ?, '预览槽位测试A', '全栈应用', 'test', 'ready', 'service', 'Node.js'),
                               (?, ?, ?, '双槽位测试B', '全栈应用', 'test', 'ready', 'service', 'Node.js')
                        """).params(appA, ws, "qpa-" + appA.substring(appA.length() - 6),
                        appB, ws, "qpb-" + appB.substring(appB.length() - 6)).update();
                // appA：线上已休眠，仅预览槽位 running（512 MB / 500 mCPU）
                jdbc.sql("""
                        insert into app_service (app_id, runtime, framework, start_cmd, port, health_path, memory_mb, cpu_millicores, idle_sleep_min,
                                                 status, running_version_id, preview_status)
                        values (?, 'node', 'Node.js', 'node index.js', 8080, '/', 512, 500, 2880, 'sleeping', null, 'running')
                        """).param(appA).update();
                // appB：线上与预览双槽位均 running（256 MB * 2 = 512 MB, 250 mCPU * 2 = 500 mCPU）
                jdbc.sql("""
                        insert into app_service (app_id, runtime, framework, start_cmd, port, health_path, memory_mb, cpu_millicores, idle_sleep_min,
                                                 status, running_version_id, preview_status)
                        values (?, 'node', 'Node.js', 'node index.js', 8080, '/', 256, 250, 2880, 'running', 'ver_live_b', 'running')
                        """).param(appB).update();

                int[] afterPlat = monolithManager.platformActiveUsage("");
                assertThat(afterPlat[0] - beforePlat[0]).as("平台活跃内存应计入预览槽位与双槽位").isEqualTo(1024);
                assertThat(afterPlat[1] - beforePlat[1]).as("平台活跃 CPU 应计入预览槽位与双槽位").isEqualTo(1000);

                int[] wsUsage = monolithManager.workspaceActiveUsage(ws, "");
                assertThat(wsUsage[0]).isEqualTo(1024);
                assertThat(wsUsage[1]).isEqualTo(1000);
            } finally {
                tx.setRollbackOnly();
            }
        });

        // 3. Kaniko 构建并发信号量拒绝超出并发数的构建（429 SERVICE_BUILD_BUSY）并在结束后释放许可
        Files.writeString(srcDir.resolve("index.js"), "console.log('hi');", StandardCharsets.UTF_8);
        ServiceRuntimeProperties harborProps = k8sProps("harbor.test.local/zhiye");
        KubernetesServiceRuntimeProvider k8sProvider = new KubernetesServiceRuntimeProvider(k8sClient, harborProps, zhiyeProps);
        k8sProvider.setMaxBuildConcurrencyForTest(1);
        k8sProvider.setBuildAcquireTimeoutMsForTest(80L);

        ServiceRuntimeProvider.DeploySpec spec1 = new ServiceRuntimeProvider.DeploySpec(
                "app_kan1", "kaniko-lim-1", "ver_1", "node", "Node", "", "", "", "node index.js",
                8080, "/", 512, 500, false, 1, srcDir, "FROM node:22-alpine", Map.of());
        ServiceRuntimeProvider.DeploySpec spec2 = new ServiceRuntimeProvider.DeploySpec(
                "app_kan2", "kaniko-lim-2", "ver_2", "node", "Node", "", "", "", "node index.js",
                8080, "/", 512, 500, false, 1, srcDir, "FROM node:22-alpine", Map.of());

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Throwable> build1 = pool.submit(() -> {
                try {
                    k8sProvider.deploy(spec1);
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            });
            long deadline = System.currentTimeMillis() + 3000L;
            while (k8sProvider.activeBuilds() < 1 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }
            assertThat(k8sProvider.activeBuilds()).isEqualTo(1);

            assertThatThrownBy(() -> k8sProvider.deploy(spec2))
                    .isInstanceOf(ApiException.class)
                    .satisfies(ex -> {
                        ApiException ae = (ApiException) ex;
                        assertThat(ae.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                        assertThat(ae.code()).isEqualTo("SERVICE_BUILD_BUSY");
                    });

            // 等待 Kaniko Job 创建后标记其失败，使 build1 快速结束并释放信号量
            long jobDeadline = System.currentTimeMillis() + 3000L;
            while (k8sClient.batch().v1().jobs().inNamespace("zhiye").list().getItems().isEmpty()
                    && System.currentTimeMillis() < jobDeadline) {
                Thread.sleep(20L);
            }
            for (Job j : k8sClient.batch().v1().jobs().inNamespace("zhiye").list().getItems()) {
                k8sClient.batch().v1().jobs().inNamespace("zhiye").withName(j.getMetadata().getName())
                        .editStatus(x -> new JobBuilder(x).editOrNewStatus().withFailed(1).endStatus().build());
            }
            assertThat(build1.get(5, TimeUnit.SECONDS)).isNotNull();
            assertThat(k8sProvider.activeBuilds()).isZero();
        } finally {
            pool.shutdownNow();
            k8sClient.batch().v1().jobs().inNamespace("zhiye").delete();
        }

        // 4. GlobalExceptionHandler 对 429 / 503 自动附带 Retry-After: 5 响应头
        GlobalExceptionHandler handler = new GlobalExceptionHandler(new StaticMessageSource());
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/tasks");

        ResponseEntity<Map<String, String>> r429 = handler.api(
                new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TASK_QUEUE_FULL", "当前排队任务较多，请稍后再试"), req);
        assertThat(r429.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(r429.getHeaders().getFirst("Retry-After")).isEqualTo("5");
        assertThat(r429.getBody()).containsEntry("code", "TASK_QUEUE_FULL")
                .containsEntry("message", "当前排队任务较多，请稍后再试");

        ResponseEntity<Map<String, String>> r503 = handler.api(
                new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PLATFORM_CAPACITY_EXCEEDED", "资源池已满"), req);
        assertThat(r503.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(r503.getHeaders().getFirst("Retry-After")).isEqualTo("5");
        assertThat(r503.getBody()).containsEntry("code", "PLATFORM_CAPACITY_EXCEEDED");

        ResponseEntity<Map<String, String>> r400 = handler.api(ApiException.validation("参数错误"), req);
        assertThat(r400.getHeaders().getFirst("Retry-After")).isNull();
    }

    @Test
    void taskQueuePositionDepthAndMaxQueueDepthCap() {
        int origMaxDepth = taskService.maxQueueDepth();
        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                try {
                    int baseQueued = taskRepo.countQueued();
                    String[] wsIds = new String[4];
                    String[] appIds = new String[4];
                    for (int i = 0; i < 4; i++) {
                        wsIds[i] = Ids.newId("ws");
                        appIds[i] = Ids.newId("app");
                        jdbc.sql("insert into workspace (id, token_hash) values (?, ?)")
                                .params(wsIds[i], Ids.sha256(wsIds[i])).update();
                        jdbc.sql("""
                                insert into app (id, workspace_id, slug, name, type, prompt, phase, project_kind, framework)
                                values (?, ?, ?, ?, '开发网站', 'test', 'draft', 'template', 'React')
                                """).params(appIds[i], wsIds[i], "qt" + i + "-" + appIds[i].substring(appIds[i].length() - 5), "队列测试" + i).update();
                    }

                    String t1 = Ids.newId("task");
                    String t2 = Ids.newId("task");
                    String t3 = Ids.newId("task");
                    jdbc.sql("""
                            insert into task (id, workspace_id, app_id, type, status, input, attempt, phase_label, progress, created_at)
                            values (?, ?, ?, 'generate', 'QUEUED', '{}'::jsonb, 1, '排队中', 0, now() + interval '10 seconds'),
                                   (?, ?, ?, 'generate', 'QUEUED', '{}'::jsonb, 1, '排队中', 0, now() + interval '20 seconds'),
                                   (?, ?, ?, 'generate', 'QUEUED', '{}'::jsonb, 1, '排队中', 0, now() + interval '30 seconds')
                            """).params(t1, wsIds[0], appIds[0], t2, wsIds[1], appIds[1], t3, wsIds[2], appIds[2]).update();

                    int pos1 = taskRepo.queuePosition(t1);
                    int pos2 = taskRepo.queuePosition(t2);
                    int pos3 = taskRepo.queuePosition(t3);
                    assertThat(pos1).isEqualTo(baseQueued + 1);
                    assertThat(pos2).isEqualTo(baseQueued + 2);
                    assertThat(pos3).isEqualTo(baseQueued + 3);
                    assertThat(taskRepo.countQueued()).isEqualTo(baseQueued + 3);
                    assertThat(taskRepo.queuePosition("task_not_exists")).isZero();

                    Map<String, Object> view2 = views.task(taskRepo.findById(t2).orElseThrow());
                    assertThat(view2.get("queuePosition")).isEqualTo(pos2);
                    assertThat(view2.get("queueDepth")).isEqualTo(baseQueued + 3);
                    assertThat(((Number) view2.get("estimatedWaitMinutes")).intValue()).isGreaterThanOrEqualTo(1);

                    Map<String, Object> info3 = taskService.queueInfo(taskRepo.findById(t3).orElseThrow());
                    assertThat(info3).isNotNull();
                    assertThat(info3.get("queuePosition")).isEqualTo(pos3);
                    assertThat(info3.get("queueDepth")).isEqualTo(baseQueued + 3);

                    // 队列深度达到 maxQueueDepth 上限时，新任务返回 429 TASK_QUEUE_FULL
                    taskService.setMaxQueueDepthForTest(baseQueued + 3);
                    assertThatThrownBy(() -> taskService.create(wsIds[3], appIds[3], "generate", null, Json.obj(), null, 1, null))
                            .isInstanceOf(ApiException.class)
                            .satisfies(ex -> {
                                ApiException ae = (ApiException) ex;
                                assertThat(ae.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                                assertThat(ae.code()).isEqualTo("TASK_QUEUE_FULL");
                            });
                } finally {
                    tx.setRollbackOnly();
                }
            });
        } finally {
            taskService.setMaxQueueDepthForTest(origMaxDepth);
        }
    }

    private ServiceRuntimeProperties k8sProps(String harborRegistry) {
        return new ServiceRuntimeProperties(
                "k8s", "zhiye-apps", harborRegistry, "harbor-secret",
                "harbor.test.local/zhiye/kaniko:v1.23", List.of("--cache=true"),
                "python:3.11", "node:22", "maven:3.9", "temurin:21", "golang:1.23", "alpine:3.20",
                "", "", "", "", "", true, "zhiye", "app.kubernetes.io/part-of", "zhiye",
                List.of(), 2880, 60, 5, 60, 200,
                1024, 1000, 5, 5, false, 10, 4096, 4000, 131072, 64000,
                "zhiye", "zhiye-runtime", "", "");
    }
}
