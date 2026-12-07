package com.tcl.csot.zhiye.service.admin;

import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.service.site.PageViewRecorder;
import com.tcl.csot.zhiye.util.Db;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * 平台管理侧「单应用全生命周期 Token 消耗统计」服务：
 * 聚合每个应用从头到尾（建前澄清 → 创造计划 → 代码生成/修改 → 工作台问答 → 运行期 AI 与应用助手）的全部 model_usage 消耗。
 */
@Service
public class AdminTokenUsageService {
    private static final ZoneId ZONE = PageViewRecorder.ZONE;
    private static final int MAX_CUSTOM_DAYS = 730;
    private static final int MAX_DAILY_POINTS = 180;

    private static final String EFF_STAGE_SQL =
            "coalesce(nullif(nullif(mu.stage, ''), 'unknown'), nullif(t.type, ''), 'unknown')";

    private static final Map<String, String> STAGE_LABELS = Map.ofEntries(
            Map.entry("pre_chat", "建前澄清对话"),
            Map.entry("plan", "初始计划生成"),
            Map.entry("plan_chat", "计划交互打磨"),
            Map.entry("generate", "首次生成代码"),
            Map.entry("modify", "对话修改代码"),
            Map.entry("import", "代码导入部署"),
            Map.entry("clone", "模板复刻"),
            Map.entry("visual_critique", "视觉质检评审"),
            Map.entry("workbench_ask", "工作台问答"),
            Map.entry("workbench_intent", "工作台意图路由"),
            Map.entry("app_ai", "应用内 AI 调用"),
            Map.entry("fn_ai", "云函数 AI 调用"),
            Map.entry("app_assistant", "应用内悬浮助手"),
            Map.entry("help", "Pallas 帮助助手"),
            Map.entry("polish", "需求润色"),
            Map.entry("chat", "未转应用对话"),
            Map.entry("workspace_memory", "工作空间记忆提炼"),
            Map.entry("unknown", "其他 / 历史记录")
    );

    private static final Set<String> PLANNING_STAGES = Set.of("pre_chat", "plan", "plan_chat");
    private static final Set<String> RUNTIME_STAGES = Set.of("app_ai", "fn_ai", "app_assistant");

    private final JdbcClient jdbc;

    public AdminTokenUsageService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private record Window(String range, LocalDate startDate, LocalDate endDate, OffsetDateTime startTs, OffsetDateTime endTs) {}

