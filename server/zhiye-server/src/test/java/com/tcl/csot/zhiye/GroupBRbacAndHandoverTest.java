package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.entity.SsoUser;
import com.tcl.csot.zhiye.service.cloud.AccessService;
import com.tcl.csot.zhiye.service.cloud.CloudPolicy;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Group B 端到端集成验收：
 * 1. 三角色设备报修台账声明式行级 RBAC（单表 repair_orders：ownerField=created_by + assigneeField=assignee + readAllRoles=[supervisor]），
 *    覆盖线上站点、预览身份切换（解析真实 app_user.id）、应用 AI 助手数据视图、V4 草稿升级/正式发布/线上回退至 V3 全程不越权不丢数；
 * 2. 应用交接前 6 大类就绪度检查、单应用转移交接报告 + 系统通知、接收方接手后实时体检（含原子回滚写探针）与修复后恢复 readyForProduction=true。
 */
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/zhiye_test?currentSchema=ctx_group_b",
        "spring.flyway.schemas=ctx_group_b",
        "zhiye.auth.mode=sso",
        "zhiye.auth.sso.user-info-url={self}/test-sso/self",
        "zhiye.auth.sso.gateway-url={self}/test-sso",
        "zhiye.admin.allow-login-names=author",
        "zhiye.workspace.max-apps=1000"
})
class GroupBRbacAndHandoverTest extends IntegrationTest {

    @Autowired
    CloudService cloudService;

    @Autowired
    AccessService accessService;

    @Autowired
    JdbcClient jdbc;

    private static final String REPAIR_SCHEMA = """
            -- 设备报修工单台账
            create table repair_orders (
              device_code text not null,
              fault_desc text not null,
              assignee text,
              status text not null,
              repair_cost int
            );
            """;

