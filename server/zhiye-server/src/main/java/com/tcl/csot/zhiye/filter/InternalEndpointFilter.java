package com.tcl.csot.zhiye.filter;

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
 * - 一旦检测到 X-Forwarded-For / X-Forwarded-Host / Forwarded 代理转发头，直接返回 404。
 */
@Component
@Order(2)
public class InternalEndpointFilter extends OncePerRequestFilter {

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return !(uri.equals("/internal") || uri.startsWith("/internal/")
                || uri.equals("/fnapi") || uri.startsWith("/fnapi/")
                || uri.equals("/llm") || uri.startsWith("/llm/"));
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