    public Map<String, Object> listAppTokenUsage(String rangeParam, String startDateParam, String endDateParam,
                                                 String qParam, String workspaceIdParam, String statusParam,
                                                 String stageParam, String sortByParam, String sortDirParam,
                                                 int pageParam, int pageSizeParam) {
        Window win = resolveWindow(rangeParam, startDateParam, endDateParam);
        String status = normalizeStatus(statusParam);
        String stage = clean(stageParam);
        if (stage == null) stage = "all";
        String wsFilter = clean(workspaceIdParam);
        String q = clean(qParam);
        String sortBy = normalizeSortBy(sortByParam);
        String sortDir = "asc".equalsIgnoreCase(clean(sortDirParam)) ? "asc" : "desc";
        int page = Math.max(1, pageParam);
        int pageSize = Math.max(1, Math.min(200, pageSizeParam));

        StringBuilder cteWhere = new StringBuilder("coalesce(mu.app_id, t.app_id) is not null");
        List<Object> params = new ArrayList<>();
        if (win.startTs() != null && win.endTs() != null) {
            cteWhere.append(" and mu.created_at >= ? and mu.created_at < ?");
            params.add(win.startTs());
            params.add(win.endTs());
        }
        appendStageFilter(cteWhere, params, stage);

        StringBuilder outerWhere = new StringBuilder("1 = 1");
        if ("active".equals(status)) {
            outerWhere.append(" and a.id is not null and a.deleted_at is null");
        } else if ("deleted".equals(status)) {
            outerWhere.append(" and (a.id is null or a.deleted_at is not null)");
        }
        if (wsFilter != null) {
            outerWhere.append(" and coalesce(a.workspace_id, u.workspace_id) = ?");
            params.add(wsFilter);
        }
        if (q != null) {
            String like = "%" + q.toLowerCase(Locale.ROOT) + "%";
            outerWhere.append(" and (")
                    .append(" lower(coalesce(a.name, '')) like ?")
                    .append(" or lower(coalesce(a.slug, '')) like ?")
                    .append(" or lower(u.app_id) like ?")
                    .append(" or lower(coalesce(a.workspace_id, u.workspace_id, '')) like ?")
                    .append(" or lower(coalesce(usr.login_name, '')) like ?")
                    .append(" or lower(coalesce(usr.real_name, '')) like ?")
                    .append(")");
            for (int k = 0; k < 6; k++) params.add(like);
        }

        String orderClause = buildOrderClause(sortBy, sortDir);

        String sql = """
                with base as (
                  select
                    coalesce(mu.app_id, t.app_id) as app_id,
                    coalesce(mu.workspace_id, t.workspace_id) as workspace_id,
                    mu.task_id,
                    %s as eff_stage,
                    mu.input_tokens::bigint as in_tok,
                    mu.output_tokens::bigint as out_tok,
                    mu.cached_tokens::bigint as cached_tok,
                    mu.reasoning_tokens::bigint as reasoning_tok,
                    mu.cost,
                    mu.created_at
                  from model_usage mu
                  left join task t on t.id = mu.task_id
                  where %s
                ),
                agg as (
                  select
                    app_id,
                    max(workspace_id) as workspace_id,
                    coalesce(sum(in_tok + out_tok), 0) as total_tokens,
                    coalesce(sum(in_tok), 0) as input_tokens,
                    coalesce(sum(out_tok), 0) as output_tokens,
                    coalesce(sum(cached_tok), 0) as cached_tokens,
                    coalesce(sum(reasoning_tok), 0) as reasoning_tokens,
                    count(*) as calls,
                    coalesce(sum(cost), 0) as cost,
                    count(distinct task_id) filter (where task_id is not null) as task_count,
                    min(created_at) as first_used_at,
                    max(created_at) as last_used_at,
                    coalesce(sum(in_tok + out_tok) filter (where eff_stage = 'pre_chat'), 0) as st_pre_chat,
                    coalesce(sum(in_tok + out_tok) filter (where eff_stage in ('plan', 'plan_chat')), 0) as st_plan,
                    coalesce(sum(in_tok + out_tok) filter (where eff_stage = 'plan'), 0) as st_plan_gen,
                    coalesce(sum(in_tok + out_tok) filter (where eff_stage = 'plan_chat'), 0) as st_plan_chat,
                    coalesce(sum(in_tok + out_tok) filter (where eff_stage = 'generate'), 0) as st_generate,
                    coalesce(sum(in_tok + out_tok) filter (where eff_stage = 'modify'), 0) as st_modify,
                    coalesce(sum(in_tok + out_tok) filter (where eff_stage = 'workbench_ask'), 0) as st_workbench_ask,
                    coalesce(sum(in_tok + out_tok) filter (where eff_stage in ('app_ai', 'fn_ai')), 0) as st_app_ai,
                    coalesce(sum(in_tok + out_tok) filter (where eff_stage = 'app_assistant'), 0) as st_app_assistant,
                    coalesce(sum(in_tok + out_tok) filter (where eff_stage not in ('pre_chat','plan','plan_chat','generate','modify','workbench_ask','app_ai','fn_ai','app_assistant')), 0) as st_other_build
                  from base
                  group by app_id
                )
                select
                  u.app_id,
                  coalesce(a.workspace_id, u.workspace_id) as workspace_id,
                  a.name as app_name,
                  a.slug as app_slug,
                  a.type as app_type,
                  a.project_kind,
                  a.phase,
                  (a.published_version_id is not null) as published,
                  (a.id is null) as purged,
                  (a.id is null or a.deleted_at is not null) as deleted,
                  a.deleted_at,
                  a.created_at as app_created_at,
                  usr.login_name,
                  usr.real_name,
                  u.total_tokens,
                  u.input_tokens,
                  u.output_tokens,
                  u.cached_tokens,
                  u.reasoning_tokens,
                  u.calls,
                  u.cost,
                  u.task_count,
                  u.first_used_at,
                  u.last_used_at,
                  u.st_pre_chat,
                  u.st_plan,
                  u.st_plan_gen,
                  u.st_plan_chat,
                  u.st_generate,
                  u.st_modify,
                  u.st_workbench_ask,
                  u.st_app_ai,
                  u.st_app_assistant,
                  u.st_other_build,
                  (u.st_pre_chat + u.st_plan) as planning_total,
                  (u.st_generate + u.st_modify + u.st_workbench_ask + u.st_other_build) as building_total,
                  (u.st_app_ai + u.st_app_assistant) as runtime_total
                from agg u
                left join app a on a.id = u.app_id
                left join workspace w on w.id = coalesce(a.workspace_id, u.workspace_id)
                left join app_user usr on usr.id = w.owner_user_id
                where %s
                order by %s
                """.formatted(EFF_STAGE_SQL, cteWhere, outerWhere, orderClause);

        List<Map<String, Object>> allRows = jdbc.sql(sql).params(params.toArray()).query((rs, i) -> {
            String appId = rs.getString("app_id");
            String wsId = rs.getString("workspace_id");
            String appName = rs.getString("app_name");
            boolean purged = rs.getBoolean("purged");
            boolean deleted = rs.getBoolean("deleted");
            String login = rs.getString("login_name");
            String real = rs.getString("real_name");

            long totalTok = rs.getLong("total_tokens");
            long inTok = rs.getLong("input_tokens");
            long outTok = rs.getLong("output_tokens");
            long cachedTok = rs.getLong("cached_tokens");
            long reasoningTok = rs.getLong("reasoning_tokens");
            long calls = rs.getLong("calls");
            BigDecimal cost = rs.getBigDecimal("cost");
            long taskCount = rs.getLong("task_count");

            long preChat = rs.getLong("st_pre_chat");
            long plan = rs.getLong("st_plan");
            long planGen = rs.getLong("st_plan_gen");
            long planChat = rs.getLong("st_plan_chat");
            long generate = rs.getLong("st_generate");
            long modify = rs.getLong("st_modify");
            long workbenchAsk = rs.getLong("st_workbench_ask");
            long otherBuild = rs.getLong("st_other_build");
            long appAi = rs.getLong("st_app_ai");
            long appAssistant = rs.getLong("st_app_assistant");

            long planningTotal = rs.getLong("planning_total");
            long buildingTotal = rs.getLong("building_total");
            long runtimeTotal = rs.getLong("runtime_total");

            Map<String, Object> stages = new LinkedHashMap<>();
            stages.put("preChat", preChat);
            stages.put("plan", plan);
            stages.put("planGen", planGen);
            stages.put("planChat", planChat);
            stages.put("generate", generate);
            stages.put("modify", modify);
            stages.put("workbenchAsk", workbenchAsk);
            stages.put("otherBuild", otherBuild);
            stages.put("appAi", appAi);
            stages.put("appAssistant", appAssistant);

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("appId", appId);
            m.put("appName", appName != null && !appName.isBlank() ? appName : ("已彻底清除应用 (" + appId + ")"));
            m.put("slug", rs.getString("app_slug"));
            m.put("type", rs.getString("app_type"));
            m.put("projectKind", rs.getString("project_kind"));
            m.put("phase", rs.getString("phase"));
            m.put("published", rs.getBoolean("published"));
            m.put("deleted", deleted);
            m.put("purged", purged);
            m.put("deletedAt", Db.iso(Db.ts(rs, "deleted_at")));
            m.put("workspaceId", wsId);
            m.put("ownerLogin", login);
            m.put("ownerRealName", real);
            m.put("ownerName", displayName(real, login, wsId));
            m.put("totalTokens", totalTok);
            m.put("inputTokens", inTok);
            m.put("outputTokens", outTok);
            m.put("cachedTokens", cachedTok);
            m.put("reasoningTokens", reasoningTok);
            m.put("calls", calls);
            m.put("cost", round4(cost));
            m.put("taskCount", taskCount);
            m.put("planningTotal", planningTotal);
            m.put("buildingTotal", buildingTotal);
            m.put("runtimeTotal", runtimeTotal);
            m.put("stages", stages);
            m.put("firstUsedAt", Db.iso(Db.ts(rs, "first_used_at")));
            m.put("lastUsedAt", Db.iso(Db.ts(rs, "last_used_at")));
            return m;
        }).list();

        // 计算全局摘要、占比与 Top 1 应用
        long sumTotal = 0L, sumIn = 0L, sumOut = 0L, sumCached = 0L, sumReasoning = 0L, sumCalls = 0L;
        long sumPlan = 0L, sumBuild = 0L, sumRuntime = 0L;
        long stPreChat = 0L, stPlan = 0L, stGenerate = 0L, stModify = 0L, stWbAsk = 0L, stOtherBuild = 0L, stAppAi = 0L, stAppAst = 0L;
        BigDecimal sumCost = BigDecimal.ZERO;
        String topAppId = null, topAppName = null;
        long topAppTokens = -1L;

        for (Map<String, Object> r : allRows) {
            long tt = (Long) r.get("totalTokens");
            sumTotal += tt;
            sumIn += (Long) r.get("inputTokens");
            sumOut += (Long) r.get("outputTokens");
            sumCached += (Long) r.get("cachedTokens");
            sumReasoning += (Long) r.get("reasoningTokens");
            sumCalls += (Long) r.get("calls");
            sumCost = sumCost.add(BigDecimal.valueOf((Double) r.get("cost")));
            sumPlan += (Long) r.get("planningTotal");
            sumBuild += (Long) r.get("buildingTotal");
            sumRuntime += (Long) r.get("runtimeTotal");
            @SuppressWarnings("unchecked")
            Map<String, Object> st = (Map<String, Object>) r.get("stages");
            stPreChat += (Long) st.get("preChat");
            stPlan += (Long) st.get("plan");
            stGenerate += (Long) st.get("generate");
            stModify += (Long) st.get("modify");
            stWbAsk += (Long) st.get("workbenchAsk");
            stOtherBuild += (Long) st.get("otherBuild");
            stAppAi += (Long) st.get("appAi");
            stAppAst += (Long) st.get("appAssistant");
            if (tt > topAppTokens) {
                topAppTokens = tt;
                topAppId = (String) r.get("appId");
                topAppName = (String) r.get("appName");
            }
        }

        // 查询非应用（平台公共：help / polish / 未转应用对话 / workspace_memory）Token 消耗
        StringBuilder nonAppWhere = new StringBuilder("coalesce(mu.app_id, t.app_id) is null");
        List<Object> nonAppParams = new ArrayList<>();
        if (win.startTs() != null && win.endTs() != null) {
            nonAppWhere.append(" and mu.created_at >= ? and mu.created_at < ?");
            nonAppParams.add(win.startTs());
            nonAppParams.add(win.endTs());
        }
        if (wsFilter != null) {
            nonAppWhere.append(" and coalesce(mu.workspace_id, t.workspace_id) = ?");
            nonAppParams.add(wsFilter);
        }
        var nonApp = jdbc.sql("""
                select coalesce(sum(mu.input_tokens::bigint + mu.output_tokens::bigint), 0) as tok,
                       count(*) as calls,
                       coalesce(sum(mu.cost), 0) as cost
                from model_usage mu
                left join task t on t.id = mu.task_id
                where %s
                """.formatted(nonAppWhere)).params(nonAppParams.toArray()).query((rs, i) -> Map.<String, Object>of(
                "tokens", rs.getLong("tok"),
                "calls", rs.getLong("calls"),
                "cost", round4(rs.getBigDecimal("cost"))
        )).single();

        int totalApps = allRows.size();
        int fromIdx = Math.min(totalApps, (page - 1) * pageSize);
        int toIdx = Math.min(totalApps, fromIdx + pageSize);
        List<Map<String, Object>> pageItems = new ArrayList<>(Math.max(0, toIdx - fromIdx));
        for (int idx = fromIdx; idx < toIdx; idx++) {
            Map<String, Object> row = allRows.get(idx);
            long tt = (Long) row.get("totalTokens");
            row.put("rank", idx + 1);
            row.put("sharePct", sumTotal <= 0 ? 0.0 : round1((double) tt * 100.0 / sumTotal));
            pageItems.add(row);
        }

        Map<String, Object> stageTotals = new LinkedHashMap<>();
        stageTotals.put("preChat", stPreChat);
        stageTotals.put("plan", stPlan);
        stageTotals.put("generate", stGenerate);
        stageTotals.put("modify", stModify);
        stageTotals.put("workbenchAsk", stWbAsk);
        stageTotals.put("otherBuild", stOtherBuild);
        stageTotals.put("appAi", stAppAi);
        stageTotals.put("appAssistant", stAppAst);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalTokens", sumTotal);
        summary.put("inputTokens", sumIn);
        summary.put("outputTokens", sumOut);
        summary.put("cachedTokens", sumCached);
        summary.put("reasoningTokens", sumReasoning);
        summary.put("cacheHitRate", sumIn <= 0 ? 0.0 : round1((double) sumCached * 100.0 / sumIn));
        summary.put("totalCalls", sumCalls);
        summary.put("totalCost", sumCost.setScale(4, RoundingMode.HALF_UP).doubleValue());
        summary.put("appCountWithUsage", totalApps);
        summary.put("topAppId", topAppId);
        summary.put("topAppName", topAppName);
        summary.put("topAppTokens", Math.max(0L, topAppTokens));
        summary.put("nonAppTokens", nonApp.get("tokens"));
        summary.put("nonAppCalls", nonApp.get("calls"));
        summary.put("nonAppCost", nonApp.get("cost"));
        summary.put("planningTotal", sumPlan);
        summary.put("buildingTotal", sumBuild);
        summary.put("runtimeTotal", sumRuntime);
        summary.put("stageTotals", stageTotals);

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("range", win.range());
        meta.put("startDate", win.startDate() == null ? null : win.startDate().toString());
        meta.put("endDate", win.endDate() == null ? null : win.endDate().toString());
        meta.put("status", status);
        meta.put("stage", stage);
        meta.put("sortBy", sortBy);
        meta.put("sortDir", sortDir);

        Map<String, Object> pagination = new LinkedHashMap<>();
        pagination.put("page", page);
        pagination.put("pageSize", pageSize);
        pagination.put("total", totalApps);
        pagination.put("totalPages", totalApps == 0 ? 0 : (int) Math.ceil((double) totalApps / pageSize));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("meta", meta);
        out.put("summary", summary);
        out.put("items", pageItems);
        out.put("pagination", pagination);
        return out;
    }

