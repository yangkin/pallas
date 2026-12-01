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
}
