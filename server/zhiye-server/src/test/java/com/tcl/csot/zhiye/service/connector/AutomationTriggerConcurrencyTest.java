package com.tcl.csot.zhiye.service.connector;

import com.sun.net.httpserver.HttpServer;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.service.runtime.ServiceCrypto;
import com.tcl.csot.zhiye.service.workspace.WorkspaceService;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 自动化触发器多副本去重、时区对齐（Asia/Shanghai）、软删除拦截与严格 Cron 校验回归测试。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/zhiye_test?currentSchema=ctx_trigger_dedup",
        "spring.flyway.schemas=ctx_trigger_dedup",
        "zhiye.connectors.allow-loopback-for-test=true",
        "zhiye.triggers.cron-poll-ms=3600000",
        "zhiye.triggers.timezone=Asia/Shanghai"
})
@ActiveProfiles({"api", "site", "test"})
class AutomationTriggerConcurrencyTest {

    @Autowired JdbcClient jdbc;
    @Autowired AppRepository apps;
    @Autowired WorkspaceService workspaces;
    @Autowired ServiceCrypto crypto;
    @Autowired EnterpriseConnectorService connectors;
    @Autowired AutomationTriggerService triggers;

    private HttpServer mockWebhook;
    private final AtomicInteger webhookHits = new AtomicInteger();
    private String wsId;
    private String appId;
    private String connId;

