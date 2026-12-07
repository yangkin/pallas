package com.tcl.csot.zhiye.service.cloud;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.config.AuthProperties;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.entity.SsoUser;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 发布访问级别（20.4.1）、菜单/角色 RBAC 授权与「谁在用」：
 * - public 内网公开（默认）/ login 员工登录 / members 指定人员（登录名名单）
 * - 管理员 = 作者（工作空间的主人）+ 管理员名单；默认拥有全部菜单与管理员数据权限
 * - rbac_config（JSONB）：保存自定义菜单、自定义角色与成员级菜单/角色授权（memberGrants），并与 cloud/policies.json 声明合并
 * - 站点会话：cookie 只写在应用自己的子域名上，库里只存哈希
 */
@Service
public class AccessService {
    public static final Set<String> LEVELS = Set.of("public", "login", "members");
    private static final Pattern LOGIN = Pattern.compile("[A-Za-z0-9._@\\-]{1,64}");
    public static final int SESSION_DAYS = 7;

    public record MemberGrant(List<String> menus, List<String> roles) {
        public MemberGrant {
            menus = menus == null ? List.of() : List.copyOf(menus);
            roles = roles == null ? List.of() : List.copyOf(roles);
        }
    }

    public record RbacConfig(
            List<CloudPolicy.MenuDef> menus,
            List<CloudPolicy.RoleDef> roles,
            Map<String, MemberGrant> memberGrants
    ) {
        public static final RbacConfig EMPTY = new RbacConfig(List.of(), List.of(), Map.of());

        public RbacConfig {
            menus = menus == null ? List.of() : List.copyOf(menus);
            roles = roles == null ? List.of() : List.copyOf(roles);
            memberGrants = memberGrants == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(memberGrants));
        }

