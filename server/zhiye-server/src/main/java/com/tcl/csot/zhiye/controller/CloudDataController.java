package com.tcl.csot.zhiye.controller;

import com.tcl.csot.zhiye.service.cloud.AccessService;
import com.tcl.csot.zhiye.service.cloud.AppStorageService;
import com.tcl.csot.zhiye.service.cloud.CloudPolicy;
import com.tcl.csot.zhiye.service.cloud.CloudService;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.exception.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

/**
 * 云服务数据面，两种入口共用：
 * - 预览：/cloud/{appId}/**，带应用令牌（`Authorization: Bearer zt....`），身份由令牌里的角色决定（作者 / 模拟员工 / 模拟未登录）
 * - 发布站点：同源 /__zhiye/**，不放令牌；SiteFilter 按域名找到应用、核对访问级别和站点会话后把应用和身份放进请求属性
 */
@RestController
@RequestMapping({"/cloud/{appId}", "/__zhiye"})
public class CloudDataController {
    /** 值和列类型对不上、非空约束、并发恢复锁冲突等：返回明确中文说明，避免暴露 500 */
    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    public ResponseEntity<Map<String, Object>> badData(org.springframework.dao.DataAccessException e) {
        ApiException bad = CloudService.badValue(e);
        if (bad == null) throw e;
        return ResponseEntity.status(bad.status()).body(Map.of("code", bad.code(), "message", bad.getMessage()));
    }

    public static final String ATTR_APP = "zhiye.site.app";
    public static final String ATTR_WHO = "zhiye.site.who";

    private final CloudService cloud;
    private final AppStorageService storage;
    private final AccessService access;

    public CloudDataController(CloudService cloud, AppStorageService storage, AccessService access) {
        this.cloud = cloud;
        this.storage = storage;
        this.access = access;
    }

    record Ctx(CloudService.Cloud cloud, CloudPolicy.Who who) {}

    private Ctx ctx(String appId, HttpServletRequest req) {
        if (req.getAttribute(ATTR_APP) instanceof String siteApp && appId == null)
            return new Ctx(cloud.forPublishedSite(siteApp), (CloudPolicy.Who) req.getAttribute(ATTR_WHO));
        if (appId == null) throw ApiException.notFound("应用");
        String header = req.getHeader("Authorization");
        String token = header != null && header.startsWith("Bearer ") ? header.substring(7) : header;
        CloudService.Bound b = cloud.authBound(token);
        if (!b.cloud().appId().equals(appId)) throw ApiException.notFound("应用");
        return new Ctx(b.cloud(), access.previewWho(appId, b.role()));
    }

    private Ctx storageCtx(String appId, HttpServletRequest req) {
        if (req.getAttribute(ATTR_APP) instanceof String siteApp && appId == null)
            return new Ctx(storage.requireOn(siteApp), (CloudPolicy.Who) req.getAttribute(ATTR_WHO));
        if (appId == null) throw ApiException.notFound("应用");
        String header = req.getHeader("Authorization");
        String token = header != null && header.startsWith("Bearer ") ? header.substring(7) : header;
        boolean serviceToken = token != null && token.startsWith("zct1.");
        String tokenAppId = serviceToken ? storage.verifyServiceToken(token) : cloud.verifyToken(token);
        if (!tokenAppId.equals(appId)) throw ApiException.notFound("应用");
        String role = serviceToken ? "admin" : cloud.tokenRole(token);
        return new Ctx(storage.requireOn(appId), access.previewWho(appId, role));
    }

    /** 当前身份：未登录为 null */
    @GetMapping("/me")
    public Map<String, Object> me(@PathVariable(required = false) String appId, HttpServletRequest req) {
        var who = ctx(appId, req).who();
        return java.util.Collections.singletonMap("user", who == null ? null : who.view());
    }

    // ---------- 数据库 ----------
    @GetMapping("/db/{table}")
    public Map<String, Object> list(@PathVariable(required = false) String appId, @PathVariable String table,
                                    @RequestParam Map<String, String> query, HttpServletRequest req) {
        Ctx c = ctx(appId, req);
        return cloud.list(c.cloud(), table, query, c.who());
    }

    @GetMapping("/db/{table}/{id}")
    public Map<String, Object> getOne(@PathVariable(required = false) String appId, @PathVariable String table,
                                      @PathVariable long id, HttpServletRequest req) {
        Ctx c = ctx(appId, req);
        return cloud.get(c.cloud(), table, id, c.who()).orElseThrow(() -> ApiException.notFound("这条记录"));
    }

    @PostMapping("/db/{table}")
    public Map<String, Object> insert(@PathVariable(required = false) String appId, @PathVariable String table,
                                      @RequestBody JsonNode body, HttpServletRequest req) {
        Ctx c = ctx(appId, req);
        return cloud.insert(c.cloud(), table, body, c.who());
    }

