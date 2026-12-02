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
import com.tcl.csot.zhiye.service.llm.LlmRoute;
import com.tcl.csot.zhiye.service.llm.LlmRouter;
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
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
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
    private static final int MAX_PAGE_CONTEXT_CHARS = 8_000;
    private static final int MAX_TOOL_ROUNDS = 10;
    private static final int MAX_TOKENS_QA = 2400;
    private static final int MAX_TOKENS_REPORT = 8192;
    private static final int PER_MINUTE = 40;
    private static final Pattern REPORT_INTENT = Pattern.compile(
            "(报告|研报|复盘|总结|汇报|简报|导出|word|pdf|docx)", Pattern.CASE_INSENSITIVE);
    private static final Pattern BLOCK_OPEN_RE = Pattern.compile("(?m)^:::(kpi|chart|table|callout|report|next)\\s*$");
    private static final Pattern BLOCK_CLOSE_RE = Pattern.compile("(?m)^:::\\s*$");
    private static final Pattern STYLE_OR_SVG_TAG = Pattern.compile(
            "<(style|svg)[^>]*>[\\s\\S]*?</\\1>", Pattern.CASE_INSENSITIVE);
    private final Map<String, String> repoBriefCache = new ConcurrentHashMap<>();

    private static final class CompatFlags {
        boolean disableFastThinking;
        boolean disableReasoningEffort;
        boolean disableStreamOptions;
    }

    private record RoundReadResult(
            ArrayNode toolCalls,
            String text,
            String thinking,
            String finishReason,
            long tokens,
            String streamError
    ) {}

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

    /** 显式推送研报摘要卡片到已绑定的飞书群（由用户在报告卡片上手动点击触发）。 */
    public Map<String, Object> pushReportToFeishu(String appId, CloudPolicy.Who who, JsonNode body) {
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
        String visitorLogin = who == null ? null : who.loginName();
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
        boolean wantsReport = REPORT_INTENT.matcher(userText).find();
        ArrayNode tools = buildToolDefs(cloudOn, !boundSources.isEmpty(), !wsBitables.isEmpty(), !allowedMcpKeys.isEmpty());
        ArrayNode msgs = buildMessages(app, cfg, who, cloudOn, boundSources, wsBitables, allowedMcpKeys, pageCtx, reqBody.get("history"), userText, !tools.isEmpty(), wantsReport);

        AssistantDataAggregator aggregator = new AssistantDataAggregator();
        List<Map<String, Object>> provenance = Collections.synchronizedList(new ArrayList<>());
        if (pageCtx != null && pageCtx.isObject() && !pageCtx.isEmpty()) {
            String pt = pageCtx.path("title").asText("").trim();
            provenance.add(provItem(pt.isEmpty() ? "当前页面数据" : "页面：" + cap(pt, 30), "page", null, "当前屏幕可见内容"));
        }

        StringBuilder answer = new StringBuilder();
        long totalTokens = 0;
        int emptyRetries = 0;
        int streamRetries = 0;
        int maxTokens = wantsReport ? MAX_TOKENS_REPORT : MAX_TOKENS_QA;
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
                        String msg = "PROVIDER_QUOTA".equals(KimiClient.codeFor(res.statusCode(), errBody))
                                ? "应用作者的模型配额已用完，请稍后再试"
                                : "模型服务暂时不可用（HTTP " + res.statusCode() + "），请点击「重试」再试一次";
                        sink.emit("error", Json.obj().put("code", "AI_UNAVAILABLE").put("message", msg));
                        return;
                    }
                    readRes = readSseRound(res, cancelled, answer, sink, true);
                } catch (java.io.IOException ioEx) {
                    if (cancelled.getAsBoolean()) return;
                    if (streamRetries < 1) {
                        streamRetries++;
                        log.warn("应用内 AI 助手流式读取中断，准备自动重试 app={} round={} err={}", appId, round, ioEx.getMessage());
                        if (answer.length() > 0) {
                            answer.setLength(0);
                            sink.emit("reset_delta", Json.obj());
                        }
                        sink.emit("status", Json.obj().put("label", "模型连接短暂波动，正在自动续接…"));
                        Thread.sleep(500);
                        round--;
                        continue;
                    }
                    throw ioEx;
                }

                totalTokens = Math.max(totalTokens, readRes.tokens());
                if (cancelled.getAsBoolean()) return;

                if (readRes.streamError() != null && readRes.text().isEmpty() && readRes.toolCalls().isEmpty()) {
                    if (streamRetries < 1) {
                        streamRetries++;
                        log.warn("应用内 AI 助手流内报错，自动重试一次 app={} round={} err={}", appId, round, readRes.streamError());
                        sink.emit("status", Json.obj().put("label", "上游服务短暂抖动，正在自动重试…"));
                        Thread.sleep(600);
                        round--;
                        continue;
                    }
                    recordAssistantError(app, route, 502, round, "STREAM_ERROR", readRes.streamError());
                    sink.emit("error", Json.obj().put("code", "AI_UNAVAILABLE").put("message", "模型响应中断：" + cap(readRes.streamError(), 120) + "，可点击「重试」"));
                    return;
                }

                ArrayNode toolCalls = readRes.toolCalls();
                String roundText = readRes.text();
                String roundThinking = readRes.thinking();

                if (toolCalls.isEmpty()) {
                    if (roundText.isEmpty()) {
                        if (emptyRetries < 2 && answer.length() == 0) {
                            emptyRetries++;
                            log.warn("应用内 AI 助手空响应，第 {} 次自动重试 app={} round={} finish={}", emptyRetries, appId, round, readRes.finishReason());
                            sink.emit("status", Json.obj().put("label", "正在重新组织分析结果…"));
                            Thread.sleep(400);
                            round--;
                            continue;
                        }
                        recordAssistantError(app, route, 200, round, "EMPTY_ANSWER", "finish_reason=" + readRes.finishReason() + ", thinkingLen=" + roundThinking.length());
                        sink.emit("error", Json.obj().put("code", "EMPTY_ANSWER").put("message", "模型这次没有输出正文，请点击「重试」再试一次。"));
                        return;
                    }
                    if (answer.length() == 0) {
                        answer.append(roundText);
                        sink.emit("delta", Json.obj().put("text", roundText));
                    }
                    // 若长报告因 max_tokens 截断或存在未闭合的 :::report / :::chart / :::table 块，服务端自动无缝续写 1 次，免用户手打「继续」
                    if (("length".equalsIgnoreCase(readRes.finishReason()) || hasUnclosedVisualBlock(answer.toString())) && !cancelled.getAsBoolean()) {
                        sink.emit("status", Json.obj().put("label", "内容较长，正在自动续写补全…"));
                        ArrayNode contMsgs = msgs.deepCopy();
                        contMsgs.addObject().put("role", "assistant").put("content", answer.toString());
                        contMsgs.addObject().put("role", "user")
                                .put("content", "请紧接上文中断的位置直接继续输出剩余内容，保持 JSON 与 Markdown 语法完整并以 ::: 闭合，不要重复已输出的部分。");
                        try {
                            HttpResponse<InputStream> contRes = sendWithCompatRetry(app.workspaceId(), route, contMsgs, null, maxTokens, compat);
                            if (contRes.statusCode() < 400) {
                                RoundReadResult contRead = readSseRound(contRes, cancelled, answer, sink, false);
                                totalTokens = Math.max(totalTokens, contRead.tokens());
                            } else {
                                try (InputStream ignored = contRes.body()) { ignored.readAllBytes(); }
                            }
                        } catch (Exception contEx) {
                            log.warn("应用内 AI 助手自动续写失败（保留已生成正文）app={}: {}", appId, contEx.getMessage());
                        }
                    }
                    emitProvenanceAndDone(sink, provenance, who, totalTokens, appId, uid);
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
                    sink.emit("status", Json.obj().put("label", label));
                    ToolExecResult tr = execTool(app, cfg, who, visitorLogin, origin, cloudOn, boundSources,
                            wsBitables, allowedMcpKeys, aggregator, provenance, fn, argsRaw);
                    sink.emit("step_done", Json.obj().put("label", cleanStepLabel(label)).put("detail", tr.summary()));
                    msgs.addObject().put("role", "tool").put("tool_call_id", id).put("content", tr.output());
                } else {
                    // 多数据源 / 多工具并发执行，显著缩短总查询耗时
                    sink.emit("status", Json.obj().put("label", "正在并行查询 " + toolCalls.size() + " 项数据…"));
                    List<CompletableFuture<ToolExecResult>> futures = new ArrayList<>(toolCalls.size());
                    List<String> ids = new ArrayList<>(toolCalls.size());
                    List<String> labels = new ArrayList<>(toolCalls.size());
                    for (JsonNode call : toolCalls) {
                        String id = call.path("id").asText("");
                        String fn = call.path("function").path("name").asText("");
                        String argsRaw = call.path("function").path("arguments").asText("{}");
                        ids.add(id);
                        labels.add(toolLabel(fn, argsRaw));
                        CompletableFuture<ToolExecResult> fut = new CompletableFuture<>();
                        Threads.start("ast-tool", () -> {
                            try {
                                fut.complete(execTool(app, cfg, who, visitorLogin, origin, cloudOn, boundSources,
                                        wsBitables, allowedMcpKeys, aggregator, provenance, fn, argsRaw));
                            } catch (Throwable t) {
                                fut.complete(new ToolExecResult("工具执行异常：" + cap(String.valueOf(t.getMessage()), 200), "执行异常"));
                            }
                        });
                        futures.add(fut);
                    }
                    for (int i = 0; i < futures.size(); i++) {
                        if (cancelled.getAsBoolean()) return;
                        ToolExecResult tr = futures.get(i).join();
                        sink.emit("step_done", Json.obj().put("label", cleanStepLabel(labels.get(i))).put("detail", tr.summary()));
                        msgs.addObject().put("role", "tool").put("tool_call_id", ids.get(i)).put("content", tr.output());
                    }
                }
                if (cancelled.getAsBoolean()) return;
                sink.emit("status", Json.obj().put("label", "正在整理分析结论与可视化图表…"));
            }

            // 工具轮次耗尽：无感补一轮基于已有信息的完整收尾回答（保留报告 max_tokens 与兼容降级）
            if (cancelled.getAsBoolean()) return;
            if (answer.length() == 0) {
                ArrayNode finalMsgs = msgs.deepCopy();
                finalMsgs.addObject().put("role", "system")
                        .put("content", "数据查询轮次已达上限。请直接基于已获取的数据和计算结果给出清晰结论与可视化组件（若用户请求报告请输出完整 :::report 块），不要再调用工具；如某维度数据不足请坦诚说明。");
                HttpResponse<InputStream> res2 = sendWithCompatRetry(app.workspaceId(), route, finalMsgs, null, maxTokens, compat);
                if (res2.statusCode() < 400) {
                    RoundReadResult wrapRead = readSseRound(res2, cancelled, answer, sink, false);
                    totalTokens = Math.max(totalTokens, wrapRead.tokens());
                } else {
                    String errBody;
                    try (InputStream in = res2.body()) { errBody = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
                    recordAssistantError(app, route, res2.statusCode(), MAX_TOOL_ROUNDS, "WRAP_HTTP_" + res2.statusCode(), errBody);
                }
            }
            if (cancelled.getAsBoolean()) return;
            if (answer.length() == 0) {
                sink.emit("error", Json.obj().put("code", "EMPTY_ANSWER").put("message", "这次获取到的有效数据不足，请换个筛选条件或点击「重试」再试试。"));
            } else {
                emitProvenanceAndDone(sink, provenance, who, totalTokens, appId, uid);
            }
        } catch (Exception e) {
            if (cancelled.getAsBoolean()) return;
            log.warn("应用内 AI 助手调用失败 app={} round={} err={}", appId, currentRound, e.toString(), e);
            recordAssistantError(app, route, 502, currentRound, e.getClass().getSimpleName(), e.toString());
            try {
                String friendly = (e instanceof java.net.http.HttpTimeoutException || String.valueOf(e.getMessage()).toLowerCase().contains("timeout"))
                        ? "模型响应超时，已自动重试仍未完成，请点击「重试」或缩小查询范围。"
                        : "分析过程遇到临时网络波动，请点击「重试」继续。";
                sink.emit("error", Json.obj().put("code", "AI_UNAVAILABLE").put("message", friendly));
            } catch (Exception ignored) { }
        }
    }

    /** 构造上游请求并在网关对 thinking / reasoning_effort / stream_options 返回 400/422 时自动阶梯降级。 */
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
        if ((res.statusCode() == 400 || res.statusCode() == 422) && (!compat.disableReasoningEffort || !compat.disableStreamOptions)) {
            try (InputStream ignored = res.body()) { ignored.readAllBytes(); }
            compat.disableFastThinking = true;
            compat.disableReasoningEffort = true;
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
        String finishReason = "";
        long tokens = 0;
        String streamError = null;
        try (InputStream in = res.body()) {
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                if (cancelled.getAsBoolean()) break;
                line = line.trim();
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if ("[DONE]".equals(data)) break;
                if (data.isEmpty()) continue;
                JsonNode n;
                try { n = Json.M.readTree(data); } catch (Exception e) { continue; }
                JsonNode errNode = n.get("error");
                if (errNode != null && !errNode.isNull()) {
                    streamError = errNode.isTextual() ? errNode.asText() : errNode.path("message").asText(errNode.toString());
                    break;
                }
                JsonNode u = n.get("usage");
                if (u != null && u.isObject()) {
                    tokens = Math.max(tokens, u.path("prompt_tokens").asLong(0) + u.path("completion_tokens").asLong(0));
                }
                String fr = n.path("choices").path(0).path("finish_reason").asText("");
                if (!fr.isEmpty() && !"null".equals(fr)) finishReason = fr;
                JsonNode delta = n.path("choices").path(0).path("delta");
                if (allowToolsInRound) {
                    JsonNode tc = delta.get("tool_calls");
                    if (tc != null && tc.isArray() && !tc.isEmpty()) mergeToolCalls(toolCalls, tc);
                }
                JsonNode rc = delta.get("reasoning_content");
                if (rc != null && rc.isTextual() && !rc.asText().isEmpty()) {
                    roundThinking.append(rc.asText());
                    if (!emittedThinkStatus && answer.length() == 0) {
                        emittedThinkStatus = true;
                        sink.emit("status", Json.obj().put("label", "正在快速整理分析结论…"));
                    }
                }
                JsonNode cont = delta.get("content");
                if (cont != null && cont.isTextual() && !cont.asText().isEmpty()) {
                    roundText.append(cont.asText());
                    if (toolCalls.isEmpty()) {
                        answer.append(cont.asText());
                        sink.emit("delta", Json.obj().put("text", cont.asText()));
                    }
                }
            }
        }
        return new RoundReadResult(toolCalls, roundText.toString(), roundThinking.toString(), finishReason, tokens, streamError);
    }

    /** 检测回复末尾是否遗留未闭合的 :::kpi / :::chart / :::table / :::report 语义块。 */
    public static boolean hasUnclosedVisualBlock(String text) {
        if (text == null || text.isEmpty()) return false;
        String norm = text.replace("\r\n", "\n");
        var open = BLOCK_OPEN_RE.matcher(norm);
        int lastOpenEnd = -1;
        while (open.find()) lastOpenEnd = open.end();
        if (lastOpenEnd < 0) return false;
        var close = BLOCK_CLOSE_RE.matcher(norm);
        return !close.find(lastOpenEnd);
    }

    private void recordAssistantError(AppRow app, LlmRoute route, int status, int round, String reason, String detail) {
        if (platformLogs == null || app == null) return;
        try {
            platformLogs.error("app_assistant", "ASSISTANT_STREAM_ERROR", app.workspaceId(), null, app.id(), null,
                    status, null, "应用助手分析失败：" + reason + "（round=" + round + "）",
                    cap(detail, 2000),
                    Map.of("model", route == null ? "" : String.valueOf(route.model()),
                            "provider", route == null ? "" : String.valueOf(route.provider()),
                            "round", round));
        } catch (Exception ignored) {}
    }

    private void emitProvenanceAndDone(Sink sink, List<Map<String, Object>> provenance, CloudPolicy.Who who,
                                       long totalTokens, String appId, String uid) throws Exception {
        usage.after(appId, uid, "ai", totalTokens);
        String scope = who == null || who.anonymous()
                ? "访客公开视图"
                : (who.admin() ? "管理员视角（" + who.loginName() + "）" : "员工本人权限（" + who.loginName() + "）");
        sink.emit("provenance", Json.obj()
                .put("visitorScope", scope)
                .set("sources", Json.M.valueToTree(dedupProvenance(provenance))));
        sink.emit("done", Json.obj().put("tokens", totalTokens));
    }

    private record ToolExecResult(String output, String summary) {}

    private ToolExecResult execTool(AppRow app, AppAssistantConfigService.AppConfig cfg,
                                    CloudPolicy.Who who, String visitorLogin, String origin,
                                    boolean cloudOn, List<DataSourceService.Source> boundSources,
                                    List<Map<String, Object>> wsBitables, List<String> allowedMcpKeys,
                                    AssistantDataAggregator aggregator, List<Map<String, Object>> provenance,
                                    String name, String argsJson) {
        try {
            JsonNode args = argsJson == null || argsJson.isBlank() ? Json.obj() : Json.read(argsJson);
            return switch (name) {
                case "cloud_list_tables" -> {
                    if (!cloudOn) yield new ToolExecResult("当前应用未启用云服务数据库。", "云表未启用");
                    var tables = cloud.tables(app.id());
                    yield new ToolExecResult(Json.write(tables), "共 " + tables.size() + " 张云表");
                }
                case "cloud_query" -> {
                    if (!cloudOn) yield new ToolExecResult("当前应用未启用云服务数据库。", "云表未启用");
                    String table = args.path("table").asText("").trim();
                    if (table.isEmpty()) yield new ToolExecResult("缺少 table 参数", "参数缺失");
                    Map<String, String> q = new LinkedHashMap<>();
                    int limit = Math.max(1, Math.min(500, args.path("limit").asInt(200)));
                    q.put("limit", String.valueOf(limit));
                    if (args.has("order") && !args.path("order").asText("").isBlank()) q.put("order", args.path("order").asText(""));
                    JsonNode where = args.get("where");
                    if (where != null && where.isObject()) {
                        var it = where.fields();
                        while (it.hasNext()) {
                            var e = it.next();
                            q.put(e.getKey(), e.getValue().asText(""));
                        }
                    }
                    CloudService.Cloud c = cloud.forSite(app.id());
                    Map<String, Object> res = cloud.list(c, table, q, who == null ? CloudPolicy.Who.ANON : who);
                    JsonNode tree = Json.M.valueToTree(res);
                    ObjectNode stored = aggregator.store("云表:" + table, tree);
                    int rc = stored.path("rowCount").asInt(0);
                    provenance.add(provItem("云表 `" + table + "`", "cloud", rc, "按访客权限只读查询"));
                    yield new ToolExecResult(Json.write(stored), "读取 " + rc + " 行");
                }
                case "cloud_aggregate" -> {
                    if (!cloudOn) yield new ToolExecResult("当前应用未启用云服务数据库。", "云表未启用");
                    String table = args.path("table").asText("").trim();
                    if (table.isEmpty()) yield new ToolExecResult("缺少 table 参数", "参数缺失");
                    CloudService.Cloud c = cloud.forSite(app.id());
                    var rows = cloud.aggregate(c, table, args.get("spec") != null ? args.get("spec") : args,
                            who == null ? CloudPolicy.Who.ANON : who);
                    provenance.add(provItem("云表 `" + table + "`", "cloud", rows.size(), "数据库精确聚合"));
                    yield new ToolExecResult(Json.write(Map.of("table", table, "rows", rows)), "返回 " + rows.size() + " 组聚合");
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
                        yield new ToolExecResult("数据源「" + key + "」未绑定到当前应用，禁止调用。请先用 source_list 查看已绑定清单。", "未绑定拒绝");
                    }
                    JsonNode params = args.has("params") && args.get("params").isObject() ? args.get("params") : Json.obj();
                    Map<String, Object> res = sources.query(app.id(), matched.key(), params, origin, visitorLogin);
                    JsonNode dataNode = Json.M.valueToTree(res.get("data"));
                    ObjectNode stored = aggregator.store("数据源:" + matched.name(), dataNode);
                    int rc = stored.path("rowCount").asInt(0);
                    boolean truncated = stored.path("truncated").asBoolean(false);
                    provenance.add(provItem("数据源「" + matched.name() + "」", "source", rc,
                            truncated ? "已截断至前 " + rc + " 行" : "实时只读查询"));
                    ObjectNode ret = Json.obj();
                    ret.put("source", matched.name());
                    ret.put("key", matched.key());
                    ret.set("dataset", stored);
                    // 如果接口返回的是单对象/SQL文本/短元数据，也附上截断后的原始文本方便模型理解
                    String rawStr = Json.write(dataNode);
                    if (rc <= 1 && rawStr.length() <= 6000) ret.set("raw", dataNode);
                    yield new ToolExecResult(Json.write(ret), rc > 0 ? "获取 " + rc + " 条记录" : "已返回结果");
                }
                case "bitable_list" -> {
                    if (connectors == null || wsBitables.isEmpty()) yield new ToolExecResult("当前未配置可用的飞书多维表格。", "未配置");
                    String cid = args.path("connectorId").asText("").trim();
                    final String reqCid = cid;
                    boolean allowed = wsBitables.stream().anyMatch(b -> reqCid.equals(String.valueOf(b.get("id"))));
                    if (!allowed) {
                        if (cid.isEmpty() && wsBitables.size() == 1) cid = String.valueOf(wsBitables.get(0).get("id"));
                        else yield new ToolExecResult("指定的飞书多维表格不存在或未启用。", "未启用");
                    }
                    Map<String, Object> opts = new LinkedHashMap<>();
                    opts.put("pageSize", Math.max(1, Math.min(100, args.path("pageSize").asInt(100))));
                    if (!args.path("pageToken").asText("").isBlank()) opts.put("pageToken", args.path("pageToken").asText(""));
                    Map<String, Object> res = connectors.bitableList(cid, app.id(), opts);
                    ObjectNode stored = aggregator.store("飞书多维表格:" + cid, Json.M.valueToTree(res));
                    int rc = stored.path("rowCount").asInt(0);
                    provenance.add(provItem("飞书多维表格", "bitable", rc, "实时只读同步"));
                    ObjectNode out = Json.obj();
                    out.set("dataset", stored);
                    if (res.get("data") instanceof Map<?, ?> dm) {
                        out.put("has_more", Boolean.TRUE.equals(dm.get("has_more")));
                        if (dm.get("page_token") != null) out.put("page_token", String.valueOf(dm.get("page_token")));
                    }
                    yield new ToolExecResult(Json.write(out), "读取 " + rc + " 条记录");
                }
                case "mcp_call" -> {
                    if (mcpRegistry == null || allowedMcpKeys.isEmpty()) yield new ToolExecResult("当前助手未挂载企业知识库/MCP。", "未挂载");
                    String srv = args.path("server").asText(args.path("serverKey").asText("")).trim();
                    if (!allowedMcpKeys.contains(srv)) {
                        yield new ToolExecResult("MCP 服务「" + srv + "」不在当前助手授权白名单中。", "未授权");
                    }
                    String tool = args.path("tool").asText("search_knowledge").trim();
                    JsonNode toolArgs = args.has("arguments") && args.get("arguments").isObject() ? args.get("arguments") : Json.obj();
                    Map<String, Object> res = mcpRegistry.callToolForWorkspace(app.workspaceId(), srv, tool, toolArgs, "app-assistant", app.id());
                    String content = res.get("content") == null ? Json.write(res) : String.valueOf(res.get("content"));
                    provenance.add(provItem("知识库/MCP「" + res.getOrDefault("serverName", srv) + "」", "mcp", null, "实时知识检索"));
                    yield new ToolExecResult(cap(content, 8000), "命中知识片段");
                }
                case "aggregate_dataset" -> {
                    String dsId = args.path("datasetId").asText("").trim();
                    ObjectNode agg = aggregator.aggregate(dsId, args);
                    int gc = agg.path("groupCount").asInt(0);
                    int mr = agg.path("matchedRows").asInt(0);
                    yield new ToolExecResult(Json.write(agg), "精确汇总 " + mr + " 行 → " + gc + " 组");
                }
                default -> new ToolExecResult("未知工具：" + name, "未知工具");
            };
        } catch (ApiException e) {
            return new ToolExecResult("调用失败（" + e.code() + "）：" + e.getMessage(), "调用受限");
        } catch (Exception e) {
            return new ToolExecResult("工具执行异常：" + cap(String.valueOf(e.getMessage()), 200), "执行异常");
        }
    }

    /** 对 Kimi / Moonshot / GLM 路由关闭隐式 CoT 思考，首字延迟从 ~3-8s 降至 ~1s；其他路由保持安全低推理。 */
    private static boolean applyFastMode(ObjectNode payload, LlmRoute route) {
        String id = ((route.model() == null ? "" : route.model()) + " " + (route.provider() == null ? "" : route.provider())).toLowerCase();
        if (id.contains("kimi") || id.contains("moonshot") || id.contains("glm")) {
            payload.putObject("thinking").put("type", "disabled");
            return true;
        }
        payload.put("reasoning_effort", "low");
        return false;
    }

    private ArrayNode buildMessages(AppRow app, AppAssistantConfigService.AppConfig cfg, CloudPolicy.Who who,
                                    boolean cloudOn, List<DataSourceService.Source> boundSources,
                                    List<Map<String, Object>> wsBitables, List<String> allowedMcpKeys,
                                    JsonNode pageCtx, JsonNode history, String userText,
                                    boolean hasTools, boolean wantsReport) {
        ArrayNode msgs = Json.M.createArrayNode();
        msgs.addObject().put("role", "system").put("content",
                buildSystemPrompt(app, cfg, who, cloudOn, boundSources, wsBitables, allowedMcpKeys, hasTools, wantsReport));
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
            String ctxStr = cap(Json.write(pageCtx), MAX_PAGE_CONTEXT_CHARS);
            userPrompt.append("\n\n【当前页面可见快照】\n").append(ctxStr);
        }
        msgs.addObject().put("role", "user").put("content", userPrompt.toString());
        return msgs;
    }

    private String buildSystemPrompt(AppRow app, AppAssistantConfigService.AppConfig cfg, CloudPolicy.Who who,
                                     boolean cloudOn, List<DataSourceService.Source> boundSources,
                                     List<Map<String, Object>> wsBitables, List<String> allowedMcpKeys,
                                     boolean hasTools, boolean wantsReport) {
        StringBuilder sb = new StringBuilder();
        String assistantName = cfg.name() == null || cfg.name().isBlank() ? AppAssistantConfigService.DEFAULT_NAME : cfg.name();
        sb.append("你是应用「").append(app.name()).append("」内置的 AI 数据分析副驾驶「").append(assistantName).append("」。\n");
        if (cfg.systemPersona() != null && !cfg.systemPersona().isBlank()) {
            sb.append("【口吻】").append(cfg.systemPersona()).append('\n');
        }
        sb.append("""

                【核心原则】
                1. **先给结论再呈图表、严禁编数与原始 JSON**：用简洁专业简体中文作答，先输出 1～2 句核心结论让用户秒读，再按需嵌入下方组件；绝不倾倒原始 JSON 代码块。
                2. **只读安全**：仅做只读分析与问答，绝不声称修改数据库或代码；引用关键数字时一句话写清来源口径。
                """);
        if (hasTools) {
            sb.append("""
                3. **多源精确统计**：凡涉全量/分组汇总，必须先调工具取数，再调 `aggregate_dataset`（或 `cloud_aggregate`）做确定性计算，禁止肉眼心算；若接口分页受限须坦诚说明范围；两步接口（如先取 SQL 再执行）主动连续调用完成。
                """);
        }
        sb.append("""

                【视觉组件协议（块内必须为单对象 JSON，紧跟 `:::` 结束）】
                - `:::kpi`：{"items":[{"label":"总效益","value":"1,284.6","unit":"万元","delta":"+12.4%","trend":"up","note":"说明"}]}（trend: up|down|flat）
                - `:::chart`：{"type":"bar","title":"标题","xKey":"name","yKey":"value","unit":"万元","data":[{"name":"T1","value":420.5}]}（type: bar|line|area|donut|hbar）
                - `:::table`：{"title":"明细","columns":[{"key":"dept","label":"部门"},{"key":"val","label":"数值","align":"right","badge":false}],"rows":[{"dept":"T1","val":128.4}]}
                - `:::callout`：{"level":"warn","title":"异常提示","body":"说明"}（level: info|success|warn|danger）
                - `:::next`（每次末尾 2～3 个 ≤16 字追问）：{"items":["按厂区对比","查看异常明细","生成完整分析报告"]}
                """);
        if (wantsReport) {
            sb.append("""
                - `:::report`（用户要报告/复盘/Word/PDF 时必须使用，先给 1～2 句简短导语再输出本块，前端支持一键直接下载 Word 与 PDF）：
                :::report
                {"title":"分析报告标题","subtitle":"数据范围","summary":"一句话执行摘要","kpis":[{"label":"指标","value":"1,284.6","unit":"万元","delta":"+12.4%","trend":"up"}],"markdown":"## 一、总体概览\\n完整结构化 Markdown 正文（含表格与建议）","charts":[{"type":"bar","title":"图表标题","xKey":"name","yKey":"value","unit":"万元","data":[{"name":"A","value":100}]}]}
                :::
                """);
        } else {
            sb.append("- 若用户要完整报告/复盘/Word/PDF，可输出 `:::report`（含 title/subtitle/summary/kpis/markdown/charts 字段）。\n");
        }

        // 自动装配应用自身知识（精简压缩 token，显著降低首字耗时）
        sb.append("\n【当前应用画像】").append(app.name()).append("（").append(app.type()).append(" / ").append(app.projectKind()).append("）");
        if (app.description() != null && !app.description().isBlank()) {
            sb.append("：").append(cap(app.description(), 140));
        }
        sb.append('\n');
        if (who != null && !who.anonymous()) {
            sb.append("【当前访客】").append(who.name() != null && !who.name().isBlank() ? who.name() : who.loginName())
                    .append("（").append(who.loginName()).append(who.admin() ? "，管理员" : "，成员").append("）\n");
        }
        if (cfg.knowledgeText() != null && !cfg.knowledgeText().isBlank()) {
            sb.append("\n【专属业务口径】\n").append(cap(cfg.knowledgeText(), 3500)).append('\n');
        }
        if (app.planDoc() != null && !app.planDoc().isBlank()) {
            sb.append("\n【应用说明】\n").append(cap(app.planDoc(), 1000)).append('\n');
        }
        String repoBrief = loadRepoKnowledge(app);
        if (!repoBrief.isEmpty()) {
            sb.append("\n【应用结构参考】\n").append(repoBrief).append('\n');
        }
        if (cloudOn) {
            var tables = cloud.tables(app.id());
            if (!tables.isEmpty()) {
                sb.append("\n【云表（cloud_query / cloud_aggregate）】\n");
                for (var t : tables) {
                    sb.append("- `").append(t.get("name")).append("`：").append(cap(Json.write(t.get("columns")), 300)).append('\n');
                }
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

    private String loadRepoKnowledge(AppRow app) {
        if (app.currentVersionId() == null) return "";
        try {
            String commit = versions.find(app.currentVersionId()).map(v -> v.gitCommit()).orElse(null);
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

    private ArrayNode buildToolDefs(boolean cloudOn, boolean hasSources, boolean hasBitables, boolean hasMcp) {
        ArrayNode tools = Json.M.createArrayNode();
        if (cloudOn) {
            tools.add(tool("cloud_list_tables", "列出当前应用云服务数据库的全部表名与字段结构", Json.obj()));
            ObjectNode cq = Json.obj();
            cq.putObject("table").put("type", "string").put("description", "云表名称");
            cq.putObject("where").put("type", "object").put("description", "可选过滤条件（如 {\"status\":\"正常\",\"amount__gte\":\"100\"}）");
            cq.putObject("order").put("type", "string").put("description", "可选排序（如 -created_at）");
            cq.putObject("limit").put("type", "integer").put("description", "最多拉取行数（1-500，默认200）");
            tools.add(tool("cloud_query", "按当前访客权限只读查询云表记录并自动存入分析数据集（返回 datasetId 供 aggregate_dataset 精确汇总）", cq, "table"));

            ObjectNode ca = Json.obj();
            ca.putObject("table").put("type", "string").put("description", "云表名称");
            ca.putObject("groupBy").put("type", "array").putObject("items").put("type", "string");
            ca.putObject("count").put("type", "boolean");
            ca.putObject("sum").put("type", "array").putObject("items").put("type", "string");
            ca.putObject("avg").put("type", "array").putObject("items").put("type", "string");
            ca.putObject("min").put("type", "array").putObject("items").put("type", "string");
            ca.putObject("max").put("type", "array").putObject("items").put("type", "string");
            ca.putObject("where").put("type", "object");
            tools.add(tool("cloud_aggregate", "在数据库侧按访客权限直接做精确聚合（count/sum/avg/min/max/groupBy），适合云表全量统计", ca, "table"));
        }
        if (hasSources) {
            tools.add(tool("source_list", "查看当前应用已绑定的全部企业数据源及参数契约", Json.obj()));
            ObjectNode sq = Json.obj();
            sq.putObject("key").put("type", "string").put("description", "数据源 key");
            sq.putObject("params").put("type", "object").put("description", "请求参数对象（JSON 请求体请传 _body）");
            tools.add(tool("source_query", "以当前访客身份实时调用应用已绑定的企业数据源，并将结果自动存入数据集返回 datasetId 供确定性统计", sq, "key"));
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
        if (cloudOn || hasSources || hasBitables) {
            ObjectNode ag = Json.obj();
            ag.putObject("datasetId").put("type", "string").put("description", "查数工具返回的 datasetId（如 ds_1）");
            ag.putObject("filters").put("type", "array").put("description", "可选过滤数组 [{field, op: eq|ne|gt|gte|lt|lte|contains|in|not_empty, value}]");
            ag.putObject("groupBy").put("type", "array").put("description", "分组字段名数组（空数组表示全量总计）").putObject("items").put("type", "string");
            ag.putObject("metrics").put("type", "array").put("description", "统计指标数组 [{op: count|sum|avg|min|max|distinct_count, field, alias}]");
            ag.putObject("sortBy").put("type", "string").put("description", "排序字段或指标别名");
            ag.putObject("sortDir").put("type", "string").put("description", "desc 或 asc");
            ag.putObject("limit").put("type", "integer").put("description", "返回最多分组行数（TopN）");
            ag.putObject("shareOf").put("type", "string").put("description", "可选：为指定指标别名自动计算各分组占比（_share_pct）");
            ag.putObject("compareSeries").put("type", "boolean").put("description", "可选：单维度有序序列（如月份）自动计算逐期环比（_mom_pct）");
            tools.add(tool("aggregate_dataset", "服务端 BigDecimal 确定性统计引擎：对已获取的数据集做精确过滤、分组、求和、均值、TopN、占比与环比计算", ag, "datasetId"));
        }
        return tools;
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
            default -> "正在分析处理…";
        };
    }

    private static String cleanStepLabel(String raw) {
        return raw.replaceFirst("^正在", "").replaceAll("[…\\.]+$", "").trim();
    }

    private static Map<String, Object> provItem(String name, String kind, Integer rows, String scope) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("kind", kind);
        if (rows != null) m.put("rows", rows);
        m.put("scope", scope);
        return m;
    }

    private static List<Map<String, Object>> dedupProvenance(List<Map<String, Object>> list) {
        Map<String, Map<String, Object>> map = new LinkedHashMap<>();
        for (var item : list) {
            String key = item.get("kind") + ":" + item.get("name");
            map.put(key, item);
        }
        return new ArrayList<>(map.values());
    }

    private static String cap(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
