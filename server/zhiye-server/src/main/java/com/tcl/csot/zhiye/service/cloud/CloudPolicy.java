package com.tcl.csot.zhiye.service.cloud;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.util.Json;
import org.springframework.http.HttpStatus;

import java.util.*;
import java.util.regex.Pattern;

/**
 * 每张表的权限预设、菜单/角色访问控制（RBAC）与声明式规则（技术方案 20.4.3 / 20.4.4），来自应用源码里的 cloud/policies.json：
 * <pre>
 * {
 *   "menus": [ { "key": "menu1", "label": "菜单1", "path": "/menu1" } ],
 *   "roles": [ { "key": "ops", "label": "运营专员", "menus": ["menu1", "menu3"] } ],
 *   "functions": { "approve": { "allowMenus": ["menu1"], "allowRoles": ["ops"] } },
 *   "tables": {
 *     "inspection": {
 *       "preset": "own_admin_read",
 *       "allowMenus": ["menu3"],
 *       "ownerField": "created_by",
 *       "fields": { "qty": { "required": true, "min": 0 }, "code": { "unique": true }, "status": { "enum": ["待审","通过","驳回"] } },
 *       "transitions": { "status": [ { "from": "待审", "to": ["通过","驳回"], "by": "admin" } ] }
 *     }
 *   }
 * }
 * </pre>
 * 由数据接口层与云函数入口层强制执行，生成的代码和业务人员都不用手写后端鉴权。
 */
public final class CloudPolicy {
    private CloudPolicy() {}

    public static final Pattern KEY_PATTERN = Pattern.compile("[a-z][a-z0-9_-]{0,47}");
    static final int MAX_MENUS = 50;
    static final int MAX_ROLES = 50;

