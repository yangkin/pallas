package com.tcl.csot.zhiye.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.service.runtime.MonolithServiceManager;
import com.tcl.csot.zhiye.service.runtime.ServiceCrypto;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 单体服务内部控制面委托端点（仅在 api Profile 生效）：
 * 当只读站点网关（zhiye-site）遇到「预览/正式工作负载被意外删除」或「目标版本发生变化、尚未构建预览产物」时，
 * 经由受 HMAC 签名的内部请求委托给拥有可写构建卷与完整 RBAC 的 zhiye-api 执行构建或免重建恢复，
 * 确保 zhiye-site 始终保持 readOnlyRootFilesystem=true 与最小权限。
 */
@RestController
@Profile("api")
@RequestMapping("/internal/service-runtime")
public class InternalServiceRuntimeController {
    private final MonolithServiceManager manager;
    private final ServiceCrypto crypto;

    public InternalServiceRuntimeController(MonolithServiceManager manager, ServiceCrypto crypto) {
        this.manager = manager;
        this.crypto = crypto;
    }

    @PostMapping("/ensure-preview")
    public Map<String, Object> ensurePreview(@RequestHeader(value = "X-Zhiye-Internal-Token", required = false) String token,
                                             @RequestBody JsonNode body) throws Exception {
        String appId = body == null ? "" : body.path("appId").asText("").trim();
        if (appId.isEmpty() || !crypto.verifyInternalServiceToken(appId, "ensure-preview", token)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_INTERNAL_TOKEN", "内部服务委托令牌无效");
        }
        String endpoint = manager.ensurePreviewAwake(appId);
        return Map.of("ok", true, "endpointUrl", endpoint);
    }

    @PostMapping("/ensure-live")
    public Map<String, Object> ensureLive(@RequestHeader(value = "X-Zhiye-Internal-Token", required = false) String token,
                                          @RequestBody JsonNode body) throws Exception {
        String appId = body == null ? "" : body.path("appId").asText("").trim();
        if (appId.isEmpty() || !crypto.verifyInternalServiceToken(appId, "ensure-live", token)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_INTERNAL_TOKEN", "内部服务委托令牌无效");
        }
        String endpoint = manager.ensureAwake(appId, false);
        return Map.of("ok", true, "endpointUrl", endpoint);
    }
}
