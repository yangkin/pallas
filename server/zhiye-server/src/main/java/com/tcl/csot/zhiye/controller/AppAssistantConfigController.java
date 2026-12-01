package com.tcl.csot.zhiye.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.service.assistant.AppAssistantConfigService;
import com.tcl.csot.zhiye.util.CurrentPrincipal;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 生态级「应用 AI 助手」管理接口（仅 api 进程）：
 * - /api/assistant-presets：工作空间预设 CRUD（含内置零配置标准预设）
 * - /api/apps/{id}/assistant：应用级热开关与配置保存（预览与发布秒级生效）
 */
@RestController
@Profile("api")
@RequestMapping("/api")
public class AppAssistantConfigController {
    private final AppAssistantConfigService configs;
    private final CurrentPrincipal principal;

    public AppAssistantConfigController(AppAssistantConfigService configs, CurrentPrincipal principal) {
        this.configs = configs;
        this.principal = principal;
    }

    @GetMapping("/assistant-presets")
    public List<Map<String, Object>> listPresets() {
        return configs.listPresets(principal.workspaceId());
    }

    @PostMapping("/assistant-presets")
    public Map<String, Object> createPreset(@RequestBody JsonNode body) {
        return configs.createPreset(principal.workspaceId(), body);
    }

    @PutMapping("/assistant-presets/{id}")
    public Map<String, Object> updatePreset(@PathVariable String id, @RequestBody JsonNode body) {
        return configs.updatePreset(principal.workspaceId(), id, body);
    }

    @DeleteMapping("/assistant-presets/{id}")
    public Map<String, Object> deletePreset(@PathVariable String id) {
        configs.deletePreset(principal.workspaceId(), id);
        return Map.of("ok", true);
    }

    @GetMapping("/assistant/apps")
    public Map<String, Map<String, Object>> listAppStates() {
        return configs.listWorkspaceAppStates(principal.workspaceId());
    }

    @GetMapping("/apps/{id}/assistant")
    public Map<String, Object> getAppAssistant(@PathVariable String id) {
        return configs.getForOwner(principal.workspaceId(), id);
    }

    @PutMapping("/apps/{id}/assistant")
    public Map<String, Object> saveAppAssistant(@PathVariable String id, @RequestBody JsonNode body) {
        return configs.upsertForOwner(principal.workspaceId(), id, body);
    }
}
