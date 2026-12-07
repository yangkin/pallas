package com.tcl.csot.zhiye.filter;

import com.tcl.csot.zhiye.service.site.PageViewRecorder;

import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.entity.SsoUser;
import com.tcl.csot.zhiye.service.cloud.AccessService;
import com.tcl.csot.zhiye.controller.CloudDataController;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.service.cloud.PreviewGrantService;
import com.tcl.csot.zhiye.util.ContentTypes;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.storage.ObjectStore;
import com.tcl.csot.zhiye.repository.VersionRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;

/**
 * 预览与站点网关（profile=site）：
 * - GET /p/{buildId}.{exp}.{roleCode}.{sig}/** → 验签通过后返回对象存储中的预览版（带 data-loc 和编辑桥）
 * - GET /t/{templateId}/** → 织友作品的页面快照（静态，不注入令牌，看不到原应用的数据）
 * - Host 为 {slug}.localhost:8083 → 该应用线上版本的发布版
 */
@Component
@Profile("site")
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class SiteFilter extends OncePerRequestFilter {
    private static final Pattern PREVIEW = Pattern.compile("^/p/([^/]+)(/.*)?$");
    private static final Pattern TEMPLATE = Pattern.compile("^/t/(tpl_[a-z0-9]+)(/.*)?$");
    private static final Pattern HASHED_ASSET = Pattern.compile(
            "^/assets/.*-[A-Za-z0-9_-]{6,}\\.(?:js|css|woff2?|png|svg|webp)$", Pattern.CASE_INSENSITIVE);

    private final ObjectStore store;
    private final VersionRepository versions;
    private final AppRepository apps;
    private final ZhiyeProperties props;
    private final Pattern hostPattern;
    /** 预览域名（previewBase 的 host）：命中发布站点泛域名时也不能当成应用 slug，要走 /p 预览 */
    private final String previewHost;
    private final PageViewRecorder pageViews;
    private final CloudService cloud;
    private final PreviewGrantService previewGrant;
    private final com.tcl.csot.zhiye.service.cloud.AppStorageService appStorage;
    private final org.springframework.jdbc.core.simple.JdbcClient jdbc;
    private final com.tcl.csot.zhiye.service.source.DataSourceService sources;
    private final AccessService access;
    private final com.tcl.csot.zhiye.service.cloud.AppAiService ai;
    private final ConcurrentHashMap<Path, CachedScript> scriptCache = new ConcurrentHashMap<>();
    private com.tcl.csot.zhiye.service.runtime.ServiceProxyHandler serviceProxy;
    private com.tcl.csot.zhiye.service.runtime.ServiceCrypto serviceCrypto;
    private com.tcl.csot.zhiye.service.assistant.AppAssistantConfigService assistantConfigs;
    private com.tcl.csot.zhiye.service.assistant.AppAssistantService appAssistantService;
    private static final Pattern SOURCE = Pattern.compile("^/__zhiye/source/([a-z][a-z0-9_]{1,47})$");

    private record CachedScript(long size, long modified, byte[] raw, byte[] gzip, String rawEtag, String gzipEtag) {}

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setServiceProxy(com.tcl.csot.zhiye.service.runtime.ServiceProxyHandler serviceProxy) {
        this.serviceProxy = serviceProxy;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setServiceCrypto(com.tcl.csot.zhiye.service.runtime.ServiceCrypto serviceCrypto) {
        this.serviceCrypto = serviceCrypto;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAssistantConfigs(com.tcl.csot.zhiye.service.assistant.AppAssistantConfigService assistantConfigs) {
        this.assistantConfigs = assistantConfigs;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAppAssistantService(com.tcl.csot.zhiye.service.assistant.AppAssistantService appAssistantService) {
        this.appAssistantService = appAssistantService;
    }

    public SiteFilter(ObjectStore store, VersionRepository versions, AppRepository apps, ZhiyeProperties props, PageViewRecorder pageViews,
                      CloudService cloud, PreviewGrantService previewGrant, com.tcl.csot.zhiye.service.cloud.AppStorageService appStorage,
                      org.springframework.jdbc.core.simple.JdbcClient jdbc, com.tcl.csot.zhiye.service.source.DataSourceService sources,
                      AccessService access, com.tcl.csot.zhiye.service.cloud.AppAiService ai) {
        this.access = access;
        this.ai = ai;
        this.sources = sources;
        this.cloud = cloud;
        this.previewGrant = previewGrant;
        this.appStorage = appStorage;
        this.jdbc = jdbc;
        this.pageViews = pageViews;
        this.store = store;
        this.versions = versions;
        this.apps = apps;
        this.props = props;
        String suffix = props.site().siteHostSuffix().replaceFirst(":\\d+$", "");
        this.hostPattern = Pattern.compile("^([a-z0-9][a-z0-9-]{1,62})\\." + Pattern.quote(suffix) + "(:\\d+)?$", Pattern.CASE_INSENSITIVE);
        String pb = props.site().previewBase();
        String ph = null;
        if (pb != null && !pb.isBlank()) {
            try { ph = java.net.URI.create(pb.contains("://") ? pb : "http://" + pb).getHost(); } catch (Exception ignored) { }
        }
        this.previewHost = ph == null ? "" : ph.toLowerCase(java.util.Locale.ROOT);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String host = Optional.ofNullable(req.getHeader("Host")).orElse("");
        String rawUri = req.getRequestURI();
        String uri;
        try {
            uri = decodeUriPath(rawUri);
        } catch (IllegalArgumentException badPath) {
            res.sendError(HttpServletResponse.SC_BAD_REQUEST, "请求路径包含非法百分号编码");
            return;
        }
        Matcher h = hostPattern.matcher(host);
        // 预览域名（preview.pallas…）也落在发布站点泛域名 *.pallas… 里：不能当成 slug=preview 的应用站点
        boolean previewDomain = !previewHost.isEmpty() && host.replaceFirst(":\\d+$", "").equalsIgnoreCase(previewHost);
        if (h.matches() && !previewDomain) {
            String slug = h.group(1).toLowerCase();
            // 发布站点同源的平台接口：数据源代理与 SDK（页面里不放令牌）
            if (uri.startsWith("/__zhiye/")) { servePlatform(slug, uri, req, res, chain); return; }
            var found = apps.findBySlug(slug);
            if (found.isPresent() && found.get().isService()) {
                servePublishedService(found.get(), uri, req, res);
                return;
            }
            if (!isRead(req)) { res.sendError(405); return; }
            servePublished(found.orElse(null), uri, req, res);
            return;
        }
        if (rawUri != null && (rawUri.equals("/p") || rawUri.equals("/p/") || rawUri.startsWith("/p;"))) {
            if (!isRead(req)) { res.sendError(405); return; }
            previewUnauthorized(res, "HEAD".equals(req.getMethod()));
            return;
        }
        Matcher p = PREVIEW.matcher(uri);
        if (p.matches()) {
            boolean head = "HEAD".equals(req.getMethod());
            if (!isRead(req)) { res.sendError(405); return; }
            if (hasUnsafePreviewPath(rawUri, uri)) {
                previewUnauthorized(res, head);
                return;
            }
            PreviewGrantService.Grant grant = previewGrant.verify(p.group(1));
            if (grant == null) {
                previewUnauthorized(res, head);
                return;
            }
            String as = req.getParameter("__as");
            String effectiveRole;
            if (as != null && !as.isBlank()) {
                if (!PreviewGrantService.isAllowedEffectiveRole(as, grant.maxRole())) {
                    previewForbidden(res, head);
                    return;
                }
                effectiveRole = as;
            } else {
                effectiveRole = grant.maxRole();
            }
            servePreview(grant, p.group(2) == null ? "/" : p.group(2), req, res, head, effectiveRole);
            return;
        }
        Matcher t = TEMPLATE.matcher(uri);
        if (t.matches()) {
            if (!isRead(req)) { res.sendError(405); return; }
            String prefix = jdbc.sql("select preview_prefix from template where id = ? and preview_prefix is not null").param(t.group(1)).query(String.class).optional().orElse(null);
            if (prefix == null) { notFound(res, "这个作品没有页面预览"); return; }
            res.setHeader("Content-Security-Policy", PREVIEW_SANDBOX);
            serve(prefix, null, t.group(2) == null ? "/" : t.group(2), req, res, "HEAD".equals(req.getMethod()), false, false, null, null);
            return;
        }
        if (uri.equals("/") && !uri.startsWith("/api")) {
            // 站点网关根路径：健康检查
            res.setContentType("text/plain; charset=utf-8");
            res.getWriter().write("zhiye site gateway");
            return;
        }
        chain.doFilter(req, res);
    }

    private static boolean isRead(HttpServletRequest req) { return "GET".equals(req.getMethod()) || "HEAD".equals(req.getMethod()); }

    private static boolean hasUnsafePreviewPath(String rawUri, String decodedUri) {
        if (rawUri != null) {
            String lower = rawUri.toLowerCase(Locale.ROOT);
            if (lower.contains("..") || lower.contains("%2e") || lower.contains(";") || lower.contains("%3b")
                    || lower.contains("\\") || lower.contains("%5c")) {
                return true;
            }
        }
        return decodedUri != null && (decodedUri.contains("..") || decodedUri.contains(";") || decodedUri.contains("\\"));
    }

    /** 同源预览/社区快照也不能读取主站登录态或操作父页面；CSP sandbox 让文档始终处于 opaque origin。 */
    private static final String PREVIEW_SANDBOX = "sandbox allow-scripts allow-forms allow-popups allow-downloads allow-modals";

    private static void applyPreviewSecurityHeaders(HttpServletResponse res) {
        res.setHeader("Cache-Control", "no-store");
        res.setHeader("Content-Security-Policy", PREVIEW_SANDBOX);
        res.setHeader("X-Content-Type-Options", "nosniff");
        res.setHeader("Referrer-Policy", "no-referrer");
        res.setHeader("Access-Control-Allow-Origin", "*");
    }

    private static void previewUnauthorized(HttpServletResponse res, boolean head) throws IOException {
        applyPreviewSecurityHeaders(res);
        res.setHeader("WWW-Authenticate", "Bearer realm=\"zhiye-preview\"");
        res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        res.setContentType("application/json; charset=utf-8");
        if (!head) {
            res.getOutputStream().write(Json.write(Map.of(
                    "code", "PREVIEW_UNAUTHORIZED",
                    "message", "预览凭证无效或已过期，请刷新工作台"
            )).getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void previewForbidden(HttpServletResponse res, boolean head) throws IOException {
        applyPreviewSecurityHeaders(res);
        res.setStatus(HttpServletResponse.SC_FORBIDDEN);
        res.setContentType("application/json; charset=utf-8");
        if (!head) {
            res.getOutputStream().write(Json.write(Map.of(
                    "code", "PREVIEW_ROLE_FORBIDDEN",
                    "message", "无权切换至更高预览身份"
            )).getBytes(StandardCharsets.UTF_8));
        }
    }

    private void servePreview(PreviewGrantService.Grant grant, String path, HttpServletRequest req, HttpServletResponse res,
                              boolean head, String role) throws IOException {
        res.setHeader("Content-Security-Policy", PREVIEW_SANDBOX);
        var build = versions.findActiveBuild(grant.buildId());
        if (build.isEmpty()) {
            applyPreviewSecurityHeaders(res);
            notFound(res, "预览不存在或已过期", "no-store");
            return;
        }
        // grant 显式携带 buildId 与 exp：previewPrefix 的最后一段是 "preview"，不能靠它反推
        serve(build.get().previewPrefix(), grant, path, req, res, head, true, false, null, role);
    }

    private void servePublished(AppRow app, String path, HttpServletRequest req, HttpServletResponse res) throws IOException {
        boolean head = "HEAD".equals(req.getMethod());
        String userAgent = req.getHeader("User-Agent");
        if (app == null || app.publishedVersionId() == null) { notFound(res, "这个站点不存在或已下线"); return; }
        String appId = app.id();
        // 访问级别：员工登录 / 指定人员的应用，严格按已发布线上快照校验（草稿权限修改不影响线上用户）
        AccessService.Access acc = access.getPublished(appId);
        SsoUser user = access.siteUser(appId, req).orElse(null);
        if (acc.needsLogin() && user == null) {
            if (ContentTypes.hasExtension(path) && !path.endsWith(".html")) { res.sendError(401); return; }
            String q = req.getQueryString();
            res.setHeader("Cache-Control", "no-store");
            res.sendRedirect(loginStart(appId, path + (q == null ? "" : "?" + q)));
            return;
        }
        if (!access.canVisit(appId, acc, user)) {
            message(res, 403, "没有访问权限", "这个应用只对指定人员开放，你（" + user.loginName() + "）还不在名单里，请联系应用作者添加。");
            return;
        }
        var v = versions.find(app.publishedVersionId());
        var build = v.flatMap(x -> versions.build(x.buildId()));
        if (build.isEmpty()) { notFound(res, "站点内容缺失"); return; }
        String publishPrefix = build.get().publishPrefix();
        // 延迟注入：仅当实际响应 HTML 文档时才执行云服务/存储/助手/数据源/AI 查询，非 HTML 静态资源零 DB 查询
        Supplier<String> injectSupplier = () -> buildPublishedInject(appId, publishPrefix, acc, user);
        String served = serve(publishPrefix, null, path, req, res, head, false, acc.needsLogin(), injectSupplier, null);
        // 只统计已发布站点的 HTML 文档（不含预览、静态资源、HEAD 和爬虫）
        if (served != null && !head && (served.endsWith(".html") || served.endsWith(".htm")) && !PageViewRecorder.isBot(userAgent))
            pageViews.record(app.id());
    }

    private String buildPublishedInject(String appId, String publishPrefix, AccessService.Access acc, SsoUser user) {
        // 发布站点不放令牌：云数据库、存储、数据源、飞书卡片、应用 AI 助手都走同源 /__zhiye/*，身份来自站点会话
        // 仅当已发布版本自身包含云表（而非仅草稿刚启用云服务）时才向线上注入云表能力标记
        boolean cloudOn = cloud.hasPublishedCloudTables(appId);
        boolean storageOn = appStorage.isOn(appId);
        Map<String, Object> astCfg = assistantClientCfg(appId, false);
        boolean hasRbacMenus = acc != null && acc.rbac() != null && !acc.rbac().menus().isEmpty();
        boolean needSdk = cloudOn || storageOn || user != null || acc.needsLogin() || hasRbacMenus || sources.hasBindings(appId)
                || astCfg != null
                || ai.usesAi(publishPrefix)
                || ai.buildUses(publishPrefix, "zhiye.fn")
                || ai.buildUses(publishPrefix, "zhiye.auth")
                || ai.buildUses(publishPrefix, "zhiye.user")
                || ai.buildUses(publishPrefix, "zhiye.feishu")
                || ai.buildUses(publishPrefix, "zhiye.bitable");
        if (!needSdk) return null;
        Map<String, Object> cfg = siteConfig(appId, cloudOn, access.userViewPublished(appId, user));
        cfg.put("storage", storageOn);
        if (astCfg != null) cfg.put("assistant", astCfg);
        return "<script>window.__ZHIYE_CLOUD__=" + safeInlineJson(cfg) + ";</script>"
                + "<script src=\"/__zhiye/sdk.js\"></script>"
                + (astCfg != null ? "<script src=\"/__zhiye/assistant.js\" defer></script>" : "");
    }

    /** 发布态 / 工作台隔离域预览态单体后端应用代理：支持全部 HTTP 方法、华星 SSO 鉴权与身份头透传、闲置自动唤醒与 PV 统计。 */
    private void servePublishedService(AppRow app, String path, HttpServletRequest req, HttpServletResponse res) throws IOException {
        if (serviceProxy == null) { message(res, 503, "单体服务网关未启用", "当前环境未启用单体应用托管服务。"); return; }
        String appId = app.id();
        boolean previewAuthorized = isAuthorizedServicePreview(appId, req, res);
        if (!previewAuthorized && app.publishedVersionId() == null) { notFound(res, "这个站点不存在或已下线"); return; }
        SsoUser user = access.siteUser(appId, req).orElse(null);
        if (!previewAuthorized) {
            AccessService.Access acc = access.getPublished(appId);
            if (acc.needsLogin() && user == null) {
                boolean apiLike = path.startsWith("/api/") || !"GET".equalsIgnoreCase(req.getMethod())
                        || (ContentTypes.hasExtension(path) && !path.endsWith(".html"));
                if (apiLike) { res.sendError(401); return; }
                String q = req.getQueryString();
                res.setHeader("Cache-Control", "no-store");
                res.sendRedirect(loginStart(appId, path + (q == null ? "" : "?" + q)));
                return;
            }
            if (!access.canVisit(appId, acc, user)) {
                message(res, 403, "没有访问权限", "这个应用只对指定人员开放，你（" + user.loginName() + "）还不在名单里，请联系应用作者添加。");
                return;
            }
        }
        boolean isAdmin = previewAuthorized || (user != null && access.isAdminPublished(appId, user));
        // 若全栈应用开启了「应用 AI 助手」，在 HTML 响应里无侵入热注入悬浮助手脚本（预览走 api 令牌，发布走同源 /__zhiye）
        String assistantHeadHtml = serviceAssistantHeadHtml(appId, user, previewAuthorized);
        // 仅当携带合法作者预览令牌（previewAuthorized）时切到预览槽位；普通访客（含被外站 iframe 嵌入）严格访问线上已发布槽位
        String ct = serviceProxy.proxy(app, path, req, res, user, isAdmin, previewAuthorized, assistantHeadHtml);
        if (!previewAuthorized && "GET".equalsIgnoreCase(req.getMethod()) && ct != null && ct.toLowerCase().contains("text/html")
                && !PageViewRecorder.isBot(req.getHeader("User-Agent"))) {
            pageViews.record(appId);
        }
    }

    private boolean isAuthorizedServicePreview(String appId, HttpServletRequest req, HttpServletResponse res) {
        if (serviceCrypto == null) return false;
        // 严禁调用 req.getParameter()，否则 Tomcat 会消费 application/x-www-form-urlencoded 的 POST 请求体
        String qToken = queryParam(req.getQueryString(), "_zhiye_preview");
        if (qToken != null && serviceCrypto.verifyPreviewToken(appId, qToken)) {
            String sameSite = req.isSecure() ? "SameSite=None; Secure" : "SameSite=Lax";
            res.addHeader("Set-Cookie", "zhiye_svc_preview=" + qToken + "; Path=/; HttpOnly; " + sameSite);
            req.setAttribute("zhiye.preview.token", qToken);
            return true;
        }
        String hdrToken = req.getHeader("X-Zhiye-Preview");
        if (hdrToken != null && !hdrToken.isBlank() && serviceCrypto.verifyPreviewToken(appId, hdrToken.trim())) {
            req.setAttribute("zhiye.preview.token", hdrToken.trim());
            return true;
        }
        jakarta.servlet.http.Cookie[] cookies = req.getCookies();
        if (cookies != null) {
            for (jakarta.servlet.http.Cookie c : cookies) {
                if ("zhiye_svc_preview".equals(c.getName()) && serviceCrypto.verifyPreviewToken(appId, c.getValue())) {
                    req.setAttribute("zhiye.preview.token", c.getValue());
                    return true;
                }
            }
        }
        // HTTP 本地开发下（localhost:8080 嵌入 *.localhost:8083 iframe），Chrome 可能拦截 SameSite=Lax 子资源 Cookie；
        // 校验同源 Referer 中的已签名 _zhiye_preview 令牌，确保 iframe 内 JS/CSS/API 100% 正常加载
        String referer = req.getHeader("Referer");
        if (referer != null && !referer.isBlank()) {
            try {
                java.net.URI refUri = java.net.URI.create(referer);
                String reqHost = Optional.ofNullable(req.getHeader("Host")).orElse("").toLowerCase(java.util.Locale.ROOT);
                String refHost = (refUri.getHost() == null ? "" : refUri.getHost().toLowerCase(java.util.Locale.ROOT))
                        + (refUri.getPort() > 0 ? ":" + refUri.getPort() : "");
                if (!reqHost.isEmpty() && reqHost.equals(refHost)) {
                    String refToken = queryParam(refUri.getRawQuery(), "_zhiye_preview");
                    if (refToken != null && serviceCrypto.verifyPreviewToken(appId, refToken)) {
                        req.setAttribute("zhiye.preview.token", refToken);
                        return true;
                    }
                }
            } catch (Exception ignored) {}
        }
        return false;
    }

    private static String queryParam(String queryString, String key) {
        if (queryString == null || queryString.isEmpty()) return null;
        for (String pair : queryString.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            if (key.equals(k)) {
                String rawVal = eq < 0 ? "" : pair.substring(eq + 1);
                try {
                    return URLDecoder.decode(rawVal, StandardCharsets.UTF_8);
                } catch (IllegalArgumentException badEscape) {
                    return null;
                }
            }
        }
        return null;
    }

    private static Map<String, Object> siteConfig(String appId, boolean cloudOn, Map<String, Object> user) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("appId", appId);
        m.put("api", "/__zhiye");
        m.put("source", "/__zhiye/source");
        m.put("site", true);
        m.put("cloud", cloudOn);
        m.put("user", user);
        return m;
    }

    /** 平台（api 域）上的站点登录入口：已登录平台直接回来，否则先走统一认证 */
    private String loginStart(String appId, String next) {
        return props.publicBaseUrl().replaceAll("/+$", "") + "/api/auth/site/start?app=" + enc(appId) + "&next=" + enc(next);
    }

    private static String enc(String s) { return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8); }

    /** 只允许站内相对路径，防止开放重定向 */
    static String safeNext(String next) {
        if (next == null || !next.startsWith("/") || next.startsWith("//") || next.contains("\\") || next.startsWith("/__zhiye/")) return "/";
        return next;
    }

    /** 返回实际提供的文件（相对路径），404 时返回 null。injectSupplier：发布页 HTML 延迟注入脚本；role：预览页的模拟身份 */
    private String serve(String prefix, PreviewGrantService.Grant grant, String path, HttpServletRequest req, HttpServletResponse res,
                         boolean head, boolean preview, boolean privateCache, Supplier<String> injectSupplier, String role) throws IOException {
        String rel = path.replaceFirst("^/+", "");
        if (rel.contains("..")) { notFound(res, "页面不存在"); return null; }
        if (rel.isEmpty() || rel.endsWith("/")) rel = rel + "index.html";
        boolean html = rel.endsWith(".html") || rel.endsWith(".htm");
        String key = prefix + "/" + rel;
        if (!html && req != null) {
            String etag = keyEtag(key);
            if (matchesIfNoneMatch(req.getHeader("If-None-Match"), etag) && store.exists(key)) {
                applyServeHeaders(res, rel, false, preview, privateCache);
                res.setHeader("ETag", etag);
                res.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
                return rel;
            }
        }
        Optional<InputStream> in = store.get(key);
        if (in.isEmpty() && !ContentTypes.hasExtension(rel)) {
            rel = "index.html"; // 单页应用回退
            html = true;
            key = prefix + "/" + rel;
            in = store.get(key);
        }
        if (in.isEmpty()) { notFound(res, "页面不存在", preview ? "no-store" : "no-cache"); return null; }
        res.setStatus(200);
        res.setContentType(ContentTypes.of(rel));
        applyServeHeaders(res, rel, html, preview, privateCache);
        if (!html) {
            res.setHeader("ETag", keyEtag(key));
        }
        // 预览页注入云服务令牌与 SDK：只在预览里，发布的站点不注入（令牌有时效）
        if (html && preview && grant != null) {
            byte[] body;
            try (InputStream s = in.get()) { body = head ? new byte[0] : s.readAllBytes(); }
            if (!head) res.getOutputStream().write(withCloud(grant, prefix, body, role));
            return rel;
        }
        if (html && injectSupplier != null) {
            byte[] body;
            try (InputStream s = in.get()) { body = head ? new byte[0] : s.readAllBytes(); }
            if (!head) {
                String inject = injectSupplier.get();
                res.getOutputStream().write(inject != null ? inject(body, inject) : body);
            }
            return rel;
        }
        try (InputStream s = in.get()) {
            if (!head) s.transferTo(res.getOutputStream());
        }
        return rel;
    }

    private static void applyServeHeaders(HttpServletResponse res, String rel, boolean html, boolean preview, boolean privateCache) {
        if (preview) {
            res.setHeader("Cache-Control", html ? "private, no-store" : "private, max-age=31536000, immutable");
        } else if (privateCache) {
            // 员工登录/指定人员站点严禁被公开缓存：HTML 与静态资源均保持 private, no-cache
            res.setHeader("Cache-Control", "private, no-cache");
        } else if (html) {
            res.setHeader("Cache-Control", "no-cache");
        } else if (HASHED_ASSET.matcher("/" + rel).matches()) {
            res.setHeader("Cache-Control", "public, max-age=31536000, immutable");
        } else {
            res.setHeader("Cache-Control", "public, max-age=300");
        }
        res.setHeader("X-Content-Type-Options", "nosniff");
        res.setHeader("Referrer-Policy", "no-referrer");
        // 工作台用 sandbox iframe（无 allow-same-origin）加载预览，页面来源是 null；
        // Vite 产物的 <script type="module" crossorigin> 需要 CORS 才能执行。内容是公开静态文件，不带凭据。
        res.setHeader("Access-Control-Allow-Origin", "*");
    }

    /** 预览页：注入应用令牌和一份极小的云服务 SDK（db + storage），令牌有效期不超过预览凭证剩余时间 */
    private byte[] withCloud(PreviewGrantService.Grant grant, String prefix, byte[] body, String role) {
        if (grant == null || grant.buildId() == null) return body;
        String buildId = grant.buildId();
        // 注意：不能用 query(...).stream()——那个 Stream 不关闭会一直占着连接，预览请求一多就把池子耗干
        // 构建按应用隔离：只认 build.app_id，旧数据里共用的构建不注入（避免拿到别的应用的令牌）
        String appId = versions.buildApp(buildId).orElse(null);
        if (appId == null) return body;
        boolean enabled = jdbc.sql("select count(*) from app_cloud where app_id = ? and status = 'on'")
                .params(appId).query(Long.class).single() > 0;
        boolean storageOn = appStorage.isOn(appId);
        Map<String, Object> astCfg = assistantClientCfg(appId, true);
        var acc = access.get(appId);
        boolean hasRbacMenus = acc != null && acc.rbac() != null && !acc.rbac().menus().isEmpty();
        if (!enabled && !storageOn && astCfg == null && !hasRbacMenus && !sources.hasBindings(appId) && !ai.usesAi(prefix) && !ai.buildUses(prefix, "zhiye.fn") && !ai.buildUses(prefix, "zhiye.feishu") && !ai.buildUses(prefix, "zhiye.bitable") && !ai.buildUses(prefix, "zhiye.auth") && !ai.buildUses(prefix, "zhiye.user")) return body;
        // publicBaseUrl 结尾可能有斜杠，统一去掉；预览页在站点域，/cloud/* 在 api 域，必须用绝对地址
        String base = props.publicBaseUrl().replaceAll("/+$", "");
        long ttl = Math.min(1800L, Math.max(1L, grant.exp() - Instant.now().getEpochSecond()));
        // /cloud/sdk.js 在加载时读取 window.__ZHIYE_CLOUD__，所以配置脚本必须排在它前面
        Map<String, Object> cfg = new java.util.LinkedHashMap<>();
        cfg.put("appId", appId);
        cfg.put("api", base + "/cloud/" + appId);
        cfg.put("token", cloud.mint(appId, ttl, role));
        cfg.put("cloud", enabled);
        cfg.put("storage", storageOn);
        cfg.put("preview", role);
        var who = access.previewWho(appId, role);
        cfg.put("user", who.view());
        if (astCfg != null) cfg.put("assistant", astCfg);
        String script = "<script>window.__ZHIYE_CLOUD__=" + safeInlineJson(cfg) + ";</script>"
                + "<script src=\"" + base + "/cloud/sdk.js\"></script>"
                + (astCfg != null ? "<script src=\"" + base + "/cloud/assistant.js\" defer></script>" : "");
        return inject(body, script);
    }

    private Map<String, Object> assistantClientCfg(String appId, boolean fresh) {
        if (assistantConfigs == null) return null;
        var cfg = fresh ? assistantConfigs.runtimeConfigFresh(appId) : assistantConfigs.runtimeConfig(appId);
        if (!cfg.enabled()) return null;
        boolean hasFeishu = appAssistantService != null && appAssistantService.hasFeishuPushTarget(appId, cfg);
        return cfg.clientView(hasFeishu);
    }

    private String serviceAssistantHeadHtml(String appId, SsoUser user, boolean previewAuthorized) {
        Map<String, Object> astCfg = assistantClientCfg(appId, previewAuthorized);
        if (astCfg == null) return null;
        boolean cloudOn = cloud.isOn(appId);
        if (previewAuthorized) {
            String base = props.publicBaseUrl().replaceAll("/+$", "");
            Map<String, Object> cfg = new java.util.LinkedHashMap<>();
            cfg.put("appId", appId);
            cfg.put("api", base + "/cloud/" + appId);
            cfg.put("token", cloud.mint(appId, 1800, "admin"));
            cfg.put("cloud", cloudOn);
            cfg.put("preview", "admin");
            cfg.put("user", access.previewWho(appId, "admin").view());
            cfg.put("assistant", astCfg);
            return "<script>window.__ZHIYE_CLOUD__=" + safeInlineJson(cfg) + ";</script>"
                    + "<script src=\"" + base + "/cloud/sdk.js\"></script>"
                    + "<script src=\"" + base + "/cloud/assistant.js\" defer></script>";
        }
        Map<String, Object> cfg = siteConfig(appId, cloudOn, access.userViewPublished(appId, user));
        cfg.put("assistant", astCfg);
        return "<script>window.__ZHIYE_CLOUD__=" + safeInlineJson(cfg) + ";</script>"
                + "<script src=\"/__zhiye/sdk.js\"></script>"
                + "<script src=\"/__zhiye/assistant.js\" defer></script>";
    }

    /** 供内联 <script> 标签安全输出 JSON：转义 <、> 与行分隔符，防止 </script> 闭合造成存储型 XSS。 */
    public static String safeInlineJson(Object obj) {
        return Json.write(obj)
                .replace("<", "\\u003c")
                .replace(">", "\\u003e")
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029");
    }

    /** 按 RFC 3986 解码 URL 路径：保留 '+' 原义，只解码合法 %XX 字节序列，遇到非法百分号抛出 IllegalArgumentException。 */
    public static String decodeUriPath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty() || rawPath.indexOf('%') < 0) return rawPath == null ? "" : rawPath;
        int n = rawPath.length();
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream(n);
        for (int i = 0; i < n; i++) {
            char c = rawPath.charAt(i);
            if (c == '%') {
                if (i + 2 >= n) throw new IllegalArgumentException("Incomplete percent escape in path");
                int hi = Character.digit(rawPath.charAt(i + 1), 16);
                int lo = Character.digit(rawPath.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) throw new IllegalArgumentException("Invalid hex escape in path");
                buf.write((hi << 4) | lo);
                i += 2;
            } else {
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                buf.write(utf8, 0, utf8.length);
            }
        }
        return buf.toString(StandardCharsets.UTF_8);
    }

    private static byte[] inject(byte[] body, String script) {
        String html = new String(body, StandardCharsets.UTF_8);
        int idx = html.toLowerCase().indexOf("</head>");
        if (idx < 0) return body;
        return (html.substring(0, idx) + script + html.substring(idx)).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 发布站点的 /__zhiye/*：
     * - GET sdk.js
     * - auth/login、auth/finish（统一登录回来换站点会话）、auth/logout
     * - source/{key}、me、db/**、storage/**：核对访问级别和会话后交给 CloudDataController（身份放在请求属性里）
     */
    private void servePlatform(String slug, String uri, HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        res.setHeader("Cache-Control", "no-store");
        res.setHeader("X-Content-Type-Options", "nosniff");
        if ((uri.equals("/__zhiye/sdk.js") || uri.equals("/__zhiye/assistant.js")) && isRead(req)) {
            String fileName = uri.endsWith("assistant.js") ? "cloud/assistant.js" : "cloud/sdk.js";
            Path f = props.webDistPath().resolve(fileName);
            if (!Files.isRegularFile(f)) { scriptCache.remove(f); res.sendError(404); return; }
            CachedScript cached = loadCachedScript(f);
            boolean useGzip = cached.gzip().length < cached.raw().length && acceptsGzip(req.getHeader("Accept-Encoding"));
            String etag = useGzip ? cached.gzipEtag() : cached.rawEtag();
            res.setHeader("Cache-Control", "public, max-age=300");
            res.setHeader("ETag", etag);
            res.setHeader("Vary", "Accept-Encoding");
            if (matchesIfNoneMatch(req.getHeader("If-None-Match"), etag)) {
                res.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
                return;
            }
            byte[] body = useGzip ? cached.gzip() : cached.raw();
            res.setContentType("text/javascript; charset=utf-8");
            if (useGzip) res.setHeader("Content-Encoding", "gzip");
            res.setContentLength(body.length);
            if (!"HEAD".equals(req.getMethod())) res.getOutputStream().write(body);
            return;
        }
        Optional<AppRow> app = apps.findBySlug(slug).filter(a -> a.publishedVersionId() != null);
        try {
            if (app.isEmpty()) throw com.tcl.csot.zhiye.exception.ApiException.notFound("站点");
            String appId = app.get().id();
            switch (uri) {
                case "/__zhiye/auth/login" -> { res.sendRedirect(loginStart(appId, safeNext(req.getParameter("next")))); return; }
                case "/__zhiye/auth/finish" -> {
                    var r = access.redeemCode(appId, req.getParameter("code"));
                    if (r.isEmpty()) { message(res, 400, "登录没有完成", "登录链接已失效，请回到应用首页重新打开。"); return; }
                    res.addHeader("Set-Cookie", access.siteCookie(access.createSession(appId, r.get().userId()), java.time.Duration.ofDays(AccessService.SESSION_DAYS)));
                    res.sendRedirect(safeNext(r.get().next()));
                    return;
                }
                case "/__zhiye/auth/logout" -> {
                    if (req.getCookies() != null) for (var c : req.getCookies())
                        if (AccessService.SITE_COOKIE.equals(c.getName())) access.deleteSession(c.getValue());
                    res.addHeader("Set-Cookie", access.siteCookie("", java.time.Duration.ZERO));
                    res.sendRedirect("/");
                    return;
                }
                default -> { }
            }
            AccessService.Access acc = access.getPublished(appId);
            SsoUser user = access.siteUser(appId, req).orElse(null);
            if (acc.needsLogin() && user == null)
                throw new com.tcl.csot.zhiye.exception.ApiException(org.springframework.http.HttpStatus.UNAUTHORIZED, "LOGIN_REQUIRED", "登录已过期，请刷新页面重新登录");
            if (!access.canVisit(appId, acc, user)) throw new com.tcl.csot.zhiye.exception.ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "FORBIDDEN", "你没有访问这个应用的权限");
            // 写操作只接受带自定义头的请求：别的网站跨域发不出来（需要预检，这里不响应预检），cookie 也就不会被冒用
            if (!isRead(req) && req.getHeader("X-Zhiye-Request") == null)
                throw com.tcl.csot.zhiye.exception.ApiException.validation("请通过 window.zhiye 调用");
            Matcher m = SOURCE.matcher(uri);
            if (m.matches()) {
                if (!"POST".equals(req.getMethod())) throw com.tcl.csot.zhiye.exception.ApiException.notFound("接口");
                String ct = Optional.ofNullable(req.getContentType()).orElse("");
                if (!ct.toLowerCase().startsWith("application/json"))
                    throw com.tcl.csot.zhiye.exception.ApiException.validation("请用 application/json 提交参数");
                byte[] body = req.getInputStream().readNBytes(64 * 1024 + 1);
                if (body.length > 64 * 1024) throw com.tcl.csot.zhiye.exception.ApiException.validation("参数太大");
                var json = body.length == 0 ? null : Json.M.readTree(body);
                var out = sources.query(appId, m.group(1), json == null ? null : json.get("params"), "site", user == null ? null : user.loginName());
                res.setStatus(200);
                res.setContentType("application/json; charset=utf-8");
                res.getOutputStream().write(Json.write(out).getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (uri.equals("/__zhiye/ai/chat")) {
                // 只有构建产物里确实调用了 zhiye.ai 的应用才开放，避免任何发布站点都能被拿来白用模型
                String pp = versions.find(app.get().publishedVersionId()).flatMap(x -> versions.build(x.buildId())).map(b -> b.publishPrefix()).orElse(null);
                if (!ai.usesAi(pp)) throw new com.tcl.csot.zhiye.exception.ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "AI_NOT_USED", "这个应用没有用到应用内 AI");
            } else if (uri.equals("/__zhiye/assistant/chat") || uri.equals("/__zhiye/assistant/stop") || uri.equals("/__zhiye/assistant/push-feishu")) {
                if (!"POST".equals(req.getMethod())) throw com.tcl.csot.zhiye.exception.ApiException.notFound("接口");
                if (assistantConfigs == null || !assistantConfigs.isEnabled(appId)) {
                    throw new com.tcl.csot.zhiye.exception.ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "ASSISTANT_DISABLED", "该应用未开启 AI 助手");
                }
            } else if (uri.equals("/__zhiye/feishu/send-card")) {
                if (!"POST".equals(req.getMethod())) throw com.tcl.csot.zhiye.exception.ApiException.notFound("接口");
                String pp = versions.find(app.get().publishedVersionId()).flatMap(x -> versions.build(x.buildId())).map(b -> b.publishPrefix()).orElse(null);
                if (!ai.buildUses(pp, "zhiye.feishu")) throw new com.tcl.csot.zhiye.exception.ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "FEISHU_NOT_USED", "这个应用没有接入飞书卡片推送");
            } else if (uri.equals("/__zhiye/feishu/bitable/list") || uri.equals("/__zhiye/feishu/bitable/create") || uri.equals("/__zhiye/feishu/bitable/update")) {
                if (!"POST".equals(req.getMethod())) throw com.tcl.csot.zhiye.exception.ApiException.notFound("接口");
                String pp = versions.find(app.get().publishedVersionId()).flatMap(x -> versions.build(x.buildId())).map(b -> b.publishPrefix()).orElse(null);
                if (!ai.buildUses(pp, "zhiye.bitable")) throw new com.tcl.csot.zhiye.exception.ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "BITABLE_NOT_USED", "这个应用没有接入飞书多维表格");
            } else if (uri.startsWith("/__zhiye/fn/")) {
                if (!"POST".equals(req.getMethod())) throw com.tcl.csot.zhiye.exception.ApiException.notFound("接口");
            } else if (!(uri.equals("/__zhiye/me") || uri.startsWith("/__zhiye/db/") || uri.equals("/__zhiye/storage") || uri.startsWith("/__zhiye/storage/")))
                throw com.tcl.csot.zhiye.exception.ApiException.notFound("接口");
            req.setAttribute(CloudDataController.ATTR_APP, appId);
            req.setAttribute(CloudDataController.ATTR_WHO, access.whoPublished(appId, user));
            req.setAttribute(com.tcl.csot.zhiye.controller.AppAssistantController.ATTR_USER, user);
            chain.doFilter(req, res);
        } catch (com.tcl.csot.zhiye.exception.ApiException e) {
            json(res, e.status().value(), Map.of("code", e.code(), "message", e.getMessage()));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            json(res, 400, Map.of("code", "VALIDATION", "message", "参数不是合法的 JSON"));
        }
    }

    private static void json(HttpServletResponse res, int status, Object body) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json; charset=utf-8");
        res.getOutputStream().write(Json.write(body).getBytes(StandardCharsets.UTF_8));
    }

    private void message(HttpServletResponse res, int status, String title, String text) throws IOException {
        res.setStatus(status);
        res.setContentType("text/html; charset=utf-8");
        res.setHeader("Cache-Control", "no-store");
        res.getOutputStream().write(("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><title>" + title + "</title>"
                + "<style>body{font-family:system-ui;display:grid;place-items:center;min-height:90vh;color:#3b3550;background:#f7f5fc}"
                + "h1{font-size:22px;margin:0 0 8px}p{color:#8a84a3;max-width:420px;line-height:1.6}a{color:#6d4aff}</style></head><body><div><h1>" + title
                + "</h1><p>" + org.springframework.web.util.HtmlUtils.htmlEscape(text) + "</p><p><a href=\"/__zhiye/auth/logout\">换个账号</a></p></div></body></html>")
                .getBytes(StandardCharsets.UTF_8));
    }

    private CachedScript loadCachedScript(Path path) throws IOException {
        try {
            return scriptCache.compute(path, (p, old) -> {
                try {
                    long size = Files.size(p);
                    long modified = Files.getLastModifiedTime(p).toMillis();
                    if (old != null && old.size() == size && old.modified() == modified) return old;
                    byte[] raw = Files.readAllBytes(p);
                    byte[] gzip = gzipBytes(raw);
                    String hex = shortSha256(raw);
                    return new CachedScript(size, modified, raw, gzip, "\"" + hex + "\"", "\"" + hex + "-gz\"");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private static byte[] gzipBytes(byte[] raw) throws IOException {
        if (raw.length < 1024) return raw;
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, raw.length / 3));
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) { gz.write(raw); }
        return out.toByteArray();
    }

    private static boolean acceptsGzip(String header) {
        if (header == null) return false;
        for (String part : header.toLowerCase(Locale.ROOT).split(",")) {
            String coding = part.trim();
            if ((coding.startsWith("gzip") || coding.startsWith("*")) && !coding.contains("q=0")) return true;
        }
        return false;
    }

    private static String keyEtag(String key) {
        return "\"" + shortSha256(key.getBytes(StandardCharsets.UTF_8)) + "\"";
    }

    private static String shortSha256(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean matchesIfNoneMatch(String header, String etag) {
        if (header == null || header.isBlank() || etag == null) return false;
        String target = stripWeak(etag);
        for (String part : header.split(",")) {
            String token = part.trim();
            if ("*".equals(token)) return true;
            if (target.equals(stripWeak(token))) return true;
        }
        return false;
    }

    private static String stripWeak(String tag) {
        String t = tag.trim();
        return (t.startsWith("W/") || t.startsWith("w/")) ? t.substring(2).trim() : t;
    }

    private void notFound(HttpServletResponse res, String message) throws IOException {
        notFound(res, message, "no-cache");
    }

    private void notFound(HttpServletResponse res, String message, String cacheControl) throws IOException {
        res.setStatus(404);
        res.setContentType("text/html; charset=utf-8");
        res.setHeader("Cache-Control", cacheControl);
        res.getOutputStream().write(("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><title>页面不存在</title>"
                + "<style>body{font-family:system-ui;display:grid;place-items:center;min-height:90vh;color:#3b3550;background:#f7f5fc}"
                + "h1{font-size:28px;margin:0 0 8px}p{color:#8a84a3}</style></head><body><div><h1>404</h1><p>" + message
                + "</p></div></body></html>").getBytes(StandardCharsets.UTF_8));
    }
}
