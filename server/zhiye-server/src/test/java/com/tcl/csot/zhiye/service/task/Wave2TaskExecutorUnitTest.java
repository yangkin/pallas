package com.tcl.csot.zhiye.service.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.client.OpenclawClient;
import com.tcl.csot.zhiye.config.FivestarProperties;
import com.tcl.csot.zhiye.controller.LlmController;
import com.tcl.csot.zhiye.entity.TaskRow;
import com.tcl.csot.zhiye.service.app.AssetService;
import com.tcl.csot.zhiye.service.app.Views;
import com.tcl.csot.zhiye.service.chat.AskAttachments;
import com.tcl.csot.zhiye.service.chat.AskService;
import com.tcl.csot.zhiye.service.llm.LlmRouter;
import com.tcl.csot.zhiye.service.skillhub.SkillRefs;
import com.tcl.csot.zhiye.util.CurrentPrincipal;
import com.tcl.csot.zhiye.util.Json;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/**
 * Wave 2 纯单元测试：覆盖 SkillRefs 边界匹配、TaskExecutor 静态技能过滤/freshVerifyOk 保留、
 * AskService 结构化修改指令与延迟工具解锁、AskAttachments LRU 缓存、Views.task 字段暴露与 LlmController auto 描述。
 */
class Wave2TaskExecutorUnitTest {

    @Test
    void skillRefsWordBoundariesAvoidFalsePositivesAndMatchRealKeywords() {
        // 误命中防护：build/require/uuid 不得匹配 ui，messages/themes 不得匹配 mes，配置面板不得匹配 面板
        List<String> noFalseHits = SkillRefs.autoMatchBuiltinSkills(
                "Please fix build error when require('uuid') reads messages and themes in 配置面板",
                "template", List.of(), false);
        assertThat(noFalseHits).doesNotContain("frontend-design-system", "mfg-spc-quality-closed-loop", "charts-dashboard");

        // 正向命中：真实 UI/MES/看板词仍准确命中
        List<String> uiHit = SkillRefs.autoMatchBuiltinSkills("请帮我优化 UI 布局和交互体验", "template", List.of(), false);
        assertThat(uiHit).contains("frontend-design-system");

        List<String> mesHit = SkillRefs.autoMatchBuiltinSkills("做一个 MES 产线不良分析看板", "template", List.of(), false);
        assertThat(mesHit).contains("mfg-spc-quality-closed-loop", "charts-dashboard");

        List<String> dashHit = SkillRefs.autoMatchBuiltinSkills("增加一个数据面板展示各部门月度仪表盘", "template", List.of(), false);
        assertThat(dashHit).contains("charts-dashboard");
    }

    @Test
    void staticAppsKeepAppAiAndChartsAndAllowCloudSkillsWhenEnabledOrMentioned() {
        Set<String> plainStatic = TaskExecutor.blacklistedBuiltinSkills("static", false, false, "做一个静态落地页");
        assertThat(plainStatic).doesNotContain("app-ai", "charts-dashboard");
        assertThat(plainStatic).contains("cloud-functions", "data-sources");

        Set<String> cloudStatic = TaskExecutor.blacklistedBuiltinSkills("static", true, false, "做一个静态页面");
        assertThat(cloudStatic).doesNotContain("app-ai", "charts-dashboard", "cloud-functions", "data-sources");

        Set<String> mentionedStatic = TaskExecutor.blacklistedBuiltinSkills("static", false, false, "调用后端云函数和企业数据源接口");
        assertThat(mentionedStatic).doesNotContain("app-ai", "charts-dashboard", "cloud-functions", "data-sources");
    }