    public Map<String, Object> appTokenDetail(String appId, String rangeParam, String startDateParam, String endDateParam) {
        String aid = clean(appId);
        if (aid == null) throw ApiException.validation("缺少 appId");
        Window win = resolveWindow(rangeParam, startDateParam, endDateParam);

        Optional<Map<String, Object>> appOpt = jdbc.sql("""
                select a.id, a.name, a.slug, a.type, a.project_kind, a.phase, a.workspace_id,
                       (a.published_version_id is not null) as published,
                       a.deleted_at, a.created_at, a.updated_at,
                       usr.login_name, usr.real_name
                from app a
                left join workspace w on w.id = a.workspace_id
                left join app_user usr on usr.id = w.owner_user_id
                where a.id = ?
                """).param(aid).query((rs, i) -> {
            String wsId = rs.getString("workspace_id");
            String login = rs.getString("login_name");
            String real = rs.getString("real_name");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("name", rs.getString("name"));
            m.put("slug", rs.getString("slug"));
            m.put("type", rs.getString("type"));
            m.put("projectKind", rs.getString("project_kind"));
            m.put("phase", rs.getString("phase"));
            m.put("published", rs.getBoolean("published"));
            m.put("deleted", rs.getTimestamp("deleted_at") != null);
            m.put("purged", false);
            m.put("deletedAt", Db.iso(Db.ts(rs, "deleted_at")));
            m.put("workspaceId", wsId);
            m.put("ownerLogin", login);
            m.put("ownerRealName", real);
            m.put("ownerName", displayName(real, login, wsId));
            m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
            m.put("updatedAt", Db.iso(Db.ts(rs, "updated_at")));
            return m;
        }).optional();

        StringBuilder where = new StringBuilder("coalesce(mu.app_id, t.app_id) = ?");
        List<Object> baseParams = new ArrayList<>();
        baseParams.add(aid);
        if (win.startTs() != null && win.endTs() != null) {
            where.append(" and mu.created_at >= ? and mu.created_at < ?");
            baseParams.add(win.startTs());
            baseParams.add(win.endTs());
        }

        Map<String, Object> summary = jdbc.sql("""
                with base as (
                  select
                    %s as eff_stage,
                    mu.task_id,
                    mu.workspace_id,
                    mu.input_tokens::bigint as in_tok,
                    mu.output_tokens::bigint as out_tok,
                    mu.cached_tokens::bigint as cached_tok,
                    mu.reasoning_tokens::bigint as reasoning_tok,
                    mu.cost,
                    mu.created_at
                  from model_usage mu
                  left join task t on t.id = mu.task_id
                  where %s
                )
                select
                  count(*) as calls,
                  coalesce(sum(in_tok + out_tok), 0) as total_tokens,
                  coalesce(sum(in_tok), 0) as input_tokens,
                  coalesce(sum(out_tok), 0) as output_tokens,
                  coalesce(sum(cached_tok), 0) as cached_tokens,
                  coalesce(sum(reasoning_tok), 0) as reasoning_tokens,
                  coalesce(sum(cost), 0) as cost,
                  count(distinct task_id) filter (where task_id is not null) as task_count,
                  coalesce(sum(in_tok + out_tok) filter (where eff_stage in ('pre_chat', 'plan', 'plan_chat')), 0) as planning_total,
                  coalesce(sum(in_tok + out_tok) filter (where eff_stage in ('app_ai', 'fn_ai', 'app_assistant')), 0) as runtime_total,
                  coalesce(sum(in_tok + out_tok) filter (where eff_stage not in ('pre_chat', 'plan', 'plan_chat', 'app_ai', 'fn_ai', 'app_assistant')), 0) as building_total,
                  min(created_at) as first_used_at,
                  max(created_at) as last_used_at,
                  max(workspace_id) as fallback_ws
                from base
                """.formatted(EFF_STAGE_SQL, where)).params(baseParams.toArray()).query((rs, i) -> {
            long inTok = rs.getLong("input_tokens");
            long cachedTok = rs.getLong("cached_tokens");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("totalTokens", rs.getLong("total_tokens"));
            m.put("inputTokens", inTok);
            m.put("outputTokens", rs.getLong("output_tokens"));
            m.put("cachedTokens", cachedTok);
            m.put("reasoningTokens", rs.getLong("reasoning_tokens"));
            m.put("cacheHitRate", inTok <= 0 ? 0.0 : round1((double) cachedTok * 100.0 / inTok));
            m.put("calls", rs.getLong("calls"));
            m.put("cost", round4(rs.getBigDecimal("cost")));
            m.put("taskCount", rs.getLong("task_count"));
            m.put("planningTotal", rs.getLong("planning_total"));
            m.put("buildingTotal", rs.getLong("building_total"));
            m.put("runtimeTotal", rs.getLong("runtime_total"));
            m.put("firstUsedAt", Db.iso(Db.ts(rs, "first_used_at")));
            m.put("lastUsedAt", Db.iso(Db.ts(rs, "last_used_at")));
            m.put("_fallbackWs", rs.getString("fallback_ws"));
            return m;
        }).single();

        String fallbackWs = (String) summary.remove("_fallbackWs");
        long totalTokens = (Long) summary.get("totalTokens");
        long totalCalls = (Long) summary.get("calls");
        Map<String, Object> appMeta;
        if (appOpt.isPresent()) {
            appMeta = appOpt.get();
        } else if (totalCalls > 0) {
            appMeta = new LinkedHashMap<>();
            appMeta.put("id", aid);
            appMeta.put("name", "已彻底清除应用 (" + aid + ")");
            appMeta.put("slug", null);
            appMeta.put("type", null);
            appMeta.put("projectKind", null);
            appMeta.put("phase", null);
            appMeta.put("published", false);
            appMeta.put("deleted", true);
            appMeta.put("purged", true);
            appMeta.put("workspaceId", fallbackWs);
            appMeta.put("ownerName", fallbackWs == null ? "未知" : fallbackWs);
        } else {
            throw ApiException.notFound("应用");
        }

        List<Map<String, Object>> byStage = jdbc.sql("""
                select %s as eff_stage,
                       count(*) as calls,
                       coalesce(sum(mu.input_tokens::bigint), 0) as in_tok,
                       coalesce(sum(mu.output_tokens::bigint), 0) as out_tok,
                       coalesce(sum(mu.cached_tokens::bigint), 0) as cached_tok,
                       coalesce(sum(mu.reasoning_tokens::bigint), 0) as reasoning_tok,
                       coalesce(sum(mu.cost), 0) as cost
                from model_usage mu
                left join task t on t.id = mu.task_id
                where %s
                group by 1
                order by (coalesce(sum(mu.input_tokens::bigint), 0) + coalesce(sum(mu.output_tokens::bigint), 0)) desc
                """.formatted(EFF_STAGE_SQL, where)).params(baseParams.toArray()).query((rs, i) -> {
            String st = rs.getString("eff_stage");
            long inTok = rs.getLong("in_tok");
            long outTok = rs.getLong("out_tok");
            long tok = inTok + outTok;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("stage", st);
            r.put("label", stageLabel(st));
            r.put("group", stageGroup(st));
            r.put("calls", rs.getLong("calls"));
            r.put("inputTokens", inTok);
            r.put("outputTokens", outTok);
            r.put("cachedTokens", rs.getLong("cached_tok"));
            r.put("reasoningTokens", rs.getLong("reasoning_tok"));
            r.put("totalTokens", tok);
            r.put("cost", round4(rs.getBigDecimal("cost")));
            r.put("sharePct", totalTokens <= 0 ? 0.0 : round1((double) tok * 100.0 / totalTokens));
            return r;
        }).list();

        List<Map<String, Object>> byModel = jdbc.sql("""
                select mu.provider,
                       coalesce(nullif(mu.model, ''), 'default') as model,
                       count(*) as calls,
                       coalesce(sum(mu.input_tokens::bigint), 0) as in_tok,
                       coalesce(sum(mu.output_tokens::bigint), 0) as out_tok,
                       coalesce(sum(mu.cached_tokens::bigint), 0) as cached_tok,
                       coalesce(sum(mu.reasoning_tokens::bigint), 0) as reasoning_tok,
                       coalesce(sum(mu.cost), 0) as cost
                from model_usage mu
                left join task t on t.id = mu.task_id
                where %s
                group by mu.provider, 2
                order by (coalesce(sum(mu.input_tokens::bigint), 0) + coalesce(sum(mu.output_tokens::bigint), 0)) desc
                """.formatted(where)).params(baseParams.toArray()).query((rs, i) -> {
            long calls = rs.getLong("calls");
            long inTok = rs.getLong("in_tok");
            long outTok = rs.getLong("out_tok");
            long tok = inTok + outTok;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("provider", rs.getString("provider"));
            r.put("model", rs.getString("model"));
            r.put("calls", calls);
            r.put("inputTokens", inTok);
            r.put("outputTokens", outTok);
            r.put("cachedTokens", rs.getLong("cached_tok"));
            r.put("reasoningTokens", rs.getLong("reasoning_tok"));
            r.put("totalTokens", tok);
            r.put("avgTokensPerCall", calls == 0 ? 0L : Math.round((double) tok / calls));
            r.put("cost", round4(rs.getBigDecimal("cost")));
            r.put("sharePct", totalTokens <= 0 ? 0.0 : round1((double) tok * 100.0 / totalTokens));
            return r;
        }).list();

        List<Map<String, Object>> dailyRaw = jdbc.sql("""
                with base as (
                  select
                    (mu.created_at at time zone 'Asia/Shanghai')::date as d,
                    %s as eff_stage,
                    mu.input_tokens::bigint as in_tok,
                    mu.output_tokens::bigint as out_tok,
                    mu.cost
                  from model_usage mu
                  left join task t on t.id = mu.task_id
                  where %s
                )
                select d,
                       count(*) as calls,
                       coalesce(sum(in_tok + out_tok), 0) as total_tok,
                       coalesce(sum(in_tok), 0) as in_tok,
                       coalesce(sum(out_tok), 0) as out_tok,
                       coalesce(sum(in_tok + out_tok) filter (where eff_stage in ('pre_chat', 'plan', 'plan_chat')), 0) as planning_tok,
                       coalesce(sum(in_tok + out_tok) filter (where eff_stage in ('app_ai', 'fn_ai', 'app_assistant')), 0) as runtime_tok,
                       coalesce(sum(in_tok + out_tok) filter (where eff_stage not in ('pre_chat', 'plan', 'plan_chat', 'app_ai', 'fn_ai', 'app_assistant')), 0) as building_tok,
                       coalesce(sum(cost), 0) as cost
                from base
                group by d
                order by d desc
                limit %d
                """.formatted(EFF_STAGE_SQL, where, MAX_DAILY_POINTS)).params(baseParams.toArray()).query((rs, i) -> {
            Map<String, Object> r = new LinkedHashMap<>();
            LocalDate d = rs.getObject("d", LocalDate.class);
            r.put("date", d == null ? "" : d.toString());
            r.put("totalTokens", rs.getLong("total_tok"));
            r.put("planningTokens", rs.getLong("planning_tok"));
            r.put("buildingTokens", rs.getLong("building_tok"));
            r.put("runtimeTokens", rs.getLong("runtime_tok"));
            r.put("inputTokens", rs.getLong("in_tok"));
            r.put("outputTokens", rs.getLong("out_tok"));
            r.put("calls", rs.getLong("calls"));
            r.put("cost", round4(rs.getBigDecimal("cost")));
            return r;
        }).list();
        Collections.reverse(dailyRaw);

        StringBuilder taskWhere = new StringBuilder("t.app_id = ?");
        List<Object> taskParams = new ArrayList<>();
        taskParams.add(aid);
        if (win.startTs() != null && win.endTs() != null) {
            taskWhere.append(" and t.created_at >= ? and t.created_at < ?");
            taskParams.add(win.startTs());
            taskParams.add(win.endTs());
        }
        List<Map<String, Object>> recentTasks = jdbc.sql("""
                select t.id, t.type, t.status, t.phase_label, t.created_at,
                       case when t.started_at is not null and t.finished_at is not null and t.finished_at >= t.started_at
                            then round(extract(epoch from (t.finished_at - t.started_at)) * 1000)::bigint else 0 end as duration_ms,
                       coalesce(mu.tok, t.token_used, 0) as tokens,
                       coalesce(mu.calls, 0) as calls,
                       coalesce(mu.cost, 0) as cost
                from task t
                left join (
                  select task_id,
                         sum(input_tokens::bigint + output_tokens::bigint) as tok,
                         count(*) as calls,
                         sum(cost) as cost
                  from model_usage
                  where task_id is not null
                  group by task_id
                ) mu on mu.task_id = t.id
                where %s
                order by t.created_at desc
                limit 30
                """.formatted(taskWhere)).params(taskParams.toArray()).query((rs, i) -> {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", rs.getString("id"));
            r.put("type", rs.getString("type"));
            r.put("status", rs.getString("status"));
            r.put("phaseLabel", rs.getString("phase_label"));
            r.put("tokens", rs.getLong("tokens"));
            r.put("calls", rs.getLong("calls"));
            r.put("cost", round4(rs.getBigDecimal("cost")));
            r.put("durationMs", rs.getLong("duration_ms"));
            r.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
            return r;
        }).list();

        List<Map<String, Object>> recentCalls = jdbc.sql("""
                select mu.id, mu.task_id, mu.conversation_id,
                       %s as eff_stage,
                       mu.provider, coalesce(nullif(mu.model, ''), 'default') as model,
                       mu.input_tokens::bigint as in_tok,
                       mu.output_tokens::bigint as out_tok,
                       mu.cached_tokens::bigint as cached_tok,
                       mu.reasoning_tokens::bigint as reasoning_tok,
                       mu.cost, mu.created_at
                from model_usage mu
                left join task t on t.id = mu.task_id
                where %s
                order by mu.created_at desc, mu.id desc
                limit 50
                """.formatted(EFF_STAGE_SQL, where)).params(baseParams.toArray()).query((rs, i) -> {
            String st = rs.getString("eff_stage");
            long inTok = rs.getLong("in_tok");
            long outTok = rs.getLong("out_tok");
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", rs.getLong("id"));
            r.put("taskId", rs.getString("task_id"));
            r.put("conversationId", rs.getString("conversation_id"));
            r.put("stage", st);
            r.put("stageLabel", stageLabel(st));
            r.put("group", stageGroup(st));
            r.put("provider", rs.getString("provider"));
            r.put("model", rs.getString("model"));
            r.put("inputTokens", inTok);
            r.put("outputTokens", outTok);
            r.put("cachedTokens", rs.getLong("cached_tok"));
            r.put("reasoningTokens", rs.getLong("reasoning_tok"));
            r.put("totalTokens", inTok + outTok);
            r.put("cost", round4(rs.getBigDecimal("cost")));
            r.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
            return r;
        }).list();

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("range", win.range());
        meta.put("startDate", win.startDate() == null ? null : win.startDate().toString());
        meta.put("endDate", win.endDate() == null ? null : win.endDate().toString());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("meta", meta);
        out.put("app", appMeta);
        out.put("summary", summary);
        out.put("byStage", byStage);
        out.put("byModel", byModel);
        out.put("daily", dailyRaw);
        out.put("recentTasks", recentTasks);
        out.put("recentCalls", recentCalls);
        return out;
    }