    private static Set<String> immutableOrderedSet(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) return Set.of();
        LinkedHashSet<String> copy = new LinkedHashSet<>();
        for (String s : raw) {
            if (s != null && !s.isBlank()) copy.add(s.trim());
        }
        return copy.isEmpty() ? Set.of() : Collections.unmodifiableSet(copy);
    }

    /**
     * 调用者：
     * - anonymous: userId 为 null
     * - admin: 应用作者或管理员名单里的员工
     * - via: 由云函数代为执行时为 "fn:函数名"（ctx.db 不受表预设与菜单限制；ctx.userDb 剥离 via 以按调用者真实权限执行）
     * - roles / menus: 由应用 rbac_config + cloud/policies.json 解析得到的有效角色与菜单键集合
     * - consoleAdmin: 工作台数据控制台管理者，读取/管理 own 表时不受个人行过滤限制
     */
    public record Who(
            String userId,
            String loginName,
            String name,
            boolean admin,
            String via,
            Set<String> roles,
            Set<String> menus,
            boolean consoleAdmin
    ) {
        public static final Who ANON = new Who(null, null, null, false, null, Set.of(), Set.of(), false);

        public Who {
            roles = immutableOrderedSet(roles);
            menus = immutableOrderedSet(menus);
        }

        public Who(String userId, String loginName, String name, boolean admin) {
            this(userId, loginName, name, admin, null, Set.of(), Set.of(), false);
        }

        public Who(String userId, String loginName, String name, boolean admin, String via) {
            this(userId, loginName, name, admin, via, Set.of(), Set.of(), false);
        }

        public static Who console(String appId) {
            String suffix = appId == null || appId.isBlank() ? "admin" : appId;
            return new Who("console:" + suffix, "console", "控制台管理员", true, null, Set.of("admin"), Set.of("*"), true);
        }

        public boolean anonymous() { return userId == null; }
        public boolean function() { return via != null; }

        public Who viaFunction(String fn) {
            return new Who(userId, loginName, name, admin, "fn:" + fn, roles, menus, consoleAdmin);
        }

        /** 剥离 viaFunction 与 consoleAdmin，用于云函数内 ctx.userDb 严格按调用者真实菜单和行权限操作 */
        public Who withoutFunction() {
            if (via == null && !consoleAdmin) return this;
            return new Who(userId, loginName, name, admin, null, roles, menus, false);
        }

        public Who withGrants(Set<String> roles, Set<String> menus) {
            return new Who(userId, loginName, name, admin, via, roles, menus, consoleAdmin);
        }

        public Who asConsoleAdmin() {
            LinkedHashSet<String> mergedRoles = new LinkedHashSet<>(roles);
            mergedRoles.add("admin");
            LinkedHashSet<String> mergedMenus = new LinkedHashSet<>(menus);
            mergedMenus.add("*");
            return new Who(userId, loginName, name, true, via, mergedRoles, mergedMenus, true);
        }

        public boolean hasMenu(String key) {
            if (key == null || key.isBlank()) return false;
            return admin || consoleAdmin || function() || menus.contains("*") || menus.contains(key);
        }

        public boolean hasRole(String key) {
            if (key == null || key.isBlank()) return false;
            return admin || consoleAdmin || function() || roles.contains(key);
        }

        /** 写入 updated_by：直接调用记用户 id；云函数记 fn:名称:用户 id */
        public String actor() { return via == null ? userId : via + (userId == null ? "" : ":" + userId); }

        public Map<String, Object> view() {
            if (anonymous()) return null;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", userId);
            m.put("loginName", loginName);
            m.put("name", name == null || name.isBlank() ? loginName : name);
            m.put("admin", admin);
            m.put("roles", new ArrayList<>(roles));
            m.put("menus", new ArrayList<>(menus));
            return m;
        }
    }

    public record MenuDef(String key, String label, String path, String description) {}

    public record RoleDef(String key, String label, List<String> menus) {
        public RoleDef {
            menus = menus == null ? List.of() : List.copyOf(menus);
        }
    }

    public record FunctionPolicy(List<String> allowMenus, List<String> allowRoles) {
        public FunctionPolicy {
            allowMenus = allowMenus == null ? List.of() : List.copyOf(allowMenus);
            allowRoles = allowRoles == null ? List.of() : List.copyOf(allowRoles);
        }

        public boolean restricted() {
            return !allowMenus.isEmpty() || !allowRoles.isEmpty();
        }

        public boolean canInvoke(Who who) {
            if (!restricted()) return true;
            if (who != null && (who.consoleAdmin() || who.function() || who.admin())) return true;
            if (who == null || who.anonymous()) return false;
            for (String m : allowMenus) if (who.hasMenu(m)) return true;
            for (String r : allowRoles) if (who.hasRole(r)) return true;
            return false;
        }

        public void checkInvoke(Who who, String fnName) {
            if (!restricted()) return;
            if (who != null && (who.consoleAdmin() || who.function() || who.admin())) return;
            requireLogin(who);
            if (!canInvoke(who)) {
                throw menuForbidden("当前账号无权调用该模块功能" + (fnName == null || fnName.isBlank() ? "" : "（" + fnName + "）"));
            }
        }
    }

    public record TablePolicy(
            String preset,
            List<String> allowMenus,
            List<String> allowRoles,
            List<String> readMenus,
            List<String> writeMenus,
            List<String> readRoles,
            List<String> writeRoles,
            List<String> readAllRoles,
            List<String> readAllMenus,
            String ownerField,
            String assigneeField,
            JsonNode rawPolicy
    ) {
        public TablePolicy {
            preset = preset == null || preset.isBlank() ? DEFAULT_PRESET : preset;
            allowMenus = allowMenus == null ? List.of() : List.copyOf(allowMenus);
            allowRoles = allowRoles == null ? List.of() : List.copyOf(allowRoles);
            readMenus = readMenus == null ? List.of() : List.copyOf(readMenus);
            writeMenus = writeMenus == null ? List.of() : List.copyOf(writeMenus);
            readRoles = readRoles == null ? List.of() : List.copyOf(readRoles);
            writeRoles = writeRoles == null ? List.of() : List.copyOf(writeRoles);
            readAllRoles = readAllRoles == null ? List.of() : List.copyOf(readAllRoles);
            readAllMenus = readAllMenus == null ? List.of() : List.copyOf(readAllMenus);
            ownerField = ownerField == null || ownerField.isBlank() ? null : ownerField.trim();
            assigneeField = assigneeField == null || assigneeField.isBlank() ? null : assigneeField.trim();
        }

        public TablePolicy(
                String preset,
                List<String> allowMenus,
                List<String> allowRoles,
                List<String> readMenus,
                List<String> writeMenus,
                String ownerField,
                JsonNode rawPolicy
        ) {
            this(preset, allowMenus, allowRoles, readMenus, writeMenus,
                    List.of(), List.of(), List.of(), List.of(), ownerField, null, rawPolicy);
        }

        public static TablePolicy fromJson(JsonNode policy) {
            if (policy == null || !policy.isObject()) {
                return new TablePolicy(DEFAULT_PRESET, List.of(), List.of(), List.of(), List.of(),
                        List.of(), List.of(), List.of(), List.of(), null, null, policy);
            }
            String presetId = policy.path("preset").asText(DEFAULT_PRESET);
            if (!PRESETS.containsKey(presetId)) presetId = DEFAULT_PRESET;
            String ownerField = policy.path("ownerField").asText(null);
            if (ownerField != null && ownerField.isBlank()) ownerField = null;
            String assigneeField = policy.path("assigneeField").asText(null);
            if (assigneeField != null && assigneeField.isBlank()) assigneeField = null;
            return new TablePolicy(
                    presetId,
                    readStringList(policy.get("allowMenus")),
                    readStringList(policy.get("allowRoles")),
                    readStringList(policy.get("readMenus")),
                    readStringList(policy.get("writeMenus")),
                    readStringList(policy.get("readRoles")),
                    readStringList(policy.get("writeRoles")),
                    readStringList(policy.get("readAllRoles")),
                    readStringList(policy.get("readAllMenus")),
                    ownerField,
                    assigneeField,
                    policy
            );
        }

        public boolean isMenuGated() {
            return !allowMenus.isEmpty() || !allowRoles.isEmpty()
                    || !readMenus.isEmpty() || !writeMenus.isEmpty()
                    || !readRoles.isEmpty() || !writeRoles.isEmpty()
                    || !readAllRoles.isEmpty() || !readAllMenus.isEmpty();
        }

        public boolean needsLogin() {
            return PRESETS.getOrDefault(preset, PRESETS.get(DEFAULT_PRESET)).needsLogin() || isMenuGated();
        }

        public String effectiveOwnerColumn() {
            return ownerField == null ? "created_by" : ownerField;
        }

        public boolean hasCustomOwnerField() {
            return ownerField != null && !"created_by".equals(ownerField);
        }

        public boolean hasAssigneeField() {
            return assigneeField != null && !assigneeField.isBlank();
        }

        public List<String> effectiveReadMenus() {
            return !readMenus.isEmpty() ? readMenus : allowMenus;
        }

        public List<String> effectiveWriteMenus() {
            return !writeMenus.isEmpty() ? writeMenus : allowMenus;
        }

        public List<String> effectiveReadRoles() {
            return !readRoles.isEmpty() ? readRoles : allowRoles;
        }

        public List<String> effectiveWriteRoles() {
            return !writeRoles.isEmpty() ? writeRoles : allowRoles;
        }

        public boolean hasReadAllGrant(Who who) {
            if (who == null || who.anonymous()) return false;
            if (who.consoleAdmin() || who.function() || who.admin()) return true;
            for (String r : readAllRoles) if (who.hasRole(r)) return true;
            for (String m : readAllMenus) if (who.hasMenu(m)) return true;
            return false;
        }

        private boolean matchesGate(List<String> requiredMenus, List<String> requiredRoles, Who who) {
            if (requiredMenus.isEmpty() && requiredRoles.isEmpty()) return true;
            if (who != null && (who.consoleAdmin() || who.function() || who.admin())) return true;
            if (who == null || who.anonymous()) return false;
            for (String m : requiredMenus) if (who.hasMenu(m)) return true;
            for (String r : requiredRoles) if (who.hasRole(r)) return true;
            return false;
        }

        public void checkReadAccess(Who who) {
            if (who != null && (who.consoleAdmin() || who.function())) return;
            List<String> reqMenus = effectiveReadMenus();
            List<String> reqRoles = effectiveReadRoles();
            if (reqMenus.isEmpty() && reqRoles.isEmpty()) return;
            requireLogin(who);
            if (!matchesGate(reqMenus, reqRoles, who)) {
                throw menuForbidden("当前账号无权访问该模块数据");
            }
        }

        public void checkWriteAccess(Who who) {
            if (who != null && (who.consoleAdmin() || who.function())) return;
            List<String> reqMenus = effectiveWriteMenus();
            List<String> reqRoles = effectiveWriteRoles();
            if (reqMenus.isEmpty() && reqRoles.isEmpty()) return;
            requireLogin(who);
            if (!matchesGate(reqMenus, reqRoles, who)) {
                throw menuForbidden("当前账号无权操作该模块数据");
            }
        }

        public boolean canRead(Who who) {
            if (who != null && (who.consoleAdmin() || who.function())) return true;
            if (!matchesGate(effectiveReadMenus(), effectiveReadRoles(), who)) return false;
            Preset p = PRESETS.getOrDefault(preset, PRESETS.get(DEFAULT_PRESET));
            return switch (p.read()) {
                case "all" -> true;
                case "admin" -> who != null && !who.anonymous() && (who.admin() || hasReadAllGrant(who));
                case "own", "own_admin" -> who != null && !who.anonymous();
                default -> false;
            };
        }

        public boolean canWrite(Who who) {
            if (who != null && (who.consoleAdmin() || who.function())) return true;
            if (!matchesGate(effectiveWriteMenus(), effectiveWriteRoles(), who)) return false;
            Preset p = PRESETS.getOrDefault(preset, PRESETS.get(DEFAULT_PRESET));
            return switch (p.write()) {
                case "all", "insert_all" -> true;
                case "admin" -> who != null && !who.anonymous() && who.admin();
                case "own", "own_admin" -> who != null && !who.anonymous();
                case "function" -> false;
                default -> false;
            };
        }
    }

    public record ParsedPolicies(
            Map<String, ObjectNode> tables,
            List<MenuDef> menus,
            List<RoleDef> roles,
            Map<String, FunctionPolicy> functions
    ) {
        public static final ParsedPolicies EMPTY = new ParsedPolicies(Map.of(), List.of(), List.of(), Map.of());
    }

    public record Preset(String id, String label, String read, String write, boolean needsLogin) {}

    /** 读 / 写：all = 所有人，own = 本人，admin = 管理员，own_admin = 本人 + 管理员（审批），insert_all = 所有人只能新增 */
    public static final Map<String, Preset> PRESETS = new LinkedHashMap<>();
    static {
        for (Preset p : List.of(
                new Preset("shared", "所有人可看可改", "all", "all", false),
                new Preset("admin_write", "所有人可看，管理员可改", "all", "admin", true),
                new Preset("own", "每人只看和改自己的", "own", "own", true),
                new Preset("own_admin_read", "自己提交，管理员看全部", "own_admin", "own_admin", true),
                new Preset("anon_submit", "免登录可提交，管理员查看", "admin", "insert_all", false),
                new Preset("function_write", "所有人可看，仅云函数可改", "all", "function", false)))
            PRESETS.put(p.id(), p);
    }
    public static final String DEFAULT_PRESET = "shared";

    public static Preset preset(JsonNode policy) {
        String id = policy == null ? null : policy.path("preset").asText(null);
        return PRESETS.getOrDefault(id == null ? DEFAULT_PRESET : id, PRESETS.get(DEFAULT_PRESET));
    }

    static ApiException denied(String message) {
        return new ApiException(HttpStatus.FORBIDDEN, "CLOUD_FORBIDDEN", message);
    }

    public static ApiException menuForbidden(String message) {
        return new ApiException(HttpStatus.FORBIDDEN, "MENU_FORBIDDEN", message);
    }

    static ApiException loginRequired() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "CLOUD_LOGIN_REQUIRED", "这个操作需要先登录");
    }

    /** 读：返回附加的 where 条件（null 表示不限制）；没有权限直接抛 */
    static String readFilter(Preset p, Who who) {
        return readFilter(p, who, "created_by");
    }

    static String readFilter(JsonNode policy, Who who) {
        TablePolicy tp = TablePolicy.fromJson(policy);
        tp.checkReadAccess(who);
        if (who != null && (who.consoleAdmin() || who.function() || who.admin())) return null;
        Preset p = preset(policy);
        return switch (p.read()) {
            case "all" -> null;
            case "admin" -> {
                requireLogin(who);
                if (!tp.hasReadAllGrant(who)) throw denied("只有管理员能查看这张表");
                yield null;
            }
            case "own", "own_admin" -> {
                requireLogin(who);
                if (tp.hasReadAllGrant(who)) yield null;
                yield rowScopeExpr(tp, who);
            }
            default -> throw denied("没有读取权限");
        };
    }

    static List<Object> readFilterParams(JsonNode policy, Who who) {
        if (who == null || who.anonymous() || who.consoleAdmin() || who.function() || who.admin()) return List.of();
        TablePolicy tp = TablePolicy.fromJson(policy);
        if (tp.hasReadAllGrant(who)) return List.of();
        String r = preset(policy).read();
        if (!"own".equals(r) && !"own_admin".equals(r)) return List.of();
        return rowScopeParams(tp, who);
    }

    private static String readFilter(Preset p, Who who, String ownerCol) {
        if (who != null && (who.consoleAdmin() || who.function() || who.admin())) return null;
        String colExpr = ownerFilterExpr(ownerCol);
        return switch (p.read()) {
            case "all" -> null;
            case "admin" -> { requireLogin(who); if (!who.admin()) throw denied("只有管理员能查看这张表"); yield null; }
            case "own", "own_admin" -> { requireLogin(who); yield colExpr; }
            default -> throw denied("没有读取权限");
        };
    }

    /** 新增 */
    static void checkInsert(Preset p, Who who) {
        if (who != null && (who.consoleAdmin() || who.function())) return;
        switch (p.write()) {
            case "all", "insert_all" -> { }
            case "admin" -> { requireLogin(who); if (!who.admin()) throw denied("只有管理员能新增"); }
            case "own", "own_admin" -> requireLogin(who);
            case "function" -> throw denied("只能由云函数写入，请通过应用内操作");
            default -> throw denied("没有写入权限");
        }
    }

    static void checkInsert(JsonNode policy, Who who) {
        TablePolicy tp = TablePolicy.fromJson(policy);
        tp.checkWriteAccess(who);
        checkInsert(preset(policy), who);
    }

    /** 修改 / 删除：返回附加的 where 条件（支持 own / own_admin_read 下的 ownerField 或 owner-or-assignee） */
    static String writeFilter(Preset p, Who who) {
        return writeFilter(p, who, "created_by");
    }

    static String writeFilter(JsonNode policy, Who who) {
        TablePolicy tp = TablePolicy.fromJson(policy);
        tp.checkWriteAccess(who);
        if (who != null && (who.consoleAdmin() || who.function())) return null;
        Preset p = preset(policy);
        return switch (p.write()) {
            case "all" -> null;
            case "insert_all" -> { requireLogin(who); if (!who.admin()) throw denied("提交后只有管理员能修改"); yield null; }
            case "admin" -> { requireLogin(who); if (!who.admin()) throw denied("只有管理员能修改"); yield null; }
            case "own", "own_admin" -> { requireLogin(who); yield who.admin() ? null : rowScopeExpr(tp, who); }
            case "function" -> throw denied("只能由云函数修改或删除，请通过应用内操作");
            default -> throw denied("没有修改权限");
        };
    }

    static List<Object> writeFilterParams(JsonNode policy, Who who) {
        if (who == null || who.anonymous() || who.consoleAdmin() || who.function() || who.admin()) return List.of();
        TablePolicy tp = TablePolicy.fromJson(policy);
        String w = preset(policy).write();
        if (!"own".equals(w) && !"own_admin".equals(w)) return List.of();
        return rowScopeParams(tp, who);
    }

    private static String writeFilter(Preset p, Who who, String ownerCol) {
        if (who != null && (who.consoleAdmin() || who.function())) return null;
        String colExpr = ownerFilterExpr(ownerCol);
        return switch (p.write()) {
            case "all" -> null;
            case "insert_all" -> { requireLogin(who); if (!who.admin()) throw denied("提交后只有管理员能修改"); yield null; }
            case "admin" -> { requireLogin(who); if (!who.admin()) throw denied("只有管理员能修改"); yield null; }
            case "own", "own_admin" -> { requireLogin(who); yield who.admin() ? null : colExpr; }
            case "function" -> throw denied("只能由云函数修改或删除，请通过应用内操作");
            default -> throw denied("没有修改权限");
        };
    }

    private static boolean includeAssignee(TablePolicy tp, Who who) {
        return tp.hasAssigneeField()
                && ("own".equals(tp.preset()) || "own_admin_read".equals(tp.preset()))
                && who != null && !who.anonymous()
                && who.loginName() != null && !who.loginName().isBlank();
    }

    private static String rowScopeExpr(TablePolicy tp, Who who) {
        String ownerExpr = ownerFilterExpr(tp.effectiveOwnerColumn());
        if (!includeAssignee(tp, who)) return ownerExpr;
        return "(" + ownerExpr + " or lower(\"" + tp.assigneeField() + "\"::text) = lower(?))";
    }

    private static List<Object> rowScopeParams(TablePolicy tp, Who who) {
        List<Object> params = new ArrayList<>(2);
        params.add(ownerValue(tp, who));
        if (includeAssignee(tp, who)) {
            params.add(who.loginName());
        }
        return params;
    }

    private static String ownerFilterExpr(String ownerCol) {
        if (ownerCol == null || ownerCol.isBlank() || "created_by".equals(ownerCol)) return "created_by = ?";
        return "lower(\"" + ownerCol + "\"::text) = lower(?)";
    }

    static String ownerValue(JsonNode policy, Who who) {
        if (who == null) return null;
        return ownerValue(TablePolicy.fromJson(policy), who);
    }

    private static String ownerValue(TablePolicy tp, Who who) {
        if (who == null) return null;
        return tp.hasCustomOwnerField() ? who.loginName() : who.userId();
    }

    static boolean isRowOwner(JsonNode policy, Map<String, Object> row, Who who) {
        if (who == null || who.anonymous() || row == null) return false;
        TablePolicy tp = TablePolicy.fromJson(policy);
        String col = tp.effectiveOwnerColumn();
        Object val = row.get(col);
        if (!tp.hasCustomOwnerField()) {
            return Objects.equals(val, who.userId());
        }
        return val != null && who.loginName() != null && String.valueOf(val).equalsIgnoreCase(who.loginName());
    }

    static boolean isRowAssignee(JsonNode policy, Map<String, Object> row, Who who) {
        if (who == null || who.anonymous() || row == null || who.loginName() == null || who.loginName().isBlank()) return false;
        TablePolicy tp = TablePolicy.fromJson(policy);
        if (!tp.hasAssigneeField()) return false;
        if (!"own".equals(tp.preset()) && !"own_admin_read".equals(tp.preset())) return false;
        Object val = row.get(tp.assigneeField());
        return val != null && String.valueOf(val).equalsIgnoreCase(who.loginName());
    }

    static boolean isRowReadable(JsonNode policy, Map<String, Object> row, Who who) {
        if (who != null && (who.consoleAdmin() || who.function() || who.admin())) return true;
        TablePolicy tp = TablePolicy.fromJson(policy);
        if (tp.hasReadAllGrant(who)) return true;
        return isRowOwner(policy, row, who) || isRowAssignee(policy, row, who);
    }

    static boolean isRowUpdatable(JsonNode policy, Map<String, Object> row, Who who) {
        if (who != null && (who.consoleAdmin() || who.function() || who.admin())) return true;
        return isRowOwner(policy, row, who) || isRowAssignee(policy, row, who);
    }

    private static void requireLogin(Who who) {
        if (who == null || who.anonymous()) throw loginRequired();
    }

    // ---------- policies.json ----------

    static final Set<String> FIELD_RULES = Set.of("required", "unique", "min", "max", "enum", "maxLength");

    /** 解析并校验；返回 表名 → 规则（preset 缺省为 shared）。tables 是 schema.sql 里声明的表 */
    static Map<String, ObjectNode> parse(String json, Map<String, ? extends Map<String, String>> tables) {
        return parseFull(json, tables).tables();
    }

    /** 完整解析 cloud/policies.json（含 menus / roles / functions / tables），并按 schema.sql 校验表与列 */
    public static ParsedPolicies parseFull(String json, Map<String, ? extends Map<String, String>> tables) {
        if (json == null || json.isBlank()) return ParsedPolicies.EMPTY;
        JsonNode root;
        try { root = Json.M.readTree(json); } catch (Exception e) { throw ApiException.validation("cloud/policies.json 不是合法的 JSON：" + e.getMessage()); }
        if (root == null || !root.isObject()) throw ApiException.validation("cloud/policies.json 顶层需要是一个 JSON 对象");

        List<MenuDef> menus = parseMenus(root.get("menus"), true);
        List<RoleDef> roles = parseRoles(root.get("roles"), true);
        Map<String, FunctionPolicy> functions = parseFunctions(root.get("functions"), true);

        JsonNode ts = root.get("tables");
        if (ts == null) {
            if (menus.isEmpty() && roles.isEmpty() && functions.isEmpty()) {
                throw ApiException.validation("cloud/policies.json 需要一个 tables 对象");
            }
            return new ParsedPolicies(Map.of(), menus, roles, functions);
        }
        if (!ts.isObject()) throw ApiException.validation("cloud/policies.json 需要一个 tables 对象");

        Map<String, ObjectNode> out = new LinkedHashMap<>();
        var it = ts.fields();
        while (it.hasNext()) {
            var e = it.next();
            String table = e.getKey();
            if (!tables.containsKey(table)) throw ApiException.validation("cloud/policies.json 里的表 " + table + " 没有在 cloud/schema.sql 里声明");
            Map<String, String> cols = tables.get(table);
            JsonNode t = e.getValue();
            if (!t.isObject()) throw ApiException.validation("表 " + table + " 的规则要是一个对象");
            ObjectNode clean = Json.obj();
            String preset = t.path("preset").asText(DEFAULT_PRESET);
            if (!PRESETS.containsKey(preset)) throw ApiException.validation("表 " + table + " 的 preset「" + preset + "」不存在，可选：" + String.join(" / ", PRESETS.keySet()));
            clean.put("preset", preset);

            copyValidatedKeyList(t, clean, "allowMenus", "表 " + table + " 的 allowMenus");
            copyValidatedKeyList(t, clean, "allowRoles", "表 " + table + " 的 allowRoles");
            copyValidatedKeyList(t, clean, "readMenus", "表 " + table + " 的 readMenus");
            copyValidatedKeyList(t, clean, "writeMenus", "表 " + table + " 的 writeMenus");
            copyValidatedKeyList(t, clean, "readRoles", "表 " + table + " 的 readRoles");
            copyValidatedKeyList(t, clean, "writeRoles", "表 " + table + " 的 writeRoles");
            copyValidatedKeyList(t, clean, "readAllRoles", "表 " + table + " 的 readAllRoles");
            copyValidatedKeyList(t, clean, "readAllMenus", "表 " + table + " 的 readAllMenus");

            if (t.has("ownerField") && !t.get("ownerField").isNull()) {
                if (!t.get("ownerField").isTextual()) throw ApiException.validation("表 " + table + " 的 ownerField 要是列名字符串");
                String of = t.get("ownerField").asText().trim();
                if (!of.isEmpty()) {
                    if (!"created_by".equals(of) && !cols.containsKey(of)) {
                        throw ApiException.validation("表 " + table + " 的 ownerField「" + of + "」没有在 cloud/schema.sql 里声明");
                    }
                    clean.put("ownerField", of);
                }
            }
            if (t.has("assigneeField") && !t.get("assigneeField").isNull()) {
                if (!t.get("assigneeField").isTextual()) throw ApiException.validation("表 " + table + " 的 assigneeField 要是列名字符串");
                String af = t.get("assigneeField").asText().trim();
                if (!af.isEmpty()) {
                    if (!cols.containsKey(af)) {
                        throw ApiException.validation("表 " + table + " 的 assigneeField「" + af + "」没有在 cloud/schema.sql 里声明");
                    }
                    clean.put("assigneeField", af);
                }
            }

            JsonNode fields = t.get("fields");
            if (fields != null) {
                if (!fields.isObject()) throw ApiException.validation("表 " + table + " 的 fields 要是一个对象");
                ObjectNode f = clean.putObject("fields");
                var fi = fields.fields();
                while (fi.hasNext()) {
                    var fe = fi.next();
                    if (!cols.containsKey(fe.getKey())) throw ApiException.validation("表 " + table + " 没有字段 " + fe.getKey());
                    if (!fe.getValue().isObject()) throw ApiException.validation("字段 " + fe.getKey() + " 的规则要是一个对象");
                    var ri = fe.getValue().fieldNames();
                    while (ri.hasNext()) {
                        String r = ri.next();
                        if (!FIELD_RULES.contains(r)) throw ApiException.validation("字段 " + fe.getKey() + " 的规则 " + r + " 不支持，可用：required / unique / min / max / enum / maxLength");
                    }
                    JsonNode en = fe.getValue().get("enum");
                    if (en != null && (!en.isArray() || en.isEmpty())) throw ApiException.validation("字段 " + fe.getKey() + " 的 enum 要是非空数组");
                    for (String num : List.of("min", "max", "maxLength"))
                        if (fe.getValue().has(num) && !fe.getValue().get(num).isNumber()) throw ApiException.validation("字段 " + fe.getKey() + " 的 " + num + " 要是数字");
                    f.set(fe.getKey(), fe.getValue());
                }
            }
            JsonNode tr = t.get("transitions");
            if (tr != null) {
                if (!tr.isObject()) throw ApiException.validation("表 " + table + " 的 transitions 要是一个对象");
                ObjectNode o = clean.putObject("transitions");
                var ti = tr.fields();
                while (ti.hasNext()) {
                    var te = ti.next();
                    if (!cols.containsKey(te.getKey())) throw ApiException.validation("表 " + table + " 没有字段 " + te.getKey());
                    if (!te.getValue().isArray() || te.getValue().isEmpty()) throw ApiException.validation("字段 " + te.getKey() + " 的状态流转要是非空数组");
                    for (JsonNode step : te.getValue()) {
                        if (!step.hasNonNull("from") || !step.path("to").isArray() || step.path("to").isEmpty())
                            throw ApiException.validation("状态流转每一项要有 from 和 to（数组）");
                        String by = step.path("by").asText("anyone");
                        if (!isValidTransitionBy(by)) {
                            throw ApiException.validation("状态流转的 by 只能是 anyone / admin / owner / function / menu:<key> / role:<key>");
                        }
                    }
                    o.set(te.getKey(), te.getValue());
                }
            }
            out.put(table, clean);
        }
        return new ParsedPolicies(out, menus, roles, functions);
    }

    /** 仅解析 cloud/policies.json 里的 menus / roles / functions 元信息（不校验 tables，文件缺失或损坏时安全回退为空） */
    public static ParsedPolicies parseMetadata(String json) {
        if (json == null || json.isBlank()) return ParsedPolicies.EMPTY;
        try {
            JsonNode root = Json.M.readTree(json);
            if (root == null || !root.isObject()) return ParsedPolicies.EMPTY;
            return new ParsedPolicies(
                    Map.of(),
                    parseMenus(root.get("menus"), false),
                    parseRoles(root.get("roles"), false),
                    parseFunctions(root.get("functions"), false)
            );
        } catch (Exception ignored) {
            return ParsedPolicies.EMPTY;
        }
    }

    private static boolean isValidTransitionBy(String by) {
        if (Set.of("anyone", "admin", "owner", "function").contains(by)) return true;
        if (by.startsWith("menu:")) return KEY_PATTERN.matcher(by.substring(5)).matches();
        if (by.startsWith("role:")) return KEY_PATTERN.matcher(by.substring(5)).matches();
        return false;
    }

    private static List<MenuDef> parseMenus(JsonNode node, boolean strict) {
        if (node == null || node.isNull()) return List.of();
        if (!node.isArray()) {
            if (strict) throw ApiException.validation("cloud/policies.json 的 menus 要是一个数组");
            return List.of();
        }
        LinkedHashMap<String, MenuDef> out = new LinkedHashMap<>();
        for (JsonNode item : node) {
            if (!item.isObject()) {
                if (strict) throw ApiException.validation("menus 每一项要是一个对象");
                continue;
            }
            String key = item.path("key").asText("").trim();
            if (!KEY_PATTERN.matcher(key).matches()) {
                if (strict) throw ApiException.validation("菜单 key「" + key + "」不合法（需小写字母开头，仅含小写字母/数字/_/-，最多 48 位）");
                continue;
            }
            if (strict && out.containsKey(key)) throw ApiException.validation("菜单 key 重复：" + key);
            String label = item.path("label").asText("").trim();
            if (label.isEmpty()) {
                if (strict) throw ApiException.validation("菜单「" + key + "」缺少 label 名称");
                label = key;
            }
            if (label.length() > 60) label = label.substring(0, 60);
            String path = item.hasNonNull("path") ? item.get("path").asText("").trim() : null;
            if (path != null && path.isEmpty()) path = null;
            if (path != null && path.length() > 120) path = path.substring(0, 120);
            String desc = item.hasNonNull("description") ? item.get("description").asText("").trim() : null;
            if (desc != null && desc.isEmpty()) desc = null;
            if (desc != null && desc.length() > 160) desc = desc.substring(0, 160);
            out.put(key, new MenuDef(key, label, path, desc));
            if (out.size() > MAX_MENUS) {
                if (strict) throw ApiException.validation("最多声明 " + MAX_MENUS + " 个菜单");
                break;
            }
        }
        return new ArrayList<>(out.values());
    }

    private static List<RoleDef> parseRoles(JsonNode node, boolean strict) {
        if (node == null || node.isNull()) return List.of();
        if (!node.isArray()) {
            if (strict) throw ApiException.validation("cloud/policies.json 的 roles 要是一个数组");
            return List.of();
        }
        LinkedHashMap<String, RoleDef> out = new LinkedHashMap<>();
        for (JsonNode item : node) {
            if (!item.isObject()) {
                if (strict) throw ApiException.validation("roles 每一项要是一个对象");
                continue;
            }
            String key = item.path("key").asText("").trim();
            if (!KEY_PATTERN.matcher(key).matches()) {
                if (strict) throw ApiException.validation("角色 key「" + key + "」不合法（需小写字母开头，仅含小写字母/数字/_/-，最多 48 位）");
                continue;
            }
            if (strict && out.containsKey(key)) throw ApiException.validation("角色 key 重复：" + key);
            String label = item.path("label").asText("").trim();
            if (label.isEmpty()) {
                if (strict) throw ApiException.validation("角色「" + key + "」缺少 label 名称");
                label = key;
            }
            if (label.length() > 60) label = label.substring(0, 60);
            List<String> menus = parseKeyArray(item.get("menus"), "角色 " + key + " 的 menus", strict);
            out.put(key, new RoleDef(key, label, menus));
            if (out.size() > MAX_ROLES) {
                if (strict) throw ApiException.validation("最多声明 " + MAX_ROLES + " 个角色");
                break;
            }
        }
        return new ArrayList<>(out.values());
    }

    private static Map<String, FunctionPolicy> parseFunctions(JsonNode node, boolean strict) {
        if (node == null || node.isNull()) return Map.of();
        if (!node.isObject()) {
            if (strict) throw ApiException.validation("cloud/policies.json 的 functions 要是一个对象");
            return Map.of();
        }
        Map<String, FunctionPolicy> out = new LinkedHashMap<>();
        var it = node.fields();
        while (it.hasNext()) {
            var e = it.next();
            String fn = e.getKey().trim();
            if (!KEY_PATTERN.matcher(fn).matches()) {
                if (strict) throw ApiException.validation("functions 中的函数名「" + fn + "」不合法");
                continue;
            }
            JsonNode val = e.getValue();
            if (!val.isObject()) {
                if (strict) throw ApiException.validation("云函数 " + fn + " 的权限配置要是一个对象");
                continue;
            }
            List<String> allowMenus = parseKeyArray(val.get("allowMenus"), "云函数 " + fn + " 的 allowMenus", strict);
            List<String> allowRoles = parseKeyArray(val.get("allowRoles"), "云函数 " + fn + " 的 allowRoles", strict);
            out.put(fn, new FunctionPolicy(allowMenus, allowRoles));
        }
        return out;
    }

    private static void copyValidatedKeyList(JsonNode src, ObjectNode target, String field, String label) {
        JsonNode node = src.get(field);
        if (node == null || node.isNull()) return;
        List<String> keys = parseKeyArray(node, label, true);
        if (!keys.isEmpty()) {
            ArrayNode arr = target.putArray(field);
            for (String k : keys) arr.add(k);
        }
    }

    private static List<String> parseKeyArray(JsonNode node, String label, boolean strict) {
        if (node == null || node.isNull()) return List.of();
        if (!node.isArray()) {
            if (strict) throw ApiException.validation(label + " 要是一个字符串数组");
            return List.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (JsonNode x : node) {
            if (!x.isTextual()) {
                if (strict) throw ApiException.validation(label + " 的每一项要是字符串");
                continue;
            }
            String k = x.asText().trim();
            if (!KEY_PATTERN.matcher(k).matches()) {
                if (strict) throw ApiException.validation(label + " 包含非法标识「" + k + "」（需小写字母开头，仅含小写字母/数字/_/-）");
                continue;
            }
            out.add(k);
        }
        return new ArrayList<>(out);
    }

    private static List<String> readStringList(JsonNode node) {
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

    /** 字段规则：新增时检查必填；新增和修改都检查范围、枚举、长度（唯一性由 CloudService 查库） */
    static void checkFields(JsonNode policy, Map<String, Object> data, boolean insert) {
        JsonNode fields = policy == null ? null : policy.get("fields");
        if (fields == null || !fields.isObject()) return;
        var it = fields.fields();
        while (it.hasNext()) {
            var e = it.next();
            String col = e.getKey();
            JsonNode r = e.getValue();
            boolean present = data.containsKey(col);
            Object v = data.get(col);
            boolean blank = v == null || String.valueOf(v).isBlank();
            if (r.path("required").asBoolean(false) && (insert ? blank : present && blank))
                throw ApiException.validation("「" + col + "」必填");
            if (!present || blank) continue;
            String s = String.valueOf(v);
            if (r.has("enum")) {
                boolean ok = false;
                for (JsonNode x : r.get("enum")) if (x.asText().equals(s)) { ok = true; break; }
                if (!ok) throw ApiException.validation("「" + col + "」只能是：" + join(r.get("enum")));
            }
            if (r.has("maxLength") && s.length() > r.get("maxLength").asInt()) throw ApiException.validation("「" + col + "」最多 " + r.get("maxLength").asInt() + " 个字");
            if (r.has("min") || r.has("max")) {
                double d;
                try { d = Double.parseDouble(s); } catch (NumberFormatException ex) { throw ApiException.validation("「" + col + "」要是数字"); }
                if (r.has("min") && d < r.get("min").asDouble()) throw ApiException.validation("「" + col + "」不能小于 " + r.get("min").asText());
                if (r.has("max") && d > r.get("max").asDouble()) throw ApiException.validation("「" + col + "」不能大于 " + r.get("max").asText());
            }
        }
    }

    static List<String> uniqueFields(JsonNode policy) {
        List<String> out = new ArrayList<>();
        JsonNode fields = policy == null ? null : policy.get("fields");
        if (fields == null) return out;
        fields.fields().forEachRemaining(e -> { if (e.getValue().path("unique").asBoolean(false)) out.add(e.getKey()); });
        return out;
    }

    /** 状态流转：新值和旧值不同时，必须有一条 from=旧值、to 包含新值、by 满足的规则 */
    static void checkTransitions(JsonNode policy, Map<String, Object> before, Map<String, Object> data, Who who) {
        JsonNode tr = policy == null ? null : policy.get("transitions");
        if (tr == null || !tr.isObject()) return;
        var it = tr.fields();
        while (it.hasNext()) {
            var e = it.next();
            String col = e.getKey();
            if (!data.containsKey(col)) continue;
            String from = before.get(col) == null ? null : String.valueOf(before.get(col));
            String to = data.get(col) == null ? null : String.valueOf(data.get(col));
            if (Objects.equals(from, to)) continue;
            boolean allowedTarget = false, allowed = false;
            for (JsonNode step : e.getValue()) {
                if (!step.path("from").asText().equals(from)) continue;
                boolean hit = false;
                for (JsonNode x : step.get("to")) if (x.asText().equals(to)) hit = true;
                if (!hit) continue;
                allowedTarget = true;
                String by = step.path("by").asText("anyone");
                boolean owner = isRowOwner(policy, before, who);
                boolean viaFn = who != null && who.function();
                if (by.equals("anyone")
                        || (by.equals("admin") && who != null && (who.admin() || who.consoleAdmin()))
                        || (by.equals("owner") && owner)
                        || (by.equals("function") && viaFn)
                        || (by.startsWith("menu:") && who != null && who.hasMenu(by.substring(5)))
                        || (by.startsWith("role:") && who != null && who.hasRole(by.substring(5)))) {
                    allowed = true;
                }
            }
            if (!allowedTarget) throw ApiException.validation("「" + col + "」不能从「" + from + "」改成「" + to + "」");
            if (!allowed) throw denied("你没有权限把「" + col + "」从「" + from + "」改成「" + to + "」" + (e.getValue().toString().contains("\"function\"") ? "（要通过应用里的操作按钮完成）" : ""));
        }
    }

    /** 状态流转规则下，新增时状态只能是某条规则的起点 */
    static void checkInitialState(JsonNode policy, Map<String, Object> data) {
        JsonNode tr = policy == null ? null : policy.get("transitions");
        if (tr == null || !tr.isObject()) return;
        var it = tr.fields();
        while (it.hasNext()) {
            var e = it.next();
            if (!data.containsKey(e.getKey()) || data.get(e.getKey()) == null) continue;
            String v = String.valueOf(data.get(e.getKey()));
            Set<String> starts = new LinkedHashSet<>(), targets = new HashSet<>();
            for (JsonNode step : e.getValue()) {
                starts.add(step.path("from").asText());
                for (JsonNode x : step.get("to")) targets.add(x.asText());
            }
            Set<String> initial = new LinkedHashSet<>(starts);
            initial.removeAll(targets);
            if (initial.isEmpty()) initial = starts;
            if (!initial.contains(v)) throw ApiException.validation("新记录的「" + e.getKey() + "」只能是：" + String.join("、", initial));
        }
    }

    private static String join(JsonNode arr) {
        List<String> l = new ArrayList<>();
        for (JsonNode x : arr) l.add(x.asText());
        return String.join("、", l);
    }

    /** 中文说明（控制台、发布面板用） */
    public static List<Map<String, Object>> presetViews() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Preset p : PRESETS.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.id());
            m.put("label", p.label());
            m.put("needsLogin", p.needsLogin());
            out.add(m);
        }
        return out;
    }
}
