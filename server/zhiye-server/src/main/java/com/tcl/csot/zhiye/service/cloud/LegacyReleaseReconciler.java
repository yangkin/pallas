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
            List<Map<String, Object>> audits = reconcileNow();
            if (!audits.isEmpty()) {
                log.warn("启动自检已完成 {} 个遗留老应用（含分叉及同版本控制台改访问配置）的线上快照隔离对齐，详见各应用的 published_reconcile_audit 核对清单", audits.size());
            }
        } catch (Exception e) {
            log.warn("启动老应用线上快照对齐异常（将在首次访问时按需重试）：{}", e.getMessage());
        }
    }

    /** 执行全量未初始化老应用的线上快照对齐（覆盖版本分叉与同版本发布后改访问配置两类场景；与发布生命周期锁协同，跳过正在发布/回退的应用）。 */
    public List<Map<String, Object>> reconcileNow() {
        return cloud.reconcileAllLegacyPublishedApps();
    }

    /** 针对单个老应用执行惰性对齐（严格按 AppPublishLock → schemaLock 锁层级协同，活跃发布期间安全跳过）。 */
    public Map<String, Object> reconcileApp(String appId) {
        return cloud.reconcileLegacyPublishedApp(appId);
    }
}
