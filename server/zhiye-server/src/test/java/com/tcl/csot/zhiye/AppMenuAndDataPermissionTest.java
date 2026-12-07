package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.support.Client;
import com.tcl.csot.zhiye.support.IntegrationTest;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 应用菜单权限 + 行级数据权限（RBAC）端到端验收：
 * - A 应用指定 zhangsan 和 lisi 可以访问；
 * - 菜单1（m1_items）仅 zhangsan 可访问；菜单2（m2_items）仅 lisi 可访问；
 * - 菜单3（m3_records）两人均可访问，但每人只能看和改自己的数据；
 * - 同时验证预览成员切换（__as=member:zhangsan / member:lisi）、发布站点 SSO 会话、
 *   数据控制台全量视图（consoleAdmin）、Deno 云函数菜单门禁 + ctx.user.menus + ctx.userDb 行隔离，
 *   以及 CloudService.aggregate 的 dateGroupBy 按月分组聚合。
 */
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/zhiye_test?currentSchema=ctx_app_rbac",
        "spring.flyway.schemas=ctx_app_rbac",
        "zhiye.auth.mode=sso",
        "zhiye.auth.sso.user-info-url={self}/test-sso/self",
        "zhiye.workspace.max-apps=1000"
})
class AppMenuAndDataPermissionTest extends IntegrationTest {

    @Autowired
    CloudService cloudService;

    static final String SCHEMA = """
            -- 菜单1业务数据
            create table m1_items (title text not null, note text);
            -- 菜单2业务数据
            create table m2_items (title text not null, note text);
            -- 菜单3个人台账
            create table m3_records (title text not null, amount int);
            -- 每日销售统计
            create table sales_daily (sale_date date not null, amount int not null);
            """;

    static final String POLICIES = """
            {
              "menus": [
                { "key": "menu1", "label": "菜单1", "path": "/menu1", "description": "张三专属模块" },
                { "key": "menu2", "label": "菜单2", "path": "/menu2", "description": "李四专属模块" },
                { "key": "menu3", "label": "菜单3", "path": "/menu3", "description": "个人数据模块" }
              ],
              "roles": [
                { "key": "m1_ops", "label": "菜单1专员", "menus": ["menu1"] }
              ],
              "functions": {
                "m1_action": { "allowMenus": ["menu1"] },
                "m3_mine": { "allowMenus": ["menu3"] }
              },
              "tables": {
                "m1_items": { "preset": "shared", "allowMenus": ["menu1"] },
                "m2_items": { "preset": "shared", "allowMenus": ["menu2"] },
                "m3_records": { "preset": "own", "allowMenus": ["menu3"] },
                "sales_daily": { "preset": "shared" }
              }
            }
            """;

    static final String FN_M1_ACTION = """
            export default async (args: Record<string, unknown>, ctx: any) => {
              return {
                ok: true,
                login: ctx.user?.loginName ?? null,
                menus: ctx.auth.menus(),
                hasMenu1: ctx.auth.hasMenu('menu1'),
                hasMenu2: ctx.auth.hasMenu('menu2'),
                echo: args.msg ?? null,
              }
            }
            """;

    static final String FN_M3_MINE = """
            export default async (_args: Record<string, unknown>, ctx: any) => {
              const res = await ctx.userDb.list('m3_records', { order: 'id' })
              return {
                login: ctx.user?.loginName ?? null,
                menus: ctx.user?.menus ?? [],
                hasMenu3: ctx.auth.hasMenu('menu3'),
                total: res.total,
                titles: (res.rows ?? []).map((r: any) => r.title),
              }
            }
            """;

    private Client login(String who) {
        Client c = new Client(port);
        c.ok(c.send("POST", "/api/auth/sso/callback", Map.of("accessToken", "tok-" + who), Map.of()));
        return c;
    }

    private static String location(Client.Res r) {
        return r.raw().headers().firstValue("Location").orElseThrow();
    }

