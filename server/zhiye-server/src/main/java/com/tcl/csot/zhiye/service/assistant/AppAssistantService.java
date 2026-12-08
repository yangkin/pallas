package com.tcl.csot.zhiye.service.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.client.KimiClient;
import com.tcl.csot.zhiye.client.UpstreamClient;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.service.cloud.CloudPolicy;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.service.connector.EnterpriseConnectorService;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.service.llm.LlmDiagnostics;
import com.tcl.csot.zhiye.service.llm.LlmRoute;
import com.tcl.csot.zhiye.service.llm.LlmRouter;
import com.tcl.csot.zhiye.service.llm.QuotaText;
import com.tcl.csot.zhiye.service.llm.UsageHook;
import com.tcl.csot.zhiye.service.mcp.McpRegistryService;
import com.tcl.csot.zhiye.service.source.DataSourceService;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.util.Threads;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 生态级「应用 AI 助手」运行时内核（api 与 site 双进程共享）：
 * - 自动融合应用自身知识（plan_doc / 项目说明 / 核心口径代码 / 云表结构 / 已绑定数据源 / 作者补充知识）与访客当前页面实时上下文；
 * - 严格按当前访客身份（CloudPolicy.Who / SSO loginName）执行只读查数，绝不越权、绝不修改业务数据；
 * - 所有统计汇总经服务端 AssistantDataAggregator（BigDecimal）或云表聚合下推完成，绝不让大模型心算编数；
 * - 通过受控 Generative UI 块协议输出 KPI 指标卡、交互图表、可导出表格、分级洞察、研报 Artifact 与智能追问。
 */
@Service
public class AppAssistantService {
    private static final Logger log = LoggerFactory.getLogger(AppAssistantService.class);
    private static final int MAX_MESSAGES = 16;
    private static final int MAX_PROMPT_CHARS = 12_000;
    private static final int MAX_PAGE_CONTEXT_CHARS = 16_000;
    private static final int MAX_TOOL_ROUNDS = 10;
    private static final int MAX_TOKENS_DIRECT = 1200;
    private static final int MAX_TOKENS_QA = 2400;
    private static final int MAX_TOKENS_WRAPUP = 6144;
    private static final int MAX_TOKENS_REPORT = 8192;
    private static final int MAX_CLOUD_AGG_ROWS = 200;
    private static final int CLOUD_AGG_DB_GROUP_CAP = 1000;
    private static final int PER_MINUTE = 40;
    private static final Pattern NEGATED_REPORT_CLAUSE = Pattern.compile(
            "(?:别|不要|不用|不必|不需要|无需|勿|先别|先不要|千万别|暂不|不需|不想|拒绝)"
                    + "[^,，。；;！!？?\\n]{0,6}?"
                    + "(?:写|生成|出|做|输出|整理|制作|导出|下载|发|转发|给|要|提供)?"
                    + "[^,，。；;！!？?\\n]{0,4}?"
                    + "(?:报告|研报|日报|周报|月报|季报|年报|简报|通报|复盘|汇报|总结|汇总|word|pdf|docx|markdown|ppt)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern REPORT_INTENT = Pattern.compile(
            "(报告|研报|日报|周报|月报|季报|年报|简报|通报|复盘|汇报|总结报告|汇总报告|班组汇总|给领导|可转发|可以转发|直接转发|转发给|发群|发飞书|导出|下载|word|pdf|docx|markdown|ppt)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern REPORT_DELIVERABLE_ACTION = Pattern.compile(
            "(写|生成|出一份|给我一份|输出|整理|汇总|制作|导出|下载|转发|发群|发飞书|word|pdf|docx|markdown|ppt|日报|周报|月报|季报|年报|简报|复盘|汇报|研报)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern REPORT_EXPLICIT_DELIVERABLE = Pattern.compile(
            "(写(?:一份|个)?|生成(?:一份|个)?|出一份|出个|给我一份|输出(?:一份)?|整理(?:一份|个|成|出)|制作(?:一份)?|导出|下载|可转发|可以转发|直接转发|转发给|发群|发飞书|给领导|word|pdf|docx|markdown|ppt)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern REPORT_STRICT_OVERRIDE = Pattern.compile(
            "(导出|下载|转发|发群|发飞书|给我一份|生成|word|pdf|docx|markdown|ppt)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern STRICT_DIRECT_INTENT = Pattern.compile(
            "(只告诉我|只要数字|只给数字|只看数字|只需告诉我|只需数字|直接告诉我|一句话告诉我|一句话回答|别展开|不用展开|不要展开|只要结果|简短回答)");
    private static final Pattern SIMPLE_LOOKUP_INTENT = Pattern.compile(
            "(还有几条|还有几|有几条|有几个|几条|几个|几项|几件|多少条|多少个|条数|数量|总数|一共有多少|总共多少|一共多少|是多少|占比多少|最新一条|是谁|有没有|是否还有"
                    + "|完成率|合格率|达成率|良率|占比|比率|比例|通过率|及时率|解决率|闭环率|覆盖率|命中率|平均(?:值|分|数)?|均值|总和|总额"
                    + "|有哪些|哪几条|哪几个|哪几项|哪几件|解释一下|解释下|解释|是什么意思|什么意思|含义|代表什么|指什么|代表啥|指啥|口径是什么|怎么定义|这一列|这一行|是什么)");
    private static final Pattern CAUSAL_COMPARE_INTENT = Pattern.compile(
            "(为什么|为何|原因|归因|驱动|拉动|贡献|拖累|导致|怎么多了|怎么少了|怎么会"
                    + "|(?:比|较|对比|相比).{0,8}(?:昨天|昨日|前天|上周|上月|上个月|上季|去年|同期|\\d+月|Q[1-4])"
                    + "|(?:\\d+月|上月|上个月|本月|今年|今天|本周).{0,4}(?:比|较|对比|相比)"
                    + "|同比|环比|增长|增幅|增速|增加|减少|升高|下降|下滑|降幅|上升|回落|提升|涨|跌|波动|变化|差异|差距|多了多少|少了多少)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CROSS_PERIOD_SCOPE_RE = Pattern.compile(
            "(对比|相比|同比|环比|趋势|走势|变化|波动|逐日|逐周|逐月|增长|增幅|增速|降幅|下降|下滑|上升|回落"
                    + "|(?:比|较).{0,8}(?:昨天|昨日|前天|上周|上月|上个月|上季|去年|同期|\\d+月|Q[1-4]|\\d+日|\\d+号)"
                    + "|(?:\\d+月|上月|上个月|本月|今年|今天|昨天|本周).{0,4}(?:比|较)"
                    + "|(?:过去|近|最近|连续|前)\\s*[2-9\\d一二两三四五六七八九十百]+\\s*(?:天|日|周|个月|月|季|年)"
                    + "|(?:本周|上周|本月|上月|上个月|本季|上季|今年|去年|全年|历年|多日|跨月|跨周)"
                    + "|(?:\\d{4}[-/.年]\\d{1,2}[-/.月]\\d{1,2}日?\\s*(?:至|到|~|-|—|和|与)\\s*\\d{4}[-/.年]\\d{1,2}[-/.月]\\d{1,2}日?))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SINGLE_DAY_SCOPE_RE = Pattern.compile(
            "(今天|今日|昨天|昨日|前天|前日|当日|当天|本日|本天"
                    + "|\\d{4}[-/.年]\\d{1,2}[-/.月]\\d{1,2}日?"
                    + "|(?:^|[^\\d])\\d{1,2}月\\d{1,2}[日号](?:$|[^\\d]))");
    private static final Pattern PROSE_COUNT_CLAIM_RE = Pattern.compile(
            "(?<![A-Za-z0-9_\\-/.:年#第])(\\*{0,2})(\\d+(?:,\\d{3})*(?:\\.\\d+)?)(\\*{0,2})\\s*(?:条记录|条|项|件|个(?!月|小时|钟头|工作日|季度|星期|周|年|天|日)|笔|单|例|行|人|次|台)");
    private static final Pattern PROSE_HEADLINE_TOTAL_RE = Pattern.compile(
            "(一共|总共|合计|总计|共有|共|还有|另有|仍有|剩下|剩余|剩|目前有|当前有|查到|找到|命中|匹配|存在|有|待处理|未处理|没处理|总数|条数|数量|也就是|实为|实际(?:有|为)?)[^，,。；;！!？?（()）\\n\\d]{0,6}?(\\*{0,2})(\\d+(?:,\\d{3})*(?:\\.\\d+)?)(\\*{0,2})\\s*(?:条记录|条|项|件|个(?!月|小时|钟头|工作日|季度|星期|周|年|天|日)|笔|单|例|行|人|次|台)");
    private static final Pattern PROSE_HEADLINE_BARE_RE = Pattern.compile(
            "(一共|总共|合计|总计|共有|共|剩下|剩余|总数(?:为|是|:|：)|条数(?:为|是|:|：)|数量(?:为|是|:|：))\\s*(\\*{0,2})(\\d+(?:,\\d{3})*)(\\*{0,2})(?=$|[ \\t]*(?:$|[,，。；;！!？?)）\\r\\n]))");
    private static final Pattern PROSE_CN_HEADLINE_TOTAL_RE = Pattern.compile(
            "(一共|总共|合计|总计|共有|共|还有|另有|仍有|剩下|剩余|剩|目前有|当前有|查到|找到|命中|匹配|存在|有|待处理|未处理|没处理|总数|条数|数量|也就是|实为|实际(?:有|为)?)[^，,。；;！!？?（()）\\n\\d零〇一二两三四五六七八九十百千]{0,6}?(\\*{0,2})([零〇一二两三四五六七八九十百千]+)(\\*{0,2})\\s*(条记录|条|项|件|个(?!月|小时|钟头|工作日|季度|星期|周|年|天|日)|笔|单|例|行|人|次|台)");
    private static final Pattern PROSE_CN_HEADLINE_BARE_RE = Pattern.compile(
            "(一共|总共|合计|总计|共有|共|剩下|剩余|总数(?:为|是|:|：)|条数(?:为|是|:|：)|数量(?:为|是|:|：))\\s*(\\*{0,2})([零〇一二两三四五六七八九十百千]+)(\\*{0,2})(?=$|[ \\t]*(?:$|[,，。；;！!？?)）\\r\\n]))");
    private static final Pattern PROSE_CN_COUNT_CLAIM_RE = Pattern.compile(
            "(\\*{0,2})([零〇一二两三四五六七八九十百千]+)(\\*{0,2})\\s*(条记录|条|项|件|个(?!月|小时|钟头|工作日|季度|星期|周|年|天|日)|笔|单|例|行|人|次|台)");
    private static final Pattern PROSE_ZERO_NEGATION_RE = Pattern.compile(
            "(?:(?:没有|暂无|并无|尚无|已无|无|不存在|未发现|未查到|查不到|找不到)\\s*(?:任何|剩余|未处理的?|待处理的?|没处理的?)?\\s*(?:待处理|未处理|没处理|未闭环|未完成)(?:记录|工单|异常|条目|事项|数据)?)"
                    + "|(?:(?:没有|暂无|并无|尚无|已无|无|不存在|未发现|未查到)\\s*(?:任何)?\\s*(?:待处理|未处理|没处理|异常|故障|巡检)?(?:记录|工单|条目|事项)(?!原因|字段|说明|备注))"
                    + "|(?:(?:全部|均|所有记录|所有工单)(?:都)?(?:已|为|已为)?(?:已处理|处理完成|完成|闭环|清零))"
                    + "|(?:已(?:全部)?清零)"
                    + "|(?:(?:待处理|未处理|没处理)(?:记录|条数|数量|工单)?(?:为|是|:|：)\\s*(?:0|零)(?:\\s*条)?)");
    private static final Pattern CN_PROTECTED_PREFIX_RE = Pattern.compile(
            "(?:第|这|那|另|每|某|唯|前|后|近|上|(?<![剩留余])下|再|又|逐|任|各|哪|几|成)$");
    private static final Pattern CN_ONE_IDIOM_VERB_RE = Pattern.compile(
            "(?:点击|尝试|重试|试|给|做|写|看|查|核对|解释|说明|补|提|出|发)$");
    private static final Pattern COMPLEMENT_STATUS_PREFIX_RE = Pattern.compile(
            "(?:已处理|已完成|已闭环|已解决|正常)[^，,。；;！!？?\\n]{0,6}$");
    private static final Pattern ID_OR_ORDINAL_PREFIX_RE = Pattern.compile(
            "(?i)(?:(?:^|[^a-z0-9_])id\\s*[:：#]?\\s*|编号\\s*[:：#]?\\s*|第\\s*|#)$");
    private static final Pattern BREAKDOWN_OR_VISUAL_INTENT = Pattern.compile(
            "(画图|图表|柱状图|折线图|饼图|按.{1,8}(汇总|分组|对比|统计|拆解)|明细|列表|排行|top\\s*\\d)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMERIC_CELL_RE = Pattern.compile("^[-+]?(?:\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.\\d+)?$");
    private static final Pattern BLOCK_OPEN_RE = Pattern.compile("(?m)^:::(kpi|chart|table|callout|report|next)\\s*$");
    private static final Pattern BLOCK_CLOSE_RE = Pattern.compile("(?m)^:::\\s*$");
    private static final Pattern STYLE_OR_SVG_TAG = Pattern.compile(
            "<(style|svg)[^>]*>[\\s\\S]*?</\\1>", Pattern.CASE_INSENSITIVE);
    private final Map<String, String> repoBriefCache = new ConcurrentHashMap<>();
    private final Map<String, List<MetricDefinition>> metricsCache = new ConcurrentHashMap<>();

    /** 应用级统一指标口径定义（来自版本仓库可选的 cloud/metrics.json）。 */
    public record MetricDefinition(
            String key,
            String label,
            List<String> aliases,
            String table,
            String dateColumn,
            JsonNode filter,
            String aggregation,
            String field,
            String description
    ) {}

    public enum QueryScope {
        /** 单日范围：仅聚焦当天/指定单日，禁止编造跨期对比或无证据根因。 */
        SINGLE_DAY,
        /** 跨期对比/趋势范围：先确保两期数据完整再精确对比。 */
        CROSS_PERIOD,
        /** 未显式限定单日或跨期。 */
        GENERAL
    }

    public enum ResponseMode {
        /** 直接查数/单值问答：第一行给核实数字，按需补一句统计时间或口径，不堆视觉块。 */
        DIRECT_LOOKUP,
        /** 归因/对比问答：先给数据可验证的主要变化与证据；仅能说明差异时明确列出缺失数据。 */
        CAUSAL_COMPARE,
        /** 可转发/可导出报告：按交付需要输出完整结构化报告与汇总结果。 */
        REPORT,
        /** 常规分析问答：结论先行，按需搭配精简组件。 */
        GENERAL
    }

    /** 判定提问的时间范围类型（单日 vs 跨期）。 */
    public static QueryScope detectScope(String userText) {
        if (userText == null || userText.isBlank()) return QueryScope.GENERAL;
        String q = userText.trim();
        if (CROSS_PERIOD_SCOPE_RE.matcher(q).find()) return QueryScope.CROSS_PERIOD;
        if (SINGLE_DAY_SCOPE_RE.matcher(q).find()) return QueryScope.SINGLE_DAY;
        return QueryScope.GENERAL;
    }

    /** 根据用户提问判定最合适的回答模式，避免简单问题、否定报告或含“日报”数据源名词的提问被误判为报告。 */
    public static ResponseMode classifyResponseMode(String userText) {
        if (userText == null || userText.isBlank()) return ResponseMode.GENERAL;
        String q = userText.trim();
        var negMatcher = NEGATED_REPORT_CLAUSE.matcher(q);
        boolean negatedReport = negMatcher.find();
        String cleaned = negatedReport ? NEGATED_REPORT_CLAUSE.matcher(q).replaceAll(" ").trim() : q;

        boolean strictDirect = STRICT_DIRECT_INTENT.matcher(q).find();
        boolean hasReportWord = !cleaned.isEmpty() && REPORT_INTENT.matcher(cleaned).find();
        boolean hasReportAction = !cleaned.isEmpty() && REPORT_DELIVERABLE_ACTION.matcher(cleaned).find();
        boolean hasExplicitDeliverable = !cleaned.isEmpty() && REPORT_EXPLICIT_DELIVERABLE.matcher(cleaned).find();
        boolean isSimpleLookup = !cleaned.isEmpty() && SIMPLE_LOOKUP_INTENT.matcher(cleaned).find();
        boolean isBreakdown = !cleaned.isEmpty() && BREAKDOWN_OR_VISUAL_INTENT.matcher(cleaned).find();
        boolean isDomainNounLookup = hasReportWord && !hasExplicitDeliverable && isSimpleLookup;

        if (hasReportWord && !isDomainNounLookup && (!strictDirect || hasReportAction)) {
            if (!strictDirect || REPORT_STRICT_OVERRIDE.matcher(cleaned).find()) {
                return ResponseMode.REPORT;
            }
        }
        boolean isCausalCompare = !cleaned.isEmpty() && CAUSAL_COMPARE_INTENT.matcher(cleaned).find();
        if (strictDirect && !isCausalCompare) {
            return ResponseMode.DIRECT_LOOKUP;
        }
        if (isCausalCompare) {
            return ResponseMode.CAUSAL_COMPARE;
        }
        if ((isSimpleLookup || negatedReport) && !isBreakdown) {
            return ResponseMode.DIRECT_LOOKUP;
        }
        return ResponseMode.GENERAL;
    }

    private static final class CompatFlags {
        boolean disableFastThinking;
        boolean disableReasoningEffort;
        boolean disableStreamOptions;
    }

    private record RoundUsage(String provider, String model, JsonNode usage) {}

    private record RoundReadResult(
            ArrayNode toolCalls,
            String text,
            String thinking,
            String finishReason,
            long tokens,
            long completionTokens,
            long reasoningTokens,
            JsonNode usageNode,
            String deltaKeys,
            String streamError,
            boolean sawDone,
            boolean sawAnySseData
    ) {
        boolean isPrematureEof() {
            return streamError == null && !sawDone && finishReason.isEmpty();
        }
        String diagSummary() {
            return "finish_reason=" + finishReason
                    + ", thinkingLen=" + thinking.length()
                    + ", textLen=" + text.length()
                    + ", completionTokens=" + completionTokens
                    + ", reasoningTokens=" + reasoningTokens
                    + ", sawDone=" + sawDone
                    + ", deltaKeys=[" + deltaKeys + "]";
        }
    }

    private record ExecutedStep(String tool, String label, String detail, boolean ok) {
        String displayText() {
            return detail == null || detail.isBlank() ? label : label + "（" + detail + "）";
        }
    }

    @FunctionalInterface
    public interface Sink {
        void emit(String event, Object data) throws Exception;
    }

    private final AppAssistantConfigService configs;
    private final AppRepository apps;
    private final VersionRepository versions;
    private final GitService git;
    private final CloudService cloud;
    private final DataSourceService sources;
    private final UpstreamClient upstream;
    private final LlmRouter router;
    private final UsageHook usage;
    @Autowired(required = false)
    private EnterpriseConnectorService connectors;
    @Autowired(required = false)
    private McpRegistryService mcpRegistry;
    @Autowired(required = false)
    private com.tcl.csot.zhiye.service.common.RateLimitService rateLimit;
    @Autowired(required = false)
    private com.tcl.csot.zhiye.service.ops.PlatformLogService platformLogs;
    @Autowired(required = false)
    private com.tcl.csot.zhiye.service.llm.UsageService usageService;
    private final Map<String, Deque<Long>> localCalls = new ConcurrentHashMap<>();

    public AppAssistantService(AppAssistantConfigService configs, AppRepository apps, VersionRepository versions,
                               GitService git, CloudService cloud, DataSourceService sources,
                               UpstreamClient upstream, LlmRouter router, UsageHook usage) {
        this.configs = configs;
        this.apps = apps;
        this.versions = versions;
        this.git = git;
        this.cloud = cloud;
        this.sources = sources;
        this.upstream = upstream;
        this.router = router;
        this.usage = usage;
    }

    /** 检查该应用是否存在可用的飞书机器人（供前端决定是否展示「推送报告摘要到飞书群」按钮）。 */
    public boolean hasFeishuPushTarget(String appId, AppAssistantConfigService.AppConfig cfg) {
        if (connectors == null || cfg == null || !cfg.capabilities().feishuPush()) return false;
        if (cfg.feishuConnectorId() != null && !cfg.feishuConnectorId().isBlank()) return true;
        AppRow app = apps.findById(appId).orElse(null);
        if (app == null) return false;
        return connectors.defaultEnabledConnectorId(app.workspaceId(), "feishu_bot") != null;
    }

    /** 显式推送研报摘要卡片到已绑定的飞书群（由用户在报告卡片上手动点击触发，仅允许已登录身份）。 */
    public Map<String, Object> pushReportToFeishu(String appId, CloudPolicy.Who who, JsonNode body) {
        if (who == null || who.anonymous()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "请先登录后再推送报告到飞书群");
        }
        AppRow app = apps.findById(appId).filter(a -> a.deletedAt() == null)
                .orElseThrow(() -> ApiException.notFound("应用"));
        AppAssistantConfigService.AppConfig cfg = configs.runtimeConfig(appId);
        if (!cfg.enabled()) throw new ApiException(HttpStatus.FORBIDDEN, "ASSISTANT_DISABLED", "该应用未开启 AI 助手");
        if (!cfg.capabilities().feishuPush() || connectors == null) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FEISHU_PUSH_DISABLED", "该应用未开启报告推送飞书能力");
        }
        String connId = cfg.feishuConnectorId();
        if (connId == null || connId.isBlank()) {
            connId = connectors.defaultEnabledConnectorId(app.workspaceId(), "feishu_bot");
        }
        if (connId == null || connId.isBlank()) {
            throw ApiException.validation("请先在「生态 -> 飞书连接器」绑定一个飞书群机器人");
        }
        String title = cap(body == null ? "" : body.path("title").asText(app.name() + " · AI 分析报告").trim(), 80);
        if (title.isEmpty()) title = app.name() + " · AI 分析报告";
        String summary = cap(body == null ? "" : body.path("summary").asText("").trim(), 2000);
        if (summary.isEmpty()) throw ApiException.validation("报告摘要不能为空");