    private static Window resolveWindow(String rangeParam, String startDateParam, String endDateParam) {
        LocalDate today = LocalDate.now(ZONE);
        String rawStart = clean(startDateParam);
        String rawEnd = clean(endDateParam);
        if (rawStart != null || rawEnd != null) {
            LocalDate s = rawStart != null ? parseDate(rawStart, "startDate") : parseDate(rawEnd, "endDate").minusDays(29);
            LocalDate e = rawEnd != null ? parseDate(rawEnd, "endDate") : today;
            if (s.isAfter(e)) throw ApiException.validation("开始日期不能晚于结束日期");
            if (ChronoUnit.DAYS.between(s, e) + 1 > MAX_CUSTOM_DAYS) {
                throw ApiException.validation("自定义时间跨度最多支持 " + MAX_CUSTOM_DAYS + " 天");
            }
            return new Window("custom", s, e,
                    s.atStartOfDay(ZONE).toOffsetDateTime(),
                    e.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime());
        }
        String range = clean(rangeParam);
        if (range == null) range = "all";
        return switch (range) {
            case "all" -> new Window("all", null, null, null, null);
            case "today" -> new Window("today", today, today,
                    today.atStartOfDay(ZONE).toOffsetDateTime(),
                    today.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime());
            case "7d" -> {
                LocalDate s = today.minusDays(6);
                yield new Window("7d", s, today, s.atStartOfDay(ZONE).toOffsetDateTime(), today.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime());
            }
            case "30d" -> {
                LocalDate s = today.minusDays(29);
                yield new Window("30d", s, today, s.atStartOfDay(ZONE).toOffsetDateTime(), today.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime());
            }
            case "90d" -> {
                LocalDate s = today.minusDays(89);
                yield new Window("90d", s, today, s.atStartOfDay(ZONE).toOffsetDateTime(), today.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime());
            }
            default -> throw ApiException.validation("range 只能是 all、today、7d、30d、90d 或 custom");
        };
    }

