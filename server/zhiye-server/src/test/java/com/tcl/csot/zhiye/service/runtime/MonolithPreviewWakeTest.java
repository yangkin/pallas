package com.tcl.csot.zhiye.service.runtime;

import com.tcl.csot.zhiye.config.ServiceRuntimeProperties;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.entity.VersionRow;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.support.IntegrationTest;
import com.tcl.csot.zhiye.util.Ids;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 单体应用预览休眠唤醒、只读 Site 职责边界与并发/故障隔离专项测试：
 * - 同版本预览 Deployment 存在但 Ready=0（含 DB 标 running 漂移与历史 failed 残留）：直接原地 scale(1) 唤醒，绝不调 deploy、不建 Kaniko Job、不写 k8s-builds；
 * - 目标版本未变化且已就绪：直接返回已有 Endpoint；
 * - 目标版本变化或工作负载缺失：只读 zhiye-site 绝不本地构建，也不触发 70s EROFS 误报；
 * - preview_status=building 时不重复触发构建；
 * - 手动停止（status=stopped）绝不被预览或访客流量自动唤醒；
 * - 正式线上实例仍在运行时，预览唤醒失败绝不污染正式 status 与 endpoint_url；
 * - 多请求并发访问同一休眠预览：只执行一次扩容唤醒；
 * - Deployment 被删但已有 Harbor imageRef（控制面 api）：优先走 deployPrebuilt 免重建恢复；
 * - Readiness 超时：返回准确超时错误，不无限重试且不降级为重建；
 * - Site 只读权限边界：logs() 不调用 pods.list()，deploy() 立即拒绝，诊断归因不误判应用权限错误。
 */
@EnableKubernetesMockClient(crud = true)
class MonolithPreviewWakeTest extends IntegrationTest {
    KubernetesClient k8sClient;

    @Autowired JdbcClient jdbc;
    @Autowired AppRepository apps;
    @Autowired VersionRepository versions;
    @Autowired GitService git;
    @Autowired ServiceDatabaseService dbService;
    @Autowired ServiceCrypto crypto;

    private ServiceRuntimeProperties k8sProps(int wakeTimeoutSec, String internalApiBase) {
        return new ServiceRuntimeProperties(
                "k8s", "zhiye-apps", "10.110.27.113/zhiye", "harbor-secret",
                "10.110.27.113/zhiye/kaniko:v1.23", List.of("--cache=true"),
                "python:3.11", "node:22", "maven:3.9", "temurin:21", "golang:1.23", "alpine:3.20",
                "", "", "", "", "", true, "zhiye", "app.kubernetes.io/part-of", "zhiye",
                List.of(), 2880, 60, wakeTimeoutSec, 60, 200,
                1024, 1000, 5, 5, false, 10, 4096, 4000, 131072, 64000,
                "zhiye", "zhiye-runtime", "", internalApiBase);
    }

    private record Fixture(String wsId, String appId, String slug, String v1Id, String v2Id) {}