    @BeforeEach
    void setUp() throws Exception {
        webhookHits.set(0);
        mockWebhook = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockWebhook.createContext("/hook", ex -> {
            webhookHits.incrementAndGet();
            byte[] resp = "{\"code\":0,\"msg\":\"success\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        mockWebhook.start();

        wsId = workspaces.create().id();
        appId = Ids.newId("app");
        apps.insert(new AppRow(
                appId, wsId, "定时通知测试应用", false, "web", "", "", "", "", false, "agent", "default",
                false, "ready", "generate", "React", "static", true, "trg-" + appId.substring(appId.length() - 6),
                List.of(), null, null, null, null, null
        ));

        String hookUrl = "http://127.0.0.1:" + mockWebhook.getAddress().getPort() + "/hook";
        Map<String, Object> conn = connectors.upsert(wsId, Json.read("""
                {
                  "name": "测试飞书群机器人",
                  "kind": "feishu_bot",
                  "secrets": {"webhookUrl": "%s"}
                }
                """.formatted(hookUrl)));
        connId = String.valueOf(conn.get("id"));
    }

    @AfterEach
    void tearDown() {
        triggers.setSiteOnlyOverrideForTest(null);
        if (mockWebhook != null) mockWebhook.stop(0);
        if (appId != null) {
            jdbc.sql("delete from app_trigger where app_id = ?").param(appId).update();
            jdbc.sql("delete from app where id = ?").param(appId).update();
        }
        if (connId != null) {
            jdbc.sql("delete from enterprise_connector where id = ?").param(connId).update();
        }
        if (wsId != null) {
            jdbc.sql("delete from workspace where id = ?").param(wsId).update();
        }
    }

    @Test
    void multiReplicaAndRestartFireCronAtMostOncePerMinuteWithShanghaiTimezone() throws Exception {
        Map<String, Object> created = triggers.createOrUpdate(wsId, appId, Json.read("""
                {
                  "name": "早9点日报",
                  "kind": "cron",
                  "cronExpr": "0 9 * * *",
                  "actionType": "feishu_card",
                  "actionConfig": {
                    "connectorId": "%s",
                    "title": "早9点播报",
                    "content": "事件：{{event}}"
                  }
                }
                """.formatted(connId)));
        String triggerId = String.valueOf(created.get("id"));

        // 1. 时区验证：09:00 UTC 等于北京时间 17:00，不应触发 "0 9 * * *"
        ZonedDateTime utcNineAm = ZonedDateTime.of(2026, 12, 4, 9, 0, 0, 0, ZoneOffset.UTC);
        assertEquals(0, triggers.pollCronTriggersAt(utcNineAm));

        // 2. 多副本并发抢占：模拟 2 个独立 api 副本实例、8 个并发线程在 01:00 UTC（= 09:00 Asia/Shanghai）同时轮询
        AutomationTriggerService replicaA = new AutomationTriggerService(jdbc, apps, crypto, connectors);
        AutomationTriggerService replicaB = new AutomationTriggerService(jdbc, apps, crypto, connectors);
        ZonedDateTime shanghaiNineAm = ZonedDateTime.of(2026, 12, 4, 1, 0, 0, 0, ZoneOffset.UTC);

        ExecutorService pool = Executors.newFixedThreadPool(8);
        CyclicBarrier barrier = new CyclicBarrier(8);
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            AutomationTriggerService svc = (i % 2 == 0) ? replicaA : replicaB;
            futures.add(pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return svc.pollCronTriggersAt(shanghaiNineAm);
            }));
        }
        int totalDispatched = 0;
        for (Future<Integer> f : futures) {
            totalDispatched += f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        assertEquals(1, totalDispatched, "多副本并发轮询同一分钟时，全集群只能有 1 个副本成功抢占执行");
        awaitRunCount(triggerId, 1);
        assertEquals(1, webhookHits.get(), "飞书卡片实际发送次数应严格等于 1");

        // 3. 节点重启同一分钟内再次扫描（内存缓存为空）：应被数据库 last_cron_minute 拦住不重发
        AutomationTriggerService restartedReplica = new AutomationTriggerService(jdbc, apps, crypto, connectors);
        assertEquals(0, restartedReplica.pollCronTriggersAt(shanghaiNineAm.plusSeconds(20)));
        assertEquals(1, webhookHits.get());

        // 4. site-only 进程不执行 Cron 调度
        restartedReplica.setSiteOnlyOverrideForTest(true);
        triggers.createOrUpdate(wsId, appId, Json.read("""
                {
                  "id": "%s",
                  "name": "每5分钟播报",
                  "kind": "cron",
                  "cronExpr": "*/5 * * * *",
                  "actionType": "feishu_card",
                  "actionConfig": {"connectorId": "%s", "title": "5分钟播报", "content": "{{event}}"}
                }
                """.formatted(triggerId, connId)));
        assertEquals(0, restartedReplica.pollCronTriggersAt(shanghaiNineAm.plusMinutes(5)));
        assertEquals(1, webhookHits.get());

        // 5. 切回 api 进程后，进入下一命中分钟应正常触发第 2 次
        restartedReplica.setSiteOnlyOverrideForTest(false);
        assertEquals(1, restartedReplica.pollCronTriggersAt(shanghaiNineAm.plusMinutes(5)));
        awaitRunCount(triggerId, 2);
        assertEquals(2, webhookHits.get());
    }

    @Test
    void softDeletedAppNeverFiresCronWebhookOrDbTriggers() throws Exception {
        Map<String, Object> cronTrg = triggers.createOrUpdate(wsId, appId, Json.read("""
                {
                  "name": "软删测试定时",
                  "kind": "cron",
                  "cronExpr": "*/5 * * * *",
                  "actionType": "feishu_card",
                  "actionConfig": {"connectorId": "%s", "title": "t", "content": "c"}
                }
                """.formatted(connId)));
        Map<String, Object> whTrg = triggers.createOrUpdate(wsId, appId, Json.read("""
                {
                  "name": "软删测试Webhook",
                  "kind": "webhook",
                  "webhookSecret": "sec-soft-del",
                  "actionType": "feishu_card",
                  "actionConfig": {"connectorId": "%s", "title": "t", "content": "c"}
                }
                """.formatted(connId)));
        triggers.createOrUpdate(wsId, appId, Json.read("""
                {
                  "name": "软删测试DB钩子",
                  "kind": "db_insert",
                  "tableName": "orders",
                  "actionType": "feishu_card",
                  "actionConfig": {"connectorId": "%s", "title": "t", "content": "c"}
                }
                """.formatted(connId)));

        // 软删除应用
        jdbc.sql("update app set deleted_at = now() where id = ?").param(appId).update();

        // Cron 不应触发
        ZonedDateTime t = ZonedDateTime.of(2026, 12, 4, 9, 5, 0, 0, ZoneId.of("Asia/Shanghai"));
        assertEquals(0, triggers.pollCronTriggersAt(t));
        assertFalse(triggers.claimCronMinute(String.valueOf(cronTrg.get("id")), Math.floorDiv(t.toEpochSecond(), 60L)));

        // Webhook 应返回 404
        String whId = String.valueOf(whTrg.get("id"));
        ApiException ex = assertThrows(ApiException.class,
                () -> triggers.handleWebhookTrigger(whId, "sec-soft-del", null, "{}", Json.obj()));
        assertEquals(HttpStatus.NOT_FOUND, ex.status());

        // DB 钩子不应触发
        triggers.onCloudRowEvent(appId, "orders", "db_insert", Map.of("id", "1"));
        Thread.sleep(200);
        assertEquals(0, webhookHits.get());
    }