    private static void appendStageFilter(StringBuilder where, List<Object> params, String stage) {
        if (stage == null || "all".equalsIgnoreCase(stage)) return;
        switch (stage) {
            case "planning" -> where.append(" and ").append(EFF_STAGE_SQL).append(" in ('pre_chat', 'plan', 'plan_chat')");
            case "building" -> where.append(" and ").append(EFF_STAGE_SQL).append(" not in ('pre_chat', 'plan', 'plan_chat', 'app_ai', 'fn_ai', 'app_assistant')");
            case "runtime" -> where.append(" and ").append(EFF_STAGE_SQL).append(" in ('app_ai', 'fn_ai', 'app_assistant')");
            default -> {
                where.append(" and ").append(EFF_STAGE_SQL).append(" = ?");
                params.add(stage);
            }
        }
    }

    private static String normalizeStatus(String status) {
        String s = clean(status);
        if (s == null) return "active";
        return switch (s) {
            case "active", "all", "deleted" -> s;
            default -> throw ApiException.validation("status 只能是 active、all 或 deleted");
        };
    }

    private static String normalizeSortBy(String sortBy) {
        String s = clean(sortBy);
        if (s == null) return "totalTokens";
        return switch (s) {
            case "totalTokens", "inputTokens", "outputTokens", "calls", "cost",
                 "planningTotal", "buildingTotal", "runtimeTotal", "lastUsedAt" -> s;
            default -> "totalTokens";
        };
    }

