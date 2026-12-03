package com.tcl.csot.zhiye.service.cloud;

import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.repository.AppRepository;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class AppStorageService {
    private final JdbcClient jdbc;
    private final AppRepository apps;
    private final CloudService cloud;
    private final com.tcl.csot.zhiye.service.connector.EnterpriseConnectorService connectors;

    public AppStorageService(JdbcClient jdbc, AppRepository apps, CloudService cloud,
                             com.tcl.csot.zhiye.service.connector.EnterpriseConnectorService connectors) {
        this.jdbc = jdbc;
        this.apps = apps;
        this.cloud = cloud;
        this.connectors = connectors;
    }

    public boolean isOn(String appId) {
        Boolean configured = jdbc.sql("select status = 'on' from app_storage where app_id = ?")
                .params(appId).query(Boolean.class).optional().orElse(null);
        return configured != null ? configured : cloud.isOn(appId);
    }

    public CloudService.Cloud requireOn(String appId) {
        String prefix = jdbc.sql("select storage_prefix from app_storage where app_id = ? and status = 'on'")
                .params(appId).query(String.class).optional().orElse(null);
        if (prefix != null) return new CloudService.Cloud(appId, "on", null, prefix, null);
        if (jdbc.sql("select exists(select 1 from app_storage where app_id = ?)").params(appId).query(Boolean.class).single()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "STORAGE_DISABLED", "这个应用的文件存储没有启用");
        }
        if (cloud.isOn(appId)) return cloud.forSite(appId);
        throw new ApiException(HttpStatus.FORBIDDEN, "STORAGE_DISABLED", "这个应用的文件存储没有启用");
    }

    public CloudService.Cloud forOwner(String ws, String appId) {
        requireApp(ws, appId);
        return requireOn(appId);
    }

    public Map<String, Object> status(String ws, String appId) {
        requireApp(ws, appId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("storageEnabled", isOn(appId));
        out.put("storagePrefix", isOn(appId) ? requireOn(appId).storagePrefix() : null);
        out.put("cloudEnabled", cloud.isOn(appId));
        return out;
    }

    public Map<String, Object> enable(String ws, String appId) {
        AppRow app = requireApp(ws, appId);
        if (app.isSkill()) throw ApiException.validation("技能包不使用应用文件存储");
        String prefix = "cloud/" + appId + "/";
        jdbc.sql("""
                INSERT INTO app_storage (app_id, status, storage_prefix)
                VALUES (?, 'on', ?)
                ON CONFLICT (app_id) DO UPDATE SET status = 'on', storage_prefix = excluded.storage_prefix, updated_at = NOW()
                """).params(appId, prefix).update();
        return status(ws, appId);
    }

    public Map<String, Object> disable(String ws, String appId) {
        requireApp(ws, appId);
        jdbc.sql("""
                INSERT INTO app_storage (app_id, status, storage_prefix)
                VALUES (?, 'off', ?)
                ON CONFLICT (app_id) DO UPDATE SET status = 'off', updated_at = NOW()
                """).params(appId, "cloud/" + appId + "/").update();
        return status(ws, appId);
    }

    public String serviceToken(String appId) {
        requireOn(appId);
        return connectors.issueAppConnectorToken(appId);
    }

    public String verifyServiceToken(String token) {
        return connectors.verifyAppConnectorToken(token);
    }

    private AppRow requireApp(String ws, String appId) {
        return apps.findById(appId).filter(a -> a.workspaceId().equals(ws) && a.deletedAt() == null)
                .orElseThrow(() -> ApiException.notFound("应用"));
    }
}