    @Test
    void cronValidationAndStandardSyntaxWorkAccurately() {
        // 合法表达式
        assertDoesNotThrow(() -> AutomationTriggerService.validateCron("*/5 * * * *"));
        assertDoesNotThrow(() -> AutomationTriggerService.validateCron("0 9 * * 1-5"));
        assertDoesNotThrow(() -> AutomationTriggerService.validateCron("0 9 * * 7"));
        assertDoesNotThrow(() -> AutomationTriggerService.validateCron("0 9 * * 5-7"));
        assertDoesNotThrow(() -> AutomationTriggerService.validateCron("0-30/10 8-18/2 1,15 * 0,6"));

        // 非法表达式全部拒绝
        for (String bad : List.of(
                "", "   ", "* * * *", "abc * * * *", "60 * * * *", "* 24 * * *",
                "* * 0 * *", "* * 32 * *", "* * * 13 *", "* * * * 8",
                "*/0 * * * *", "*/-1 * * * *", "5-2 * * * *", "1,,2 * * * *", "1, * * * *")) {
            assertThrows(ApiException.class, () -> AutomationTriggerService.validateCron(bad), "应拒绝非法 Cron: " + bad);
        }

        // 周日（0 和 7 都表示周日）与范围步长匹配
        ZonedDateTime sundayNine = ZonedDateTime.of(2026, 12, 6, 9, 0, 0, 0, ZoneId.of("Asia/Shanghai"));
        assertTrue(AutomationTriggerService.cronMatches("0 9 * * 0", sundayNine));
        assertTrue(AutomationTriggerService.cronMatches("0 9 * * 7", sundayNine));
        assertTrue(AutomationTriggerService.cronMatches("0 9 * * 5-7", sundayNine));
        assertFalse(AutomationTriggerService.cronMatches("0 9 * * 1-5", sundayNine));

        ZonedDateTime t10 = ZonedDateTime.of(2026, 12, 4, 10, 20, 0, 0, ZoneId.of("Asia/Shanghai"));
        assertTrue(AutomationTriggerService.cronMatches("0-30/10 8-18/2 * * *", t10));
        assertFalse(AutomationTriggerService.cronMatches("0-30/10 8-18/2 * * *", t10.withMinute(40)));
        assertFalse(AutomationTriggerService.cronMatches("0-30/10 8-18/2 * * *", t10.withHour(9)));
    }

    private void awaitRunCount(String triggerId, long expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            Long cnt = jdbc.sql("select run_count from app_trigger where id = ?").param(triggerId).query(Long.class).single();
            if (cnt != null && cnt >= expected) return;
            Thread.sleep(50);
        }
        Long actual = jdbc.sql("select run_count from app_trigger where id = ?").param(triggerId).query(Long.class).single();
        assertEquals(expected, actual, "等待触发器异步执行完成超时");
    }
}
