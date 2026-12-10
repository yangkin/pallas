package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.config.FivestarProperties;
import com.tcl.csot.zhiye.config.ServiceRuntimeProperties;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.controller.HealthController;
import com.tcl.csot.zhiye.filter.SsoAuthFilter;
import com.tcl.csot.zhiye.sandbox.k8s.K8sSandboxProperties;
import com.tcl.csot.zhiye.sandbox.k8s.SandboxPodFactory;
import com.tcl.csot.zhiye.service.auth.AuthService;
import com.tcl.csot.zhiye.service.common.RuntimeMetricsService;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import io.fabric8.kubernetes.api.model.Pod;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 配置绑定、沙箱临时存储请求、健康探针免鉴权/零匿名空间、内部 Prometheus 指标与代理拦截验证。 */
class ConfigBindingAndHealthMetricsTest extends IntegrationTest {
    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private RuntimeMetricsService runtimeMetrics;

    private static MockEnvironment loadAppAndK8sEnv(Map<String, String> envOverrides) throws Exception {
        var loader = new YamlPropertySourceLoader();
        var baseSources = loader.load("app", new ClassPathResource("application.yml"));
        var k8sSources = loader.load("k8s", new ClassPathResource("application-k8s.yml"));
        var env = new MockEnvironment();
        envOverrides.forEach(env::setProperty);
        // application-k8s.yml 覆盖 application.yml，模拟 SPRING_PROFILES_ACTIVE=api,k8s
        k8sSources.forEach(env.getPropertySources()::addLast);
        baseSources.forEach(env.getPropertySources()::addLast);
        return env;
    }

