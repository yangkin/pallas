package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 生产域名迁移端到端集成测试：
 * 验证 pallas.csot.tcl.com / preview.pallas.csot.tcl.com / *.pallas.csot.tcl.com 全链路路由、
 * SSO 登录回调、预览防 slug=preview 冲突、社区快照 CSP 隔离与登录态发布站点跳转。
 */
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/zhiye_test?currentSchema=ctx_pallasdomain",
        "spring.flyway.schemas=ctx_pallasdomain",
        "zhiye.public-base-url=https://pallas.csot.tcl.com",
        "zhiye.site.preview-base=http://preview.pallas.csot.tcl.com",
        "zhiye.site.build-preview-base=https://pallas.csot.tcl.com",
        "zhiye.site.template-preview-base=https://pallas.csot.tcl.com",
        "zhiye.site.site-scheme=http",
        "zhiye.site.site-host-suffix=pallas.csot.tcl.com",
        "zhiye.auth.mode=sso",
        "zhiye.auth.sso.gateway-url=http://metis.csot.tcl.com",
        "zhiye.auth.sso.redirect-url=https://pallas.csot.tcl.com/access_token",
        "zhiye.auth.sso.secure-cookie=false",
        "zhiye.auth.sso.user-info-url={self}/test-sso/self",
        "zhiye.workspace.max-apps=1000"
})
class PallasDomainRoutingTest extends IntegrationTest {

    private Client login(String who) {
        Client c = new Client(port);
        c.ok(c.send("POST", "/api/auth/sso/callback", Map.of("accessToken", "tok-" + who), Map.of()));
        return c;
    }

    private static String location(Client.Res r) {
        return r.raw().headers().firstValue("Location").orElseThrow();
    }

    private static String csp(Client.Res r) {
        return r.raw().headers().firstValue("Content-Security-Policy").orElse("");
    }

