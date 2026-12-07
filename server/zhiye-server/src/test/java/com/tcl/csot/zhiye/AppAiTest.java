package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 应用内 AI：预览带令牌调用、发布站点同源调用；没用到 zhiye.ai 的站点不开放；参数校验。 */
class AppAiTest extends IntegrationTest {
    @Autowired JdbcClient jdbc;

    @Test
    void previewAndPublishedChatOnlyWhenAppUsesAi() {
        Client c = client();
        String id = c.createApp("做一个合同字段抽取工具").path("id").asText();
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + id + "/generate", Map.of())).path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");

        // 还没用到 AI：发布站点的同源接口不开放，页面也不注入 SDK
        JsonNode pub = c.ok(c.post("/api/apps/" + id + "/publish", Map.of()));
        String host = pub.path("siteUrl").asText().replace("http://", "").replace("/", "").replace(":8083", ":" + port);
        Map<String, String> h = Map.of("Host", host, "X-Zhiye-Request", "1");
        assertThat(c.getWithHost("/", host).body()).doesNotContain("/__zhiye/sdk.js");
        assertThat(c.send("POST", "/__zhiye/ai/chat", Map.of("messages", List.of(Map.of("role", "user", "content", "hi"))), h).code()).isEqualTo("AI_NOT_USED");

        // 页面里调用 zhiye.ai：重新构建后预览注入令牌，发布站点开放同源接口
        String v1 = c.ok(c.get("/api/apps/" + id)).path("currentVersion").path("id").asText();
        String lib = "export const extract = (t: string) => window.zhiye.ai.chat(t);\n";
        JsonNode save = c.ok(c.post("/api/apps/" + id + "/code", Map.of("baseVersionId", v1, "files", List.of(Map.of("path", "src/lib/ai.ts", "content", lib)))));
        assertThat(c.waitTask(save.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");

        String preview = local(c.ok(c.get("/api/apps/" + id)).path("previewUrl").asText());
        String page = c.get(preview).body();
        assertThat(page).contains("window.__ZHIYE_CLOUD__").contains("\"token\"");
        String token = page.replaceAll("(?s).*\"token\":\"([^\"]+)\".*", "$1");
        Map<String, String> auth = Map.of("Authorization", "Bearer " + token);
        JsonNode r = c.ok(c.send("POST", "/cloud/" + id + "/ai/chat", Map.of("system", "你是助手", "messages", List.of(Map.of("role", "user", "content", "总结一下"))), auth));
        assertThat(r.path("content").asText()).isEqualTo("好");
        assertThat(r.path("usage").path("completionTokens").asInt()).isEqualTo(20);

        // 校验：空消息、角色、图片格式、令牌不对应
        assertThat(c.send("POST", "/cloud/" + id + "/ai/chat", Map.of("messages", List.of()), auth).status()).isEqualTo(400);
        assertThat(c.send("POST", "/cloud/" + id + "/ai/chat", Map.of("messages", List.of(Map.of("role", "system", "content", "x"))), auth).status()).isEqualTo(400);
        assertThat(c.send("POST", "/cloud/" + id + "/ai/chat", Map.of("messages", List.of(Map.of("role", "user", "content", "看图")), "images", List.of("http://evil/x.png")), auth).status()).isEqualTo(400);
        assertThat(c.ok(c.send("POST", "/cloud/" + id + "/ai/chat", Map.of("messages", List.of(Map.of("role", "user", "content", "看图")),
                "images", List.of("data:image/png;base64,iVBORw0KGgo=")), auth)).path("content").asText()).isNotNull();
        // 原生兼容 OpenAI 多模态 content 数组，超 60k 字符的大 base64 图绝不误报 MAX_CHARS
        String bigBase64 = "data:image/png;base64," + "A".repeat(70_000);
        assertThat(c.ok(c.send("POST", "/cloud/" + id + "/ai/chat", Map.of("messages", List.of(Map.of(
                "role", "user",
                "content", List.of(
                        Map.of("type", "text", "text", "识别这张大图片"),
                        Map.of("type", "image_url", "image_url", Map.of("url", bigBase64)))))), auth))
                .path("content").asText()).isEqualTo("好");
        assertThat(c.send("POST", "/cloud/app_other/ai/chat", Map.of("messages", List.of(Map.of("role", "user", "content", "x"))), auth).status()).isEqualTo(404);
        assertThat(c.send("POST", "/cloud/" + id + "/ai/chat", Map.of("messages", List.of(Map.of("role", "user", "content", "x"))), Map.of()).status()).isEqualTo(401);

        // 上游出错：502 + 中文说明，且 platform_event_log 正确归属 app_id / workspace_id 且不打印无意义 Java 堆栈
        String wsId = c.ok(c.get("/api/workspace")).path("id").asText();
        com.tcl.csot.zhiye.support.FakeUpstreamController.failNext = 5;
        var bad = c.send("POST", "/cloud/" + id + "/ai/chat", Map.of("messages", List.of(Map.of("role", "user", "content", "x"))), auth);
        assertThat(bad.status()).isEqualTo(502);
        assertThat(bad.code()).isEqualTo("AI_UNAVAILABLE");
        com.tcl.csot.zhiye.support.FakeUpstreamController.failNext = 0;
        var evRow = jdbc.sql("select workspace_id, app_id, detail from platform_event_log where status_code = 502 and app_id = ? order by id desc limit 1")
                .param(id)
                .query((rs, i) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)})
                .single();
        assertThat(evRow[0]).isEqualTo(wsId);
        assertThat(evRow[1]).isEqualTo(id);
        assertThat(evRow[2] == null ? "" : evRow[2]).doesNotContain("at com.tcl.csot.zhiye");

        // 上游 403 模型未开通：返回 AI_MODEL_UNAVAILABLE（非笼统 AI_UNAVAILABLE）
        com.tcl.csot.zhiye.support.FakeUpstreamController.simulateModel403WithRawReq = true;
        try {
            var bad403 = c.send("POST", "/cloud/" + id + "/ai/chat", Map.of("messages", List.of(Map.of("role", "user", "content", "x"))), auth);
            assertThat(bad403.status()).isEqualTo(502);
            assertThat(bad403.code()).isEqualTo("AI_MODEL_UNAVAILABLE");
        } finally {
            com.tcl.csot.zhiye.support.FakeUpstreamController.simulateModel403WithRawReq = false;
        }

        // 重新发布后站点可用，页面里没有令牌
        c.ok(c.post("/api/apps/" + id + "/publish", Map.of()));
        String site = c.getWithHost("/", host).body();
        assertThat(site).contains("/__zhiye/sdk.js").doesNotContain("\"token\"");
        assertThat(c.ok(c.send("POST", "/__zhiye/ai/chat", Map.of("messages", List.of(Map.of("role", "user", "content", "hi"))), h)).path("content").asText()).isEqualTo("好");
        assertThat(c.send("POST", "/__zhiye/ai/chat", Map.of("messages", List.of(Map.of("role", "user", "content", "hi"))), Map.of("Host", host)).status()).isEqualTo(400);
    }
}
