package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.service.app.AppService;
import com.tcl.csot.zhiye.service.chat.AskService;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 生态级「应用 AI 助手」端到端集成测试：
 * 1. 工作空间预设 CRUD（内置零配置标准版始终置顶且不可删除，自定义预设支持增改删）。
 * 2. 应用级热开关：默认关闭时预览不注入 assistant.js 且对话接口 403；开启后预览、发布站点即时注入，社区快照 /t/ 绝不注入。
 * 3. 端到端数据面查数 + 确定性服务端 BigDecimal 聚合 + Generative UI SSE 流（status / step_done / provenance / delta / done）与停止接口。
 * 4. 创建应用时携带 assistantEnabled=true 自动启用。
 */
class AppAssistantServiceTest extends IntegrationTest {
    static { System.setProperty("KIMI_API_KEY", System.getenv().getOrDefault("KIMI_API_KEY", "test-key")); }

    @Autowired CloudService cloud;
    @Autowired AppService appService;
    @Autowired JdbcClient jdbc;

    private JsonNode previewCfg(Client c, String appId) {
        String url = local(c.ok(c.get("/api/apps/" + appId)).path("previewUrl").asText());
        String html = c.get(url).body();
        Matcher m = Pattern.compile("window.__ZHIYE_CLOUD__=(\\{.*?\\});</script>").matcher(html);
        assertThat(m.find()).as("预览页注入 window.__ZHIYE_CLOUD__").isTrue();
        return Json.read(m.group(1));
    }

    @Test
    void presetCrudAndBuiltinProtection() {
        Client c = client();
        JsonNode initial = c.ok(c.get("/api/assistant-presets"));
        assertThat(initial.isArray()).isTrue();
        assertThat(initial.size()).isGreaterThanOrEqualTo(1);
        assertThat(initial.get(0).path("id").asText()).isEqualTo("builtin-default");
        assertThat(initial.get(0).path("builtin").asBoolean()).isTrue();

        // 不能删除内置预设
        assertThat(c.send("DELETE", "/api/assistant-presets/builtin-default", null, Map.of()).status()).isEqualTo(400);

        // 新建自定义预设
        JsonNode created = c.ok(c.post("/api/assistant-presets", Map.of(
                "name", "经营效益分析专家",
                "description", "自动汇总效益指标并输出结构化报告",
                "welcomeMessage", "你好，我是经营效益分析助手",
                "systemPersona", "优先给结论再给图表",
                "knowledgeText", "总效益 = 降本收益 + 良率收益",
                "quickPrompts", List.of("今年总效益是多少", "按厂区画效益对比图"),
                "capabilities", Map.of("pageContext", true, "cloudDb", true, "dataSources", true, "reportExport", true)
        )));
        String pid = created.path("id").asText();
        assertThat(pid).isNotBlank();
        assertThat(created.path("builtin").asBoolean()).isFalse();
        assertThat(created.path("name").asText()).isEqualTo("经营效益分析专家");

        // 更新预设
        JsonNode updated = c.ok(c.send("PUT", "/api/assistant-presets/" + pid, Map.of(
                "name", "经营分析专家 V2",
                "knowledgeText", "所有金额单位均为万元"
        ), Map.of()));
        assertThat(updated.path("name").asText()).isEqualTo("经营分析专家 V2");
        assertThat(updated.path("knowledgeText").asText()).isEqualTo("所有金额单位均为万元");

        // 删除预设
        c.ok(c.send("DELETE", "/api/assistant-presets/" + pid, null, Map.of()));
        JsonNode after = c.ok(c.get("/api/assistant-presets"));
        for (JsonNode p : after) {
            assertThat(p.path("id").asText()).isNotEqualTo(pid);
        }
    }

