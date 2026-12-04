package com.tcl.csot.zhiye.filter;

import com.tcl.csot.zhiye.util.RequestPaths;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 内部控制面与云函数回调防外泄守卫（纵深防御，同时在 api 与 site Profile 生效）：
 * - /internal/**、/fnapi/** 与 /llm/** 仅限集群内部 Pod 直连或本机回环调用，绝不允许经由公网/内网反向代理（Ingress/Traefik/Nginx）转发进入；
 * - 使用归一化路径（解码百分号、去除矩阵参数 ;x=1、折叠点段）并交叉比对 servletPath，彻底封堵 /%69nternal、/internal;x=1 等绕过；
 * - 一旦检测到 X-Forwarded-For / X-Forwarded-Host / Forwarded 代理转发头，直接返回 404。
 */
@Component
@Order(2)
public class InternalEndpointFilter extends OncePerRequestFilter {

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !RequestPaths.matchesProtectedPrefix(request, "/internal", "/fnapi", "/llm");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        if (hasProxyForwardHeader(req)) {
            res.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        chain.doFilter(req, res);
    }

    private static boolean hasProxyForwardHeader(HttpServletRequest req) {
        return nonBlank(req.getHeader("X-Forwarded-For"))
                || nonBlank(req.getHeader("X-Forwarded-Host"))
                || nonBlank(req.getHeader("Forwarded"));
    }

    private static boolean nonBlank(String v) {
        return v != null && !v.isBlank();
    }
}
