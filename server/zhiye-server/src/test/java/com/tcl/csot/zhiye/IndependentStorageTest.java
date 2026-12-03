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
    private String testPrefix;

    @org.junit.jupiter.api.AfterEach
    void cleanupObjects() throws Exception {
        if (testPrefix != null) objectStore.deletePrefix(testPrefix);
    }

    private HttpResponse<byte[]> raw(String method, String path, byte[] body, Map<String, String> headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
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
        testPrefix = "cloud/" + appId + "/";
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
        assertThat(new String(raw("GET", "/cloud/" + appId + "/storage", null, auth).body(), StandardCharsets.UTF_8)).contains("docs/record.txt");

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

        c.ok(c.post("/api/apps/" + appId + "/cloud/enable", Map.of()));
        c.ok(c.post("/api/apps/" + appId + "/cloud/storage/disable", Map.of()));
        JsonNode separated = c.ok(c.get("/api/apps/" + appId + "/cloud"));
        assertThat(separated.path("cloudEnabled").asBoolean()).isTrue();
        assertThat(separated.path("storageEnabled").asBoolean()).isFalse();
        assertThat(raw("POST", "/cloud/" + appId + "/storage?path=blocked.txt", bytes, auth).statusCode()).isEqualTo(403);

        c.ok(c.post("/api/apps/" + appId + "/cloud/storage/enable", Map.of()));
        assertThat(raw("GET", "/cloud/" + appId + "/storage", null, auth).statusCode()).isEqualTo(200);
        assertThat(new String(raw("GET", "/cloud/" + appId + "/storage", null, auth).body(), StandardCharsets.UTF_8)).contains("note.txt");

        JsonNode published = c.ok(c.post("/api/apps/" + appId + "/publish", Map.of()));
        String host = published.path("siteUrl").asText().replace("http://", "").replace("/", "").replace(":8083", ":" + port);
        var siteHtml = raw("GET", "/", null, Map.of("Host", host));
        assertThat(new String(siteHtml.body(), StandardCharsets.UTF_8)).contains("\"storage\":true");
        var siteUpload = raw("POST", "/__zhiye/storage?path=site.txt", bytes, Map.of("Host", host, "X-Zhiye-Request", "1"));
        assertThat(siteUpload.statusCode()).isEqualTo(200);
        assertThat(new String(raw("GET", "/__zhiye/storage?path=site.txt", null, Map.of("Host", host)).body(), StandardCharsets.UTF_8))
                .isEqualTo("persistent-object-storage");

        // TSD 加密文件：不阻断原样归档上传，同时返回 encrypted 元数据提醒无法在线解析正文
        byte[] tsdBytes = "%TSD-Header-###%encrypted-payload".getBytes(StandardCharsets.UTF_8);
        var tsdUpload = c.upload("/api/apps/" + appId + "/cloud/console/files", "secret.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", tsdBytes, Map.of());
        assertThat(tsdUpload.status()).isEqualTo(200);
        assertThat(tsdUpload.json().path("encrypted").asBoolean()).isTrue();
        assertThat(tsdUpload.json().path("encryptedHint").asText()).contains("TSD");
    }
}
