package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.MessageRepository;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.service.app.Views;
import com.tcl.csot.zhiye.service.cloud.PreviewGrantService;
import com.tcl.csot.zhiye.service.connector.EnterpriseConnectorService;
import com.tcl.csot.zhiye.service.mcp.McpRegistryService;
import com.tcl.csot.zhiye.service.runtime.ServiceCrypto;
import com.tcl.csot.zhiye.storage.ObjectStore;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.env.MockEnvironment;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 多员工（多工作空间）数据隔离与 SSRF 防护专项回归测试：
 * 1. 员工 B 不可枚举、测试、或经由 Agent 代理调用员工 A 的私有知识库与私有 HTTP MCP；
 * 2. 员工 B 的编码沙箱 mcp-servers.json 不包含员工 A 的私有知识库/MCP；
 * 3. 员工 B 不可测试、列出或通过应用代理调用（显式 ID 或缺省 ID 均拦截）员工 A 的私有飞书连接器；
 * 4. MCP 服务创建与远端工具探测严禁 SSRF 访问云元数据地址（169.254.169.254 / 100.100.100.200）。
 */
class TenantIsolationSecurityTest extends IntegrationTest {

    @Autowired McpRegistryService mcp;
    @Autowired EnterpriseConnectorService connectors;
    @Autowired AppRepository apps;
    @Autowired VersionRepository versions;
    @Autowired MessageRepository messages;
    @Autowired PreviewGrantService previewGrant;
    @Autowired ObjectStore store;
    @Autowired Views views;

    @Test
    void privateKnowledgeBaseAndMcpAreStrictlyIsolatedAcrossEmployees(@TempDir Path agentDirA, @TempDir Path agentDirB) throws Exception {
        Client alice = client();
        Client bob = client();
        String wsAlice = alice.ok(alice.get("/api/workspace")).path("id").asText();
        String wsBob = bob.ok(bob.get("/api/workspace")).path("id").asText();
        assertThat(wsAlice).isNotEqualTo(wsBob);

        // 员工 A 创建私有知识库（包含机密配方数据）
        JsonNode created = alice.ok(alice.post("/api/mcp-servers", Map.of(
                "mode", "knowledge",
                "name", "Alice 绝密良率配方库",
                "description", "仅 Alice 自己可见",
                "knowledgeContent", "机密参数：ALICE_TOP_SECRET_FORMULA_9981"
        )));
        String kbId = created.path("id").asText();
        String kbKey = created.path("serverKey").asText();

        // 平台管理员创建一条平台共享知识库，验证两位员工均可正常访问平台共享项
        var globalKb = mcp.create(Json.M.valueToTree(Map.of(
                "serverKey", "global-shared-kb-" + Ids.newId("g").substring(2, 7),
                "name", "平台公共规范库",
                "transport", "knowledge",
                "endpointUrl", "kb:全公司通用规范：统一使用 UTF-8 编码。",
                "tools", List.of(Map.of("name", "search_knowledge", "description", "检索公共规范"))
        )), "platform-admin");
        String globalId = String.valueOf(globalKb.get("id"));
        String globalKey = String.valueOf(globalKb.get("serverKey"));

        try {
            // 1. 列表隔离：Alice 可见自己的私有库和平台库；Bob 仅见平台库，绝不可见 Alice 的私有库
            JsonNode aliceList = alice.ok(alice.get("/api/mcp-servers"));
            JsonNode bobList = bob.ok(bob.get("/api/mcp-servers"));
            assertThat(aliceList.toString()).contains(kbKey).contains(globalKey);
            assertThat(bobList.toString()).doesNotContain(kbKey).doesNotContain("ALICE_TOP_SECRET_FORMULA_9981").contains(globalKey);

            // 2. 试调用隔离：Alice 可测自己的库；Bob 即使猜出 serverKey 也必须返回 403 且不泄露正文
            JsonNode aliceTest = alice.ok(alice.post("/api/mcp-servers/" + kbKey + "/test", Map.of("tool", "search_knowledge")));
            assertThat(aliceTest.path("content").asText()).contains("ALICE_TOP_SECRET_FORMULA_9981");

            var bobTest = bob.post("/api/mcp-servers/" + kbKey + "/test", Map.of("tool", "search_knowledge"));
            assertThat(bobTest.status()).isEqualTo(403);
            assertThat(bobTest.body()).doesNotContain("ALICE_TOP_SECRET_FORMULA_9981");

            // Bob 仍可正常测试平台共享知识库
            JsonNode bobGlobalTest = bob.ok(bob.post("/api/mcp-servers/" + globalKey + "/test", Map.of("tool", "search_knowledge")));
            assertThat(bobGlobalTest.path("content").asText()).contains("UTF-8");

            // 3. 沙箱清单隔离：写给 Alice 沙箱的 mcp-servers.json 包含 Alice 私有库，写给 Bob 的绝对不包含
            mcp.writeCatalogForAgent(agentDirA, wsAlice);
            mcp.writeCatalogForAgent(agentDirB, wsBob);
            assertThat(Files.readString(agentDirA.resolve("mcp-servers.json"))).contains(kbKey).contains(globalKey);
            assertThat(Files.readString(agentDirB.resolve("mcp-servers.json"))).doesNotContain(kbKey).contains(globalKey);

            // 4. 工作空间代理调用隔离：模拟 /internal/mcp/call 传入 Bob 的 workspaceId，必须被 403 拒绝
            assertThatThrownBy(() -> mcp.callToolForWorkspace(wsBob, kbKey, "search_knowledge", Json.obj(), "t_bob", "app_bob"))
                    .isInstanceOf(ApiException.class)
                    .hasMessageContaining("无权调用其他工作空间");

            // Alice 自己的工作空间代理调用成功
            var aliceProxy = mcp.callToolForWorkspace(wsAlice, kbKey, "search_knowledge", Json.obj(), "t_alice", "app_alice");
            assertThat(aliceProxy.get("ok")).isEqualTo(true);

            // 5. 修改/删除隔离：Bob 不能编辑或删除 Alice 的私有库
            assertThat(bob.put("/api/mcp-servers/" + kbId, Map.of("name", "篡改")).status()).isEqualTo(403);
            assertThat(bob.delete("/api/mcp-servers/" + kbId).status()).isEqualTo(403);
        } finally {
            mcp.delete(kbId);
            mcp.delete(globalId);
        }
    }