    @Test
    void hotToggleInjectionAcrossPreviewPublishedSiteAndNeverOnCommunitySnapshot() {
        Client c = client();
        JsonNode app = c.createApp("做一个经营效益展示看板");
        String appId = app.path("id").asText();
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");

        // 默认关闭：预览 HTML 不含 assistant.js，数据面对话返回 403 ASSISTANT_DISABLED
        JsonNode cfgOff = c.ok(c.get("/api/apps/" + appId + "/assistant"));
        assertThat(cfgOff.path("enabled").asBoolean()).isFalse();
        String previewUrl = local(c.ok(c.get("/api/apps/" + appId)).path("previewUrl").asText());
        String htmlOff = c.get(previewUrl).body();
        assertThat(htmlOff).doesNotContain("assistant.js");

        String tok = cloud.mint(appId, 600, "admin");
        Client.Res disabledRes = c.send("POST", "/cloud/" + appId + "/assistant/chat",
                Map.of("message", "你好"), Map.of("Authorization", "Bearer " + tok));
        assertThat(disabledRes.status()).isEqualTo(403);
        assertThat(disabledRes.body()).contains("ASSISTANT_DISABLED");

        // 热开启：预览立即注入 window.__ZHIYE_CLOUD__.assistant 与 /cloud/assistant.js
        JsonNode cfgOn = c.ok(c.send("PUT", "/api/apps/" + appId + "/assistant", Map.of(
                "enabled", true,
                "name", "效益分析副驾驶",
                "welcomeMessage", "欢迎查询本应用经营效益数据"
        ), Map.of()));
        assertThat(cfgOn.path("enabled").asBoolean()).isTrue();
        assertThat(cfgOn.path("name").asText()).isEqualTo("效益分析副驾驶");

        String htmlOn = c.get(previewUrl).body();
        assertThat(htmlOn).contains("/cloud/assistant.js");
        JsonNode injectedCfg = previewCfg(c, appId);
        assertThat(injectedCfg.path("assistant").path("enabled").asBoolean()).isTrue();
        assertThat(injectedCfg.path("assistant").path("name").asText()).isEqualTo("效益分析副驾驶");

        // 发布站点注入 /__zhiye/assistant.js 且静态脚本可正常下载
        JsonNode pub = c.ok(c.post("/api/apps/" + appId + "/publish", Map.of()));
        String host = pub.path("siteUrl").asText().replace("http://", "").replace("/", "").replace(":8083", ":" + port);
        Client.Res siteHtml = c.send("GET", "/", null, Map.of("Host", host));
        assertThat(siteHtml.status()).isEqualTo(200);
        assertThat(siteHtml.body()).contains("/__zhiye/assistant.js");
        assertThat(siteHtml.body()).contains("效益分析副驾驶");

        Client.Res siteScript = c.send("GET", "/__zhiye/assistant.js", null, Map.of("Host", host));
        assertThat(siteScript.status()).isEqualTo(200);
        assertThat(siteScript.body()).contains("pallas-app-assistant");

        // 社区模板只读快照 /t/{id}/ 绝不注入 assistant.js
        JsonNode tpl = c.ok(c.post("/api/templates", Map.of("appId", appId, "name", "效益看板模板", "description", "示例模板")));
        String tplId = tpl.path("id").asText();
        String snapHtml = c.get("/t/" + tplId + "/").body();
        assertThat(snapHtml).doesNotContain("assistant.js");
    }

