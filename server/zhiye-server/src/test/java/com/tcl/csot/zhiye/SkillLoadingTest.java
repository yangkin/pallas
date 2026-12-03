package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.repository.ConversationRepository;
import com.tcl.csot.zhiye.repository.MessageRepository;
import com.tcl.csot.zhiye.service.app.AppService;
import com.tcl.csot.zhiye.service.conversation.ConversationService;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.service.skillhub.SkillRefs;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证技能包完整挂载（含 assets/ + >60KB）、read_skill 读取用户技能文件、以及计划/会话/工作台跨轮技能延续。 */
class SkillLoadingTest extends IntegrationTest {
    @Autowired SkillRefs skillRefs;
    @Autowired AppService appService;
    @Autowired ConversationService conversationService;
    @Autowired ConversationRepository convRepo;
    @Autowired MessageRepository messageRepo;
    @Autowired GitService git;
    @Autowired JdbcClient jdbc;

    /** 创建一个带 SKILL.md + references/ + scripts/ + assets/（含 >70KB 资产文件）的真实技能应用 */
    private String createRichSkillApp(Client c) throws Exception {
        JsonNode created = c.ok(c.post("/api/apps", Map.of(
                "type", "开发skill",
                "prompt", "创建一个 x-chart 前端图表开发参考技能包",
                "name", "前端图表开发参考")));
        String skillId = created.path("id").asText();
        String tid = created.path("activeTask").path("id").asText();
        assertThat(c.waitTask(tid).path("status").asText()).isEqualTo("SUCCEEDED");

        // 往该技能应用仓库写入真实的 SKILL.md、scripts/scaffold.mjs、references/builders-api.md、assets/core/*、assets/gallery/*
        Path work = Files.createTempDirectory("skill-rich-");
        try {
            git.checkout(skillId, git.head(skillId).orElseThrow().commit(), work, "skill");
            Files.writeString(work.resolve("SKILL.md"), """
                    ---
                    name: x-chart
                    description: Vue 3 + ECharts 前端图表开发参考与脚手架
                    ---
                    # x-chart 图表规范
                    先运行 `node scripts/scaffold.mjs` 拷贝 `assets/core/XChartCard.vue`。
                    """, StandardCharsets.UTF_8);
            Files.createDirectories(work.resolve("references"));
            Files.writeString(work.resolve("references/builders-api.md"), "# Builders API\n提供 35 个 builder。", StandardCharsets.UTF_8);
            Files.createDirectories(work.resolve("scripts"));
            Files.writeString(work.resolve("scripts/scaffold.mjs"),
                    "export function runScaffold() { return 'SCAFFOLD_OK_FROM_SCRIPT'; }\n", StandardCharsets.UTF_8);
            Files.createDirectories(work.resolve("assets/core"));
            Files.writeString(work.resolve("assets/core/XChartCard.vue"),
                    "<template><div class=\"x-chart-card\">XCHART_CORE_VUE</div></template>\n", StandardCharsets.UTF_8);
            Files.createDirectories(work.resolve("assets/adapters"));
            Files.writeString(work.resolve("assets/adapters/echarts.ts"),
                    "export const ADAPTER_TAG = 'ECHARTS_ADAPTER_TS';\n", StandardCharsets.UTF_8);
            Files.createDirectories(work.resolve("assets/gallery"));
            // 写入 >70KB 的示例资产，验证突破旧版 60KB 上限
            String pad = "// gallery sample line\n".repeat(400);
            for (int i = 1; i <= 10; i++) {
                Files.writeString(work.resolve(String.format("assets/gallery/sample-%02d.vue", i)),
                        "<template><!-- GALLERY_" + i + " --></template>\n" + pad, StandardCharsets.UTF_8);
            }
            var committed = git.commitWorkspace(skillId, work, "add rich x-chart skill files", null);
            String curVid = jdbc.sql("select current_version_id from app where id = ?").param(skillId).query(String.class).single();
            jdbc.sql("update version set git_commit = ?, git_tree = ? where id = ?").params(committed.commit(), committed.tree(), curVid).update();
        } finally {
            org.springframework.util.FileSystemUtils.deleteRecursively(work);
        }
        return skillId;
    }

