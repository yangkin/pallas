package com.tcl.csot.zhiye;

import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.service.skillhub.SkillRefs;
import com.tcl.csot.zhiye.service.task.TaskSignals;
import com.tcl.csot.zhiye.storage.ObjectStore;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 5 项开发体验升级回归测试：
 * 1. 默认精简验证流程配置（关闭重型默认 QA 子智能体与二次视觉审查）；
 * 2. 高命中率内置技能自动匹配与 builtin:<name> 手动点选挂载；
 * 3. 方案 A 实时草稿预览端点（无 cookie 令牌鉴权、防路径穿越、任务结束即失效）；
 * 4. 自查真实截图图片存储与 /api/tasks/{id}/shots/{shotId} 读取。
 */
class DevExperienceUpgradesTest extends IntegrationTest {
    static { System.setProperty("KIMI_API_KEY", System.getenv().getOrDefault("KIMI_API_KEY", "test-key")); }

    @Autowired ZhiyeProperties props;
    @Autowired SkillRefs skillRefs;
    @Autowired TaskSignals signals;
    @Autowired ObjectStore store;

    @Test
    void streamlinedVerifyDefaultsAvoidRedundantHeavyPasses() {
        assertThat(props.task().qaGateEnabled()).isFalse();
        assertThat(props.task().visualCritiqueEnabled()).isFalse();
        assertThat(props.task().verifyFixRounds()).isLessThanOrEqualTo(2);
    }

    @Test
    void autoMatchBuiltinSkillsHitsHighImpactSkillsAcrossCommonScenarios() {
        assertThat(SkillRefs.autoMatchBuiltinSkills("做一个工厂良率趋势看板和 KPI 统计", "template", List.of(), true))
                .contains("mfg-spc-quality-closed-loop", "frontend-design-system");

        assertThat(SkillRefs.autoMatchBuiltinSkills("做一个销售趋势图表分析看板", "template", List.of(), true))
                .contains("charts-dashboard", "frontend-design-system");

        assertThat(SkillRefs.autoMatchBuiltinSkills("做一个团队周报并支持 Word 报告导出打印 PDF", "static", List.of(), true))
                .contains("docx-report-export", "frontend-design-system");

        assertThat(SkillRefs.autoMatchBuiltinSkills("做一个季度述职 PPT 幻灯片演示页", "static", List.of(), true))
                .contains("pptx-slide-deck", "frontend-design-system");

        assertThat(SkillRefs.autoMatchBuiltinSkills("做一个设备巡检台账和工单审批系统", "template", List.of(), true))
                .contains("forms-and-tables", "frontend-design-system");

        assertThat(SkillRefs.autoMatchBuiltinSkills("根据我上传的表格做分析", "template", List.of("public/assets/sales.xlsx"), true))
                .contains("excel-csv-to-dashboard", "frontend-design-system");

        assertThat(SkillRefs.autoMatchBuiltinSkills("做一个 8D 报告生成 skill", "skill", List.of(), true))
                .containsExactly("skill-creator");

        assertThat(SkillRefs.autoMatchBuiltinSkills("写一个 Python CSV 清洗脚本", "script", List.of(), true))
                .containsExactly("python-js-automation-scripts");
    }

    @Test
    void builtinSkillPinningValidatesAndResolvesCleanly() {
        Client c = client();
        String ws = c.ok(c.get("/api/meta")).path("workspaceId").asText();
        List<String> valid = skillRefs.validate(ws, List.of("builtin:pptx-slide-deck", "builtin:frontend-design-system"));
        assertThat(valid).containsExactly("builtin:pptx-slide-deck", "builtin:frontend-design-system");

        List<String> names = skillRefs.resolvedNames(ws, valid);
        assertThat(names).hasSize(2);
        assertThat(names.get(0)).contains("PPT");

        String ctx = skillRefs.chatContext(ws, valid);
        assertThat(ctx).contains("pptx-slide-deck").contains("frontend-design-system");

        assertThatThrownBy(() -> skillRefs.validate(ws, List.of("builtin:does-not-exist")))
                .hasMessageContaining("内置技能不存在");
    }