    private static String pathOf(String url) {
        URI u = URI.create(url);
        return u.getRawPath() + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());
    }

    @Test
    void fullPallasDomainRoutingAndSsoFlow() {
        // 1. 平台 SSO 登录入口必须指向 https://pallas.csot.tcl.com/access_token
        Client anon = new Client(port);
        Client.Res ssoLogin = anon.get("/api/auth/sso/login");
        assertThat(ssoLogin.status()).isEqualTo(302);
        assertThat(location(ssoLogin))
                .startsWith("http://metis.csot.tcl.com/oauth/csot/login?")
                .contains("rc=https://pallas.csot.tcl.com/access_token")
                .doesNotContain("zhiye.csot.tcl.com");

        // 2. 创作者登录后生成应用，验证构建预览与双预览域名（主站同源 + preview.pallas.csot.tcl.com）
        Client alice = login("alice");
        JsonNode created = alice.ok(alice.post("/api/apps", Map.of(
                "type", "开发网站", "prompt", "做一个点击计数器", "mode", "快速", "model", "auto", "assetIds", List.of())));
        String appId = created.path("id").asText();
        assertThat(alice.waitTask(created.path("activeTask").path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode gen = alice.ok(alice.post("/api/apps/" + appId + "/generate", Map.of()));
        assertThat(alice.waitTask(gen.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");

        JsonNode app = alice.ok(alice.get("/api/apps/" + appId));
        String previewUrl = app.path("previewUrl").asText();
        assertThat(previewUrl).startsWith("https://pallas.csot.tcl.com/p/");
        assertThat(previewUrl).doesNotContain("zhiye.csot.tcl.com");
        String previewPath = pathOf(previewUrl);

        // 2a. 主站同源 Host: pallas.csot.tcl.com 提供 /p/ 预览且强制 CSP sandbox
        Client.Res mainPreview = anon.getWithHost(previewPath, "pallas.csot.tcl.com");
        assertThat(mainPreview.status()).isEqualTo(200);
        assertThat(mainPreview.body()).contains("data-loc=\"src/App.tsx:");
        assertThat(csp(mainPreview)).contains("sandbox").doesNotContain("allow-same-origin");

        // 2b. preview.pallas.csot.tcl.com 命中 *.pallas.csot.tcl.com 泛域名时不得被误判为 slug=preview 站点
        Client.Res previewHealth = anon.getWithHost("/", "preview.pallas.csot.tcl.com");
        assertThat(previewHealth.status()).isEqualTo(200);
        assertThat(previewHealth.body()).isEqualTo("zhiye site gateway");

        Client.Res subPreview = anon.getWithHost(previewPath, "preview.pallas.csot.tcl.com");
        assertThat(subPreview.status()).isEqualTo(200);
        assertThat(subPreview.body()).contains("data-loc=\"src/App.tsx:");
        assertThat(csp(subPreview)).contains("sandbox").doesNotContain("allow-same-origin");

        // 3. 社区快照 URL 必须落在 https://pallas.csot.tcl.com/t/... 且带 CSP sandbox
        JsonNode tpl = alice.ok(alice.post("/api/templates", Map.of("appId", appId)));
        String tplId = tpl.path("id").asText();
        assertThat(tpl.path("previewUrl").asText()).isEqualTo("https://pallas.csot.tcl.com/t/" + tplId + "/");
        Client.Res tplSnapshot = anon.getWithHost("/t/" + tplId + "/", "pallas.csot.tcl.com");
        assertThat(tplSnapshot.status()).isEqualTo(200);
        assertThat(tplSnapshot.body()).contains("<html");
        assertThat(csp(tplSnapshot)).contains("sandbox").doesNotContain("allow-same-origin");

        // 4. 发布应用：线上地址必须为 http://{slug}.pallas.csot.tcl.com/
        JsonNode published = alice.ok(alice.post("/api/apps/" + appId + "/publish", Map.of()));
        String siteUrl = published.path("siteUrl").asText();
        assertThat(siteUrl)
                .startsWith("http://")
                .endsWith(".pallas.csot.tcl.com/")
                .doesNotContain("zhiye.csot.tcl.com");
        String siteHost = URI.create(siteUrl).getHost();
        assertThat(siteHost).matches("^[a-z0-9][a-z0-9-]{1,62}\\.pallas\\.csot\\.tcl\\.com$");

        Client.Res publicSite = anon.getWithHost("/", siteHost);
        assertThat(publicSite.status()).isEqualTo(200);
        assertThat(publicSite.body()).contains("<html");

        // 同源平台登录入口 /__zhiye/auth/login 必须跳转至主站 https://pallas.csot.tcl.com/api/auth/site/start
        Client.Res authLogin = anon.getWithHost("/__zhiye/auth/login?next=%2Fdashboard", siteHost);
        assertThat(authLogin.status()).isEqualTo(302);
        assertThat(location(authLogin))
                .startsWith("https://pallas.csot.tcl.com/api/auth/site/start?app=" + appId)
                .contains("next=%2Fdashboard")
                .doesNotContain("zhiye.csot.tcl.com");

        // 5. 切换为员工登录：未登录访问 {slug}.pallas.csot.tcl.com 必须跳转 https://pallas.csot.tcl.com/api/auth/site/start，
        //    完成一次换码后在 http://{slug}.pallas.csot.tcl.com/ 种下 host-only 且无 Secure 标记的 zhiye_site Cookie
        alice.ok(alice.send("PUT", "/api/apps/" + appId + "/access", Map.of("level", "login", "members", List.of(), "admins", List.of()), Map.of()));

        Client bob = login("bob");
        Client.Res needLogin = bob.getWithHost("/", siteHost);
        assertThat(needLogin.status()).isEqualTo(302);
        String startUrl = location(needLogin);
        assertThat(startUrl)
                .startsWith("https://pallas.csot.tcl.com/api/auth/site/start?app=" + appId)
                .doesNotContain("zhiye.csot.tcl.com");

        Client.Res toFinish = bob.get(pathOf(startUrl));
        assertThat(toFinish.status()).isEqualTo(302);
        String finishUrl = location(toFinish);
        assertThat(finishUrl).startsWith("http://" + siteHost + "/__zhiye/auth/finish?code=");

        Client.Res finished = bob.getWithHost(pathOf(finishUrl), siteHost);
        assertThat(finished.status()).isEqualTo(302);
        String siteCookie = finished.raw().headers().firstValue("Set-Cookie").orElseThrow();
        assertThat(siteCookie)
                .contains("zhiye_site=")
                .contains("HttpOnly")
                .doesNotContainIgnoringCase("Secure")
                .doesNotContainIgnoringCase("Domain=");

        Client.Res authedSite = bob.getWithHost("/", siteHost);
        assertThat(authedSite.status()).isEqualTo(200);
        assertThat(authedSite.body()).contains("<html");
        assertThat(authedSite.raw().headers().firstValue("cache-control")).hasValue("private, no-cache");

        // 登录保护应用的静态资源绝不能被覆盖为 public 缓存，同时支持 ETag/304
        Client.Res authedCss = bob.getWithHost("/assets/app.css", siteHost);
        assertThat(authedCss.status()).isEqualTo(200);
        assertThat(authedCss.raw().headers().firstValue("cache-control")).hasValue("private, no-cache");
        String authedCssEtag = authedCss.raw().headers().firstValue("etag").orElse("");
        assertThat(authedCssEtag).isNotBlank();
        Client.Res authedCss304 = bob.send("GET", "/assets/app.css", null, Map.of("Host", siteHost, "If-None-Match", authedCssEtag));
        assertThat(authedCss304.status()).isEqualTo(304);
        assertThat(authedCss304.raw().headers().firstValue("cache-control")).hasValue("private, no-cache");
    }

    @Test
    void prodK8sManifestsContainOnlyPallasDomains() throws Exception {
        Path prodDir = Path.of("..", "..", "deploy", "k8s", "overlays", "prod");
        if (!Files.isDirectory(prodDir)) prodDir = Path.of("deploy", "k8s", "overlays", "prod");
        assertThat(prodDir).isDirectory();

        String config = Files.readString(prodDir.resolve("config.yaml"));
        String ingress = Files.readString(prodDir.resolve("ingress-patch.yaml"));
        String upload = Files.readString(prodDir.resolve("upload-ingress.yaml"));

        assertThat(config)
                .contains("ZHIYE_PUBLIC_BASE_URL: https://pallas.csot.tcl.com")
                .contains("ZHIYE_PREVIEW_BASE: http://preview.pallas.csot.tcl.com")
                .contains("ZHIYE_SITE_BUILD_PREVIEW_BASE: https://pallas.csot.tcl.com")
                .contains("ZHIYE_SITE_TEMPLATE_PREVIEW_BASE: https://pallas.csot.tcl.com")
                .contains("ZHIYE_SITE_HOST_SUFFIX: pallas.csot.tcl.com")
                .contains("ZHIYE_SSO_REDIRECT_URL: https://pallas.csot.tcl.com/access_token")
                .doesNotContain("zhiye.csot.tcl.com");

        assertThat(ingress)
                .contains("- pallas.csot.tcl.com")
                .contains("- host: pallas.csot.tcl.com")
                .contains("- host: preview.pallas.csot.tcl.com")
                .contains("- host: \"*.pallas.csot.tcl.com\"")
                .doesNotContain("zhiye.csot.tcl.com");

        assertThat(upload)
                .contains("- pallas.csot.tcl.com")
                .contains("- host: pallas.csot.tcl.com")
                .doesNotContain("zhiye.csot.tcl.com");
    }
}