        ObjectNode payload = Json.obj();
        payload.put("connectorId", connId);
        payload.put("title", title);
        payload.put("content", summary);
        payload.put("templateColor", "blue");
        ArrayNode fields = payload.putArray("fields");
        fields.addObject().put("label", "来源应用").put("value", app.name());
        if (who != null && !who.anonymous()) {
            fields.addObject().put("label", "发起人").put("value", who.name() != null && !who.name().isBlank() ? who.name() : who.loginName());
        }
        if (body != null && body.has("kpis") && body.get("kpis").isArray()) {
            int added = 0;
            for (JsonNode k : body.get("kpis")) {
                if (added >= 4) break;
                String lbl = cap(k.path("label").asText("").trim(), 30);
                String val = cap((k.path("value").asText("") + " " + k.path("unit").asText("")).trim(), 40);
                if (!lbl.isEmpty() && !val.isEmpty()) {
                    fields.addObject().put("label", lbl).put("value", val);
                    added++;
                }
            }
        }
        return connectors.sendFeishuCardFromPayload(appId, payload);
    }

    /** 流式多轮分析与研报生成。 */
    public void chatStream(String appId, CloudPolicy.Who who, String origin, JsonNode reqBody,
                           BooleanSupplier isCancelled, Sink sink) {
        BooleanSupplier cancelled = isCancelled != null ? isCancelled : () -> false;
        AppRow app = apps.findById(appId).filter(a -> a.deletedAt() == null)
                .orElseThrow(() -> ApiException.notFound("应用"));
        AppAssistantConfigService.AppConfig cfg = configs.runtimeConfig(appId);
        if (!cfg.enabled()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ASSISTANT_DISABLED", "该应用未开启 AI 助手");
        }
        if (reqBody == null || !reqBody.isObject()) throw ApiException.validation("请求参数必须是 JSON 对象");
        String userText = reqBody.path("message").asText("").trim();
        if (userText.isEmpty()) throw ApiException.validation("请输入你想了解或分析的问题");
        if (userText.length() > MAX_PROMPT_CHARS) throw ApiException.validation("单条问题最多 " + MAX_PROMPT_CHARS + " 字");

        String uid = who == null ? null : who.userId();
        String visitorLogin = resolveEffectiveVisitorLogin(who, origin);
        checkRateLimit(appId, uid);

        LlmRoute route;
        try {
            route = router.forWorkspace(app.workspaceId(), LlmRouter.AUTO);
        } catch (ApiException e) {
            try { sink.emit("error", Json.obj().put("code", e.code()).put("message", e.getMessage())); } catch (Exception ignored) { }
            return;
        }
        usage.before(appId, uid, "ai");

        boolean cloudOn = cfg.capabilities().cloudDb() && cloud.isOn(appId);
        List<DataSourceService.Source> boundSources = cfg.capabilities().dataSources() ? sources.boundSources(appId) : List.of();
        List<Map<String, Object>> wsBitables = listEnabledBitables(app.workspaceId(), cfg.capabilities().bitable());
        List<String> allowedMcpKeys = cfg.capabilities().mcp() ? cfg.mcpServerKeys() : List.of();

        JsonNode pageCtx = cfg.capabilities().pageContext() ? reqBody.get("pageContext") : null;
        ResponseMode mode = classifyResponseMode(userText);
        QueryScope queryScope = detectScope(userText);

        AssistantDataAggregator aggregator = new AssistantDataAggregator();
        List<ObjectNode> pageDatasets = ingestPageContext(pageCtx, aggregator);
        ArrayNode tools = buildToolDefs(cloudOn, !boundSources.isEmpty(), !wsBitables.isEmpty(),
                !allowedMcpKeys.isEmpty(), !pageDatasets.isEmpty());
        boolean publishedScope = "site_assistant".equals(origin);
        CloudPolicy.Who effectiveWho = who == null ? CloudPolicy.Who.ANON : who;
        List<Map<String, Object>> readableTables = cloudOn
                ? filterReadableTables(app.id(), cloud.tables(app.id(), publishedScope), effectiveWho, publishedScope)
                : List.of();
        List<Map<String, Object>> provenance = Collections.synchronizedList(new ArrayList<>());
        List<ExecutedStep> executedSteps = Collections.synchronizedList(new ArrayList<>());
        List<ObjectNode> verifiedMetrics = Collections.synchronizedList(new ArrayList<>());
        List<RoundUsage> completedRoundUsages = Collections.synchronizedList(new ArrayList<>());
        List<Map<String, Object>> tableScopes = buildTableScopes(readableTables);
        ArrayNode msgs = buildMessages(app, cfg, who, cloudOn, publishedScope, readableTables, boundSources, wsBitables, allowedMcpKeys,
                pageCtx, pageDatasets, reqBody.get("history"), userText, !tools.isEmpty(), mode, queryScope, provenance);
        if (pageCtx != null && pageCtx.isObject() && !pageCtx.isEmpty()) {
            String pt = pageCtx.path("title").asText("").trim();
            provenance.add(buildProvenanceSource(
                    pt.isEmpty() ? "当前页面数据" : "页面：" + cap(pt, 30),
                    "page", null, null, null, false,
                    "当前屏幕可见内容", "page_dom", "当前页面可见摘要"));
        }

        long chatStartedMs = System.currentTimeMillis();
        StringBuilder answer = new StringBuilder();
        long totalTokens = 0;
        int emptyNoToolRetries = 0;
        int streamRetries = 0;
        int maxTokens = switch (mode) {
            case REPORT -> MAX_TOKENS_REPORT;
            case DIRECT_LOOKUP -> MAX_TOKENS_DIRECT;
            case CAUSAL_COMPARE, GENERAL -> MAX_TOKENS_QA;
        };
        CompatFlags compat = new CompatFlags();
        int currentRound = 0;
        try {
            for (int round = 0; round <= MAX_TOOL_ROUNDS; round++) {
                currentRound = round;
                if (cancelled.getAsBoolean()) return;
                boolean allowTools = !tools.isEmpty() && round < MAX_TOOL_ROUNDS;

                HttpResponse<InputStream> res = sendWithCompatRetry(app.workspaceId(), route, msgs, allowTools ? tools : null, maxTokens, compat);
                if (res.statusCode() == 401 && !route.local()) {
                    try (InputStream ignored = res.body()) { ignored.readAllBytes(); }
                    router.evict(route.account());
                    route = router.forWorkspace(app.workspaceId(), LlmRouter.AUTO);
                    res = sendWithCompatRetry(app.workspaceId(), route, msgs, allowTools ? tools : null, maxTokens, compat);
                }

                RoundReadResult readRes;
                try {
                    if (cancelled.getAsBoolean()) return;
                    if (res.statusCode() >= 400) {
                        String errBody;
                        try (InputStream in = res.body()) {
                            errBody = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                        }
                        recordAssistantError(app, route, res.statusCode(), round, "HTTP " + res.statusCode(), errBody);
                        if (!route.local() && LlmDiagnostics.isModelUnavailable(res.statusCode(), errBody)) {
                            router.evict(route.account());
                        }
                        String errCode = KimiClient.codeFor(res.statusCode(), errBody);
                        String apiErrCode = "AI_UNAVAILABLE";
                        String msg;
                        if ("PROVIDER_QUOTA".equals(errCode)) {
                            apiErrCode = "AI_QUOTA_EXCEEDED";
                            String hint = QuotaText.windowHint(errBody);
                            msg = hint != null
                                    ? "应用作者的模型配额已用完（" + hint + "），请稍后再试"
                                    : "应用作者的模型配额已用完，请稍后再试";
                        } else if ("PROVIDER_RATE_LIMIT".equals(errCode)) {
                            apiErrCode = "AI_RATE_LIMITED";
                            msg = "当前模型请求较密集触发临时限流，请稍等几秒后点击「重试」";
                        } else if (LlmDiagnostics.isModelUnavailable(res.statusCode(), errBody)) {
                            apiErrCode = "AI_MODEL_UNAVAILABLE";
                            msg = "当前配置的模型暂未开通或已下线（HTTP " + res.statusCode() + "），请联系应用作者切换模型";
                        } else {
                            msg = "模型服务暂时不可用（HTTP " + res.statusCode() + "），请点击「重试」再试一次";
                        }
                        if (!executedSteps.isEmpty()) {
                            if (answer.toString().isBlank() && hasUsableVerifiedMetric(verifiedMetrics)) {
                                emitVerifiedDirectAnswer(sink, provenance, tableScopes, verifiedMetrics, executedSteps, who, publishedScope,
                                        totalTokens, app, route, mode, round, uid, answer, chatStartedMs);
                            } else {
                                emitUnfinishedAfterTools(sink, provenance, tableScopes, verifiedMetrics, who, publishedScope, totalTokens, appId, uid, executedSteps,
                                        "UPSTREAM_HTTP_" + res.statusCode(), msg, "基于已获取的数据生成最终结论", answer);
                            }
                        } else {
                            sink.emit("error", Json.obj().put("code", apiErrCode).put("message", msg));
                        }
                        return;
                    }
                    readRes = readSseRound(res, cancelled, answer, sink, allowTools);
                } catch (java.io.IOException ioEx) {
                    if (cancelled.getAsBoolean()) return;
                    boolean hasPartial = !answer.toString().isBlank();
                    if (!hasPartial && streamRetries < 1) {
                        streamRetries++;
                        log.warn("应用内 AI 助手流式读取中断，准备自动重试 app={} round={} err={}", appId, round, ioEx.getMessage());
                        if (answer.length() > 0) {
                            answer.setLength(0);
                            sink.emit("reset_delta", Json.obj());
                        }
                        sink.emit("status", Json.obj().put("label", "模型连接短暂波动，正在自动重试…"));
                        Thread.sleep(500);
                        round--;
                        continue;
                    }
                    if (hasPartial) {
                        recordAssistantError(app, route, 502, round, "STREAM_IO_PARTIAL", String.valueOf(ioEx.getMessage()));
                        emitIncompleteDone(sink, provenance, tableScopes, verifiedMetrics, who, publishedScope, totalTokens, appId, uid, executedSteps,
                                "STREAM_INTERRUPTED",
                                "响应在生成过程中连接中断，当前内容未完成，请点击「重试」使用原问题重新生成。",
                                "接收完整回复正文");
                        return;
                    }
                    throw ioEx;
                }

                totalTokens += readRes.tokens();
                recordCompletedRound(completedRoundUsages, route, readRes);
                if (cancelled.getAsBoolean()) return;

                boolean hasPartialText = !readRes.text().isBlank() || !answer.toString().isBlank();
                if (readRes.streamError() != null && !hasPartialText && readRes.toolCalls().isEmpty()) {
                    if (streamRetries < 1) {
                        streamRetries++;
                        log.warn("应用内 AI 助手流内报错，自动重试一次 app={} round={} err={}", appId, round, readRes.streamError());
                        sink.emit("status", Json.obj().put("label", "上游服务短暂抖动，正在自动重试…"));
                        Thread.sleep(600);
                        round--;
                        continue;
                    }
                    recordAssistantError(app, route, 502, round, "STREAM_ERROR", readRes.streamError());
                    if (!executedSteps.isEmpty()) {
                        if (answer.toString().isBlank() && hasUsableVerifiedMetric(verifiedMetrics)) {
                            emitVerifiedDirectAnswer(sink, provenance, tableScopes, verifiedMetrics, executedSteps, who, publishedScope,
                                    totalTokens, app, route, mode, round, uid, answer, chatStartedMs);
                        } else {
                            emitUnfinishedAfterTools(sink, provenance, tableScopes, verifiedMetrics, who, publishedScope, totalTokens, appId, uid, executedSteps,
                                    "STREAM_ERROR",
                                    "已完成数据查询，但模型在生成正文时中断（" + cap(readRes.streamError(), 80) + "）。",
                                    "基于已获取的数据生成最终结论", answer);
                        }
                    } else {
                        sink.emit("error", Json.obj().put("code", "AI_UNAVAILABLE")
                                .put("message", "模型响应中断：" + cap(readRes.streamError(), 120) + "，可点击「重试」"));
                    }
                    return;
                }

                // 提前断流且无任何正文与工具调用时，允许自动重试 1 次
                if (readRes.isPrematureEof() && !hasPartialText && readRes.toolCalls().isEmpty()) {
                    if (streamRetries < 1) {
                        streamRetries++;
                        log.warn("应用内 AI 助手提前断流（无 [DONE] 且无 finish_reason），自动重试一次 app={} round={}", appId, round);
                        sink.emit("status", Json.obj().put("label", "模型连接提前断开，正在自动重试…"));
                        Thread.sleep(500);
                        round--;
                        continue;
                    }
                    recordAssistantError(app, route, 502, round, "STREAM_EOF_EMPTY", "upstream EOF without [DONE] or finish_reason");
                    if (!executedSteps.isEmpty()) {
                        if (answer.toString().isBlank() && hasUsableVerifiedMetric(verifiedMetrics)) {
                            emitVerifiedDirectAnswer(sink, provenance, tableScopes, verifiedMetrics, executedSteps, who, publishedScope,
                                    totalTokens, app, route, mode, round, uid, answer, chatStartedMs);
                        } else {
                            emitUnfinishedAfterTools(sink, provenance, tableScopes, verifiedMetrics, who, publishedScope, totalTokens, appId, uid, executedSteps,
                                    "STREAM_INTERRUPTED",
                                    "已完成数据查询，但模型在返回最终正文前连接中断。",
                                    "基于已获取的数据生成最终结论", answer);
                        }
                    } else {
                        sink.emit("error", Json.obj().put("code", "AI_UNAVAILABLE")
                                .put("message", "模型连接提前中断，未收到正文，请点击「重试」。"));
                    }
                    return;
                }

                ArrayNode toolCalls = readRes.toolCalls();
                String roundText = readRes.text();
                String roundThinking = readRes.thinking();

                if (toolCalls.isEmpty()) {
                    // 情况 A：本轮流内报错或提前断流，但已经输出了部分正文 → 明确标记未完成，绝不当成成功！
                    if (hasPartialText && (readRes.streamError() != null || readRes.isPrematureEof())) {
                        String trimmed = answer.toString().isBlank() ? roundText.stripLeading() : "";
                        if (!trimmed.isEmpty()) {
                            answer.append(trimmed);
                            sink.emit("delta", Json.obj().put("text", trimmed));
                        }
                        if (readRes.streamError() != null) {
                            recordAssistantError(app, route, 502, round, "STREAM_ERROR_PARTIAL", readRes.streamError());
                            emitIncompleteDone(sink, provenance, tableScopes, verifiedMetrics, who, publishedScope, totalTokens, appId, uid, executedSteps,
                                    "STREAM_ERROR",
                                    "响应在生成过程中中断（" + cap(readRes.streamError(), 80) + "），当前内容未完成。",
                                    "完成剩余回复正文");
                        } else {
                            recordAssistantError(app, route, 502, round, "STREAM_EOF_PARTIAL", "upstream EOF without [DONE] or finish_reason");
                            emitIncompleteDone(sink, provenance, tableScopes, verifiedMetrics, who, publishedScope, totalTokens, appId, uid, executedSteps,
                                    "STREAM_INTERRUPTED",
                                    "模型连接提前断开（未收到结束标记），当前内容未完成。",
                                    "接收完整回复正文");
                        }
                        return;
                    }

                    // 情况 B：最后一轮只有思考过程或空正文/纯空白
                    if (roundText.isBlank()) {
                        if (answer.length() > 0 && answer.toString().isBlank()) {
                            answer.setLength(0);
                            sink.emit("reset_delta", Json.obj());
                        }
                        if (!executedSteps.isEmpty()) {
                            // 工具已经取到数据：切为无 tools 的受控收尾轮，避免盲目带工具重复空转
                            log.warn("应用内 AI 助手工具后空正文，启动受控收尾 app={} round={} finish={} thinkingLen={}",
                                    appId, round, readRes.finishReason(), roundThinking.length());
                            totalTokens = runControlledWrapUpAndFinalize(
                                    app, route, msgs, mode, maxTokens, compat, cancelled, answer, sink,
                                    provenance, tableScopes, verifiedMetrics, executedSteps, completedRoundUsages, who, publishedScope, totalTokens, uid, round,
                                    readRes.finishReason(), roundThinking.length(), false, chatStartedMs);
                            return;
                        }
                        // 尚未调用任何工具：若耗尽 thinking/length 提升 maxTokens 重试 1 次；否则重试 1 次
                        if (emptyNoToolRetries < 1) {
                            emptyNoToolRetries++;
                            if ("length".equalsIgnoreCase(readRes.finishReason()) || !roundThinking.isBlank()) {
                                maxTokens = Math.max(maxTokens, mode == ResponseMode.REPORT ? MAX_TOKENS_REPORT : MAX_TOKENS_WRAPUP);
                            }
                            log.warn("应用内 AI 助手首轮空响应，第 {} 次自动重试 app={} round={} finish={} thinkingLen={} maxTokens={}",
                                    emptyNoToolRetries, appId, round, readRes.finishReason(), roundThinking.length(), maxTokens);
                            sink.emit("status", Json.obj().put("label", "正在重新组织回复…"));
                            Thread.sleep(300);
                            round--;
                            continue;
                        }
                        recordAssistantError(app, route, 200, round, "EMPTY_ANSWER", readRes.diagSummary());
                        String emptyMsg = !roundThinking.isBlank()
                                ? "模型本次仅返回内部思考过程，未输出正文，请点击「重试」使用原问题再试一次。"
                                : "模型这次没有输出正文，请点击「重试」再试一次。";
                        ObjectNode errPayload = Json.obj()
                                .put("code", "EMPTY_ANSWER")
                                .put("message", emptyMsg)
                                .put("incomplete", true)
                                .put("uncompletedStep", "生成回复正文")
                                .put("retryable", true);
                        errPayload.putArray("completedSteps");
                        sink.emit("error", errPayload);
                        return;
                    }

                    if (answer.toString().isBlank()) {
                        String cleanText = roundText.stripLeading();
                        answer.setLength(0);
                        answer.append(cleanText);
                        sink.emit("delta", Json.obj().put("text", cleanText));
                    }
                    finalizeWithAutoContinue(app, route, msgs, mode, maxTokens, compat, cancelled,
                            answer, sink, provenance, tableScopes, verifiedMetrics, executedSteps, completedRoundUsages, who, publishedScope, totalTokens, uid, round, readRes.finishReason(), chatStartedMs);
                    return;
                }

                // 中间工具轮次：清除已流出的过渡自言自语，避免多轮拼接成啰嗦文本
                if (answer.length() > 0) {
                    answer.setLength(0);
                    sink.emit("reset_delta", Json.obj());
                }
                normalizeToolCalls(toolCalls);
                ObjectNode assistantMsg = msgs.addObject().put("role", "assistant");
                if (!roundText.isEmpty()) assistantMsg.put("content", roundText);
                else assistantMsg.putNull("content");
                if (!roundThinking.isEmpty()) assistantMsg.put("reasoning_content", roundThinking);
                assistantMsg.set("tool_calls", toolCalls.deepCopy());

                if (toolCalls.size() == 1) {
                    JsonNode call = toolCalls.get(0);
                    String id = call.path("id").asText("");
                    String fn = call.path("function").path("name").asText("");
                    String argsRaw = call.path("function").path("arguments").asText("{}");
                    String label = toolLabel(fn, argsRaw);
                    String cleanLbl = cleanStepLabel(label);
                    sink.emit("status", Json.obj().put("label", label));
                    ToolExecResult tr = execTool(app, cfg, who, visitorLogin, origin, cloudOn, boundSources,
                            wsBitables, allowedMcpKeys, aggregator, provenance, fn, argsRaw);
                    executedSteps.add(new ExecutedStep(fn, cleanLbl, tr.summary(), tr.ok()));
                    sink.emit("step_done", Json.obj().put("label", cleanLbl).put("detail", tr.summary()).put("ok", tr.ok()));
                    if (tr.verifiedMetric() != null) {
                        verifiedMetrics.add(tr.verifiedMetric());
                        sink.emit("verified_metric", tr.verifiedMetric());
                    }
                    msgs.addObject().put("role", "tool").put("tool_call_id", id).put("content", tr.output());
                } else {
                    // 多数据源 / 多工具并发执行，显著缩短总查询耗时
                    sink.emit("status", Json.obj().put("label", "正在并行查询 " + toolCalls.size() + " 项数据…"));
                    List<CompletableFuture<ToolExecResult>> futures = new ArrayList<>(toolCalls.size());
                    List<String> ids = new ArrayList<>(toolCalls.size());
                    List<String> fns = new ArrayList<>(toolCalls.size());
                    List<String> labels = new ArrayList<>(toolCalls.size());
                    for (JsonNode call : toolCalls) {
                        String id = call.path("id").asText("");
                        String fn = call.path("function").path("name").asText("");
                        String argsRaw = call.path("function").path("arguments").asText("{}");
                        ids.add(id);
                        fns.add(fn);
                        labels.add(toolLabel(fn, argsRaw));
                        CompletableFuture<ToolExecResult> fut = new CompletableFuture<>();
                        Threads.start("ast-tool", () -> {
                            try {
                                fut.complete(execTool(app, cfg, who, visitorLogin, origin, cloudOn, boundSources,
                                        wsBitables, allowedMcpKeys, aggregator, provenance, fn, argsRaw));
                            } catch (Throwable t) {
                                fut.complete(new ToolExecResult("工具执行异常：" + cap(String.valueOf(t.getMessage()), 200), "执行异常", false));
                            }
                        });
                        futures.add(fut);
                    }
                    for (int i = 0; i < futures.size(); i++) {
                        if (cancelled.getAsBoolean()) return;
                        ToolExecResult tr = futures.get(i).join();
                        String cleanLbl = cleanStepLabel(labels.get(i));
                        executedSteps.add(new ExecutedStep(fns.get(i), cleanLbl, tr.summary(), tr.ok()));
                        sink.emit("step_done", Json.obj().put("label", cleanLbl).put("detail", tr.summary()).put("ok", tr.ok()));
                        if (tr.verifiedMetric() != null) {
                            verifiedMetrics.add(tr.verifiedMetric());
                            sink.emit("verified_metric", tr.verifiedMetric());
                        }
                        msgs.addObject().put("role", "tool").put("tool_call_id", ids.get(i)).put("content", tr.output());
                    }
                }
                if (cancelled.getAsBoolean()) return;
                String postToolStatus = switch (mode) {
                    case DIRECT_LOOKUP -> "正在核对结果…";
                    case CAUSAL_COMPARE -> "正在整理主要变化与证据…";
                    case REPORT -> "正在撰写完整汇总报告…";
                    case GENERAL -> "正在整理分析结论…";
                };
                sink.emit("status", Json.obj().put("label", postToolStatus));
            }

            // 工具轮次耗尽：使用 role=user（兼容严格 OpenAI 网关）执行无 tools 受控收尾
            if (cancelled.getAsBoolean()) return;
            if (answer.toString().isBlank()) {
                runControlledWrapUpAndFinalize(
                        app, route, msgs, mode, maxTokens, compat, cancelled, answer, sink,
                        provenance, tableScopes, verifiedMetrics, executedSteps, completedRoundUsages, who, publishedScope, totalTokens, uid, MAX_TOOL_ROUNDS,
                        "max_rounds", 0, true, chatStartedMs);
                return;
            }
            if (hasMalformedClosedReportBlock(answer.toString())) {
                recordAssistantError(app, route, 200, currentRound, "MALFORMED_REPORT_BLOCK", "closed :::report JSON invalid");
                emitIncompleteDone(sink, provenance, tableScopes, verifiedMetrics, who, publishedScope, totalTokens, appId, uid, executedSteps,
                        "MALFORMED_REPORT_BLOCK",
                        "报告块 JSON 格式异常，无法解析为完整报告，当前内容未完成，请点击「重试」使用原问题重新生成。",
                        "生成合法的 :::report JSON 结构");
                return;
            }
            boolean corrected = applyVerifiedNumberCheckIfNeeded(mode, answer, verifiedMetrics, sink);
            emitProvenanceAndDone(sink, provenance, tableScopes, verifiedMetrics, executedSteps, who, publishedScope, totalTokens, appId, uid,
                    corrected, corrected ? answer.toString() : null);
            recordAssistantDone(app, route, uid, mode, currentRound, executedSteps.size(), totalTokens, answer.length(), chatStartedMs);
        } catch (Exception e) {
            if (cancelled.getAsBoolean()) return;
            log.warn("应用内 AI 助手调用失败 app={} round={} err={}", appId, currentRound, e.toString(), e);
            recordAssistantError(app, route, 502, currentRound, e.getClass().getSimpleName(), e.toString());
            try {
                boolean isTimeout = e instanceof java.net.http.HttpTimeoutException
                        || String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT).contains("timeout");
                String friendly = isTimeout
                        ? "模型响应超时，当前内容未完成，请点击「重试」或缩小查询范围。"
                        : "分析过程遇到临时网络波动，当前内容未完成，请点击「重试」。";
                if (!answer.toString().isBlank()) {
                    emitIncompleteDone(sink, provenance, tableScopes, verifiedMetrics, who, publishedScope, totalTokens, appId, uid, executedSteps,
                            isTimeout ? "TIMEOUT" : "STREAM_INTERRUPTED", friendly, "完成剩余回复正文");
                } else if (!executedSteps.isEmpty()) {
                    if (hasUsableVerifiedMetric(verifiedMetrics)) {
                        emitVerifiedDirectAnswer(sink, provenance, tableScopes, verifiedMetrics, executedSteps, who, publishedScope,
                                totalTokens, app, route, mode, currentRound, uid, answer, chatStartedMs);
                    } else {
                        emitUnfinishedAfterTools(sink, provenance, tableScopes, verifiedMetrics, who, publishedScope, totalTokens, appId, uid, executedSteps,
                                isTimeout ? "TIMEOUT" : "STREAM_INTERRUPTED", friendly, "基于已获取的数据生成最终结论", answer);
                    }
                } else {
                    sink.emit("error", Json.obj().put("code", "AI_UNAVAILABLE").put("message", friendly));
                }
            } catch (Exception ignored) { }
        } finally {
            flushRoundUsages(app, uid, completedRoundUsages);
        }
    }

    private static void recordCompletedRound(List<RoundUsage> completedRounds, LlmRoute route, RoundReadResult readRes) {
        if (completedRounds == null || route == null || readRes == null || readRes.usageNode() == null) return;
        completedRounds.add(new RoundUsage(route.provider(), route.model(), readRes.usageNode()));
    }

    private void flushRoundUsages(AppRow app, String uid, List<RoundUsage> completedRounds) {
        if (usageService == null || app == null || completedRounds == null || completedRounds.isEmpty()) return;
        for (RoundUsage ru : completedRounds) {
            if (ru == null || ru.usage() == null) continue;
            try {
                usageService.record(app.id(), app.workspaceId(), null, null, uid,
                        "app_assistant", ru.provider(), ru.model(), ru.usage());
            } catch (Exception e) {
                log.debug("记录应用助手模型用量失败 app={}: {}", app.id(), e.getMessage());
            }
        }
    }

    /**
     * 工具已经返回数据，但最后一轮仅有思考/空正文（或达到工具轮次上限）时的受控收尾：
     * - 移除 tools、必要时提升 max_tokens、追加 role=user 明确收尾指令；
     * - 若仍无法可靠生成正文，绝不返回空白气泡或误报“有效数据不足”，而是如实列明已完成步骤与未完成步骤并标记 incomplete=true 允许重试。
     */
    private long runControlledWrapUpAndFinalize(
            AppRow app, LlmRoute route, ArrayNode msgs, ResponseMode mode, int baseMaxTokens,
            CompatFlags compat, BooleanSupplier cancelled, StringBuilder answer, Sink sink,
            List<Map<String, Object>> provenance, List<Map<String, Object>> tableScopes,
            List<ObjectNode> verifiedMetrics, List<ExecutedStep> executedSteps,
            List<RoundUsage> completedRoundUsages, CloudPolicy.Who who, boolean publishedScope,
            long totalTokens, String uid, int round, String priorFinishReason, int priorThinkingLen,
            boolean reachedMaxRounds, long chatStartedMs) throws Exception {
        sink.emit("status", Json.obj().put("label", "已获取数据，正在基于已有结果生成最终回复…"));
        int wrapMaxTokens = Math.max(baseMaxTokens, mode == ResponseMode.REPORT ? MAX_TOKENS_REPORT : MAX_TOKENS_WRAPUP);
        ArrayNode wrapMsgs = msgs.deepCopy();
        StringBuilder stepSummary = new StringBuilder();
        for (ExecutedStep s : executedSteps) {
            stepSummary.append("- ").append(s.displayText()).append(s.ok() ? " [成功]" : " [受限/失败]").append('\n');
        }
        String modeHint = switch (mode) {
            case DIRECT_LOOKUP -> "第 1 行直接给出核实后的数字或明确结论；需要时补 1 句统计时间或口径；不要输出长篇解释或视觉组件块。";
            case CAUSAL_COMPARE -> "先用 1～2 句给出数据可直接验证的主要变化，再列精简证据；若现有字段只能说明差异而无法判断根因，明确写清还缺什么数据。";
            case REPORT -> "给出完整、可直接转发的汇总报告与分组汇总表（正文长度随交付需要展开；若 :::report JSON 容易超长，可直接输出规范 Markdown 报告正文）。";
            case GENERAL -> "直接基于已有结果先给清晰结论，再补必要数据支撑。";
        };
        String prefix = reachedMaxRounds
                ? "数据查询轮次已达上限，以下工具步骤已经执行完成：\n"
                : "上一轮未输出最终正文，以下工具步骤已经执行完成：\n";
        wrapMsgs.addObject().put("role", "user").put("content",
                prefix + stepSummary
                        + "\n请不要再调用任何工具，也不要只输出内部思考过程。请直接基于上下文中已返回的工具结果，用简体中文输出最终正文："
                        + modeHint
                        + "若现有结果确实不足以支撑某部分结论，请明确说明已查到什么、还缺什么。");

        String failReason = "EMPTY_AFTER_TOOLS";
        String failDetail = priorThinkingLen > 0
                ? "模型最后一轮仅返回思考过程，受控收尾后仍未能输出正文"
                : ("length".equalsIgnoreCase(priorFinishReason)
                    ? "模型最后一轮因长度耗尽（finish_reason=length）未输出正文，受控收尾后仍未能输出正文"
                    : "模型最后一轮返回空正文，受控收尾后仍未能输出正文");
        String wrapDiag = "";
        try {
            HttpResponse<InputStream> wrapRes = sendWithCompatRetry(app.workspaceId(), route, wrapMsgs, null, wrapMaxTokens, compat);
            if (cancelled.getAsBoolean()) return totalTokens;
            if (wrapRes.statusCode() < 400) {
                RoundReadResult wrapRead = readSseRound(wrapRes, cancelled, answer, sink, false);
                wrapDiag = wrapRead.diagSummary();
                totalTokens += wrapRead.tokens();
                recordCompletedRound(completedRoundUsages, route, wrapRead);
                if (cancelled.getAsBoolean()) return totalTokens;
                boolean wrapHasText = !wrapRead.text().isBlank() || !answer.toString().isBlank();
                if (wrapHasText) {
                    if (answer.toString().isBlank()) {
                        String clean = wrapRead.text().stripLeading();
                        answer.setLength(0);
                        answer.append(clean);
                        sink.emit("delta", Json.obj().put("text", clean));
                    }
                    if (wrapRead.streamError() != null) {
                        recordAssistantError(app, route, 502, round, "WRAP_STREAM_ERROR_PARTIAL", wrapRead.streamError());
                        emitIncompleteDone(sink, provenance, tableScopes, verifiedMetrics, who, publishedScope, totalTokens, app.id(), uid, executedSteps,
                                "STREAM_ERROR",
                                "收尾回复在生成过程中中断（" + cap(wrapRead.streamError(), 80) + "），当前内容未完成。",
                                "完成剩余回复正文");
                        return totalTokens;
                    }
                    if (wrapRead.isPrematureEof()) {
                        recordAssistantError(app, route, 502, round, "WRAP_EOF_PARTIAL", "wrap-up EOF without [DONE]");
                        emitIncompleteDone(sink, provenance, tableScopes, verifiedMetrics, who, publishedScope, totalTokens, app.id(), uid, executedSteps,
                                "STREAM_INTERRUPTED",
                                "收尾回复连接提前断开，当前内容未完成。",
                                "接收完整回复正文");
                        return totalTokens;
                    }
                    finalizeWithAutoContinue(app, route, wrapMsgs, mode, wrapMaxTokens, compat, cancelled,
                            answer, sink, provenance, tableScopes, verifiedMetrics, executedSteps, completedRoundUsages, who, publishedScope, totalTokens, uid, round, wrapRead.finishReason(), chatStartedMs);
                    return totalTokens;
                }
                if (wrapRead.streamError() != null) {
                    failReason = "STREAM_ERROR";
                    failDetail = "受控收尾时上游返回错误：" + cap(wrapRead.streamError(), 80);
                } else if (wrapRead.isPrematureEof()) {
                    failReason = "STREAM_INTERRUPTED";
                    failDetail = "受控收尾时连接提前中断";
                } else if (!wrapRead.thinking().isBlank() || priorThinkingLen > 0) {
                    failDetail = "模型连续仅输出思考过程（finish_reason="
                            + (wrapRead.finishReason().isEmpty() ? priorFinishReason : wrapRead.finishReason())
                            + "），未生成可展示正文";
                }
            } else {
                String errBody;
                try (InputStream in = wrapRes.body()) { errBody = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
                recordAssistantError(app, route, wrapRes.statusCode(), round, "WRAP_HTTP_" + wrapRes.statusCode(), errBody);
                failReason = "WRAP_HTTP_" + wrapRes.statusCode();
                failDetail = "受控收尾请求失败（HTTP " + wrapRes.statusCode() + "）";
            }
        } catch (Exception wrapEx) {
            if (cancelled.getAsBoolean()) return totalTokens;
            recordAssistantError(app, route, 502, round, "WRAP_EXCEPTION", String.valueOf(wrapEx.getMessage()));
            if (!answer.toString().isBlank()) {
                emitIncompleteDone(sink, provenance, tableScopes, verifiedMetrics, who, publishedScope, totalTokens, app.id(), uid, executedSteps,
                        "STREAM_INTERRUPTED",
                        "收尾回复在生成过程中中断，当前内容未完成。",
                        "完成剩余回复正文");
                return totalTokens;
            }
            failReason = "STREAM_INTERRUPTED";
            failDetail = "受控收尾时发生网络异常";
        }

        if (answer.toString().isBlank() && hasUsableVerifiedMetric(verifiedMetrics)) {
            emitVerifiedDirectAnswer(sink, provenance, tableScopes, verifiedMetrics, executedSteps, who, publishedScope,
                    totalTokens, app, route, mode, round, uid, answer, chatStartedMs);
            return totalTokens;
        }
        recordAssistantError(app, route, 200, round, failReason,
                "priorFinish=" + priorFinishReason + ", priorThinkingLen=" + priorThinkingLen
                        + ", steps=" + executedSteps.size()
                        + (wrapDiag.isEmpty() ? "" : ", wrap={" + wrapDiag + "}"));
        String uncompletedStep = reachedMaxRounds
                ? "在工具查询达到轮次上限后汇总最终结论"
                : "基于已查询到的数据生成最终结论";
        emitUnfinishedAfterTools(sink, provenance, tableScopes, verifiedMetrics, who, publishedScope, totalTokens, app.id(), uid, executedSteps,
                failReason, failDetail + "，当前内容未完成。", uncompletedStep, answer);
        return totalTokens;
    }

    /** 若回复因 max_tokens 截断或存在未闭合视觉块，自动无缝续写 1 次；续写后若仍不完整则明确标记 incomplete=true。 */
    private void finalizeWithAutoContinue(
            AppRow app, LlmRoute route, ArrayNode msgs, ResponseMode mode, int maxTokens,
            CompatFlags compat, BooleanSupplier cancelled, StringBuilder answer, Sink sink,
            List<Map<String, Object>> provenance, List<Map<String, Object>> tableScopes,
            List<ObjectNode> verifiedMetrics, List<ExecutedStep> executedSteps,
            List<RoundUsage> completedRoundUsages, CloudPolicy.Who who, boolean publishedScope,
            long totalTokens, String uid, int round, String finishReason, long chatStartedMs) throws Exception {
        boolean initialLength = "length".equalsIgnoreCase(finishReason);
        boolean initialUnclosed = hasUnclosedVisualBlock(answer.toString());
        if ((initialLength || initialUnclosed) && !cancelled.getAsBoolean()) {
            sink.emit("status", Json.obj().put("label", "内容较长，正在自动续写补全…"));
            int contMaxTokens = Math.max(maxTokens, mode == ResponseMode.REPORT ? MAX_TOKENS_REPORT : MAX_TOKENS_WRAPUP);
            ArrayNode contMsgs = msgs.deepCopy();
            contMsgs.addObject().put("role", "assistant").put("content", answer.toString());
            contMsgs.addObject().put("role", "user")
                    .put("content", "请紧接上文中断的位置直接继续输出剩余内容，保持 JSON 与 Markdown 语法完整并以 ::: 闭合，不要重复已输出的部分。");
            boolean contOk = false;
            boolean contProducedText = false;
            boolean contPrematureEof = false;
            String contFinish = "";
            String contStreamError = null;
            try {
                HttpResponse<InputStream> contRes = sendWithCompatRetry(app.workspaceId(), route, contMsgs, null, contMaxTokens, compat);
                if (contRes.statusCode() < 400) {
                    RoundReadResult contRead = readSseRound(contRes, cancelled, answer, sink, false);
                    totalTokens += contRead.tokens();
                    recordCompletedRound(completedRoundUsages, route, contRead);
                    contOk = true;
                    contProducedText = !contRead.text().isEmpty();
                    contFinish = contRead.finishReason();
                    contStreamError = contRead.streamError();
                    contPrematureEof = contRead.isPrematureEof();
                } else {
                    String errBody;
                    try (InputStream in = contRes.body()) { errBody = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
                    recordAssistantError(app, route, contRes.statusCode(), round, "CONT_HTTP_" + contRes.statusCode(), errBody);
                }
            } catch (Exception contEx) {
                log.warn("应用内 AI 助手自动续写失败（保留已生成正文并标记未完成）app={}: {}", app.id(), contEx.getMessage());
                recordAssistantError(app, route, 502, round, "CONT_EXCEPTION", String.valueOf(contEx.getMessage()));
            }
            if (cancelled.getAsBoolean()) return;
            boolean stillUnclosed = hasUnclosedVisualBlock(answer.toString());
            boolean stillLength = "length".equalsIgnoreCase(contFinish);
            boolean contFailed = !contOk || contStreamError != null || contPrematureEof
                    || (!contProducedText && (stillUnclosed || initialLength));
            if (stillUnclosed || stillLength || contFailed) {
                String reason = stillUnclosed ? "UNCLOSED_BLOCK"
                        : (contStreamError != null ? "STREAM_ERROR"
                        : (contPrematureEof ? "STREAM_INTERRUPTED" : "TRUNCATED"));
                String message = stillUnclosed
                        ? "报告或组件只生成了一半（结构未闭合），当前内容未完成，请点击「重试」使用原问题重新生成。"
                        : "回复因长度限制或续写中断只生成了一部分，当前内容未完成，请点击「重试」使用原问题重新生成。";
                String uncompletedStep = stillUnclosed ? "补全并闭合报告/组件内容" : "补全剩余回复内容";
                recordAssistantError(app, route, 200, round, reason,
                        "initialFinish=" + finishReason + ", contOk=" + contOk + ", contFinish=" + contFinish + ", stillUnclosed=" + stillUnclosed);
                emitIncompleteDone(sink, provenance, tableScopes, verifiedMetrics, who, publishedScope, totalTokens, app.id(), uid, executedSteps, reason, message, uncompletedStep);
                return;
            }
        }
        if (hasMalformedClosedReportBlock(answer.toString())) {
            recordAssistantError(app, route, 200, round, "MALFORMED_REPORT_BLOCK", "closed :::report block contains invalid JSON");
            emitIncompleteDone(sink, provenance, tableScopes, verifiedMetrics, who, publishedScope, totalTokens, app.id(), uid, executedSteps,
                    "MALFORMED_REPORT_BLOCK",
                    "报告块 JSON 格式异常，无法解析为完整报告，当前内容未完成，请点击「重试」使用原问题重新生成。",
                    "生成合法的 :::report JSON 结构");
            return;
        }
        boolean corrected = applyVerifiedNumberCheckIfNeeded(mode, answer, verifiedMetrics, sink);
        emitProvenanceAndDone(sink, provenance, tableScopes, verifiedMetrics, executedSteps, who, publishedScope, totalTokens, app.id(), uid,
                corrected, corrected ? answer.toString() : null);
        recordAssistantDone(app, route, uid, mode, round, executedSteps.size(), totalTokens, answer.length(), chatStartedMs);
    }

    /** 构造上游请求并在网关对 thinking / reasoning_effort / stream_options 返回 400/422 时逐级独立降级（避免剥离 reasoning_effort 时误关 include_usage）。 */
    private HttpResponse<InputStream> sendWithCompatRetry(String workspaceId, LlmRoute route, ArrayNode msgs,
                                                          ArrayNode tools, int maxTokens, CompatFlags compat)
            throws java.io.IOException, InterruptedException {
        ObjectNode payload = buildLlmPayload(route, msgs, tools, maxTokens, compat);
        HttpResponse<InputStream> res = upstream.send(route, "POST", "/chat/completions",
                Json.write(payload).getBytes(StandardCharsets.UTF_8));
        if ((res.statusCode() == 400 || res.statusCode() == 422) && !compat.disableFastThinking && payload.has("thinking")) {
            try (InputStream ignored = res.body()) { ignored.readAllBytes(); }
            compat.disableFastThinking = true;
            payload = buildLlmPayload(route, msgs, tools, maxTokens, compat);
            res = upstream.send(route, "POST", "/chat/completions",
                    Json.write(payload).getBytes(StandardCharsets.UTF_8));
        }
        if ((res.statusCode() == 400 || res.statusCode() == 422) && !compat.disableReasoningEffort && payload.has("reasoning_effort")) {
            try (InputStream ignored = res.body()) { ignored.readAllBytes(); }
            compat.disableFastThinking = true;
            compat.disableReasoningEffort = true;
            payload = buildLlmPayload(route, msgs, tools, maxTokens, compat);
            res = upstream.send(route, "POST", "/chat/completions",
                    Json.write(payload).getBytes(StandardCharsets.UTF_8));
        }
        if ((res.statusCode() == 400 || res.statusCode() == 422) && !compat.disableStreamOptions && payload.has("stream_options")) {
            try (InputStream ignored = res.body()) { ignored.readAllBytes(); }
            compat.disableStreamOptions = true;
            payload = buildLlmPayload(route, msgs, tools, maxTokens, compat);
            res = upstream.send(route, "POST", "/chat/completions",
                    Json.write(payload).getBytes(StandardCharsets.UTF_8));
        }
        return res;
    }

    private static ObjectNode buildLlmPayload(LlmRoute route, ArrayNode msgs, ArrayNode tools, int maxTokens, CompatFlags compat) {
        ObjectNode payload = Json.obj();
        payload.put("model", route.model());
        payload.put("stream", true);
        payload.put("max_tokens", maxTokens);
        if (!compat.disableFastThinking) {
            boolean usedThinking = applyFastMode(payload, route);
            if (!usedThinking && compat.disableReasoningEffort) payload.remove("reasoning_effort");
        } else if (!compat.disableReasoningEffort) {
            payload.put("reasoning_effort", "low");
        }
        if (!compat.disableStreamOptions) {
            payload.putObject("stream_options").put("include_usage", true);
        }
        payload.set("messages", msgs.deepCopy());
        if (tools != null && !tools.isEmpty()) payload.set("tools", tools);
        return payload;
    }

    private RoundReadResult readSseRound(HttpResponse<InputStream> res, BooleanSupplier cancelled,
                                         StringBuilder answer, Sink sink, boolean allowToolsInRound) throws Exception {
        ArrayNode toolCalls = Json.M.createArrayNode();
        StringBuilder roundText = new StringBuilder();
        StringBuilder roundThinking = new StringBuilder();
        boolean emittedThinkStatus = false;
        boolean emittedNonWs = !answer.toString().isBlank();
        String finishReason = "";
        long tokens = 0;
        long completionTokens = 0;
        long reasoningTokens = 0;
        JsonNode usageNode = null;
        Set<String> seenDeltaKeys = new TreeSet<>();
        String streamError = null;
        boolean sawDone = false;
        boolean sawAnySseData = false;
        StringBuilder nonSseBody = new StringBuilder();
        try (InputStream in = res.body()) {
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                if (cancelled.getAsBoolean()) break;
                String trimmed = line.trim();
                if (!trimmed.startsWith("data:")) {
                    if (!sawAnySseData && !trimmed.isEmpty() && !trimmed.startsWith(":") && !trimmed.startsWith("event:") && nonSseBody.length() < 4096) {
                        nonSseBody.append(trimmed);
                    }
                    continue;
                }
                sawAnySseData = true;
                String data = trimmed.substring(5).trim();
                if ("[DONE]".equals(data)) {
                    sawDone = true;
                    break;
                }
                if (data.isEmpty()) continue;
                JsonNode n;
                try { n = Json.M.readTree(data); } catch (Exception e) { continue; }
                JsonNode errNode = n.get("error");
                if (errNode != null && !errNode.isNull()) {
                    streamError = errNode.isTextual() ? errNode.asText() : errNode.path("message").asText(errNode.toString());
                    break;
                }
                JsonNode u = com.tcl.csot.zhiye.service.llm.UsageService.findUsage(n);
                if (u != null && u.isObject()) {
                    usageNode = u;
                    long pt = u.path("prompt_tokens").asLong(u.path("input_tokens").asLong(0));
                    long ct = u.path("completion_tokens").asLong(u.path("output_tokens").asLong(0));
                    long tt = u.path("total_tokens").asLong(pt + ct);
                    completionTokens = Math.max(completionTokens, ct);
                    tokens = Math.max(tokens, Math.max(tt, pt + ct));
                    long rt = u.path("completion_tokens_details").path("reasoning_tokens").asLong(0);
                    if (rt == 0) rt = u.path("reasoning_tokens").asLong(0);
                    reasoningTokens = Math.max(reasoningTokens, rt);
                }
                JsonNode choice0 = n.path("choices").path(0);
                String fr = choice0.path("finish_reason").asText("");
                if (!fr.isEmpty() && !"null".equals(fr)) finishReason = fr;
                JsonNode delta = choice0.path("delta");
                if (delta != null && delta.isObject() && seenDeltaKeys.size() < 24) {
                    var fnIt = delta.fieldNames();
                    while (fnIt.hasNext() && seenDeltaKeys.size() < 24) {
                        String fk = fnIt.next();
                        JsonNode fv = delta.get(fk);
                        if (fv != null && !fv.isNull()) seenDeltaKeys.add(fk);
                    }
                }
                if (allowToolsInRound) {
                    JsonNode tc = delta.get("tool_calls");
                    if (tc != null && tc.isArray() && !tc.isEmpty()) mergeToolCalls(toolCalls, tc);
                }
                String thinkChunk = extractDeltaThinking(delta);
                if (!thinkChunk.isEmpty()) {
                    roundThinking.append(thinkChunk);
                    if (!emittedThinkStatus && !emittedNonWs) {
                        emittedThinkStatus = true;
                        sink.emit("status", Json.obj().put("label", "正在整理回复…"));
                    }
                }
                String textChunk = extractDeltaText(delta.get("content"));
                if (!textChunk.isEmpty()) {
                    roundText.append(textChunk);
                    if (toolCalls.isEmpty()) {
                        if (!emittedNonWs) {
                            String stripped = textChunk.stripLeading();
                            if (!stripped.isEmpty()) {
                                emittedNonWs = true;
                                answer.append(stripped);
                                sink.emit("delta", Json.obj().put("text", stripped));
                            }
                        } else {
                            answer.append(textChunk);
                            sink.emit("delta", Json.obj().put("text", textChunk));
                        }
                    }
                }
            }
        }
        // 兼容部分代理/网关在 stream=true 时仍返回 HTTP 200 JSON（错误体或非流式 completion）
        if (!sawAnySseData && nonSseBody.length() > 0 && nonSseBody.charAt(0) == '{') {
            try {
                JsonNode n = Json.M.readTree(nonSseBody.toString());
                JsonNode errNode = n.get("error");
                if (errNode != null && !errNode.isNull()) {
                    streamError = errNode.isTextual() ? errNode.asText() : errNode.path("message").asText(errNode.toString());
                } else {
                    JsonNode u = com.tcl.csot.zhiye.service.llm.UsageService.findUsage(n);
                    if (u != null && u.isObject()) {
                        usageNode = u;
                        long pt = u.path("prompt_tokens").asLong(u.path("input_tokens").asLong(0));
                        long ct = u.path("completion_tokens").asLong(u.path("output_tokens").asLong(0));
                        long tt = u.path("total_tokens").asLong(pt + ct);
                        completionTokens = Math.max(completionTokens, ct);
                        tokens = Math.max(tokens, Math.max(tt, pt + ct));
                    }
                    JsonNode choice0 = n.path("choices").path(0);
                    String fr = choice0.path("finish_reason").asText("");
                    if (!fr.isEmpty() && !"null".equals(fr)) finishReason = fr;
                    JsonNode msg = choice0.path("message");
                    if (msg.isObject()) {
                        sawDone = true;
                        if (allowToolsInRound && msg.has("tool_calls") && msg.get("tool_calls").isArray()) {
                            mergeToolCalls(toolCalls, msg.get("tool_calls"));
                        }
                        String th = extractDeltaThinking(msg);
                        if (!th.isEmpty()) roundThinking.append(th);
                        String tx = extractDeltaText(msg.get("content"));
                        if (!tx.isEmpty()) {
                            roundText.append(tx);
                            if (toolCalls.isEmpty()) {
                                String out = emittedNonWs ? tx : tx.stripLeading();
                                if (!out.isEmpty()) {
                                    answer.append(out);
                                    sink.emit("delta", Json.obj().put("text", out));
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) { }
        }
        return new RoundReadResult(toolCalls, roundText.toString(), roundThinking.toString(),
                finishReason, tokens, completionTokens, reasoningTokens, usageNode, String.join(",", seenDeltaKeys),
                streamError, sawDone, sawAnySseData);
    }

    /** 兼容纯字符串与 OpenAI multipart 数组/对象格式的 delta.content。 */
    static String extractDeltaText(JsonNode node) {
        if (node == null || node.isNull()) return "";
        if (node.isTextual()) return node.asText();
        if (node.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode part : node) {
                if (part == null || part.isNull()) continue;
                if (part.isTextual()) {
                    sb.append(part.asText());
                } else if (part.isObject()) {
                    String type = part.path("type").asText("");
                    if (type.isEmpty() || "text".equals(type) || "output_text".equals(type)) {
                        String t = part.path("text").asText("");
                        if (t.isEmpty() && part.path("content").isTextual()) t = part.path("content").asText("");
                        sb.append(t);
                    }
                }
            }
            return sb.toString();
        }
        if (node.isObject()) {
            return node.path("text").asText("");
        }
        return "";
    }

    /** 兼容 reasoning_content / reasoning / thinking / reasoning_text / reasoning_details 五种推理字段命名（含 Bifrost/vLLM/DeepSeek 路由）。 */
    static String extractDeltaThinking(JsonNode delta) {
        if (delta == null || !delta.isObject()) return "";
        for (String key : List.of("reasoning_content", "reasoning", "thinking", "reasoning_text")) {
            String v = extractDeltaText(delta.get(key));
            if (!v.isEmpty()) return v;
        }
        JsonNode details = delta.get("reasoning_details");
        if (details != null && details.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode item : details) {
                if (item == null || item.isNull()) continue;
                if (item.isTextual()) sb.append(item.asText());
                else if (item.isObject()) {
                    String t = item.path("text").asText("");
                    if (t.isEmpty()) t = item.path("summary").asText("");
                    if (t.isEmpty()) t = item.path("content").asText("");
                    sb.append(t);
                }
            }
            return sb.toString();
        }
        return "";
    }

    /** 检测回复中是否遗留未闭合的 :::kpi / :::chart / :::table / :::callout / :::report / :::next 语义块。 */
    public static boolean hasUnclosedVisualBlock(String text) {
        if (text == null || text.isEmpty()) return false;
        String norm = text.replace("\r\n", "\n");
        var open = BLOCK_OPEN_RE.matcher(norm);
        var close = BLOCK_CLOSE_RE.matcher(norm);
        int pos = 0;
        while (open.find(pos)) {
            int afterOpen = open.end();
            if (!close.find(afterOpen)) return true;
            int closeStart = close.start();
            int nextOpen = open.find(afterOpen) ? open.start() : -1;
            if (nextOpen >= 0 && nextOpen < closeStart) return true;
            pos = close.end();
        }
        return false;
    }

    /** 校验已闭合的 :::report 块内 JSON 是否可解析且为含有效正文的对象，防止畸形 JSON 块被标记为 incomplete=false。 */
    public static boolean hasMalformedClosedReportBlock(String text) {
        if (text == null || text.isEmpty()) return false;
        String norm = text.replace("\r\n", "\n");
        var open = BLOCK_OPEN_RE.matcher(norm);
        var close = BLOCK_CLOSE_RE.matcher(norm);
        int pos = 0;
        while (open.find(pos)) {
            String blockType = open.group(1);
            int afterOpen = open.end();
            if (!close.find(afterOpen)) return false; // 未闭合块由 hasUnclosedVisualBlock 负责
            int closeStart = close.start();
            int nextOpen = open.find(afterOpen) ? open.start() : -1;
            if (nextOpen >= 0 && nextOpen < closeStart) return false;
            if ("report".equals(blockType)) {
                String body = norm.substring(afterOpen, closeStart).trim();
                String cleaned = body.replaceFirst("^```(?:json)?\\s*", "").replaceFirst("```\\s*$", "").trim();
                if (cleaned.isEmpty()) return true;
                JsonNode parsed = tryParseLooseJson(cleaned);
                if (parsed == null || !parsed.isObject()) {
                    return true;
                }
                String md = parsed.path("markdown").asText("").trim();
                String content = parsed.path("content").asText("").trim();
                if (md.isEmpty() && content.isEmpty()) {
                    return true;
                }
            }
            pos = close.end();
        }
        return false;
    }

    private static JsonNode tryParseLooseJson(String cleaned) {
        if (cleaned == null || cleaned.isEmpty()) return null;
        try {
            return Json.M.readTree(cleaned);
        } catch (Exception ignored) {
            int start = cleaned.indexOf('{');
            int end = cleaned.lastIndexOf('}');
            if (start >= 0 && end > start) {
                try {
                    return Json.M.readTree(cleaned.substring(start, end + 1));
                } catch (Exception ignored2) {
                    return null;
                }
            }
            return null;
        }
    }

    private void recordAssistantError(AppRow app, LlmRoute route, int status, int round, String reason, String detail) {
        if (platformLogs == null || app == null) return;
        try {
            platformLogs.error("app_assistant", "ASSISTANT_STREAM_ERROR", app.workspaceId(), null, app.id(), null,
                    status, null, "应用助手分析失败：" + reason + "（round=" + round + "）",
                    LlmDiagnostics.scrubErrorBody(detail, 2000),
                    Map.of("model", route == null ? "" : String.valueOf(route.model()),
                            "provider", route == null ? "" : String.valueOf(route.provider()),
                            "round", round));
        } catch (Exception ignored) {}
    }

    /** 轻量非 PII 成功埋点：补齐应用助手成功路径可观测性（不记录用户提问或回答正文）。 */
    private void recordAssistantDone(AppRow app, LlmRoute route, String uid, ResponseMode mode,
                                     int round, int stepsCount, long totalTokens, int charLen, long startedMs) {
        if (platformLogs == null || app == null) return;
        try {
            int durMs = (int) Math.max(0L, Math.min(Integer.MAX_VALUE, System.currentTimeMillis() - startedMs));
            int roundsUsed = round + 1;
            String summary = "应用助手完成（mode=" + mode.name() + ", rounds=" + roundsUsed
                    + ", steps=" + stepsCount + ", chars=" + charLen + "）";
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("mode", mode.name());
            meta.put("rounds", roundsUsed);
            meta.put("stepsCount", stepsCount);
            meta.put("tokens", totalTokens);
            meta.put("charLen", charLen);
            meta.put("model", route == null ? "" : String.valueOf(route.model()));
            meta.put("provider", route == null ? "" : String.valueOf(route.provider()));
            platformLogs.record("app_assistant", "INFO", "ASSISTANT_CHAT_DONE",
                    app.workspaceId(), uid, app.id(), null, true, 200, durMs, summary, null, meta);
        } catch (Exception ignored) {}
    }

    private boolean applyVerifiedNumberCheckIfNeeded(ResponseMode mode, StringBuilder answer,
                                                     List<ObjectNode> verifiedMetrics, Sink sink) throws Exception {
        if (mode != ResponseMode.DIRECT_LOOKUP || verifiedMetrics == null || verifiedMetrics.isEmpty()) return false;
        String original = answer.toString();
        String canonical = reconcileProseWithVerifiedMetric(original, verifiedMetrics);
        if (canonical == null || canonical.isBlank() || canonical.equals(original)) return false;
        answer.setLength(0);
        answer.append(canonical);
        sink.emit("reset_delta", Json.obj());
        sink.emit("delta", Json.obj().put("text", canonical));
        return true;
    }

    private void emitProvenanceAndDone(Sink sink, List<Map<String, Object>> provenance,
                                       List<Map<String, Object>> tableScopes,
                                       List<ObjectNode> verifiedMetrics,
                                       List<ExecutedStep> executedSteps,
                                       CloudPolicy.Who who, boolean publishedScope,
                                       long totalTokens, String appId, String uid,
                                       boolean verifiedCorrected, String canonicalContent) throws Exception {
        emitProvenance(sink, provenance, tableScopes, verifiedMetrics, executedSteps, who, publishedScope, totalTokens, appId, uid);
        ObjectNode done = Json.obj().put("tokens", totalTokens);
        ArrayNode vmArr = done.putArray("verifiedMetrics");
        boolean hasVerified = false;
        if (verifiedMetrics != null) {
            synchronized (verifiedMetrics) {
                hasVerified = !verifiedMetrics.isEmpty();
                for (ObjectNode vm : verifiedMetrics) vmArr.add(vm);
                if (hasVerified) {
                    ObjectNode latest = verifiedMetrics.get(verifiedMetrics.size() - 1);
                    if (latest.has("value") && !latest.get("value").isNull()) {
                        done.set("verifiedValue", latest.get("value"));
                    }
                }
            }
        }
        done.put("expectedVerifiedMetric", hasVerified);
        if (verifiedCorrected && canonicalContent != null && !canonicalContent.isBlank()) {
            done.put("verifiedCorrected", true);
            done.put("canonicalContent", canonicalContent);
        }
        sink.emit("done", done);
    }

    private void emitIncompleteDone(Sink sink, List<Map<String, Object>> provenance,
                                    List<Map<String, Object>> tableScopes,
                                    List<ObjectNode> verifiedMetrics,
                                    CloudPolicy.Who who, boolean publishedScope,
                                    long totalTokens, String appId, String uid,
                                    List<ExecutedStep> executedSteps, String reason,
                                    String message, String uncompletedStep) throws Exception {
        emitProvenance(sink, provenance, tableScopes, verifiedMetrics, executedSteps, who, publishedScope, totalTokens, appId, uid);
        ObjectNode done = Json.obj()
                .put("tokens", totalTokens)
                .put("incomplete", true)
                .put("reason", reason)
                .put("message", message)
                .put("uncompletedStep", uncompletedStep)
                .put("retryable", true);
        ArrayNode cs = done.putArray("completedSteps");
        for (ExecutedStep s : executedSteps) {
            if (s.ok()) cs.add(s.displayText());
        }
        ArrayNode vmArr = done.putArray("verifiedMetrics");
        boolean hasVerified = false;
        if (verifiedMetrics != null) {
            synchronized (verifiedMetrics) {
                hasVerified = !verifiedMetrics.isEmpty();
                for (ObjectNode vm : verifiedMetrics) vmArr.add(vm);
            }
        }
        done.put("expectedVerifiedMetric", hasVerified);
        sink.emit("done", done);
    }

    static String resolveEffectiveVisitorLogin(CloudPolicy.Who who, String origin) {
        if (who == null || who.anonymous()) return null;
        String ln = who.loginName() == null ? "" : who.loginName().trim();
        if (ln.isEmpty()) return null;
        String lower = ln.toLowerCase(Locale.ROOT);
        if ("anon".equals(lower)
                || "member".equals(lower)
                || "preview-member".equals(lower)
                || lower.startsWith("preview:")
                || lower.startsWith("preview-")) {
            return null;
        }
        if ("author".equals(lower) && (!"site_assistant".equals(origin) || "author".equals(who.userId()))) {
            return null;
        }
        return ln;
    }

    private static boolean hasUsableVerifiedMetric(List<ObjectNode> verifiedMetrics) {
        if (verifiedMetrics == null) return false;
        synchronized (verifiedMetrics) {
            if (verifiedMetrics.isEmpty()) return false;
            for (int i = verifiedMetrics.size() - 1; i >= 0; i--) {
                ObjectNode vm = verifiedMetrics.get(i);
                if (vm == null) continue;
                if ((vm.has("value") && !vm.get("value").isNull())
                        || (vm.has("groups") && vm.get("groups").isArray() && !vm.get("groups").isEmpty())
                        || vm.has("matchedRows")) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * 当工具已产出服务端核验指标但模型正文为空时，直接基于核验结果合成简洁权威结论（主数值 + 时间范围/筛选口径 + 数据来源 + 截断提示）。
     */
    public static String buildVerifiedDirectAnswer(List<ObjectNode> verifiedMetrics, List<Map<String, Object>> provenance) {
        ObjectNode target = null;
        if (verifiedMetrics != null) {
            synchronized (verifiedMetrics) {
                for (int i = verifiedMetrics.size() - 1; i >= 0; i--) {
                    ObjectNode vm = verifiedMetrics.get(i);
                    if (vm != null && vm.has("value") && !vm.get("value").isNull()) {
                        target = vm;
                        break;
                    }
                }
                if (target == null && !verifiedMetrics.isEmpty()) {
                    target = verifiedMetrics.get(verifiedMetrics.size() - 1);
                }
            }
        }
        if (target == null) return "已完成数据核验。";

        String op = target.path("aggregationOp").asText("count").trim();
        String label = target.path("label").asText("匹配记录数").trim();
        String unit = target.path("unit").asText("").trim();
        JsonNode valNode = target.get("value");
        boolean hasVal = valNode != null && !valNode.isNull();
        String valText = hasVal ? formatVerifiedValue(valNode) : "—";

        StringBuilder sb = new StringBuilder();
        if ("count".equals(op)) {
            String u = unit.isEmpty() ? "条" : unit;
            if ("匹配记录数".equals(label) || "count".equalsIgnoreCase(label)) {
                sb.append("共 **").append(valText).append("** ").append(u);
            } else {
                sb.append(label).append("为 **").append(valText).append("** ").append(u);
            }
        } else if (hasVal) {
            String opLabel = switch (op) {
                case "avg" -> "均值";
                case "sum" -> "合计";
                case "min" -> "最小值";
                case "max" -> "最大值";
                case "distinct_count" -> "去重数";
                default -> "结果";
            };
            sb.append(label).append("（").append(opLabel).append("）为 **").append(valText).append("**");
            if (!unit.isEmpty()) sb.append(" ").append(unit);
        } else {
            sb.append(label).append("已完成分组核验（命中 ").append(target.path("matchedRows").asLong(0L)).append(" 行）");
        }

        List<String> meta = new ArrayList<>();
        String dateScope = target.path("dateScope").asText("").trim();
        if (!dateScope.isEmpty()) {
            meta.add("时间范围：" + dateScope);
        }
        String filterSummary = target.path("filterSummary").asText("").trim();
        if (!filterSummary.isEmpty() && !"全量".equals(filterSummary)) {
            meta.add("口径：" + filterSummary);
        }
        String table = target.path("table").asText("").trim();
        if (table.isEmpty() && provenance != null) {
            synchronized (provenance) {
                for (int i = provenance.size() - 1; i >= 0; i--) {
                    Map<String, Object> p = provenance.get(i);
                    String k = p == null ? "" : String.valueOf(p.getOrDefault("kind", ""));
                    if (!"repo_snapshot".equals(k) && !"page".equals(k) && p != null && p.get("name") != null) {
                        table = String.valueOf(p.get("name")).trim();
                        break;
                    }
                }
            }
        }
        if (!table.isEmpty()) {
            meta.add("来源：" + table);
        }
        if (!meta.isEmpty()) {
            sb.append("（").append(String.join("；", meta)).append("）");
        }

        if ("non_blank_field_count".equals(target.path("countMode").asText("")) && target.has("nonBlankCount")) {
            long expected = target.path("matchedRows").asLong(0L);
            long nbc = target.path("nonBlankCount").asLong(0L);
            String nbf = target.path("nonBlankField").asText("").trim();
            if (nbc != expected) {
                sb.append("；其中字段").append(nbf.isEmpty() ? "" : " `" + nbf + "`")
                        .append(" 非空计数为 ").append(nbc).append(" ").append(unit.isEmpty() ? "条" : unit);
            }
        }

        JsonNode groups = target.path("groups");
        if (groups.isArray() && !groups.isEmpty()) {
            List<String> gp = new ArrayList<>();
            String gu = unit.isEmpty() ? ("count".equals(op) ? "条" : "") : unit;
            for (int i = 0; i < Math.min(8, groups.size()); i++) {
                JsonNode g = groups.get(i);
                gp.add(g.path("key").asText("") + " " + g.path("value").asText("0") + (gu.isEmpty() ? "" : " " + gu));
            }
            sb.append("；分组明细：").append(String.join("、", gp));
        }

        sb.append("。");
        if (target.path("partial").asBoolean(false)) {
            String note = target.path("coverageNote").asText("").trim();
            if (note.isEmpty()) {
                String clause = buildCompactPartialClause(target);
                note = clause.replaceFirst("^（", "").replaceFirst("）$", "");
            }
            sb.append("\n\n⚠ ").append(note);
        }
        return sb.toString();
    }

    private static String formatVerifiedValue(JsonNode valNode) {
        if (valNode == null || valNode.isNull()) return "—";
        if (valNode.isIntegralNumber()) return String.valueOf(valNode.longValue());
        if (valNode.isNumber()) {
            BigDecimal bd = valNode.decimalValue().stripTrailingZeros();
            return bd.scale() <= 0 ? bd.toPlainString() : bd.toPlainString();
        }
        return valNode.asText("");
    }

    private void emitVerifiedDirectAnswer(Sink sink, List<Map<String, Object>> provenance,
                                          List<Map<String, Object>> tableScopes,
                                          List<ObjectNode> verifiedMetrics,
                                          List<ExecutedStep> executedSteps,
                                          CloudPolicy.Who who, boolean publishedScope,
                                          long totalTokens, AppRow app, LlmRoute route, ResponseMode mode,
                                          int round, String uid, StringBuilder answer, long chatStartedMs) throws Exception {
        String synthesized = buildVerifiedDirectAnswer(verifiedMetrics, provenance);
        answer.setLength(0);
        answer.append(synthesized);
        sink.emit("reset_delta", Json.obj());
        sink.emit("delta", Json.obj().put("text", synthesized));
        emitProvenance(sink, provenance, tableScopes, verifiedMetrics, executedSteps, who, publishedScope, totalTokens, app.id(), uid);
        ObjectNode done = Json.obj()
                .put("tokens", totalTokens)
                .put("incomplete", false)
                .put("verifiedDriven", true)
                .put("canonicalContent", synthesized);
        ArrayNode vmArr = done.putArray("verifiedMetrics");
        if (verifiedMetrics != null) {
            synchronized (verifiedMetrics) {
                for (ObjectNode vm : verifiedMetrics) vmArr.add(vm);
                if (!verifiedMetrics.isEmpty()) {
                    ObjectNode latest = verifiedMetrics.get(verifiedMetrics.size() - 1);
                    if (latest.has("value") && !latest.get("value").isNull()) {
                        done.set("verifiedValue", latest.get("value"));
                    }
                }
            }
        }
        done.put("expectedVerifiedMetric", vmArr.size() > 0);
        sink.emit("done", done);
        recordAssistantDone(app, route, uid, mode, round, executedSteps.size(), totalTokens, answer.length(), chatStartedMs);
    }

    private void emitUnfinishedAfterTools(Sink sink, List<Map<String, Object>> provenance,
                                          List<Map<String, Object>> tableScopes,
                                          List<ObjectNode> verifiedMetrics,
                                          CloudPolicy.Who who, boolean publishedScope,
                                          long totalTokens, String appId, String uid,
                                          List<ExecutedStep> executedSteps, String reason,
                                          String message, String uncompletedStep,
                                          StringBuilder answer) throws Exception {
        if (answer.toString().isBlank()) {
            StringBuilder md = new StringBuilder();
            md.append("已执行数据查询，但暂时未能可靠生成最终结论。\n\n");
            md.append("**已查到哪一步**\n");
            for (ExecutedStep s : executedSteps) {
                md.append("- ").append(s.ok() ? "✓ " : "✗ ").append(s.displayText()).append('\n');
            }
            md.append("\n**未完成的步骤**\n");
            md.append("- ").append(uncompletedStep).append("（").append(message.replaceFirst("，当前内容未完成。$", "")).append("）\n\n");
            md.append("请点击下方「重试」使用原问题重新生成。");
            String text = md.toString();
            answer.setLength(0);
            answer.append(text);
            sink.emit("delta", Json.obj().put("text", text));
        }
        emitIncompleteDone(sink, provenance, tableScopes, verifiedMetrics, who, publishedScope, totalTokens, appId, uid, executedSteps, reason, message, uncompletedStep);
    }

    private void emitProvenance(Sink sink, List<Map<String, Object>> provenance,
                                List<Map<String, Object>> tableScopes,
                                List<ObjectNode> verifiedMetrics,
                                List<ExecutedStep> executedSteps,
                                CloudPolicy.Who who, boolean publishedScope,
                                long totalTokens, String appId, String uid) throws Exception {
        usage.after(appId, uid, "ai", totalTokens);
        List<Map<String, Object>> deduped = dedupProvenance(provenance);
        boolean hasExternalCredentialSource = deduped.stream().anyMatch(s -> {
            Object ai = s.get("authIdentity");
            return "connector".equals(ai) || "app_credential".equals(ai) || "workspace_owner".equals(ai);
        });
        String cloudLabel = resolveCloudAuthLabel(who, publishedScope);
        String scope = hasExternalCredentialSource
                ? "云表：" + cloudLabel + "；外部源按各自凭据（见逐源标签）"
                : cloudLabel;
        ObjectNode prov = Json.obj();
        prov.put("visitorScope", scope);
        if (who != null && !who.anonymous() && who.roles() != null && !who.roles().isEmpty()) {
            ArrayNode rolesArr = prov.putArray("visitorRoles");
            for (String r : who.roles()) rolesArr.add(r);
        }
        prov.set("sources", Json.M.valueToTree(deduped));
        if (tableScopes != null && !tableScopes.isEmpty()) {
            prov.set("tableScopes", Json.M.valueToTree(tableScopes));
        }
        if (executedSteps != null && !executedSteps.isEmpty()) {
            ArrayNode stepsArr = prov.putArray("steps");
            synchronized (executedSteps) {
                for (ExecutedStep s : executedSteps) {
                    stepsArr.addObject()
                            .put("label", s.label())
                            .put("detail", s.detail() == null ? "" : s.detail())
                            .put("ok", s.ok());
                }
            }
        }
        if (verifiedMetrics != null && !verifiedMetrics.isEmpty()) {
            ArrayNode vmArr = prov.putArray("verifiedMetrics");
            synchronized (verifiedMetrics) {
                for (ObjectNode vm : verifiedMetrics) vmArr.add(vm);
            }
        }
        sink.emit("provenance", prov);
    }

    private record ToolExecResult(String output, String summary, boolean ok, ObjectNode verifiedMetric) {
        ToolExecResult(String output, String summary) {
            this(output, summary, true, null);
        }
        ToolExecResult(String output, String summary, boolean ok) {
            this(output, summary, ok, null);
        }
    }

    private ToolExecResult execTool(AppRow app, AppAssistantConfigService.AppConfig cfg,
                                    CloudPolicy.Who who, String visitorLogin, String origin,
                                    boolean cloudOn, List<DataSourceService.Source> boundSources,
                                    List<Map<String, Object>> wsBitables, List<String> allowedMcpKeys,
                                    AssistantDataAggregator aggregator, List<Map<String, Object>> provenance,
                                    String name, String argsJson) {
        try {
            boolean publishedScope = "site_assistant".equals(origin);
            JsonNode args = argsJson == null || argsJson.isBlank() ? Json.obj() : Json.read(argsJson);
            return switch (name) {
                case "cloud_list_tables" -> {
                    if (!cloudOn) yield new ToolExecResult("当前应用未启用云服务数据库。", "云表未启用", false);
                    CloudPolicy.Who effectiveWho = who == null ? CloudPolicy.Who.ANON : who;
                    var tables = filterReadableTables(app.id(), cloud.tables(app.id(), publishedScope), effectiveWho, publishedScope);
                    String authLabel = resolveCloudAuthLabel(effectiveWho, publishedScope);
                    provenance.add(buildProvenanceSource("云表结构目录", "cloud", tables.size(),
                            tables.size(), tables.size(), false,
                            authLabel + " · 可访问表结构", "visitor", authLabel));
                    yield new ToolExecResult(Json.write(tables), "共 " + tables.size() + " 张可访问云表");
                }
                case "cloud_query" -> {
                    if (!cloudOn) yield new ToolExecResult("当前应用未启用云服务数据库。", "云表未启用", false);
                    String table = args.path("table").asText("").trim();
                    if (table.isEmpty()) yield new ToolExecResult("缺少 table 参数", "参数缺失", false);
                    int requestedLimit = Math.max(1, Math.min(5000, args.path("limit").asInt(500)));
                    int startOffset = Math.max(0, args.path("offset").asInt(0));
                    Map<String, String> baseQuery = new LinkedHashMap<>();
                    if (args.has("order") && !args.path("order").asText("").isBlank()) {
                        baseQuery.put("order", args.path("order").asText(""));
                    }
                    JsonNode where = args.get("where");
                    if (where != null && where.isObject()) {
                        var it = where.fields();
                        while (it.hasNext()) {
                            var e = it.next();
                            baseQuery.put(e.getKey(), serializeWhereValue(e.getValue()));
                        }
                    }
                    CloudService.Cloud c = publishedScope ? cloud.forPublishedSite(app.id()) : cloud.forSite(app.id());
                    CloudPolicy.Who effectiveWho = who == null ? CloudPolicy.Who.ANON : who;

                    List<Map<String, Object>> collected = new ArrayList<>();
                    int srcTotal = 0;
                    int curOffset = startOffset;
                    for (int page = 0; page < 10 && collected.size() < requestedLimit; page++) {
                        int pageLimit = Math.min(500, requestedLimit - collected.size());
                        Map<String, String> q = new LinkedHashMap<>(baseQuery);
                        q.put("limit", String.valueOf(pageLimit));
                        if (curOffset > 0) q.put("offset", String.valueOf(curOffset));
                        Map<String, Object> res = cloud.listWithCap(c, table, q, effectiveWho, 5000);
                        if (res == null || res.isEmpty()) {
                            // 兼容仅 stub 了 cloud.list(...) 的历史单测 mock（真实 CloudService 始终返回含 rows/total 的 Map）
                            res = cloud.list(c, table, q, effectiveWho);
                        }
                        JsonNode tree = Json.M.valueToTree(res);
                        List<Map<String, Object>> pageRows = extractListRows(tree);
                        if (page == 0) {
                            srcTotal = tree.has("total") ? tree.path("total").asInt(pageRows.size()) : pageRows.size();
                        } else if (tree.has("total")) {
                            srcTotal = Math.max(srcTotal, tree.path("total").asInt(srcTotal));
                        }
                        if (pageRows.isEmpty()) break;
                        collected.addAll(pageRows);
                        curOffset += pageRows.size();
                        if (curOffset >= srcTotal) break;
                    }
                    if (collected.size() > requestedLimit) {
                        collected = new ArrayList<>(collected.subList(0, requestedLimit));
                    }
                    srcTotal = Math.max(srcTotal, collected.size());

                    ObjectNode stored = aggregator.storeTableRows("云表:" + table, collected, srcTotal);
                    int rc = stored.path("rowCount").asInt(0);
                    boolean truncated = srcTotal > rc;
                    stored.put("sourceTotal", srcTotal);
                    stored.put("sourceTotalRows", srcTotal);
                    stored.put("returnedRows", rc);
                    stored.put("truncated", truncated);
                    stored.put("partial", truncated);
                    if (truncated) {
                        stored.put("coverageNote", "仅获取 " + rc + " / 共 " + srcTotal + " 行，以下统计仅覆盖已返回的部分数据，不可当成全量结论");
                    }
                    if (startOffset > 0) stored.put("offset", startOffset);

                    String cloudAuthLabel = resolveCloudAuthLabel(effectiveWho, publishedScope);
                    provenance.add(buildProvenanceSource("云表 `" + table + "`", "cloud", rc,
                            srcTotal, rc, truncated,
                            truncated ? cloudAuthLabel + " · 只读查询（已拉取 " + rc + "/" + srcTotal + " 行，部分数据）"
                                    : cloudAuthLabel + " · 只读查询",
                            "visitor", cloudAuthLabel));
                    yield new ToolExecResult(Json.write(stored),
                            truncated ? "读取 " + rc + "/" + srcTotal + " 行（部分）" : "读取 " + rc + " 行");
                }
                case "cloud_aggregate" -> {
                    if (!cloudOn) yield new ToolExecResult("当前应用未启用云服务数据库。", "云表未启用", false);
                    String table = args.path("table").asText("").trim();
                    if (table.isEmpty()) yield new ToolExecResult("缺少 table 参数", "参数缺失", false);
                    CloudService.Cloud c = publishedScope ? cloud.forPublishedSite(app.id()) : cloud.forSite(app.id());
                    CloudPolicy.Who effectiveWho = who == null ? CloudPolicy.Who.ANON : who;
                    ObjectNode normalizedSpec = normalizeCloudAggregateSpec(args.get("spec") != null ? args.get("spec") : args);
                    var rows = cloud.aggregate(c, table, normalizedSpec, effectiveWho);
                    int totalGroups = rows.size();
                    ObjectNode stored = aggregator.storeTableRows("云表聚合:" + table, rows, totalGroups);
                    boolean sliced = totalGroups > MAX_CLOUD_AGG_ROWS;
                    var outRows = sliced ? rows.subList(0, MAX_CLOUD_AGG_ROWS) : rows;
                    int returnedGroupCount = outRows.size();
                    ObjectNode verified = buildVerifiedMetricFromCloudAggregate(table, normalizedSpec, rows);
                    boolean hasGroupBy = verified != null && verified.path("groupBy").size() > 0;
                    boolean hitDbCap = hasGroupBy && totalGroups >= CLOUD_AGG_DB_GROUP_CAP;
                    boolean groupTruncated = sliced || hitDbCap;
                    boolean partial = groupTruncated;
                    String cloudAuthLabel = resolveCloudAuthLabel(effectiveWho, publishedScope);
                    provenance.add(buildProvenanceSource("云表 `" + table + "`", "cloud", totalGroups,
                            totalGroups, returnedGroupCount, partial,
                            hitDbCap ? cloudAuthLabel + " · 数据库精确聚合（已达 " + CLOUD_AGG_DB_GROUP_CAP + " 组上限，部分数据）"
                                    : (sliced ? cloudAuthLabel + " · 数据库精确聚合（已截断前 " + MAX_CLOUD_AGG_ROWS + "/" + totalGroups + " 组）"
                                    : cloudAuthLabel + " · 数据库精确聚合"),
                            "visitor", cloudAuthLabel));
                    Map<String, Object> aggBody = new LinkedHashMap<>();
                    aggBody.put("table", table);
                    aggBody.put("datasetId", stored.path("datasetId").asText());
                    aggBody.put("sourceTotal", totalGroups);
                    aggBody.put("groupCount", totalGroups);
                    aggBody.put("returnedGroupCount", returnedGroupCount);
                    aggBody.put("truncated", hitDbCap);
                    aggBody.put("groupTruncated", groupTruncated);
                    aggBody.put("partial", partial);
                    if (verified != null && verified.has("matchedRows")) {
                        long mr = verified.path("matchedRows").asLong(0L);
                        aggBody.put("sourceTotalRows", mr);
                        aggBody.put("returnedRows", mr);
                        aggBody.put("matchedRows", mr);
                        aggBody.put("matchedRowCount", mr);
                        aggBody.put("grandTotal", mr);
                        if (verified.has("aggregationOp")) {
                            aggBody.put("aggregationOp", verified.path("aggregationOp").asText());
                        }
                        if (hasGroupBy && "count".equals(verified.path("aggregationOp").asText(""))) {
                            aggBody.put("groupCountSum", mr);
                            aggBody.put("groupSumMatchesTotal", !hitDbCap);
                        }
                    } else {
                        aggBody.put("sourceTotalRows", totalGroups);
                        aggBody.put("returnedRows", returnedGroupCount);
                    }
                    aggBody.put("rows", outRows);
                    if (groupTruncated) {
                        aggBody.put("totalGroups", totalGroups);
                        String note = verified != null && verified.hasNonNull("coverageNote")
                                ? verified.path("coverageNote").asText()
                                : "分组仅返回前 " + returnedGroupCount + " / 共 " + totalGroups + " 组，以下统计可能仅覆盖部分数据";
                        aggBody.put("coverageNote", note);
                    }
                    yield new ToolExecResult(Json.write(aggBody),
                            groupTruncated ? "返回前 " + returnedGroupCount + "/" + totalGroups + " 组聚合（部分）" : "返回 " + totalGroups + " 组聚合",
                            true, verified);
                }
                case "source_list" -> {
                    List<Map<String, Object>> list = new ArrayList<>();
                    for (var s : boundSources) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("key", s.key());
                        item.put("name", s.name());
                        item.put("description", s.description());
                        item.put("method", s.method());
                        item.put("params", s.params());
                        list.add(item);
                    }
                    yield new ToolExecResult(Json.write(list), "已绑定 " + list.size() + " 个数据源");
                }
                case "source_query" -> {
                    String key = args.path("key").asText(args.path("sourceKey").asText("")).trim();
                    DataSourceService.Source matched = null;
                    for (var s : boundSources) {
                        if (s.key().equalsIgnoreCase(key) || s.name().equalsIgnoreCase(key)) { matched = s; break; }
                    }
                    if (matched == null) {
                        yield new ToolExecResult("数据源「" + key + "」未绑定到当前应用，禁止调用。请先用 source_list 查看已绑定清单。", "未绑定拒绝", false);
                    }
                    JsonNode params = args.has("params") && args.get("params").isObject() ? args.get("params") : Json.obj();
                    Map<String, Object> res;
                    try {
                        res = sources.query(app.id(), matched.key(), params, origin, visitorLogin);
                    } catch (ApiException e) {
                        if (e.status() == HttpStatus.UNAUTHORIZED || "LOGIN_REQUIRED".equals(e.code())) {
                            String loginMsg = "数据源「" + matched.name() + "」按员工本人身份鉴权，当前未登录，请先登录公司统一认证账号后再查询";
                            provenance.add(buildProvenanceSource("数据源「" + matched.name() + "」", "source", 0,
                                    null, 0, false,
                                    "需员工本人登录鉴权（未授权/未登录）",
                                    "visitor", "需员工本人凭据（未登录）"));
                            ObjectNode errOut = Json.obj()
                                    .put("ok", false)
                                    .put("code", "LOGIN_REQUIRED")
                                    .put("requiresLogin", true)
                                    .put("source", matched.name())
                                    .put("key", matched.key())
                                    .put("message", loginMsg);
                            yield new ToolExecResult(Json.write(errOut), "需员工登录鉴权（401）", false);
                        }
                        throw e;
                    }
                    JsonNode dataNode = Json.M.valueToTree(res.get("data"));
                    int upstreamTotal = extractUpstreamTotal(dataNode);
                    boolean upstreamHasMore = extractUpstreamHasMore(dataNode);
                    boolean sourceTotalUnknown = upstreamHasMore && upstreamTotal <= 0;
                    ObjectNode stored = aggregator.store("数据源:" + matched.name(), dataNode, upstreamTotal, upstreamHasMore, sourceTotalUnknown);
                    int rc = stored.path("rowCount").asInt(0);
                    int srcTotal = stored.path("sourceTotalRows").isNumber() ? stored.path("sourceTotalRows").asInt(rc) : -1;
                    boolean truncated = stored.path("truncated").asBoolean(false);
                    boolean partial = stored.path("partial").asBoolean(false) || truncated || upstreamHasMore;

                    String authIdentity = res.get("actualAuthIdentity") == null ? "" : String.valueOf(res.get("actualAuthIdentity")).trim();
                    String authLabel = res.get("actualAuthLabel") == null ? "" : String.valueOf(res.get("actualAuthLabel")).trim();
                    if (authIdentity.isEmpty()) {
                        if ("agw_user".equals(matched.authType())) {
                            authIdentity = (visitorLogin != null && !visitorLogin.isBlank()) ? "visitor" : "workspace_owner";
                        } else {
                            authIdentity = "app_credential";
                        }
                    }
                    if (authLabel.isEmpty()) {
                        if ("agw_user".equals(matched.authType())) {
                            authLabel = (visitorLogin != null && !visitorLogin.isBlank())
                                    ? "员工本人凭据（" + visitorLogin + "）"
                                    : "作者工作空间凭据";
                        } else {
                            authLabel = "数据源/应用凭据";
                        }
                    }
                    String scopeDesc = partial
                            ? (sourceTotalUnknown
                                ? authLabel + " · 只读查询（已取当前分页 " + rc + " 行，总条数未知，部分数据）"
                                : authLabel + " · 只读查询（已取 " + rc + "/" + srcTotal + " 行，部分数据）")
                            : authLabel + " · 实时只读查询";
                    provenance.add(buildProvenanceSource("数据源「" + matched.name() + "」", "source", rc,
                            sourceTotalUnknown ? null : srcTotal, rc, partial,
                            scopeDesc, authIdentity, authLabel));
                    ObjectNode ret = Json.obj();
                    ret.put("source", matched.name());
                    ret.put("key", matched.key());
                    ret.put("authIdentity", authIdentity);
                    ret.put("authLabel", authLabel);
                    ret.set("dataset", stored);
                    // 如果接口返回的是单对象/SQL文本/短元数据，也附上截断后的原始文本方便模型理解
                    String rawStr = Json.write(dataNode);
                    if (rc <= 1 && rawStr.length() <= 6000) ret.set("raw", dataNode);
                    String stepSummary = partial
                            ? (sourceTotalUnknown ? "获取 " + rc + " 条记录（仍有分页）" : "获取 " + rc + "/" + srcTotal + " 条记录（部分）")
                            : (rc > 0 ? "获取 " + rc + " 条记录" : "已返回结果");
                    yield new ToolExecResult(Json.write(ret), stepSummary);
                }
                case "bitable_list" -> {
                    if (connectors == null || wsBitables.isEmpty()) yield new ToolExecResult("当前未配置可用的飞书多维表格。", "未配置", false);
                    String cid = args.path("connectorId").asText("").trim();
                    final String reqCid = cid;
                    boolean allowed = wsBitables.stream().anyMatch(b -> reqCid.equals(String.valueOf(b.get("id"))));
                    if (!allowed) {
                        if (cid.isEmpty() && wsBitables.size() == 1) cid = String.valueOf(wsBitables.get(0).get("id"));
                        else yield new ToolExecResult("指定的飞书多维表格不存在或未启用。", "未启用", false);
                    }
                    final String resolvedCid = cid;
                    String bitableName = wsBitables.stream()
                            .filter(b -> resolvedCid.equals(String.valueOf(b.get("id"))))
                            .map(b -> b.get("name") == null ? "" : String.valueOf(b.get("name")).trim())
                            .filter(s -> !s.isEmpty())
                            .findFirst()
                            .orElse("");
                    Map<String, Object> opts = new LinkedHashMap<>();
                    opts.put("pageSize", Math.max(1, Math.min(100, args.path("pageSize").asInt(100))));
                    if (!args.path("pageToken").asText("").isBlank()) opts.put("pageToken", args.path("pageToken").asText(""));
                    Map<String, Object> res = connectors.bitableList(resolvedCid, app.id(), opts);
                    JsonNode resTree = Json.M.valueToTree(res);
                    int upstreamTotal = extractUpstreamTotal(resTree);
                    boolean hasMore = res.get("data") instanceof Map<?, ?> dmCheck && Boolean.TRUE.equals(dmCheck.get("has_more"));
                    boolean sourceTotalUnknown = hasMore && upstreamTotal <= 0;
                    ObjectNode stored = aggregator.store("飞书多维表格:" + resolvedCid, resTree, upstreamTotal, hasMore, sourceTotalUnknown);
                    int rc = stored.path("rowCount").asInt(0);
                    int srcTotal = stored.path("sourceTotalRows").isNumber() ? stored.path("sourceTotalRows").asInt(rc) : -1;
                    boolean partial = stored.path("partial").asBoolean(false) || stored.path("truncated").asBoolean(false) || hasMore;
                    if (partial) {
                        stored.put("partial", true);
                        stored.put("hasMore", hasMore);
                        stored.put("sourceTotalUnknown", sourceTotalUnknown);
                        if (!stored.has("coverageNote")) {
                            stored.put("coverageNote", sourceTotalUnknown
                                    ? "仅获取当前分页 " + rc + " 行（飞书返回 has_more=true 且未提供总条数），以下统计仅为部分数据，不可当成全量结论"
                                    : (srcTotal > rc
                                        ? "仅获取 " + rc + " / 共 " + srcTotal + " 行，以下统计仅覆盖已返回的部分数据，不可当成全量结论"
                                        : "仅获取当前分页 " + rc + " 行（has_more=true，仍有后续分页），不可当成全量结论"));
                        }
                    }
                    String provName = bitableName.isEmpty() ? "飞书多维表格" : "飞书多维表格「" + cap(bitableName, 24) + "」";
                    provenance.add(buildProvenanceSource(provName, "bitable", rc,
                            (!sourceTotalUnknown && srcTotal > rc) ? srcTotal : (partial ? null : rc), rc, partial,
                            partial ? "飞书连接器/机器人身份 · 只读同步（部分数据）" : "飞书连接器/机器人身份 · 实时只读同步",
                            "connector", "飞书连接器/机器人身份"));
                    ObjectNode out = Json.obj();
                    out.set("dataset", stored);
                    if (res.get("data") instanceof Map<?, ?> dm) {
                        out.put("has_more", Boolean.TRUE.equals(dm.get("has_more")));
                        if (dm.get("page_token") != null) out.put("page_token", String.valueOf(dm.get("page_token")));
                    }
                    yield new ToolExecResult(Json.write(out),
                            partial && !sourceTotalUnknown && srcTotal > rc ? "读取 " + rc + "/" + srcTotal + " 条记录（部分）"
                                    : (partial ? "读取 " + rc + " 条记录（仍有分页）" : "读取 " + rc + " 条记录"));
                }
                case "mcp_call" -> {
                    if (mcpRegistry == null || allowedMcpKeys.isEmpty()) yield new ToolExecResult("当前助手未挂载企业知识库/MCP。", "未挂载", false);
                    String srv = args.path("server").asText(args.path("serverKey").asText("")).trim();
                    if (!allowedMcpKeys.contains(srv)) {
                        yield new ToolExecResult("MCP 服务「" + srv + "」不在当前助手授权白名单中。", "未授权", false);
                    }
                    String tool = args.path("tool").asText("search_knowledge").trim();
                    JsonNode toolArgs = args.has("arguments") && args.get("arguments").isObject() ? args.get("arguments") : Json.obj();
                    Map<String, Object> res = mcpRegistry.callToolForWorkspace(app.workspaceId(), srv, tool, toolArgs, "app-assistant", app.id());
                    String content = res.get("content") == null ? Json.write(res) : String.valueOf(res.get("content"));
                    String srvName = String.valueOf(res.getOrDefault("serverName", srv));
                    boolean isFeishu = (srv + " " + srvName).toLowerCase(Locale.ROOT).contains("feishu")
                            || srvName.contains("飞书");
                    String mcpAuthLabel = isFeishu ? "飞书连接器/机器人身份" : "连接器/MCP 服务凭据";
                    provenance.add(buildProvenanceSource("知识库/MCP「" + srvName + "」", "mcp", null,
                            null, null, false, mcpAuthLabel + " · 实时知识检索",
                            "connector", mcpAuthLabel));
                    yield new ToolExecResult(cap(content, 8000), "命中知识片段");
                }
                case "aggregate_dataset" -> {
                    String dsId = args.path("datasetId").asText("").trim();
                    ObjectNode agg = aggregator.aggregate(dsId, args);
                    if (agg.has("error")) {
                        yield new ToolExecResult(Json.write(agg), "统计参数异常", false);
                    }
                    int gc = agg.path("groupCount").asInt(0);
                    int mr = agg.path("matchedRows").asInt(0);
                    boolean aggPartial = agg.path("partial").asBoolean(false);
                    ObjectNode verified = buildVerifiedMetricFromAggregate(args, agg);
                    String aggSummary = "精确汇总 " + mr + " 行 → " + gc + " 组" + (aggPartial ? "（部分数据）" : "");
                    yield new ToolExecResult(Json.write(agg), aggSummary, true, verified);
                }
                case "compare_periods" -> {
                    String dsId = args.path("datasetId").asText("").trim();
                    ObjectNode cmp = aggregator.comparePeriods(dsId, args);
                    if (cmp.has("error")) {
                        yield new ToolExecResult(Json.write(cmp), "对比参数异常", false);
                    }
                    int baseR = cmp.path("overall").path("baseRows").asInt(0);
                    int targetR = cmp.path("overall").path("targetRows").asInt(0);
                    int groups = cmp.path("breakdownTotalGroups").asInt(0);
                    boolean cmpPartial = cmp.path("partial").asBoolean(false);
                    String summary = (groups > 0
                            ? "基期 " + baseR + " 行 vs 目标期 " + targetR + " 行（" + groups + " 组归因）"
                            : "基期 " + baseR + " 行 vs 目标期 " + targetR + " 行")
                            + (cmpPartial ? "（部分数据）" : "");
                    yield new ToolExecResult(Json.write(cmp), summary);
                }
                default -> new ToolExecResult("未知工具：" + name, "未知工具", false);
            };
        } catch (ApiException e) {
            return new ToolExecResult("调用失败（" + e.code() + "）：" + e.getMessage(), "调用受限", false);
        } catch (Exception e) {
            return new ToolExecResult("工具执行异常：" + cap(String.valueOf(e.getMessage()), 200), "执行异常", false);
        }
    }

    /** 对 Kimi / Moonshot / GLM / DeepSeek 路由关闭隐式 CoT 思考，防止推理耗尽 max_tokens 产出空正文；不支持的网关会在 sendWithCompatRetry 自动降级剥离。 */
    private static boolean applyFastMode(ObjectNode payload, LlmRoute route) {
        String id = ((route.model() == null ? "" : route.model()) + " " + (route.provider() == null ? "" : route.provider())).toLowerCase(Locale.ROOT);
        if (id.contains("kimi") || id.contains("moonshot") || id.contains("glm") || id.contains("deepseek")) {
            payload.putObject("thinking").put("type", "disabled");
            return true;
        }
        payload.put("reasoning_effort", "low");
        return false;
    }

    private ArrayNode buildMessages(AppRow app, AppAssistantConfigService.AppConfig cfg, CloudPolicy.Who who,
                                    boolean cloudOn, boolean publishedScope, List<Map<String, Object>> readableTables,
                                    List<DataSourceService.Source> boundSources,
                                    List<Map<String, Object>> wsBitables, List<String> allowedMcpKeys,
                                    JsonNode pageCtx, List<ObjectNode> pageDatasets, JsonNode history, String userText,
                                    boolean hasTools, ResponseMode mode, QueryScope queryScope,
                                    List<Map<String, Object>> provenance) {
        ArrayNode msgs = Json.M.createArrayNode();
        msgs.addObject().put("role", "system").put("content",
                buildSystemPrompt(app, cfg, who, cloudOn, publishedScope, readableTables, boundSources, wsBitables, allowedMcpKeys, hasTools, mode, queryScope, provenance));
        if (history != null && history.isArray()) {
            int start = Math.max(0, history.size() - MAX_MESSAGES);
            for (int i = start; i < history.size(); i++) {
                JsonNode h = history.get(i);
                String role = h.path("role").asText("");
                String content = h.path("content").asText("").trim();
                if (("user".equals(role) || "assistant".equals(role)) && !content.isEmpty()) {
                    msgs.addObject().put("role", role).put("content", cap(content, 2400));
                }
            }
        }
        StringBuilder userPrompt = new StringBuilder(userText);
        if (pageCtx != null && pageCtx.isObject() && !pageCtx.isEmpty()) {
            userPrompt.append("\n\n【当前页面实时上下文】\n");
            if (pageDatasets != null && !pageDatasets.isEmpty()) {
                userPrompt.append("以下页面结构化数据已自动注册到精确统计引擎，可直接传 `datasetId` 调用 `compare_periods` / `aggregate_dataset`：\n");
                for (ObjectNode ds : pageDatasets) {
                    List<String> colNames = new ArrayList<>();
                    JsonNode cols = ds.get("columns");
                    if (cols != null && cols.isArray()) {
                        for (JsonNode c : cols) {
                            String cn = c.path("name").asText("").trim();
                            if (!cn.isEmpty()) colNames.add(cn);
                        }
                    }
                    userPrompt.append("- datasetId=`").append(ds.path("datasetId").asText())
                            .append("`（").append(ds.path("label").asText())
                            .append("，共 ").append(ds.path("rowCount").asInt(0)).append(" 行");
                    if (ds.path("truncated").asBoolean(false)) {
                        userPrompt.append("/源表 ").append(ds.path("sourceTotal").asInt(0)).append(" 行");
                    }
                    if (!colNames.isEmpty()) {
                        userPrompt.append("，字段：").append(cap(String.join(", ", colNames), 240));
                    }
                    userPrompt.append("）\n");
                }
            }
            String ctxStr = cap(Json.write(pageCtx), MAX_PAGE_CONTEXT_CHARS);
            userPrompt.append(ctxStr);
        }
        msgs.addObject().put("role", "user").put("content", userPrompt.toString());
        return msgs;
    }

    private String buildSystemPrompt(AppRow app, AppAssistantConfigService.AppConfig cfg, CloudPolicy.Who who,
                                     boolean cloudOn, boolean publishedScope, List<Map<String, Object>> readableTables,
                                     List<DataSourceService.Source> boundSources,
                                     List<Map<String, Object>> wsBitables, List<String> allowedMcpKeys,
                                     boolean hasTools, ResponseMode mode, QueryScope queryScope,
                                     List<Map<String, Object>> provenance) {
        StringBuilder sb = new StringBuilder();
        String assistantName = cfg.name() == null || cfg.name().isBlank() ? AppAssistantConfigService.DEFAULT_NAME : cfg.name();
        var now = java.time.ZonedDateTime.now(java.time.ZoneId.systemDefault());
        var ymFmt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM");
        String todayStr = now.toLocalDate().toString();
        String yesterdayStr = now.toLocalDate().minusDays(1).toString();
        String thisMonthStr = now.toLocalDate().format(ymFmt);
        String prevMonthStr = now.toLocalDate().minusMonths(1).format(ymFmt);
        String nowStr = now.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm (xxx)"));
        sb.append("你是应用「").append(app.name()).append("」内置的 AI 助手「").append(assistantName).append("」。\n");
        sb.append("【当前时间】").append(nowStr)
                .append("（今天=").append(todayStr)
                .append("，昨天=").append(yesterdayStr)
                .append("，本月=").append(thisMonthStr)
                .append("，上月=").append(prevMonthStr)
                .append("）。\n");
        if (cfg.systemPersona() != null && !cfg.systemPersona().isBlank()) {
            sb.append("【口吻】").append(cfg.systemPersona()).append('\n');
        }
        sb.append("""

                【核心原则】
                1. **先给用户要的结果、严禁编数与原始 JSON**：用准确、自然的简体中文作答，正文长度严格匹配任务需要，不铺垫、不堆砌套话，绝不倾倒原始 JSON 代码块。
                2. **只读安全与口径透明**：仅做只读分析与问答，绝不声称修改数据库或代码；引用关键数字时标清统计时间或来源口径。
                """);
        if (hasTools) {
            sb.append("""
                3. **先查数再作答**：凡涉实时计数、跨期对比、归因或分组汇总，必须先调工具取数，并用 `compare_periods`、`aggregate_dataset`（或 `cloud_aggregate`）做确定性 BigDecimal 计算，禁止肉眼心算或凭记忆猜测；若接口分页受限（`truncated=true`）须先按条件补齐或坦诚说明范围；两步接口（如先取 SQL 再执行）主动连续调用完成。
                4. **权威数据优先级与计数防混**：实时数据库与服务端聚合结果（`cloud_query` / `cloud_aggregate` / `aggregate_dataset` / `compare_periods`）**永远优先于**页面 DOM 采集的 `pageContext.metrics` 指标卡；若两者不一致，必须以实时库表/聚合引擎结果为准。严禁混淆 `matchedRows`/`grandTotal`（匹配总行数）、`groupCount`（分组个数）与 `non_blank_field_count`（指定字段非空计数）。
                """);
        } else {
            sb.append("""
                3. **权威数据优先级**：若上下文同时包含结构化表格行与 DOM 指标卡，以结构化行明细为准，引用关键数字时注明来源范围。
                """);
        }
        if (queryScope == QueryScope.SINGLE_DAY) {
            sb.append("""

                【时间范围约束：单日范围（SINGLE_DAY）】
                - 用户仅询问单日数据。回答与报告必须**严格聚焦该单日**，**禁止**凭空编造跨日/跨期对比（如环比、较昨日变化）或缺乏字段证据的根因结论。
                - 若现有字段不足以解释原因或缺乏佐证，必须明确说明**还需补充哪些数据或记录**。
                """);
        } else if (queryScope == QueryScope.CROSS_PERIOD) {
            sb.append("""

                【时间范围约束：跨期对比（CROSS_PERIOD）】
                - 对比前先确认基期与目标期数据覆盖完整（未截断），用 `compare_periods` / `aggregate_dataset` 计算精确差异；严禁在缺乏证据时臆测根因，需明确列出缺失的补充数据。
                """);
        }
        switch (mode) {
            case DIRECT_LOOKUP -> sb.append("""

                【本轮回答要求：直接查数】
                - **第 1 行直接给出核实后的数字或明确结果**（不要寒暄、不要先复述问题、不要先写长段背景）。
                - 需要时在下一行或句末**最多补 1 句**统计时间、表名或筛选口径（若存在其他相近表/状态，用一句话说明是否计入）。
                - **禁止**展开长篇分析、提出未要求的改进建议，**不要**输出 `:::kpi`、`:::chart`、`:::table`、`:::callout`、`:::report` 或 `:::next` 块。
                """);
            case CAUSAL_COMPARE -> sb.append("""

                【本轮回答要求：差异与归因分析】
                - **标准执行流**：
                  1. 先核实基准期与对比期**两期的数据覆盖完整性**（若 `truncated=true` 必须先加时间条件或翻页拉齐，绝不用截断后的半截数据下结论）。
                  2. 必须调用 `compare_periods`（跨期对比与维度贡献拆解）或 `aggregate_dataset`（含 `compareSeries`），直接采用引擎返回的精确 `delta`、`growth_pct` 和各维度 `contribution_pct`；**严禁心算、估算或在正文里反复自我纠正**。
                  3. **先说能由数据直接验证的主要变化**（开头 1～2 句直接给出核实后的基期值、目标期值、变化量 `delta` 与增长率 `growth_pct`），随后按贡献度由高到低列出数据可验证的 Top 拉动/拖累维度、细分指标或备注原因。
                  4. **严格区分「数据差异」与「业务根因」**：对当前表中未记录的外部因素（如营销活动、调价策略、宏观淡旺季、排班/停机/来料等），**必须明确列出还缺什么数据或记录才能判断真实原因**；严禁把主观猜测写成已证实原因。
                - 仅在对比维度较多且确实有助于阅读时，才选用单个轻量 `:::table` 或 `:::chart`；不要为了装饰强行堆砌 `:::kpi` 或 `:::next`。

                【可选视觉组件（仅在确有帮助时使用，单对象 JSON，独占一行 `:::` 结束）】
                - `:::table`：{"title":"对比明细","columns":[{"key":"dim","label":"维度"},{"key":"val","label":"数值","align":"right"}],"rows":[{"dim":"甲班","val":4}]}
                - `:::chart`：{"type":"bar","title":"标题","xKey":"name","yKey":"value","unit":"条","data":[{"name":"甲班","value":4}]}
                """);
            case REPORT -> sb.append("""

                【本轮回答要求：完整可转发报告】
                - 给出**完整、可直接转发**的汇总报告与精确汇总结果，**正文长度随交付需要自然展开**（不要人为截断或省略关键分组与合计）。
                - 报告应包含：核心结论（含统计时间与口径）、完整分组汇总表（含合计行）、关键明细/异常项、后续跟进事项；如现有数据缺少根因字段，在报告中如实说明数据缺口。
                - 先在 `:::report` 外输出 2～3 句简明核心摘要，再输出单个严格合法的 `:::report` 块（JSON 字符串内换行必须写成 `\\n`、双引号必须写成 `\\"`，末尾以独占一行 `:::` 闭合；前端支持一键复制转发、阅读与导出 Word/PDF）：
                :::report
                {"title":"分析报告标题","subtitle":"统计时间与数据范围","summary":"一句话执行摘要","kpis":[{"label":"指标","value":"7","unit":"条","delta":"+3","trend":"up"}],"markdown":"## 一、核心结论\\n完整可直接转发的 Markdown 报告正文（含汇总表格、明细与建议）","charts":[{"type":"bar","title":"图表标题","xKey":"name","yKey":"value","unit":"条","data":[{"name":"甲班","value":4}]}]}
                :::
                """);
            case GENERAL -> sb.append("""

                【视觉组件协议（按需使用，不要为简单问题强行堆砌；块内必须为单对象 JSON，独占一行 `:::` 结束）】
                - `:::kpi`：{"items":[{"label":"总效益","value":"1,284.6","unit":"万元","delta":"+12.4%","trend":"up","note":"说明"}]}（trend: up|down|flat）
                - `:::chart`：{"type":"bar","title":"标题","xKey":"name","yKey":"value","unit":"万元","data":[{"name":"T1","value":420.5}]}（type: bar|line|area|donut|hbar）
                - `:::table`：{"title":"明细","columns":[{"key":"dept","label":"部门"},{"key":"val","label":"数值","align":"right","badge":false}],"rows":[{"dept":"T1","val":128.4}]}
                - `:::callout`：{"level":"warn","title":"异常提示","body":"说明"}（level: info|success|warn|danger）
                - `:::next`（可选，仅在确实需要引导下钻时附 2～3 个 ≤16 字追问）：{"items":["按厂区对比","查看异常明细"]}
                - 若用户要完整报告/复盘/Word/PDF，可输出 `:::report`（含 title/subtitle/summary/kpis/markdown/charts 字段）。
                """);
        }

        // 自动装配应用自身知识（精简压缩 token，显著降低首字耗时）
        sb.append("\n【当前应用画像】").append(app.name()).append("（").append(app.type()).append(" / ").append(app.projectKind()).append("）");
        if (app.description() != null && !app.description().isBlank()) {
            sb.append("：").append(cap(app.description(), 140));
        }
        sb.append('\n');
        if (who != null && !who.anonymous()) {
            sb.append("【当前访客】").append(who.name() != null && !who.name().isBlank() ? who.name() : who.loginName())
                    .append("（").append(who.loginName()).append(who.admin() ? "，管理员" : "，成员");
            if (who.roles() != null && !who.roles().isEmpty()) {
                sb.append("；角色：").append(String.join("、", who.roles()));
            }
            if (!who.admin() && who.menus() != null && !who.menus().isEmpty()) {
                sb.append("；可访问菜单：").append(String.join("、", who.menus()));
            }
            sb.append("）\n");
        }
        String snapshotAuthLabel = publishedScope ? "已发布应用文档快照" : "草稿应用文档快照";
        String activeVersionId = publishedScope ? app.publishedVersionId() : app.currentVersionId();
        List<MetricDefinition> metricDefs = loadMetricDefinitions(app.id(), activeVersionId);
        if (!metricDefs.isEmpty()) {
            if (provenance != null) {
                provenance.add(buildProvenanceSource("指标定义 `cloud/metrics.json`", "repo_snapshot", metricDefs.size(),
                        null, null, false, snapshotAuthLabel + " · 统一指标口径",
                        "repo_snapshot", snapshotAuthLabel));
            }
            sb.append("\n【统一指标口径（cloud/metrics.json，看板/助手/报告唯一权威定义，必须严格复用）】\n");
            for (MetricDefinition md : metricDefs) {
                sb.append("- `").append(md.key()).append("`");
                if (!md.label().isBlank()) sb.append("（").append(md.label()).append("）");
                if (!md.aliases().isEmpty()) sb.append(" 别名：").append(String.join("/", md.aliases()));
                if (!md.table().isBlank()) sb.append(" | 表：`").append(md.table()).append("`");
                if (!md.dateColumn().isBlank()) sb.append(" | 日期列：`").append(md.dateColumn()).append("`");
                if (!md.aggregation().isBlank()) {
                    sb.append(" | 聚合：").append(md.aggregation());
                    if (!md.field().isBlank()) sb.append("(").append(md.field()).append(")");
                }
                if (md.filter() != null && !md.filter().isNull() && !md.filter().isEmpty()) {
                    sb.append(" | 筛选：").append(cap(Json.write(md.filter()), 200));
                }
                if (!md.description().isBlank()) sb.append(" | 说明：").append(cap(md.description(), 140));
                sb.append('\n');
            }
        }
        if (cfg.knowledgeText() != null && !cfg.knowledgeText().isBlank()) {
            sb.append("\n【专属业务口径】\n").append(cap(cfg.knowledgeText(), 3500)).append('\n');
        }
        if (app.planDoc() != null && !app.planDoc().isBlank()) {
            sb.append("\n【应用说明】\n").append(cap(app.planDoc(), 1000)).append('\n');
        }
        String repoBrief = loadRepoKnowledge(app, publishedScope);
        if (!repoBrief.isEmpty()) {
            if (provenance != null) {
                provenance.add(buildProvenanceSource("应用文档快照", "repo_snapshot", null,
                        null, null, false, snapshotAuthLabel + " · 应用结构与说明参考",
                        "repo_snapshot", snapshotAuthLabel));
            }
            sb.append("\n【应用结构参考】\n").append(repoBrief).append('\n');
        }
        if (cloudOn && readableTables != null && !readableTables.isEmpty()) {
            sb.append("\n【云表（cloud_query / cloud_aggregate）】\n");
            for (var t : readableTables) {
                sb.append(formatTablePromptLine(t)).append('\n');
            }
        }
        if (!boundSources.isEmpty()) {
            sb.append("\n【已绑定数据源（source_query → aggregate_dataset）】\n");
            for (var s : boundSources) {
                sb.append("- `").append(s.key()).append("`（").append(s.name()).append("，").append(s.method()).append("）：")
                        .append(cap(s.description() == null ? "" : s.description(), 140));
                if (s.params() != null && !s.params().isEmpty()) {
                    sb.append(" | 参数：").append(cap(Json.write(s.params()), 300));
                }
                sb.append('\n');
            }
            sb.append("提示：嵌套 JSON 请求体传 `_body`。\n");
        }
        if (!wsBitables.isEmpty()) {
            sb.append("\n【飞书多维表格（bitable_list）】\n");
            for (var b : wsBitables) {
                sb.append("- connectorId=`").append(b.get("id")).append("`（").append(b.get("name")).append("）\n");
            }
        }
        if (!allowedMcpKeys.isEmpty() && mcpRegistry != null) {
            sb.append("\n【企业知识库 / MCP（mcp_call）】\n");
            for (String k : allowedMcpKeys) {
                sb.append("- serverKey=`").append(k).append("`\n");
            }
        }
        return sb.toString();
    }

    /** 从指定版本（publishedScope=true 时必须传 publishedVersionId）读取可选的 cloud/metrics.json 统一指标定义。 */
    public List<MetricDefinition> loadMetricDefinitions(String appId, String versionId) {
        if (appId == null || appId.isBlank() || versionId == null || versionId.isBlank()) return List.of();
        try {
            String commit = versions.find(versionId).map(v -> v.gitCommit()).orElse(null);
            if (commit == null || commit.isBlank()) return List.of();
            String cacheKey = appId + ":" + commit;
            List<MetricDefinition> cached = metricsCache.get(cacheKey);
            if (cached != null) return cached;
            var bytes = git.readFile(appId, commit, "cloud/metrics.json").orElse(null);
            List<MetricDefinition> parsed = bytes == null
                    ? List.of()
                    : parseMetricDefinitions(new String(bytes, StandardCharsets.UTF_8));
            if (metricsCache.size() > 200) metricsCache.clear();
            metricsCache.put(cacheKey, parsed);
            return parsed;
        } catch (Exception e) {
            log.debug("读取 cloud/metrics.json 失败 app={} ver={}: {}", appId, versionId, e.getMessage());
            return List.of();
        }
    }

    /** 解析 cloud/metrics.json（格式：{ metrics: [{ key, label, aliases, table, dateColumn, filter, aggregation, field, description }] }）。 */
    public static List<MetricDefinition> parseMetricDefinitions(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) return List.of();
        try {
            JsonNode root = Json.M.readTree(rawJson);
            JsonNode arr = root.isObject() ? root.get("metrics") : (root.isArray() ? root : null);
            if (arr == null || !arr.isArray() || arr.isEmpty()) return List.of();
            List<MetricDefinition> out = new ArrayList<>();
            for (JsonNode n : arr) {
                if (n == null || !n.isObject()) continue;
                String key = n.path("key").asText("").trim();
                String label = n.path("label").asText("").trim();
                if (key.isEmpty() && label.isEmpty()) continue;
                if (key.isEmpty()) key = label;
                List<String> aliases = new ArrayList<>();
                JsonNode aliasNode = n.get("aliases");
                if (aliasNode != null && aliasNode.isArray()) {
                    for (JsonNode a : aliasNode) {
                        String s = a.asText("").trim();
                        if (!s.isEmpty()) aliases.add(s);
                    }
                }
                JsonNode filterNode = n.get("filter");
                if (filterNode == null) filterNode = n.get("filters");
                out.add(new MetricDefinition(
                        key,
                        label,
                        Collections.unmodifiableList(aliases),
                        n.path("table").asText("").trim(),
                        n.path("dateColumn").asText("").trim(),
                        filterNode == null || filterNode.isNull() ? null : filterNode.deepCopy(),
                        n.path("aggregation").asText("").trim(),
                        n.path("field").asText("").trim(),
                        n.path("description").asText("").trim()
                ));
                if (out.size() >= 60) break;
            }
            return Collections.unmodifiableList(out);
        } catch (Exception e) {
            return List.of();
        }
    }

    private String loadRepoKnowledge(AppRow app, boolean publishedScope) {
        String versionId = publishedScope ? app.publishedVersionId() : app.currentVersionId();
        if (versionId == null || versionId.isBlank()) return "";
        try {
            String commit = versions.find(versionId).map(v -> v.gitCommit()).orElse(null);
            if (commit == null) return "";
            String cacheKey = app.id() + ":" + commit;
            String cached = repoBriefCache.get(cacheKey);
            if (cached != null) return cached;
            StringBuilder out = new StringBuilder();
            int budget = 1400;
            for (String path : List.of("docs/PROJECT_NOTES.md", "src/App.tsx", "src/App.vue", "index.html", "server/index.mjs")) {
                if (budget <= 0) break;
                var bytes = git.readFile(app.id(), commit, path).orElse(null);
                if (bytes == null) continue;
                String text = new String(bytes, StandardCharsets.UTF_8);
                // 剔除内联 CSS/SVG 噪声，只保留语义代码与文案结构，减少无谓 token 消耗
                if (path.endsWith(".html")) {
                    text = STYLE_OR_SVG_TAG.matcher(text).replaceAll("");
                }
                text = text.replaceAll("[ \\t]{2,}", " ").replaceAll("\\n{3,}", "\n\n").trim();
                if (text.length() > budget) text = text.substring(0, budget) + "\n…";
                budget -= text.length();
                out.append("--- ").append(path).append(" ---\n").append(text).append('\n');
            }
            String result = out.toString();
            if (repoBriefCache.size() > 200) repoBriefCache.clear();
            repoBriefCache.put(cacheKey, result);
            return result;
        } catch (Exception e) {
            return "";
        }
    }

    private ArrayNode buildToolDefs(boolean cloudOn, boolean hasSources, boolean hasBitables,
                                    boolean hasMcp, boolean hasPageDatasets) {
        ArrayNode tools = Json.M.createArrayNode();
        if (cloudOn) {
            tools.add(tool("cloud_list_tables", "列出当前应用云服务数据库的全部表名与字段结构", Json.obj()));
            ObjectNode cq = Json.obj();
            cq.putObject("table").put("type", "string").put("description", "云表名称");
            cq.putObject("where").put("type", "object").put("description",
                    "可选过滤条件，支持等值与后缀运算符：__gte、__lte、__gt、__lt、__ne、__like、__in（如 {\"status\":\"正常\",\"report_date__gte\":\"2026-09-01\",\"report_date__lte\":\"2026-10-31\"}）");
            cq.putObject("order").put("type", "string").put("description", "可选排序（如 -created_at）");
            cq.putObject("limit").put("type", "integer").put("description", "最多拉取行数（1-5000，默认500；服务端自动翻页并如实返回 sourceTotal 与 truncated）");
            cq.putObject("offset").put("type", "integer").put("description", "可选起始偏移量（默认0，用于继续翻页）");
            tools.add(tool("cloud_query", "按当前访客权限只读查询云表记录并自动存入分析数据集（返回 datasetId 供 compare_periods / aggregate_dataset 精确汇总）", cq, "table"));

            ObjectNode ca = Json.obj();
            ca.putObject("table").put("type", "string").put("description", "云表名称");
            ca.putObject("groupBy").put("type", "array").putObject("items").put("type", "string");
            ca.putObject("dateGroupBy").put("type", "object").put("description",
                    "可选日期分桶分组，格式 {\"field\":\"日期列名\",\"grain\":\"month|day|week|quarter\"}");
            ca.putObject("count").put("type", "boolean");
            ca.putObject("sum").put("type", "array").putObject("items").put("type", "string");
            ca.putObject("avg").put("type", "array").putObject("items").put("type", "string");
            ca.putObject("min").put("type", "array").putObject("items").put("type", "string");
            ca.putObject("max").put("type", "array").putObject("items").put("type", "string");
            ca.putObject("where").put("type", "object").put("description",
                    "可选过滤条件，支持等值与后缀运算符：__gte、__lte、__gt、__lt、__ne、__like、__in");
            tools.add(tool("cloud_aggregate", "在数据库侧按访客权限直接做精确聚合（count/sum/avg/min/max/groupBy/dateGroupBy），并将聚合结果注册为 datasetId 返回", ca, "table"));
        }
        if (hasSources) {
            tools.add(tool("source_list", "查看当前应用已绑定的全部企业数据源及参数契约", Json.obj()));
            ObjectNode sq = Json.obj();
            sq.putObject("key").put("type", "string").put("description", "数据源 key");
            sq.putObject("params").put("type", "object").put("description", "请求参数对象（JSON 请求体请传 _body）");
            tools.add(tool("source_query", "按数据源配置的鉴权方式（员工本人身份或应用凭据）实时调用应用已绑定的企业数据源，并将结果自动存入数据集返回 datasetId 供确定性统计", sq, "key"));
        }
        if (hasBitables) {
            ObjectNode bl = Json.obj();
            bl.putObject("connectorId").put("type", "string").put("description", "飞书多维表格 connectorId");
            bl.putObject("pageSize").put("type", "integer").put("description", "每页条数（1-100，默认100）");
            bl.putObject("pageToken").put("type", "string").put("description", "翻页游标（可选）");
            tools.add(tool("bitable_list", "只读拉取飞书多维表格记录并存入分析数据集（返回 datasetId）", bl, "connectorId"));
        }
        if (hasMcp) {
            ObjectNode mc = Json.obj();
            mc.putObject("server").put("type", "string").put("description", "已授权的企业知识库/MCP serverKey");
            mc.putObject("tool").put("type", "string").put("description", "工具名（知识库默认 search_knowledge）");
            mc.putObject("arguments").put("type", "object").put("description", "参数对象，如 {\"query\":\"口径说明\"}");
            tools.add(tool("mcp_call", "检索已挂载的企业知识库或调用受控只读 MCP 工具", mc, "server"));
        }
        if (cloudOn || hasSources || hasBitables || hasPageDatasets) {
            ObjectNode ag = Json.obj();
            ag.putObject("datasetId").put("type", "string").put("description", "查数工具或当前页面自动载入的 datasetId（如 ds_1）");
            ag.putObject("filters").put("type", "array").put("description", "可选过滤数组 [{field, op: eq|ne|gt|gte|lt|lte|contains|not_contains|in|not_in|not_empty|is_empty, value}]（支持别名 =/!=/<>/>/>=/</<=，未知字段或运算符将返回 error）");
            ag.putObject("groupBy").put("type", "array").put("description", "分组字段名数组（空数组表示全量总计）").putObject("items").put("type", "string");
            ag.putObject("dateGrain").put("type", "string").put("description", "可选日期分桶粒度：month|day|week|quarter（把日期或时间戳列提取为 YYYY-MM / YYYY-MM-DD / YYYY-Www / YYYY-Q#）");
            ag.putObject("dateField").put("type", "string").put("description", "可选：配合 dateGrain 使用的日期列名（未填时默认作用于 groupBy 第一列）");
            ag.putObject("metrics").put("type", "array").put("description", "统计指标数组 [{op: count|sum|avg|min|max|distinct_count, field, alias}]");
            ag.putObject("sortBy").put("type", "string").put("description", "排序字段或指标别名");
            ag.putObject("sortDir").put("type", "string").put("description", "desc 或 asc");
            ag.putObject("limit").put("type", "integer").put("description", "返回最多分组行数（TopN）");
            ag.putObject("shareOf").put("type", "string").put("description", "可选：为指定指标别名自动计算各分组占比（_share_pct）");
            ag.putObject("compareSeries").put("type", "boolean").put("description", "可选：单维度有序序列（如月份）强制按时间正序计算所有数值指标的逐期环比差值（_mom_delta）与环比增幅（_mom_pct）");
            ag.putObject("compareMetric").put("type", "string").put("description", "可选：配合 compareSeries 仅对指定指标别名计算环比（留空则计算全部数值指标）");
            tools.add(tool("aggregate_dataset", "服务端 BigDecimal 确定性统计引擎：对已获取或页面载入的数据集做精确过滤、日期分桶、分组、求和、均值、TopN、占比与环比计算", ag, "datasetId"));

            ObjectNode cp = Json.obj();
            cp.putObject("datasetId").put("type", "string").put("description", "数据集 ID（来自查数工具、cloud_aggregate 或当前页面自动载入的 datasetId）");
            cp.putObject("periodField").put("type", "string").put("description", "时间或周期字段名（如 month、date、created_at）");
            cp.putObject("dateGrain").put("type", "string").put("description", "可选日期粒度：month|day|week|quarter（从日期/时间戳提取 YYYY-MM / YYYY-MM-DD / YYYY-Www / YYYY-Q#）");
            cp.putObject("basePeriod").put("type", "string").put("description", "基准期取值（如 2026-09 或 9月）");
            cp.putObject("targetPeriod").put("type", "string").put("description", "对比目标期取值（如 2026-10 或 10月）");
            cp.putObject("filters").put("type", "array").put("description", "可选前置过滤数组 [{field, op: eq|ne|gt|gte|lt|lte|contains|not_contains|in|not_in|not_empty|is_empty, value}]");
            cp.putObject("groupBy").put("type", "array").put("description", "可选归因拆解维度（1~2 个字段，如 [\"region\"]、[\"category\"]、[\"reason\"]），自动计算每组 delta、growth_pct 与 contribution_pct").putObject("items").put("type", "string");
            cp.putObject("metrics").put("type", "array").put("description", "统计指标数组 [{op: sum|avg|count|distinct_count|min|max, field, alias}]（默认 [{op:\"count\", alias:\"rows\"}]）");
            cp.putObject("primaryMetric").put("type", "string").put("description", "可选：指定按哪个指标的 |delta| 倒序排列归因拆解（默认取第一个指标）");
            cp.putObject("limit").put("type", "integer").put("description", "最多返回归因分组数（1~100，默认 30，超出自动汇总为 other）");
            tools.add(tool("compare_periods", "服务端 BigDecimal 精确跨期对比与归因拆解引擎：一步算出两期整体 delta/growth_pct 及各维度 contribution_pct（贡献度）", cp, "datasetId", "periodField", "basePeriod", "targetPeriod"));
        }
        return tools;
    }

    /** 将页面实时上下文里的 tables 与 custom 对象数组自动载入服务端精确统计引擎，让纯前端/Excel 看板也享受 BigDecimal 统计与跨期归因。 */
    private static List<ObjectNode> ingestPageContext(JsonNode pageCtx, AssistantDataAggregator aggregator) {
        List<ObjectNode> registered = new ArrayList<>();
        if (pageCtx == null || !pageCtx.isObject() || pageCtx.isEmpty() || aggregator == null) return registered;

        // 1) pageContext.tables: [{caption?, headers: [...], rows: [[...]], totalRows?}]
        JsonNode tables = pageCtx.get("tables");
        if (tables != null && tables.isArray()) {
            int tIdx = 0;
            for (JsonNode tbl : tables) {
                if (tIdx >= 4 || !tbl.isObject()) break;
                JsonNode rowsNode = tbl.get("rows");
                if (rowsNode == null || !rowsNode.isArray() || rowsNode.isEmpty()) continue;
                List<String> headers = new ArrayList<>();
                JsonNode headersNode = tbl.get("headers");
                if (headersNode != null && headersNode.isArray()) {
                    for (JsonNode h : headersNode) {
                        headers.add(h.asText("").trim());
                    }
                }
                List<Map<String, Object>> parsedRows = new ArrayList<>();
                for (JsonNode r : rowsNode) {
                    if (r == null) continue;
                    if (r.isArray()) {
                        Map<String, Object> rowMap = new LinkedHashMap<>();
                        for (int i = 0; i < r.size(); i++) {
                            String col = (i < headers.size() && !headers.get(i).isEmpty())
                                    ? headers.get(i) : ("col_" + (i + 1));
                            rowMap.put(col, coercePageCell(r.get(i)));
                        }
                        if (!rowMap.isEmpty()) parsedRows.add(rowMap);
                    } else if (r.isObject()) {
                        parsedRows.add(flattenJsonObject(r));
                    }
                }
                if (!parsedRows.isEmpty()) {
                    tIdx++;
                    String caption = tbl.path("caption").asText("").trim();
                    String label = caption.isEmpty() ? ("页面表格" + tIdx) : ("页面表格:" + cap(caption, 32));
                    int sourceTotal = tbl.path("totalRows").asInt(tbl.path("sourceTotal").asInt(parsedRows.size()));
                    registered.add(aggregator.storeTableRows(label, parsedRows, Math.max(sourceTotal, parsedRows.size())));
                }
            }
        }

        // 2) pageContext.custom: 优先提取开发者通过 registerContext 注册的结构化对象数组
        JsonNode custom = pageCtx.get("custom");
        if (custom != null && !custom.isNull()) {
            ingestCustomNode(custom, "页面数据", aggregator, registered, 0);
        }
        return registered;
    }

    private static void ingestCustomNode(JsonNode node, String prefix, AssistantDataAggregator aggregator,
                                         List<ObjectNode> registered, int depth) {
        if (node == null || node.isNull() || registered.size() >= 8 || depth > 2) return;
        if (node.isArray()) {
            if (isRecordObjectArray(node)) {
                List<Map<String, Object>> rows = extractRowsFromArray(node);
                if (!rows.isEmpty()) {
                    registered.add(aggregator.storeTableRows(prefix, rows, rows.size()));
                }
                return;
            }
            int idx = 0;
            for (JsonNode item : node) {
                if (registered.size() >= 8) break;
                idx++;
                if (item.isArray() && isRecordObjectArray(item)) {
                    List<Map<String, Object>> rows = extractRowsFromArray(item);
                    if (!rows.isEmpty()) {
                        registered.add(aggregator.storeTableRows(prefix + idx, rows, rows.size()));
                    }
                } else if (item.isObject()) {
                    ingestCustomNode(item, prefix, aggregator, registered, depth + 1);
                }
            }
        } else if (node.isObject()) {
            var it = node.fields();
            while (it.hasNext() && registered.size() < 8) {
                var e = it.next();
                String key = e.getKey();
                JsonNode val = e.getValue();
                if (val == null || val.isNull()) continue;
                if (val.isArray() && isRecordObjectArray(val)) {
                    List<Map<String, Object>> rows = extractRowsFromArray(val);
                    if (!rows.isEmpty()) {
                        registered.add(aggregator.storeTableRows(prefix + ":" + cap(key, 32), rows, rows.size()));
                    }
                } else if (val.isObject() && depth < 2) {
                    ingestCustomNode(val, prefix + ":" + cap(key, 24), aggregator, registered, depth + 1);
                }
            }
        }
    }

    private static boolean isRecordObjectArray(JsonNode arr) {
        if (arr == null || !arr.isArray() || arr.isEmpty()) return false;
        int objCount = 0;
        int nestedArrayObjCount = 0;
        for (JsonNode item : arr) {
            if (item == null || item.isNull()) continue;
            if (!item.isObject()) return false;
            objCount++;
            // 如果数组元素本身像一个容器对象（所有值都是嵌套数组/对象），则拆开其内部字段而不是把容器当单行记录
            boolean hasScalar = false;
            boolean hasRecordArrayChild = false;
            var fit = item.fields();
            while (fit.hasNext()) {
                JsonNode fv = fit.next().getValue();
                if (fv.isValueNode()) hasScalar = true;
                else if (fv.isArray() && !fv.isEmpty() && fv.get(0).isObject()) hasRecordArrayChild = true;
            }
            if (hasRecordArrayChild && (!hasScalar || arr.size() == 1)) nestedArrayObjCount++;
        }
        return objCount > 0 && nestedArrayObjCount < objCount;
    }

    private static List<Map<String, Object>> extractListRows(JsonNode tree) {
        if (tree == null || tree.isNull()) return List.of();
        if (tree.isArray()) return extractRowsFromArray(tree);
        if (!tree.isObject()) return List.of();
        for (String key : List.of("rows", "items", "list", "records")) {
            JsonNode child = tree.get(key);
            if (child != null && child.isArray()) return extractRowsFromArray(child);
        }
        return List.of();
    }

    private static List<Map<String, Object>> extractRowsFromArray(JsonNode arr) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (arr == null || !arr.isArray()) return out;
        for (JsonNode item : arr) {
            if (item == null || item.isNull()) continue;
            if (item.isObject()) out.add(flattenJsonObject(item));
            else out.add(Map.of("value", coercePageCell(item)));
        }
        return out;
    }

    private static Map<String, Object> flattenJsonObject(JsonNode obj) {
        Map<String, Object> map = new LinkedHashMap<>();
        var it = obj.fields();
        while (it.hasNext()) {
            var e = it.next();
            JsonNode v = e.getValue();
            if (v != null && v.isObject() && v.size() <= 8) {
                var sub = v.fields();
                while (sub.hasNext()) {
                    var se = sub.next();
                    map.put(e.getKey() + "." + se.getKey(), coercePageCell(se.getValue()));
                }
            } else {
                map.put(e.getKey(), coercePageCell(v));
            }
        }
        return map;
    }

    private static Object coercePageCell(JsonNode v) {
        if (v == null || v.isNull()) return null;
        if (v.isNumber()) return v.decimalValue();
        if (v.isBoolean()) return v.booleanValue();
        if (v.isTextual()) {
            String s = v.asText().trim();
            if (!s.isEmpty() && s.length() <= 24 && NUMERIC_CELL_RE.matcher(s).matches()) {
                // 避免把前导零编号（如 "00123"）错转为数字
                String unsigned = (s.startsWith("+") || s.startsWith("-")) ? s.substring(1) : s;
                if (!(unsigned.length() > 1 && unsigned.startsWith("0") && unsigned.charAt(1) != '.')) {
                    try {
                        return new java.math.BigDecimal(s.replace(",", ""));
                    } catch (NumberFormatException ignored) { }
                }
            }
            return s;
        }
        if (v.isArray()) {
            List<String> parts = new ArrayList<>();
            for (JsonNode n : v) parts.add(n.asText(""));
            return String.join(", ", parts);
        }
        return v.toString();
    }

    private List<Map<String, Object>> listEnabledBitables(String ws, boolean enabled) {
        if (!enabled || connectors == null) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (var c : connectors.listEnabledForWorkspace(ws)) {
            if ("feishu_bitable".equals(String.valueOf(c.get("kind")))) out.add(c);
        }
        return out;
    }

    private void checkRateLimit(String appId, String uid) {
        String key = "app-ast:" + appId + ":" + (uid == null ? "anon" : uid);
        if (rateLimit != null) {
            rateLimit.check(key, PER_MINUTE, 60, "ASSISTANT_RATE_LIMITED", "提问太频繁，请稍等片刻再试");
            return;
        }
        long now = System.currentTimeMillis();
        Deque<Long> q = localCalls.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && now - q.peekFirst() > 60_000L) q.pollFirst();
            if (q.size() >= PER_MINUTE) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "ASSISTANT_RATE_LIMITED", "提问太频繁，请稍等片刻再试");
            }
            q.addLast(now);
        }
    }

    private static ObjectNode tool(String name, String desc, ObjectNode props, String... required) {
        ObjectNode t = Json.obj().put("type", "function");
        ObjectNode fn = Json.obj().put("name", name).put("description", desc);
        ObjectNode params = fn.putObject("parameters").put("type", "object");
        params.set("properties", props);
        if (required != null && required.length > 0) {
            ArrayNode req = params.putArray("required");
            for (String r : required) req.add(r);
        }
        t.set("function", fn);
        return t;
    }

    private static void mergeToolCalls(ArrayNode acc, JsonNode deltas) {
        for (JsonNode d : deltas) {
            int idx = d.path("index").asInt(0);
            while (acc.size() <= idx) acc.addObject();
            ObjectNode cur = (ObjectNode) acc.get(idx);
            String id = d.path("id").asText("");
            if (!id.isEmpty()) cur.put("id", id);
            cur.put("type", "function");
            ObjectNode fn = cur.has("function") ? (ObjectNode) cur.get("function") : cur.putObject("function");
            String name = d.path("function").path("name").asText("");
            if (!name.isEmpty()) fn.put("name", name);
            String args = d.path("function").path("arguments").asText("");
            if (!args.isEmpty()) fn.put("arguments", fn.path("arguments").asText("") + args);
        }
    }

    private static void normalizeToolCalls(ArrayNode toolCalls) {
        for (int i = 0; i < toolCalls.size(); i++) {
            if (!(toolCalls.get(i) instanceof ObjectNode cur)) continue;
            if (cur.path("id").asText("").isBlank()) cur.put("id", "call_" + i);
            cur.put("type", "function");
            ObjectNode fn = cur.has("function") && cur.get("function").isObject()
                    ? (ObjectNode) cur.get("function") : cur.putObject("function");
            if (fn.path("arguments").asText("").trim().isEmpty()) fn.put("arguments", "{}");
        }
    }

    public static String toolLabel(String name, String argsJson) {
        JsonNode args = Json.obj();
        try { if (argsJson != null && !argsJson.isBlank()) args = Json.read(argsJson); } catch (Exception ignored) { }
        return switch (name == null ? "" : name) {
            case "cloud_list_tables" -> "正在查看应用云表结构…";
            case "cloud_query" -> "正在查询云表「" + cap(args.path("table").asText(""), 24) + "」…";
            case "cloud_aggregate" -> "正在对云表「" + cap(args.path("table").asText(""), 24) + "」执行精确聚合…";
            case "source_list" -> "正在检查应用已绑定的数据源…";
            case "source_query" -> "正在查询数据源「" + cap(args.path("key").asText(args.path("sourceKey").asText("")), 28) + "」…";
            case "bitable_list" -> "正在拉取飞书多维表格数据…";
            case "mcp_call" -> "正在检索企业知识库「" + cap(args.path("server").asText(""), 24) + "」…";
            case "aggregate_dataset" -> "正在用精确统计引擎汇总与对比数据…";
            case "compare_periods" -> "正在用精确统计引擎执行跨期对比与归因拆解…";
            default -> "正在分析处理…";
        };
    }

    private static String cleanStepLabel(String raw) {
        return raw.replaceFirst("^正在", "").replaceAll("[…\\.]+$", "").trim();
    }

    /** 如实描述云表查询所用的当前调用者身份标签（区分访客本人、预览角色、作者/管理员与匿名公开视图）。 */
    public static String resolveCloudAuthLabel(CloudPolicy.Who who, boolean publishedScope) {
        if (who == null || who.anonymous()) {
            return "访客公开视图";
        }
        boolean hasRoles = who.roles() != null && !who.roles().isEmpty();
        String rolesText = hasRoles ? String.join("/", who.roles()) : "";
        String roleSuffix = hasRoles ? "，角色：" + rolesText : "";
        String login = who.loginName() == null || who.loginName().isBlank() ? "已登录用户" : who.loginName();
        if (!publishedScope && "preview".equals(who.via())) {
            if (hasRoles) {
                return "预览身份（按所选角色权限：" + rolesText + "）";
            }
            if (who.admin() || who.consoleAdmin()) {
                return "作者/管理员权限（预览：" + login + "）";
            }
            return "预览身份（" + login + "）";
        }
        if (who.admin() || who.consoleAdmin()) {
            return "作者/管理员权限（" + login + roleSuffix + "）";
        }
        return "当前访客本人权限（" + login + roleSuffix + "）";
    }

    /** 构造逐源溯源条目，显式携带实际凭据身份（authIdentity/authLabel）与覆盖范围（totalRows/returnedRows/partial）。 */
    public static Map<String, Object> buildProvenanceSource(
            String name, String kind, Integer rows,
            Integer totalRows, Integer returnedRows, boolean partial,
            String scope, String authIdentity, String authLabel) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("kind", kind);
        if (rows != null) m.put("rows", rows);
        if (totalRows != null) m.put("totalRows", totalRows);
        if (returnedRows != null) m.put("returnedRows", returnedRows);
        if (partial || totalRows != null || returnedRows != null) m.put("partial", partial);
        m.put("scope", scope);
        if (authIdentity != null && !authIdentity.isBlank()) m.put("authIdentity", authIdentity);
        if (authLabel != null && !authLabel.isBlank()) m.put("authLabel", authLabel);
        return m;
    }

    private static boolean extractUpstreamHasMore(JsonNode node) {
        if (node == null || !node.isObject()) return false;
        if (node.path("has_more").asBoolean(false) || node.path("hasMore").asBoolean(false)) return true;
        JsonNode data = node.get("data");
        return data != null && data.isObject()
                && (data.path("has_more").asBoolean(false) || data.path("hasMore").asBoolean(false));
    }

    private static int extractUpstreamTotal(JsonNode node) {
        if (node == null || !node.isObject()) return -1;
        for (String key : List.of("total", "totalCount", "total_count", "totalElements", "totalRows")) {
            JsonNode v = node.get(key);
            if (v != null && v.isNumber()) {
                int iv = v.asInt(-1);
                if (iv >= 0) return iv;
            }
        }
        JsonNode data = node.get("data");
        if (data != null && data.isObject()) {
            for (String key : List.of("total", "totalCount", "total_count", "totalElements", "totalRows")) {
                JsonNode v = data.get(key);
                if (v != null && v.isNumber()) {
                    int iv = v.asInt(-1);
                    if (iv >= 0) return iv;
                }
            }
        }
        return -1;
    }

    private static List<Map<String, Object>> dedupProvenance(List<Map<String, Object>> list) {
        Map<String, Map<String, Object>> map = new LinkedHashMap<>();
        synchronized (list) {
            for (var item : list) {
                String key = item.get("kind") + ":" + item.get("name") + ":" + item.getOrDefault("authIdentity", "");
                Map<String, Object> prev = map.get(key);
                if (prev == null) {
                    map.put(key, new LinkedHashMap<>(item));
                } else {
                    boolean prevPartial = Boolean.TRUE.equals(prev.get("partial"));
                    boolean nextPartial = Boolean.TRUE.equals(item.get("partial"));
                    Map<String, Object> merged = new LinkedHashMap<>(item);
                    if (prevPartial && !nextPartial) {
                        merged.put("partial", true);
                        if (prev.get("totalRows") != null) merged.put("totalRows", prev.get("totalRows"));
                        if (prev.get("returnedRows") != null) merged.put("returnedRows", prev.get("returnedRows"));
                    }
                    map.put(key, merged);
                }
            }
        }
        return new ArrayList<>(map.values());
    }

    /** 将 cloud_query / cloud_aggregate 的 where 字段值序列化为查询参数字符串（支持 JSON 数组 → 逗号分隔，适配 __in）。 */
    public static String serializeWhereValue(JsonNode v) {
        if (v == null || v.isNull()) return "";
        if (v.isArray()) {
            List<String> parts = new ArrayList<>(v.size());
            for (JsonNode item : v) {
                if (item == null || item.isNull()) continue;
                String s = item.asText("").trim();
                if (!s.isEmpty()) parts.add(s);
            }
            return String.join(",", parts);
        }
        return v.asText("");
    }

    /** 规范化 cloud_aggregate 参数：支持 dateGroupBy {field, grain} → {column, unit} 以及 where 数组值 → 逗号分隔串。 */
    public static ObjectNode normalizeCloudAggregateSpec(JsonNode rawSpec) {
        if (rawSpec == null || !rawSpec.isObject()) return Json.obj();
        ObjectNode spec = ((ObjectNode) rawSpec).deepCopy();
        JsonNode where = spec.get("where");
        if (where != null && where.isObject()) {
            ObjectNode wObj = (ObjectNode) where;
            List<String> keys = new ArrayList<>();
            wObj.fieldNames().forEachRemaining(keys::add);
            for (String k : keys) {
                JsonNode val = wObj.get(k);
                if (val != null && val.isArray()) {
                    wObj.put(k, serializeWhereValue(val));
                }
            }
        }
        JsonNode dgb = spec.get("dateGroupBy");
        if (dgb != null && dgb.isObject()) {
            normalizeDateGroupByEntry((ObjectNode) dgb);
        } else if (dgb != null && dgb.isArray()) {
            for (JsonNode item : dgb) {
                if (item != null && item.isObject()) {
                    normalizeDateGroupByEntry((ObjectNode) item);
                }
            }
        }
        return spec;
    }

    private static void normalizeDateGroupByEntry(ObjectNode entry) {
        if (entry.has("field") && entry.get("field").isTextual() && !entry.has("column")) {
            entry.put("column", entry.get("field").asText("").trim());
            entry.remove("field");
        }
        if (entry.has("grain") && entry.get("grain").isTextual()
                && !entry.has("unit") && !entry.has("granularity") && !entry.has("by")) {
            entry.put("unit", entry.get("grain").asText("").trim());
            entry.remove("grain");
        }
    }

    /** 基于 aggregate_dataset 精确输出构造前端系统渲染用的 verified_metric 结构化载荷。 */
    public static ObjectNode buildVerifiedMetricFromAggregate(JsonNode args, ObjectNode agg) {
        if (agg == null || agg.has("error")) return null;
        int matchedRows = agg.path("matchedRows").asInt(0);
        int returnedRows = agg.path("returnedRows").asInt(agg.path("totalRows").asInt(matchedRows));
        int rawRowCount = agg.path("rawRowCount").asInt(returnedRows);
        boolean hasMore = agg.path("hasMore").asBoolean(false);
        boolean sourceTotalUnknown = agg.path("sourceTotalUnknown").asBoolean(false);
        int sourceTotalRows = sourceTotalUnknown
                ? -1
                : Math.max(returnedRows, agg.path("sourceTotalRows").asInt(agg.path("sourceTotal").asInt(returnedRows)));
        boolean truncated = agg.path("truncated").asBoolean(agg.path("truncatedSource").asBoolean(
                hasMore || sourceTotalUnknown || (!sourceTotalUnknown && returnedRows < sourceTotalRows)));
        String sourceLabel = agg.path("sourceLabel").asText("").trim();
        String table = sourceLabel.replaceFirst("^(?:云表聚合:|云表:|数据源:|页面表格:|飞书多维表格:)", "").trim();

        JsonNode reqMetrics = args == null ? null : args.get("metrics");
        String primaryOp = "count";
        String primaryField = null;
        String primaryAlias = "count";
        if (reqMetrics != null && reqMetrics.isArray() && !reqMetrics.isEmpty() && reqMetrics.get(0).isObject()) {
            JsonNode m0 = reqMetrics.get(0);
            primaryOp = m0.path("op").asText("count").trim().toLowerCase(Locale.ROOT);
            String f = m0.path("field").asText("").trim();
            primaryField = f.isEmpty() ? null : f;
            String a = m0.path("alias").asText("").trim();
            primaryAlias = a.isEmpty() ? (primaryField == null ? primaryOp : primaryOp + "_" + primaryField) : a;
        }

        ObjectNode vm = Json.obj();
        boolean isCount = "count".equals(primaryOp);
        boolean isAdditive = isCount || "sum".equals(primaryOp);
        vm.put("aggregationOp", primaryOp);
        String countMode = agg.path("countMode").asText(isCount ? (primaryField == null ? "row_count" : "non_blank_field_count") : "");
        if (isCount) {
            vm.put("label", "count".equals(primaryAlias) ? "匹配记录数" : primaryAlias);
            vm.put("value", matchedRows);
            vm.put("unit", "条");
            vm.put("countMode", countMode);
            if (primaryField != null) {
                vm.put("nonBlankField", primaryField);
                JsonNode nb = agg.path("metricTotals").get(primaryAlias);
                if (nb != null && nb.isNumber()) {
                    vm.set("nonBlankCount", nb.deepCopy());
                }
            }
        } else {
            vm.put("label", primaryAlias);
            JsonNode tot = agg.path("metricTotals").get(primaryAlias);
            if (tot != null && tot.isNumber()) vm.set("value", tot.deepCopy());
            else vm.putNull("value");
            vm.put("unit", "distinct_count".equals(primaryOp) ? "个" : "");
            JsonNode nnc = agg.path("metricModes").path(primaryAlias).get("nonNullCount");
            if (nnc != null && nnc.isNumber()) {
                vm.set("nonNullCount", nnc.deepCopy());
            }
            if ("avg".equals(primaryOp)) {
                vm.put("weighted", true);
                vm.put("aggregationNote", "按全部命中行非空数值加权计算的全局均值");
            }
        }
        vm.put("matchedRows", matchedRows);
        vm.put("grandTotal", agg.path("grandTotal").asInt(matchedRows));
        vm.put("rawRowCount", rawRowCount);
        if (sourceTotalUnknown) {
            vm.putNull("totalRows");
            vm.putNull("sourceTotalRows");
        } else {
            vm.put("totalRows", sourceTotalRows);
            vm.put("sourceTotalRows", sourceTotalRows);
        }
        vm.put("returnedRows", returnedRows);
        vm.put("hasMore", hasMore);
        vm.put("sourceTotalUnknown", sourceTotalUnknown);
        vm.put("truncated", truncated);

        List<String> groupCols = new ArrayList<>();
        if (args != null && args.has("groupBy") && args.get("groupBy").isArray()) {
            for (JsonNode g : args.get("groupBy")) {
                String gs = g.asText("").trim();
                if (!gs.isEmpty()) groupCols.add(gs);
            }
        }
        String dateGrain = args == null ? "" : args.path("dateGrain").asText("").trim();
        String dateField = args == null ? "" : args.path("dateField").asText("").trim();
        if (!dateGrain.isEmpty() && !dateField.isEmpty() && !groupCols.contains(dateField)) {
            groupCols.add(0, dateField);
        }
        ArrayNode gbArr = vm.putArray("groupBy");
        for (String g : groupCols) gbArr.add(g);

        int rawRowSize = agg.path("rows").isArray() ? agg.path("rows").size() : 0;
        int groupCount = groupCols.isEmpty() ? 0 : agg.path("groupCount").asInt(rawRowSize);
        int returnedGroupCount = groupCols.isEmpty() ? 0 : agg.path("returnedGroupCount").asInt(rawRowSize);
        boolean groupTruncated = !groupCols.isEmpty()
                && agg.path("groupTruncated").asBoolean(agg.path("truncatedGroups").asBoolean(returnedGroupCount < groupCount));
        boolean partial = agg.path("partial").asBoolean(truncated || hasMore || sourceTotalUnknown || groupTruncated);
        vm.put("groupCount", groupCount);
        vm.put("returnedGroupCount", returnedGroupCount);
        vm.put("groupTruncated", groupTruncated);
        vm.put("partial", partial);
        if (partial) {
            String note = agg.path("coverageNote").asText("").trim();
            if (note.isEmpty()) {
                note = AssistantDataAggregator.buildCoverageNote(sourceLabel, truncated, hasMore, sourceTotalUnknown,
                        returnedRows, sourceTotalRows, groupTruncated, returnedGroupCount, groupCount, matchedRows);
            }
            if (note != null && !note.isBlank()) vm.put("coverageNote", note);
        }

        ArrayNode groupsArr = vm.putArray("groups");
        if (!groupCols.isEmpty() && agg.path("rows").isArray()) {
            int maxGroups = Math.min(20, agg.path("rows").size());
            for (int i = 0; i < maxGroups; i++) {
                JsonNode r = agg.path("rows").get(i);
                List<String> kParts = new ArrayList<>(groupCols.size());
                for (String g : groupCols) kParts.add(r.path(g).asText("（空）"));
                ObjectNode gi = groupsArr.addObject();
                gi.put("key", String.join(" / ", kParts));
                JsonNode gv = r.get(primaryAlias);
                if (gv != null && gv.isNumber()) gi.set("value", gv.deepCopy());
                else gi.put("value", 0);
            }
            if (isAdditive) {
                if (isCount) {
                    vm.put("groupSum", agg.path("groupCountSum").asInt(matchedRows));
                } else {
                    JsonNode tot = agg.path("metricTotals").get(primaryAlias);
                    if (tot != null && tot.isNumber()) vm.set("groupSum", tot.deepCopy());
                }
                vm.put("groupSumMatchesTotal", agg.path("groupSumMatchesTotal").asBoolean(true));
            }
        }

        String[] filterAndDate = summarizeFilters(args == null ? null : args.get("filters"));
        vm.put("filterSummary", filterAndDate[0]);
        vm.put("dateScope", filterAndDate[1]);
        vm.put("sourceTool", "aggregate_dataset");
        vm.put("table", table.isEmpty() ? sourceLabel : table);
        return vm;
    }

    /** 基于 cloud_aggregate 精确输出构造前端系统渲染用的 verified_metric 结构化载荷（绝不对分组 avg/min/max 求和）。 */
    public static ObjectNode buildVerifiedMetricFromCloudAggregate(String table, JsonNode spec, List<Map<String, Object>> rows) {
        if (rows == null) return null;
        boolean hasCountCol = rows.stream().anyMatch(r -> r != null && r.containsKey("count") && r.get("count") != null);
        long countSum = 0L;
        if (hasCountCol) {
            for (Map<String, Object> r : rows) {
                BigDecimal d = AssistantDataAggregator.toDecimal(r == null ? null : r.get("count"));
                if (d != null) countSum += d.longValue();
            }
        }
        String primaryOp = null;
        String primaryCol = null;
        if (spec != null) {
            for (String fn : List.of("sum", "avg", "min", "max")) {
                if (spec.path(fn).isArray() && !spec.path(fn).isEmpty()) {
                    String colName = spec.path(fn).get(0).asText("").trim();
                    if (!colName.isEmpty()) {
                        primaryOp = fn;
                        primaryCol = fn + "_" + colName;
                        break;
                    }
                }
            }
        }
        if (primaryCol == null && hasCountCol) {
            primaryOp = "count";
            primaryCol = "count";
        }
        if (primaryCol == null && !rows.isEmpty() && rows.get(0) != null) {
            for (String k : rows.get(0).keySet()) {
                for (String fn : List.of("sum", "avg", "min", "max")) {
                    if (k != null && k.startsWith(fn + "_") && k.length() > fn.length() + 1) {
                        primaryOp = fn;
                        primaryCol = k;
                        break;
                    }
                }
                if (primaryCol != null) break;
            }
        }
        if (primaryCol == null && rows.isEmpty() && (spec == null || spec.path("count").asBoolean(true))) {
            primaryOp = "count";
            primaryCol = "count";
        }
        if (primaryCol == null || primaryOp == null) return null;

        List<String> groupCols = new ArrayList<>();
        if (spec != null && spec.path("groupBy").isArray()) {
            for (JsonNode g : spec.get("groupBy")) {
                String gs = g.asText("").trim();
                if (!gs.isEmpty()) groupCols.add(gs);
            }
        }
        if (spec != null && spec.has("dateGroupBy") && spec.get("dateGroupBy").isObject()) {
            JsonNode dgb = spec.get("dateGroupBy");
            if (dgb.has("column") && dgb.get("column").isTextual()) {
                String col = dgb.hasNonNull("alias") && !dgb.path("alias").asText("").isBlank()
                        ? dgb.path("alias").asText("").trim()
                        : dgb.path("column").asText("").trim();
                if (!col.isEmpty() && !groupCols.contains(col)) groupCols.add(col);
            } else {
                dgb.fieldNames().forEachRemaining(k -> { if (!groupCols.contains(k)) groupCols.add(k); });
            }
        }

        int groupCount = groupCols.isEmpty() ? 0 : rows.size();
        int returnedGroupCount = groupCols.isEmpty() ? 0 : Math.min(rows.size(), MAX_CLOUD_AGG_ROWS);
        boolean hitDbCap = !groupCols.isEmpty() && rows.size() >= CLOUD_AGG_DB_GROUP_CAP;
        boolean groupTruncated = !groupCols.isEmpty() && (rows.size() > MAX_CLOUD_AGG_ROWS || hitDbCap);
        boolean truncated = hitDbCap;
        boolean partial = truncated || groupTruncated;
        long matchedRowCount = hasCountCol ? countSum : rows.size();

        ObjectNode vm = Json.obj();
        vm.put("aggregationOp", primaryOp);
        boolean isCount = "count".equals(primaryOp);
        boolean isSum = "sum".equals(primaryOp);
        boolean isAdditive = isCount || isSum;
        if (isCount) {
            vm.put("label", "匹配记录数");
            vm.put("value", countSum);
            vm.put("unit", "条");
            vm.put("countMode", "row_count");
        } else {
            vm.put("label", primaryCol);
            vm.put("unit", "");
            switch (primaryOp) {
                case "sum" -> {
                    BigDecimal sumVal = BigDecimal.ZERO;
                    boolean any = false;
                    for (Map<String, Object> r : rows) {
                        BigDecimal d = AssistantDataAggregator.toDecimal(r == null ? null : r.get(primaryCol));
                        if (d != null) { sumVal = sumVal.add(d); any = true; }
                    }
                    putCleanDecimal(vm, "value", any ? sumVal : BigDecimal.ZERO);
                }
                case "min" -> {
                    BigDecimal minVal = null;
                    for (Map<String, Object> r : rows) {
                        BigDecimal d = AssistantDataAggregator.toDecimal(r == null ? null : r.get(primaryCol));
                        if (d != null && (minVal == null || d.compareTo(minVal) < 0)) minVal = d;
                    }
                    putCleanDecimal(vm, "value", minVal);
                }
                case "max" -> {
                    BigDecimal maxVal = null;
                    for (Map<String, Object> r : rows) {
                        BigDecimal d = AssistantDataAggregator.toDecimal(r == null ? null : r.get(primaryCol));
                        if (d != null && (maxVal == null || d.compareTo(maxVal) > 0)) maxVal = d;
                    }
                    putCleanDecimal(vm, "value", maxVal);
                }
                case "avg" -> {
                    if (rows.size() == 1) {
                        BigDecimal single = AssistantDataAggregator.toDecimal(rows.get(0) == null ? null : rows.get(0).get(primaryCol));
                        putCleanDecimal(vm, "value", single);
                        vm.put("weighted", hasCountCol);
                    } else if (hasCountCol) {
                        BigDecimal weightedSum = BigDecimal.ZERO;
                        BigDecimal totalWeight = BigDecimal.ZERO;
                        boolean missingWeight = false;
                        for (Map<String, Object> r : rows) {
                            BigDecimal d = AssistantDataAggregator.toDecimal(r == null ? null : r.get(primaryCol));
                            if (d == null) continue;
                            BigDecimal w = AssistantDataAggregator.toDecimal(r.get("count"));
                            if (w == null || w.compareTo(BigDecimal.ZERO) <= 0) {
                                missingWeight = true;
                                break;
                            }
                            weightedSum = weightedSum.add(d.multiply(w));
                            totalWeight = totalWeight.add(w);
                        }
                        if (!missingWeight && totalWeight.compareTo(BigDecimal.ZERO) > 0) {
                            BigDecimal avgVal = weightedSum.divide(totalWeight, 4, RoundingMode.HALF_UP);
                            putCleanDecimal(vm, "value", avgVal);
                            vm.put("weighted", true);
                            vm.put("aggregationNote", "按各组行数（count）加权计算的全局均值");
                        } else {
                            vm.putNull("value");
                            vm.put("weighted", false);
                            vm.put("totalOmitted", true);
                            vm.put("aggregationNote", "缺少完整分组行数权重（count），已省略全局汇总值以免误将分组均值相加");
                        }
                    } else {
                        vm.putNull("value");
                        vm.put("weighted", false);
                        vm.put("totalOmitted", true);
                        vm.put("aggregationNote", "缺少各组行数权重（count），已省略全局汇总值以免误将分组均值相加");
                    }
                }
                default -> vm.putNull("value");
            }
        }
        vm.put("matchedRows", matchedRowCount);
        vm.put("grandTotal", matchedRowCount);
        vm.put("rawRowCount", matchedRowCount);
        vm.put("totalRows", matchedRowCount);
        vm.put("sourceTotalRows", matchedRowCount);
        vm.put("returnedRows", matchedRowCount);
        vm.put("hasMore", false);
        vm.put("sourceTotalUnknown", false);
        vm.put("groupCount", groupCount);
        vm.put("returnedGroupCount", returnedGroupCount);
        vm.put("truncated", truncated);
        vm.put("groupTruncated", groupTruncated);
        vm.put("partial", partial);
        if (hitDbCap) {
            vm.put("coverageNote", "分组数达到数据库上限（" + CLOUD_AGG_DB_GROUP_CAP + " 组），结果可能仅覆盖部分数据，不可当成全量结论");
        } else if (groupTruncated) {
            vm.put("coverageNote", "分组仅返回前 " + returnedGroupCount + " / 共 " + groupCount + " 组");
        }

        ArrayNode gbArr = vm.putArray("groupBy");
        for (String g : groupCols) gbArr.add(g);

        ArrayNode groupsArr = vm.putArray("groups");
        if (!groupCols.isEmpty()) {
            int maxGroups = Math.min(20, rows.size());
            for (int i = 0; i < maxGroups; i++) {
                Map<String, Object> r = rows.get(i);
                List<String> kParts = new ArrayList<>(groupCols.size());
                for (String g : groupCols) {
                    Object rv = r == null ? null : r.get(g);
                    kParts.add(rv == null ? "（空）" : String.valueOf(rv));
                }
                ObjectNode gi = groupsArr.addObject();
                gi.put("key", String.join(" / ", kParts));
                BigDecimal gv = AssistantDataAggregator.toDecimal(r == null ? null : r.get(primaryCol));
                putCleanDecimal(gi, "value", gv != null ? gv : BigDecimal.ZERO);
            }
            if (isAdditive && vm.has("value") && vm.get("value").isNumber()) {
                vm.set("groupSum", vm.get("value").deepCopy());
                vm.put("groupSumMatchesTotal", !hitDbCap);
            }
        }

        String[] whereAndDate = summarizeWhere(spec == null ? null : spec.get("where"));
        vm.put("filterSummary", whereAndDate[0]);
        vm.put("dateScope", whereAndDate[1]);
        vm.put("sourceTool", "cloud_aggregate");
        vm.put("table", table == null ? "" : table);
        return vm;
    }

    private static void putCleanDecimal(ObjectNode node, String field, BigDecimal val) {
        if (val == null) {
            node.putNull(field);
            return;
        }
        BigDecimal norm = val.stripTrailingZeros();
        if (norm.scale() <= 0) {
            try {
                node.put(field, norm.longValueExact());
                return;
            } catch (ArithmeticException ignored) { }
        }
        node.put(field, norm.setScale(Math.min(4, Math.max(0, norm.scale())), RoundingMode.HALF_UP).doubleValue());
    }

    private static String[] summarizeFilters(JsonNode filters) {
        if (filters == null || !filters.isArray() || filters.isEmpty()) return new String[]{"全量", ""};
        List<String> parts = new ArrayList<>();
        List<String> dates = new ArrayList<>();
        for (JsonNode f : filters) {
            if (f == null || !f.isObject()) continue;
            String field = f.path("field").asText("").trim();
            String op = f.path("op").asText("eq").trim().toLowerCase(Locale.ROOT);
            JsonNode val = f.get("value");
            String sym = switch (op) {
                case "eq", "=" -> "=";
                case "ne", "!=", "<>" -> "!=";
                case "gt", ">" -> ">";
                case "gte", ">=" -> ">=";
                case "lt", "<" -> "<";
                case "lte", "<=" -> "<=";
                case "contains" -> "包含";
                case "not_contains" -> "不包含";
                case "in" -> "∈";
                case "not_in" -> "∉";
                case "not_empty" -> "非空";
                case "is_empty" -> "为空";
                default -> op;
            };
            String valStr = ("not_empty".equals(op) || "is_empty".equals(op))
                    ? ""
                    : (val == null ? "" : (val.isArray() ? "[" + serializeWhereValue(val) + "]" : val.asText("")));
            parts.add(valStr.isEmpty() ? field + " " + sym : field + " " + sym + " " + valStr);
            if (isDateLikeFieldOrValue(field, valStr) && !valStr.isEmpty()) {
                dates.add(valStr);
            }
        }
        String dateScope = dates.isEmpty() ? "" : (dates.size() == 1 ? dates.get(0) : dates.get(0) + " ~ " + dates.get(dates.size() - 1));
        return new String[]{parts.isEmpty() ? "全量" : String.join("；", parts), dateScope};
    }

    private static String[] summarizeWhere(JsonNode where) {
        if (where == null || !where.isObject() || where.isEmpty()) return new String[]{"全量", ""};
        List<String> parts = new ArrayList<>();
        List<String> dates = new ArrayList<>();
        var it = where.fields();
        while (it.hasNext()) {
            var e = it.next();
            String k = e.getKey();
            String v = serializeWhereValue(e.getValue());
            String col = k;
            String sym = "=";
            int idx = k.lastIndexOf("__");
            if (idx > 0) {
                String suf = k.substring(idx + 2);
                col = k.substring(0, idx);
                sym = switch (suf) {
                    case "ne" -> "!=";
                    case "gte" -> ">=";
                    case "lte" -> "<=";
                    case "gt" -> ">";
                    case "lt" -> "<";
                    case "like" -> "包含";
                    case "in" -> "∈";
                    default -> { col = k; yield "="; }
                };
            }
            parts.add(col + " " + sym + " " + v);
            if (isDateLikeFieldOrValue(col, v) && !v.isEmpty()) dates.add(v);
        }
        String dateScope = dates.isEmpty() ? "" : (dates.size() == 1 ? dates.get(0) : dates.get(0) + " ~ " + dates.get(dates.size() - 1));
        return new String[]{parts.isEmpty() ? "全量" : String.join("；", parts), dateScope};
    }

    private static boolean isDateLikeFieldOrValue(String field, String val) {
        String lf = field == null ? "" : field.toLowerCase(Locale.ROOT);
        if (lf.contains("date") || lf.contains("day") || lf.contains("time") || lf.endsWith("_at")
                || lf.contains("日期") || lf.contains("时间")) return true;
        return val != null && val.matches("^\\d{4}-\\d{2}(?:-\\d{2})?$");
    }

    private record ProseNumberSpan(int numStart, int numEnd, String rawNum, BigDecimal value, boolean chinese) {}

    /** 解析常见简体中文基数词（零/一/二/两/三/…/十/十二/二十三/一百零五/两千等）；非规范单数返回 null。 */
    static BigDecimal parseChineseInteger(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        if ("零".equals(s) || "〇".equals(s)) return BigDecimal.ZERO;
        long total = 0;
        long section = 0;
        long digit = -1;
        boolean seenAny = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int d = switch (c) {
                case '零', '〇' -> 0;
                case '一' -> 1;
                case '二', '两' -> 2;
                case '三' -> 3;
                case '四' -> 4;
                case '五' -> 5;
                case '六' -> 6;
                case '七' -> 7;
                case '八' -> 8;
                case '九' -> 9;
                default -> -1;
            };
            if (d >= 0) {
                if (digit > 0) return null;
                digit = d;
                seenAny = true;
                continue;
            }
            long unit = switch (c) {
                case '十' -> 10;
                case '百' -> 100;
                case '千' -> 1000;
                case '万' -> 10000;
                default -> -1;
            };
            if (unit < 0) return null;
            seenAny = true;
            if (unit == 10000) {
                section += (digit > 0 ? digit : 0);
                if (section == 0) return null;
                total += section * 10000L;
                section = 0;
                digit = -1;
            } else {
                long mult = digit < 0 ? (unit == 10 ? 1 : -1) : (digit == 0 ? -1 : digit);
                if (mult < 0) return null;
                section += mult * unit;
                digit = -1;
            }
        }
        if (!seenAny) return null;
        total += section + (digit > 0 ? digit : 0);
        return BigDecimal.valueOf(total);
    }

    /**
     * DIRECT_LOOKUP 服务端单一权威结论核验与原地纠偏：
     * - 检查模型正文里的主计数结论（含阿拉伯数字、中文数字「两条/二条/三条/四项/零条」以及零值否定表述「没有待处理记录/无待处理/均为已处理」）
     *   是否与服务端精确聚合得到的 verifiedMetric（matchedRows / grandTotal）一致；
     * - 若已一致返回 null；
     * - 若矛盾则返回**完整的单一权威正文**（原地替换矛盾的主计数，绝不破坏日期 2026-12-06、行 ID id 13、设备号 EQ-A2、
     *   序号“第 2 条”及正确的分组小计如“甲班 2 条、乙班 1 条”）；若正文含同段两个冲突数字、零值否定矛盾或分组明细错误，
     *   则直接生成干净的单一核验结论，杜绝同一气泡同时出现矛盾双结论。
     */
    public static String reconcileProseWithVerifiedMetric(String prose, List<ObjectNode> verifiedMetrics) {
        if (prose == null || prose.isBlank() || verifiedMetrics == null || verifiedMetrics.isEmpty()) return null;
        if (prose.contains(":::")) return null;
        ObjectNode target = null;
        for (int i = verifiedMetrics.size() - 1; i >= 0; i--) {
            ObjectNode vm = verifiedMetrics.get(i);
            if (vm != null && vm.has("countMode") && !vm.path("countMode").asText("").isBlank()) {
                target = vm;
                break;
            }
        }
        if (target == null) return null;
        long expected = target.path("matchedRows").asLong(-1L);
        if (expected < 0) return null;
        long totalRows = target.path("totalRows").isNumber() ? target.path("totalRows").asLong(-1L) : -1L;
        long sourceTotalRows = target.path("sourceTotalRows").isNumber() ? target.path("sourceTotalRows").asLong(totalRows) : totalRows;
        long returnedRows = target.path("returnedRows").isNumber() ? target.path("returnedRows").asLong(-1L) : -1L;
        String unit = target.path("unit").asText("条");
        if (unit.isBlank()) unit = "条";

        String countMode = target.path("countMode").asText("");
        boolean hasDistinctNonBlank = "non_blank_field_count".equals(countMode)
                && target.has("nonBlankCount") && target.get("nonBlankCount").isNumber()
                && target.path("nonBlankCount").asLong() != expected;
        Long nonBlankCount = hasDistinctNonBlank ? target.path("nonBlankCount").asLong() : null;
        String nonBlankField = target.path("nonBlankField").asText("").trim();

        Map<String, BigDecimal> verifiedGroups = new LinkedHashMap<>();
        JsonNode groupsNode = target.path("groups");
        if (groupsNode.isArray()) {
            for (JsonNode g : groupsNode) {
                String k = g.path("key").asText("").trim();
                BigDecimal v = AssistantDataAggregator.toDecimal(g.has("value") ? g.get("value").asText("") : null);
                if (!k.isEmpty() && v != null) {
                    verifiedGroups.put(k, v);
                }
            }
        }
        List<String> sortedGroupKeys = new ArrayList<>(verifiedGroups.keySet());
        sortedGroupKeys.sort((a, b) -> Integer.compare(b.length(), a.length()));

        List<ProseNumberSpan> headlineClaims = new ArrayList<>();
        List<ProseNumberSpan> generalClaims = new ArrayList<>();
        Set<String> seenHeadlineSpans = new HashSet<>();
        Set<String> seenGeneralSpans = new HashSet<>();
        boolean subGroupContradicts = false;

        // 1a) 阿拉伯数字带量词主计数短语（共 2 条 / 还有 **2** 条 / 合计 2 项 / 也就是 2 条 ...）
        Matcher mHead = PROSE_HEADLINE_TOTAL_RE.matcher(prose);
        while (mHead.find()) {
            int kwStart = mHead.start(1);
            int numStart = mHead.start(3);
            int numEnd = mHead.end(3);
            BigDecimal d = AssistantDataAggregator.toDecimal(mHead.group(3));
            if (d == null) continue;
            if (isProtectedNumberContext(prose, mHead.start(2), numStart, nonBlankCount, d, expected, totalRows)) continue;
            String leadGroup = findLeadingGroupKey(prose, kwStart, sortedGroupKeys);
            if (leadGroup == null) {
                leadGroup = findLeadingGroupKey(prose, mHead.start(2), sortedGroupKeys);
            }
            if (leadGroup != null) {
                BigDecimal gv = verifiedGroups.get(leadGroup);
                if (gv != null && d.compareTo(gv) != 0) subGroupContradicts = true;
                continue;
            }
            headlineClaims.add(new ProseNumberSpan(numStart, numEnd, mHead.group(3), d, false));
            seenHeadlineSpans.add(numStart + ":" + numEnd);
        }

        // 1b) 中文数字带量词主计数短语（还有两条 / 共二条 / 剩下两条 / 有三条 / 还有零条 ...）
        Matcher mCnHead = PROSE_CN_HEADLINE_TOTAL_RE.matcher(prose);
        while (mCnHead.find()) {
            int kwStart = mCnHead.start(1);
            int tokenStart = mCnHead.start(2);
            int numStart = mCnHead.start(3);
            int numEnd = mCnHead.end(3);
            String spanKey = numStart + ":" + numEnd;
            if (seenHeadlineSpans.contains(spanKey)) continue;
            BigDecimal d = parseChineseInteger(mCnHead.group(3));
            if (d == null) continue;
            if (isProtectedChineseNumberContext(prose, tokenStart, numStart, mCnHead.group(3), mCnHead.group(5), true, nonBlankCount, d, expected, totalRows)) continue;
            String leadGroup = findLeadingGroupKey(prose, kwStart, sortedGroupKeys);
            if (leadGroup == null) {
                leadGroup = findLeadingGroupKey(prose, tokenStart, sortedGroupKeys);
            }
            if (leadGroup != null) {
                BigDecimal gv = verifiedGroups.get(leadGroup);
                if (gv != null && d.compareTo(gv) != 0) subGroupContradicts = true;
                continue;
            }
            headlineClaims.add(new ProseNumberSpan(numStart, numEnd, mCnHead.group(3), d, true));
            seenHeadlineSpans.add(spanKey);
        }

        // 2a) 阿拉伯数字裸主计数短语（共 2 / 剩余 2 / 合计 2 / 数量：2）
        Matcher mBare = PROSE_HEADLINE_BARE_RE.matcher(prose);
        while (mBare.find()) {
            int kwStart = mBare.start(1);
            int numStart = mBare.start(3);
            int numEnd = mBare.end(3);
            if (seenHeadlineSpans.contains(numStart + ":" + numEnd)) continue;
            BigDecimal d = AssistantDataAggregator.toDecimal(mBare.group(3));
            if (d == null) continue;
            if (isProtectedNumberContext(prose, mBare.start(2), numStart, nonBlankCount, d, expected, totalRows)) continue;
            String leadGroup = findLeadingGroupKey(prose, kwStart, sortedGroupKeys);
            if (leadGroup != null) {
                BigDecimal gv = verifiedGroups.get(leadGroup);
                if (gv != null && d.compareTo(gv) != 0) subGroupContradicts = true;
                continue;
            }
            headlineClaims.add(new ProseNumberSpan(numStart, numEnd, mBare.group(3), d, false));
            seenHeadlineSpans.add(numStart + ":" + numEnd);
        }

        // 2b) 中文数字裸主计数短语（剩余两 / 共二 / 数量：三）
        Matcher mCnBare = PROSE_CN_HEADLINE_BARE_RE.matcher(prose);
        while (mCnBare.find()) {
            int kwStart = mCnBare.start(1);
            int tokenStart = mCnBare.start(2);
            int numStart = mCnBare.start(3);
            int numEnd = mCnBare.end(3);
            String spanKey = numStart + ":" + numEnd;
            if (seenHeadlineSpans.contains(spanKey)) continue;
            BigDecimal d = parseChineseInteger(mCnBare.group(3));
            if (d == null) continue;
            if (isProtectedChineseNumberContext(prose, tokenStart, numStart, mCnBare.group(3), "", true, nonBlankCount, d, expected, totalRows)) continue;
            String leadGroup = findLeadingGroupKey(prose, kwStart, sortedGroupKeys);
            if (leadGroup != null) {
                BigDecimal gv = verifiedGroups.get(leadGroup);
                if (gv != null && d.compareTo(gv) != 0) subGroupContradicts = true;
                continue;
            }
            headlineClaims.add(new ProseNumberSpan(numStart, numEnd, mCnBare.group(3), d, true));
            seenHeadlineSpans.add(spanKey);
        }

        // 3a) 全部阿拉伯数字带量词计数（过滤分组小计、日期/ID/设备码/序号与显式非空计数说明）
        Matcher mAll = PROSE_COUNT_CLAIM_RE.matcher(prose);
        while (mAll.find()) {
            int tokenStart = mAll.start(1);
            int numStart = mAll.start(2);
            int numEnd = mAll.end(2);
            String spanKey = numStart + ":" + numEnd;
            BigDecimal d = AssistantDataAggregator.toDecimal(mAll.group(2));
            if (d == null) continue;
            if (isProtectedNumberContext(prose, tokenStart, numStart, nonBlankCount, d, expected, totalRows)) continue;
            String leadGroup = findLeadingGroupKey(prose, tokenStart, sortedGroupKeys);
            if (leadGroup != null) {
                BigDecimal gv = verifiedGroups.get(leadGroup);
                if (gv != null && d.compareTo(gv) != 0) subGroupContradicts = true;
                continue;
            }
            if (seenGeneralSpans.add(spanKey)) {
                generalClaims.add(new ProseNumberSpan(numStart, numEnd, mAll.group(2), d, false));
            }
        }

        // 3b) 全部中文数字带量词计数（如 四项 / 零条 / 两条，过滤序数/指示词/惯用语如 这一条/再试一次）
        Matcher mCnAll = PROSE_CN_COUNT_CLAIM_RE.matcher(prose);
        while (mCnAll.find()) {
            int tokenStart = mCnAll.start(1);
            int numStart = mCnAll.start(2);
            int numEnd = mCnAll.end(2);
            String spanKey = numStart + ":" + numEnd;
            BigDecimal d = parseChineseInteger(mCnAll.group(2));
            if (d == null) continue;
            if (isProtectedChineseNumberContext(prose, tokenStart, numStart, mCnAll.group(2), mCnAll.group(4), false, nonBlankCount, d, expected, totalRows)) continue;
            String leadGroup = findLeadingGroupKey(prose, tokenStart, sortedGroupKeys);
            if (leadGroup != null) {
                BigDecimal gv = verifiedGroups.get(leadGroup);
                if (gv != null && d.compareTo(gv) != 0) subGroupContradicts = true;
                continue;
            }
            if (seenGeneralSpans.add(spanKey)) {
                generalClaims.add(new ProseNumberSpan(numStart, numEnd, mCnAll.group(2), d, true));
            }
        }

        boolean zeroNegationContradicts = expected > 0 && PROSE_ZERO_NEGATION_RE.matcher(prose).find();

        BigDecimal expDec = BigDecimal.valueOf(expected);
        Set<BigDecimal> backgroundTotals = new HashSet<>();
        if (totalRows >= 0) backgroundTotals.add(BigDecimal.valueOf(totalRows));
        if (sourceTotalRows >= 0) backgroundTotals.add(BigDecimal.valueOf(sourceTotalRows));
        if (returnedRows >= 0) backgroundTotals.add(BigDecimal.valueOf(returnedRows));

        boolean mentionsExpected = headlineClaims.stream().anyMatch(c -> c.value().compareTo(expDec) == 0)
                || generalClaims.stream().anyMatch(c -> c.value().compareTo(expDec) == 0);
        if (!mentionsExpected && !subGroupContradicts && expected == 0
                && headlineClaims.isEmpty() && generalClaims.isEmpty()
                && prose.matches("(?s).*(没有|暂无|无待处理|无未处理|无记录|零条|为空).*")) {
            return null;
        }
        List<ProseNumberSpan> badHeadlines = new ArrayList<>();
        for (ProseNumberSpan hc : headlineClaims) {
            if (hc.value().compareTo(expDec) != 0 && !isInBigDecimalSet(backgroundTotals, hc.value())) {
                badHeadlines.add(hc);
            }
        }
        List<ProseNumberSpan> badGeneral = new ArrayList<>();
        for (ProseNumberSpan gc : generalClaims) {
            if (gc.value().compareTo(expDec) != 0 && !isInBigDecimalSet(backgroundTotals, gc.value())) {
                badGeneral.add(gc);
            }
        }

        boolean dualConflictingNumbers = mentionsExpected && (!badHeadlines.isEmpty() || !badGeneral.isEmpty());
        boolean contradicted = subGroupContradicts
                || zeroNegationContradicts
                || dualConflictingNumbers
                || (!mentionsExpected && (!generalClaims.isEmpty() || !headlineClaims.isEmpty()))
                || !badHeadlines.isEmpty();
        if (!contradicted) return null;

        // 分组小计错误、零值否定矛盾或同段出现两个冲突数字 → 直接输出干净单一权威结论，确保正文/卡片/历史/导出唯一口径
        if (subGroupContradicts || zeroNegationContradicts || dualConflictingNumbers) {
            return buildCanonicalConclusion(target);
        }

        List<ProseNumberSpan> targets = !badHeadlines.isEmpty() ? badHeadlines : badGeneral;
        if (targets.isEmpty()) {
            return buildCanonicalConclusion(target);
        }

        Set<BigDecimal> distinctBadVals = new HashSet<>();
        for (ProseNumberSpan sp : targets) {
            distinctBadVals.add(sp.value().stripTrailingZeros());
        }
        // 多处互不相同的错误计数（语义含混/混乱），安全回退到单一权威结论
        if (distinctBadVals.size() > 1) {
            return buildCanonicalConclusion(target);
        }

        Map<Integer, ProseNumberSpan> byStart = new TreeMap<>(Collections.reverseOrder());
        for (ProseNumberSpan sp : targets) {
            byStart.put(sp.numStart(), sp);
        }
        StringBuilder rewritten = new StringBuilder(prose);
        int lastStart = Integer.MAX_VALUE;
        for (ProseNumberSpan sp : byStart.values()) {
            if (sp.numEnd() > lastStart) continue;
            String core = (sp.rawNum().contains(",") && expected >= 1000)
                    ? String.format(Locale.US, "%,d", expected)
                    : String.valueOf(expected);
            String replacement = core;
            if (sp.chinese()) {
                boolean needLeadingSpace = sp.numStart() > 0 && isSpacingNeededBeforeDigit(prose.charAt(sp.numStart() - 1));
                boolean needTrailingSpace = sp.numEnd() < prose.length() && isSpacingNeededAfterDigit(prose.charAt(sp.numEnd()));
                replacement = (needLeadingSpace ? " " : "") + core + (needTrailingSpace ? " " : "");
            }
            rewritten.replace(sp.numStart(), sp.numEnd(), replacement);
            lastStart = sp.numStart();
        }
        String out = rewritten.toString();

        if (hasDistinctNonBlank && !out.contains("非空")) {
            String fieldTag = nonBlankField.isEmpty() ? "" : " `" + nonBlankField + "`";
            out = insertInlineClause(out, "（其中字段" + fieldTag + " 非空计数为 " + nonBlankCount + " " + unit + "）");
        }
        if (target.path("partial").asBoolean(false) && !out.contains("部分")
                && (sourceTotalRows <= 0 || !out.contains(String.valueOf(sourceTotalRows)))) {
            String scopeClause = buildCompactPartialClause(target);
            if (scopeClause != null) out = insertInlineClause(out, scopeClause);
        }
        return out;
    }

    private static boolean isSpacingNeededBeforeDigit(char ch) {
        return !Character.isWhitespace(ch) && ch != '*' && ch != '`' && ch != '(' && ch != '（'
                && ch != ':' && ch != '：' && ch != '，' && ch != ',' && ch != '。' && ch != '；';
    }

    private static boolean isSpacingNeededAfterDigit(char ch) {
        return !Character.isWhitespace(ch) && ch != '*' && ch != '`' && ch != ')' && ch != '）'
                && ch != '，' && ch != ',' && ch != '。' && ch != '；' && ch != '！' && ch != '!' && ch != '？' && ch != '?';
    }

    /** 构造干净、单一、无矛盾的权威结论（当原文语义混乱、零值否定、双数冲突或分组明细也错误时使用）。 */
    private static String buildCanonicalConclusion(ObjectNode target) {
        long expected = target.path("matchedRows").asLong(0L);
        String unit = target.path("unit").asText("条");
        if (unit.isBlank()) unit = "条";
        StringBuilder sb = new StringBuilder();
        sb.append("共 **").append(expected).append("** ").append(unit);
        String filterSummary = target.path("filterSummary").asText("").trim();
        if (!filterSummary.isEmpty() && !"全量".equals(filterSummary)) {
            sb.append("（按当前筛选条件核验：").append(filterSummary).append("）");
        } else {
            sb.append("（按当前筛选条件核验）");
        }
        if ("non_blank_field_count".equals(target.path("countMode").asText("")) && target.has("nonBlankCount")) {
            String nbf = target.path("nonBlankField").asText("").trim();
            long nbc = target.path("nonBlankCount").asLong(0L);
            if (nbc != expected) {
                sb.append("；其中字段").append(nbf.isEmpty() ? "" : " `" + nbf + "`")
                        .append(" 非空计数为 ").append(nbc).append(" ").append(unit);
            }
        }
        JsonNode groups = target.path("groups");
        if (groups.isArray() && !groups.isEmpty()) {
            List<String> gp = new ArrayList<>();
            for (int i = 0; i < Math.min(8, groups.size()); i++) {
                JsonNode g = groups.get(i);
                gp.add(g.path("key").asText("") + " " + g.path("value").asText("0") + " " + unit);
            }
            sb.append("；分组明细：").append(String.join("、", gp));
        }
        if (target.path("partial").asBoolean(false)) {
            boolean rowTrunc = target.path("truncated").asBoolean(false);
            boolean unknownTotal = target.path("sourceTotalUnknown").asBoolean(false);
            long ret = target.path("returnedRows").asLong(-1L);
            long src = target.path("sourceTotalRows").isNumber() ? target.path("sourceTotalRows").asLong(-1L) : -1L;
            String covNote = target.path("coverageNote").asText("").trim();
            if (unknownTotal && !covNote.isEmpty()) {
                sb.append("；注：").append(covNote);
            } else if (rowTrunc && ret >= 0 && src > ret) {
                sb.append("；注：仅统计部分数据（已取 ").append(ret).append(" / 共 ").append(src).append(" 行）");
            } else if (target.path("groupTruncated").asBoolean(false)) {
                long rg = target.path("returnedGroupCount").asLong(-1L);
                long gc = target.path("groupCount").asLong(-1L);
                sb.append("；注：分组已截断（已返回 ").append(rg).append(" / 共 ").append(gc).append(" 组）");
            } else if (!covNote.isEmpty()) {
                sb.append("；注：").append(covNote);
            } else {
                sb.append("；注：仅统计部分数据");
            }
        }
        sb.append("。");
        return sb.toString();
    }

    private static String buildCompactPartialClause(ObjectNode target) {
        boolean rowTrunc = target.path("truncated").asBoolean(false);
        boolean unknownTotal = target.path("sourceTotalUnknown").asBoolean(false);
        long ret = target.path("returnedRows").asLong(-1L);
        long src = target.path("sourceTotalRows").isNumber() ? target.path("sourceTotalRows").asLong(-1L) : -1L;
        if (unknownTotal) {
            String covNote = target.path("coverageNote").asText("").trim();
            if (!covNote.isEmpty()) return "（" + covNote + "）";
            return ret >= 0 ? "（仅获取当前分页 " + ret + " 行，总条数未知，以下统计仅为部分数据）" : "（仅覆盖部分数据，总条数未知）";
        }
        if (rowTrunc && ret >= 0 && src > ret) {
            return "（仅覆盖已返回的 " + ret + " / 共 " + src + " 行部分数据）";
        }
        if (target.path("groupTruncated").asBoolean(false)) {
            long rg = target.path("returnedGroupCount").asLong(-1L);
            long gc = target.path("groupCount").asLong(-1L);
            return "（分组仅返回前 " + rg + " / 共 " + gc + " 组部分数据）";
        }
        return "（仅覆盖部分数据）";
    }

    private static boolean isProtectedNumberContext(String prose, int tokenStart, int numStart,
                                                    Long nonBlankCount, BigDecimal parsedVal,
                                                    long expected, long totalRows) {
        if (tokenStart > 0) {
            char prev = prose.charAt(tokenStart - 1);
            if (Character.isLetterOrDigit(prev) && prev < 128) return true;
            if (prev == '-' || prev == '/' || prev == '.' || prev == '_' || prev == '#') return true;
        }
        String before = prose.substring(Math.max(0, tokenStart - 18), tokenStart);
        if (ID_OR_ORDINAL_PREFIX_RE.matcher(before).find()) return true;
        if (numStart > tokenStart) {
            String between = prose.substring(tokenStart, numStart).replace("*", "");
            if (ID_OR_ORDINAL_PREFIX_RE.matcher(between).find()) return true;
        }
        if (nonBlankCount != null && parsedVal != null) {
            String near = prose.substring(Math.max(0, tokenStart - 20), tokenStart);
            if (near.contains("非空") && parsedVal.compareTo(BigDecimal.valueOf(nonBlankCount)) == 0) {
                return true;
            }
        }
        if (parsedVal != null && totalRows > expected && parsedVal.compareTo(BigDecimal.valueOf(totalRows - expected)) == 0) {
            String nearComp = prose.substring(Math.max(0, tokenStart - 12), tokenStart);
            if (COMPLEMENT_STATUS_PREFIX_RE.matcher(nearComp).find()
                    && !nearComp.contains("未处理") && !nearComp.contains("待处理") && !nearComp.contains("没处理")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isProtectedChineseNumberContext(String prose, int tokenStart, int numStart,
                                                           String rawCn, String unit, boolean hasHeadlineVerb,
                                                           Long nonBlankCount, BigDecimal parsedVal,
                                                           long expected, long totalRows) {
        if (isProtectedNumberContext(prose, tokenStart, numStart, nonBlankCount, parsedVal, expected, totalRows)) {
            return true;
        }
        String before = prose.substring(Math.max(0, tokenStart - 8), tokenStart);
        if (CN_PROTECTED_PREFIX_RE.matcher(before).find()) return true;
        if (!hasHeadlineVerb && "一".equals(rawCn) && ("次".equals(unit) || "个".equals(unit) || "条".equals(unit))) {
            if (CN_ONE_IDIOM_VERB_RE.matcher(before).find()) return true;
        }
        return false;
    }

    private static String findLeadingGroupKey(String prose, int pos, List<String> sortedGroupKeys) {
        if (sortedGroupKeys.isEmpty() || pos <= 0) return null;
        int clauseStart = Math.max(0, pos - 40);
        for (int i = pos - 1; i >= clauseStart; i--) {
            char ch = prose.charAt(i);
            if (ch == '，' || ch == ',' || ch == '、' || ch == '。' || ch == '；' || ch == ';'
                    || ch == '\n' || ch == '！' || ch == '!' || ch == '？' || ch == '?') {
                clauseStart = i + 1;
                break;
            }
        }
        String seg = prose.substring(clauseStart, pos).trim();
        seg = seg.replaceAll("[\\s:：*`（(【\\[]+$", "");
        String strippedConn = seg.replaceAll("(?:共有|还有|剩余|待处理|未处理|没处理|有|共|剩|为|是|含|约|占)+$", "")
                .replaceAll("[\\s:：*`（(【\\[]+$", "");
        for (String key : sortedGroupKeys) {
            if (endsWithBoundedKey(seg, key) || endsWithBoundedKey(strippedConn, key)) {
                return key;
            }
        }
        return null;
    }

    private static boolean endsWithBoundedKey(String text, String key) {
        if (text.isEmpty() || key.isEmpty() || !text.endsWith(key)) return false;
        int idx = text.length() - key.length();
        if (idx > 0 && key.charAt(0) < 128 && Character.isLetterOrDigit(key.charAt(0))) {
            char before = text.charAt(idx - 1);
            if (before < 128 && (Character.isLetterOrDigit(before) || before == '_' || before == '-')) {
                return false;
            }
        }
        return true;
    }

    private static boolean isInBigDecimalSet(Set<BigDecimal> set, BigDecimal target) {
        for (BigDecimal item : set) {
            if (item.compareTo(target) == 0) return true;
        }
        return false;
    }

    private static String insertInlineClause(String text, String clause) {
        int nl = text.indexOf('\n');
        String first = nl >= 0 ? text.substring(0, nl) : text;
        String rest = nl >= 0 ? text.substring(nl) : "";
        String trimmed = first.stripTrailing();
        String trailingWs = first.substring(trimmed.length());
        if (!trimmed.isEmpty()) {
            char last = trimmed.charAt(trimmed.length() - 1);
            if (last == '。' || last == '！' || last == '!' || last == '.' || last == '；' || last == ';') {
                return trimmed.substring(0, trimmed.length() - 1) + clause + last + trailingWs + rest;
            }
        }
        return trimmed + clause + trailingWs + rest;
    }

    /** {@link #reconcileProseWithVerifiedMetric(String, List)} 的兼容别名：返回单一权威纠偏正文（一致时返回 null）。 */
    public static String buildVerifiedNumberPrefixOrNote(String prose, List<ObjectNode> verifiedMetrics) {
        return reconcileProseWithVerifiedMetric(prose, verifiedMetrics);
    }

    private static List<Map<String, Object>> buildTableScopes(List<Map<String, Object>> readableTables) {
        if (readableTables == null || readableTables.isEmpty()) return List.of();
        List<Map<String, Object>> out = new ArrayList<>(readableTables.size());
        for (var t : readableTables) {
            if (t == null) continue;
            String name = t.get("name") == null ? "" : String.valueOf(t.get("name"));
            if (name.isEmpty()) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("table", name);
            if (t.get("policy") instanceof JsonNode pol && pol.isObject()) {
                String preset = pol.path("preset").asText("").trim();
                if (!preset.isEmpty()) item.put("preset", preset);
                String ownerField = pol.path("ownerField").asText("").trim();
                if (!ownerField.isEmpty()) item.put("ownerField", ownerField);
                String assigneeField = pol.path("assigneeField").asText("").trim();
                if (!assigneeField.isEmpty()) item.put("assigneeField", assigneeField);
                JsonNode readAllRoles = pol.get("readAllRoles");
                if (readAllRoles != null && readAllRoles.isArray() && !readAllRoles.isEmpty()) {
                    List<String> rr = new ArrayList<>();
                    readAllRoles.forEach(n -> {
                        String s = n.asText("").trim();
                        if (!s.isEmpty()) rr.add(s);
                    });
                    if (!rr.isEmpty()) item.put("readAllRoles", rr);
                }
            }
            out.add(item);
        }
        return out;
    }

    private static String formatTablePromptLine(Map<String, Object> t) {
        StringBuilder line = new StringBuilder();
        line.append("- `").append(t.get("name")).append("`");
        Object descObj = t.get("description");
        if (descObj != null && !String.valueOf(descObj).isBlank()) {
            line.append("（").append(cap(String.valueOf(descObj).trim(), 80)).append("）");
        }
        line.append("：").append(cap(Json.write(t.get("columns")), 320));
        if (t.get("policy") instanceof JsonNode pol && pol.isObject()) {
            List<String> permParts = new ArrayList<>();
            String preset = pol.path("preset").asText("").trim();
            if (!preset.isEmpty()) permParts.add("preset=" + preset);
            String ownerField = pol.path("ownerField").asText("").trim();
            if (!ownerField.isEmpty()) permParts.add("ownerField=" + ownerField);
            String assigneeField = pol.path("assigneeField").asText("").trim();
            if (!assigneeField.isEmpty()) permParts.add("assigneeField=" + assigneeField);
            JsonNode readAllRoles = pol.get("readAllRoles");
            if (readAllRoles != null && readAllRoles.isArray() && !readAllRoles.isEmpty()) {
                permParts.add("readAllRoles=" + serializeWhereValue(readAllRoles));
            }
            if (!permParts.isEmpty()) {
                line.append(" | 权限：").append(String.join(", ", permParts));
            }
            JsonNode fields = pol.get("fields");
            if (fields != null && fields.isObject()) {
                List<String> enumParts = new ArrayList<>();
                var fit = fields.fields();
                while (fit.hasNext()) {
                    var fe = fit.next();
                    JsonNode enumNode = fe.getValue() == null ? null : fe.getValue().get("enum");
                    if (enumNode != null && enumNode.isArray() && !enumNode.isEmpty()) {
                        enumParts.add(fe.getKey() + "∈[" + serializeWhereValue(enumNode) + "]");
                    }
                }
                if (!enumParts.isEmpty()) {
                    line.append(" | 枚举：").append(cap(String.join("；", enumParts), 240));
                }
            }
            JsonNode transitions = pol.get("transitions");
            if (transitions != null && transitions.isObject() && !transitions.isEmpty()) {
                line.append(" | 状态流转：").append(cap(Json.write(transitions), 260));
            }
        }
        return line.toString();
    }

    private List<Map<String, Object>> filterReadableTables(String appId, List<Map<String, Object>> tables, CloudPolicy.Who who, boolean publishedScope) {
        if (tables == null || tables.isEmpty()) return List.of();
        if (who != null && (who.admin() || who.consoleAdmin())) return tables;
        List<Map<String, Object>> out = new ArrayList<>(tables.size());
        for (var t : tables) {
            String name = t.get("name") == null ? "" : String.valueOf(t.get("name"));
            if (!name.isEmpty() && cloud.canReadTable(appId, name, who, publishedScope)) {
                out.add(t);
            }
        }
        return out;
    }

    private static String cap(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