    @Test
    void freshVerifyOkPreservedForReadOnlyBashAndProjectNotesButInvalidatedForCodeChanges() {
        // 只读 bash 命令
        assertThat(TaskExecutor.isReadOnlyBashCommand("ls -la src/")).isTrue();
        assertThat(TaskExecutor.isReadOnlyBashCommand("git status")).isTrue();
        assertThat(TaskExecutor.isReadOnlyBashCommand("git diff --stat HEAD~1")).isTrue();
        assertThat(TaskExecutor.isReadOnlyBashCommand("rg 'zhiye.ai' src | head -n 20")).isTrue();
        assertThat(TaskExecutor.isReadOnlyBashCommand("cat package.json | wc -l")).isTrue();

        // 写操作、重定向、多命令串联或非只读命令必须判 false
        assertThat(TaskExecutor.isReadOnlyBashCommand("echo hi > a.txt")).isFalse();
        assertThat(TaskExecutor.isReadOnlyBashCommand("ls && rm -rf dist")).isFalse();
        assertThat(TaskExecutor.isReadOnlyBashCommand("git checkout -- src/App.tsx")).isFalse();
        assertThat(TaskExecutor.isReadOnlyBashCommand("find . -name '*.tmp' -delete")).isFalse();
        assertThat(TaskExecutor.isReadOnlyBashCommand("npm run build")).isFalse();
        assertThat(TaskExecutor.isReadOnlyBashCommand("cat $(echo x)")).isFalse();

        // docs/PROJECT_NOTES.md 编辑与只读 bash 不应使 freshVerifyOk 失效
        assertThat(TaskExecutor.shouldInvalidateFreshVerify("edit", "编辑 docs/PROJECT_NOTES.md",
                Json.obj().put("path", "docs/PROJECT_NOTES.md"))).isFalse();
        assertThat(TaskExecutor.shouldInvalidateFreshVerify("write", "写入 ./docs/PROJECT_NOTES.md",
                Json.obj().put("path", "./docs/PROJECT_NOTES.md"))).isFalse();
        assertThat(TaskExecutor.shouldInvalidateFreshVerify("bash", "执行命令：git diff --stat",
                Json.obj().put("command", "git diff --stat"))).isFalse();

        // 真正改业务源码或安装依赖必须使 freshVerifyOk 失效
        assertThat(TaskExecutor.shouldInvalidateFreshVerify("edit", "编辑 src/App.tsx",
                Json.obj().put("path", "src/App.tsx"))).isTrue();
        assertThat(TaskExecutor.shouldInvalidateFreshVerify("bash", "执行命令：npm install dayjs",
                Json.obj().put("command", "npm install dayjs"))).isTrue();
        assertThat(TaskExecutor.shouldInvalidateFreshVerify("install_package", "安装依赖", Json.obj())).isTrue();
    }

    @Test
    void resumeCompactAvoidsReInjectingBloatedInstruction() {
        String compact = Prompts.resumeCompact("修复按钮点击报错", "请从报错处继续");
        assertThat(compact)
                .startsWith("上次的工作被中断了")
                .contains("修复按钮点击报错")
                .contains("请从报错处继续")
                .hasSizeLessThan(600);
    }

    @Test
    void hasExistingSessionTurnsDistinguishesMetadataHeadersFromRealTurns(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Path initOnly = dir.resolve("init-only.jsonl");
        java.nio.file.Files.writeString(initOnly, "{\"type\":\"init\"}\n{\"type\":\"init\"}\n");
        assertThat(TaskExecutor.hasExistingSessionTurns(initOnly.toString())).isFalse();

        java.nio.file.Path piMetaOnly = dir.resolve("pi-meta.jsonl");
        java.nio.file.Files.writeString(piMetaOnly, "{\"type\":\"session\",\"id\":\"s1\"}\n{\"type\":\"model_change\"}\n");
        assertThat(TaskExecutor.hasExistingSessionTurns(piMetaOnly.toString())).isFalse();

        java.nio.file.Path piWithTurn = dir.resolve("pi-turn.jsonl");
        java.nio.file.Files.writeString(piWithTurn, "{\"type\":\"session\",\"id\":\"s1\"}\n{\"type\":\"message\",\"message\":{\"role\":\"user\"}}\n");
        assertThat(TaskExecutor.hasExistingSessionTurns(piWithTurn.toString())).isTrue();

        java.nio.file.Path fakeWithTurn = dir.resolve("fake-turn.jsonl");
        java.nio.file.Files.writeString(fakeWithTurn, "{\"type\":\"init\"}\n{\"type\":\"prompt\",\"text\":\"hi\"}\n");
        assertThat(TaskExecutor.hasExistingSessionTurns(fakeWithTurn.toString())).isTrue();
    }