    @Test
    void applicationAndK8sYamlBindEnvOverridesAndDefaults() throws Exception {
        // 1. 验证 K8s 默认值绑定
        MockEnvironment defaultEnv = loadAppAndK8sEnv(Map.of());
        Binder defaultBinder = Binder.get(defaultEnv);

        FivestarProperties defaultFivestar = defaultBinder.bindOrCreate("zhiye.fivestar", FivestarProperties.class);
        assertThat(defaultFivestar.quotaBillingBaseUrl()).isEmpty();

        K8sSandboxProperties defaultK8s = defaultBinder.bindOrCreate("zhiye.sandbox.k8s", K8sSandboxProperties.class);
        assertThat(defaultK8s.extraEnv()).containsEntry("ZHIYE_MODEL_CONTEXT_WINDOW", "220000");
        assertThat(defaultK8s.resources().ephemeralStorageRequest()).isEqualTo("1Gi");
        assertThat(defaultK8s.resources().ephemeralStorageLimit()).isEqualTo("5Gi");

        ZhiyeProperties defaultZhiye = defaultBinder.bindOrCreate("zhiye", ZhiyeProperties.class);
        assertThat(defaultZhiye.workspace().dailyTaskLimit()).isEqualTo(50);
        assertThat(defaultZhiye.workspace().maxApps()).isEqualTo(10);
        assertThat(defaultZhiye.workspace().secureCookie()).isTrue();
        assertThat(defaultZhiye.databaseQuota().cloudMaxRowsPerTable()).isEqualTo(1_000_000L);

        ServiceRuntimeProperties defaultSvc = defaultBinder.bindOrCreate("zhiye.service-runtime", ServiceRuntimeProperties.class);
        assertThat(defaultSvc.buildNamespace()).isEqualTo("zhiye-builds");
        assertThat(defaultSvc.egressAllowedCidrs()).isEmpty();

        assertThat(defaultEnv.getProperty("spring.task.scheduling.pool.size")).isEqualTo("8");
        assertThat(defaultEnv.getProperty("zhiye.task.max-queue-depth")).isEqualTo("200");
        assertThat(defaultEnv.getProperty("zhiye.cloud.query-statement-timeout-ms")).isEqualTo("10000");
        assertThat(defaultEnv.getProperty("zhiye.functions.max-concurrency")).isEqualTo("8");
        assertThat(defaultEnv.getProperty("zhiye.functions.acquire-timeout-ms")).isEqualTo("3000");
        assertThat(defaultEnv.getProperty("zhiye.scripts.max-concurrency")).isEqualTo("4");
        assertThat(defaultEnv.getProperty("zhiye.scripts.acquire-timeout-ms")).isEqualTo("3000");
        assertThat(defaultEnv.getProperty("zhiye.assistant.max-concurrency")).isEqualTo("64");
        assertThat(defaultEnv.getProperty("zhiye.service-runtime.max-build-concurrency")).isEqualTo("4");
        assertThat(defaultEnv.getProperty("zhiye.service-runtime.status-cache-ttl-ms")).isEqualTo("5000");

        // 2. 验证环境变量覆盖绑定与 SandboxPodFactory 临时存储请求透传
        MockEnvironment overrideEnv = loadAppAndK8sEnv(Map.ofEntries(
                Map.entry("ZHIYE_QUOTA_BILLING_BASE_URL", "http://metis.csot.tcl.com/quota-billing-service"),
                Map.entry("ZHIYE_MODEL_CONTEXT_WINDOW", "180000"),
                Map.entry("ZHIYE_SANDBOX_EPHEMERAL_REQUEST", "2Gi"),
                Map.entry("ZHIYE_SANDBOX_EPHEMERAL_LIMIT", "8Gi"),
                Map.entry("ZHIYE_SANDBOX_TMP_LIMIT", "3Gi"),
                Map.entry("ZHIYE_WORKSPACE_DAILY_TASK_LIMIT", "75"),
                Map.entry("ZHIYE_WORKSPACE_MAX_APPS", "15"),
                Map.entry("ZHIYE_WORKSPACE_SECURE_COOKIE", "false"),
                Map.entry("ZHIYE_SERVICE_EGRESS_ALLOWED_CIDRS", "10.110.170.10/32,10.0.0.0/8"),
                Map.entry("ZHIYE_SERVICE_RUNTIME_BUILD_NAMESPACE", "zhiye"),
                Map.entry("ZHIYE_SCHEDULER_POOL_SIZE", "12"),
                Map.entry("ZHIYE_DENO_DIR", "/tmp/deno-cache"),
                Map.entry("ZHIYE_DB_CLOUD_MAX_ROWS_PER_TABLE", "2000000")
        ));
        Binder overrideBinder = Binder.get(overrideEnv);

        FivestarProperties fivestar = overrideBinder.bindOrCreate("zhiye.fivestar", FivestarProperties.class);
        assertThat(fivestar.quotaBillingBaseUrl()).isEqualTo("http://metis.csot.tcl.com/quota-billing-service");

        K8sSandboxProperties k8s = overrideBinder.bindOrCreate("zhiye.sandbox.k8s", K8sSandboxProperties.class);
        assertThat(k8s.extraEnv()).containsEntry("ZHIYE_MODEL_CONTEXT_WINDOW", "180000");
        assertThat(k8s.resources().ephemeralStorageRequest()).isEqualTo("2Gi");
        assertThat(k8s.resources().ephemeralStorageLimit()).isEqualTo("8Gi");

        Pod pod = SandboxPodFactory.build(k8s, new SandboxPodFactory.Input(
                "sb-eph-test", "task_eph", "workspaces/t1", "agents/t1", false, 600, Map.of()));
        var container = pod.getSpec().getContainers().get(0);
        assertThat(container.getResources().getRequests().get("ephemeral-storage").toString()).isEqualTo("2Gi");
        assertThat(container.getResources().getLimits().get("ephemeral-storage").toString()).isEqualTo("8Gi");

        // 兼容旧 5 参构造器
        var legacyRes = new K8sSandboxProperties.Resources("2", "2", "4Gi", "4Gi", "6Gi");
        assertThat(legacyRes.ephemeralStorageRequest()).isEqualTo("1Gi");
        assertThat(legacyRes.ephemeralStorageLimit()).isEqualTo("6Gi");

        ZhiyeProperties zhiye = overrideBinder.bindOrCreate("zhiye", ZhiyeProperties.class);
        assertThat(zhiye.workspace().dailyTaskLimit()).isEqualTo(75);
        assertThat(zhiye.workspace().maxApps()).isEqualTo(15);
        assertThat(zhiye.workspace().secureCookie()).isFalse();
        assertThat(zhiye.databaseQuota().cloudMaxRowsPerTable()).isEqualTo(2_000_000L);

        ServiceRuntimeProperties svc = overrideBinder.bindOrCreate("zhiye.service-runtime", ServiceRuntimeProperties.class);
        assertThat(svc.buildNamespace()).isEqualTo("zhiye");
        assertThat(svc.egressAllowedCidrs()).containsExactly("10.110.170.10/32", "10.0.0.0/8");

        assertThat(overrideEnv.getProperty("spring.task.scheduling.pool.size")).isEqualTo("12");
        assertThat(overrideEnv.getProperty("zhiye.functions.deno-dir")).isEqualTo("/tmp/deno-cache");
    }

    @Test
    void healthProbesSucceedWithoutAuthAndNeverCreateOrphanWorkspaces() {
        long workspacesBefore = jdbc.sql("select count(*) from workspace").query(Long.class).single();

        Client.Res live = client().get("/api/health/live");
        assertThat(live.status()).isEqualTo(200);
        JsonNode liveJson = live.json();
        assertThat(liveJson.path("status").asText()).isEqualTo("UP");
        assertThat(live.raw().headers().allValues("set-cookie")).isEmpty();

        Client.Res ready = client().get("/api/health/ready");
        assertThat(ready.status()).isEqualTo(200);
        JsonNode readyJson = ready.json();
        assertThat(readyJson.path("status").asText()).isEqualTo("UP");
        assertThat(readyJson.path("db").asText()).isEqualTo("UP");
        assertThat(ready.raw().headers().allValues("set-cookie")).isEmpty();

        Client.Res health = client().get("/api/health");
        assertThat(health.status()).isEqualTo(200);
        assertThat(health.json().path("status").asText()).isEqualTo("UP");
        assertThat(health.json().path("db").asText()).isEqualTo("UP");
        assertThat(health.raw().headers().allValues("set-cookie")).isEmpty();

        long workspacesAfter = jdbc.sql("select count(*) from workspace").query(Long.class).single();
        assertThat(workspacesAfter).isEqualTo(workspacesBefore);
    }