    @Test
    void privateFeishuConnectorIsStrictlyIsolatedAcrossEmployeesAndApps() {
        Client alice = client();
        Client bob = client();
        String wsAlice = alice.ok(alice.get("/api/workspace")).path("id").asText();
        String wsBob = bob.ok(bob.get("/api/workspace")).path("id").asText();

        // 员工 A 创建自己的飞书多维表格连接器
        JsonNode created = alice.ok(alice.post("/api/connectors", Map.of(
                "name", "Alice 私有客户多维表格",
                "kind", "feishu_bitable",
                "bitableUrl", "https://demo.feishu.cn/base/bascnAliceSecret?table=tblAliceSecret",
                "config", Map.of("appId", "cli_alice_secret"),
                "secrets", Map.of("appSecret", "sec_alice_secret")
        )));
        String aliceConnId = created.path("id").asText();

        // 为员工 B 创建一个真实应用记录，并签发其应用连接器代理令牌
        String bobAppId = Ids.newId("app");
        AppRow bobApp = new AppRow(bobAppId, wsBob, "Bob 全栈应用", false, "全栈应用", "", "test", "", "", false,
                "适中", "auto", false, "ready", "create", "Node.js", "service", false, "bob" + bobAppId.substring(4, 10),
                List.of(), null, null, null, null, null);
        apps.insert(bobApp);
        String bobToken = connectors.issueAppConnectorToken(bobAppId);

        try {
            // 1. 列表隔离：Bob 看不到 Alice 的连接器
            assertThat(bob.ok(bob.get("/api/connectors")).toString()).doesNotContain(aliceConnId).doesNotContain("bascnAliceSecret");

            // 2. HTTP 试调用隔离：Bob 对 Alice 连接器发起 /api/connectors/{id}/test 必须返回 403
            var bobTestRes = bob.post("/api/connectors/" + aliceConnId + "/test", Map.of());
            assertThat(bobTestRes.status()).isEqualTo(403);

            // 3. 单体应用内部代理列表隔离：/internal/app-connectors/list 绝不泄露 Alice 的私有连接器
            var internalListRes = bob.send("GET", "/internal/app-connectors/list", null, Map.of("Authorization", "Bearer " + bobToken));
            assertThat(internalListRes.status()).isEqualTo(200);
            assertThat(internalListRes.body()).doesNotContain(aliceConnId).doesNotContain("bascnAliceSecret");

            // 4. 应用代理显式传 Alice 的 connectorId 必须被 403 拦截
            var explicitCross = bob.send("POST", "/internal/app-connectors/bitable/list",
                    Map.of("connectorId", aliceConnId), Map.of("Authorization", "Bearer " + bobToken));
            assertThat(explicitCross.status()).isEqualTo(403);

            // 5. 应用代理省略 connectorId（空字符串）时，绝不能静默借用 Alice 的私有连接器
            var implicitCross = bob.send("POST", "/internal/app-connectors/bitable/list",
                    Map.of(), Map.of("Authorization", "Bearer " + bobToken));
            // 若平台无全局 bitable 连接器则返回 404；即使有全局连接器，返回的 connectorId 也绝不可能是 aliceConnId
            assertThat(implicitCross.body()).doesNotContain(aliceConnId);
            if (implicitCross.status() == 200) {
                assertThat(Json.read(implicitCross.body()).path("connectorId").asText()).isNotEqualTo(aliceConnId);
            }
        } finally {
            connectors.delete(aliceConnId);
            apps.softDelete(bobAppId);
        }
    }