    @Test
    void buildModifyInstructionBackwardsCompatibleAndMergesStructuredFields() {
        // 仅传 instruction（老协议 100% 兼容）
        String legacy = AskService.buildModifyInstruction(Json.obj().put("instruction", "把主按钮改成蓝色"));
        assertThat(legacy).isEqualTo("把主按钮改成蓝色");

        // 传入结构化 facts / scope / doNotTouch
        ObjectNode structured = Json.obj()
                .put("instruction", "修复文档上传后的 AI 提取 400 报错")
                .put("facts", "src/api.ts:42 请求体传了非法字段")
                .put("scope", "仅修改 src/api.ts 的 payload 构造")
                .put("doNotTouch", "不要改动表单样式和历史记录列表");
        String merged = AskService.buildModifyInstruction(structured);
        assertThat(merged)
                .contains("修复文档上传后的 AI 提取 400 报错")
                .contains("### 已查证事实")
                .contains("src/api.ts:42 请求体传了非法字段")
                .contains("### 本次改动范围")
                .contains("仅修改 src/api.ts 的 payload 构造")
                .contains("### 明确不改动范围（保持原样）")
                .contains("不要改动表单样式和历史记录列表");
    }

    @Test
    void autoUnlockedToolsIncludesDiagnosticsOnErrorAndDiffPrompts() {
        assertThat(AskService.autoUnlockedTools("AI 提取接口报 400 错误怎么回事", null, List.of(), false)).contains("app_runtime_errors", "version_diff");
        assertThat(AskService.autoUnlockedTools("帮我看下刚才改了哪些文件 diff", null, List.of(), false)).contains("app_runtime_errors", "version_diff");
        assertThat(AskService.autoUnlockedTools("打开页面一片白屏没反应", null, List.of(), false)).contains("app_runtime_errors", "version_diff");
        assertThat(AskService.autoUnlockedTools("你好，帮我改个标题颜色", null, List.of(), false)).doesNotContain("app_runtime_errors", "version_diff");
    }

    @Test
    void askAttachmentsHistoricalContextHitsBoundedLruCache() throws Exception {
        AssetService mockAssets = mock(AssetService.class);
        byte[] content = "合同条款第一条：按季度结算。".getBytes(StandardCharsets.UTF_8);
        when(mockAssets.content("ws_1", "as_1"))
                .thenReturn(new AssetService.Content("contract.txt", "text/plain", content));

        AskAttachments attachments = new AskAttachments(mockAssets);
        String first = attachments.historicalContext("ws_1", List.of("as_1"));
        String second = attachments.historicalContext("ws_1", List.of("as_1"));

        assertThat(first).contains("contract.txt").contains("按季度结算");
        assertThat(second).isEqualTo(first);
        // 第二次应直接命中内存 LRU 缓存，不再重复从存储读取解析
        verify(mockAssets, times(1)).content("ws_1", "as_1");
    }

    @Test
    void viewsTaskExposesInstructionRawUserContentModelAndBilling() {
        ObjectNode input = Json.obj()
                .put("content", "精简修改指令：仅改按钮文案")
                .put("rawUserContent", "用户原话：按钮文字太长了改短点")
                .put("model", "11:deepseek-v4-pro")
                .put("modelBilling", "PAID");
        TaskRow row = new TaskRow(
                "tsk_1", "ws_1", "app_1", "modify", "RUNNING", "ver_1",
                input, null, null, null, null, 1, null, "正在修改", 30, null,
                null, null, 0, 100000, Instant.now(), Instant.now(), null, null);

        Views views = new Views(null, null, null, null, null);
        Map<String, Object> view = views.task(row);
        assertThat(view.get("instruction")).isEqualTo("精简修改指令：仅改按钮文案");
        assertThat(view.get("rawUserContent")).isEqualTo("用户原话：按钮文字太长了改短点");
        assertThat(view.get("model")).isEqualTo("11:deepseek-v4-pro");
        assertThat(view.get("modelBilling")).isEqualTo("PAID");
    }