    private static String buildOrderClause(String sortBy, String sortDir) {
        String dir = "asc".equals(sortDir) ? "asc" : "desc";
        String nulls = "asc".equals(sortDir) ? "nulls last" : "nulls last";
        String col = switch (sortBy) {
            case "inputTokens" -> "u.input_tokens";
            case "outputTokens" -> "u.output_tokens";
            case "calls" -> "u.calls";
            case "cost" -> "u.cost";
            case "planningTotal" -> "(u.st_pre_chat + u.st_plan)";
            case "buildingTotal" -> "(u.st_generate + u.st_modify + u.st_workbench_ask + u.st_other_build)";
            case "runtimeTotal" -> "(u.st_app_ai + u.st_app_assistant)";
            case "lastUsedAt" -> "u.last_used_at";
            default -> "u.total_tokens";
        };
        return col + " " + dir + " " + nulls + ", u.total_tokens desc, u.app_id asc";
    }

    private static LocalDate parseDate(String text, String field) {
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException e) {
            throw ApiException.validation(field + " 必须是 YYYY-MM-DD 格式");
        }
    }

    private static String stageLabel(String stage) {
        return STAGE_LABELS.getOrDefault(stage, stage == null || stage.isBlank() ? "其他" : stage);
    }

    private static String stageGroup(String stage) {
        if (stage != null && PLANNING_STAGES.contains(stage)) return "planning";
        if (stage != null && RUNTIME_STAGES.contains(stage)) return "runtime";
        return "building";
    }

    private static String displayName(String realName, String loginName, String workspaceId) {
        boolean hasReal = realName != null && !realName.isBlank();
        boolean hasLogin = loginName != null && !loginName.isBlank();
        if (hasReal && hasLogin) return realName.trim() + " (" + loginName.trim() + ")";
        if (hasReal) return realName.trim();
        if (hasLogin) return loginName.trim();
        return workspaceId == null ? "未知" : workspaceId;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round4(BigDecimal v) {
        return v == null ? 0.0 : v.setScale(4, RoundingMode.HALF_UP).doubleValue();
    }

    private static String clean(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