    @Test
    void skillPlaceCopiesAssetsAndScriptsBeyond60KBAndReadSkillReadsUserFiles() throws Exception {
        Client c = client();
        String skillId = createRichSkillApp(c);
        String ws = jdbc.sql("select workspace_id from app where id = ?").param(skillId).query(String.class).single();

        // 1. place() 必须完整拷贝 SKILL.md + scripts/ + references/ + assets/（含 >60KB 文件）
        Path agentDir = Files.createTempDirectory("agent-skill-test-");
        try {
            List<SkillRefs.Placed> placed = skillRefs.place(agentDir, List.of(skillId));
            assertThat(placed).hasSize(1);
            Path dir = placed.get(0).dir();
            assertThat(Files.readString(dir.resolve("SKILL.md"))).contains("x-chart");
            assertThat(Files.readString(dir.resolve("scripts/scaffold.mjs"))).contains("SCAFFOLD_OK_FROM_SCRIPT");
            assertThat(Files.readString(dir.resolve("references/builders-api.md"))).contains("Builders API");
            assertThat(Files.readString(dir.resolve("assets/core/XChartCard.vue"))).contains("XCHART_CORE_VUE");
            assertThat(Files.readString(dir.resolve("assets/adapters/echarts.ts"))).contains("ECHARTS_ADAPTER_TS");
            assertThat(Files.readString(dir.resolve("assets/gallery/sample-10.vue"))).contains("GALLERY_10");

            String ins = SkillRefs.instruction(placed);
            assertThat(ins).contains("assets/").contains("scripts/");
        } finally {
            org.springframework.util.FileSystemUtils.deleteRecursively(agentDir);
        }

        // 2. chatContext() 包含文件清单（scripts/ + assets/core/ + assets/gallery/）与 read_skill 提示
        String ctx = skillRefs.chatContext(ws, List.of(skillId));
        assertThat(ctx).contains("scripts/scaffold.mjs")
                .contains("assets/core/")
                .contains("assets/gallery/")
                .contains("read_skill");

        // 3. readSkillFile() 可按名称或别名按需读取 scripts/scaffold.mjs、assets/core/XChartCard.vue 与目录清单
        assertThat(skillRefs.readSkillFile(ws, List.of(skillId), "x-chart", "scripts/scaffold.mjs"))
                .contains("SCAFFOLD_OK_FROM_SCRIPT");
        assertThat(skillRefs.readSkillFile(ws, List.of(skillId), "前端图表开发参考", "assets/core/XChartCard.vue"))
                .contains("XCHART_CORE_VUE");
        assertThat(skillRefs.readSkillFile(ws, List.of(skillId), "x-chart", "assets/core"))
                .contains("assets/core/XChartCard.vue");
    }

    @Test
    void planChatAndConversationAndRecentDiscussionCarrySelectedSkills() throws Exception {
        Client c = client();
        String skillId = createRichSkillApp(c);

        // 1. 计划阶段对话附带技能：落库到 message.skill_app_ids 且自动并入 app.skill_app_ids
        JsonNode app = c.createApp("做一个待办看板应用");
        String appId = app.path("id").asText();
        String ws = jdbc.sql("select workspace_id from app where id = ?").param(appId).query(String.class).single();

        appService.recordPlanUserMessage(ws, appId, "按这个技能更新计划", List.of(), List.of(skillId));
        JsonNode msgs = c.ok(c.get("/api/apps/" + appId + "/messages"));
        assertThat(msgs.toString()).contains(skillId);
        String appSkillsJson = jdbc.sql("select skill_app_ids::text from app where id = ?").param(appId).query(String.class).single();
        assertThat(appSkillsJson).contains(skillId);

        // 2. 工作台两轮对话延续：上一轮纯讨论选了技能，本轮确认「按这个改」时自动继承；一旦中间跑过任务则不再继承
        messageRepo.insert(appId, "assistant", "我建议按 x-chart 方案改造", null, null, "ok");
        messageRepo.insert(appId, "user", "好，按这个改", null, null, "ok");
        assertThat(appService.recentDiscussionSkills(appId)).containsExactly(skillId);

        messageRepo.insert(appId, "user", "已跑过一次修改任务", null, "task_dummy_1", "ok");
        messageRepo.insert(appId, "user", "下一轮全新无关对话", null, null, "ok");
        assertThat(appService.recentDiscussionSkills(appId)).isEmpty();

        // 3. /chat/:id 会话消息落库 skill_app_ids，详情回显，并在后续轮次 build() 时自动带给新应用
        JsonNode conv = c.ok(c.post("/api/conversations", Map.of()));
        String convId = conv.path("id").asText();
        convRepo.insert(convId, "user", "先结合这个图表技能帮我设计一个看板", null, List.of(), List.of(skillId));
        convRepo.insert(convId, "assistant", "好的，方案已整理好。", null);
        convRepo.insert(convId, "user", "现在开始做吧", null, List.of(), List.of());

        JsonNode convDetail = c.ok(c.get("/api/conversations/" + convId));
        assertThat(convDetail.path("messages").get(0).path("skillAppIds").toString()).contains(skillId);

        Map<String, Object> built = conversationService.build(ws, convId,
                new ConversationService.BuildRequest(null, null, null, null, List.of(), null, null), null);
        String builtAppId = String.valueOf(built.get("id"));
        String builtAppSkills = jdbc.sql("select skill_app_ids::text from app where id = ?").param(builtAppId).query(String.class).single();
        assertThat(builtAppSkills).contains(skillId);
    }
}