    @Test
    void healthReadyReturns503WhenDatabaseFails() {
        JdbcClient failingJdbc = Mockito.mock(JdbcClient.class);
        when(failingJdbc.sql("SELECT 1")).thenThrow(new RuntimeException("connection refused"));
        HealthController controller = new HealthController(failingJdbc, null, null);

        ResponseEntity<Map<String, Object>> res = controller.ready();
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(res.getBody()).containsEntry("status", "DOWN").containsEntry("db", "DOWN");
        assertThat(String.valueOf(res.getBody().get("error"))).contains("connection refused");
    }

    @Test
    void ssoFilterAllowsExactHealthPathsAndBlocksObfuscatedHealthPaths() throws Exception {
        AuthService auth = Mockito.mock(AuthService.class);
        when(auth.ssoEnabled()).thenReturn(true);
        when(auth.currentUser(any())).thenReturn(Optional.empty());
        SsoAuthFilter filter = new SsoAuthFilter(auth, new StaticMessageSource());

        for (String path : new String[]{"/api/health", "/api/health/live", "/api/health/ready"}) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", path);
            MockHttpServletResponse res = new MockHttpServletResponse();
            boolean[] passed = {false};
            filter.doFilter(req, res, (rq, rs) -> passed[0] = true);
            assertThat(passed[0]).as("SSO 模式下精确健康探针路径必须放行: " + path).isTrue();
            assertThat(res.getStatus()).isEqualTo(200);
        }
        verify(auth, never()).currentUser(any());

        for (String obfuscated : new String[]{"/api/health;x=1", "/api/health/../apps", "/api/health/live;foo=bar"}) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", obfuscated);
            MockHttpServletResponse res = new MockHttpServletResponse();
            boolean[] passed = {false};
            filter.doFilter(req, res, (rq, rs) -> passed[0] = true);
            assertThat(passed[0]).as("混淆探针路径绝不能绕过 SSO 鉴权: " + obfuscated).isFalse();
            assertThat(res.getStatus()).isEqualTo(401);
        }
    }

    @Test
    void internalPrometheusExposesJvmHikariAndCachedQueueMetricsAndBlocksProxyHeaders() {
        Client c = client();
        Client.Res direct = c.get("/internal/metrics/prometheus");
        assertThat(direct.status()).isEqualTo(200);
        assertThat(direct.raw().headers().firstValue("content-type").orElse("")).contains("text/plain");
        assertThat(direct.body())
                .contains("zhiye_jvm_heap_used_bytes ")
                .contains("zhiye_jvm_heap_max_bytes ")
                .contains("zhiye_jvm_threads_live ")
                .contains("zhiye_jvm_threads_daemon ")
                .contains("zhiye_process_uptime_seconds ")
                .contains("zhiye_db_pool_active ")
                .contains("zhiye_db_pool_idle ")
                .contains("zhiye_db_pool_pending ")
                .contains("zhiye_db_pool_total ")
                .contains("zhiye_db_pool_max ")
                .contains("zhiye_functions_active ")
                .contains("zhiye_functions_max ")
                .contains("zhiye_functions_rejected_total ")
                .contains("zhiye_scripts_active ")
                .contains("zhiye_scripts_max ")
                .contains("zhiye_assistant_streams_active ")
                .contains("zhiye_assistant_streams_max ")
                .contains("zhiye_tasks_queued ")
                .contains("zhiye_tasks_running ")
                .contains("zhiye_tasks_total{status=\"succeeded\"");

        // 20 秒 TTL 缓存命中验证：连续抓取复用缓存结果
        String first = runtimeMetrics.prometheusCached();
        String second = runtimeMetrics.prometheusCached();
        assertThat(second).isSameAs(first);

        // 经外部 Ingress/代理转发携带任一代理头必须返回 404
        assertThat(c.send("GET", "/internal/metrics/prometheus", null, Map.of("X-Forwarded-For", "10.0.0.1")).status())
                .isEqualTo(404);
        assertThat(c.send("GET", "/internal/metrics/prometheus", null, Map.of("X-Forwarded-Host", "pallas.csot.tcl.com")).status())
                .isEqualTo(404);
        assertThat(c.send("GET", "/internal/metrics/prometheus", null, Map.of("Forwarded", "for=10.0.0.1")).status())
                .isEqualTo(404);
    }
}
