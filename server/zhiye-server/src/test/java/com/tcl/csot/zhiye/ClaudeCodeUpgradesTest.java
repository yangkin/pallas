package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.tcl.csot.zhiye.service.chat.AskService;
import com.tcl.csot.zhiye.service.skillhub.SkillMeta;
import com.tcl.csot.zhiye.service.skillhub.SkillRefs;
import com.tcl.csot.zhiye.support.IntegrationTest;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Claude Code 启发能力回归测试：
 * 1. ask_user_question 结构化提问卡校验、持久化格式与历史摘要清洗；
 * 2. tool_search 延迟加载（首轮显著精简工具定义 + 关键词零延迟预解锁 + tool_search 按需解锁）；
 * 3. SkillMeta allowed-tools 解析与 4 个新增内置技能（skill-creator / docx-report-export / pptx-slide-deck / frontend-design-system）。
 */
class ClaudeCodeUpgradesTest extends IntegrationTest {
    static { System.setProperty("KIMI_API_KEY", System.getenv().getOrDefault("KIMI_API_KEY", "test-key")); }

    @Autowired AskService askService;
    @Autowired SkillRefs skillRefs;

    @Test
    void askUserQuestionFormatsAndSummarizesCleanly() throws Exception {
        JsonNode args = Json.M.readTree("""
                {
                  "intro": "动手前先确认 2 个关键选择：",
                  "questions": [
                    {
                      "id": "q1",
                      "question": "希望以什么形态交付？",
                      "options": [
                        {"label": "交互式看板", "description": "适合高频筛选分析", "recommended": true},
                        {"label": "Word 报告导出", "description": "适合正式文档归档", "recommended": true}
                      ]
                    },
                    {
                      "id": "q2",
                      "question": "重点模块有哪些？",
                      "multiSelect": true,
                      "options": ["KPI 概览", "异常明细", "异常明细", "导出下载"]
                    }
                  ]
                }
                """);
        String formatted = AskService.formatAskUserQuestionBlock(args);
        assertThat(formatted)
                .isNotNull()
                .startsWith("动手前先确认 2 个关键选择：")
                .contains("[[questions]]")
                .contains("[[/questions]]")
                .contains("\"multiSelect\":true");

        // 每题最多保留 1 个 recommended，且去重重复选项
        String jsonBody = formatted.substring(formatted.indexOf("[[questions]]") + "[[questions]]".length(),
                formatted.indexOf("[[/questions]]")).trim();
        JsonNode parsed = Json.M.readTree(jsonBody).path("questions");
        assertThat(parsed).hasSize(2);
        assertThat(parsed.get(0).path("options").get(0).path("recommended").asBoolean()).isTrue();
        assertThat(parsed.get(0).path("options").get(1).path("recommended").asBoolean()).isFalse();
        assertThat(parsed.get(1).path("options")).hasSize(3);

        // 历史归一化会把原始 JSON 协议块压成精炼摘要（不拼选项清单、明确指向 ask_user_question 工具，防止后续轮次纯文本模仿）
        String summary = AskService.summarizeQuestionsBlock(formatted);
        assertThat(summary)
                .doesNotContain("[[questions]]")
                .doesNotContain("【已发起快速确认】")
                .doesNotContain("交互式看板 / Word 报告导出")
                .contains("已调用 ask_user_question 发出确认卡")
                .contains("希望以什么形态交付？");

        List<JsonNode> history = List.of(
                Json.obj().put("role", "user").put("content", "帮我做一个汇报工具"),
                Json.obj().put("role", "assistant").put("content", formatted)
        );
        List<JsonNode> normalized = AskService.normalizeHistory(history);
        assertThat(normalized).hasSize(2);
        assertThat(normalized.get(1).path("content").asText())
                .doesNotContain("[[questions]]")
                .contains("已调用 ask_user_question 发出确认卡");

        // 非法参数（选项不足 2 个）返回 null
        JsonNode invalid = Json.M.readTree("{\"questions\":[{\"question\":\"只有一个选项\",\"options\":[\"A\"]}]}");
        assertThat(AskService.formatAskUserQuestionBlock(invalid)).isNull();
    }