    private static final String REPAIR_POLICIES = """
            {
              "menus": [
                { "key": "report", "label": "设备报修", "path": "/report" },
                { "key": "repair_bench", "label": "维修工作台", "path": "/bench" },
                { "key": "dept_summary", "label": "部门汇总", "path": "/summary" }
              ],
              "roles": [
                { "key": "reporter", "label": "报修人", "menus": ["report"] },
                { "key": "technician", "label": "维修员", "menus": ["repair_bench"] },
                { "key": "supervisor", "label": "主管", "menus": ["dept_summary"] }
              ],
              "tables": {
                "repair_orders": {
                  "preset": "own_admin_read",
                  "ownerField": "created_by",
                  "assigneeField": "assignee",
                  "readAllRoles": ["supervisor"],
                  "readMenus": ["report", "repair_bench", "dept_summary"],
                  "writeMenus": ["report", "repair_bench"],
                  "fields": {
                    "device_code": { "required": true },
                    "status": { "enum": ["待接单", "已接单", "维修中", "已完成"] }
                  }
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

    private SsoUser loadUser(String login) {
        return jdbc.sql("""
                select id, sso_user_id, login_name, real_name, email, tenant_num
                from app_user
                where lower(login_name) = lower(?)
                order by last_login_at desc nulls last, created_at desc
                limit 1
                """).param(login)
                .query((rs, i) -> new SsoUser(
                        rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6)))
                .single();
    }

    private Client.Res enterSite(Client visitor, String host, String path) {
        var first = visitor.getWithHost(path, host);
        if (first.status() != 302) return first;
        URI start = URI.create(first.raw().headers().firstValue("Location").orElseThrow());
        var toSite = visitor.get(start.getRawPath() + (start.getRawQuery() == null ? "" : "?" + start.getRawQuery()));
        if (toSite.status() != 302) return toSite;
        URI finish = URI.create(toSite.raw().headers().firstValue("Location").orElseThrow());
        if (finish.getRawPath().startsWith("/login")) return toSite;
        var back = visitor.getWithHost(finish.getRawPath() + (finish.getRawQuery() == null ? "" : "?" + finish.getRawQuery()), host);
        assertThat(back.status()).isEqualTo(302);
        return visitor.getWithHost(path, host);
    }

    private JsonNode previewCfg(Client c, String appId, String as) {
        String url = local(c.ok(c.get("/api/apps/" + appId)).path("previewUrl").asText());
        String html = c.get(url + (url.contains("?") ? "&" : "?") + "__as=" + as).body();
        Matcher m = Pattern.compile("window.__ZHIYE_CLOUD__=(\\{.*?\\});</script>").matcher(html);
        assertThat(m.find()).as("预览页注入云服务配置：" + url).isTrue();
        return Json.read(m.group(1));
    }

    private String toSiteHost(String siteUrl) {
        URI u = URI.create(siteUrl);
        return u.getHost() + ":" + port;
    }

    private String[] buildRepairAppToV3(Client author, String title) {
        String appId = author.createApp(title).path("id").asText();
        assertThat(author.waitTask(author.ok(author.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");
        String v1Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();

        JsonNode saveV2 = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v1Id,
                "files", List.of(Map.of("path", "src/filterBar.ts", "content", "export const FILTER_BAR = 'v2-init';\n"))
        )));
        assertThat(author.waitTask(saveV2.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        String v2Id = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();

        JsonNode saveV3 = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v2Id,
                "files", List.of(
                        Map.of("path", "src/filterBar.ts", "content", "export const FILTER_BAR = 'v3-basic';\n"),
                        Map.of("path", "cloud/schema.sql", "content", REPAIR_SCHEMA),
                        Map.of("path", "cloud/policies.json", "content", REPAIR_POLICIES)
                )
        )));
        assertThat(author.waitTask(saveV3.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode appV3 = author.ok(author.get("/api/apps/" + appId));
        String v3Id = appV3.path("currentVersion").path("id").asText();
        assertThat(appV3.path("currentVersion").path("number").asInt()).isEqualTo(3);

        author.ok(author.post("/api/apps/" + appId + "/cloud/enable", Map.of()));
        return new String[]{appId, v3Id};
    }

    @Test
    void threeRoleRepairLedgerAcrossSiteDbAssistantUpgradeAndRollback() {
        // 先校验 policies.json 声明式字段合法性检查（未知 assigneeField 被拒绝）
        String badErr = CloudService.checkSchema(REPAIR_SCHEMA, """
                { "tables": { "repair_orders": { "preset": "own_admin_read", "assigneeField": "no_such_col" } } }
                """);
        assertThat(badErr).isNotNull().contains("assigneeField");
        assertThat(CloudService.checkSchema(REPAIR_SCHEMA, REPAIR_POLICIES)).isNull();

        // 校验 readRoles / writeRoles 门禁回退语义
        CloudPolicy.TablePolicy roleGated = CloudPolicy.TablePolicy.fromJson(Json.read("""
                {
                  "preset": "own_admin_read",
                  "readRoles": ["reporter", "supervisor"],
                  "writeRoles": ["reporter"],
                  "readAllRoles": ["supervisor"]
                }
                """));
        CloudPolicy.Who supOnly = new CloudPolicy.Who("u_sup", "sup", "主管", false, null, Set.of("supervisor"), Set.of(), false);
        CloudPolicy.Who repOnly = new CloudPolicy.Who("u_rep", "rep", "报修人", false, null, Set.of("reporter"), Set.of(), false);
        assertThat(roleGated.canRead(supOnly)).isTrue();
        assertThat(roleGated.canWrite(supOnly)).isFalse();
        assertThat(roleGated.canRead(repOnly)).isTrue();
        assertThat(roleGated.canWrite(repOnly)).isTrue();

        // 登录各角色账号
        Client author = loginSso("author");
        Client reporterZhang = loginSso("reporter_zhang");
        Client reporterOther = loginSso("reporter_other");
        Client techLi = loginSso("tech_li");
        Client techWang = loginSso("tech_wang");
        Client supervisorChen = loginSso("supervisor_chen");

        String[] created = buildRepairAppToV3(author, "三角色设备报修台账");
        String appId = created[0];
        String v3Id = created[1];

        // 配置指定人员与 3 角色授权
        Map<String, Object> memberGrants = new LinkedHashMap<>();
        memberGrants.put("reporter_zhang", Map.of("menus", List.of(), "roles", List.of("reporter")));
        memberGrants.put("reporter_other", Map.of("menus", List.of(), "roles", List.of("reporter")));
        memberGrants.put("tech_li", Map.of("menus", List.of(), "roles", List.of("technician")));
        memberGrants.put("tech_wang", Map.of("menus", List.of(), "roles", List.of("technician")));
        memberGrants.put("supervisor_chen", Map.of("menus", List.of(), "roles", List.of("supervisor")));

        JsonNode accessView = author.ok(author.put("/api/apps/" + appId + "/cloud/console/access", Map.of(
                "level", "members",
                "members", List.of("reporter_zhang", "reporter_other", "tech_li", "tech_wang", "supervisor_chen"),
                "admins", List.of(),
                "rbac", Map.of("menus", List.of(), "roles", List.of(), "memberGrants", memberGrants)
        )));

        // 核验 tablePolicySummaries 暴露了新声明字段
        JsonNode tpSummary = accessView.path("tablePolicies").get(0);
        assertThat(tpSummary.path("table").asText()).isEqualTo("repair_orders");
        assertThat(tpSummary.path("ownerField").asText()).isEqualTo("created_by");
        assertThat(tpSummary.path("assigneeField").asText()).isEqualTo("assignee");
        assertThat(tpSummary.path("readAllRoles")).extracting(JsonNode::asText).containsExactly("supervisor");
        assertThat(tpSummary.has("readRoles")).isTrue();
        assertThat(tpSummary.has("writeRoles")).isTrue();
        assertThat(tpSummary.has("readAllMenus")).isTrue();

        // 正式发布 V3
        JsonNode pubV3 = author.ok(author.post("/api/apps/" + appId + "/publish", Map.of()));
        String host = toSiteHost(pubV3.path("siteUrl").asText());
        Map<String, String> siteHeaders = Map.of("Host", host, "X-Zhiye-Request", "1");
        Map<String, String> hostOnly = Map.of("Host", host);

        assertThat(enterSite(reporterZhang, host, "/").status()).isEqualTo(200);
        assertThat(enterSite(reporterOther, host, "/").status()).isEqualTo(200);
        assertThat(enterSite(techLi, host, "/").status()).isEqualTo(200);
        assertThat(enterSite(techWang, host, "/").status()).isEqualTo(200);
        assertThat(enterSite(supervisorChen, host, "/").status()).isEqualTo(200);

        // 1) reporter_zhang 提交 2 条工单（EQ-A 指派 tech_li，EQ-B 指派 tech_wang）；另一报修人提交 EQ-C（指派 tech_wang）
        JsonNode eqA = reporterZhang.ok(reporterZhang.send("POST", "/__zhiye/db/repair_orders",
                Map.of("device_code", "EQ-A", "fault_desc", "主轴异响", "assignee", "tech_li", "status", "待接单", "repair_cost", 100),
                siteHeaders));
        JsonNode eqB = reporterZhang.ok(reporterZhang.send("POST", "/__zhiye/db/repair_orders",
                Map.of("device_code", "EQ-B", "fault_desc", "传感器漂移", "assignee", "tech_wang", "status", "待接单", "repair_cost", 200),
                siteHeaders));
        JsonNode eqC = reporterOther.ok(reporterOther.send("POST", "/__zhiye/db/repair_orders",
                Map.of("device_code", "EQ-C", "fault_desc", "气阀漏气", "assignee", "tech_wang", "status", "待接单", "repair_cost", 300),
                siteHeaders));
        long eqAId = eqA.path("id").asLong();
        long eqBId = eqB.path("id").asLong();
        long eqCId = eqC.path("id").asLong();
        assertThat(eqA.path("assignee").asText()).isEqualTo("tech_li");
        assertThat(eqB.path("assignee").asText()).isEqualTo("tech_wang");

        // reporter_zhang 只能看到自己的 EQ-A / EQ-B，操作他人 EQ-C 返回 403，单查返回 404
        JsonNode zhangList = reporterZhang.ok(reporterZhang.send("GET", "/__zhiye/db/repair_orders?order=id", null, hostOnly));
        assertThat(zhangList.path("total").asInt()).isEqualTo(2);
        assertThat(zhangList.path("rows")).extracting(r -> r.path("device_code").asText()).containsExactly("EQ-A", "EQ-B");
        assertThat(reporterZhang.send("GET", "/__zhiye/db/repair_orders/" + eqCId, null, hostOnly).status()).isEqualTo(404);
        assertThat(reporterZhang.send("PATCH", "/__zhiye/db/repair_orders/" + eqCId, Map.of("status", "已接单"), siteHeaders).status()).isEqualTo(403);
        assertThat(reporterZhang.send("DELETE", "/__zhiye/db/repair_orders/" + eqCId, null, siteHeaders).status()).isEqualTo(403);

        // 2) tech_li 只能看到指派给自己的 EQ-A（看不到 EQ-B / EQ-C），可接单 PATCH EQ-A、可 increment，改 EQ-B 403，删 EQ-A 403
        JsonNode liList = techLi.ok(techLi.send("GET", "/__zhiye/db/repair_orders", null, hostOnly));
        assertThat(liList.path("total").asInt()).isEqualTo(1);
        assertThat(liList.path("rows").get(0).path("device_code").asText()).isEqualTo("EQ-A");
        assertThat(techLi.ok(techLi.send("GET", "/__zhiye/db/repair_orders/" + eqAId, null, hostOnly))
                .path("device_code").asText()).isEqualTo("EQ-A");
        assertThat(techLi.send("GET", "/__zhiye/db/repair_orders/" + eqBId, null, hostOnly).status()).isEqualTo(404);

        JsonNode accepted = techLi.ok(techLi.send("PATCH", "/__zhiye/db/repair_orders/" + eqAId,
                Map.of("status", "已接单"), siteHeaders));
        assertThat(accepted.path("status").asText()).isEqualTo("已接单");
        JsonNode incRes = techLi.ok(techLi.send("POST", "/__zhiye/db/repair_orders/" + eqAId + "/increment",
                Map.of("column", "repair_cost", "delta", 50, "min", 0), siteHeaders));
        assertThat(incRes.path("repair_cost").asInt()).isEqualTo(150);

        assertThat(techLi.send("PATCH", "/__zhiye/db/repair_orders/" + eqBId, Map.of("status", "已接单"), siteHeaders).status()).isEqualTo(403);
        assertThat(techLi.send("POST", "/__zhiye/db/repair_orders/" + eqBId + "/increment",
                Map.of("column", "repair_cost", "delta", 10), siteHeaders).status()).isEqualTo(403);
        assertThat(techLi.send("DELETE", "/__zhiye/db/repair_orders/" + eqAId, null, siteHeaders).status()).isEqualTo(403);

        // 3) supervisor_chen 可看全部 3 条并做部门聚合，但 POST / PATCH / DELETE 一律 403
        JsonNode supList = supervisorChen.ok(supervisorChen.send("GET", "/__zhiye/db/repair_orders?order=id", null, hostOnly));
        assertThat(supList.path("total").asInt()).isEqualTo(3);
        assertThat(supList.path("rows")).extracting(r -> r.path("device_code").asText()).containsExactly("EQ-A", "EQ-B", "EQ-C");

        JsonNode supAgg = supervisorChen.ok(supervisorChen.send("POST", "/__zhiye/db/repair_orders/aggregate", Map.of(
                "groupBy", List.of("status"),
                "count", true,
                "sum", List.of("repair_cost")
        ), siteHeaders)).path("rows");
        Map<String, Integer> countByStatus = new LinkedHashMap<>();
        int sumCost = 0;
        for (JsonNode r : supAgg) {
            countByStatus.put(r.path("status").asText(), r.path("count").asInt());
            sumCost += r.path("sum_repair_cost").asInt();
        }
        assertThat(countByStatus).containsEntry("已接单", 1).containsEntry("待接单", 2);
        assertThat(sumCost).isEqualTo(650);

        assertThat(supervisorChen.send("POST", "/__zhiye/db/repair_orders",
                Map.of("device_code", "EQ-X", "fault_desc", "越权新增", "status", "待接单"), siteHeaders).status()).isEqualTo(403);
        assertThat(supervisorChen.send("PATCH", "/__zhiye/db/repair_orders/" + eqAId,
                Map.of("status", "已完成"), siteHeaders).status()).isEqualTo(403);
        assertThat(supervisorChen.send("DELETE", "/__zhiye/db/repair_orders/" + eqAId, null, siteHeaders).status()).isEqualTo(403);

        // 4) 预览身份切换（?__as=member:... 解析真实 app_user.id）+ 应用内 AI 助手数据面权限一致性校验
        SsoUser zhangUser = loadUser("reporter_zhang");
        SsoUser liUser = loadUser("tech_li");
        SsoUser supUser = loadUser("supervisor_chen");

        CloudPolicy.Who previewZhang = accessService.previewWho(appId, "member:reporter_zhang");
        assertThat(previewZhang.userId()).isEqualTo(zhangUser.id());
        assertThat(accessService.previewWho(appId, "member:not_registered_user").userId()).isEqualTo("preview:not_registered_user");

        JsonNode zhangPrevCfg = previewCfg(author, appId, "member:reporter_zhang");
        Map<String, String> zhangPrevAuth = Map.of("Authorization", "Bearer " + zhangPrevCfg.path("token").asText());
        JsonNode zhangPrevList = author.ok(author.send("GET", "/cloud/" + appId + "/db/repair_orders?order=id", null, zhangPrevAuth));
        assertThat(zhangPrevList.path("total").asInt()).isEqualTo(2);
        assertThat(zhangPrevList.path("rows")).extracting(r -> r.path("device_code").asText()).containsExactly("EQ-A", "EQ-B");

        JsonNode liPrevCfg = previewCfg(author, appId, "member:tech_li");
        Map<String, String> liPrevAuth = Map.of("Authorization", "Bearer " + liPrevCfg.path("token").asText());
        JsonNode liPrevList = author.ok(author.send("GET", "/cloud/" + appId + "/db/repair_orders", null, liPrevAuth));
        assertThat(liPrevList.path("total").asInt()).isEqualTo(1);
        assertThat(liPrevList.path("rows").get(0).path("device_code").asText()).isEqualTo("EQ-A");

        JsonNode supPrevCfg = previewCfg(author, appId, "member:supervisor_chen");
        Map<String, String> supPrevAuth = Map.of("Authorization", "Bearer " + supPrevCfg.path("token").asText());
        assertThat(author.ok(author.send("GET", "/cloud/" + appId + "/db/repair_orders", null, supPrevAuth))
                .path("total").asInt()).isEqualTo(3);

        // 模拟应用内 AI 助手在预览态与线上态下按各自 Who 读表与聚合
        assertAssistantVisibility(appId, false,
                previewZhang,
                accessService.previewWho(appId, "member:tech_li"),
                accessService.previewWho(appId, "member:supervisor_chen"));
        assertAssistantVisibility(appId, true,
                accessService.whoPublished(appId, zhangUser),
                accessService.whoPublished(appId, liUser),
                accessService.whoPublished(appId, supUser));

        // 5) V4 草稿改造筛选栏（保留 cloud/schema.sql & cloud/policies.json）→ 正式发布 V4 → 线上回退至 V3
        JsonNode saveV4 = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v3Id,
                "files", List.of(Map.of("path", "src/filterBar.ts", "content", "export const FILTER_BAR = 'v4-advanced-filter';\n"))
        )));
        assertThat(author.waitTask(saveV4.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode detailDraftV4 = author.ok(author.get("/api/apps/" + appId));
        assertThat(detailDraftV4.path("currentVersion").path("number").asInt()).isEqualTo(4);
        assertThat(detailDraftV4.path("publishedVersion").path("number").asInt()).isEqualTo(3);

        // 草稿态期间：线上 V3 与预览 V4 权限和数据均不受影响
        assertLiveThreeRoleSnapshot(reporterZhang, techLi, supervisorChen, hostOnly, siteHeaders, eqAId, eqBId, eqCId);
        assertAssistantVisibility(appId, false,
                accessService.previewWho(appId, "member:reporter_zhang"),
                accessService.previewWho(appId, "member:tech_li"),
                accessService.previewWho(appId, "member:supervisor_chen"));

        // 正式发布 V4
        JsonNode pubV4 = author.ok(author.post("/api/apps/" + appId + "/publish", Map.of()));
        assertThat(pubV4.path("versionNumber").asInt()).isEqualTo(4);
        assertLiveThreeRoleSnapshot(reporterZhang, techLi, supervisorChen, hostOnly, siteHeaders, eqAId, eqBId, eqCId);

        // 线上回退到 V3：所有 3 角色权限与全部业务数据（含 tech_li 已接单状态）完好无损
        JsonNode rbDone = author.ok(author.post("/api/apps/" + appId + "/versions/" + v3Id + "/rollback-live", Map.of()));
        assertThat(rbDone.path("publishedVersionNumber").asInt()).isEqualTo(3);
        assertThat(rbDone.path("restoredFromSnapshot").asBoolean()).isTrue();
        assertLiveThreeRoleSnapshot(reporterZhang, techLi, supervisorChen, hostOnly, siteHeaders, eqAId, eqBId, eqCId);
    }

    private void assertAssistantVisibility(String appId, boolean published,
                                           CloudPolicy.Who zhangWho, CloudPolicy.Who liWho, CloudPolicy.Who supWho) {
        CloudService.Cloud cloud = published ? cloudService.forPublishedSite(appId) : cloudService.forSite(appId);
        assertThat(cloudService.tables(appId, published)).extracting(m -> String.valueOf(m.get("name")))
                .containsExactly("repair_orders");

        assertThat(cloudService.canReadTable(appId, "repair_orders", zhangWho, published)).isTrue();
        assertThat(cloudService.canWriteTable(appId, "repair_orders", zhangWho, published)).isTrue();
        assertThat(cloudService.canReadTable(appId, "repair_orders", liWho, published)).isTrue();
        assertThat(cloudService.canWriteTable(appId, "repair_orders", liWho, published)).isTrue();
        assertThat(cloudService.canReadTable(appId, "repair_orders", supWho, published)).isTrue();
        assertThat(cloudService.canWriteTable(appId, "repair_orders", supWho, published)).isFalse();

        assertThat(((Number) cloudService.list(cloud, "repair_orders", Map.of(), zhangWho).get("total")).intValue()).isEqualTo(2);
        assertThat(((Number) cloudService.list(cloud, "repair_orders", Map.of(), liWho).get("total")).intValue()).isEqualTo(1);
        assertThat(((Number) cloudService.list(cloud, "repair_orders", Map.of(), supWho).get("total")).intValue()).isEqualTo(3);

        var liAgg = cloudService.aggregate(cloud, "repair_orders", Json.read("{\"count\":true,\"sum\":[\"repair_cost\"]}"), liWho);
        assertThat(((Number) liAgg.get(0).get("count")).intValue()).isEqualTo(1);
        assertThat(((Number) liAgg.get(0).get("sum_repair_cost")).intValue()).isEqualTo(150);

        var supAgg = cloudService.aggregate(cloud, "repair_orders", Json.read("{\"count\":true,\"sum\":[\"repair_cost\"]}"), supWho);
        assertThat(((Number) supAgg.get(0).get("count")).intValue()).isEqualTo(3);
        assertThat(((Number) supAgg.get(0).get("sum_repair_cost")).intValue()).isEqualTo(650);
    }

    private void assertLiveThreeRoleSnapshot(Client reporterZhang, Client techLi, Client supervisorChen,
                                             Map<String, String> hostOnly, Map<String, String> siteHeaders,
                                             long eqAId, long eqBId, long eqCId) {
        assertThat(reporterZhang.ok(reporterZhang.send("GET", "/__zhiye/db/repair_orders", null, hostOnly))
                .path("total").asInt()).isEqualTo(2);
        assertThat(reporterZhang.send("PATCH", "/__zhiye/db/repair_orders/" + eqCId,
                Map.of("status", "已完成"), siteHeaders).status()).isEqualTo(403);

        JsonNode liOne = techLi.ok(techLi.send("GET", "/__zhiye/db/repair_orders", null, hostOnly));
        assertThat(liOne.path("total").asInt()).isEqualTo(1);
        assertThat(liOne.path("rows").get(0).path("device_code").asText()).isEqualTo("EQ-A");
        assertThat(liOne.path("rows").get(0).path("status").asText()).isEqualTo("已接单");
        assertThat(liOne.path("rows").get(0).path("repair_cost").asInt()).isEqualTo(150);
        assertThat(techLi.send("PATCH", "/__zhiye/db/repair_orders/" + eqBId,
                Map.of("status", "已接单"), siteHeaders).status()).isEqualTo(403);
        assertThat(techLi.send("DELETE", "/__zhiye/db/repair_orders/" + eqAId, null, siteHeaders).status()).isEqualTo(403);

        assertThat(supervisorChen.ok(supervisorChen.send("GET", "/__zhiye/db/repair_orders", null, hostOnly))
                .path("total").asInt()).isEqualTo(3);
        assertThat(supervisorChen.send("POST", "/__zhiye/db/repair_orders",
                Map.of("device_code", "EQ-NO", "fault_desc", "禁止写", "status", "待接单"), siteHeaders).status()).isEqualTo(403);
    }

    @Test
    void appHandoverPreviewTransferWithReauthWarningsAndRecipientVerification() {
        Client author = loginSso("author");
        Client recipientZhou = loginSso("recipient_zhou");
        String fromWs = author.ok(author.get("/api/workspace")).path("id").asText();
        String toWs = recipientZhou.ok(recipientZhou.get("/api/workspace")).path("id").asText();

        String[] created = buildRepairAppToV3(author, "待交接设备报修台账");
        String appId = created[0];
        String v3Id = created[1];

        // 配置访问权限与备份管理员 + 发布上线
        author.ok(author.put("/api/apps/" + appId + "/cloud/console/access", Map.of(
                "level", "members",
                "members", List.of("reporter_zhang", "tech_li", "supervisor_chen"),
                "admins", List.of("backup_admin_wu")
        )));
        author.ok(author.post("/api/apps/" + appId + "/publish", Map.of()));

        // 记录一条已审批发布登记单，包含备份联系人
        jdbc.sql("""
                insert into publish_request (
                  id, app_id, workspace_id, version_id, version_number, access_level, status,
                  app_name, department, business_bg, solution, expected_benefit,
                  target_users, deploy_mode, contacts, expected_until
                ) values (?, ?, ?, ?, 3, 'members', 'approved',
                  '待交接设备报修台账', '设备工程部', '产线报修', '三角色台账', '提效',
                  '部门或中心', '托管部署', 'ops_lin, backup_admin_wu', '2027-12-31')
                """).params(Ids.newId("preq"), appId, fromWs, v3Id).update();

        // 写入 2 条云数据库业务记录
        author.ok(author.post("/api/apps/" + appId + "/cloud/console/repair_orders/rows",
                Map.of("device_code", "HO-01", "fault_desc", "交接前工单1", "assignee", "tech_li", "status", "待接单", "repair_cost", 80)));
        author.ok(author.post("/api/apps/" + appId + "/cloud/console/repair_orders/rows",
                Map.of("device_code", "HO-02", "fault_desc", "交接前工单2", "assignee", "tech_wang", "status", "已接单", "repair_cost", 120)));

        // 绑定：1) 平台共享数据源；2) 被原空间另一兄弟应用共用的私有不可迁移数据源
        String sharedSrcId = Ids.newId("src");
        String privSharedSrcId = Ids.newId("src");
        String sharedKey = "shared_eq_" + sharedSrcId.substring(4);
        String privKey = "priv_erp_" + privSharedSrcId.substring(4);
        String siblingAppId = author.createApp("同空间共用私有源兄弟应用").path("id").asText();
        jdbc.sql("""
                insert into data_source (id, workspace_id, key, name, method, url, auth_type, provider)
                values (?, null, ?, '共享设备主数据', 'GET', 'https://api.example.com/eq', 'none', 'manual'),
                       (?, ?, ?, '原空间共用ERP私有源', 'GET', 'https://api.example.com/erp', 'bearer', 'manual')
                """).params(sharedSrcId, sharedKey, privSharedSrcId, fromWs, privKey).update();
        jdbc.sql("insert into app_data_source (app_id, source_id) values (?, ?), (?, ?), (?, ?)")
                .params(appId, sharedSrcId, appId, privSharedSrcId, siblingAppId, privSharedSrcId).update();

        // 绑定：原空间私有飞书 enterprise_connector → 同时关联到 app_assistant 和定时 cron app_trigger
        String privConnId = Ids.newId("conn");
        String trigId = Ids.newId("trg");
        jdbc.sql("""
                insert into enterprise_connector (id, workspace_id, name, kind, mode, enabled, config_json)
                values (?, ?, '作者私有报修飞书群机器人', 'feishu_bot', 'live', true, '{}'::jsonb)
                """).params(privConnId, fromWs).update();
        jdbc.sql("""
                insert into app_assistant (app_id, enabled, name, feishu_connector_id)
                values (?, true, '报修台账AI助手', ?)
                """).params(appId, privConnId).update();
        jdbc.sql("""
                insert into app_trigger (id, app_id, workspace_id, name, kind, enabled, cron_expr, action_type, action_config)
                values (?, ?, ?, '每日早会报修汇总推送', 'cron', true, '0 9 * * *', 'feishu_card', ?::jsonb)
                """).params(trigId, appId, fromWs, Json.write(Map.of("connectorId", privConnId, "title", "每日汇总"))).update();

        // 1) 交接前预览：管理员接口 & 归属人接口均返回完整 6 大类与重授权告警；非归属人被拒绝（404）
        assertThat(recipientZhou.get("/api/apps/" + appId + "/handover-preview?target=recipient_zhou").status()).isEqualTo(404);
        JsonNode ownerPreview = author.ok(author.get("/api/apps/" + appId + "/handover-preview?target=recipient_zhou"));
        JsonNode preview = author.ok(author.get("/api/admin/apps/" + appId + "/handover-preview?target=recipient_zhou&includeDataSources=true"));
        assertThat(ownerPreview.path("requiresReauth").asBoolean()).isTrue();
        assertThat(preview.path("requiresReauth").asBoolean()).isTrue();
        assertThat(preview.path("owner").path("workspaceId").asText()).isEqualTo(fromWs);
        assertThat(preview.path("targetOwner").path("workspaceId").asText()).isEqualTo(toWs);
        assertThat(preview.path("publishedVersion").path("number").asInt()).isEqualTo(3);
        assertThat(preview.path("backupContacts")).extracting(JsonNode::asText)
                .contains("backup_admin_wu", "ops_lin");

        JsonNode cats = preview.path("categories");
        assertThat(cats.path("code").path("status").asText()).isEqualTo("ready_auto_transfer");
        assertThat(cats.path("code").path("versionCount").asInt()).isEqualTo(3);
        assertThat(cats.path("liveSite").path("status").asText()).isEqualTo("ready_preserved");
        assertThat(cats.path("liveSite").path("published").asBoolean()).isTrue();
        assertThat(cats.path("cloudData").path("status").asText()).isEqualTo("ready_preserved");
        assertThat(cats.path("cloudData").path("tableCount").asInt()).isEqualTo(1);
        assertThat(cats.path("cloudData").path("totalRows").asLong()).isEqualTo(2L);

        assertThat(cats.path("dataSources").path("status").asText()).isEqualTo("needs_reauth");
        assertThat(cats.path("dataSources").path("items")).hasSize(2);
        Map<String, JsonNode> dsByKey = new LinkedHashMap<>();
        for (JsonNode it : cats.path("dataSources").path("items")) dsByKey.put(it.path("key").asText(), it);
        assertThat(dsByKey.get(sharedKey).path("status").asText()).isEqualTo("will_keep_shared");
        assertThat(dsByKey.get(privKey).path("status").asText()).isEqualTo("will_unbind_needs_rebind");
        assertThat(dsByKey.get(privKey).path("recoveryPath").asText()).isEqualTo("/ecosystem?tab=sources");
        assertThat(dsByKey.get(privKey).path("affectedFeatures")).isNotEmpty();

        assertThat(cats.path("feishuConnectors").path("status").asText()).isEqualTo("needs_reauth");
        JsonNode connItem = cats.path("feishuConnectors").path("items").get(0);
        assertThat(connItem.path("connectorId").asText()).isEqualTo(privConnId);
        assertThat(connItem.path("status").asText()).isEqualTo("needs_reauth");
        assertThat(connItem.path("recoveryPath").asText()).isEqualTo("/ecosystem?tab=connectors");
        assertThat(connItem.path("affectedFeatures").toString()).contains("报修台账AI助手").contains("每日早会报修汇总推送");

        assertThat(cats.path("scheduledTasks").path("status").asText()).isEqualTo("needs_reauth");
        JsonNode trigItem = cats.path("scheduledTasks").path("items").get(0);
        assertThat(trigItem.path("id").asText()).isEqualTo(trigId);
        assertThat(trigItem.path("triggerType").asText()).isEqualTo("cron");
        assertThat(trigItem.path("cronExpr").asText()).isEqualTo("0 9 * * *");
        assertThat(trigItem.path("status").asText()).isEqualTo("needs_reauth");
        assertThat(trigItem.path("recoveryPath").asText()).isEqualTo("/apps/" + appId + "?tab=cloud");

        assertThat(preview.path("recoveryActions")).extracting(a -> a.path("recoveryPath").asText())
                .contains("/ecosystem?tab=sources", "/ecosystem?tab=connectors", "/apps/" + appId + "?tab=cloud");

        // 2) 执行单应用转移给 recipient_zhou → 校验 handoverReport + 系统通知消息
        JsonNode transferred = author.ok(author.post("/api/admin/apps/" + appId + "/transfer", Map.of(
                "targetWorkspaceId", "recipient_zhou",
                "includeConversation", true,
                "includeDataSources", true,
                "note", "设备台账负责人交接"
        )));
        assertThat(transferred.path("transferred").asBoolean()).isTrue();
        assertThat(transferred.path("toWorkspaceId").asText()).isEqualTo(toWs);
        assertThat(transferred.path("unboundDataSources")).extracting(JsonNode::asText).containsExactly(privKey);

        JsonNode report = transferred.path("handoverReport");
        assertThat(report.path("requiresReauth").asBoolean()).isTrue();
        assertThat(report.path("categories").path("code").path("postStatus").asText()).isEqualTo("transferred");
        assertThat(report.path("categories").path("liveSite").path("postStatus").asText()).isEqualTo("preserved");
        assertThat(report.path("categories").path("cloudData").path("postStatus").asText()).isEqualTo("preserved");
        assertThat(report.path("categories").path("dataSources").path("postStatus").asText()).isEqualTo("needs_reauth");
        assertThat(report.path("categories").path("feishuConnectors").path("postStatus").asText()).isEqualTo("needs_reauth");
        assertThat(report.path("categories").path("scheduledTasks").path("postStatus").asText()).isEqualTo("needs_reauth");
        assertThat(report.path("unlinkedConnectors")).hasSize(1);
        assertThat(report.path("unlinkedConnectors").get(0).path("connectorId").asText()).isEqualTo(privConnId);
        assertThat(report.path("affectedTriggers")).hasSize(1);
        assertThat(report.path("affectedTriggers").get(0).path("id").asText()).isEqualTo(trigId);
        assertThat(report.path("recoveryActions").size()).isGreaterThanOrEqualTo(3);

        // 校验 message 表已写入 role='system' 的交接通知
        List<String> sysMsgs = jdbc.sql("select content from message where app_id = ? and role = 'system' order by created_at desc")
                .param(appId).query(String.class).list();
        assertThat(sysMsgs).isNotEmpty();
        assertThat(sysMsgs.get(0)).contains("应用交接通知").contains(privKey).contains("/ecosystem?tab=connectors");

        // 原归属人不再具备 handover-verify 权限
        assertThat(author.post("/api/apps/" + appId + "/handover-verify", Map.of()).status()).isEqualTo(404);

        // 3) 接手人 recipient_zhou 执行 handover-verify（含原子回滚写探针）
        JsonNode verifyBeforeFix = recipientZhou.ok(recipientZhou.post("/api/apps/" + appId + "/handover-verify",
                Map.of("testWrite", true)));
        assertThat(verifyBeforeFix.path("ok").asBoolean()).isTrue();
        assertThat(verifyBeforeFix.path("needsReauth").asBoolean()).isTrue();
        assertThat(verifyBeforeFix.path("readyForProduction").asBoolean()).isFalse();
        assertThat(verifyBeforeFix.path("actor").asText()).isEqualTo("recipient_zhou");
        assertThat(verifyBeforeFix.path("verifiedAt").asText()).isNotBlank();
        assertThat(verifyBeforeFix.path("checks").path("ownership").path("ok").asBoolean()).isTrue();
        assertThat(verifyBeforeFix.path("checks").path("liveSite").path("published").asBoolean()).isTrue();
        assertThat(verifyBeforeFix.path("checks").path("cloudData").path("ok").asBoolean()).isTrue();
        assertThat(verifyBeforeFix.path("checks").path("cloudData").path("totalRows").asLong()).isEqualTo(2L);
        assertThat(verifyBeforeFix.path("checks").path("cloudData").path("writeProbe").path("ok").asBoolean()).isTrue();
        assertThat(verifyBeforeFix.path("checks").path("cloudData").path("writeProbe").path("rolledBack").asBoolean()).isTrue();

        // 写探针已原子回滚，云表仍只有 2 条真实记录
        assertThat(recipientZhou.ok(recipientZhou.get("/api/apps/" + appId + "/cloud/console/repair_orders/rows"))
                .path("total").asInt()).isEqualTo(2);

        // 精确列出 3 类待恢复项与恢复入口
        assertThat(verifyBeforeFix.path("recoveryActions")).extracting(a -> a.path("recoveryPath").asText())
                .contains("/ecosystem?tab=sources", "/ecosystem?tab=connectors", "/apps/" + appId + "?tab=cloud");
        assertThat(verifyBeforeFix.path("recoveryActions").toString())
                .contains(privKey)
                .contains("作者私有报修飞书群机器人")
                .contains("每日早会报修汇总推送");

        // 接手人作为新归属人可执行真实 Cloud DB 读写操作
        JsonNode newRow = recipientZhou.ok(recipientZhou.post("/api/apps/" + appId + "/cloud/console/repair_orders/rows",
                Map.of("device_code", "HO-03", "fault_desc", "接手后新工单", "assignee", "tech_li", "status", "待接单", "repair_cost", 150)));
        assertThat(newRow.path("device_code").asText()).isEqualTo("HO-03");
        assertThat(recipientZhou.ok(recipientZhou.get("/api/apps/" + appId + "/cloud/console/repair_orders/rows"))
                .path("total").asInt()).isEqualTo(3);

        // 4) 接手人完成补绑/停用修复后，再次调用 handover-verify → readyForProduction=true！
        String replSrcId = Ids.newId("src");
        jdbc.sql("""
                insert into data_source (id, workspace_id, key, name, method, url, auth_type, provider)
                values (?, ?, ?, '接手人ERP私有源', 'GET', 'https://api.example.com/erp-new', 'bearer', 'manual')
                """).params(replSrcId, toWs, privKey).update();
        jdbc.sql("insert into app_data_source (app_id, source_id) values (?, ?)").params(appId, replSrcId).update();

        String newConnId = Ids.newId("conn");
        jdbc.sql("""
                insert into enterprise_connector (id, workspace_id, name, kind, mode, enabled, config_json)
                values (?, ?, '接手人飞书群机器人', 'feishu_bot', 'live', true, '{}'::jsonb)
                """).params(newConnId, toWs).update();
        jdbc.sql("update app_assistant set feishu_connector_id = ? where app_id = ?").params(newConnId, appId).update();
        jdbc.sql("update app_trigger set enabled = false where id = ?").param(trigId).update();

        JsonNode verifyDisabledTrigger = recipientZhou.ok(recipientZhou.post("/api/apps/" + appId + "/handover-verify", Map.of()));
        assertThat(verifyDisabledTrigger.path("ok").asBoolean()).isTrue();
        assertThat(verifyDisabledTrigger.path("needsReauth").asBoolean()).isFalse();
        assertThat(verifyDisabledTrigger.path("readyForProduction").asBoolean()).isTrue();
        assertThat(verifyDisabledTrigger.path("recoveryActions")).isEmpty();

        // 改绑触发器到新空间连接器并重新启用 → 同样保持 readyForProduction=true
        jdbc.sql("update app_trigger set enabled = true, action_config = ?::jsonb where id = ?")
                .params(Json.write(Map.of("connectorId", newConnId, "title", "每日汇总")), trigId).update();
        JsonNode verifyReboundTrigger = recipientZhou.ok(recipientZhou.post("/api/apps/" + appId + "/handover-verify", Map.of()));
        assertThat(verifyReboundTrigger.path("readyForProduction").asBoolean()).isTrue();
        assertThat(verifyReboundTrigger.path("needsReauth").asBoolean()).isFalse();
        assertThat(verifyReboundTrigger.path("checks").path("scheduledTasks").path("status").asText()).isEqualTo("ok");
        assertThat(verifyReboundTrigger.path("checks").path("cloudData").path("totalRows").asLong()).isEqualTo(3L);
    }
}
