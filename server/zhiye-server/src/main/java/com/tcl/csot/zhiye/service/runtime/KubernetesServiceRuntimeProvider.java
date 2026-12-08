package com.tcl.csot.zhiye.service.runtime;

import com.tcl.csot.zhiye.config.ServiceRuntimeProperties;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.service.repo.GitService;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 生产 K8s 单体后端运行时（zhiye.service-runtime.provider=k8s）：
 * 使用 Fabric8 KubernetesClient 编排 Kaniko 无特权构建 Job + Deployment + Service + Secret + PVC + NetworkPolicy，
 * 支持闲置自动缩容到 0（replicas=0）与按需唤醒（replicas=1 并等待 Ready）。
 * <p>
 * 职责隔离：
 * - zhiye-api（控制面）：拥有可写 runtime 卷与构建 RBAC，负责首次构建、新版本预览构建、镜像恢复与资源变更；
 * - zhiye-site（站点网关，readOnlyRootFilesystem=true + 最小权限 waker Role）：仅负责已有 Deployment 的状态查询与 0→1 原地唤醒，
 *   绝不在只读节点执行 Kaniko 构建、写 k8s-builds 或调用无权限的 Secret/Pods 接口。
 */
@Component
@ConditionalOnProperty(name = "zhiye.service-runtime.provider", havingValue = "k8s")
public class KubernetesServiceRuntimeProvider implements ServiceRuntimeProvider {
    private static final Logger log = LoggerFactory.getLogger(KubernetesServiceRuntimeProvider.class);

    private final KubernetesClient client;
    private final ServiceRuntimeProperties props;
    private final Path runtimeDir;
    private final Environment springEnv;
    private volatile Boolean siteOnlyOverride;
    private volatile int maxBuildConcurrency = 4;
    private volatile long buildAcquireTimeoutMs = 15_000L;
    private volatile Semaphore buildLimiter = new Semaphore(4);
    private final AtomicInteger activeBuilds = new AtomicInteger(0);

    @Autowired
    public KubernetesServiceRuntimeProvider(KubernetesClient client, ServiceRuntimeProperties props,
                                            ZhiyeProperties zhiyeProps,
                                            @Autowired(required = false) Environment springEnv) {
        this.client = client;
        this.props = props;
        this.runtimeDir = zhiyeProps != null && zhiyeProps.runtimePath() != null ? zhiyeProps.runtimePath() : Path.of("runtime");
        this.springEnv = springEnv;
    }

    public KubernetesServiceRuntimeProvider(KubernetesClient client, ServiceRuntimeProperties props, ZhiyeProperties zhiyeProps) {
        this(client, props, zhiyeProps, null);
    }

    public KubernetesServiceRuntimeProvider(KubernetesClient client, ServiceRuntimeProperties props) {
        this(client, props, null, null);
    }

    /** 仅用于单元测试模拟只读 zhiye-site 进程角色。 */
    void setSiteOnlyOverride(Boolean siteOnly) {
        this.siteOnlyOverride = siteOnly;
    }

    @Value("${zhiye.service-runtime.max-build-concurrency:4}")
    public void setMaxBuildConcurrency(int maxBuildConcurrency) {
        int bounded = Math.max(1, maxBuildConcurrency);
        this.maxBuildConcurrency = bounded;
        this.buildLimiter = new Semaphore(bounded);
    }

    public void setMaxBuildConcurrencyForTest(int max) {
        int bounded = Math.max(0, max);
        this.maxBuildConcurrency = bounded;
        this.buildLimiter = new Semaphore(bounded);
    }

    public void setBuildAcquireTimeoutMsForTest(long timeoutMs) {
        this.buildAcquireTimeoutMs = Math.max(0L, timeoutMs);
    }

    public int activeBuilds() { return activeBuilds.get(); }

    public int maxBuildConcurrency() { return maxBuildConcurrency; }

    /** 当前进程是否为只读站点网关节点（启用了 site Profile 且未启用 api Profile）。 */
    public boolean isSiteOnlyProcess() {
        Boolean ov = siteOnlyOverride;
        if (ov != null) return ov;
        if (springEnv == null) return false;
        List<String> profiles = Arrays.asList(springEnv.getActiveProfiles());
        return profiles.contains("site") && !profiles.contains("api");
    }