    @Test
    void llmControllerUsesAccurateAutoDescriptionAndParseMultimodal() {
        FivestarProperties fs = new FivestarProperties(true, false, "31",
                "{self}/mock/openclaw", "", "{self}/mock/llm-gateway", "zhiye",
                "ZHIYE_OPENCLAW_INTERNAL_TOKEN", "ZHIYE_FIVESTAR_PUBLIC_KEY", 600, 10, 2_000_000L);
        OpenclawClient openclaw = mock(OpenclawClient.class);
        LlmRouter router = mock(LlmRouter.class);
        CurrentPrincipal principal = mock(CurrentPrincipal.class);
        when(principal.workspaceId()).thenReturn("ws_u1");
        when(router.accountOf("ws_u1")).thenReturn("alice");

        LlmController ctrl = new LlmController(fs, openclaw, router, principal);
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer tok-alice");

        // 场景 1：存在免费模型（且 multimodal 通过 inputModalities / modelId 识别）→ auto 描述诚实展示免费模型名
        ArrayNode withFree = Json.M.createArrayNode();
        ObjectNode paid = Json.obj().put("providerId", "11").put("modelId", "deepseek-v4-pro").put("modelName", "DeepSeek Pro")
                .put("providerName", "DS").put("preferred", true).put("billingType", "PAID");
        paid.putArray("inputModalities").add("text");
        ObjectNode free = Json.obj().put("providerId", "1").put("modelId", "glm-free").put("modelName", "GLM Free Vision")
                .put("providerName", "GLM").put("preferred", false).put("billingType", "FREE");
        free.putArray("inputModalities").add("text").add("image");
        withFree.add(paid).add(free);
        when(router.availableModels("alice")).thenReturn(withFree);

        Map<String, Object> res1 = ctrl.models(req);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list1 = (List<Map<String, Object>>) res1.get("models");
        assertThat(res1.get("defaultId")).isEqualTo("1:glm-free");
        assertThat(list1.get(0).get("id")).isEqualTo("auto");
        assertThat(list1.get(0).get("desc")).isEqualTo("优先免费模型：GLM Free Vision");
        assertThat(list1.get(0).get("multimodal")).isEqualTo(true);
        assertThat(list1.get(1).get("multimodal")).isEqualTo(false);
        assertThat(list1.get(2).get("multimodal")).isEqualTo(true);

        // 场景 2：无免费模型，仅付费默认模型 → auto 描述跟随五星AI岛默认模型
        ArrayNode paidOnly = Json.M.createArrayNode();
        ObjectNode prefPaid = Json.obj().put("providerId", "12").put("modelId", "kimi-k2").put("modelName", "Kimi K2")
                .put("providerName", "Kimi").put("preferred", true).put("billingType", "PAID").put("supportVision", true);
        paidOnly.add(prefPaid);
        when(router.availableModels("alice")).thenReturn(paidOnly);

        Map<String, Object> res2 = ctrl.models((HttpServletRequest) req);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list2 = (List<Map<String, Object>>) res2.get("models");
        assertThat(res2.get("defaultId")).isEqualTo("12:kimi-k2");
        assertThat(list2.get(0).get("desc")).isEqualTo("跟随五星AI岛默认模型：Kimi K2");
        assertThat(list2.get(0).get("multimodal")).isEqualTo(true);
    }

    @Test
    void mergePublishOnlyChecksReplacesSkippedPublishWithPassedCheck() {
        ArrayNode prev = Json.M.createArrayNode();
        prev.addObject().put("name", "类型检查").put("ok", true);
        prev.addObject().put("name", "构建预览版").put("ok", true);
        prev.addObject().put("name", "构建发布版").put("ok", true).put("skipped", true).put("detail", "中间自检已跳过");
        prev.addObject().put("name", "冒烟测试").put("ok", true);

        ArrayNode pub = Json.M.createArrayNode();
        pub.addObject().put("name", "类型检查").put("ok", true).put("skipped", true);
        pub.addObject().put("name", "构建发布版").put("ok", true).put("detail", "");

        ArrayNode merged = TaskExecutor.mergePublishOnlyChecks(prev, pub);
        assertThat(merged.size()).isEqualTo(4);
        assertThat(merged.get(2).path("name").asText()).isEqualTo("构建发布版");
        assertThat(merged.get(2).path("ok").asBoolean()).isTrue();
        assertThat(merged.get(2).path("skipped").asBoolean(false)).isFalse();
        assertThat(merged.get(0).path("skipped").asBoolean(false)).isFalse();
    }
}
