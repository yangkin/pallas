package com.tcl.csot.zhiye.controller;

import com.tcl.csot.zhiye.util.ContentTypes;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPOutputStream;

/** 托管前端构建产物（web/dist），非 /api、/llm 的路径回退到 index.html。 */
@RestController
@Profile("api")
public class SpaController {
    private final ZhiyeProperties props;
    private final ConcurrentHashMap<Path, CachedFile> cache = new ConcurrentHashMap<>();

    public SpaController(ZhiyeProperties props) { this.props = props; }

    @GetMapping({"/", "/**"})
    public ResponseEntity<?> serve(HttpServletRequest req) throws Exception {
        String uri;
        try {
            uri = com.tcl.csot.zhiye.util.RequestPaths.canonicalPath(req);
        } catch (IllegalArgumentException badEscape) {
            return ResponseEntity.badRequest().body("Bad Request");
        }
        if (com.tcl.csot.zhiye.util.RequestPaths.hasPrefixIgnoreCase(uri, "/api")
                || com.tcl.csot.zhiye.util.RequestPaths.hasPrefixIgnoreCase(uri, "/llm")
                || com.tcl.csot.zhiye.util.RequestPaths.hasPrefixIgnoreCase(uri, "/internal")
                || com.tcl.csot.zhiye.util.RequestPaths.hasPrefixIgnoreCase(uri, "/fnapi"))
            throw com.tcl.csot.zhiye.exception.ApiException.ofKey(HttpStatus.NOT_FOUND, "NOT_FOUND", "zhiye.error.api-not-found", "接口不存在");
        Path root = props.webDistPath();
        String rel = uri.replaceFirst("^/+", "");
        Path file = root.resolve(rel).normalize();
        boolean immutable = rel.startsWith("assets/");
        // 已缓存的不可变 /assets/* 直接命中内存，跳过 Files.isRegularFile / toRealPath / size / mtime 系统调用
        if (immutable && file.startsWith(root)) {
            CachedFile hit = cache.get(file);
            if (hit != null) {
                return serveCached(req, rel, hit, true);
            }
        }
        if (file.startsWith(root) && !rel.isEmpty() && Files.isRegularFile(file) && file.toRealPath().startsWith(root.toRealPath())) {
            return serveCached(req, rel, cached(file, immutable), immutable);
        }
        if (ContentTypes.hasExtension(rel) && immutable)
            return ResponseEntity.status(404).header("Content-Type", "text/plain; charset=utf-8").body("Not Found".getBytes());
        Path index = root.resolve("index.html");
        if (!Files.isRegularFile(index))
            return ResponseEntity.ok().header("Content-Type", "text/html; charset=utf-8")
                    .body("<!doctype html><meta charset=utf-8><title>Pallas</title><p>前端尚未构建：请先运行 npm run build -w web</p>".getBytes(StandardCharsets.UTF_8));
        return serveCached(req, "index.html", cached(index, false), false);
    }

    private ResponseEntity<byte[]> serveCached(HttpServletRequest req, String rel, CachedFile cached, boolean immutable) {
        boolean gzip = cached.gzip.length < cached.raw.length && acceptsGzip(req.getHeader(HttpHeaders.ACCEPT_ENCODING));
        String etag = gzip ? cached.gzipEtag : cached.rawEtag;
        String cacheControl = immutable ? "public, max-age=31536000, immutable" : "no-cache";
        if (matchesIfNoneMatch(req.getHeader(HttpHeaders.IF_NONE_MATCH), etag)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .header(HttpHeaders.CACHE_CONTROL, cacheControl)
                    .header(HttpHeaders.ETAG, etag)
                    .header(HttpHeaders.VARY, HttpHeaders.ACCEPT_ENCODING)
                    .build();
        }
        byte[] body = gzip ? cached.gzip : cached.raw;
        var response = ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, ContentTypes.of(rel))
                .header(HttpHeaders.CACHE_CONTROL, cacheControl)
                .header(HttpHeaders.ETAG, etag)
                .header(HttpHeaders.VARY, HttpHeaders.ACCEPT_ENCODING)
                .contentLength(body.length);
        if (gzip) response.header(HttpHeaders.CONTENT_ENCODING, "gzip");
        return response.body(body);
    }

    private CachedFile cached(Path path, boolean immutable) throws IOException {
        if (immutable) {
            CachedFile hit = cache.get(path);
            if (hit != null) return hit;
        }
        try {
            return cache.compute(path, (p, old) -> {
                if (immutable && old != null) return old;
                try {
                    long size = Files.size(p);
                    long modified = Files.getLastModifiedTime(p).toMillis();
                    if (old != null && old.size == size && old.modified == modified) return old;
                    byte[] raw = Files.readAllBytes(p);
                    byte[] gz = gzip(p, raw);
                    String hex = shortSha256(raw);
                    return new CachedFile(size, modified, raw, gz, "\"" + hex + "\"", "\"" + hex + "-gz\"");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private static byte[] gzip(Path path, byte[] raw) throws IOException {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (raw.length < 1024 || !name.matches(".*\\.(?:js|css|html|json|svg|map|txt|xml)")) return raw;
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, raw.length / 3));
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) { gzip.write(raw); }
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

    private record CachedFile(long size, long modified, byte[] raw, byte[] gzip, String rawEtag, String gzipEtag) {}
}
