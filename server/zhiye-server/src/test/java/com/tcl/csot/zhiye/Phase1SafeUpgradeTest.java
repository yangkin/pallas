package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.net.URI;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 第一阶段全链路验收集成测试（设备报修台账 V3 → V4 安全升级、漂移拦截、双态卡片与三种独立恢复操作）：
 * 1. V3 设备报修台账上线运行并产生真实报修记录（报修人 reporter_zhang + 维修员 tech_li）；
 * 2. V4 草稿新增必填字段 urgency_level 并放开维修员对 repair_dispatch 写权限与 repair_orders 读权限，同时草稿新增成员 tech_wang；
 * 3. 同时核验：线上 V3 保持旧版行为（不报 V4 必填错、不泄漏 V4 字段、tech_li 仍受 V3 限制、tech_wang 仍被拒），预览 V4 严格执行新版规则；
 * 4. 提审 V4 后核对权限/结构/数据影响与验证摘要；审批期间修改访问名单，验证不静默覆盖、409 REVIEW_CONFIG_DRIFT 拦截及显式确认发布；
 * 5. 分别验证三种独立恢复操作：「恢复到编辑区」「将线上切回旧版（回退 V3 且保留 V4 数据、禁跳审切回未上线版）」「恢复业务数据（快照备份与回退）」；
 * 6. 验证桌面列表 /api/apps 同时返回 publishedVersion + currentVersion + latestTask（支持「线上 V3 可用」「草稿 V4 修改失败」双态展示）。
 */
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/zhiye_test?currentSchema=ctx_phase1_upgrade",
        "spring.flyway.schemas=ctx_phase1_upgrade",
        "zhiye.auth.mode=sso",
        "zhiye.auth.sso.user-info-url={self}/test-sso/self",
        "zhiye.auth.sso.gateway-url={self}/test-sso",
        "zhiye.admin.allow-login-names=author",
        "zhiye.publish.review-required=true",
        "zhiye.workspace.max-apps=1000"
})
class Phase1SafeUpgradeTest extends IntegrationTest {

    @Autowired
    CloudService cloudService;
    @Autowired
    org.springframework.jdbc.core.simple.JdbcClient jdbc;

    private static final String SCHEMA_V3 = """
            -- 设备报修工单
            create table repair_orders (
              device_code text,
              fault_desc text,
              status text,
              assignee text
            );
            -- 维修派单记录
            create table repair_dispatch (
              order_code text,
              technician text,
              note text
            );
            """;

    private static final String POLICIES_V3 = """
            {
              "menus": [
                { "key": "report", "label": "设备报修", "path": "/report" },
                { "key": "repair_bench", "label": "维修工作台", "path": "/bench" }
              ],
              "roles": [
                { "key": "reporter", "label": "报修人", "menus": ["report"] },
                { "key": "technician", "label": "维修员", "menus": ["repair_bench"] }
              ],
              "tables": {
                "repair_orders": {
                  "preset": "own_admin_read",
                  "allowMenus": ["report"],
                  "fields": {
                    "device_code": { "required": true },
                    "fault_desc": { "required": true }
                  }
                },
                "repair_dispatch": {
                  "preset": "admin_write",
                  "allowMenus": ["repair_bench"]
                }
              }
            }
            """;

    private static final String SCHEMA_V4 = """
            -- 设备报修工单（V4 新增紧急程度字段）
            create table repair_orders (
              device_code text,
              fault_desc text,
              status text,
              assignee text,
              urgency_level text
            );
            -- 维修派单记录
            create table repair_dispatch (
              order_code text,
              technician text,
              note text
            );
            """;

    private static final String POLICIES_V4 = """
            {
              "menus": [
                { "key": "report", "label": "设备报修", "path": "/report" },
                { "key": "repair_bench", "label": "维修工作台", "path": "/bench" }
              ],
              "roles": [
                { "key": "reporter", "label": "报修人", "menus": ["report"] },
                { "key": "technician", "label": "维修员", "menus": ["repair_bench"] }
              ],
              "tables": {
                "repair_orders": {
                  "preset": "own_admin_read",
                  "allowMenus": ["report", "repair_bench"],
                  "fields": {
                    "device_code": { "required": true },
                    "fault_desc": { "required": true },
                    "urgency_level": { "required": true, "enum": ["普通", "紧急", "停线"] }
                  }
                },
                "repair_dispatch": {
                  "preset": "shared",
                  "allowMenus": ["repair_bench"]
                }
              }
            }
            """;

    private Client loginSso(String login) {
        Client c = client();
        var r = c.send("POST", "/api/auth/sso/callback", Map.of("accessToken", "tok-" + login), Map.of());
        assertThat(r.status()).isEqualTo(200);
        return c;
    }

    private Client.Res enterSite(Client visitor, String host, String path) {
        var r = visitor.getWithHost(path, host);
        if (r.status() != 302) return r;
        URI start = URI.create(r.raw().headers().firstValue("Location").orElseThrow());
        var toSite = visitor.get(start.getRawPath() + "?" + start.getRawQuery());
        if (toSite.status() != 302) return toSite;
        URI finish = URI.create(toSite.raw().headers().firstValue("Location").orElseThrow());
        var back = visitor.getWithHost(finish.getRawPath() + "?" + finish.getRawQuery(), host);
        assertThat(back.status()).isEqualTo(302);
        return visitor.getWithHost(path, host);
    }

    private JsonNode previewCfg(Client author, String appId, String asRole) {
        JsonNode app = author.ok(author.get("/api/apps/" + appId));
        URI uri = URI.create(app.path("previewUrl").asText());
        var html = author.get(uri.getRawPath() + "?__as=" + asRole);
        assertThat(html.status()).isEqualTo(200);
        String body = html.body();
        String marker = "window.__ZHIYE_CLOUD__=";
        int s = body.indexOf(marker);
        assertThat(s).isGreaterThan(0);
        int e = body.indexOf(";</script>", s);
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(body.substring(s + marker.length(), e));
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private Map<String, Object> regForm(String appName, String solution) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("appName", appName);
        f.put("department", "设备工程部");
        f.put("businessBg", "厂区设备报修需要按角色隔离报修人与维修员权限，并在升级时保障线上不中断。");
        f.put("painPoints", "升级字段或权限时容易误伤正在报修的产线同事。");
        f.put("solution", solution);
        f.put("expectedBenefit", "实现零中断安全升级与可追溯发布审批。");
        f.put("targetUsers", "部门或中心");
        f.put("deployMode", "托管部署");
        f.put("contacts", "author");
        f.put("expectedUntil", "2027-12-31");
        f.put("techAndData", "云数据库 + 角色菜单权限隔离。");
        return f;
    }

