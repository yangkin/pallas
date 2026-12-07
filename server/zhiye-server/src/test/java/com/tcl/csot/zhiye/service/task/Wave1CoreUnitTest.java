package com.tcl.csot.zhiye.service.task;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.repository.MessageRepository;
import com.tcl.csot.zhiye.sandbox.PathMapper;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class Wave1CoreUnitTest {

    @Test
    void pathMapperRewritesEmbeddedAgentSkillPathsInsidePromptText() {
        PathMapper mapper = new PathMapper("/host/runtime/workspaces/t1", "/host/runtime/agents/t1", "/workspace", "/agent");
        ObjectNode cmd = Json.obj()
                .put("agentDir", "/host/runtime/agents/t1")
                .put("text", "请先读取 `/host/runtime/agents/t1/skills/app-ai/SKILL.md` 并执行 `/host/runtime/agents/t1/skills/app-ai/scripts/check.sh`");
        mapper.rewrite(cmd, true);
        assertThat(cmd.path("agentDir").asText()).isEqualTo("/agent");
        assertThat(cmd.path("text").asText())
                .contains("/agent/skills/app-ai/SKILL.md")
                .contains("/agent/skills/app-ai/scripts/check.sh")
                .doesNotContain("/host/runtime/agents/t1/");
    }

    @Test
    void repoMapKeepsIndependentFileBudgetTailTruncatesNotesAndIndexesJavaGo(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("docs"));
        Files.createDirectories(dir.resolve("backend/src/main/java/demo"));
        Files.createDirectories(dir.resolve("frontend/src"));
        Files.createDirectories(dir.resolve("public/assets"));

        String hugeNotes = "# 早期项目笔记\n" + "历史记录行\n".repeat(400) + "\n## 最新关键修改\n修复了索赔 AI 接口 400 问题。\n";
        Files.writeString(dir.resolve("docs/PROJECT_NOTES.md"), hugeNotes, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("backend/src/main/java/demo/ClaimController.java"),
                "package demo;\npublic class ClaimController { public void submitClaim() {} }\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("frontend/src/App.vue"),
                "<script setup>\nfunction loadClaims() {}\n</script>\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("public/assets/huge-parsed.md"), "素材解析文件不应占用源码地图", StandardCharsets.UTF_8);

        String map = RepoMap.build(dir, "service", List.of(new RepoMap.VersionNote(3, "modify", "修复 AI 提取")));
        assertThat(map).contains("修复了索赔 AI 接口 400 问题");
        assertThat(map).contains("backend/src/main/java/demo/ClaimController.java");
        assertThat(map).contains("ClaimController");
        assertThat(map).contains("frontend/src/App.vue");
        assertThat(map).doesNotContain("public/assets/huge-parsed.md");
    }

    @Test
    void recentWorkbenchQaKeepsNewestAgreedDecisionsAndSkipsDuplicateTrigger() {
        Instant now = Instant.now();
        // rowsNewestFirst: newest first as returned by SQL ORDER BY created_at DESC
        List<MessageRepository.MessageRow> rowsNewestFirst = List.of(
                new MessageRepository.MessageRow("m4", "a1", "user", "按刚才商定的方案修改", null, null, "ok", now, null, null, false),
                new MessageRepository.MessageRow("m3", "a1", "assistant", "最新敲定结论：只改导出按钮样式和接口入参，不动其他页面。", null, null, "ok", now.minusSeconds(10), null, null, false),
                new MessageRepository.MessageRow("m2", "a1", "user", "很早以前的长消息：" + "旧需求".repeat(900), null, null, "ok", now.minusSeconds(100), null, null, false),
                new MessageRepository.MessageRow("m1", "a1", "assistant", "很早以前的旧回复：" + "旧背景".repeat(900), null, null, "ok", now.minusSeconds(200), null, null, false)
        );
        String out = TaskExecutor.formatRecentWorkbenchQa(rowsNewestFirst, "按刚才商定的方案修改", "修改导出按钮");
        assertThat(out).contains("最新敲定结论：只改导出按钮样式和接口入参");
        assertThat(out).doesNotContain("- 用户：按刚才商定的方案修改");
    }
}
