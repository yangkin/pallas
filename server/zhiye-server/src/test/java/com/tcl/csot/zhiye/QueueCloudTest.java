package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 任务进行中点「共享云服务」：启用跟着排队消息走，轮到它才启用；撤回就不启用。 */
class QueueCloudTest extends IntegrationTest {

    private static boolean cloudOn(Client c, String appId) {
        return c.ok(c.get("/api/apps/" + appId + "/cloud")).path("enabled").asBoolean();
    }

    @Test
    void cloudEnablesOnlyWhenQueuedMessageRuns() {
        Client c = client();
        String appId = c.createApp("做一个点击计数器").path("id").asText();
        c.waitTask(c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText());

        String running = c.ok(c.post("/api/apps/" + appId + "/messages", Map.of("content", "加一个说明文字 [slow]")))
                .path("task").path("id").asText();

        // 撤回：不启用；同时验证超过 2000 字（如携带企业生态能力块）的长排队消息在真实 PostgreSQL 中可正常入队（V70 放宽至 12000 字）
        String longQueued = "长排队测试：" + "保留原布局并补充导出列。".repeat(260);
        assertThat(longQueued.length()).isGreaterThan(2500);
        JsonNode longItem = c.ok(c.post("/api/tasks/" + running + "/queued", Map.of("content", longQueued)));
        assertThat(longItem.path("content").asText()).hasSize(longQueued.length());
        assertThat(c.send("DELETE", "/api/queued/" + longItem.path("id").asText(), null, Map.of()).status()).isEqualTo(204);

        JsonNode first = c.ok(c.post("/api/tasks/" + running + "/queued", Map.of("content", "设计表结构", "enableCloud", true)));
        assertThat(first.path("enableCloud").asBoolean()).isTrue();
        assertThat(cloudOn(c, appId)).isFalse();
        assertThat(c.send("DELETE", "/api/queued/" + first.path("id").asText(), null, Map.of()).status()).isEqualTo(204);
        assertThat(cloudOn(c, appId)).isFalse();

        // 不撤回：先验证取消运行中任务绝不静默消费排队消息（也不提前启用云服务）
        c.ok(c.post("/api/tasks/" + running + "/queued", Map.of("content", "设计表结构", "enableCloud", true)));
        assertThat(cloudOn(c, appId)).isFalse();
        c.waitUntil(running, t -> "RUNNING".equals(t.path("status").asText()));
        c.ok(c.post("/api/tasks/" + running + "/cancel", Map.of()));
        assertThat(c.waitTask(running).path("status").asText()).isEqualTo("CANCELLED");
        assertThat(cloudOn(c, appId)).as("任务取消时绝不自动续跑排队消息或启用云服务").isFalse();
        assertThat(c.ok(c.get("/api/apps/" + appId + "/queued")).size()).isEqualTo(1);

        // 当任务正常 SUCCEEDED 完成后，排队消息自动续跑并启用云服务
        String succeeding = c.ok(c.post("/api/apps/" + appId + "/messages", Map.of("content", "优化页脚文案")))
                .path("task").path("id").asText();
        assertThat(c.waitTask(succeeding).path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode next = null;
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            next = c.ok(c.get("/api/apps/" + appId)).path("activeTask");
            if (next.hasNonNull("id") && !next.path("id").asText().equals(succeeding)) break;
            if (cloudOn(c, appId) && c.ok(c.get("/api/apps/" + appId + "/queued")).isEmpty()) break;
            try { Thread.sleep(200); } catch (InterruptedException e) { throw new RuntimeException(e); }
        }
        assertThat(cloudOn(c, appId)).isTrue();
        if (next != null && next.hasNonNull("id") && !next.path("id").asText().equals(succeeding)) {
            c.waitTask(next.path("id").asText(), Duration.ofSeconds(60));
        }
        assertThat(c.ok(c.get("/api/apps/" + appId + "/queued")).isEmpty()).isTrue();
    }
}
