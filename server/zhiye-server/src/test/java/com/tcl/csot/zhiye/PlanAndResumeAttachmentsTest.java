package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.repository.ConversationRepository;
import com.tcl.csot.zhiye.repository.MessageRepository;
import com.tcl.csot.zhiye.service.app.AppService;
import com.tcl.csot.zhiye.service.chat.AskAttachments;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证创造/计划/恢复阶段上传 HTML 压缩包完整持久化、解包入仓，以及工作台回显来源会话附件与 URL 标题防误截断。 */
class PlanAndResumeAttachmentsTest extends IntegrationTest {
    @Autowired AppService appService;
    @Autowired AskAttachments askAttachments;
    @Autowired ConversationRepository convRepo;
    @Autowired MessageRepository messageRepo;
    @Autowired JdbcClient jdbc;

    private static byte[] htmlZip() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bos)) {
            out.putNextEntry(new ZipEntry("index.html"));
            out.write("<!doctype html><html><body><h1>参考原型页面</h1></body></html>".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new ZipEntry("styles.css"));
            out.write("body { background: #102030; }".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return bos.toByteArray();
    }

    @Test
    void planPhaseZipAttachmentMergesIntoAppAndUnpacksOnGenerate() throws Exception {
        Client c = client();
        // 1. 含飞书 URL 的需求绝不把应用名截断成 "https"
        JsonNode app = c.createApp("https://csot.feishu.cn/docx/abc123 这是一份客户索赔管理系统需求");
        String appId = app.path("id").asText();
        assertThat(app.path("name").asText()).doesNotStartWith("http");

        // 2. 上传 HTML 样式参考压缩包
        var up = c.upload("/api/assets", "style-ref.zip", "application/zip", htmlZip(), Map.of());
        assertThat(up.status()).isEqualTo(200);
        String zipAssetId = up.json().path("id").asText();
        assertThat(zipAssetId).isNotBlank();

        // 3. 在计划阶段对话附带该压缩包：既写入消息，也自动并入 app.asset_ids
        String ws = jdbc.sql("select workspace_id from app where id = ?").param(appId).query(String.class).single();
        appService.recordPlanUserMessage(ws, appId, "这是参考 HTML 压缩包，按这个样式开发", List.of(zipAssetId));

        JsonNode detail = c.ok(c.get("/api/apps/" + appId));
        assertThat(detail.path("assets").toString()).contains("style-ref.zip");

        JsonNode msgs = c.ok(c.get("/api/apps/" + appId + "/messages"));
        assertThat(msgs.toString()).contains("style-ref.zip");

        JsonNode files = c.ok(c.get("/api/apps/" + appId + "/files"));
        assertThat(files.path("uploaded").toString()).contains("style-ref.zip");

        // 4. 启动生成：TaskExecutor 必须拷贝并自动解压 style-ref.zip 到 public/assets/style-ref-unpacked/
        String tid = c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText();
        JsonNode done = c.waitTask(tid);
        assertThat(done.path("status").asText()).isEqualTo("SUCCEEDED");

        JsonNode versions = c.ok(c.get("/api/apps/" + appId + "/versions"));
        String vid = versions.get(0).path("id").asText();
        JsonNode versionFiles = c.ok(c.get("/api/versions/" + vid + "/files"));
        assertThat(versionFiles.toString()).contains("public/assets/style-ref.zip");
        assertThat(versionFiles.toString()).contains("public/assets/style-ref-unpacked/index.html");
        assertThat(versionFiles.toString()).contains("public/assets/style-ref-parsed.md");
    }

    @Test
    void appConversationReturnsAssetsAndThinkingForWorkbenchDisplay() throws Exception {
        Client c = client();
        var up = c.upload("/api/assets", "ui-kit.zip", "application/zip", htmlZip(), Map.of());
        assertThat(up.status()).isEqualTo(200);
        String zipAssetId = up.json().path("id").asText();

        JsonNode conv = c.ok(c.post("/api/conversations", Map.of()));
        String convId = conv.path("id").asText();
        convRepo.insert(convId, "user", "发你一个 HTML 压缩包参考样式", null, List.of(zipAssetId));
        convRepo.insert(convId, "assistant", "[[build:日常开发]]\n收到，马上按样式搭建。", "先分析压缩包里的色彩和布局结构。");

        JsonNode built = c.ok(c.post("/api/conversations/" + convId + "/build", Map.of("triggerSource", "manual_button")));
        String appId = built.path("id").asText();

        // 工作台加载来源会话时，必须带回每条消息的 assets 与 thinking，并剥离 [[build:...]] 标记
        JsonNode appConv = c.ok(c.get("/api/apps/" + appId + "/conversation"));
        assertThat(appConv.path("messages").size()).isEqualTo(2);
        assertThat(appConv.path("messages").get(0).path("assets").get(0).path("name").asText()).isEqualTo("ui-kit.zip");
        assertThat(appConv.path("messages").get(1).path("thinking").asText()).contains("分析压缩包");
        assertThat(appConv.path("messages").get(1).path("content").asText()).doesNotContain("[[build:");
    }

    @Test
    void resumeStoppedTaskAcceptsAndMergesNewAttachments() throws Exception {
        Client c = client();
        String appId = c.createApp("[slow] 做一个待办看板").path("id").asText();
        String tid = c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText();
        // 等待任务进入 RUNNING 并落盘工作区后再停止
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            String st = c.ok(c.get("/api/tasks/" + tid)).path("status").asText();
            if ("RUNNING".equals(st)) break;
            Thread.sleep(100);
        }
        Thread.sleep(300);
        c.ok(c.post("/api/tasks/" + tid + "/cancel", Map.of()));
        JsonNode stopped = c.waitTask(tid);
        assertThat(stopped.path("status").asText()).isEqualTo("CANCELLED");
        // 等待 afterTerminal 落盘停止态与系统提示（真实浏览器收到 finished 事件后 phase 才切到 stopped）
        long stopDeadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < stopDeadline) {
            if ("stopped".equals(c.ok(c.get("/api/apps/" + appId)).path("phase").asText())
                    && c.ok(c.get("/api/apps/" + appId + "/messages")).toString().contains("Pallas 的回复被用户取消")) {
                break;
            }
            Thread.sleep(50);
        }

        var up = c.upload("/api/assets", "resumed-ref.zip", "application/zip", htmlZip(), Map.of());
        assertThat(up.status()).isEqualTo(200);
        String zipAssetId = up.json().path("id").asText();

        // 停止后带着新上传的 HTML 压缩包恢复任务，校验已合并进 app.asset_ids、按时间顺序落库用户气泡且任务完成并解包
        JsonNode resumed = c.ok(c.post("/api/tasks/" + tid + "/resume",
                Map.of("content", "请参考我新传的压缩包样式", "assetIds", List.of(zipAssetId))));
        String resumedId = resumed.path("id").asText();
        JsonNode msgsDuring = c.ok(c.get("/api/apps/" + appId + "/messages"));
        assertThat(msgsDuring.findValuesAsText("content")).noneMatch(t -> t.startsWith("Pallas 的回复被用户取消"));
        assertThat(msgsDuring.toString()).contains("请参考我新传的压缩包样式");
        assertThat(msgsDuring.toString()).contains("resumed-ref.zip");

        JsonNode done = c.waitTask(resumedId);
        assertThat(done.path("status").asText()).isEqualTo("SUCCEEDED");

        JsonNode msgsAfter = c.ok(c.get("/api/apps/" + appId + "/messages"));
        int userResumeIdx = -1, assistantDoneIdx = -1;
        for (int i = 0; i < msgsAfter.size(); i++) {
            JsonNode m = msgsAfter.get(i);
            if ("user".equals(m.path("role").asText()) && m.path("content").asText().contains("请参考我新传的压缩包样式")) {
                userResumeIdx = i;
            }
            if ("assistant".equals(m.path("role").asText()) && resumedId.equals(m.path("taskId").asText())) {
                assistantDoneIdx = i;
            }
        }
        assertThat(userResumeIdx).isGreaterThanOrEqualTo(0);
        assertThat(assistantDoneIdx).isGreaterThan(userResumeIdx);

        JsonNode detail = c.ok(c.get("/api/apps/" + appId));
        assertThat(detail.path("assets").toString()).contains("resumed-ref.zip");
        JsonNode versions = c.ok(c.get("/api/apps/" + appId + "/versions"));
        String vid = versions.get(0).path("id").asText();
        JsonNode versionFiles = c.ok(c.get("/api/versions/" + vid + "/files"));
        assertThat(versionFiles.toString()).contains("public/assets/resumed-ref-unpacked/index.html");
    }

    @Test
    void generateWithChatTriggerRecordsUserMessageChronologically() throws Exception {
        Client c = client();
        String appId = c.createApp("做一个极简日程卡片").path("id").asText();
        String tid = c.ok(c.post("/api/apps/" + appId + "/generate", Map.of("content", "可以了，开始做吧"))).path("id").asText();
        JsonNode done = c.waitTask(tid);
        assertThat(done.path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode msgs = c.ok(c.get("/api/apps/" + appId + "/messages"));
        int userIdx = -1, assistantIdx = -1;
        for (int i = 0; i < msgs.size(); i++) {
            JsonNode m = msgs.get(i);
            if ("user".equals(m.path("role").asText()) && "可以了，开始做吧".equals(m.path("content").asText())) userIdx = i;
            if ("assistant".equals(m.path("role").asText()) && tid.equals(m.path("taskId").asText())) assistantIdx = i;
        }
        assertThat(userIdx).isGreaterThanOrEqualTo(0);
        assertThat(assistantIdx).isGreaterThan(userIdx);
    }

    @Test
    void historicalZipContextPreservesCodePreviewAndReadUploadedAssetToolWorksAcrossTurns() throws Exception {
        Client c = client();
        // 构造一个包含 60 个文件（模拟大型前端代码包）的 ZIP
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bos)) {
            for (int i = 0; i < 58; i++) {
                out.putNextEntry(new ZipEntry("frontend/src/components/ModuleItem" + i + ".ts"));
                out.write(("export const item" + i + " = " + i + ";\n").getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
            out.putNextEntry(new ZipEntry("frontend/index.html"));
            out.write("<!doctype html><html><body><h1>客户索赔管理前端骨架</h1></body></html>".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new ZipEntry("frontend/src/pages/ClaimDetail.vue"));
            out.write("<template><section class=\"claim-detail\">索赔详情审批页</section></template>".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        var up = c.upload("/api/assets", "claims-frontend.zip", "application/zip", bos.toByteArray(), Map.of());
        assertThat(up.status()).isEqualTo(200);
        String zipId = up.json().path("id").asText();
        String ws = jdbc.sql("select workspace_id from asset where id = ?").param(zipId).query(String.class).single();

        // 1. 历史附件上下文必须同时保留文件清单、assetId、禁止要求重传提示以及 HTML 预览内容
        String hist = askAttachments.historicalContext(ws, List.of(zipId));
        assertThat(hist).contains("assetId=" + zipId);
        assertThat(hist).contains("严禁要求用户「重新上传 / 再发一次」");
        assertThat(hist).contains("frontend/index.html");
        assertThat(hist).contains("客户索赔管理前端骨架");

        // 2. readAssetContent 支持按精确路径或短后缀路径按需读取压缩包内任意文件完整源码
        String exact = askAttachments.readAssetContent(ws, zipId, "frontend/src/pages/ClaimDetail.vue");
        assertThat(exact).contains("索赔详情审批页");
        String suffix = askAttachments.readAssetContent(ws, zipId, "ClaimDetail.vue");
        assertThat(suffix).contains("索赔详情审批页");

        // 3. 严格工作空间隔离：其他工作空间无法读取该附件
        String otherWs = askAttachments.readAssetContent("ws_other_forbidden", zipId, "frontend/index.html");
        assertThat(otherWs).doesNotContain("客户索赔管理前端骨架");
    }

    @Test
    void readyPhaseUploadedZipPersistsOnAppAndAutoCarriesToLaterAutonomousModify() throws Exception {
        Client c = client();
        String appId = c.createApp("做一个极简仪表盘").path("id").asText();
        String genTid = c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText();
        assertThat(c.waitTask(genTid).path("status").asText()).isEqualTo("SUCCEEDED");

        // 第 1 轮在工作台 ready 阶段上传前端参考压缩包并合并到应用素材库
        var up = c.upload("/api/assets", "later-turn-ui.zip", "application/zip", htmlZip(), Map.of());
        assertThat(up.status()).isEqualTo(200);
        String zipId = up.json().path("id").asText();
        String ws = jdbc.sql("select workspace_id from app where id = ?").param(appId).query(String.class).single();
        appService.mergeAppAssets(ws, appId, List.of(zipId));

        JsonNode detail = c.ok(c.get("/api/apps/" + appId));
        assertThat(detail.path("assets").toString()).contains("later-turn-ui.zip");

        // 第 2 轮不重新上传附件，仅口头发起自主修改：服务端必须自动携带尚未落盘到 public/assets/ 的压缩包并解包
        Map<String, Object> modTask = appService.startAutonomousModify(
                ws, appId, "按我之前传的压缩包样式调整首页", "按参考压缩包优化首页", "按刚才那个压缩包改吧",
                List.of(), List.of(), null, null);
        String modTid = String.valueOf(modTask.get("id"));
        JsonNode done = c.waitTask(modTid);
        assertThat(done.path("status").asText()).isEqualTo("SUCCEEDED");

        JsonNode versions = c.ok(c.get("/api/apps/" + appId + "/versions"));
        String latestVid = versions.get(0).path("id").asText();
        JsonNode versionFiles = c.ok(c.get("/api/versions/" + latestVid + "/files"));
        assertThat(versionFiles.toString()).contains("public/assets/later-turn-ui.zip");
        assertThat(versionFiles.toString()).contains("public/assets/later-turn-ui-unpacked/index.html");
    }

    @Test
    void workbenchAssistantMessagePersistsAndReturnsThinking() throws Exception {
        Client c = client();
        String appId = c.createApp("做一个极简排班表").path("id").asText();
        messageRepo.insertAssistant(appId, "已为你梳理排班模块结构。", "先分析周视图与换班冲突校验逻辑。", null, "ok");

        JsonNode msgs = c.ok(c.get("/api/apps/" + appId + "/messages"));
        boolean found = false;
        for (JsonNode m : msgs) {
            if ("assistant".equals(m.path("role").asText()) && m.path("content").asText().contains("排班模块结构")) {
                assertThat(m.path("thinking").asText()).contains("换班冲突校验逻辑");
                found = true;
            }
        }
        assertThat(found).isTrue();
    }
}