    @PatchMapping("/db/{table}/{id}")
    public Map<String, Object> update(@PathVariable(required = false) String appId, @PathVariable String table, @PathVariable long id,
                                      @RequestBody JsonNode body, HttpServletRequest req) {
        Ctx c = ctx(appId, req);
        return cloud.update(c.cloud(), table, id, body, c.who());
    }

    @DeleteMapping("/db/{table}/{id}")
    public ResponseEntity<Void> delete(@PathVariable(required = false) String appId, @PathVariable String table, @PathVariable long id,
                                       HttpServletRequest req) {
        Ctx c = ctx(appId, req);
        cloud.delete(c.cloud(), table, id, c.who());
        return ResponseEntity.noContent().build();
    }

    /** 原子加减：{column, delta, min?, max?} */
    @PostMapping("/db/{table}/{id}/increment")
    public Map<String, Object> increment(@PathVariable(required = false) String appId, @PathVariable String table, @PathVariable long id,
                                         @RequestBody JsonNode body, HttpServletRequest req) {
        Ctx c = ctx(appId, req);
        return cloud.increment(c.cloud(), table, id, body, c.who());
    }

    /** 聚合：{groupBy, count, sum, avg, min, max, where} */
    @PostMapping("/db/{table}/aggregate")
    public Map<String, Object> aggregate(@PathVariable(required = false) String appId, @PathVariable String table,
                                         @RequestBody(required = false) JsonNode body, HttpServletRequest req) {
        Ctx c = ctx(appId, req);
        return Map.of("rows", cloud.aggregate(c.cloud(), table, body, c.who()));
    }

    // ---------- 文件存储 ----------
    private String storageBase(String appId, CloudService.Cloud c) {
        return appId == null ? "/__zhiye" : "/cloud/" + c.appId();
    }

    @PostMapping("/storage")
    public Map<String, Object> upload(@PathVariable(required = false) String appId, @RequestParam String path,
                                      @RequestBody(required = false) byte[] body, HttpServletRequest req) throws Exception {
        Ctx c = storageCtx(appId, req);
        return cloud.putFile(c.cloud(), path, body == null ? new byte[0] : body, storageBase(appId, c.cloud()));
    }

    @PostMapping(value = "/storage/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> uploadMultipart(@PathVariable(required = false) String appId,
                                               @RequestParam(required = false) String path,
                                               @RequestPart("file") MultipartFile file, HttpServletRequest req) throws Exception {
        Ctx c = storageCtx(appId, req);
        String name = (path != null && !path.isBlank()) ? path
                : (file.getOriginalFilename() == null || file.getOriginalFilename().isBlank() ? "file" : file.getOriginalFilename());
        return cloud.putFile(c.cloud(), name, file.getBytes(), storageBase(appId, c.cloud()));
    }

    @GetMapping(value = "/storage", params = "path")
    public ResponseEntity<byte[]> download(@PathVariable(required = false) String appId, @RequestParam String path,
                                           HttpServletRequest req) throws Exception {
        return serveStoredFile(storageCtx(appId, req).cloud(), path);
    }

    @GetMapping("/storage/{*subpath}")
    public ResponseEntity<byte[]> downloadByPath(@PathVariable(required = false) String appId, @PathVariable String subpath,
                                                 HttpServletRequest req) throws Exception {
        String p = subpath != null && subpath.startsWith("/") ? subpath.substring(1) : subpath;
        return serveStoredFile(storageCtx(appId, req).cloud(), p);
    }

    private ResponseEntity<byte[]> serveStoredFile(CloudService.Cloud c, String path) throws Exception {
        var bytes = cloud.readFile(c, path);
        if (bytes.isEmpty()) return ResponseEntity.notFound().build();
        String ct = CloudService.guessContentType(path);
        var b = ResponseEntity.ok()
                .header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.parseMediaType(ct));
        if (CloudService.requiresAttachmentDisposition(path)) {
            String name = path.contains("/") ? path.substring(path.lastIndexOf('/') + 1) : path;
            b.header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                    org.springframework.http.ContentDisposition.attachment().filename(name, java.nio.charset.StandardCharsets.UTF_8).build().toString());
        }
        return b.body(bytes.get());
    }

    @GetMapping("/storage")
    public List<String> files(@PathVariable(required = false) String appId, HttpServletRequest req) throws Exception {
        return cloud.listFiles(storageCtx(appId, req).cloud());
    }

    @DeleteMapping("/storage")
    public ResponseEntity<Void> deleteFile(@PathVariable(required = false) String appId, @RequestParam String path,
                                           HttpServletRequest req) throws Exception {
        cloud.deleteFile(storageCtx(appId, req).cloud(), path);
        return ResponseEntity.noContent().build();
    }
}