    private Fixture createServiceFixture(String suffix, boolean published, String previewStatus, String liveStatus) throws Exception {
        String wsId = Ids.newId("ws");
        String appId = Ids.newId("app");
        String slug = Ids.slug();
        String v1Id = Ids.newId("ver");
        String v2Id = Ids.newId("ver");

        jdbc.sql("insert into workspace (id, token_hash) values (?, ?)").params(wsId, Ids.sha256(wsId)).update();
        git.initEmpty(appId);
        Path tmp = java.nio.file.Files.createTempDirectory("wake-test-");
        String commit1;
        String tree1;
        String commit2;
        String tree2;
        try {
            git.checkout(appId, null, tmp, "service");
            java.nio.file.Files.writeString(tmp.resolve("package.json"), "{\"name\":\"demo\",\"scripts\":{\"start\":\"node index.js\"}}");
            java.nio.file.Files.writeString(tmp.resolve("index.js"), "console.log('v1');");
            var r1 = git.commitWorkspace(appId, tmp, "v1", "t1");
            commit1 = r1.commit();
            tree1 = r1.tree();
            java.nio.file.Files.writeString(tmp.resolve("index.js"), "console.log('v2');");
            var r2 = git.commitWorkspace(appId, tmp, "v2", "t2");
            commit2 = r2.commit();
            tree2 = r2.tree();
        } finally {
            GitService.deleteRecursively(tmp);
        }

        jdbc.sql("""
                insert into app (id, workspace_id, slug, name, type, prompt, phase, project_kind, framework)
                values (?, ?, ?, ?, '全栈应用', 'test', 'ready', 'service', 'Node.js (Express)')
                """).params(appId, wsId, slug, "休眠唤醒测试-" + suffix).update();
        jdbc.sql("insert into version (id, app_id, number, title, source, git_commit, git_tree) values (?,?,1,'V1','generate',?,?), (?,?,2,'V2','modify',?,?)")
                .params(v1Id, appId, commit1, tree1, v2Id, appId, commit2, tree2).update();
        jdbc.sql("update app set current_version_id = ?, published_version_id = ? where id = ?")
                .params(v2Id, published ? v1Id : null, appId).update();

        String liveEp = published ? "http://zhiye-svc-" + slug + ".zhiye-apps.svc.cluster.local" : null;
        String prevEp = "http://zhiye-svc-" + slug + "-prev.zhiye-apps.svc.cluster.local";
        jdbc.sql("""
                insert into app_service
                  (app_id, runtime, framework, start_cmd, port, health_path, memory_mb, cpu_millicores, idle_sleep_min,
                   status, desired_version_id, running_version_id, image_ref, endpoint_url,
                   preview_version_id, preview_endpoint_url, preview_status)
                values (?, 'node', 'Node.js', 'node index.js', 8080, '/health', 512, 500, 2880,
                        ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(
                appId, liveStatus, v2Id, published ? v1Id : null,
                "10.110.27.113/zhiye/zhiye-app-" + slug + ":" + v1Id, liveEp,
                v2Id, prevEp, previewStatus).update();

        return new Fixture(wsId, appId, slug, v1Id, v2Id);
    }

    private void seedDeployment(String slug, int replicas, int readyReplicas, String imageRef) {
        String name = K8sServiceResourceFactory.resourceName(slug);
        Deployment d = new DeploymentBuilder()
                .withNewMetadata().withName(name).withNamespace("zhiye-apps").endMetadata()
                .withNewSpec()
                .withReplicas(replicas)
                .withNewSelector().addToMatchLabels("app", name).endSelector()
                .withNewTemplate()
                .withNewMetadata().addToLabels("app", name).endMetadata()
                .withNewSpec().addNewContainer().withName("app").withImage(imageRef).endContainer().endSpec()
                .endTemplate()
                .endSpec()
                .withNewStatus().withReadyReplicas(readyReplicas).withAvailableReplicas(readyReplicas).endStatus()
                .build();
        k8sClient.apps().deployments().inNamespace("zhiye-apps").resource(d).create();
    }

    private Thread startScaleToReadyController(String slug) {
        String depName = K8sServiceResourceFactory.resourceName(slug);
        Thread t = new Thread(() -> {
            for (int i = 0; i < 60; i++) {
                Deployment d = k8sClient.apps().deployments().inNamespace("zhiye-apps").withName(depName).get();
                if (d != null && d.getSpec() != null && d.getSpec().getReplicas() != null && d.getSpec().getReplicas() > 0) {
                    k8sClient.apps().deployments().inNamespace("zhiye-apps").withName(depName).editStatus(x ->
                            new DeploymentBuilder(x).editOrNewStatus().withReadyReplicas(1).withAvailableReplicas(1).endStatus().build());
                    break;
                }
                try { Thread.sleep(40); } catch (InterruptedException ignored) { break; }
            }
        });
        t.start();
        return t;
    }

    @Test
    void sameVersionSleepingPreviewWakesWithoutDeployOrKanikoOnReadOnlySite() throws Exception {
        var fx = createServiceFixture("a1", true, "running", "running");
        // 线上槽位运行中（Ready=1），预览槽位实际已缩容到 0（模拟 DB preview_status=running 与 K8s 实际 Ready=0 漂移）
        seedDeployment(fx.slug(), 1, 1, "10.110.27.113/zhiye/zhiye-app-" + fx.slug() + ":v1");
        seedDeployment(fx.slug() + "-prev", 0, 0, "10.110.27.113/zhiye/zhiye-app-" + fx.slug() + "-prev:v2");

        var props = k8sProps(5, "");
        var k8sProvider = new KubernetesServiceRuntimeProvider(k8sClient, props);
        k8sProvider.setSiteOnlyOverride(true); // 严格模拟只读 zhiye-site

        var mgr = new MonolithServiceManager(jdbc, apps, versions, git, k8sProvider, dbService, crypto, props);
        mgr.setSiteOnlyOverride(true);

        Thread ctrl = startScaleToReadyController(fx.slug() + "-prev");
        String endpoint = mgr.ensurePreviewAwake(fx.appId());
        ctrl.join(2000);

        assertThat(endpoint).isEqualTo("http://zhiye-svc-" + fx.slug() + "-prev.zhiye-apps.svc.cluster.local");
        // 绝不创建任何 Kaniko Job
        assertThat(k8sClient.batch().v1().jobs().inNamespace("zhiye").list().getItems()).isEmpty();
        // 预览 Deployment 已被扩容到 1 并就绪
        Deployment prevDep = k8sClient.apps().deployments().inNamespace("zhiye-apps")
                .withName(K8sServiceResourceFactory.resourceName(fx.slug() + "-prev")).get();
        assertThat(prevDep.getSpec().getReplicas()).isEqualTo(1);
        assertThat(prevDep.getStatus().getReadyReplicas()).isEqualTo(1);

        // 验证历史残留 preview_status=failed 的旧应用（如 sfrwawiljc/sdq3rdl1gk）也能原地自愈唤醒，不重建
        k8sClient.apps().deployments().inNamespace("zhiye-apps")
                .withName(K8sServiceResourceFactory.resourceName(fx.slug() + "-prev")).scale(0);
        k8sClient.apps().deployments().inNamespace("zhiye-apps")
                .withName(K8sServiceResourceFactory.resourceName(fx.slug() + "-prev")).editStatus(x ->
                        new DeploymentBuilder(x).editOrNewStatus().withReadyReplicas(0).withAvailableReplicas(0).endStatus().build());
        jdbc.sql("update app_service set status = 'failed', preview_status = 'failed', last_error = '历史报错' where app_id = ?").param(fx.appId()).update();

        Thread ctrl2 = startScaleToReadyController(fx.slug() + "-prev");
        String endpoint2 = mgr.ensurePreviewAwake(fx.appId());
        ctrl2.join(2000);
        assertThat(endpoint2).isEqualTo(endpoint);
        assertThat(k8sClient.batch().v1().jobs().inNamespace("zhiye").list().getItems()).isEmpty();
        var recovered = mgr.find(fx.appId()).orElseThrow();
        assertThat(recovered.previewStatus()).isEqualTo("running");
        assertThat(recovered.status()).as("旧预览失败污染全局状态后，线上实例实际 Ready 时应恢复 running").isEqualTo("running");
        assertThat(recovered.lastError()).as("恢复运行后必须清空历史只读错误").isNull();

        // 预览已经 Ready 的快路径也必须自愈历史 failed 状态，不能只在 scale 唤醒路径生效
        jdbc.sql("update app_service set status = 'failed', preview_status = 'failed', last_error = '历史报错' where app_id = ?")
                .param(fx.appId()).update();
        assertThat(mgr.ensurePreviewAwake(fx.appId())).isEqualTo(endpoint);
        var fastRecovered = mgr.find(fx.appId()).orElseThrow();
        assertThat(fastRecovered.status()).isEqualTo("running");
        assertThat(fastRecovered.previewStatus()).isEqualTo("running");
        assertThat(fastRecovered.lastError()).isNull();
    }

    @Test
    void siteOnlyNeverBuildsOnVersionChangeAndDoesNotCorruptLiveSlotOrWait70s() throws Exception {
        var fx = createServiceFixture("a2", true, "sleeping", "running");
        // 预览槽位记录的是 v1，但当前目标版本已是 v2（版本变化，无 v2 预览 Deployment）
        jdbc.sql("update app_service set preview_version_id = ? where app_id = ?").params(fx.v1Id(), fx.appId()).update();
        seedDeployment(fx.slug(), 1, 1, "10.110.27.113/zhiye/zhiye-app-" + fx.slug() + ":v1");

        var props = k8sProps(2, ""); // 未配置内部委托地址时应快速明确失败，而非 70s EROFS 重试
        var k8sProvider = new KubernetesServiceRuntimeProvider(k8sClient, props);
        k8sProvider.setSiteOnlyOverride(true);
        var mgr = new MonolithServiceManager(jdbc, apps, versions, git, k8sProvider, dbService, crypto, props);
        mgr.setSiteOnlyOverride(true);

        long t0 = System.currentTimeMillis();
        assertThatThrownBy(() -> mgr.ensurePreviewAwake(fx.appId()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("只读安全模式");
        assertThat(System.currentTimeMillis() - t0).isLessThan(3000L);
        assertThat(k8sClient.batch().v1().jobs().inNamespace("zhiye").list().getItems()).isEmpty();

        // 正式线上槽位状态与地址严禁被误伤
        var after = mgr.find(fx.appId()).orElseThrow();
        assertThat(after.status()).isEqualTo("running");
        assertThat(after.endpointUrl()).contains(fx.slug());

        // Site 直接调用 provider.deploy 同样立即拒绝，且 logs() 直接返回空字符串不触碰 pods API
        assertThat(k8sProvider.logs(fx.appId(), fx.slug(), 50)).isEmpty();
        assertThatThrownBy(() -> k8sProvider.deploy(new ServiceRuntimeProvider.DeploySpec(
                fx.appId(), fx.slug(), fx.v2Id(), "node", "Node", "", "", "", "node index.js",
                8080, "/", 512, 500, false, 1, Path.of("."), "FROM node:22", Map.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("只读站点网关");
    }

    @Test
    void stoppedAppBlocksAutoWakeAndBuildingPreviewBlocksDuplicateBuild() throws Exception {
        var fxStopped = createServiceFixture("a3", true, "stopped", "stopped");
        seedDeployment(fxStopped.slug() + "-prev", 0, 0, "img:v2");

        var props = k8sProps(2, "");
        var k8sProvider = new KubernetesServiceRuntimeProvider(k8sClient, props);
        k8sProvider.setSiteOnlyOverride(true);
        var mgr = new MonolithServiceManager(jdbc, apps, versions, git, k8sProvider, dbService, crypto, props);
        mgr.setSiteOnlyOverride(true);

        assertThatThrownBy(() -> mgr.ensurePreviewAwake(fxStopped.appId()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已手动停止");
        assertThatThrownBy(() -> mgr.ensureAwake(fxStopped.appId(), false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已手动停止");
        // Deployment 副本数保持为 0
        assertThat(k8sClient.apps().deployments().inNamespace("zhiye-apps")
                .withName(K8sServiceResourceFactory.resourceName(fxStopped.slug() + "-prev")).get()
                .getSpec().getReplicas()).isEqualTo(0);

        // preview_status=building（控制面正在构建新版本）时，不触发重复构建
        var fxBuilding = createServiceFixture("a4", true, "building", "running");
        jdbc.sql("update app_service set preview_version_id = ? where app_id = ?").params(fxBuilding.v1Id(), fxBuilding.appId()).update();
        assertThatThrownBy(() -> mgr.ensurePreviewAwake(fxBuilding.appId()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("正在构建启动中");
        assertThat(k8sClient.batch().v1().jobs().inNamespace("zhiye").list().getItems()).isEmpty();
    }

    @Test
    void previewReadinessTimeoutDoesNotDamageRunningLiveService() throws Exception {
        var fx = createServiceFixture("a5", true, "sleeping", "running");
        seedDeployment(fx.slug(), 1, 1, "img:v1");
        seedDeployment(fx.slug() + "-prev", 0, 0, "img:v2"); // 不启动模拟 Ready 控制器 -> 触发 1s Readiness 超时

        var props = k8sProps(1, "");
        var k8sProvider = new KubernetesServiceRuntimeProvider(k8sClient, props);
        k8sProvider.setSiteOnlyOverride(true);
        var mgr = new MonolithServiceManager(jdbc, apps, versions, git, k8sProvider, dbService, crypto, props);
        mgr.setSiteOnlyOverride(true);

        assertThatThrownBy(() -> mgr.ensurePreviewAwake(fx.appId()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("启动就绪超时");

        var after = mgr.find(fx.appId()).orElseThrow();
        assertThat(after.status()).as("正式服务状态绝不能被预览失败覆盖").isEqualTo("running");
        assertThat(after.endpointUrl()).as("正式服务地址绝不能被清空").contains(fx.slug());
        assertThat(after.previewStatus()).isEqualTo("failed");
        assertThat(k8sClient.batch().v1().jobs().inNamespace("zhiye").list().getItems()).isEmpty();
    }

    @Test
    void concurrentPreviewRequestsTriggerSingleWakeOnly() throws Exception {
        var fx = createServiceFixture("a6", true, "sleeping", "running");
        AtomicInteger wakeCount = new AtomicInteger();
        AtomicInteger deployCount = new AtomicInteger();
        volatileReadyFlag[0] = false;

        ServiceRuntimeProvider spyProvider = new ServiceRuntimeProvider() {
            @Override public String name() { return "k8s"; }
            @Override public boolean supportsLightweightWake() { return true; }
            @Override public WorkloadState workloadState(String appId, String slug) {
                if (slug.endsWith("-prev")) return volatileReadyFlag[0] ? WorkloadState.RUNNING : WorkloadState.SLEEPING;
                return WorkloadState.RUNNING;
            }
            @Override public boolean isRunning(String appId, String slug) {
                return workloadState(appId, slug) == WorkloadState.RUNNING;
            }
            @Override public String wakeExisting(String appId, String slug) throws Exception {
                wakeCount.incrementAndGet();
                Thread.sleep(250);
                volatileReadyFlag[0] = true;
                return "http://zhiye-svc-" + slug + ".zhiye-apps.svc.cluster.local";
            }
            @Override public DeployResult deploy(DeploySpec spec) {
                deployCount.incrementAndGet();
                throw new AssertionError("同版本休眠唤醒绝不应调用 deploy()");
            }
            @Override public String wake(DeploySpec spec, String imageRef) { throw new AssertionError("should use wakeExisting"); }
            @Override public void sleep(String appId, String slug) {}
            @Override public void stop(String appId, String slug) {}
            @Override public void destroy(String appId, String slug) {}
            @Override public String logs(String appId, String slug, int tail) { return ""; }
        };

        var props = k8sProps(5, "");
        var mgr = new MonolithServiceManager(jdbc, apps, versions, git, spyProvider, dbService, crypto, props);
        mgr.setSiteOnlyOverride(true);

        ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            List<Future<String>> futs = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                futs.add(pool.submit(() -> mgr.ensurePreviewAwake(fx.appId())));
            }
            Set<String> endpoints = new HashSet<>();
            for (Future<String> f : futs) endpoints.add(f.get(5, TimeUnit.SECONDS));
            assertThat(endpoints).containsExactly("http://zhiye-svc-" + fx.slug() + "-prev.zhiye-apps.svc.cluster.local");
            assertThat(wakeCount.get()).as("并发 5 个预览请求只能触发 1 次扩容唤醒").isEqualTo(1);
            assertThat(deployCount.get()).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    private final boolean[] volatileReadyFlag = new boolean[1];

    @Test
    void missingPreviewDeploymentOnApiRecoversFromExistingHarborImageWithoutKaniko() throws Exception {
        var fx = createServiceFixture("a7", true, "sleeping", "running");
        seedDeployment(fx.slug(), 1, 1, "10.110.27.113/zhiye/zhiye-app-" + fx.slug() + ":v1");
        // 注意：故意不创建 -prev Deployment（模拟被意外删除），但在 app_service_release 里存在 V2 的历史成功镜像
        String prebuiltImage = "10.110.27.113/zhiye/zhiye-app-" + fx.slug() + "-prev:" + fx.v2Id();
        jdbc.sql("""
                insert into app_service_release (id, app_id, version_id, slot, status, image_ref, finished_at)
                values (?, ?, ?, 'preview', 'succeeded', ?, now())
                """).params(Ids.newId("srel"), fx.appId(), fx.v2Id(), prebuiltImage).update();

        var props = k8sProps(5, "");
        var k8sProvider = new KubernetesServiceRuntimeProvider(k8sClient, props);
        k8sProvider.setSiteOnlyOverride(false); // 控制面 api
        var mgr = new MonolithServiceManager(jdbc, apps, versions, git, k8sProvider, dbService, crypto, props);
        mgr.setSiteOnlyOverride(false);

        Thread ctrl = startScaleToReadyController(fx.slug() + "-prev");
        String ep = mgr.ensurePreviewAwake(fx.appId());
        ctrl.join(2000);

        assertThat(ep).isEqualTo("http://zhiye-svc-" + fx.slug() + "-prev.zhiye-apps.svc.cluster.local");
        // 复用已有 Harbor 镜像恢复，不创建 Kaniko Job
        assertThat(k8sClient.batch().v1().jobs().inNamespace("zhiye").list().getItems()).isEmpty();
        Deployment recovered = k8sClient.apps().deployments().inNamespace("zhiye-apps")
                .withName(K8sServiceResourceFactory.resourceName(fx.slug() + "-prev")).get();
        assertThat(recovered).isNotNull();
        assertThat(recovered.getSpec().getTemplate().getSpec().getContainers().get(0).getImage()).isEqualTo(prebuiltImage);
    }

    @Test
    void platformReadOnlyErrorIsNotMisclassifiedAsNfsOrAppCodeError() {
        String err = MonolithServiceManager.deployErrorText(new IllegalStateException(
                "平台只读站点网关（zhiye-site）禁止执行镜像构建与写入构建暂存目录"));
        assertThat(err).contains("只读站点网关").doesNotContain("共享存储瞬时只读");

        var diagSvc = new DeployDiagnosisService();
        var diag = diagSvc.diagnose(err, "", "", "node", 8080, "/health");
        assertThat(diag.category()).isEqualTo("PLATFORM_STORAGE_READONLY");
        assertThat(diag.autoHealable()).isFalse();
    }
}
