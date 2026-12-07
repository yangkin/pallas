package com.tcl.csot.zhiye.service.cloud;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * 启动时自动对齐遗留老应用的线上云表与权限快照：
 * 避免升级前已存在草稿分叉（例如 V3 在线、V4 草稿改了表或权限）的老应用把草稿差异带到线上，
 * 并将无法自动还原的历史项明确落入 app.published_reconcile_audit 供人工核对。
 */
@Component
public class LegacyReleaseReconciler implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(LegacyReleaseReconciler.class);
    private final CloudService cloud;
    private final Environment env;

    public LegacyReleaseReconciler(CloudService cloud, Environment env) {
        this.cloud = cloud;
        this.env = env;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<String> profiles = Arrays.asList(env.getActiveProfiles());
        // 只读 site 网关进程不主动写库，由控制面 api 进程统一执行启动对齐
        if (profiles.contains("site") && !profiles.contains("api")) return;
        try {
            List<Map<String, Object>> audits = cloud.reconcileAllLegacyPublishedApps();
            if (!audits.isEmpty()) {
                log.warn("启动自检已完成 {} 个分叉老应用的线上快照隔离对齐，详见各应用的 published_reconcile_audit 核对清单", audits.size());
            }
        } catch (Exception e) {
            log.warn("启动老应用线上快照对齐异常（将在首次访问时按需重试）：{}", e.getMessage());
        }
    }
}
