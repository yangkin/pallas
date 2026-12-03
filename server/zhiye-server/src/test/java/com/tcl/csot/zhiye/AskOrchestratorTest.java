package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.service.app.AppService;
import com.tcl.csot.zhiye.service.chat.AskService;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 工作台单入口纯模型自主调度回归测试：
 * 验证服务端 startAutonomousModify 直接起修改任务时不伪造用户气泡、保留生态上下文并用 summary 作版本标题，
 * 以及 AskService 暴露单入口主控规则（明确覆盖「澄清误解不盲目改代码」与 start_modify 工具）。
 */
class AskOrchestratorTest extends IntegrationTest {
    static { System.setProperty("KIMI_API_KEY", System.getenv().getOrDefault("KIMI_API_KEY", "test-key")); }

    @Autowired AppService appService;
    @Autowired AskService askService;
    @Autowired AppRepository appRepo;

    @Test
    void autonomousModifyPreservesRealUserHistoryWithoutFakeBubbleAndKeepsEcosystemContext() {
        Client c = client();
        JsonNode app = c.createApp("做一个财务报表查询工作台");
        String id = app.path("id").asText();
        String ws = appRepo.findById(id).orElseThrow().workspaceId();
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + id + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");

        int userCountBefore = 0;
        for (JsonNode m : c.ok(c.get("/api/apps/" + id + "/messages"))) {
            if ("user".equals(m.path("role").asText())) userCountBefore++;
        }

        String rawUser = "按方案 B 改造页面\n\n【已选生态能力】\n- 数据源：星湖查询接口 (key=starlake_query)";
        Map<String, Object> taskView = appService.startAutonomousModify(
                ws, id,
                "重构 src/App.tsx 为左侧导航企业系统布局",
                "按方案 B 改造成左侧导航业务系统",
                rawUser,
                List.of(), List.of(), "auto", null
        );
        String taskId = String.valueOf(taskView.get("id"));
        assertThat(c.waitTask(taskId).path("status").asText()).isEqualTo("SUCCEEDED");

        int userCountAfter = 0;
        for (JsonNode m : c.ok(c.get("/api/apps/" + id + "/messages"))) {
            if ("user".equals(m.path("role").asText())) {
                userCountAfter++;
                assertThat(m.path("content").asText()).doesNotContain("重构 src/App.tsx");
            }
        }
        assertThat(userCountAfter).isEqualTo(userCountBefore);

        JsonNode curVer = c.ok(c.get("/api/apps/" + id)).path("currentVersion");
        assertThat(curVer.path("title").asText()).isEqualTo("按方案 B 改造成左侧导航业务系统");
    }

    @Test
    void askServiceContextContainsSingleEntryOrchestratorRules() throws Exception {
        Client c = client();
        JsonNode app = c.createApp("做一个数据查询工具");
        String id = app.path("id").asText();
        String ws = appRepo.findById(id).orElseThrow().workspaceId();
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + id + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");

        var m = AskService.class.getDeclaredMethod("appContext", String.class, String.class);
        m.setAccessible(true);
        String ctx = (String) m.invoke(askService, ws, id);
        assertThat(ctx)
                .contains("工作台主控调度规则")
                .contains("start_modify")
                .contains("suggest_new_app")
                .contains("我说的是只读 SQL 查询那个")
                .contains("严禁幻觉");
    }

    @Test
    void toolStatusLabelsAreClearAndLocalized() {
        assertThat(AskService.toolStatusLabel("list_files", "{}")).isEqualTo("正在浏览项目文件结构…");
        assertThat(AskService.toolStatusLabel("read_file", "{\"path\":\"src/App.tsx\"}")).isEqualTo("正在阅读 src/App.tsx…");
        assertThat(AskService.toolStatusLabel("search", "{\"pattern\":\"exportCsv\"}")).isEqualTo("正在检索代码「exportCsv」…");
        assertThat(AskService.toolStatusLabel("source_query", "{\"sourceKey\":\"starlake\"}")).isEqualTo("正在查询数据源「starlake」…");
        assertThat(AskService.toolStatusLabel("rename_app", "{\"name\":\"新名字\"}")).isEqualTo("正在更新应用名称…");
        assertThat(AskService.toolStatusLabel("discard_stopped_task", "{}")).isEqualTo("正在清理未完成的任务进度…");
    }

    @Test
    void multiRoundToolCallResetsPreToolBabbleAndStreamsLiveStatus() {
        Client c = client();
        JsonNode app = c.createApp("做一个数据看板");
        String id = app.path("id").asText();
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + id + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");

        Client.Res sse = c.send("POST", "/api/chat/ask",
                Map.of("appId", id, "content", "帮我看下项目结构 [babble_tool]"),
                Map.of("Accept", "text/event-stream"));
        assertThat(sse.status()).isEqualTo(200);
        // 调工具前的短过渡废话（「我先核对下当前文件结构…」）在缓冲区被静默拦截，绝不先流给界面再闪烁撤回
        assertThat(sse.body())
                .doesNotContain("我先核对下当前文件结构")
                .doesNotContain("event:reset_delta")
                .contains("event:status")
                .contains("正在浏览项目文件结构")
                .contains("正在整理回复")
                .contains("已核对完毕，核心文件结构清晰。");

        // 落库后的助手回复只能保留最终答复，绝不能拼接中间轮次的过渡废话
        JsonNode msgs = c.ok(c.get("/api/apps/" + id + "/messages"));
        JsonNode lastAssistant = null;
        for (JsonNode m : msgs) if ("assistant".equals(m.path("role").asText())) lastAssistant = m;
        assertThat(lastAssistant).isNotNull();
        assertThat(lastAssistant.path("content").asText())
                .contains("已核对完毕，核心文件结构清晰。")
                .doesNotContain("我先核对下当前文件结构");
    }

    @Test
    void stopAskAbortsActiveServerRunAndPreventsGhostReply() throws Exception {
        Client c = client();
        JsonNode app = c.createApp("做一个待办面板");
        String id = app.path("id").asText();
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + id + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");

        int assistantBefore = 0;
        for (JsonNode m : c.ok(c.get("/api/apps/" + id + "/messages"))) {
            if ("assistant".equals(m.path("role").asText())) assistantBefore++;
        }

        // 空闲时调用 stop 返回 stopped=false
        assertThat(c.ok(c.post("/api/chat/ask/stop", Map.of("appId", id))).path("stopped").asBoolean()).isFalse();

        // 发起慢流问答并在中途点击停止，验证服务端立即中止且不落盘幽灵回复
        var fut = java.util.concurrent.CompletableFuture.supplyAsync(() ->
                c.send("POST", "/api/chat/ask",
                        Map.of("appId", id, "content", "帮我分析下页面结构 [slowstream]"),
                        Map.of("Accept", "text/event-stream")));
        Thread.sleep(450);
        assertThat(c.ok(c.post("/api/chat/ask/stop", Map.of("appId", id))).path("stopped").asBoolean()).isTrue();
        assertThat(fut.get().body()).doesNotContain("第二段");

        Thread.sleep(1800);
        int assistantAfter = 0;
        for (JsonNode m : c.ok(c.get("/api/apps/" + id + "/messages"))) {
            if ("assistant".equals(m.path("role").asText())) assistantAfter++;
        }
        assertThat(assistantAfter).isEqualTo(assistantBefore);
    }
}