    @Test
    void cloudQueryDeterministicAggregationAndGenerativeUiSseStream() {
        Client c = client();
        String appId = c.createApp("做一个经营效益台账").path("id").asText();
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");
        String v1 = c.ok(c.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();
        JsonNode save = c.ok(c.post("/api/apps/" + appId + "/code", Map.of("baseVersionId", v1, "files", List.of(
                Map.of("path", "cloud/schema.sql", "content", "create table benefits (dept text, benefit numeric);"),
                Map.of("path", "cloud/policies.json", "content", "{\"tables\":{\"benefits\":{\"preset\":\"shared\"}}}")
        ))));
        assertThat(c.waitTask(save.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        c.ok(c.post("/api/apps/" + appId + "/cloud/enable", Map.of()));

        // 启用 AI 助手并写入云表业务数据（带小数以验证 BigDecimal 精确汇总：120.10 + 80.20 + 150.00 = 350.30）
        c.ok(c.send("PUT", "/api/apps/" + appId + "/assistant", Map.of("enabled", true), Map.of()));
        JsonNode cfg = previewCfg(c, appId);
        String auth = "Bearer " + cfg.path("token").asText();

        c.ok(c.post("/api/apps/" + appId + "/cloud/console/benefits/rows", Map.of("dept", "T11", "benefit", 120.10)));
        c.ok(c.post("/api/apps/" + appId + "/cloud/console/benefits/rows", Map.of("dept", "T11", "benefit", 80.20)));
        c.ok(c.post("/api/apps/" + appId + "/cloud/console/benefits/rows", Map.of("dept", "T9", "benefit", 150.00)));

        // 调用应用内 AI 助手 SSE 接口，触发 FakeUpstreamController 的两轮工具循环（cloud_query -> aggregate_dataset -> Generative UI）
        Client.Res sse = c.send("POST", "/cloud/" + appId + "/assistant/chat",
                Map.of(
                        "runId", "run-test-agg-1",
                        "message", "帮我统计今年总效益并按厂区对比 [assistant_agg:benefits]",
                        "pageContext", Map.of("title", "经营效益看板", "path", "/")
                ),
                Map.of("Authorization", auth, "Accept", "text/event-stream"));

        assertThat(sse.status()).isEqualTo(200);
        assertThat(sse.body())
                .contains("event:status")
                .contains("event:step_done")
                .contains("event:provenance")
                .contains("event:delta")
                .contains("event:done")
                .contains("350.30")
                .contains(":::kpi")
                .contains(":::chart");

        // 停止接口安全幂等返回 200
        Client.Res stop = c.send("POST", "/cloud/" + appId + "/assistant/stop",
                Map.of("runId", "run-test-agg-1"),
                Map.of("Authorization", auth));
        assertThat(stop.status()).isEqualTo(200);
    }

    @Test
    void createAppWithAssistantEnabledAutomaticallyActivatesAssistant() {
        Client c = client();
        JsonNode app = c.ok(c.post("/api/apps", Map.of(
                "type", "开发网站",
                "prompt", "做一个简单的项目进度看板",
                "assistantEnabled", true,
                "assistantPresetId", "builtin-default"
        )));
        String appId = app.path("id").asText();
        JsonNode ast = c.ok(c.get("/api/apps/" + appId + "/assistant"));
        assertThat(ast.path("enabled").asBoolean()).isTrue();
        assertThat(ast.path("name").asText()).isEqualTo("Pallas 应用助手");

        // 批量状态接口返回当前空间所有已配置应用状态（供「生态 → AI 助手」已有应用热开关列表使用）
        JsonNode batch = c.ok(c.get("/api/assistant/apps"));
        assertThat(batch.path(appId).path("enabled").asBoolean()).isTrue();
        assertThat(batch.path(appId).path("name").asText()).isEqualTo("Pallas 应用助手");
    }

    private static void waitActiveTask(Client c, JsonNode app) {
        String tid = app.path("activeTask").path("id").asText("");
        if (!tid.isBlank()) c.waitTask(tid);
    }

    @Test
    void scriptAndSkillAppsCannotEnableAssistantAndAutoDisableOnShapeSwitch() {
        Client c = client();

        // 1. 无页面 Python 脚本（通过 prompt 识别为 script）：创建时带 assistantEnabled=true 必须自动跳过，不能开启
        JsonNode scriptApp = c.ok(c.post("/api/apps", Map.of(
                "type", "日常开发",
                "prompt", "写一个 Python 命令行脚本批量清洗 CSV 里的重复行，不需要网页界面",
                "assistantEnabled", true
        )));
        waitActiveTask(c, scriptApp);
        String scriptId = scriptApp.path("id").asText();
        assertThat(scriptApp.path("projectKind").asText()).isEqualTo("script");
        assertThat(c.ok(c.get("/api/apps/" + scriptId + "/assistant")).path("enabled").asBoolean()).isFalse();

        // 手动强行 PUT 开启必须返回 400 校验拦截
        Client.Res scriptPut = c.send("PUT", "/api/apps/" + scriptId + "/assistant", Map.of("enabled", true), Map.of());
        assertThat(scriptPut.status()).isEqualTo(400);
        assertThat(scriptPut.body()).contains("暂不支持悬浮 AI 助手");

        // 2. 通过 preferredShape=script 创建同样必须拦截不启用
        JsonNode prefScriptApp = c.ok(c.post("/api/apps", Map.of(
                "type", "日常开发",
                "prompt", "帮我批量处理报表文件",
                "preferredShape", "script",
                "assistantEnabled", true
        )));
        waitActiveTask(c, prefScriptApp);
        String prefScriptId = prefScriptApp.path("id").asText();
        assertThat(prefScriptApp.path("projectKind").asText()).isEqualTo("script");
        assertThat(c.ok(c.get("/api/apps/" + prefScriptId + "/assistant")).path("enabled").asBoolean()).isFalse();

        // 3. 开发skill（无网页界面）：创建时带 assistantEnabled=true 跳过，手动 PUT 返回 400
        JsonNode skillApp = c.ok(c.post("/api/apps", Map.of(
                "type", "开发skill",
                "prompt", "编写一个 8D 质量报告审查 skill",
                "assistantEnabled", true
        )));
        waitActiveTask(c, skillApp);
        String skillId = skillApp.path("id").asText();
        assertThat(skillApp.path("projectKind").asText()).isEqualTo("skill");
        assertThat(c.ok(c.get("/api/apps/" + skillId + "/assistant")).path("enabled").asBoolean()).isFalse();
        assertThat(c.send("PUT", "/api/apps/" + skillId + "/assistant", Map.of("enabled", true), Map.of()).status())
                .isEqualTo(400);

        // 4. 先建普通网页应用（开启 AI 助手），在计划阶段切换形态为 script → 自动关闭 AI 助手并从批量状态排除
        JsonNode webApp = c.ok(c.post("/api/apps", Map.of(
                "type", "日常开发",
                "prompt", "帮我做一个数据整理工具",
                "assistantEnabled", true
        )));
        waitActiveTask(c, webApp);
        String webId = webApp.path("id").asText();
        assertThat(c.ok(c.get("/api/apps/" + webId + "/assistant")).path("enabled").asBoolean()).isTrue();
        assertThat(c.ok(c.get("/api/assistant/apps")).has(webId)).isTrue();

        // 查该应用归属 workspace，并模拟计划阶段模型决定切为无页面脚本
        String ws = jdbc.sql("select workspace_id from app where id = ?").param(webId).query(String.class).single();
        jdbc.sql("update app set phase = 'plan' where id = ?").param(webId).update();
        appService.applyPlanChatOutcome(ws, webId,
                new AskService.PlanChatResult("已改为无页面 Python 脚本", "# 脚本计划", "", false, "script"));

        assertThat(c.ok(c.get("/api/apps/" + webId)).path("projectKind").asText()).isEqualTo("script");
        assertThat(c.ok(c.get("/api/apps/" + webId + "/assistant")).path("enabled").asBoolean()).isFalse();

        JsonNode batch = c.ok(c.get("/api/assistant/apps"));
        assertThat(batch.has(scriptId)).isFalse();
        assertThat(batch.has(prefScriptId)).isFalse();
        assertThat(batch.has(skillId)).isFalse();
        assertThat(batch.has(webId)).isFalse();
    }

    @Test
    void assistantResilienceDetectsUnclosedBlocksAndCapsWidePreviewRows() throws Exception {
        // 1. 未闭合 :::report 检测（用于长报告被 max_tokens 截断时自动无缝续写）
        assertThat(com.tcl.csot.zhiye.service.assistant.AppAssistantService.hasUnclosedVisualBlock(
                "先看结论。\n:::report\n{\"title\":\"库存报告\",\"markdown\":\"## 一、概览")).isTrue();
        assertThat(com.tcl.csot.zhiye.service.assistant.AppAssistantService.hasUnclosedVisualBlock(
                "先看结论。\n:::report\n{\"title\":\"库存报告\",\"markdown\":\"## 一、概览\"}\n:::\n完成。")).isFalse();
        assertThat(com.tcl.csot.zhiye.service.assistant.AppAssistantService.hasUnclosedVisualBlock("普通分析回答")).isFalse();

        // 2. 宽表（30 列 × 100 行）暂存到聚合引擎时：previewRows 严格限缩，避免撑爆大模型上下文，同时保留全量行供精确聚合
        var agg = new com.tcl.csot.zhiye.service.assistant.AssistantDataAggregator();
        var rows = com.tcl.csot.zhiye.util.Json.M.createArrayNode();
        for (int i = 0; i < 100; i++) {
            var r = rows.addObject();
            r.put("factory", i % 2 == 0 ? "T1" : "T2");
            r.put("amount", 100.5);
            for (int cIdx = 0; cIdx < 28; cIdx++) {
                r.put("col_" + cIdx, "很长的宽表描述字段内容_" + "X".repeat(160));
            }
        }
        var stored = agg.store("SAP宽表", rows);
        assertThat(stored.path("rowCount").asInt()).isEqualTo(100);
        assertThat(stored.path("previewRows").size()).isLessThanOrEqualTo(6);
        assertThat(com.tcl.csot.zhiye.util.Json.write(stored.path("previewRows")).length()).isLessThanOrEqualTo(6000);

        var aggSpec = com.tcl.csot.zhiye.util.Json.obj();
        aggSpec.putArray("groupBy").add("factory");
        aggSpec.putArray("metrics").addObject().put("op", "sum").put("field", "amount").put("alias", "total");
        var res = agg.aggregate(stored.path("datasetId").asText(), aggSpec);
        assertThat(res.path("matchedRows").asInt()).isEqualTo(100);
        assertThat(res.path("rows").get(0).path("total").asDouble()).isEqualTo(5025.0);
    }
}