    @Test
    void mcpEndpointRejectsCloudMetadataSsrf() {
        Client c = client();
        var awsMeta = c.post("/api/mcp-servers", Map.of(
                "mode", "http",
                "name", "恶意元数据探测",
                "endpointUrl", "http://169.254.169.254/latest/meta-data/"
        ));
        assertThat(awsMeta.status()).isEqualTo(403);

        var aliyunMeta = c.post("/api/mcp-servers/discover", Map.of(
                "endpointUrl", "http://100.100.100.200/latest/meta-data/"
        ));
        assertThat(aliyunMeta.status()).isEqualTo(403);
    }

    @Test
    void previewGrantBlocksUnauthenticatedTamperedExpiredRoleEscalationAndDeletedApp() {
        Client c = client();
        String appId = c.createApp("做一个库存台账").path("id").asText();
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");
        String v1 = c.ok(c.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();
        JsonNode save = c.ok(c.post("/api/apps/" + appId + "/code", Map.of("baseVersionId", v1, "files", List.of(
                Map.of("path", "cloud/schema.sql", "content", "create table items (name text);")))));
        assertThat(c.waitTask(save.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        c.ok(c.post("/api/apps/" + appId + "/cloud/enable", Map.of()));

        String previewUrl = c.ok(c.get("/api/apps/" + appId)).path("previewUrl").asText();
        String signedSeg = previewUrl.replaceAll(".*/p/([^/]+)/index\\.html", "$1");
        PreviewGrantService.Grant parsedGrant = previewGrant.verify(signedSeg);
        assertThat(parsedGrant).isNotNull();
        String buildId = parsedGrant.buildId();
        assertThat(parsedGrant.maxRole()).isEqualTo("admin");

        Client anon = new Client(port);

        // 1. 裸 /p/{buildId}/、/index.html、/assets/app.css 必须返回 401，绝不输出 HTML / __ZHIYE_CLOUD__ / token
        for (String rawPath : List.of("/p/" + buildId + "/", "/p/" + buildId + "/index.html", "/p/" + buildId + "/assets/app.css")) {
            Client.Res r = anon.get(rawPath);
            assertThat(r.status()).as(rawPath).isEqualTo(401);
            assertThat(r.code()).isEqualTo("PREVIEW_UNAUTHORIZED");
            assertThat(r.body()).doesNotContain("<html").doesNotContain("__ZHIYE_CLOUD__").doesNotContain("zt.");
            assertThat(r.raw().headers().firstValue("cache-control")).hasValue("no-store");
            assertThat(r.raw().headers().firstValue("www-authenticate")).hasValue("Bearer realm=\"zhiye-preview\"");
            assertThat(r.raw().headers().firstValue("content-security-policy").orElse("")).contains("sandbox");
            assertThat(r.raw().headers().firstValue("x-content-type-options")).hasValue("nosniff");
            assertThat(r.raw().headers().firstValue("referrer-policy")).hasValue("no-referrer");
            assertThat(r.raw().headers().firstValue("access-control-allow-origin")).hasValue("*");
        }

        // 2. 篡改签名、替换 buildId、过期凭证、路径穿越/矩阵参数混淆均返回 401
        String tamperedSig = signedSeg.substring(0, signedSeg.length() - 1) + (signedSeg.endsWith("A") ? "B" : "A");
        assertThat(anon.get("/p/" + tamperedSig + "/index.html").status()).isEqualTo(401);

        String wrongBuild = "bld_other000000000000" + signedSeg.substring(buildId.length());
        assertThat(anon.get("/p/" + wrongBuild + "/index.html").status()).isEqualTo(401);

        String expiredSeg = previewGrant.signSegmentAt(buildId, "admin", Instant.now().minusSeconds(3600));
        assertThat(anon.get("/p/" + expiredSeg + "/index.html").status()).isEqualTo(401);

        assertThat(anon.get("/p/").status()).isEqualTo(401);
        assertThat(anon.get("/p/" + signedSeg + ";x=1/index.html").status()).isEqualTo(401);
        assertThat(anon.get("/p/" + signedSeg + "/%2e%2e/index.html").status()).isEqualTo(401);

        // 3. 角色越权拦截（403 PREVIEW_ROLE_FORBIDDEN）
        String memberSeg = previewGrant.signSegment(buildId, "member");
        String anonSeg = previewGrant.signSegment(buildId, "anon");
        Client.Res escalateFromMember = anon.get("/p/" + memberSeg + "/index.html?__as=admin");
        assertThat(escalateFromMember.status()).isEqualTo(403);
        assertThat(escalateFromMember.code()).isEqualTo("PREVIEW_ROLE_FORBIDDEN");
        assertThat(escalateFromMember.body()).doesNotContain("__ZHIYE_CLOUD__").doesNotContain("zt.");

        assertThat(anon.get("/p/" + anonSeg + "/index.html?__as=member").status()).isEqualTo(403);
        assertThat(anon.get("/p/" + anonSeg + "/index.html?__as=admin").status()).isEqualTo(403);
        assertThat(anon.get("/p/" + anonSeg + "/index.html?__as=member:alice").status()).isEqualTo(403);
        assertThat(anon.get("/p/" + signedSeg + "/index.html?__as=superadmin").status()).isEqualTo(403);
        assertThat(anon.get("/p/" + signedSeg + "/index.html?__as=member:bad/name").status()).isEqualTo(403);

        // 4. 合法凭证降级切换（?__as=member / ?__as=anon / ?__as=member:alice）正常，zt.* 过期时间 <= grant.exp，且缓存头准确
        Client.Res asMember = anon.get("/p/" + signedSeg + "/index.html?__as=member");
        assertThat(asMember.status()).isEqualTo(200);
        assertThat(asMember.raw().headers().firstValue("cache-control")).hasValue("private, no-store");
        JsonNode memberCfg = extractInjectedCloudConfig(asMember.body());
        assertThat(memberCfg.path("user").path("admin").asBoolean()).isFalse();
        String memberTok = memberCfg.path("token").asText();
        String[] tokParts = memberTok.split("\\.");
        assertThat(tokParts.length).isEqualTo(5);
        assertThat(tokParts[3]).isEqualTo("member");
        assertThat(Long.parseLong(tokParts[2])).isLessThanOrEqualTo(parsedGrant.exp());

        Client.Res asAnon = anon.get("/p/" + memberSeg + "/index.html?__as=anon");
        assertThat(asAnon.status()).isEqualTo(200);
        assertThat(extractInjectedCloudConfig(asAnon.body()).path("user").isNull()).isTrue();

        Client.Res asNamedMember = anon.get("/p/" + memberSeg + "/index.html?__as=member:alice");
        assertThat(asNamedMember.status()).isEqualTo(200);
        JsonNode namedCfg = extractInjectedCloudConfig(asNamedMember.body());
        assertThat(namedCfg.path("preview").asText()).isEqualTo("member:alice");
        assertThat(namedCfg.path("user").path("admin").asBoolean()).isFalse();
        assertThat(namedCfg.path("user").path("loginName").asText()).isEqualTo("alice");

        // 预览静态资源：private + immutable + ETag + 304
        Client.Res css = anon.get("/p/" + signedSeg + "/assets/app.css");
        assertThat(css.status()).isEqualTo(200);
        assertThat(css.raw().headers().firstValue("cache-control")).hasValue("private, max-age=31536000, immutable");
        String cssEtag = css.raw().headers().firstValue("etag").orElse("");
        assertThat(cssEtag).isNotBlank();
        Client.Res css304 = anon.send("GET", "/p/" + signedSeg + "/assets/app.css", null, Map.of("If-None-Match", cssEtag));
        assertThat(css304.status()).isEqualTo(304);

        // 5. 软删除应用后，此前签发仍在有效期内的预览凭证立即失效（404）
        assertThat(c.delete("/api/apps/" + appId).status()).isEqualTo(204);
        assertThat(anon.get("/p/" + signedSeg + "/index.html").status()).isEqualTo(404);
        assertThat(anon.get("/p/" + signedSeg + "/assets/app.css").status()).isEqualTo(404);
    }

    @Test
    void publishedSiteSdkScriptAndStaticAssetCachingAndEtag() throws Exception {
        Client c = client();
        String appId = c.createApp("做一个缓存验证页").path("id").asText();
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode pub = c.ok(c.post("/api/apps/" + appId + "/publish", Map.of()));
        String host = pub.path("siteUrl").asText().replace("http://", "").replace("/", "").replace(":8083", ":" + port);

        // 在当前发布产物里写入一个带 Vite 哈希指纹的资源，验证 public immutable 与 ETag/304
        AppRow appRow = apps.findById(appId).orElseThrow();
        var ver = versions.find(appRow.publishedVersionId()).orElseThrow();
        var build = versions.build(ver.buildId()).orElseThrow();
        store.put(build.publishPrefix() + "/assets/index-AbCd1234.js", "console.log('hashed');".getBytes(StandardCharsets.UTF_8));

        Client visitor = new Client(port);

        // 1. /__zhiye/sdk.js 内存缓存 + ETag + If-None-Match -> 304 + gzip
        Client.Res sdk = visitor.getWithHost("/__zhiye/sdk.js", host);
        assertThat(sdk.status()).isEqualTo(200);
        assertThat(sdk.raw().headers().firstValue("cache-control")).hasValue("public, max-age=300");
        assertThat(sdk.raw().headers().allValues("vary")).contains("Accept-Encoding");
        String sdkEtag = sdk.raw().headers().firstValue("etag").orElse("");
        assertThat(sdkEtag).isNotBlank();

        Client.Res sdk304 = visitor.send("GET", "/__zhiye/sdk.js", null, Map.of("Host", host, "If-None-Match", sdkEtag));
        assertThat(sdk304.status()).isEqualTo(304);

        Client.Res sdkGz = visitor.send("GET", "/__zhiye/sdk.js", null, Map.of("Host", host, "Accept-Encoding", "gzip"));
        assertThat(sdkGz.status()).isEqualTo(200);
        String sdkGzEtag = sdkGz.raw().headers().firstValue("etag").orElse("");
        assertThat(sdkGzEtag).isNotBlank();
        assertThat(visitor.send("GET", "/__zhiye/sdk.js", null,
                Map.of("Host", host, "Accept-Encoding", "gzip", "If-None-Match", sdkGzEtag)).status()).isEqualTo(304);

        // 2. 公开站点 HTML：no-cache；Vite 哈希资源：public immutable + 304；普通静态资源：public max-age=300 + 304
        Client.Res html = visitor.getWithHost("/", host);
        assertThat(html.status()).isEqualTo(200);
        assertThat(html.raw().headers().firstValue("cache-control")).hasValue("no-cache");

        Client.Res hashed = visitor.getWithHost("/assets/index-AbCd1234.js", host);
        assertThat(hashed.status()).isEqualTo(200);
        assertThat(hashed.raw().headers().firstValue("cache-control")).hasValue("public, max-age=31536000, immutable");
        String hashedEtag = hashed.raw().headers().firstValue("etag").orElse("");
        assertThat(hashedEtag).isNotBlank();
        assertThat(visitor.send("GET", "/assets/index-AbCd1234.js", null, Map.of("Host", host, "If-None-Match", hashedEtag)).status())
                .isEqualTo(304);

        Client.Res plainCss = visitor.getWithHost("/assets/app.css", host);
        assertThat(plainCss.status()).isEqualTo(200);
        assertThat(plainCss.raw().headers().firstValue("cache-control")).hasValue("public, max-age=300");
        String plainEtag = plainCss.raw().headers().firstValue("etag").orElse("");
        assertThat(plainEtag).isNotBlank();
        assertThat(visitor.send("GET", "/assets/app.css", null, Map.of("Host", host, "If-None-Match", plainEtag)).status())
                .isEqualTo(304);
    }

    @Test
    void previewGrantAndServiceCryptoFailFastInProdAndK8sProfiles() {
        for (String profile : List.of("prod", "k8s")) {
            MockEnvironment env = new MockEnvironment();
            env.setActiveProfiles(profile);
            assertThatThrownBy(() -> new PreviewGrantService("", env)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> new PreviewGrantService("zhiye-dev-cloud-secret-change-me", env)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> new ServiceCrypto("", env)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> new ServiceCrypto("zhiye-dev-cloud-secret-change-me", env)).isInstanceOf(IllegalStateException.class);

            PreviewGrantService strongGrant = new PreviewGrantService("strong-prod-secret-xyz-123456", env);
            String seg = strongGrant.signSegment("bld_prod123", "member");
            PreviewGrantService.Grant verified = strongGrant.verify(seg);
            assertThat(verified).isNotNull();
            assertThat(verified.buildId()).isEqualTo("bld_prod123");
            assertThat(verified.maxRole()).isEqualTo("member");

            ServiceCrypto strongCrypto = new ServiceCrypto("strong-prod-secret-xyz-123456", env);
            assertThat(strongCrypto.decrypt(strongCrypto.encrypt("hello"))).isEqualTo("hello");
        }

        MockEnvironment devEnv = new MockEnvironment();
        devEnv.setActiveProfiles("dev");
        assertThat(new PreviewGrantService("", devEnv).verify(new PreviewGrantService("", devEnv).signSegment("bld_dev1"))).isNotNull();
        assertThat(new ServiceCrypto("zhiye-dev-cloud-secret-change-me", devEnv).encrypt("ok")).startsWith("v1:");
    }

    @Test
    void viewsBatchHelpersMatchSingleRowOutputs() {
        Client c = client();
        String appId = c.createApp("做一个批量视图验证应用").path("id").asText();
        assertThat(c.waitTask(c.ok(c.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");
        AppRow app = apps.findById(appId).orElseThrow();

        var verRows = versions.listByApp(appId);
        List<Map<String, Object>> batchVersions = views.versions(app, verRows);
        assertThat(batchVersions).hasSize(verRows.size());
        assertThat(batchVersions.get(0).get("id")).isEqualTo(verRows.get(0).id());
        assertThat(String.valueOf(batchVersions.get(0).get("previewUrl"))).contains("/p/");

        var msgRows = messages.list(appId);
        List<Map<String, Object>> batchMsgs = views.messages(msgRows);
        assertThat(batchMsgs).hasSize(msgRows.size());
        for (int i = 0; i < msgRows.size(); i++) {
            assertThat(batchMsgs.get(i)).isEqualTo(views.message(msgRows.get(i)));
        }

        String appId2 = c.createApp("做第二个应用").path("id").asText();
        AppRow app2 = apps.findById(appId2).orElseThrow();
        List<Map<String, Object>> batchSummaries = views.summaries(List.of(app, app2));
        assertThat(batchSummaries).hasSize(2);
        assertThat(batchSummaries.get(0).get("id")).isEqualTo(app.id());
        assertThat(batchSummaries.get(1).get("id")).isEqualTo(app2.id());
    }

    private static JsonNode extractInjectedCloudConfig(String html) {
        Matcher m = Pattern.compile("window.__ZHIYE_CLOUD__=(\\{.*?\\});</script>").matcher(html);
        assertThat(m.find()).as("HTML 应注入 window.__ZHIYE_CLOUD__: " + html).isTrue();
        return Json.read(m.group(1));
    }
}