    @Test
    void repairLedgerFullSafeUpgradeDriftRollbackAndDataSnapshotLoop() {
        Client author = loginSso("author");
        Client reporter = loginSso("reporter_zhang");
        Client tech = loginSso("tech_li");
        Client techWang = loginSso("tech_wang");
        Client extraZhao = loginSso("extra_zhao");

        // 1. 创建设备报修台账并推进到 V3（V1 生成 → V2 补页面 → V3 写入 V3 Schema/Policies）
        JsonNode app = author.ok(author.post("/api/apps", Map.of("prompt", "设备报修台账", "name", "设备报修台账")));
        String appId = app.path("id").asText();
        assertThat(author.waitTask(app.path("activeTask").path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode gen = author.ok(author.post("/api/apps/" + appId + "/generate", Map.of()));
        assertThat(author.waitTask(gen.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        String v1Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();

        // V2
        JsonNode saveV2 = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v1Id,
                "files", List.of(Map.of("path", "src/marker.ts", "content", "export const VER = 'V2';\n"))
        )));
        assertThat(author.waitTask(saveV2.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        String v2Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();

        // V3：正式报修台账 Schema & Policies
        JsonNode saveV3 = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v2Id,
                "files", List.of(
                        Map.of("path", "src/marker.ts", "content", "export const VER = 'V3';\n"),
                        Map.of("path", "cloud/schema.sql", "content", SCHEMA_V3),
                        Map.of("path", "cloud/policies.json", "content", POLICIES_V3)
                )
        )));
        assertThat(author.waitTask(saveV3.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode appV3 = author.ok(author.get("/api/apps/" + appId));
        String v3Id = appV3.path("currentVersion").path("id").asText();
        assertThat(appV3.path("currentVersion").path("number").asInt()).isEqualTo(3);

        // 启用云服务并配置 V3 成员与角色：reporter_zhang=报修人，tech_li=维修员
        author.ok(author.post("/api/apps/" + appId + "/cloud/enable", Map.of()));
        author.ok(author.put("/api/apps/" + appId + "/access", Map.of(
                "level", "members",
                "members", List.of("reporter_zhang", "tech_li"),
                "admins", List.of(),
                "rbac", Map.of(
                        "menus", List.of(),
                        "roles", List.of(),
                        "memberGrants", Map.of(
                                "reporter_zhang", Map.of("menus", List.of(), "roles", List.of("reporter")),
                                "tech_li", Map.of("menus", List.of(), "roles", List.of("technician"))
                        )
                )
        )));

        // 提交 V3 发布审核并审批上线
        JsonNode preqV3 = author.ok(author.post("/api/apps/" + appId + "/publish-requests", Map.of(
                "form", regForm("设备报修台账", "V3 报修台账上线：报修人提单、维修员查看派单。")
        )));
        JsonNode pubV3 = author.ok(author.post("/api/admin/publish-requests/" + preqV3.path("id").asText() + "/approve",
                Map.of("comment", "V3 核验通过")));
        String host = pubV3.path("siteUrl").asText().replace("http://", "").replace("/", "").replace(":8083", ":" + port);
        Map<String, String> siteHeaders = Map.of("Host", host, "X-Zhiye-Request", "1");

        // 2. 验证 V3 线上运行并产生已有业务记录
        assertThat(enterSite(reporter, host, "/").status()).isEqualTo(200);
        assertThat(enterSite(tech, host, "/").status()).isEqualTo(200);

        JsonNode r1 = reporter.ok(reporter.send("POST", "/__zhiye/db/repair_orders",
                Map.of("device_code", "EQ-001", "fault_desc", "主轴异响", "status", "待接单"), siteHeaders));
        assertThat(r1.path("device_code").asText()).isEqualTo("EQ-001");
        reporter.ok(reporter.send("POST", "/__zhiye/db/repair_orders",
                Map.of("device_code", "EQ-002", "fault_desc", "温控波动", "status", "待接单"), siteHeaders));

        // V3 维修员行为：可读 repair_dispatch，不可写 repair_dispatch（admin_write），不可读 repair_orders（无 report 菜单）
        assertThat(tech.send("GET", "/__zhiye/db/repair_dispatch", null, siteHeaders).status()).isEqualTo(200);
        assertThat(tech.send("POST", "/__zhiye/db/repair_dispatch",
                Map.of("order_code", "EQ-001", "technician", "tech_li", "note", "尝试接单"), siteHeaders).status()).isEqualTo(403);
        assertThat(tech.send("GET", "/__zhiye/db/repair_orders", null, siteHeaders).status()).isEqualTo(403);

        // 3. 在草稿 V4 新增必填字段 urgency_level + 调整维修员权限 + 草稿新增成员 tech_wang
        JsonNode saveV4 = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v3Id,
                "files", List.of(
                        Map.of("path", "src/marker.ts", "content", "export const VER = 'V4';\n"),
                        Map.of("path", "cloud/schema.sql", "content", SCHEMA_V4),
                        Map.of("path", "cloud/policies.json", "content", POLICIES_V4)
                )
        )));
        assertThat(author.waitTask(saveV4.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode appV4 = author.ok(author.get("/api/apps/" + appId));
        String v4Id = appV4.path("currentVersion").path("id").asText();
        assertThat(appV4.path("currentVersion").path("number").asInt()).isEqualTo(4);
        assertThat(appV4.path("publishedVersion").path("number").asInt()).isEqualTo(3);
        assertThat(appV4.path("hasUnpublishedChanges").asBoolean()).isTrue();

        // 在草稿配置中新增成员 tech_wang（不应泄露到线上 V3！）
        JsonNode draftAccess = author.ok(author.put("/api/apps/" + appId + "/access", Map.of(
                "level", "members",
                "members", List.of("reporter_zhang", "tech_li", "tech_wang"),
                "admins", List.of(),
                "rbac", Map.of(
                        "menus", List.of(),
                        "roles", List.of(),
                        "memberGrants", Map.of(
                                "reporter_zhang", Map.of("menus", List.of(), "roles", List.of("reporter")),
                                "tech_li", Map.of("menus", List.of(), "roles", List.of("technician")),
                                "tech_wang", Map.of("menus", List.of(), "roles", List.of("technician"))
                        )
                )
        )));
        assertThat(draftAccess.path("draftOnlySave").asBoolean()).isTrue();
        assertThat(draftAccess.path("publishedAccess").path("hasDrift").asBoolean()).isTrue();
        assertThat(draftAccess.path("publishedAccess").path("members").toString()).doesNotContain("tech_wang");

        // ============================================================
        // 4. 核心隔离验收：同时验证「线上 V3 旧行为」与「预览 V4 新行为」
        // ============================================================
        // (a) 线上 V3：报修人不传 V4 新增必填字段 urgency_level 依然提交成功，且响应不泄漏 V4 字段
        JsonNode r3 = reporter.ok(reporter.send("POST", "/__zhiye/db/repair_orders",
                Map.of("device_code", "EQ-003", "fault_desc", "气压偏低", "status", "待接单"), siteHeaders));
        assertThat(r3.path("device_code").asText()).isEqualTo("EQ-003");
        assertThat(r3.has("urgency_level")).isFalse();

        // (b) 线上 V3：维修员 tech_li 依然受 V3 规则约束（不能写 repair_dispatch，不能读 repair_orders）
        assertThat(tech.send("POST", "/__zhiye/db/repair_dispatch",
                Map.of("order_code", "EQ-003", "technician", "tech_li", "note", "V3 应被拦截"), siteHeaders).status()).isEqualTo(403);
        assertThat(tech.send("GET", "/__zhiye/db/repair_orders", null, siteHeaders).status()).isEqualTo(403);

        // (c) 线上 V3：仅在 V4 草稿加入名单的 tech_wang 仍不能访问线上 V3（403）
        assertThat(enterSite(techWang, host, "/").status()).isEqualTo(403);

        // (d) 预览 V4：报修人不传 urgency_level 被 V4 必填规则拦截（400）；传了合法值则成功
        JsonNode repV4Cfg = previewCfg(author, appId, "member:reporter_zhang");
        Map<String, String> repV4Auth = Map.of("Authorization", "Bearer " + repV4Cfg.path("token").asText());
        var missingUrgency = author.send("POST", "/cloud/" + appId + "/db/repair_orders",
                Map.of("device_code", "EQ-004", "fault_desc", "漏油", "status", "待接单"), repV4Auth);
        assertThat(missingUrgency.status()).isEqualTo(400);
        assertThat(missingUrgency.body()).contains("urgency_level");

        JsonNode r4 = author.ok(author.send("POST", "/cloud/" + appId + "/db/repair_orders",
                Map.of("device_code", "EQ-004", "fault_desc", "漏油", "status", "待接单", "urgency_level", "紧急"), repV4Auth));
        assertThat(r4.path("urgency_level").asText()).isEqualTo("紧急");

        // (e) 预览 V4：维修员 tech_li 与草稿新成员 tech_wang 已生效新版权限（可写 repair_dispatch，可访问 repair_orders）
        JsonNode techV4Cfg = previewCfg(author, appId, "member:tech_li");
        Map<String, String> techV4Auth = Map.of("Authorization", "Bearer " + techV4Cfg.path("token").asText());
        JsonNode d1 = author.ok(author.send("POST", "/cloud/" + appId + "/db/repair_dispatch",
                Map.of("order_code", "EQ-004", "technician", "tech_li", "note", "V4 预览接单成功"), techV4Auth));
        assertThat(d1.path("technician").asText()).isEqualTo("tech_li");
        assertThat(author.send("GET", "/cloud/" + appId + "/db/repair_orders", null, techV4Auth).status()).isEqualTo(200);

        JsonNode wangV4Cfg = previewCfg(author, appId, "member:tech_wang");
        Map<String, String> wangV4Auth = Map.of("Authorization", "Bearer " + wangV4Cfg.path("token").asText());
        assertThat(author.send("GET", "/cloud/" + appId + "/db/repair_dispatch", null, wangV4Auth).status()).isEqualTo(200);

        // ============================================================
        // 5. 桌面列表双态验证（模拟草稿失败任务同时在线 V3 可用）
        // ============================================================
        JsonNode appsList = author.ok(author.get("/api/apps"));
        JsonNode repairSummary = null;
        for (JsonNode it : appsList) {
            if (appId.equals(it.path("id").asText())) { repairSummary = it; break; }
        }
        assertThat(repairSummary).isNotNull();
        assertThat(repairSummary.path("publishedVersion").path("number").asInt()).isEqualTo(3);
        assertThat(repairSummary.path("currentVersion").path("number").asInt()).isEqualTo(4);
        assertThat(repairSummary.path("hasUnpublishedChanges").asBoolean()).isTrue();
        assertThat(repairSummary.path("siteUrl").asText()).isNotBlank();
        assertThat(repairSummary.path("previewUrl").asText()).isNotBlank();

        // ============================================================
        // 6. V4 提审 → 核对权限/数据影响/验证摘要 → 审批期配置漂移拦截与二次确认
        // ============================================================
        JsonNode preqV4 = author.ok(author.post("/api/apps/" + appId + "/publish-requests", Map.of(
                "form", regForm("设备报修台账", "V4 升级：新增 urgency_level 必填字段并放开维修员派单写入权限。")
        )));
        String preqV4Id = preqV4.path("id").asText();
        assertThat(preqV4.path("diffVsLive").path("isUpgrade").asBoolean()).isTrue();
        assertThat(preqV4.path("diffVsLive").path("fromVersionNumber").asInt()).isEqualTo(3);
        assertThat(preqV4.path("diffVsLive").path("toVersionNumber").asInt()).isEqualTo(4);
        assertThat(preqV4.path("diffVsLive").path("accessChanges").toString()).contains("tech_wang");
        assertThat(preqV4.path("diffVsLive").path("permissionChanges").toString()).contains("repair_dispatch");
        assertThat(preqV4.path("diffVsLive").path("schemaChanges").toString()).contains("urgency_level");
        assertThat(preqV4.path("diffVsLive").path("dataImpact").path("totalExistingRows").asLong()).isGreaterThanOrEqualTo(5L);
        assertThat(preqV4.path("diffVsLive").path("dataImpact").path("preservesExistingRows").asBoolean()).isTrue();
        assertThat(preqV4.path("verifySummary").path("status").asText()).isEqualTo("passed");
        assertThat(preqV4.path("configDrift").path("hasDrift").asBoolean()).isFalse();

        // 审批期间作者偷偷修改访问名单，新增 extra_zhao！
        author.ok(author.put("/api/apps/" + appId + "/access", Map.of(
                "level", "members",
                "members", List.of("reporter_zhang", "tech_li", "tech_wang", "extra_zhao"),
                "admins", List.of()
        )));

        // 审批人拉取待审列表：提审快照仍保持原状（不含 extra_zhao），但 configDrift 明确标出新增了 extra_zhao
        JsonNode adminPending = author.ok(author.get("/api/admin/publish-requests?status=pending"));
        JsonNode pendingV4 = null;
        for (JsonNode it : adminPending.path("items")) {
            if (preqV4Id.equals(it.path("id").asText())) { pendingV4 = it; break; }
        }
        assertThat(pendingV4).isNotNull();
        assertThat(pendingV4.path("accessMembers").toString()).doesNotContain("extra_zhao");
        assertThat(pendingV4.path("configDrift").path("hasDrift").asBoolean()).isTrue();
        assertThat(pendingV4.path("configDrift").path("changes").toString()).contains("extra_zhao");
        String currentFp = pendingV4.path("configDrift").path("currentFingerprint").asText();
        assertThat(currentFp).isNotBlank();

        // 审批人未做漂移确认直接通过 → 必须返回 409 REVIEW_CONFIG_DRIFT 拦截！
        var blindApprove = author.post("/api/admin/publish-requests/" + preqV4Id + "/approve", Map.of("comment", "直接过"));
        assertThat(blindApprove.status()).isEqualTo(409);
        assertThat(blindApprove.code()).isEqualTo("REVIEW_CONFIG_DRIFT");

        // 传错误指纹确认 → 同样被 409 REVIEW_CONFIG_DRIFT 拦截！
        var staleApprove = author.post("/api/admin/publish-requests/" + preqV4Id + "/approve",
                Map.of("comment", "过期指纹", "applyMode", "current", "expectedFingerprint", "bad-fp"));
        assertThat(staleApprove.status()).isEqualTo(409);
        assertThat(staleApprove.code()).isEqualTo("REVIEW_CONFIG_DRIFT");

        // 审批人明确确认按最新配置生效（携带匹配指纹）→ 正式发布 V4 上线！
        JsonNode approvedV4 = author.ok(author.post("/api/admin/publish-requests/" + preqV4Id + "/approve",
                Map.of("comment", "已核对 extra_zhao 变更并批准上线", "applyMode", "current", "expectedFingerprint", currentFp)));
        assertThat(approvedV4.path("ok").asBoolean()).isTrue();
        assertThat(approvedV4.path("applyMode").asText()).isEqualTo("current");

        // 验证线上已切换为 V4：必填规则生效、维修员可写 repair_dispatch、extra_zhao 可访问，且 V3 已有记录全部保留！
        assertThat(reporter.send("POST", "/__zhiye/db/repair_orders",
                Map.of("device_code", "EQ-005", "fault_desc", "缺少紧急度应失败", "status", "待接单"), siteHeaders).status()).isEqualTo(400);
        JsonNode r5 = reporter.ok(reporter.send("POST", "/__zhiye/db/repair_orders",
                Map.of("device_code", "EQ-005", "fault_desc", "伺服报警", "status", "待接单", "urgency_level", "停线"), siteHeaders));
        assertThat(r5.path("urgency_level").asText()).isEqualTo("停线");
        assertThat(tech.ok(tech.send("POST", "/__zhiye/db/repair_dispatch",
                Map.of("order_code", "EQ-005", "technician", "tech_li", "note", "V4 线上接单"), siteHeaders)).path("order_code").asText())
                .isEqualTo("EQ-005");
        assertThat(enterSite(extraZhao, host, "/").status()).isEqualTo(200);
        // 核对 V3 原有数据 + V4 新增数据共 5 条报修记录全部完好
        assertThat(author.ok(author.get("/api/apps/" + appId + "/cloud/console/repair_orders/rows")).path("total").asInt()).isEqualTo(5);

        // ============================================================
        // 7. 验证三种独立恢复操作：「恢复到编辑区」「将线上切回旧版」「恢复业务数据」
        // ============================================================
        // (A) 恢复到编辑区（V3 → 生成草稿 V5）：绝不改变线上 V4，不删业务数据！
        JsonNode v5Restored = author.ok(author.post("/api/versions/" + v3Id + "/restore", Map.of()));
        String v5Id = v5Restored.path("id").asText();
        assertThat(v5Restored.path("number").asInt()).isEqualTo(5);
        assertThat(author.ok(author.get("/api/apps/" + appId)).path("publishedVersion").path("number").asInt()).isEqualTo(4);
        // 线上仍按 V4 拦截缺少 urgency_level 的提交
        assertThat(reporter.send("POST", "/__zhiye/db/repair_orders",
                Map.of("device_code", "EQ-STILL-V4", "fault_desc", "线上仍是V4", "status", "待接单"), siteHeaders).status()).isEqualTo(400);
        // 而草稿 V5 预览已回到 V3 规则（不传 urgency_level 可写入）
        JsonNode repV5Cfg = previewCfg(author, appId, "member:reporter_zhang");
        Map<String, String> repV5Auth = Map.of("Authorization", "Bearer " + repV5Cfg.path("token").asText());
        assertThat(author.send("POST", "/cloud/" + appId + "/db/repair_orders",
                Map.of("device_code", "EQ-V5-DRAFT", "fault_desc", "编辑区回到V3规则", "status", "待接单"), repV5Auth).status()).isEqualTo(200);

        // (B) 尝试把线上切回从未上线的草稿 V5 → 403 PUBLISH_REVIEW_REQUIRED（不能绕过审批）
        assertThat(author.post("/api/apps/" + appId + "/versions/" + v5Id + "/rollback-live", Map.of()).status()).isEqualTo(403);

        // (C) 将线上切回曾上线的旧版 V3：先看预览说明，再执行切回！
        JsonNode rbPreview = author.ok(author.get("/api/apps/" + appId + "/versions/" + v3Id + "/rollback-preview"));
        assertThat(rbPreview.path("currentPublishedVersion").path("number").asInt()).isEqualTo(4);
        assertThat(rbPreview.path("targetVersion").path("number").asInt()).isEqualTo(3);
        assertThat(rbPreview.path("wasPublished").asBoolean()).isTrue();
        assertThat(rbPreview.path("canRollbackDirect").asBoolean()).isTrue();
        assertThat(rbPreview.path("dataHandling").asText()).contains("全部保留");

        JsonNode rbDone = author.ok(author.post("/api/apps/" + appId + "/versions/" + v3Id + "/rollback-live", Map.of()));
        assertThat(rbDone.path("publishedVersionNumber").asInt()).isEqualTo(3);
        assertThat(rbDone.path("restoredFromSnapshot").asBoolean()).isTrue();

        // 切回 V3 后核验：线上立刻恢复 V3 页面/规则/成员，且已有 6 条报修记录一条不丢！
        assertThat(reporter.ok(reporter.send("POST", "/__zhiye/db/repair_orders",
                Map.of("device_code", "EQ-007", "fault_desc", "切回V3后正常提单", "status", "待接单"), siteHeaders))
                .path("device_code").asText()).isEqualTo("EQ-007");
        assertThat(tech.send("POST", "/__zhiye/db/repair_dispatch",
                Map.of("order_code", "EQ-007", "technician", "tech_li", "note", "切回V3后再次被拒"), siteHeaders).status()).isEqualTo(403);
        assertThat(extraZhao.send("GET", "/__zhiye/db/repair_orders", null, siteHeaders).status()).isEqualTo(403);
        assertThat(author.ok(author.get("/api/apps/" + appId + "/cloud/console/repair_orders/rows")).path("total").asInt()).isEqualTo(7);

        // (D) 恢复业务数据（独立数据快照）：检查自动快照存在，手动创建快照，写入脏数据后恢复，验证数据精确回退且版本不变！
        JsonNode snapList = author.ok(author.get("/api/apps/" + appId + "/cloud/console/snapshots")).path("items");
        assertThat(snapList.toString()).contains("pre_publish").contains("pre_rollback");

        JsonNode manualSnap = author.ok(author.post("/api/apps/" + appId + "/cloud/console/snapshots",
                Map.of("label", "验收基线7条报修单")));
        String snapId = manualSnap.path("id").asText();
        assertThat(manualSnap.path("tableCounts").path("repair_orders").asInt()).isEqualTo(7);

        // 写入一条误操作脏数据
        author.ok(author.post("/api/apps/" + appId + "/cloud/console/repair_orders/rows",
                Map.of("device_code", "EQ-BAD", "fault_desc", "误录入脏数据", "status", "待接单")));
        assertThat(author.ok(author.get("/api/apps/" + appId + "/cloud/console/repair_orders/rows")).path("total").asInt()).isEqualTo(8);

        // 执行「恢复业务数据」
        JsonNode restoredData = author.ok(author.post("/api/apps/" + appId + "/cloud/console/snapshots/" + snapId + "/restore", Map.of()));
        assertThat(restoredData.path("ok").asBoolean()).isTrue();
        assertThat(restoredData.path("restoredCounts").path("repair_orders").asInt()).isEqualTo(7);
        assertThat(restoredData.path("preBackupSnapshotId").asText()).isNotBlank();

        // 验证脏数据已清除、7 条基线完整恢复、后续插入不冲突、且代码版本（线上 V3 / 草稿 V5）毫发无损！
        JsonNode rowsAfter = author.ok(author.get("/api/apps/" + appId + "/cloud/console/repair_orders/rows"));
        assertThat(rowsAfter.path("total").asInt()).isEqualTo(7);
        assertThat(rowsAfter.path("rows").toString()).doesNotContain("EQ-BAD").contains("EQ-001").contains("EQ-005");
        JsonNode nextInsert = author.ok(author.post("/api/apps/" + appId + "/cloud/console/repair_orders/rows",
                Map.of("device_code", "EQ-008", "fault_desc", "恢复后正常新增", "status", "待接单")));
        assertThat(nextInsert.path("id").asLong()).isGreaterThan(0L);

        JsonNode finalApp = author.ok(author.get("/api/apps/" + appId));
        assertThat(finalApp.path("publishedVersion").path("number").asInt()).isEqualTo(3);
        assertThat(finalApp.path("currentVersion").path("number").asInt()).isEqualTo(5);
    }

    @Test
    void reviewerCanChooseSubmittedSnapshotOnDriftAndAppsListExposesFailedDraftAlongsideLiveVersion() {
        Client author = loginSso("author");
        Client alice = loginSso("member_alice");
        Client sneakyBob = loginSso("sneaky_bob");

        JsonNode app = author.ok(author.post("/api/apps", Map.of("prompt", "点检记录表", "name", "点检记录表")));
        String appId = app.path("id").asText();
        assertThat(author.waitTask(app.path("activeTask").path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode gen = author.ok(author.post("/api/apps/" + appId + "/generate", Map.of()));
        assertThat(author.waitTask(gen.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");

        // 提审时只放开 member_alice
        author.ok(author.put("/api/apps/" + appId + "/access", Map.of(
                "level", "members",
                "members", List.of("member_alice"),
                "admins", List.of()
        )));
        JsonNode preq = author.ok(author.post("/api/apps/" + appId + "/publish-requests", Map.of(
                "form", regForm("点检记录表", "仅对 member_alice 开放。")
        )));
        String reqId = preq.path("id").asText();

        // 提审后作者偷偷加上 sneaky_bob
        author.ok(author.put("/api/apps/" + appId + "/access", Map.of(
                "level", "members",
                "members", List.of("member_alice", "sneaky_bob"),
                "admins", List.of()
        )));

        // 审批人选择 applyMode="submitted"（严格按提审时快照发布，拒绝提审后新增的 sneaky_bob！）
        JsonNode approved = author.ok(author.post("/api/admin/publish-requests/" + reqId + "/approve",
                Map.of("comment", "严格按提审快照生效，不采纳提审后私自新增的成员", "applyMode", "submitted")));
        assertThat(approved.path("ok").asBoolean()).isTrue();
        assertThat(approved.path("applyMode").asText()).isEqualTo("submitted");

        String host = approved.path("siteUrl").asText().replace("http://", "").replace("/", "").replace(":8083", ":" + port);
        assertThat(enterSite(alice, host, "/").status()).isEqualTo(200);
        assertThat(enterSite(sneakyBob, host, "/").status()).isEqualTo(403);

        // 模拟新一轮草稿修改任务失败：桌面列表 /api/apps 必须同时返回线上版本信息 + latestTask.status=FAILED + siteUrl
        String failedTaskId = com.tcl.csot.zhiye.util.Ids.newId("task");
        String wsId = jdbc.sql("select workspace_id from app where id = ?").param(appId).query(String.class).single();
        jdbc.sql("""
                insert into task (id, app_id, workspace_id, type, status, error_code, error_message, created_at, finished_at)
                values (?, ?, ?, 'modify', 'FAILED', 'BUILD_FAILED', '模拟新一轮草稿修改构建失败', now() + interval '5 seconds', now() + interval '6 seconds')
                """).params(failedTaskId, appId, wsId).update();

        JsonNode list = author.ok(author.get("/api/apps"));
        JsonNode found = null;
        for (JsonNode it : list) {
            if (appId.equals(it.path("id").asText())) { found = it; break; }
        }
        assertThat(found).isNotNull();
        assertThat(found.path("publishedVersion").path("number").asInt()).isEqualTo(1);
        assertThat(found.path("siteUrl").asText()).isNotBlank();
        assertThat(found.path("latestTask").path("status").asText()).isEqualTo("FAILED");
        assertThat(found.path("latestTask").path("errorMessage").asText()).contains("模拟新一轮草稿修改构建失败");
        // 发布状态与运行健康状态分离：仅有发布记录的静态站点 liveHealth.status=unknown, source=publish_record
        assertThat(found.path("liveHealth").path("status").asText()).isEqualTo("unknown");
        assertThat(found.path("liveHealth").path("source").asText()).isEqualTo("publish_record");
    }

    @Test
    void restoreAbortsAndPreservesDataWhenPreRestoreBackupExceedsLimit() {
        Client author = loginSso("author");
        JsonNode app = author.ok(author.post("/api/apps", Map.of("prompt", "超限恢复保护验证", "name", "超限恢复保护验证")));
        String appId = app.path("id").asText();
        assertThat(author.waitTask(app.path("activeTask").path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode gen = author.ok(author.post("/api/apps/" + appId + "/generate", Map.of()));
        assertThat(author.waitTask(gen.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        String v1Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();

        JsonNode saveSchema = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v1Id,
                "files", List.of(
                        Map.of("path", "cloud/schema.sql", "content", SCHEMA_V3),
                        Map.of("path", "cloud/policies.json", "content", POLICIES_V3)
                )
        )));
        assertThat(author.waitTask(saveSchema.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        author.ok(author.post("/api/apps/" + appId + "/cloud/enable", Map.of()));

        // 基线数据 2 条并创建手动快照 S1
        author.ok(author.post("/api/apps/" + appId + "/cloud/console/repair_orders/rows",
                Map.of("device_code", "BASE-01", "fault_desc", "基线记录1", "status", "待接单")));
        author.ok(author.post("/api/apps/" + appId + "/cloud/console/repair_orders/rows",
                Map.of("device_code", "BASE-02", "fault_desc", "基线记录2", "status", "待接单")));
        JsonNode snap = author.ok(author.post("/api/apps/" + appId + "/cloud/console/snapshots", Map.of("label", "基线2条")));
        String snapId = snap.path("id").asText();

        // 通过真实 Postgres 写入超过 10,000 行上限的数据 + 哨兵行，触发恢复前自动备份超限
        String schemaName = cloudService.forSite(appId).schema();
        jdbc.sql("insert into \"" + schemaName + "\".\"repair_orders\" (device_code, fault_desc, status) "
                + "select 'BULK-' || g, '大批量数据', '待接单' from generate_series(1, 10001) g").update();
        jdbc.sql("insert into \"" + schemaName + "\".\"repair_orders\" (device_code, fault_desc, status) "
                + "values ('KEEP-ME-OVERSIZE', '超限中止时必须原样保留', '处理中')").update();
        long countBefore = jdbc.sql("select count(*) from \"" + schemaName + "\".\"repair_orders\"").query(Long.class).single();
        assertThat(countBefore).isEqualTo(10004L);

        // 发起恢复：必须因恢复前备份超限而中止（409 PRE_RESTORE_BACKUP_OVERSIZE），绝不清表回写！
        var aborted = author.post("/api/apps/" + appId + "/cloud/console/snapshots/" + snapId + "/restore", Map.of());
        assertThat(aborted.status()).isEqualTo(409);
        assertThat(aborted.json().path("code").asText()).isEqualTo("PRE_RESTORE_BACKUP_OVERSIZE");
        assertThat(aborted.json().path("message").asText()).contains("未执行恢复").contains("原表业务数据已完全保留");

        // 核对原表数据 100% 完好保留（行数与哨兵行纹丝不动）
        long countAfterAbort = jdbc.sql("select count(*) from \"" + schemaName + "\".\"repair_orders\"").query(Long.class).single();
        assertThat(countAfterAbort).isEqualTo(10004L);
        long sentinel = jdbc.sql("select count(*) from \"" + schemaName + "\".\"repair_orders\" where device_code = 'KEEP-ME-OVERSIZE'")
                .query(Long.class).single();
        assertThat(sentinel).isEqualTo(1L);

        // 清理超限行后重新执行恢复：备份成功时现有恢复流程继续正常可用
        jdbc.sql("delete from \"" + schemaName + "\".\"repair_orders\" where device_code like 'BULK-%'").update();
        JsonNode okRestore = author.ok(author.post("/api/apps/" + appId + "/cloud/console/snapshots/" + snapId + "/restore", Map.of()));
        assertThat(okRestore.path("ok").asBoolean()).isTrue();
        assertThat(okRestore.path("restoredCounts").path("repair_orders").asInt()).isEqualTo(2);
        assertThat(okRestore.path("preBackupSnapshotId").asText()).isNotBlank();
        long countAfterSuccess = jdbc.sql("select count(*) from \"" + schemaName + "\".\"repair_orders\"").query(Long.class).single();
        assertThat(countAfterSuccess).isEqualTo(2L);
    }

    @Test
    void restoreAbortsAndPreservesDataWhenPreRestoreBackupFailsWithException() {
        Client author = loginSso("author");
        JsonNode app = author.ok(author.post("/api/apps", Map.of("prompt", "备份异常保护验证", "name", "备份异常保护验证")));
        String appId = app.path("id").asText();
        assertThat(author.waitTask(app.path("activeTask").path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode gen = author.ok(author.post("/api/apps/" + appId + "/generate", Map.of()));
        assertThat(author.waitTask(gen.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        String v1Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();

        JsonNode saveSchema = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v1Id,
                "files", List.of(
                        Map.of("path", "cloud/schema.sql", "content", SCHEMA_V3),
                        Map.of("path", "cloud/policies.json", "content", POLICIES_V3)
                )
        )));
        assertThat(author.waitTask(saveSchema.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        author.ok(author.post("/api/apps/" + appId + "/cloud/enable", Map.of()));

        author.ok(author.post("/api/apps/" + appId + "/cloud/console/repair_orders/rows",
                Map.of("device_code", "SNAP-01", "fault_desc", "初始记录", "status", "待接单")));
        JsonNode snap = author.ok(author.post("/api/apps/" + appId + "/cloud/console/snapshots", Map.of("label", "初始1条")));
        String snapId = snap.path("id").asText();

        author.ok(author.post("/api/apps/" + appId + "/cloud/console/repair_orders/rows",
                Map.of("device_code", "KEEP-ON-ERR-1", "fault_desc", "备份异常时不可被清空", "status", "处理中")));
        author.ok(author.post("/api/apps/" + appId + "/cloud/console/repair_orders/rows",
                Map.of("device_code", "KEEP-ON-ERR-2", "fault_desc", "备份异常时不可被清空2", "status", "处理中")));

        String schemaName = cloudService.forSite(appId).schema();
        // 情况 A：模拟快照写入阶段数据库异常（真实 PG 触发器阻断 pre_restore 快照写入）
        jdbc.sql("""
                create or replace function fail_pre_restore_snap_fn() returns trigger as $$
                begin
                  if new.trigger_kind = 'pre_restore' then
                    raise exception 'simulated snapshot storage IO failure';
                  end if;
                  return new;
                end;
                $$ language plpgsql
                """).update();
        jdbc.sql("drop trigger if exists trg_fail_pre_restore_snap on app_cloud_data_snapshot").update();
        jdbc.sql("create trigger trg_fail_pre_restore_snap before insert on app_cloud_data_snapshot "
                + "for each row execute function fail_pre_restore_snap_fn()").update();
        try {
            var aborted = author.post("/api/apps/" + appId + "/cloud/console/snapshots/" + snapId + "/restore", Map.of());
            assertThat(aborted.status()).isEqualTo(409);
            assertThat(aborted.json().path("code").asText()).isEqualTo("PRE_RESTORE_BACKUP_FAILED");
            assertThat(aborted.json().path("message").asText()).contains("未执行恢复").contains("原表业务数据已完全保留");

            // 原表 3 条记录完全保留
            assertThat(jdbc.sql("select count(*) from \"" + schemaName + "\".\"repair_orders\"").query(Long.class).single()).isEqualTo(3L);
            assertThat(jdbc.sql("select count(*) from \"" + schemaName + "\".\"repair_orders\" where device_code in ('KEEP-ON-ERR-1','KEEP-ON-ERR-2')")
                    .query(Long.class).single()).isEqualTo(2L);
        } finally {
            jdbc.sql("drop trigger if exists trg_fail_pre_restore_snap on app_cloud_data_snapshot").update();
            jdbc.sql("drop function if exists fail_pre_restore_snap_fn()").update();
        }

        // 情况 B：模拟某张已登记表备份读取失败（缺表异常），同样必须中止恢复且保留其他表数据
        jdbc.sql("insert into app_cloud_table (app_id, name, columns, policy) values (?, 'ghost_broken_table', '{\"x\":\"text\"}'::jsonb, '{\"preset\":\"shared\"}'::jsonb)")
                .param(appId).update();
        try {
            var abortedRead = author.post("/api/apps/" + appId + "/cloud/console/snapshots/" + snapId + "/restore", Map.of());
            assertThat(abortedRead.status()).isEqualTo(409);
            assertThat(abortedRead.json().path("code").asText()).isEqualTo("PRE_RESTORE_BACKUP_FAILED");
            assertThat(abortedRead.json().path("message").asText()).contains("ghost_broken_table").contains("未执行恢复");
            assertThat(jdbc.sql("select count(*) from \"" + schemaName + "\".\"repair_orders\"").query(Long.class).single()).isEqualTo(3L);
        } finally {
            jdbc.sql("delete from app_cloud_table where app_id = ? and name = 'ghost_broken_table'").param(appId).update();
        }

        // 故障解除后：恢复前自动备份成功，恢复顺利完成
        JsonNode restored = author.ok(author.post("/api/apps/" + appId + "/cloud/console/snapshots/" + snapId + "/restore", Map.of()));
        assertThat(restored.path("ok").asBoolean()).isTrue();
        assertThat(restored.path("restoredCounts").path("repair_orders").asInt()).isEqualTo(1);
        assertThat(restored.path("preBackupSnapshotId").asText()).isNotBlank();
        assertThat(jdbc.sql("select count(*) from \"" + schemaName + "\".\"repair_orders\"").query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    void legacyAppUpgradeDoesNotInheritV4DraftChangesAndListsManualReviewItems() {
        Client author = loginSso("author");
        Client reporter = loginSso("reporter_zhang");
        Client tech = loginSso("tech_li");

        String schemaV4WithExtraTable = SCHEMA_V4 + """
                -- V4 草稿新增的维修审计表（V3 并不存在）
                create table repair_logs (
                  order_code text,
                  action text
                );
                """;
        String policiesV4WithExtraMenu = """
                {
                  "menus": [
                    { "key": "report", "label": "设备报修", "path": "/report" },
                    { "key": "repair_bench", "label": "维修工作台", "path": "/bench" },
                    { "key": "audit_log", "label": "审计日志", "path": "/audit" }
                  ],
                  "roles": [
                    { "key": "reporter", "label": "报修人", "menus": ["report"] },
                    { "key": "technician", "label": "维修员", "menus": ["repair_bench"] },
                    { "key": "auditor", "label": "审计员", "menus": ["audit_log"] }
                  ],
                  "tables": {
                    "repair_orders": {
                      "preset": "own_admin_read",
                      "allowMenus": ["report", "repair_bench"],
                      "fields": {
                        "device_code": { "required": true },
                        "fault_desc": { "required": true },
                        "urgency_level": { "required": true, "enum": ["普通", "紧急", "停线"] }
                      }
                    },
                    "repair_dispatch": {
                      "preset": "shared",
                      "allowMenus": ["repair_bench"]
                    },
                    "repair_logs": {
                      "preset": "shared",
                      "allowMenus": ["audit_log"]
                    }
                  }
                }
                """;

        // 构造老应用：V1 → V2 → V3（上线版）→ V4（草稿已经改了表结构、新增表 repair_logs、改了表策略与菜单）
        JsonNode app = author.ok(author.post("/api/apps", Map.of("prompt", "老应用升级隔离验证", "name", "老应用升级隔离验证")));
        String appId = app.path("id").asText();
        assertThat(author.waitTask(app.path("activeTask").path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode gen = author.ok(author.post("/api/apps/" + appId + "/generate", Map.of()));
        assertThat(author.waitTask(gen.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        String v1Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();

        JsonNode saveV2 = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v1Id,
                "files", List.of(Map.of("path", "src/v.ts", "content", "export const V = 2;\n"))
        )));
        assertThat(author.waitTask(saveV2.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        String v2Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();

        JsonNode saveV3 = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v2Id,
                "files", List.of(
                        Map.of("path", "cloud/schema.sql", "content", SCHEMA_V3),
                        Map.of("path", "cloud/policies.json", "content", POLICIES_V3)
                )
        )));
        assertThat(author.waitTask(saveV3.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        String v3Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();
        author.ok(author.post("/api/apps/" + appId + "/cloud/enable", Map.of()));

        // 推进到 V4 草稿并同步草稿云表
        JsonNode saveV4 = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v3Id,
                "files", List.of(
                        Map.of("path", "cloud/schema.sql", "content", schemaV4WithExtraTable),
                        Map.of("path", "cloud/policies.json", "content", policiesV4WithExtraMenu)
                )
        )));
        assertThat(author.waitTask(saveV4.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        String v4Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();

        // 模拟老版本升级前（V75 盲回填后、V76 纠正前）的数据库状态：
        // V3 已上线、V4 是当前草稿、无 app_release_snapshot、app_cloud_table 已被 V75 盲回填了 V4 的 columns/policy，
        // app_site_access 混合了 V3 成员与 V4 草稿新增的 audit_log 菜单授权
        author.ok(author.put("/api/apps/" + appId + "/access", Map.of(
                "level", "members",
                "members", List.of("reporter_zhang", "tech_li", "tech_wang"),
                "admins", List.of(),
                "rbac", Map.of(
                        "menus", List.of(),
                        "roles", List.of(),
                        "memberGrants", Map.of(
                                "reporter_zhang", Map.of("menus", List.of(), "roles", List.of("reporter")),
                                "tech_li", Map.of("menus", List.of("audit_log"), "roles", List.of("technician"))
                        )
                )
        )));
        jdbc.sql("update app set published_version_id = ?, current_version_id = ?, published_cloud_state = 'uninitialized', published_reconcile_audit = null where id = ?")
                .params(v3Id, v4Id, appId).update();
        jdbc.sql("delete from app_release_snapshot where app_id = ?").param(appId).update();
        // 模拟 V75 盲回填把 V4 的 columns/policy 写进了 published_*
        jdbc.sql("update app_cloud_table set published_columns = columns, published_policy = policy where app_id = ?").param(appId).update();
        // 执行 V76 的纠偏 SQL（剥离分叉老应用的盲回填），再执行对齐逻辑
        jdbc.sql("""
                update app_cloud_table t
                set published_columns = null, published_policy = null
                from app a
                where t.app_id = a.id
                  and a.id = ?
                  and a.published_version_id is not null
                  and a.published_version_id <> a.current_version_id
                  and a.published_cloud_state = 'uninitialized'
                  and not exists (select 1 from app_release_snapshot s where s.app_id = a.id and s.version_id = a.published_version_id)
                """).param(appId).update();
        cloudService.invalidateMetaCache(appId);

        Map<String, Object> audit = cloudService.reconcileLegacyPublishedApp(appId);
        assertThat(audit).isNotNull();
        assertThat(audit.get("reconstructedFromGit")).isEqualTo(true);
        assertThat(audit.get("requiresManualReview")).isEqualTo(true);

        // 1. 验证线上 V3 绝未继承 V4 草稿差异：
        // - 线上表清单只有 V3 的 repair_orders 与 repair_dispatch，没有 V4 新增表 repair_logs
        List<String> pubTableNames = cloudService.tables(appId, true).stream().map(t -> String.valueOf(t.get("name"))).toList();
        assertThat(pubTableNames).containsExactly("repair_dispatch", "repair_orders");
        // - 草稿表清单仍保留全部 3 张表（repair_dispatch / repair_logs / repair_orders）
        List<String> draftTableNames = cloudService.tables(appId, false).stream().map(t -> String.valueOf(t.get("name"))).toList();
        assertThat(draftTableNames).containsExactly("repair_dispatch", "repair_logs", "repair_orders");

        String slug = jdbc.sql("select slug from app where id = ?").param(appId).query(String.class).single();
        String host = slug + ".localhost:" + port;
        Map<String, String> siteHeaders = Map.of("Host", host, "X-Zhiye-Request", "1");
        assertThat(enterSite(reporter, host, "/").status()).isEqualTo(200);
        assertThat(enterSite(tech, host, "/").status()).isEqualTo(200);

        // - V3 线上报修人不传 V4 新增必填字段 urgency_level 仍可正常提单，且不泄漏 urgency_level 列
        JsonNode liveOrder = reporter.ok(reporter.send("POST", "/__zhiye/db/repair_orders",
                Map.of("device_code", "LEG-01", "fault_desc", "老应用V3正常报修", "status", "待接单"), siteHeaders));
        assertThat(liveOrder.path("device_code").asText()).isEqualTo("LEG-01");
        assertThat(liveOrder.has("urgency_level")).isFalse();

        // - V3 线上维修员仍按 V3 策略受限（repair_dispatch 为 admin_write 不可写，repair_orders 不可读），且 V4 新增表 repair_logs 返回 404
        assertThat(tech.send("POST", "/__zhiye/db/repair_dispatch",
                Map.of("order_code", "LEG-01", "technician", "tech_li", "note", "尝试越权"), siteHeaders).status()).isEqualTo(403);
        assertThat(tech.send("GET", "/__zhiye/db/repair_orders", null, siteHeaders).status()).isEqualTo(403);
        assertThat(tech.send("GET", "/__zhiye/db/repair_logs", null, siteHeaders).status()).isEqualTo(404);

        // - V3 线上用户身份视图已剔除 V4 新增的 audit_log 菜单
        JsonNode techMe = tech.ok(tech.send("GET", "/__zhiye/me", null, siteHeaders));
        assertThat(techMe.path("user").path("menus").toString()).contains("repair_bench").doesNotContain("audit_log");

        // 2. 验证历史无法可靠还原的差异已明确列出在访问配置与发布预检接口中供人工核对
        JsonNode accessView = author.ok(author.get("/api/apps/" + appId + "/access"));
        JsonNode auditNode = accessView.path("legacyReconcileAudit");
        assertThat(auditNode.path("requiresManualReview").asBoolean()).isTrue();
        assertThat(auditNode.path("isolatedDraftDiffs").toString())
                .contains("urgency_level")
                .contains("repair_logs")
                .contains("audit_log");
        assertThat(auditNode.path("manualReviewItems").toString())
                .contains("site_access_history_unavailable")
                .contains("table_policy_console_override_uncertain")
                .contains("tech_wang");

        JsonNode relPreview = author.ok(author.get("/api/apps/" + appId + "/release-preview"));
        assertThat(relPreview.path("legacyReconcileAudit").path("manualReviewItems").size()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void liveV3WithoutCloudTablesStaysEmptyWhenV4EnablesCloudAndCreatesTables() {
        Client author = loginSso("author");

        // 1. V3 已上线且完全没有云表（未启用云服务、无 cloud/schema.sql）
        JsonNode app = author.ok(author.post("/api/apps", Map.of("prompt", "纯静态转云表升级验证", "name", "纯静态转云表升级验证")));
        String appId = app.path("id").asText();
        assertThat(author.waitTask(app.path("activeTask").path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode gen = author.ok(author.post("/api/apps/" + appId + "/generate", Map.of()));
        assertThat(author.waitTask(gen.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        String v1Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();

        // 推进到 V3（无云表）并审核发布上线
        JsonNode saveV2 = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v1Id,
                "files", List.of(Map.of("path", "src/note.ts", "content", "export const N = 2;\n"))
        )));
        assertThat(author.waitTask(saveV2.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        String v2Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();

        JsonNode saveV3 = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v2Id,
                "files", List.of(Map.of("path", "src/note.ts", "content", "export const N = 3;\n"))
        )));
        assertThat(author.waitTask(saveV3.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        String v3Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();
        assertThat(cloudService.isOn(appId)).isFalse();

        JsonNode preqV3 = author.ok(author.post("/api/apps/" + appId + "/publish-requests", Map.of(
                "form", regForm("纯静态转云表升级验证", "V3 纯前端站点上线，无云数据库。")
        )));
        JsonNode pubV3 = author.ok(author.post("/api/admin/publish-requests/" + preqV3.path("id").asText() + "/approve",
                Map.of("comment", "V3 无云表上线通过")));
        String host = pubV3.path("siteUrl").asText().replace("http://", "").replace("/", "").replace(":8083", ":" + port);
        Map<String, String> siteHeaders = Map.of("Host", host, "X-Zhiye-Request", "1");

        // 验证数据库状态：V3 已显式初始化为空云表快照
        String cloudState = jdbc.sql("select published_cloud_state from app where id = ?").param(appId).query(String.class).single();
        assertThat(cloudState).isEqualTo("initialized");
        assertThat(cloudService.tables(appId, true)).isEmpty();

        // 2. V4 草稿首次新增 cloud/schema.sql、启用云服务并建表（但尚未发布 V4！）
        JsonNode saveV4 = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v3Id,
                "files", List.of(
                        Map.of("path", "cloud/schema.sql", "content", """
                                create table repair_orders (
                                  device_code text,
                                  fault_desc text
                                );
                                """),
                        Map.of("path", "cloud/policies.json", "content", """
                                { "tables": { "repair_orders": { "preset": "shared" } } }
                                """)
                )
        )));
        assertThat(author.waitTask(saveV4.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        author.ok(author.post("/api/apps/" + appId + "/cloud/enable", Map.of()));

        // 核心验收：发布 V4 之前，草稿已有 repair_orders，但线上 V3 的表清单必须一直为空，且线上数据接口绝不能使用 V4 草稿表！
        assertThat(cloudService.tables(appId, false)).extracting(t -> String.valueOf(t.get("name"))).containsExactly("repair_orders");
        assertThat(cloudService.tables(appId, true)).isEmpty();
        assertThat(cloudService.readPublishedSchemaSnapshot(appId).schemas()).isEmpty();
        assertThat(cloudService.hasPublishedCloudTables(appId)).isFalse();

        // 线上 V3 数据接口读写 V4 草稿表必须返回 404（绝不回读草稿分支）
        assertThat(author.send("GET", "/__zhiye/db/repair_orders", null, siteHeaders).status()).isEqualTo(404);
        assertThat(author.send("POST", "/__zhiye/db/repair_orders",
                Map.of("device_code", "LEAK-TEST", "fault_desc", "不应被V3写入"), siteHeaders).status()).isEqualTo(404);

        // V4 预览接口使用草稿表正常可用
        JsonNode v4Preview = previewCfg(author, appId, "admin");
        String v4Tok = v4Preview.path("token").asText();
        JsonNode previewInsert = author.ok(author.send("POST", "/cloud/" + appId + "/db/repair_orders",
                Map.of("device_code", "V4-DRAFT-01", "fault_desc", "V4预览正常写入"),
                Map.of("Authorization", "Bearer " + v4Tok)));
        assertThat(previewInsert.path("device_code").asText()).isEqualTo("V4-DRAFT-01");

        // 3. 正式发布 V4 后，线上才开放 repair_orders
        JsonNode preqV4 = author.ok(author.post("/api/apps/" + appId + "/publish-requests", Map.of(
                "form", regForm("纯静态转云表升级验证", "V4 首次启用云表 repair_orders。")
        )));
        author.ok(author.post("/api/admin/publish-requests/" + preqV4.path("id").asText() + "/approve",
                Map.of("comment", "V4 启用云表上线通过")));

        assertThat(cloudService.tables(appId, true)).extracting(t -> String.valueOf(t.get("name"))).containsExactly("repair_orders");
        assertThat(author.send("GET", "/__zhiye/db/repair_orders", null, siteHeaders).status()).isEqualTo(200);

        // 4. 再将线上切回原本没有云表的 V3：线上表清单回到空且 /__zhiye/db/repair_orders 再次返回 404，草稿数据完好保留
        author.ok(author.post("/api/apps/" + appId + "/versions/" + v3Id + "/rollback-live", Map.of()));
        assertThat(cloudService.tables(appId, true)).isEmpty();
        assertThat(author.send("GET", "/__zhiye/db/repair_orders", null, siteHeaders).status()).isEqualTo(404);
        assertThat(author.ok(author.get("/api/apps/" + appId + "/cloud/console/repair_orders/rows")).path("total").asInt()).isEqualTo(1);
    }
}