    @Override
    public String name() { return "k8s"; }

    @Override
    public boolean supportsLightweightWake() { return true; }

    @Override
    public WorkloadState workloadState(String appId, String slug) {
        String name = K8sServiceResourceFactory.resourceName(slug);
        Deployment d = client.apps().deployments().inNamespace(props.namespace()).withName(name).get();
        if (d == null) return WorkloadState.MISSING;
        Integer ready = d.getStatus() == null ? null : d.getStatus().getReadyReplicas();
        return (ready != null && ready > 0) ? WorkloadState.RUNNING : WorkloadState.SLEEPING;
    }

    @Override
    public String wakeExisting(String appId, String slug) throws Exception {
        String ns = props.namespace();
        String name = K8sServiceResourceFactory.resourceName(slug);
        var dep = client.apps().deployments().inNamespace(ns).withName(name);
        Deployment existing = dep.get();
        if (existing == null) {
            throw new IllegalStateException("未找到已部署的单体工作负载（Deployment=" + name + "），需要由控制面重建");
        }
        String endpoint = "http://" + name + "." + ns + ".svc.cluster.local";
        Integer ready = existing.getStatus() == null ? null : existing.getStatus().getReadyReplicas();
        if (ready != null && ready > 0) {
            return endpoint;
        }
        Integer curReplicas = existing.getSpec() == null ? null : existing.getSpec().getReplicas();
        log.info("[k8s] preview/service wake: scaling Deployment={} replicas={} -> 1 (ns={}, appId={})",
                name, curReplicas, ns, appId);
        if (curReplicas == null || curReplicas <= 0) {
            dep.scale(1);
        }
        waitDeploymentReady(ns, name, Duration.ofSeconds(props.wakeTimeoutSeconds()));
        log.info("[k8s] preview/service wake ready: Deployment={} endpoint={}", name, endpoint);
        return endpoint;
    }

