package com.tcl.csot.zhiye.filter;

import com.tcl.csot.zhiye.service.auth.AuthService;

import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.util.RequestPaths;
import com.tcl.csot.zhiye.util.RequestPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 统一认证模式下的 /api/** 身份过滤器（排在匿名工作空间过滤器之前）。
 * 免登录模式（默认）下什么也不做。
 * 已登录：把用户的工作空间写入请求属性，匿名过滤器看到后直接放行；
 * 未登录：/api/meta 与 /api/auth/** 放行，其余返回 401。
 */
@Component
@Profile("api")
@Order(5)
public class SsoAuthFilter extends OncePerRequestFilter {
    public static final String ATTR_USER = "zhiye.user";
    static final java.util.regex.Pattern DRAFT_PREVIEW_URI = java.util.regex.Pattern.compile("^/api/tasks/[A-Za-z0-9_-]+/draft-preview(?:/.*)?$");

    static boolean isHealthPath(String uri) {
        return "/api/health".equals(uri) || "/api/health/live".equals(uri) || "/api/health/ready".equals(uri);
    }
    private final AuthService auth;

    private final org.springframework.context.MessageSource messages;

    public SsoAuthFilter(AuthService auth, org.springframework.context.MessageSource messages) { this.auth = auth; this.messages = messages; }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !auth.ssoEnabled() || !RequestPaths.matchesProtectedPrefix(request, "/api");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String uri = RequestPaths.canonicalPathOrNull(req);
        if (uri != null && !RequestPaths.hasObfuscation(req) && isHealthPath(uri)) {
            req.setAttribute(RequestPrincipal.ATTR_WS, "");   // 健康探针免鉴权、不查库、不创建匿名工作空间
            chain.doFilter(req, res);
            return;
        }
        var user = auth.currentUser(req);
        if (user.isPresent()) {
            req.setAttribute(ATTR_USER, user.get());
            req.setAttribute(RequestPrincipal.ATTR_WS, auth.workspaceOf(user.get()));
            chain.doFilter(req, res);
            return;
        }
        // 放行白名单要求归一化路径精确匹配且无矩阵参数/路径混淆，防止 /api/webhooks/../apps 等绕过
        if (uri != null && !RequestPaths.hasObfuscation(req)
                && (uri.equals("/api/meta") || uri.startsWith("/api/auth/") || uri.startsWith("/api/webhooks/")
                || DRAFT_PREVIEW_URI.matcher(uri).matches())) {
            req.setAttribute(RequestPrincipal.ATTR_WS, "");   // 不创建匿名工作空间
            chain.doFilter(req, res);
            return;
        }
        res.setStatus(401);
        res.setContentType("application/json;charset=UTF-8");
        res.getOutputStream().write(Json.write(Map.of("code", "UNAUTHORIZED", "message",
                messages.getMessage("zhiye.error.unauthorized", null, "请先使用公司统一账号登录", req.getLocale().getLanguage().equals("en") ? java.util.Locale.US : java.util.Locale.SIMPLIFIED_CHINESE))).getBytes(StandardCharsets.UTF_8));
    }
}