    @Test
    void draftPreviewAndTaskScreenshotEndpointsWorkSecurely(@TempDir Path tempWs) throws Exception {
        Client c = client();
        var app = c.createApp("做一个极简静态页");
        String appId = app.path("id").asText();
        String taskId = c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText();
        assertThat(c.waitTask(taskId).path("status").asText()).isEqualTo("SUCCEEDED");

        // 1. 真实截图接口：写入模拟 JPEG 后可由所属工作空间读取，非合法 shotId 返回 404
        byte[] fakeJpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00, 0x10};
        store.put("task-shots/" + taskId + "/sh_demo1234.jpg", fakeJpeg);
        Client.Res shotRes = c.get("/api/tasks/" + taskId + "/shots/sh_demo1234");
        assertThat(shotRes.status()).isEqualTo(200);
        assertThat(c.get("/api/tasks/" + taskId + "/shots/bad..id").status()).isEqualTo(404);

        // 2. 方案 A 实时草稿预览：随机 token 鉴权、CORS/CORP 头（支撑无 allow-same-origin 沙箱加载 Vite ES Module）、拦截敏感文件、移除后立即失效
        Path viteDist = tempWs.resolve(".zhiye/dist-live");
        Files.createDirectories(viteDist.resolve("assets"));
        Files.writeString(viteDist.resolve("index.html"), "<!doctype html><script type=\"module\" crossorigin src=\"./assets/app.js\"></script><h1>Vite实时预览测试</h1>", StandardCharsets.UTF_8);
        Files.writeString(viteDist.resolve("assets/app.js"), "console.log('ok');", StandardCharsets.UTF_8);
        Files.writeString(viteDist.resolve(".env"), "SECRET=123", StandardCharsets.UTF_8);
        signals.registerDraftPreview(taskId, "tok_secret_preview", "template", tempWs);

        Client.Res okHtml = c.get("/api/tasks/" + taskId + "/draft-preview/tok_secret_preview/");
        assertThat(okHtml.status()).isEqualTo(200);
        assertThat(okHtml.body()).contains("Vite实时预览测试");
        assertThat(okHtml.raw().headers().firstValue("Access-Control-Allow-Origin")).contains("*");
        assertThat(okHtml.raw().headers().firstValue("Cross-Origin-Resource-Policy")).contains("cross-origin");

        Client.Res okJs = c.get("/api/tasks/" + taskId + "/draft-preview/tok_secret_preview/assets/app.js");
        assertThat(okJs.status()).isEqualTo(200);
        assertThat(okJs.raw().headers().firstValue("Access-Control-Allow-Origin")).contains("*");
        assertThat(okJs.raw().headers().firstValue("Cross-Origin-Resource-Policy")).contains("cross-origin");

        assertThat(c.get("/api/tasks/" + taskId + "/draft-preview/wrong_token/").status()).isEqualTo(404);
        assertThat(c.get("/api/tasks/" + taskId + "/draft-preview/tok_secret_preview/.env").status()).isEqualTo(403);

        // 当 verify_app 产出更新的 .zhiye/dist-preview 时，draft-preview 必须优先返回较新的一份，不能被旧 dist-live 遮蔽
        Path previewDist = tempWs.resolve(".zhiye/dist-preview");
        Files.createDirectories(previewDist);
        Path previewIdx = previewDist.resolve("index.html");
        Files.writeString(previewIdx, "<!doctype html><h1>最新Verify产物</h1>", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(previewIdx, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5000L));
        Client.Res newerHtml = c.get("/api/tasks/" + taskId + "/draft-preview/tok_secret_preview/");
        assertThat(newerHtml.status()).isEqualTo(200);
        assertThat(newerHtml.body()).contains("最新Verify产物");

        signals.remove(taskId);
        assertThat(c.get("/api/tasks/" + taskId + "/draft-preview/tok_secret_preview/").status()).isEqualTo(404);
    }
}