    @Override
    public DeployResult deploy(DeploySpec spec) throws Exception {
        if (isSiteOnlyProcess()) {
            throw new IllegalStateException(
                    "平台只读站点网关（zhiye-site）禁止执行镜像构建与写入构建暂存目录；请由控制面（zhiye-api）触发构建部署");
        }
        String ns = props.namespace();
        String name = K8sServiceResourceFactory.resourceName(spec.slug());
        String imageRef = K8sServiceResourceFactory.imageRef(props, spec.slug(), spec.versionId());
        StringBuilder buildLog = new StringBuilder();
        buildLog.append("[k8s] 目标命名空间=").append(ns).append(" 镜像=").append(imageRef).append("\n");

        // 1. 若配置了 Harbor 镜像仓，在独立构建命名空间执行 Kaniko 构建 Job（受并发信号量保护，并将版本源码与 Dockerfile 暂存至共享构建卷）
        if (!props.harborRegistry().isBlank()) {
            final Semaphore limiter = this.buildLimiter;
            boolean acquired;
            try {
                acquired = limiter.tryAcquire(this.buildAcquireTimeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "SERVICE_BUILD_BUSY", "当前构建队列繁忙，请稍后重试");
            }
            if (!acquired) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "SERVICE_BUILD_BUSY", "当前构建队列繁忙，请稍后重试");
            }
            activeBuilds.incrementAndGet();
            try {
                String buildNs = props.buildNamespace();
                String jobName = (name + "-bld-" + Long.toString(System.currentTimeMillis(), 36));
                if (jobName.length() > 63) jobName = jobName.substring(0, 63).replaceAll("-+$", "");
                Path stageDir = runtimeDir.resolve("k8s-builds").resolve(jobName);
                stageBuildContextWithRetry(spec, stageDir, buildLog);
                try {
                    String contextUrl = "dir:///workspace";
                    Job job = K8sServiceResourceFactory.buildKanikoJob(props, spec, jobName, imageRef, contextUrl);
                    client.batch().v1().jobs().inNamespace(buildNs).resource(job).create();
                    waitJobComplete(buildNs, jobName, Duration.ofSeconds(props.buildTimeoutSeconds()), buildLog);
                } finally {
                    // 共享卷偶发只读时清理也会失败，不能让它把已经成功的构建判成失败
                    try { GitService.deleteRecursively(stageDir); }
                    catch (Exception e) { buildLog.append("[k8s] 清理构建暂存目录失败（不影响构建）：").append(e.getMessage()).append('\n'); }
                }
            } finally {
                activeBuilds.decrementAndGet();
                limiter.release();
            }
        } else {
            buildLog.append("[k8s] 未配置 harborRegistry，跳过 Kaniko 推送，直接使用目标镜像引用\n");
        }

        // 2. 应用 Secret、可选 PVC、Service、NetworkPolicy、Deployment（兼容真实集群与 Fabric8 MockServer）
        var secret = K8sServiceResourceFactory.buildEnvSecret(props, spec);
        if (client.secrets().inNamespace(ns).withName(secret.getMetadata().getName()).get() == null) {
            client.secrets().inNamespace(ns).resource(secret).create();
        } else {
            client.secrets().inNamespace(ns).resource(secret).update();
        }
        if (spec.pvcEnabled()) {
            var existingPvc = client.persistentVolumeClaims().inNamespace(ns).withName(name + "-data").get();
            if (existingPvc == null) {
                client.persistentVolumeClaims().inNamespace(ns).resource(K8sServiceResourceFactory.buildPvc(props, spec)).create();
            }
        }
        var svc = K8sServiceResourceFactory.buildService(props, spec);
        var existingSvc = client.services().inNamespace(ns).withName(name).get();
        if (existingSvc == null) {
            client.services().inNamespace(ns).resource(svc).create();
        } else {
            if (existingSvc.getSpec() != null && existingSvc.getSpec().getClusterIP() != null) {
                svc.getSpec().setClusterIP(existingSvc.getSpec().getClusterIP());
            }
            client.services().inNamespace(ns).resource(svc).update();
        }
        if (props.networkPolicyEnabled()) {
            var netpol = K8sServiceResourceFactory.buildNetworkPolicy(props, spec);
            if (client.network().v1().networkPolicies().inNamespace(ns).withName(netpol.getMetadata().getName()).get() == null) {
                client.network().v1().networkPolicies().inNamespace(ns).resource(netpol).create();
            } else {
                client.network().v1().networkPolicies().inNamespace(ns).resource(netpol).update();
            }
        }
        var deployment = K8sServiceResourceFactory.buildDeployment(props, spec, imageRef, 1);
        if (client.apps().deployments().inNamespace(ns).withName(name).get() == null) {
            client.apps().deployments().inNamespace(ns).resource(deployment).create();
        } else {
            client.apps().deployments().inNamespace(ns).resource(deployment).update();
        }

        waitDeploymentReady(ns, name, Duration.ofSeconds(props.wakeTimeoutSeconds()));
        String endpoint = "http://" + name + "." + ns + ".svc.cluster.local";
        buildLog.append("[k8s] 部署就绪，内部服务地址: ").append(endpoint).append("\n");
        return new DeployResult(endpoint, imageRef, buildLog.toString());
    }

    @Override
    public DeployResult deployPrebuilt(DeploySpec spec, String existingImageRef, Path artifactDir) throws Exception {
        if (existingImageRef == null || existingImageRef.isBlank()) {
            return deploy(spec);
        }
        String ns = props.namespace();
        String name = K8sServiceResourceFactory.resourceName(spec.slug());
        StringBuilder buildLog = new StringBuilder();
        buildLog.append("[k8s] 复用已构建通过的镜像（0 重建晋升/回滚）: ").append(existingImageRef).append("\n");

        var secret = K8sServiceResourceFactory.buildEnvSecret(props, spec);
        if (client.secrets().inNamespace(ns).withName(secret.getMetadata().getName()).get() == null) {
            client.secrets().inNamespace(ns).resource(secret).create();
        } else {
            client.secrets().inNamespace(ns).resource(secret).update();
        }
        if (spec.pvcEnabled()) {
            var existingPvc = client.persistentVolumeClaims().inNamespace(ns).withName(name + "-data").get();
            if (existingPvc == null) {
                client.persistentVolumeClaims().inNamespace(ns).resource(K8sServiceResourceFactory.buildPvc(props, spec)).create();
            }
        }
        var svc = K8sServiceResourceFactory.buildService(props, spec);
        var existingSvc = client.services().inNamespace(ns).withName(name).get();
        if (existingSvc == null) {
            client.services().inNamespace(ns).resource(svc).create();
        } else {
            if (existingSvc.getSpec() != null && existingSvc.getSpec().getClusterIP() != null) {
                svc.getSpec().setClusterIP(existingSvc.getSpec().getClusterIP());
            }
            client.services().inNamespace(ns).resource(svc).update();
        }
        if (props.networkPolicyEnabled()) {
            var netpol = K8sServiceResourceFactory.buildNetworkPolicy(props, spec);
            if (client.network().v1().networkPolicies().inNamespace(ns).withName(netpol.getMetadata().getName()).get() == null) {
                client.network().v1().networkPolicies().inNamespace(ns).resource(netpol).create();
            } else {
                client.network().v1().networkPolicies().inNamespace(ns).resource(netpol).update();
            }
        }
        var deployment = K8sServiceResourceFactory.buildDeployment(props, spec, existingImageRef, 1);
        if (client.apps().deployments().inNamespace(ns).withName(name).get() == null) {
            client.apps().deployments().inNamespace(ns).resource(deployment).create();
        } else {
            client.apps().deployments().inNamespace(ns).resource(deployment).update();
        }
        waitDeploymentReady(ns, name, Duration.ofSeconds(props.wakeTimeoutSeconds()));
        String endpoint = "http://" + name + "." + ns + ".svc.cluster.local";
        buildLog.append("[k8s] 滚动切换就绪，内部服务地址: ").append(endpoint).append("\n");
        return new DeployResult(endpoint, existingImageRef, buildLog.toString());
    }

    @Override
    public String wake(DeploySpec spec, String imageRef) throws Exception {
        String ns = props.namespace();
        String name = K8sServiceResourceFactory.resourceName(spec.slug());
        var dep = client.apps().deployments().inNamespace(ns).withName(name);
        Deployment existing = dep.get();
        if (existing == null) {
            if (isSiteOnlyProcess()) {
                throw new IllegalStateException("工作负载尚未创建或已被删除（Deployment=" + name + "），只读站点网关无法在本地重建，请由控制面重新部署");
            }
            if (imageRef != null && !imageRef.isBlank()) {
                log.info("[k8s] Deployment={} 不存在但存在已有镜像 {}，优先免重建恢复工作负载", name, imageRef);
                return deployPrebuilt(spec, imageRef, null).endpointUrl();
            }
            return deploy(spec).endpointUrl();
        }
        // 仅在控制面（zhiye-api）唤醒时刷新环境变量 Secret 与 NetworkPolicy；
        // zhiye-site 使用最小权限 waker 角色，不调用无权限的 secrets/networkpolicies 接口，避免无意义的 403 告警
        if (!isSiteOnlyProcess()) {
            try {
                var secret = K8sServiceResourceFactory.buildEnvSecret(props, spec);
                if (client.secrets().inNamespace(ns).withName(secret.getMetadata().getName()).get() == null) {
                    client.secrets().inNamespace(ns).resource(secret).create();
                } else {
                    client.secrets().inNamespace(ns).resource(secret).update();
                }
                if (props.networkPolicyEnabled()) {
                    var netpol = K8sServiceResourceFactory.buildNetworkPolicy(props, spec);
                    if (client.network().v1().networkPolicies().inNamespace(ns).withName(netpol.getMetadata().getName()).get() == null) {
                        client.network().v1().networkPolicies().inNamespace(ns).resource(netpol).create();
                    } else {
                        client.network().v1().networkPolicies().inNamespace(ns).resource(netpol).update();
                    }
                }
            } catch (Exception e) {
                log.debug("唤醒时跳过 Secret/NetworkPolicy 刷新（最小权限角色或集群限制）app={}: {}", spec.appId(), e.getMessage());
            }
        }
        Integer curReplicas = existing.getSpec() == null ? null : existing.getSpec().getReplicas();
        if (curReplicas == null || curReplicas <= 0) {
            log.info("[k8s] wake: scaling Deployment={} replicas={} -> 1 (ns={})", name, curReplicas, ns);
            dep.scale(1);
        }
        waitDeploymentReady(ns, name, Duration.ofSeconds(props.wakeTimeoutSeconds()));
        return "http://" + name + "." + ns + ".svc.cluster.local";
    }

    @Override
    public void sleep(String appId, String slug) {
        String name = K8sServiceResourceFactory.resourceName(slug);
        var dep = client.apps().deployments().inNamespace(props.namespace()).withName(name);
        if (dep.get() != null) dep.scale(0);
    }

    @Override
    public void stop(String appId, String slug) {
        sleep(appId, slug);
    }

    @Override
    public void destroy(String appId, String slug) {
        String ns = props.namespace();
        String name = K8sServiceResourceFactory.resourceName(slug);
        client.apps().deployments().inNamespace(ns).withName(name).delete();
        client.services().inNamespace(ns).withName(name).delete();
        client.secrets().inNamespace(ns).withName(name + "-env").delete();
        client.network().v1().networkPolicies().inNamespace(ns).withName(name + "-netpol").delete();
        client.persistentVolumeClaims().inNamespace(ns).withName(name + "-data").delete();
    }

    @Override
    public String logs(String appId, String slug, int tail) {
        if (isSiteOnlyProcess()) {
            // zhiye-site 使用最小权限 waker Role，不具备 pods/list 权限，直接跳过避免日志权限报错刷屏
            return "";
        }
        try {
            List<Pod> pods = client.pods().inNamespace(props.namespace()).withLabel("zhiye/app-id", appId).list().getItems();
            if (pods.isEmpty()) return "";
            String podName = pods.get(0).getMetadata().getName();
            int lines = Math.max(1, Math.min(tail <= 0 ? props.maxLogLines() : tail, 2000));
            String text = client.pods().inNamespace(props.namespace()).withName(podName).tailingLines(lines).getLog();
            return text == null ? "" : text;
        } catch (Exception e) {
            log.warn("读取 K8s Pod 日志失败 app={}: {}", appId, e.getMessage());
            return "";
        }
    }

    @Override
    public boolean isRunning(String appId, String slug) {
        return workloadState(appId, slug) == WorkloadState.RUNNING;
    }

    /** 共享卷（NFS/CSI）偶尔会瞬时变成只读，表现为 EROFS；但若所在路径是确定性的只读容器根文件系统，立即失败不阻塞。 */
    private void stageBuildContextWithRetry(DeploySpec spec, Path stageDir, StringBuilder buildLog) throws IOException {
        Path buildsRoot = stageDir.getParent();
        if (isDeterministicReadOnlyContainerMount(buildsRoot)) {
            throw new IOException("平台配置错误（非 NFS 瞬时故障）：构建暂存目录 " + buildsRoot
                    + " 位于只读容器根文件系统且未挂载可写卷，请确认构建任务仅在 zhiye-api 执行");
        }
        long[] backoffMs = {1000, 2000, 3000, 5000, 10000};
        IOException last = null;
        for (int attempt = 0; attempt <= backoffMs.length; attempt++) {
            try {
                stageBuildContext(spec, stageDir);
                if (attempt > 0) buildLog.append("[k8s] 构建暂存目录第 ").append(attempt + 1).append(" 次尝试成功\n");
                return;
            } catch (IOException e) {
                last = e;
                if (!isTransientReadOnly(e) || attempt == backoffMs.length) break;
                buildLog.append("[k8s] 构建暂存目录瞬时只读（").append(e.getMessage())
                        .append("），").append(backoffMs[attempt]).append("ms 后重试\n");
                try {
                    Thread.sleep(backoffMs[attempt]);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
                try { GitService.deleteRecursively(stageDir); } catch (Exception ignored) {}
            }
        }
        if (last != null && isTransientReadOnly(last)) {
            throw new IOException("共享存储瞬时只读（已自动重试 " + backoffMs.length + " 次，约 21 秒）：" + last.getMessage(), last);
        }
        throw last;
    }

    /** 检测路径是否落在了容器 OverlayFS 只读根文件系统上（如 zhiye-site 的 readOnlyRootFilesystem=true），此类配置只读重试绝无可能成功。 */
    static boolean isDeterministicReadOnlyContainerMount(Path targetPath) {
        if (targetPath == null) return false;
        Path mountsFile = Path.of("/proc/self/mounts");
        if (!Files.isReadable(mountsFile)) return false;
        try {
            String abs = targetPath.toAbsolutePath().normalize().toString();
            String bestMount = "";
            String bestFsType = "";
            String bestOpts = "";
            for (String line : Files.readAllLines(mountsFile, StandardCharsets.UTF_8)) {
                String[] parts = line.split("\\s+");
                if (parts.length < 4) continue;
                String mp = parts[1];
                boolean matches = "/".equals(mp) || abs.equals(mp) || abs.startsWith(mp + "/");
                if (matches && mp.length() > bestMount.length()) {
                    bestMount = mp;
                    bestFsType = parts[2];
                    bestOpts = parts[3];
                }
            }
            boolean isRo = Arrays.asList(bestOpts.split(",")).contains("ro");
            boolean isContainerRootFs = "overlay".equals(bestFsType) || "overlayfs".equals(bestFsType) || "/".equals(bestMount);
            return isRo && isContainerRootFs;
        } catch (Exception ignored) {
            return false;
        }
    }

    static boolean isTransientReadOnly(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            String m = t.getMessage();
            if (m != null && (m.contains("Read-only file system") || m.contains("EROFS"))) return true;
        }
        return false;
    }

    private void stageBuildContext(DeploySpec spec, Path stageDir) throws IOException {
        Files.createDirectories(stageDir);
        if (spec.sourceDir() != null && Files.isDirectory(spec.sourceDir())) {
            try (var stream = Files.walk(spec.sourceDir())) {
                for (Path src : (Iterable<Path>) stream::iterator) {
                    Path rel = spec.sourceDir().relativize(src);
                    if (rel.toString().isEmpty()) continue;
                    String first = rel.getName(0).toString();
                    if (".git".equals(first) || "node_modules".equals(first)) continue;
                    Path dst = stageDir.resolve(rel);
                    if (Files.isDirectory(src)) {
                        Files.createDirectories(dst);
                    } else if (Files.isRegularFile(src)) {
                        Files.createDirectories(dst.getParent());
                        Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
        if (spec.dockerfile() != null && !spec.dockerfile().isBlank()) {
            Files.writeString(stageDir.resolve("Dockerfile"), spec.dockerfile(), StandardCharsets.UTF_8);
        }
        NpmTarballMirror.rewriteLocks(stageDir, props.npmTarballCdn());
    }

    private void waitJobComplete(String ns, String jobName, Duration timeout, StringBuilder buildLog) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            Job j = client.batch().v1().jobs().inNamespace(ns).withName(jobName).get();
            if (j != null && j.getStatus() != null) {
                if (j.getStatus().getSucceeded() != null && j.getStatus().getSucceeded() > 0) {
                    appendJobLogs(ns, jobName, buildLog);
                    return;
                }
                if (j.getStatus().getFailed() != null && j.getStatus().getFailed() > 0) {
                    appendJobLogs(ns, jobName, buildLog);
                    throw new IllegalStateException("K8s 镜像构建失败（Job=" + jobName + "）\n" + buildLog);
                }
            }
            Thread.sleep(500);
        }
        throw new IllegalStateException("K8s 镜像构建超时（Job=" + jobName + "）");
    }

    private void appendJobLogs(String ns, String jobName, StringBuilder out) {
        try {
            List<Pod> pods = client.pods().inNamespace(ns).withLabel("job-name", jobName).list().getItems();
            if (!pods.isEmpty()) {
                String l = client.pods().inNamespace(ns).withName(pods.get(0).getMetadata().getName()).getLog();
                if (l != null) out.append(clipLongLogLines(l, 600)).append('\n');
            }
        } catch (Exception ignored) {}
    }

    /** 构建日志里常有超长的 RUN 命令回显，逐行截断，避免真正的报错被 4000/64000 字的上限挤掉。 */
    static String clipLongLogLines(String raw, int maxPerLine) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), 200_000));
        for (String line : raw.split("\\R")) {
            if (line.length() > maxPerLine) sb.append(line, 0, maxPerLine).append(" …（本行已截断）");
            else sb.append(line);
            sb.append('\n');
        }
        return sb.toString();
    }

    private void waitDeploymentReady(String ns, String name, Duration timeout) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            Deployment d = client.apps().deployments().inNamespace(ns).withName(name).get();
            if (d != null && d.getStatus() != null && d.getStatus().getReadyReplicas() != null && d.getStatus().getReadyReplicas() > 0) {
                return;
            }
            Thread.sleep(300);
        }
        throw new IllegalStateException("K8s 服务启动就绪超时（Deployment=" + name + "）");
    }
}