    private static String pathOf(String url) {
        URI u = URI.create(url);
        return u.getRawPath() + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());
    }

    private Client.Res enterSite(Client visitor, String host, String path) {
        var first = visitor.getWithHost(path, host);
        if (first.status() != 302) return first;
        String start = location(first);
        var toSite = visitor.get(pathOf(start));
        assertThat(toSite.status()).isEqualTo(302);
        String finish = location(toSite);
        if (finish.startsWith("/login")) return toSite;
        var back = visitor.getWithHost(pathOf(finish), host);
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

    @Test
    void menuAndRowLevelDataPermissionsEndToEnd() {
        Client author = login("author_rbac");
        String appId = author.createApp("多菜单分权应用A").path("id").asText();
        assertThat(author.waitTask(author.ok(author.post("/api/apps/" + appId + "/generate", Map.of())).path("id").asText())
                .path("status").asText()).isEqualTo("SUCCEEDED");
        String v1 = author.ok(author.get("/api/apps/" + appId)).path("currentVersion").path("id").asText();

        JsonNode save = author.ok(author.post("/api/apps/" + appId + "/code", Map.of(
                "baseVersionId", v1,
                "files", List.of(
                        Map.of("path", "cloud/schema.sql", "content", SCHEMA),
                        Map.of("path", "cloud/policies.json", "content", POLICIES),
                        Map.of("path", "functions/m1_action.ts", "content", FN_M1_ACTION),
                        Map.of("path", "functions/m3_mine.ts", "content", FN_M3_MINE)
                ))));
        assertThat(author.waitTask(save.path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        author.ok(author.post("/api/apps/" + appId + "/cloud/enable", Map.of()));

        // 验证带点号登录名的预览令牌签发与校验（如 member:zhang.san）
        String dotToken = cloudService.mint(appId, 300, "member:zhang.san");
        assertThat(cloudService.verifyToken(dotToken)).isEqualTo(appId);
        assertThat(cloudService.tokenRole(dotToken)).isEqualTo("member:zhang.san");

        // 配置指定人员 + 菜单权限：zhangsan -> [menu1, menu3]，lisi -> [menu2, menu3]
        Map<String, Object> rbac = Map.of(
                "menus", List.of(),
                "roles", List.of(),
                "memberGrants", Map.of(
                        "zhangsan", Map.of("menus", List.of("menu1", "menu3"), "roles", List.of()),
                        "lisi", Map.of("menus", List.of("menu2", "menu3"), "roles", List.of())
                )
        );
        JsonNode accessView = author.ok(author.put("/api/apps/" + appId + "/cloud/console/access", Map.of(
                "level", "members",
                "members", List.of("zhangsan", "lisi"),
                "admins", List.of(),
                "rbac", rbac
        )));
        assertThat(accessView.path("level").asText()).isEqualTo("members");
        assertThat(accessView.path("declaredMenus")).hasSize(3);
        assertThat(accessView.path("tablePolicies")).hasSize(4);
        assertThat(accessView.path("rbac").path("memberGrants").path("zhangsan").path("menus").toString())
                .contains("menu1").contains("menu3");

        // 不带 rbac 的旧式更新必须保留已有 rbac_config，不能误清空
        JsonNode keptAccess = author.ok(author.put("/api/apps/" + appId + "/access", Map.of(
                "level", "members",
                "members", List.of("zhangsan", "lisi"),
                "admins", List.of()
        )));
        assertThat(keptAccess.path("rbac").path("memberGrants").path("zhangsan").path("menus")).hasSize(2);

        // 预先确保 zhangsan / lisi 已在 app_user 中建档，使预览态 member:<login> 与线上 SSO 映射到同一真实 app_user.id
        Client zhangsan = login("zhangsan");
        Client lisi = login("lisi");

        // ============================================================
        // 1. 预览成员切换（__as=member:zhangsan / __as=member:lisi）
        // ============================================================
        JsonNode zsPreview = previewCfg(author, appId, "member:zhangsan");
        JsonNode lsPreview = previewCfg(author, appId, "member:lisi");
        Map<String, String> zsPreviewAuth = Map.of("Authorization", "Bearer " + zsPreview.path("token").asText());
        Map<String, String> lsPreviewAuth = Map.of("Authorization", "Bearer " + lsPreview.path("token").asText());
        String pDb = "/cloud/" + appId + "/db/";

        JsonNode zsMe = author.ok(author.send("GET", "/cloud/" + appId + "/me", null, zsPreviewAuth)).path("user");
        JsonNode lsMe = author.ok(author.send("GET", "/cloud/" + appId + "/me", null, lsPreviewAuth)).path("user");
        assertThat(zsMe.path("loginName").asText()).isEqualTo("zhangsan");
        assertThat(zsMe.path("menus")).extracting(JsonNode::asText).containsExactly("menu1", "menu3");
        assertThat(lsMe.path("loginName").asText()).isEqualTo("lisi");
        assertThat(lsMe.path("menus")).extracting(JsonNode::asText).containsExactly("menu2", "menu3");

        // 菜单1：张三可读写，李四 403 MENU_FORBIDDEN
        JsonNode pM1 = author.ok(author.send("POST", pDb + "m1_items", Map.of("title", "预览菜单1-张三"), zsPreviewAuth));
        assertThat(author.ok(author.send("GET", pDb + "m1_items", null, zsPreviewAuth)).path("total").asInt()).isEqualTo(1);
        var lsReadM1 = author.send("GET", pDb + "m1_items", null, lsPreviewAuth);
        assertThat(lsReadM1.status()).isEqualTo(403);
        assertThat(lsReadM1.code()).isEqualTo("MENU_FORBIDDEN");
        var lsWriteM1 = author.send("POST", pDb + "m1_items", Map.of("title", "越权写菜单1"), lsPreviewAuth);
        assertThat(lsWriteM1.status()).isEqualTo(403);
        assertThat(lsWriteM1.code()).isEqualTo("MENU_FORBIDDEN");

        // 菜单2：李四可读写，张三 403 MENU_FORBIDDEN
        author.ok(author.send("POST", pDb + "m2_items", Map.of("title", "预览菜单2-李四"), lsPreviewAuth));
        assertThat(author.ok(author.send("GET", pDb + "m2_items", null, lsPreviewAuth)).path("total").asInt()).isEqualTo(1);
        var zsReadM2 = author.send("GET", pDb + "m2_items", null, zsPreviewAuth);
        assertThat(zsReadM2.status()).isEqualTo(403);
        assertThat(zsReadM2.code()).isEqualTo("MENU_FORBIDDEN");
        var zsWriteM2 = author.send("POST", pDb + "m2_items", Map.of("title", "越权写菜单2"), zsPreviewAuth);
        assertThat(zsWriteM2.status()).isEqualTo(403);
        assertThat(zsWriteM2.code()).isEqualTo("MENU_FORBIDDEN");

        // 菜单3（preset=own）：两人都能读写，但互不可见、互不可改删
        JsonNode pZsM3 = author.ok(author.send("POST", pDb + "m3_records", Map.of("title", "预览-张三自己的记录", "amount", 10), zsPreviewAuth));
        JsonNode pLsM3 = author.ok(author.send("POST", pDb + "m3_records", Map.of("title", "预览-李四自己的记录", "amount", 20), lsPreviewAuth));
        long pZsM3Id = pZsM3.path("id").asLong();
        long pLsM3Id = pLsM3.path("id").asLong();

        JsonNode zsM3List = author.ok(author.send("GET", pDb + "m3_records", null, zsPreviewAuth));
        assertThat(zsM3List.path("total").asInt()).isEqualTo(1);
        assertThat(zsM3List.path("rows").get(0).path("title").asText()).isEqualTo("预览-张三自己的记录");
        JsonNode lsM3List = author.ok(author.send("GET", pDb + "m3_records", null, lsPreviewAuth));
        assertThat(lsM3List.path("total").asInt()).isEqualTo(1);
        assertThat(lsM3List.path("rows").get(0).path("title").asText()).isEqualTo("预览-李四自己的记录");

        // 直接按 ID 读取/修改/删除他人记录：被拦下
        assertThat(author.send("GET", pDb + "m3_records/" + pLsM3Id, null, zsPreviewAuth).status()).isEqualTo(404);
        assertThat(author.send("PATCH", pDb + "m3_records/" + pLsM3Id, Map.of("title", "篡改"), zsPreviewAuth).status()).isEqualTo(403);
        assertThat(author.send("DELETE", pDb + "m3_records/" + pLsM3Id, null, zsPreviewAuth).status()).isEqualTo(403);
        assertThat(author.send("GET", pDb + "m3_records/" + pZsM3Id, null, lsPreviewAuth).status()).isEqualTo(404);
        assertThat(author.send("PATCH", pDb + "m3_records/" + pZsM3Id, Map.of("title", "篡改"), lsPreviewAuth).status()).isEqualTo(403);
        assertThat(author.send("DELETE", pDb + "m3_records/" + pZsM3Id, null, lsPreviewAuth).status()).isEqualTo(403);
        // 修改自己的记录成功
        assertThat(author.ok(author.send("PATCH", pDb + "m3_records/" + pZsM3Id, Map.of("amount", 15), zsPreviewAuth)).path("amount").asInt()).isEqualTo(15);

        // 云函数菜单门禁 + ctx.user.menus + ctx.userDb 行隔离（预览态）
        JsonNode fnZsM1 = author.ok(author.send("POST", "/cloud/" + appId + "/fn/m1_action", Map.of("args", Map.of("msg", "hi")), zsPreviewAuth));
        assertThat(fnZsM1.path("result").path("ok").asBoolean()).isTrue();
        assertThat(fnZsM1.path("result").path("hasMenu1").asBoolean()).isTrue();
        assertThat(fnZsM1.path("result").path("hasMenu2").asBoolean()).isFalse();
        var fnLsM1 = author.send("POST", "/cloud/" + appId + "/fn/m1_action", Map.of("args", Map.of("msg", "hi")), lsPreviewAuth);
        assertThat(fnLsM1.status()).isEqualTo(403);
        assertThat(fnLsM1.code()).isEqualTo("MENU_FORBIDDEN");

        JsonNode fnZsM3 = author.ok(author.send("POST", "/cloud/" + appId + "/fn/m3_mine", Map.of(), zsPreviewAuth)).path("result");
        assertThat(fnZsM3.path("total").asInt()).isEqualTo(1);
        assertThat(fnZsM3.path("titles")).extracting(JsonNode::asText).containsExactly("预览-张三自己的记录");
        assertThat(fnZsM3.path("menus")).extracting(JsonNode::asText).containsExactly("menu1", "menu3");

        JsonNode fnLsM3 = author.ok(author.send("POST", "/cloud/" + appId + "/fn/m3_mine", Map.of(), lsPreviewAuth)).path("result");
        assertThat(fnLsM3.path("total").asInt()).isEqualTo(1);
        assertThat(fnLsM3.path("titles")).extracting(JsonNode::asText).containsExactly("预览-李四自己的记录");

        // ============================================================
        // 2. 发布站点 SSO 会话端到端验证
        // ============================================================
        JsonNode pub = author.ok(author.post("/api/apps/" + appId + "/publish", Map.of()));
        String host = pub.path("siteUrl").asText().replace("http://", "").replace("/", "").replace(":8083", ":" + port);
        Map<String, String> siteHeaders = Map.of("Host", host, "X-Zhiye-Request", "1");

        // 不在名单里的王五直接被整站门禁 403 拦下
        Client wangwu = login("wangwu");
        assertThat(enterSite(wangwu, host, "/").status()).isEqualTo(403);

        var zsPage = enterSite(zhangsan, host, "/");
        assertThat(zsPage.status()).isEqualTo(200);
        assertThat(zsPage.body()).contains("\"loginName\":\"zhangsan\"").contains("\"menu1\"").contains("\"menu3\"");
        var lsPage = enterSite(lisi, host, "/");
        assertThat(lsPage.status()).isEqualTo(200);
        assertThat(lsPage.body()).contains("\"loginName\":\"lisi\"").contains("\"menu2\"").contains("\"menu3\"");

        // GET /__zhiye/me 返回真实菜单列表
        assertThat(zhangsan.ok(zhangsan.send("GET", "/__zhiye/me", null, Map.of("Host", host)))
                .path("user").path("menus")).extracting(JsonNode::asText).containsExactly("menu1", "menu3");
        assertThat(lisi.ok(lisi.send("GET", "/__zhiye/me", null, Map.of("Host", host)))
                .path("user").path("menus")).extracting(JsonNode::asText).containsExactly("menu2", "menu3");

        // 线上站点：菜单1、菜单2互不可访问
        zhangsan.ok(zhangsan.send("POST", "/__zhiye/db/m1_items", Map.of("title", "线上菜单1-张三"), siteHeaders));
        assertThat(lisi.send("GET", "/__zhiye/db/m1_items", null, Map.of("Host", host)).code()).isEqualTo("MENU_FORBIDDEN");
        lisi.ok(lisi.send("POST", "/__zhiye/db/m2_items", Map.of("title", "线上菜单2-李四"), siteHeaders));
        assertThat(zhangsan.send("GET", "/__zhiye/db/m2_items", null, Map.of("Host", host)).code()).isEqualTo("MENU_FORBIDDEN");

        // 线上站点：菜单3 各自再写一条；由于预览态已解析真实 app_user.id，各自仅能看到自己的 2 条（预览+线上），仍看不到对方记录
        JsonNode sZsM3 = zhangsan.ok(zhangsan.send("POST", "/__zhiye/db/m3_records", Map.of("title", "线上-张三私密记录", "amount", 100), siteHeaders));
        JsonNode sLsM3 = lisi.ok(lisi.send("POST", "/__zhiye/db/m3_records", Map.of("title", "线上-李四私密记录", "amount", 200), siteHeaders));
        JsonNode sZsList = zhangsan.ok(zhangsan.send("GET", "/__zhiye/db/m3_records", null, Map.of("Host", host)));
        assertThat(sZsList.path("total").asInt()).isEqualTo(2);
        assertThat(sZsList.path("rows")).extracting(r -> r.path("title").asText())
                .containsExactlyInAnyOrder("预览-张三自己的记录", "线上-张三私密记录");
        JsonNode sLsList = lisi.ok(lisi.send("GET", "/__zhiye/db/m3_records", null, Map.of("Host", host)));
        assertThat(sLsList.path("total").asInt()).isEqualTo(2);
        assertThat(sLsList.path("rows")).extracting(r -> r.path("title").asText())
                .containsExactlyInAnyOrder("预览-李四自己的记录", "线上-李四私密记录");
        assertThat(zhangsan.send("GET", "/__zhiye/db/m3_records/" + sLsM3.path("id").asLong(), null, Map.of("Host", host)).status()).isEqualTo(404);
        assertThat(zhangsan.send("PATCH", "/__zhiye/db/m3_records/" + sLsM3.path("id").asLong(), Map.of("amount", 999), siteHeaders).status()).isEqualTo(403);
        assertThat(lisi.send("DELETE", "/__zhiye/db/m3_records/" + sZsM3.path("id").asLong(), null, siteHeaders).status()).isEqualTo(403);

        // 线上站点：云函数同样执行菜单门禁与 ctx.userDb 行隔离
        assertThat(zhangsan.ok(zhangsan.send("POST", "/__zhiye/fn/m1_action", Map.of("args", Map.of("msg", "prod")), siteHeaders))
                .path("result").path("ok").asBoolean()).isTrue();
        var siteLsM1Fn = lisi.send("POST", "/__zhiye/fn/m1_action", Map.of("args", Map.of("msg", "prod")), siteHeaders);
        assertThat(siteLsM1Fn.status()).isEqualTo(403);
        assertThat(siteLsM1Fn.code()).isEqualTo("MENU_FORBIDDEN");
        JsonNode siteZsM3Fn = zhangsan.ok(zhangsan.send("POST", "/__zhiye/fn/m3_mine", Map.of(), siteHeaders)).path("result");
        assertThat(siteZsM3Fn.path("titles")).extracting(JsonNode::asText)
                .containsExactlyInAnyOrder("预览-张三自己的记录", "线上-张三私密记录");

        // ============================================================
        // 3. 数据控制台（consoleAdmin）可查看 own 表全部成员记录（共 4 条：预览 2 + 线上 2）
        // ============================================================
        JsonNode consoleM3 = author.ok(author.get("/api/apps/" + appId + "/cloud/console/m3_records/rows"));
        assertThat(consoleM3.path("total").asInt()).isEqualTo(4);
        assertThat(consoleM3.path("rows")).hasSize(4);

        // ============================================================
        // 4. CloudService.aggregate dateGroupBy 按月分组聚合验证
        // ============================================================
        author.ok(author.post("/api/apps/" + appId + "/cloud/console/sales_daily/rows", Map.of("sale_date", "2026-01-05", "amount", 10)));
        author.ok(author.post("/api/apps/" + appId + "/cloud/console/sales_daily/rows", Map.of("sale_date", "2026-01-20", "amount", 20)));
        author.ok(author.post("/api/apps/" + appId + "/cloud/console/sales_daily/rows", Map.of("sale_date", "2026-02-10", "amount", 50)));

        JsonNode monthly = zhangsan.ok(zhangsan.send("POST", "/__zhiye/db/sales_daily/aggregate", Map.of(
                "dateGroupBy", Map.of("sale_date", "month"),
                "count", true,
                "sum", List.of("amount")
        ), siteHeaders)).path("rows");
        assertThat(monthly).hasSize(2);
        assertThat(monthly.get(0).path("sale_date").asText()).isEqualTo("2026-01");
        assertThat(monthly.get(0).path("count").asInt()).isEqualTo(2);
        assertThat(monthly.get(0).path("sum_amount").asInt()).isEqualTo(30);
        assertThat(monthly.get(1).path("sale_date").asText()).isEqualTo("2026-02");
        assertThat(monthly.get(1).path("count").asInt()).isEqualTo(1);
        assertThat(monthly.get(1).path("sum_amount").asInt()).isEqualTo(50);

        // 也支持 { column, unit, alias } 形态
        JsonNode monthlyAliased = zhangsan.ok(zhangsan.send("POST", "/__zhiye/db/sales_daily/aggregate", Map.of(
                "dateGroupBy", Map.of("column", "sale_date", "unit", "month", "alias", "ym"),
                "count", true,
                "sum", List.of("amount")
        ), siteHeaders)).path("rows");
        assertThat(monthlyAliased).hasSize(2);
        assertThat(monthlyAliased.get(0).path("ym").asText()).isEqualTo("2026-01");
        assertThat(monthlyAliased.get(1).path("ym").asText()).isEqualTo("2026-02");
        assertThat(pM1.path("id").asLong()).isPositive();
    }
}
