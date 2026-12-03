package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.service.cloud.AppStorageService;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class IndependentStorageTest extends IntegrationTest {
    @Autowired AppStorageService storage;
    @Autowired JdbcClient jdbc;
    @Autowired com.tcl.csot.zhiye.storage.ObjectStore objectStore;
    @Autowired com.tcl.csot.zhiye.config.ZhiyeProperties properties;
    @Autowired com.tcl.csot.zhiye.service.admin.AdminService adminService;
    @Autowired(required = false) com.tcl.csot.zhiye.service.runtime.MonolithServiceManager monolithService;
    private final java.util.List<String> testPrefixes = new java.util.ArrayList<>();

    @org.junit.jupiter.api.AfterEach
    void cleanupObjects() throws Exception {
        for (String p : testPrefixes) objectStore.deletePrefix(p);
        testPrefixes.clear();
    }

    private HttpResponse<byte[]> raw(String method, String path, byte[] body, Map<String, String> headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        headers.forEach(request::header);
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> rawMultipart(String path, String filename, String contentType, byte[] data, Map<String, String> headers) throws Exception {
        String boundary = "----ZhiyeStorageTestBoundary" + System.nanoTime();
        var bos = new java.io.ByteArrayOutputStream();
        bos.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        bos.write(("Content-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\n").getBytes(StandardCharsets.UTF_8));
        bos.write(("Content-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        bos.write(data);
        bos.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .POST(HttpRequest.BodyPublishers.ofByteArray(bos.toByteArray()))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary);
        headers.forEach(request::header);
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    void storageWorksWithoutCloudAndCanToggleIndependently() throws Exception {
        if ("s3".equalsIgnoreCase(properties.storage().type())) {
            assertThat(properties.storage().s3().accessKey()).as("S3 access key 应完成配置绑定").isNotBlank();
            assertThat(properties.storage().s3().secretKey()).as("S3 secret key 应完成配置绑定").isNotBlank();
        }
        Client c = client();
        String appId = c.createApp("做一个带附件上传的登记页面").path("id").asText();
        testPrefixes.add("cloud/" + appId + "/");
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText()).path("status").asText())
                .isEqualTo("SUCCEEDED");

        JsonNode initial = c.ok(c.get("/api/apps/" + appId + "/cloud"));
        assertThat(initial.path("cloudEnabled").asBoolean()).isFalse();
        assertThat(initial.path("storageEnabled").asBoolean()).isFalse();
        JsonNode enabled = c.ok(c.post("/api/apps/" + appId + "/cloud/storage/enable", Map.of()));
        assertThat(enabled.path("storageEnabled").asBoolean()).isTrue();
        assertThat(enabled.path("cloudEnabled").asBoolean()).isFalse();
        assertThat(jdbc.sql("select count(*) from app_cloud where app_id = ?").params(appId).query(Long.class).single()).isZero();

        JsonNode detail = c.ok(c.get("/api/apps/" + appId));
        String html = c.get(local(detail.path("previewUrl").asText())).body();
        var matcher = Pattern.compile("window.__ZHIYE_CLOUD__=(\\{.*?\\});</script>").matcher(html);
        assertThat(matcher.find()).isTrue();
        JsonNode cfg = Json.read(matcher.group(1));
        assertThat(cfg.path("storage").asBoolean()).isTrue();
        assertThat(cfg.path("cloud").asBoolean()).isFalse();
        Map<String, String> auth = Map.of("Authorization", "Bearer " + cfg.path("token").asText());

        byte[] bytes = "persistent-object-storage".getBytes(StandardCharsets.UTF_8);
        var uploaded = raw("POST", "/cloud/" + appId + "/storage?path=docs/record.txt", bytes, auth);
        assertThat(uploaded.statusCode()).isEqualTo(200);
        assertThat(Json.read(new String(uploaded.body(), StandardCharsets.UTF_8)).path("path").asText()).isEqualTo("docs/record.txt");
        assertThat(raw("GET", "/cloud/" + appId + "/storage?path=docs/record.txt", null, auth).body()).isEqualTo(bytes);
        // 支持路径式子路径下载
        assertThat(raw("GET", "/cloud/" + appId + "/storage/docs/record.txt", null, auth).body()).isEqualTo(bytes);
        assertThat(new String(raw("GET", "/cloud/" + appId + "/storage", null, auth).body(), StandardCharsets.UTF_8)).contains("docs/record.txt");

        // 预览页 multipart 上传
        var mpPreview = rawMultipart("/cloud/" + appId + "/storage/upload?path=docs/mp.txt", "mp.txt", "text/plain", bytes, auth);
        assertThat(mpPreview.statusCode()).isEqualTo(200);
        assertThat(raw("GET", "/cloud/" + appId + "/storage/docs/mp.txt", null, auth).body()).isEqualTo(bytes);

        // HTML 文件下载必须带 attachment 与 nosniff，防范存储型 XSS
        byte[] htmlBytes = "<script>alert(1)</script>".getBytes(StandardCharsets.UTF_8);
        assertThat(raw("POST", "/cloud/" + appId + "/storage?path=pages/evil.html", htmlBytes, auth).statusCode()).isEqualTo(200);
        var htmlDl = raw("GET", "/cloud/" + appId + "/storage/pages/evil.html", null, auth);
        assertThat(htmlDl.statusCode()).isEqualTo(200);
        assertThat(htmlDl.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
        assertThat(htmlDl.headers().firstValue("Content-Disposition").orElse("")).contains("attachment");

        JsonNode overview = c.ok(c.get("/api/apps/" + appId + "/cloud/console"));
        assertThat(overview.path("cloudEnabled").asBoolean()).isFalse();
        assertThat(overview.path("storageEnabled").asBoolean()).isTrue();
        assertThat(overview.path("tables").isEmpty()).isTrue();
        var consoleUpload = c.upload("/api/apps/" + appId + "/cloud/console/files", "note.txt", "text/plain", bytes, Map.of());
        assertThat(consoleUpload.status()).isEqualTo(200);
        assertThat(consoleUpload.json().path("path").asText()).startsWith("uploads/");

        String serviceToken = storage.serviceToken(appId);
        assertThat(raw("GET", "/cloud/" + appId + "/storage", null, Map.of("Authorization", "Bearer " + serviceToken)).statusCode()).isEqualTo(200);
        assertThat(c.get("/api/apps/" + appId + "/cloud").status()).isEqualTo(200);
        assertThat(client().get("/api/apps/" + appId + "/cloud").status()).isEqualTo(404);

        assertThat(raw("DELETE", "/cloud/" + appId + "/storage?path=docs/record.txt", null, auth).statusCode()).isEqualTo(204);
        assertThat(raw("GET", "/cloud/" + appId + "/storage?path=docs/record.txt", null, auth).statusCode()).isEqualTo(404);

        // 启用云数据库后，独立关闭文件存储，云数据库依然开启且文件存储返回 403
        c.ok(c.post("/api/apps/" + appId + "/cloud/enable", Map.of()));
        c.ok(c.post("/api/apps/" + appId + "/cloud/storage/disable", Map.of()));
        JsonNode separated = c.ok(c.get("/api/apps/" + appId + "/cloud"));
        assertThat(separated.path("cloudEnabled").asBoolean()).isTrue();
        assertThat(separated.path("storageEnabled").asBoolean()).isFalse();
        assertThat(raw("POST", "/cloud/" + appId + "/storage?path=blocked.txt", bytes, auth).statusCode()).isEqualTo(403);

        // 重新开启文件存储后原有文件完整保留；关闭云数据库后独立文件存储仍保持可用
        c.ok(c.post("/api/apps/" + appId + "/cloud/storage/enable", Map.of()));
        c.ok(c.post("/api/apps/" + appId + "/cloud/disable", Map.of()));
        JsonNode storageOnlyAgain = c.ok(c.get("/api/apps/" + appId + "/cloud"));
        assertThat(storageOnlyAgain.path("cloudEnabled").asBoolean()).isFalse();
        assertThat(storageOnlyAgain.path("storageEnabled").asBoolean()).isTrue();
        assertThat(raw("GET", "/cloud/" + appId + "/storage", null, auth).statusCode()).isEqualTo(200);
        assertThat(new String(raw("GET", "/cloud/" + appId + "/storage", null, auth).body(), StandardCharsets.UTF_8)).contains("note.txt");

        // 已发布站点：HTML 注入 storage:true，支持 raw 上传、multipart 上传、子路径下载、列表与删除
        JsonNode published = c.ok(c.post("/api/apps/" + appId + "/publish", Map.of()));
        String host = published.path("siteUrl").asText().replace("http://", "").replace("/", "").replace(":8083", ":" + port);
        var siteHtml = raw("GET", "/", null, Map.of("Host", host));
        String siteBody = new String(siteHtml.body(), StandardCharsets.UTF_8);
        assertThat(siteBody).contains("\"storage\":true");
        assertThat(siteBody).contains("\"cloud\":false");
        var siteUpload = raw("POST", "/__zhiye/storage?path=site.txt", bytes, Map.of("Host", host, "X-Zhiye-Request", "1"));
        assertThat(siteUpload.statusCode()).isEqualTo(200);
        assertThat(new String(raw("GET", "/__zhiye/storage?path=site.txt", null, Map.of("Host", host)).body(), StandardCharsets.UTF_8))
                .isEqualTo("persistent-object-storage");
        var siteMp = rawMultipart("/__zhiye/storage/upload?path=nested/guide.txt", "guide.txt", "text/plain", bytes, Map.of("Host", host, "X-Zhiye-Request", "1"));
        assertThat(siteMp.statusCode()).isEqualTo(200);
        assertThat(raw("GET", "/__zhiye/storage/nested/guide.txt", null, Map.of("Host", host)).body()).isEqualTo(bytes);
        assertThat(new String(raw("GET", "/__zhiye/storage", null, Map.of("Host", host)).body(), StandardCharsets.UTF_8)).contains("nested/guide.txt");
        assertThat(raw("DELETE", "/__zhiye/storage?path=nested/guide.txt", null, Map.of("Host", host, "X-Zhiye-Request", "1")).statusCode()).isEqualTo(204);
        assertThat(raw("GET", "/__zhiye/storage/nested/guide.txt", null, Map.of("Host", host)).statusCode()).isEqualTo(404);

        // TSD 加密文件：不阻断原样归档上传，同时返回 encrypted 元数据提醒无法在线解析正文
        byte[] tsdBytes = "%TSD-Header-###%encrypted-payload".getBytes(StandardCharsets.UTF_8);
        var tsdUpload = c.upload("/api/apps/" + appId + "/cloud/console/files", "secret.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", tsdBytes, Map.of());
        assertThat(tsdUpload.status()).isEqualTo(200);
        assertThat(tsdUpload.json().path("encrypted").asBoolean()).isTrue();
        assertThat(tsdUpload.json().path("encryptedHint").asText()).contains("TSD");
    }

    @Test
    void serviceAppStorageTokenSecurityAndSkillRejection() throws Exception {
        Client c = client();
        Client c2 = client();
        Client cSkill = client();
        String svcA = c.ok(c.post("/api/apps", Map.of("type", "全栈应用", "prompt", "做一个全栈后端文件归档服务"))).path("id").asText();
        String svcB = c2.ok(c2.post("/api/apps", Map.of("type", "全栈应用", "prompt", "做另一个全栈后端服务"))).path("id").asText();
        testPrefixes.add("cloud/" + svcA + "/");
        testPrefixes.add("cloud/" + svcB + "/");
        // 将应用置为 service 形态以验证单体托管独立存储全链路
        jdbc.sql("update app set project_kind = 'service' where id in (?, ?)").params(svcA, svcB).update();

        JsonNode onA = c.ok(c.post("/api/apps/" + svcA + "/cloud/storage/enable", Map.of()));
        assertThat(onA.path("storageEnabled").asBoolean()).isTrue();
        assertThat(onA.path("cloudEnabled").asBoolean()).isFalse();
        c2.ok(c2.post("/api/apps/" + svcB + "/cloud/storage/enable", Map.of()));

        String tokenA = storage.serviceToken(svcA);
        assertThat(tokenA).startsWith("zct1.");
        Map<String, String> authA = Map.of("Authorization", "Bearer " + tokenA);
        byte[] payload = "service-uploaded-report".getBytes(StandardCharsets.UTF_8);

        // 服务令牌完整 CRUD（raw + multipart + list + subpath download + delete）
        assertThat(raw("POST", "/cloud/" + svcA + "/storage?path=reports/a.txt", payload, authA).statusCode()).isEqualTo(200);
        assertThat(rawMultipart("/cloud/" + svcA + "/storage/upload?path=reports/b.txt", "b.txt", "text/plain", payload, authA).statusCode()).isEqualTo(200);
        assertThat(raw("GET", "/cloud/" + svcA + "/storage/reports/b.txt", null, authA).body()).isEqualTo(payload);
        assertThat(new String(raw("GET", "/cloud/" + svcA + "/storage", null, authA).body(), StandardCharsets.UTF_8)).contains("reports/a.txt", "reports/b.txt");
        assertThat(raw("DELETE", "/cloud/" + svcA + "/storage?path=reports/a.txt", null, authA).statusCode()).isEqualTo(204);

        // 跨应用隔离：svcA 的服务令牌绝不能访问 svcB 的存储
        assertThat(raw("GET", "/cloud/" + svcB + "/storage", null, authA).statusCode()).isEqualTo(404);
        assertThat(raw("POST", "/cloud/" + svcB + "/storage?path=hack.txt", payload, authA).statusCode()).isEqualTo(404);

        // 权限边界：zct1.* 文件存储令牌不能访问云数据库接口 /db/*
        assertThat(raw("GET", "/cloud/" + svcA + "/db/notes", null, authA).statusCode()).isEqualTo(401);

        // 托管服务管理接口必须暴露 ZHIYE_STORAGE_API / ZHIYE_STORAGE_TOKEN 平台环境变量提示
        JsonNode svcStatus = c.ok(c.get("/api/apps/" + svcA + "/service"));
        assertThat(svcStatus.path("platformInjectedEnv").toString()).contains("ZHIYE_STORAGE_API", "ZHIYE_STORAGE_TOKEN");

        // 关闭文件存储后，已签发的 zct1.* 令牌立即返回 403，且平台环境变量不再注入存储配置
        c.ok(c.post("/api/apps/" + svcA + "/cloud/storage/disable", Map.of()));
        assertThat(c.ok(c.get("/api/apps/" + svcA + "/service")).path("platformInjectedEnv").toString())
                .doesNotContain("ZHIYE_STORAGE_API", "ZHIYE_STORAGE_TOKEN");
        assertThat(raw("GET", "/cloud/" + svcA + "/storage", null, authA).statusCode()).isEqualTo(403);
        assertThat(raw("POST", "/cloud/" + svcA + "/storage?path=denied.txt", payload, authA).statusCode()).isEqualTo(403);

        // 技能包（开发skill）不允许开启应用文件存储
        String skillId = cSkill.ok(cSkill.post("/api/apps", Map.of("type", "开发skill", "prompt", "做一个数据清洗技能包"))).path("id").asText();
        assertThat(cSkill.post("/api/apps/" + skillId + "/cloud/storage/enable", Map.of()).status()).isEqualTo(400);
    }

    @Test
    void storageRejectsTraversalOversizeCrossWorkspaceAndCleansUpOnPurge() throws Exception {
        Client owner = client();
        Client stranger = client();
        String appId = owner.createApp("做一个文件存储安全校验应用").path("id").asText();
        testPrefixes.add("cloud/" + appId + "/");
        owner.ok(owner.post("/api/apps/" + appId + "/cloud/storage/enable", Map.of()));
        String token = storage.serviceToken(appId);
        Map<String, String> auth = Map.of("Authorization", "Bearer " + token);

        // 路径穿越全部拒绝（400）
        byte[] small = "x".getBytes(StandardCharsets.UTF_8);
        assertThat(raw("POST", "/cloud/" + appId + "/storage?path=../escape.txt", small, auth).statusCode()).isEqualTo(400);
        assertThat(raw("POST", "/cloud/" + appId + "/storage?path=/etc/passwd", small, auth).statusCode()).isEqualTo(400);
        assertThat(raw("POST", "/cloud/" + appId + "/storage?path=a/../b.txt", small, auth).statusCode()).isEqualTo(400);

        // 超过单文件 10 MB 上限拒绝（400）
        byte[] tooBig = new byte[10 * 1024 * 1024 + 1024];
        assertThat(raw("POST", "/cloud/" + appId + "/storage?path=huge.bin", tooBig, auth).statusCode()).isEqualTo(400);

        // 跨工作空间管理接口全部 404
        assertThat(stranger.post("/api/apps/" + appId + "/cloud/storage/enable", Map.of()).status()).isEqualTo(404);
        assertThat(stranger.post("/api/apps/" + appId + "/cloud/storage/disable", Map.of()).status()).isEqualTo(404);
        assertThat(stranger.get("/api/apps/" + appId + "/cloud/console/files").status()).isEqualTo(404);

        // 上传文件后软删除 + 管理员永久清除（purge）：即使从未开过云数据库，也必须清空对象存储与 app_storage 记录
        assertThat(raw("POST", "/cloud/" + appId + "/storage?path=cleanup/orphan.txt", small, auth).statusCode()).isEqualTo(200);
        assertThat(objectStore.list("cloud/" + appId + "/")).isNotEmpty();
        assertThat(jdbc.sql("select count(*) from app_cloud where app_id = ?").params(appId).query(Long.class).single()).isZero();

        owner.ok(owner.delete("/api/apps/" + appId));
        Map<String, Object> purged = adminService.purgeDeletedApp(appId, "test-admin");
        assertThat(purged.get("purged")).isEqualTo(true);
        assertThat(objectStore.list("cloud/" + appId + "/")).isEmpty();
        assertThat(jdbc.sql("select count(*) from app_storage where app_id = ?").params(appId).query(Long.class).single()).isZero();
    }
}