        public boolean isEmpty() {
            return menus.isEmpty() && roles.isEmpty() && memberGrants.isEmpty();
        }
    }

    public record Access(String level, List<String> members, List<String> admins, RbacConfig rbac) {
        public Access(String level, List<String> members, List<String> admins) {
            this(level, members, admins, RbacConfig.EMPTY);
        }

        public Access {
            members = members == null ? List.of() : List.copyOf(members);
            admins = admins == null ? List.of() : List.copyOf(admins);
            rbac = rbac == null ? RbacConfig.EMPTY : rbac;
        }

        public boolean needsLogin() { return !"public".equals(level); }
    }

    private final JdbcClient jdbc;
    private final AppRepository apps;
    private final AuthProperties auth;
    private final ZhiyeProperties props;
    @Autowired(required = false)
    @Lazy
    private CloudService cloudService;

    public AccessService(JdbcClient jdbc, AppRepository apps, AuthProperties auth, ZhiyeProperties props) {
        this.jdbc = jdbc;
        this.apps = apps;
        this.auth = auth;
        this.props = props;
    }

    public boolean ssoAvailable() { return auth.ssoEnabled(); }

    public Access get(String appId) {
        return jdbc.sql("select level, members, admins, rbac_config from app_site_access where app_id = ?").param(appId)
                .query((rs, i) -> new Access(
                        rs.getString(1),
                        Json.read(rs.getString(2), new TypeReference<List<String>>() {}),
                        Json.read(rs.getString(3), new TypeReference<List<String>>() {}),
                        parseRbac(rs.getString(4))))
                .optional().orElse(new Access("public", List.of(), List.of(), RbacConfig.EMPTY));
    }

    /** 读取已发布线上站点生效的访问与 RBAC 快照；若老应用尚未对齐则先按历史版本对齐，避免漏带草稿分叉 */
    public Access getPublished(String appId) {
        if (cloudService != null) {
            cloudService.ensurePublishedSchemaState(appId);
        }
        return jdbc.sql("""
                select published_level, published_members, published_admins, published_rbac_config,
                       level, members, admins, rbac_config
                from app_site_access where app_id = ?
                """).param(appId)
                .query((rs, i) -> {
                    String pubLevel = rs.getString(1);
                    if (pubLevel != null && !pubLevel.isBlank()) {
                        return new Access(
                                pubLevel,
                                rs.getString(2) == null ? List.of() : Json.read(rs.getString(2), new TypeReference<List<String>>() {}),
                                rs.getString(3) == null ? List.of() : Json.read(rs.getString(3), new TypeReference<List<String>>() {}),
                                parseRbac(rs.getString(4)));
                    }
                    return new Access(
                            rs.getString(5),
                            Json.read(rs.getString(6), new TypeReference<List<String>>() {}),
                            Json.read(rs.getString(7), new TypeReference<List<String>>() {}),
                            parseRbac(rs.getString(8)));
                })
                .optional().orElse(new Access("public", List.of(), List.of(), RbacConfig.EMPTY));
    }

    /** 将指定的访问与 RBAC 快照提升为线上已发布生效配置（不影响草稿列，用于发布、审批生效、线上回退） */
    public Access promotePublished(String appId, Access snapshot) {
        Access src = snapshot == null ? get(appId) : snapshot;
        String level = (src.level() == null || !LEVELS.contains(src.level())) ? "public" : src.level();
        List<String> m = src.members() == null ? List.of() : src.members();
        List<String> a = src.admins() == null ? List.of() : src.admins();
        RbacConfig r = src.rbac() == null ? RbacConfig.EMPTY : src.rbac();
        jdbc.sql("""
                insert into app_site_access (
                    app_id, level, members, admins, rbac_config,
                    published_level, published_members, published_admins, published_rbac_config, published_updated_at, updated_at
                ) values (?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?::jsonb, ?::jsonb, ?::jsonb, now(), now())
                on conflict (app_id) do update set
                    published_level = excluded.published_level,
                    published_members = excluded.published_members,
                    published_admins = excluded.published_admins,
                    published_rbac_config = excluded.published_rbac_config,
                    published_updated_at = now()
                """).params(
                appId, level, Json.write(m), Json.write(a), Json.write(r),
                level, Json.write(m), Json.write(a), Json.write(r)
        ).update();
        return getPublished(appId);
    }

    /** 从任意 JSON 节点解析 RbacConfig（供发布快照 / 回退恢复复用） */
    public static RbacConfig parseRbacNode(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return RbacConfig.EMPTY;
        return parseRbac(Json.write(node));
    }

    /** 兼容旧 4 参更新：保留已有 rbac_config，避免管理后台或旧客户端覆盖菜单权限配置 */
    public Access update(AppRow app, String level, List<String> members, List<String> admins) {
        return update(app, level, members, admins, null, null);
    }

    public Access update(AppRow app, String level, List<String> members, List<String> admins, RbacConfig rbac) {
        return update(app, level, members, admins, rbac, null);
    }

    /**
     * 更新草稿访问与 RBAC 配置；当应用已上线且存在未发布新草稿、待审发布单、开启发布审核或修改了 RBAC 时，
     * 严禁直接篡改线上 published_* 配置，确保草稿修改不干扰线上用户（审批/发布后再同步上线）。
     */
    public Access update(AppRow app, String level, List<String> members, List<String> admins, RbacConfig rbac, Boolean applyToLive) {
        Access updated = updateDraft(app.id(), level, members, admins, rbac);
        boolean syncLive;
        if (Boolean.TRUE.equals(applyToLive)) {
            syncLive = true;
        } else if (Boolean.FALSE.equals(applyToLive)) {
            syncLive = false;
        } else {
            boolean published = app.publishedVersionId() != null && !app.publishedVersionId().isBlank();
            boolean sameVersion = published && app.publishedVersionId().equals(app.currentVersionId());
            boolean reviewRequired = props != null && props.publish() != null && props.publish().reviewRequired();
            boolean hasPendingReview = published && hasPendingPublishRequest(app.id());
            // 仅在「未开启发布审核 + 无待审单 + 线上与草稿同版本 + 未改 RBAC」的轻量访问名单调整下沿用即时同步
            syncLive = published && sameVersion && !reviewRequired && !hasPendingReview && rbac == null;
        }
        if (syncLive) {
            promotePublished(app.id(), updated);
        }
        return updated;
    }

    public Access update(String appId, String level, List<String> members, List<String> admins, RbacConfig rbac) {
        return updateDraft(appId, level, members, admins, rbac);
    }

    private Access updateDraft(String appId, String level, List<String> members, List<String> admins, RbacConfig rbac) {
        if (level == null || !LEVELS.contains(level)) throw ApiException.validation("访问级别只能是：内网公开 / 员工登录 / 指定人员");
        if (!"public".equals(level) && !auth.ssoEnabled())
            throw new ApiException(HttpStatus.CONFLICT, "SSO_UNAVAILABLE", "当前环境还没有接入公司统一登录，暂时只能选「内网公开」");
        List<String> m = cleanLogins(members, "成员"), a = cleanLogins(admins, "管理员");
        if ("members".equals(level) && m.isEmpty() && a.isEmpty()) throw ApiException.validation("「指定人员」至少要填一个登录名");
        if (rbac == null) {
            jdbc.sql("""
                    insert into app_site_access (app_id, level, members, admins, updated_at) values (?, ?, ?::jsonb, ?::jsonb, now())
                    on conflict (app_id) do update set level = excluded.level, members = excluded.members, admins = excluded.admins, updated_at = now()
                    """).params(appId, level, Json.write(m), Json.write(a)).update();
        } else {
            RbacConfig clean = cleanRbac(rbac);
            jdbc.sql("""
                    insert into app_site_access (app_id, level, members, admins, rbac_config, updated_at) values (?, ?, ?::jsonb, ?::jsonb, ?::jsonb, now())
                    on conflict (app_id) do update set level = excluded.level, members = excluded.members, admins = excluded.admins,
                        rbac_config = excluded.rbac_config, updated_at = now()
                    """).params(appId, level, Json.write(m), Json.write(a), Json.write(clean)).update();
        }
        return get(appId);
    }

    private boolean hasPendingPublishRequest(String appId) {
        Boolean b = jdbc.sql("select exists(select 1 from publish_request where app_id = ? and status = 'pending')")
                .param(appId).query(Boolean.class).single();
        return Boolean.TRUE.equals(b);
    }

    private static RbacConfig parseRbac(String raw) {
        if (raw == null || raw.isBlank() || "{}".equals(raw.trim())) return RbacConfig.EMPTY;
        try {
            JsonNode root = Json.M.readTree(raw);
            if (root == null || !root.isObject()) return RbacConfig.EMPTY;
            List<CloudPolicy.MenuDef> menus = new ArrayList<>();
            JsonNode mn = root.get("menus");
            if (mn != null && mn.isArray()) {
                for (JsonNode x : mn) {
                    String k = x.path("key").asText("").trim();
                    if (k.isEmpty()) continue;
                    String label = x.path("label").asText(k).trim();
                    String path = x.hasNonNull("path") ? x.get("path").asText(null) : null;
                    String desc = x.hasNonNull("description") ? x.get("description").asText(null) : null;
                    menus.add(new CloudPolicy.MenuDef(k, label.isEmpty() ? k : label, path, desc));
                }
            }
            List<CloudPolicy.RoleDef> roles = new ArrayList<>();
            JsonNode rn = root.get("roles");
            if (rn != null && rn.isArray()) {
                for (JsonNode x : rn) {
                    String k = x.path("key").asText("").trim();
                    if (k.isEmpty()) continue;
                    String label = x.path("label").asText(k).trim();
                    List<String> rms = readStringArray(x.get("menus"));
                    roles.add(new CloudPolicy.RoleDef(k, label.isEmpty() ? k : label, rms));
                }
            }
            Map<String, MemberGrant> grants = new LinkedHashMap<>();
            JsonNode gn = root.get("memberGrants");
            if (gn != null && gn.isObject()) {
                gn.fields().forEachRemaining(e -> {
                    String login = e.getKey().trim();
                    if (login.isEmpty() || !e.getValue().isObject()) return;
                    grants.put(login, new MemberGrant(
                            readStringArray(e.getValue().get("menus")),
                            readStringArray(e.getValue().get("roles"))));
                });
            }
            return new RbacConfig(menus, roles, grants);
        } catch (Exception ignored) {
            return RbacConfig.EMPTY;
        }
    }

    private static List<String> readStringArray(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) return List.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (JsonNode x : node) {
            if (x.isTextual()) {
                String s = x.asText().trim();
                if (!s.isEmpty()) out.add(s);
            }
        }
        return new ArrayList<>(out);
    }

    private static RbacConfig cleanRbac(RbacConfig in) {
        if (in == null) return RbacConfig.EMPTY;
        LinkedHashMap<String, CloudPolicy.MenuDef> menus = new LinkedHashMap<>();
        if (in.menus() != null) {
            for (CloudPolicy.MenuDef m : in.menus()) {
                if (m == null) continue;
                String key = m.key() == null ? "" : m.key().trim();
                if (!CloudPolicy.KEY_PATTERN.matcher(key).matches()) {
                    throw ApiException.validation("菜单 key「" + key + "」不合法（需小写字母开头，仅含小写字母、数字、_ 或 -）");
                }
                String label = m.label() == null || m.label().isBlank() ? key : m.label().trim();
                if (label.length() > 60) label = label.substring(0, 60);
                String path = m.path() == null || m.path().isBlank() ? null : m.path().trim();
                if (path != null && path.length() > 120) path = path.substring(0, 120);
                String desc = m.description() == null || m.description().isBlank() ? null : m.description().trim();
                if (desc != null && desc.length() > 160) desc = desc.substring(0, 160);
                menus.put(key, new CloudPolicy.MenuDef(key, label, path, desc));
                if (menus.size() > CloudPolicy.MAX_MENUS) throw ApiException.validation("最多配置 " + CloudPolicy.MAX_MENUS + " 个自定义菜单");
            }
        }
        LinkedHashMap<String, CloudPolicy.RoleDef> roles = new LinkedHashMap<>();
        if (in.roles() != null) {
            for (CloudPolicy.RoleDef r : in.roles()) {
                if (r == null) continue;
                String key = r.key() == null ? "" : r.key().trim();
                if (!CloudPolicy.KEY_PATTERN.matcher(key).matches()) {
                    throw ApiException.validation("角色 key「" + key + "」不合法（需小写字母开头，仅含小写字母、数字、_ 或 -）");
                }
                String label = r.label() == null || r.label().isBlank() ? key : r.label().trim();
                if (label.length() > 60) label = label.substring(0, 60);
                List<String> rms = cleanKeyList(r.menus(), "角色 " + key + " 的菜单");
                roles.put(key, new CloudPolicy.RoleDef(key, label, rms));
                if (roles.size() > CloudPolicy.MAX_ROLES) throw ApiException.validation("最多配置 " + CloudPolicy.MAX_ROLES + " 个自定义角色");
            }
        }
        Map<String, MemberGrant> grants = new LinkedHashMap<>();
        if (in.memberGrants() != null) {
            for (var e : in.memberGrants().entrySet()) {
                String login = e.getKey() == null ? "" : e.getKey().trim();
                if (login.isEmpty()) continue;
                if (!LOGIN.matcher(login).matches()) {
                    throw ApiException.validation("成员权限中的登录名「" + login + "」不合法");
                }
                MemberGrant g = e.getValue();
                List<String> gm = cleanKeyList(g == null ? null : g.menus(), "成员 " + login + " 的菜单权限");
                List<String> gr = cleanKeyList(g == null ? null : g.roles(), "成员 " + login + " 的角色权限");
                if (!gm.isEmpty() || !gr.isEmpty()) {
                    grants.put(login, new MemberGrant(gm, gr));
                }
                if (grants.size() > 500) throw ApiException.validation("成员权限配置最多 500 人");
            }
        }
        return new RbacConfig(new ArrayList<>(menus.values()), new ArrayList<>(roles.values()), grants);
    }

    private static List<String> cleanKeyList(List<String> raw, String what) {
        if (raw == null || raw.isEmpty()) return List.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String s : raw) {
            if (s == null || s.isBlank()) continue;
            String t = s.trim();
            if (!CloudPolicy.KEY_PATTERN.matcher(t).matches()) {
                throw ApiException.validation(what + "包含非法标识「" + t + "」");
            }
            out.add(t);
        }
        return new ArrayList<>(out);
    }

    private static List<String> cleanLogins(List<String> in, String what) {
        if (in == null) return List.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String s : in) {
            if (s == null || s.isBlank()) continue;
            String t = s.trim();
            if (!LOGIN.matcher(t).matches()) throw ApiException.validation(what + "「" + t + "」不是合法的登录名（字母、数字、. _ - @）");
            out.add(t);
        }
        if (out.size() > 500) throw ApiException.validation(what + "最多 500 人");
        return new ArrayList<>(out);
    }

    /** 作者：应用所在工作空间的主人（免登录环境下没有） */
    public Optional<SsoUser> author(String appId) {
        return jdbc.sql("""
                select u.id, u.sso_user_id, u.login_name, u.real_name, u.email, u.tenant_num
                from app a join workspace w on w.id = a.workspace_id join app_user u on u.id = w.owner_user_id where a.id = ?""")
                .param(appId)
                .query((rs, i) -> new SsoUser(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)))
                .optional();
    }

    private static boolean containsLoginIgnoreCase(List<String> list, String loginName) {
        if (list == null || list.isEmpty() || loginName == null || loginName.isBlank()) return false;
        for (String item : list) {
            if (item != null && item.equalsIgnoreCase(loginName)) return true;
        }
        return false;
    }

    private static MemberGrant findGrantIgnoreCase(Map<String, MemberGrant> grants, String loginName) {
        if (grants == null || grants.isEmpty() || loginName == null || loginName.isBlank()) return null;
        MemberGrant exact = grants.get(loginName);
        if (exact != null) return exact;
        for (var e : grants.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(loginName)) return e.getValue();
        }
        return null;
    }

    public boolean isAdmin(String appId, SsoUser user) {
        return isAdmin(appId, user, false);
    }

    public boolean isAdminPublished(String appId, SsoUser user) {
        return isAdmin(appId, user, true);
    }

    public boolean isAdmin(String appId, SsoUser user, boolean published) {
        if (user == null) return false;
        if (author(appId).map(a -> a.id().equals(user.id())
                || (a.loginName() != null && a.loginName().equalsIgnoreCase(user.loginName()))).orElse(false)) return true;
        Access acc = published ? getPublished(appId) : get(appId);
        return containsLoginIgnoreCase(acc.admins(), user.loginName());
    }

    public boolean canVisit(String appId, Access access, SsoUser user) {
        if (!access.needsLogin()) return true;
        if (user == null) return false;
        if ("login".equals(access.level())) return true;
        return containsLoginIgnoreCase(access.members(), user.loginName())
                || containsLoginIgnoreCase(access.admins(), user.loginName())
                || author(appId).map(a -> a.id().equals(user.id())
                || (a.loginName() != null && a.loginName().equalsIgnoreCase(user.loginName()))).orElse(false);
    }

    /** 仅凭 SSO 登录名判断是否允许访问该已发布应用（用于非平台白名单员工的站点免平台直连鉴权） */
    public boolean canVisitLogin(String appId, Access access, String loginName) {
        if (!access.needsLogin()) return true;
        if (loginName == null || loginName.isBlank()) return false;
        if ("login".equals(access.level())) return true;
        if (containsLoginIgnoreCase(access.members(), loginName) || containsLoginIgnoreCase(access.admins(), loginName)) {
            return true;
        }
        return author(appId).map(a -> a.loginName() != null && a.loginName().equalsIgnoreCase(loginName)).orElse(false);
    }

    private CloudPolicy.ParsedPolicies declaredPolicies(String appId) {
        return declaredPolicies(appId, false);
    }

    private CloudPolicy.ParsedPolicies declaredPolicies(String appId, boolean published) {
        if (cloudService == null) return CloudPolicy.ParsedPolicies.EMPTY;
        if (!published) return cloudService.readPoliciesMeta(appId);
        String pubVerId = apps.findById(appId).map(AppRow::publishedVersionId).orElse(null);
        return pubVerId == null ? CloudPolicy.ParsedPolicies.EMPTY : cloudService.readPoliciesMeta(appId, pubVerId);
    }

    private List<CloudPolicy.MenuDef> mergedMenus(CloudPolicy.ParsedPolicies declared, RbacConfig rbac) {
        LinkedHashMap<String, CloudPolicy.MenuDef> map = new LinkedHashMap<>();
        if (declared != null && declared.menus() != null) {
            for (var m : declared.menus()) map.put(m.key(), m);
        }
        if (rbac != null && rbac.menus() != null) {
            for (var m : rbac.menus()) map.put(m.key(), m);
        }
        return new ArrayList<>(map.values());
    }

    private Map<String, CloudPolicy.RoleDef> mergedRoleMap(CloudPolicy.ParsedPolicies declared, RbacConfig rbac) {
        LinkedHashMap<String, CloudPolicy.RoleDef> map = new LinkedHashMap<>();
        if (declared != null && declared.roles() != null) {
            for (var r : declared.roles()) map.put(r.key(), r);
        }
        if (rbac != null && rbac.roles() != null) {
            for (var r : rbac.roles()) map.put(r.key(), r);
        }
        return map;
    }

    private CloudPolicy.Who attachGrants(String appId, CloudPolicy.Who base, boolean published) {
        if (base == null || base.anonymous()) return CloudPolicy.Who.ANON;
        Access acc = published ? getPublished(appId) : get(appId);
        CloudPolicy.ParsedPolicies declared = declaredPolicies(appId, published);
        List<CloudPolicy.MenuDef> allMenus = mergedMenus(declared, acc.rbac());
        Map<String, CloudPolicy.RoleDef> roleMap = mergedRoleMap(declared, acc.rbac());

        if (base.admin()) {
            LinkedHashSet<String> menus = new LinkedHashSet<>();
            for (var m : allMenus) menus.add(m.key());
            menus.add("*");
            return base.withGrants(Set.of("admin"), menus);
        }

        LinkedHashSet<String> roles = new LinkedHashSet<>();
        LinkedHashSet<String> menus = new LinkedHashSet<>();
        MemberGrant grant = findGrantIgnoreCase(acc.rbac().memberGrants(), base.loginName());
        if (grant != null) {
            for (String roleKey : grant.roles()) {
                roles.add(roleKey);
                CloudPolicy.RoleDef rd = roleMap.get(roleKey);
                if (rd != null) menus.addAll(rd.menus());
            }
            menus.addAll(grant.menus());
        }
        return base.withGrants(roles, menus);
    }

    public CloudPolicy.Who who(String appId, SsoUser user) {
        return who(appId, user, false);
    }

    public CloudPolicy.Who whoPublished(String appId, SsoUser user) {
        return who(appId, user, true);
    }

    public CloudPolicy.Who who(String appId, SsoUser user, boolean published) {
        if (user == null) return CloudPolicy.Who.ANON;
        CloudPolicy.Who base = new CloudPolicy.Who(
                user.id(),
                user.loginName(),
                user.realName() == null ? user.loginName() : user.realName(),
                isAdmin(appId, user, published)
        );
        return attachGrants(appId, base, published);
    }

    /**
     * 预览里令牌代表的身份：
     * - admin = 作者本人（拥有全部菜单与管理员权限）
     * - member = 模拟的普通员工
     * - member:<loginName> = 模拟指定成员（确定性 userId = "preview:<loginName>"，按真实 rbac_config 解析 roles / menus）
     * - anon = 模拟未登录
     */
    public CloudPolicy.Who previewWho(String appId, String role) {
        if ("anon".equals(role)) return CloudPolicy.Who.ANON;
        if ("member".equals(role)) {
            return attachGrants(appId, new CloudPolicy.Who("preview-member", "preview-member", "示例员工", false), false);
        }
        if (role != null && role.startsWith("member:")) {
            String login = role.substring("member:".length()).trim();
            if (!login.isEmpty()) {
                var realUser = jdbc.sql("""
                        select id, login_name, real_name
                        from app_user
                        where lower(login_name) = lower(?)
                        order by last_login_at desc nulls last, created_at desc
                        limit 1
                        """).param(login)
                        .query((rs, i) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)})
                        .optional();
                if (realUser.isPresent()) {
                    String[] u = realUser.get();
                    String realLogin = (u[1] != null && !u[1].isBlank()) ? u[1] : login;
                    String realName = (u[2] != null && !u[2].isBlank()) ? u[2] : realLogin;
                    return attachGrants(appId, new CloudPolicy.Who(u[0], realLogin, realName + "（预览）", false), false);
                }
                return attachGrants(appId, new CloudPolicy.Who("preview:" + login, login, login + "（预览）", false), false);
            }
        }
        CloudPolicy.Who authorWho = author(appId)
                .map(a -> new CloudPolicy.Who(a.id(), a.loginName(), a.realName() == null ? a.loginName() : a.realName(), true))
                .orElse(new CloudPolicy.Who("author", "author", "我（作者）", true));
        return attachGrants(appId, authorWho, false);
    }

    /** 表的预设或菜单门禁需要知道「是谁」、访问级别却是内网公开：发布前拦下 */
    public List<String> tablesNeedingLogin(String appId) {
        return jdbc.sql("select name, policy from app_cloud_table t join app_cloud c on c.app_id = t.app_id where t.app_id = ? and c.status = 'on' order by name")
                .param(appId)
                .query((rs, i) -> CloudPolicy.TablePolicy.fromJson(Json.read(rs.getString(2))).needsLogin() ? rs.getString(1) : null)
                .list().stream().filter(Objects::nonNull).toList();
    }

    /** 指定版本的云表权限校验（供按版本发布或审批通过时精确校验，不受更新的草稿干扰） */
    public List<String> tablesNeedingLoginForVersion(String appId, String versionId, Map<String, JsonNode> policyOverrides) {
        if (cloudService == null || !cloudService.isOn(appId)) return List.of();
        Map<String, JsonNode> policies = (policyOverrides != null && !policyOverrides.isEmpty())
                ? policyOverrides
                : cloudService.inspectVersionSchemaSnapshot(appId, versionId).policies();
        List<String> need = new ArrayList<>();
        for (var e : policies.entrySet()) {
            if (CloudPolicy.TablePolicy.fromJson(e.getValue()).needsLogin()) need.add(e.getKey());
        }
        return need;
    }

    /** 控制台/发布视图用的表权限摘要（表名、行级预设、菜单/角色门禁、自定义归属字段） */
    public List<Map<String, Object>> tablePolicySummaries(String appId) {
        return jdbc.sql("select name, policy from app_cloud_table t join app_cloud c on c.app_id = t.app_id where t.app_id = ? and c.status = 'on' order by name")
                .param(appId)
                .query((rs, i) -> {
                    CloudPolicy.TablePolicy tp = CloudPolicy.TablePolicy.fromJson(Json.read(rs.getString(2)));
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("table", rs.getString(1));
                    m.put("preset", tp.preset());
                    m.put("allowMenus", tp.allowMenus());
                    m.put("allowRoles", tp.allowRoles());
                    m.put("readMenus", tp.readMenus());
                    m.put("writeMenus", tp.writeMenus());
                    m.put("readRoles", tp.readRoles());
                    m.put("writeRoles", tp.writeRoles());
                    m.put("readAllRoles", tp.readAllRoles());
                    m.put("readAllMenus", tp.readAllMenus());
                    if (tp.ownerField() != null) m.put("ownerField", tp.ownerField());
                    if (tp.assigneeField() != null) m.put("assigneeField", tp.assigneeField());
                    return m;
                }).list();
    }

    /** 绑定的 agw_user 数据源按当前登录访问者工号鉴权，访问级别却是内网公开：发布前拦下 */
    public List<String> sourcesNeedingLogin(String appId) {
        return jdbc.sql("""
                select coalesce(nullif(s.name, ''), s.key)
                from app_data_source b join data_source s on s.id = b.source_id
                where b.app_id = ? and s.deleted_at is null and s.auth_type = 'agw_user'
                order by b.created_at, s.key
                """).param(appId).query(String.class).list();
    }

    // ---------- 站点会话 ----------

    public static final String SITE_COOKIE = "zhiye_site";

    /** 发布站点请求里的登录用户（cookie 只在应用子域名上） */
    public Optional<SsoUser> siteUser(String appId, jakarta.servlet.http.HttpServletRequest req) {
        if (req.getCookies() == null) return Optional.empty();
        for (var c : req.getCookies()) if (SITE_COOKIE.equals(c.getName())) return sessionUser(appId, c.getValue());
        return Optional.empty();
    }

    /** 不写 Domain：host-only cookie，只在这个应用的子域名上有效，其他应用和平台拿不到；按站点协议决定 Secure，兼容主站 HTTPS + 站点 HTTP 部署 */
    public String siteCookie(String value, java.time.Duration maxAge) {
        boolean siteHttps = props != null && props.site() != null && "https".equalsIgnoreCase(props.site().siteScheme());
        boolean secure = siteHttps && auth.sso().secureCookie();
        return org.springframework.http.ResponseCookie.from(SITE_COOKIE, value).httpOnly(true).secure(secure)
                .sameSite("Lax").path("/").maxAge(maxAge).build().toString();
    }

    /** 注入到页面的 window.zhiye.user：{id, loginName, name, email, admin, roles, menus}；未登录为 null */
    public Map<String, Object> userView(String appId, SsoUser user) {
        return userView(appId, user, false);
    }

    public Map<String, Object> userViewPublished(String appId, SsoUser user) {
        return userView(appId, user, true);
    }

    public Map<String, Object> userView(String appId, SsoUser user, boolean published) {
        if (user == null) return null;
        CloudPolicy.Who w = who(appId, user, published);
        Map<String, Object> m = new LinkedHashMap<>(user.view());
        m.put("name", m.remove("realName"));
        m.put("admin", w.admin());
        m.put("roles", new ArrayList<>(w.roles()));
        m.put("menus", new ArrayList<>(w.menus()));
        return m;
    }

    public Map<String, Object> userView(CloudPolicy.Who who) {
        return who == null ? null : who.view();
    }

    public String createSession(String appId, String userId) {
        String token = Ids.token();
        jdbc.sql("insert into site_session (token_hash, app_id, user_id, expires_at) values (?, ?, ?, ?)")
                .params(Ids.sha256(token), appId, userId, OffsetDateTime.now(ZoneOffset.UTC).plusDays(SESSION_DAYS)).update();
        return token;
    }

    public Optional<SsoUser> sessionUser(String appId, String token) {
        if (token == null || token.length() > 200) return Optional.empty();
        return jdbc.sql("""
                select u.id, u.sso_user_id, u.login_name, u.real_name, u.email, u.tenant_num
                from site_session s join app_user u on u.id = s.user_id
                where s.token_hash = ? and s.app_id = ? and s.expires_at > now()""")
                .params(Ids.sha256(token), appId)
                .query((rs, i) -> new SsoUser(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)))
                .optional();
    }

    public void deleteSession(String token) {
        if (token != null) jdbc.sql("delete from site_session where token_hash = ?").param(Ids.sha256(token)).update();
    }

    /** 统一登录回调后发的一次性码：60 秒、只能用一次 */
    public String createCode(String appId, String userId, String next) {
        String code = Ids.token();
        jdbc.sql("insert into site_sso_code (code_hash, app_id, user_id, next_path, expires_at) values (?, ?, ?, ?, ?)")
                .params(Ids.sha256(code), appId, userId, next, OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(60)).update();
        return code;
    }

    public record Redeemed(String userId, String next) {}

    @Transactional
    public Optional<Redeemed> redeemCode(String appId, String code) {
        if (code == null || code.length() > 200) return Optional.empty();
        return jdbc.sql("""
                update site_sso_code set used_at = now()
                where code_hash = ? and app_id = ? and used_at is null and expires_at > now()
                returning user_id, next_path""")
                .params(Ids.sha256(code), appId)
                .query((rs, i) -> new Redeemed(rs.getString(1), rs.getString(2))).optional();
    }

    public Map<String, Object> view(AppRow app) {
        Access a = get(app.id());
        CloudPolicy.ParsedPolicies declared = declaredPolicies(app.id());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("level", a.level());
        m.put("members", a.members());
        m.put("admins", a.admins());
        m.put("rbac", a.rbac());
        m.put("declaredMenus", declared.menus());
        m.put("declaredRoles", declared.roles());
        m.put("tablePolicies", tablePolicySummaries(app.id()));
        m.put("ssoAvailable", auth.ssoEnabled());
        m.put("author", author(app.id()).map(SsoUser::view).orElse(null));
        m.put("tablesNeedingLogin", tablesNeedingLogin(app.id()));
        m.put("sourcesNeedingLogin", sourcesNeedingLogin(app.id()));
        m.put("presets", CloudPolicy.presetViews());
        boolean isPublished = app.publishedVersionId() != null && !app.publishedVersionId().isBlank();
        if (isPublished) {
            Access pub = getPublished(app.id());
            boolean hasDrift = !Objects.equals(a.level(), pub.level())
                    || !new LinkedHashSet<>(a.members()).equals(new LinkedHashSet<>(pub.members()))
                    || !new LinkedHashSet<>(a.admins()).equals(new LinkedHashSet<>(pub.admins()))
                    || !Json.write(a.rbac()).equals(Json.write(pub.rbac()));
            Map<String, Object> pubView = new LinkedHashMap<>();
            pubView.put("level", pub.level());
            pubView.put("members", pub.members());
            pubView.put("admins", pub.admins());
            pubView.put("rbac", pub.rbac());
            pubView.put("hasDrift", hasDrift);
            m.put("publishedAccess", pubView);
            boolean sameVer = app.publishedVersionId().equals(app.currentVersionId());
            boolean reviewRequired = props != null && props.publish() != null && props.publish().reviewRequired();
            m.put("draftOnlySave", !sameVer || reviewRequired || hasPendingPublishRequest(app.id()));
            m.put("legacyReconcileAudit", cloudService != null ? cloudService.readPublishedReconcileAudit(app.id()) : null);
        } else {
            m.put("publishedAccess", null);
            m.put("draftOnlySave", false);
            m.put("legacyReconcileAudit", null);
        }
        return m;
    }
}