    @Test
    void toolSearchDefersColdSchemasAndAutoPromotesByIntent() {
        // 普通问题不带生态/管理关键词：延迟工具不会塞进首轮 tools[]，改为暴露紧凑 tool_search
        Set<String> coldUnlocked = AskService.autoUnlockedTools("帮我分析当前页面的图表布局", "", List.of(), false);
        assertThat(coldUnlocked).isEmpty();

        ArrayNode deferredDefs = askService.toolDefs(
                true, true, true, true, true, true, true, true, true, null, coldUnlocked);
        ArrayNode fullDefs = askService.toolDefs(
                true, true, true, true, true, true, true, true, true, null, null);

        List<String> coldNames = toolNames(deferredDefs);
        List<String> fullNames = toolNames(fullDefs);
        assertThat(coldNames)
                .contains("read_uploaded_asset", "ask_user_question", "read_skill", "list_files", "read_file", "search", "start_modify", "tool_search")
                .doesNotContain("mcp_call", "source_query", "bitable_list", "rename_app", "restore_version");
        assertThat(coldNames.size()).isLessThan(fullNames.size() / 2);

        // 显式提到改名与飞书时：首轮自动预解锁（0 额外轮次）
        Set<String> hotUnlocked = AskService.autoUnlockedTools("帮我把这个应用改名，顺便查一下飞书多维表格最新记录", "", List.of(), false);
        assertThat(hotUnlocked).contains("rename_app", "bitable_list", "connector_list");
        ArrayNode hotDefs = askService.toolDefs(
                true, true, true, true, true, true, true, false, false, null, hotUnlocked);
        assertThat(toolNames(hotDefs)).contains("rename_app", "bitable_list").doesNotContain("source_query", "mcp_call");

        // 调用 tool_search 按需解锁数据源工具，下一轮立即可见完整 Schema
        Set<String> sessionUnlocked = new LinkedHashSet<>(coldUnlocked);
        Set<String> eligible = askService.eligibleDeferredTools(true, true, true, true, true, true, false, null);
        String searchResult = AskService.execToolSearch("{\"query\":\"数据源\"}", sessionUnlocked, eligible);
        assertThat(searchResult).contains("source_list").contains("source_query");
        assertThat(sessionUnlocked).contains("source_list", "source_query");

        ArrayNode round2Defs = askService.toolDefs(
                true, true, true, true, true, true, true, false, false, null, sessionUnlocked);
        assertThat(toolNames(round2Defs)).contains("source_list", "source_query");
    }

    @Test
    void skillMetaParsesAllowedToolsAndExposesFourNewBuiltinSkills() {
        String mdSpace = """
                ---
                name: demo-skill
                description: 示例技能
                allowed-tools: read write multi_edit bash
                ---
                # Demo
                """;
        assertThat(SkillMeta.parse(mdSpace).allowedTools())
                .containsExactly("read", "write", "multi_edit", "bash");

        String mdBracket = """
                ---
                name: demo-skill-2
                description: 示例技能2
                allowed-tools: [read, grep_files, find_files]
                ---
                # Demo 2
                """;
        assertThat(SkillMeta.parse(mdBracket).allowedTools())
                .containsExactly("read", "grep_files", "find_files");

        var catalog = skillRefs.builtinCatalog();
        var names = catalog.stream().map(SkillMeta::rawName).toList();
        assertThat(names).contains(
                "frontend-design-system",
                "docx-report-export",
                "pptx-slide-deck",
                "skill-creator"
        );
        var creator = catalog.stream().filter(m -> "skill-creator".equals(m.rawName())).findFirst().orElseThrow();
        assertThat(creator.allowedTools()).contains("read", "write", "multi_edit");

        var metaSkills = client().ok(client().get("/api/meta")).path("builtinSkills").findValuesAsText("name");
        assertThat(metaSkills).contains(
                "frontend-design-system",
                "docx-report-export",
                "pptx-slide-deck",
                "skill-creator"
        );
    }

    private static List<String> toolNames(ArrayNode defs) {
        List<String> names = new ArrayList<>();
        for (JsonNode n : defs) {
            names.add(n.path("function").path("name").asText(""));
        }
        return names;
    }
}
