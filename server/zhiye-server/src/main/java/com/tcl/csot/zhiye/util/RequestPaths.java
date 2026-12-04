package com.tcl.csot.zhiye.util;

import com.tcl.csot.zhiye.filter.SiteFilter;
import jakarta.servlet.http.HttpServletRequest;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;

/**
 * 统一请求路径归一化工具，消除 Tomcat 原始 {@code getRequestURI()} 与 Spring MVC 路径匹配之间的差异：
 * - 去除每段中的矩阵参数（如 {@code /internal;x=1/foo} → {@code /internal/foo}）
 * - 安全解码百分号编码（如 {@code /%69nternal/foo} → {@code /internal/foo}，非法转义抛 {@link IllegalArgumentException}）
 * - 折叠重复斜杠并解析 {@code .} / {@code ..}
 */
public final class RequestPaths {
    private RequestPaths() {}

    /**
     * 将原始路径归一化为规范路径（以 {@code /} 开头，解码 %XX、去除矩阵参数并折叠点段）。
     * 若包含非法百分号编码，抛出 {@link IllegalArgumentException}。
     */
    public static String canonicalize(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) return "/";
        // 先去除每段的矩阵参数（;...），避免 %3B 与未编码 ; 干扰前缀判断
        String decoded = SiteFilter.decodeUriPath(rawPath);
        String[] parts = decoded.split("/", -1);
        Deque<String> stack = new ArrayDeque<>();
        for (String part : parts) {
            int semi = part.indexOf(';');
            String seg = semi >= 0 ? part.substring(0, semi) : part;
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) {
                if (!stack.isEmpty()) stack.removeLast();
                continue;
            }
            stack.addLast(seg);
        }
        if (stack.isEmpty()) return "/";
        StringBuilder sb = new StringBuilder();
        for (String seg : stack) sb.append('/').append(seg);
        if (decoded.endsWith("/") && sb.length() > 1) sb.append('/');
        return sb.toString();
    }

    /** 归一化当前请求的完整路径（去掉 contextPath，如果有）。 */
    public static String canonicalPath(HttpServletRequest req) {
        String raw = req.getRequestURI();
        String ctx = req.getContextPath();
        if (ctx != null && !ctx.isEmpty() && raw != null && raw.startsWith(ctx)) {
            raw = raw.substring(ctx.length());
        }
        return canonicalize(raw);
    }

    /** 容错版归一化路径：若原始 URI 存在非法 % 转义，则尝试回退至 servletPath，仍失败返回 null。 */
    public static String canonicalPathOrNull(HttpServletRequest req) {
        try {
            return canonicalPath(req);
        } catch (IllegalArgumentException badEscape) {
            String sp = req.getServletPath();
            if (sp != null && !sp.isEmpty()) {
                try { return canonicalize(sp); } catch (IllegalArgumentException ignored) {}
            }
            return null;
        }
    }

    /** 判断路径是否精确等于前缀或位于其子路径下（大小写不敏感，用于安全防护）。 */
    public static boolean hasPrefixIgnoreCase(String path, String prefix) {
        if (path == null || prefix == null) return false;
        String p = path.toLowerCase(Locale.ROOT);
        String pre = prefix.toLowerCase(Locale.ROOT);
        return p.equals(pre) || p.startsWith(pre + "/");
    }

    /** 校验请求是否命中受保护前缀（同时检查归一化 requestURI 与 servletPath，防止任何编码/矩阵参数绕过）。 */
    public static boolean matchesProtectedPrefix(HttpServletRequest req, String... prefixes) {
        String canon = canonicalPathOrNull(req);
        String sp = req.getServletPath();
        String spCanon = null;
        if (sp != null && !sp.isEmpty()) {
            try { spCanon = canonicalize(sp); } catch (IllegalArgumentException ignored) { spCanon = sp; }
        }
        for (String pre : prefixes) {
            if (hasPrefixIgnoreCase(canon, pre) || hasPrefixIgnoreCase(spCanon, pre)) {
                return true;
            }
        }
        return false;
    }

    /** 检查原始 URI 是否包含矩阵参数或点段穿越痕迹（用于公共放行白名单二次防绕过）。 */
    public static boolean hasObfuscation(HttpServletRequest req) {
        String raw = req.getRequestURI();
        if (raw == null) return false;
        String lower = raw.toLowerCase(Locale.ROOT);
        return lower.contains(";") || lower.contains("%3b") || lower.contains("..")
                || lower.contains("%2e") || lower.contains("%2f") || lower.contains("\\") || lower.contains("%5c");
    }
}
