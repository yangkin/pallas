package com.tcl.csot.zhiye.service.chat;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证暂缓/分步给料检测、立即开工检测，以及 HTML/CSS 压缩包优先预览提取。 */
class AskDeferralUnitTest {

    private static byte[] zip(Map<String, String> files) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bos)) {
            for (Map.Entry<String, String> e : files.entrySet()) {
                out.putNextEntry(new ZipEntry(e.getKey()));
                out.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    @Test
    void deferredBuildRequestsNeverForceBuild() {
        String[] deferredCases = {
                "这只是需求文档，我后面给你html页面，你到时基于那个页面再开始",
                "先别开始，我等会发你原型页面",
                "先不要生成，先帮我看看这份需求文档有没有遗漏",
                "不要直接生成，先聊聊方案",
                "暂不开发，后面我再传参考样式压缩包给你",
                "等我把HTML压缩包发你再动手",
                "这份仅仅是背景资料，稍后发你设计稿再做",
                "先发你看看需求，回头再开始做",
                "到时基于我给你的页面再开发",
        };
        for (String prompt : deferredCases) {
            assertThat(AskService.isDeferredBuildRequest(prompt))
                    .as("应识别为暂缓构建：%s", prompt)
                    .isTrue();
            assertThat(AskService.shouldForceStartBuild(prompt))
                    .as("暂缓构建绝不能触发强制开工：%s", prompt)
                    .isFalse();
        }
    }

    @Test
    void explicitImmediateStartRequestsTriggerBuild() {
        String[] startCases = {
                "好的，开始做吧",
                "直接生成吧",
                "HTML页面发你了，现在基于这个页面开始开发吧",
                "这是需求文档，按你的默认方案直接做",
                "就按这个开始",
                "没问题，动手写吧",
        };
        for (String prompt : startCases) {
            assertThat(AskService.isDeferredBuildRequest(prompt))
                    .as("明确立即开工不应误判为暂缓：%s", prompt)
                    .isFalse();
            assertThat(AskService.shouldForceStartBuild(prompt))
                    .as("应识别为明确开工：%s", prompt)
                    .isTrue();
        }
    }

    @Test
    void extractsStandaloneHtmlAndPrioritizesHtmlInsideZip() throws Exception {
        String html = "<!doctype html><html><head><title>索赔看板</title></head><body><h1>客户索赔管理</h1></body></html>";
        assertThat(AskAttachments.extract("prototype.html", "application/octet-stream", html.getBytes(StandardCharsets.UTF_8)))
                .contains("客户索赔管理");

        Map<String, String> entries = new LinkedHashMap<>();
        for (int i = 1; i <= 15; i++) {
            entries.put("assets/data-" + i + ".json", "{\"idx\":" + i + "}");
        }
        entries.put("demo/index.html", html);
        entries.put("demo/styles.css", ".hero-banner { background: #0f172a; color: #fff; }");

        String summary = AskAttachments.extract("html-prototype.zip", "application/zip", zip(entries));
        assertThat(summary)
                .contains("demo/index.html")
                .contains("客户索赔管理")
                .contains("demo/styles.css")
                .contains(".hero-banner");
    }
}
