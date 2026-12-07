package com.tcl.csot.zhiye.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.util.Json;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/** 测试用的「上游模型」：OpenAI 兼容，支持流式；计划请求返回固定 JSON。 */
@RestController
@Profile("test")
@RequestMapping("/test-upstream/v1")
public class FakeUpstreamController {
    public static final AtomicInteger CALLS = new AtomicInteger();
    public static final AtomicInteger TRUNCATED_CALLS = new AtomicInteger();
    public static volatile int failNext = 0;
    public static volatile boolean simulateContextOverflow = false;
    public static volatile boolean simulateModel403WithRawReq = false;
    public static volatile JsonNode lastBody;
    /** 最近的请求体（并发跑测试时按内容找自己那一条，不依赖 lastBody） */
    public static final java.util.concurrent.ConcurrentLinkedDeque<JsonNode> BODIES = new java.util.concurrent.ConcurrentLinkedDeque<>();

    @PostMapping("/chat/completions")
    public void chat(@RequestBody JsonNode body, @RequestHeader("Authorization") String auth, HttpServletResponse res) throws Exception {
        CALLS.incrementAndGet();
        lastBody = body;
        BODIES.addLast(body);
        while (BODIES.size() > 100) BODIES.pollFirst();
        if (failNext > 0) {
            failNext--;
            res.setStatus(503);
            res.getWriter().write("{\"error\":{\"message\":\"busy\"}}");
            return;
        }
        if (simulateModel403WithRawReq) {
            res.setStatus(403);
            res.setContentType("application/json");
            res.getWriter().write("{\"error\":{\"code\":\"AccessDenied.Unpurchased\",\"message\":\"Access to model denied\"},\"extra_fields\":{\"raw_request\":{\"messages\":[{\"role\":\"system\",\"content\":\"TOP_SECRET_SYSTEM_PROMPT_DO_NOT_LOG\"}]}}}");
            return;
        }
        if (simulateContextOverflow && body.path("max_tokens").asInt(0) > 32511) {
            res.setStatus(400);
            res.setContentType("application/json");
            res.getWriter().write("{\"error\":{\"message\":\"This model's maximum context length is 262144 tokens. However, you requested 32768 output tokens and your prompt contains at least 229377 input tokens.\"}}");
            return;
        }
        String user = userText(body.path("messages").get(body.path("messages").size() - 1));
        if (user.contains("[truncated]") && user.contains("用户需求") && TRUNCATED_CALLS.getAndIncrement() == 0) {
            int maxTokens = body.path("max_tokens").asInt();
            var n = Json.obj();
            n.putArray("choices").addObject().putObject("message").put("role", "assistant").put("content", "").put("reasoning_content", "思考尚未完成");
            ((com.fasterxml.jackson.databind.node.ObjectNode) n.path("choices").get(0)).put("finish_reason", "length");
            n.putObject("usage").put("prompt_tokens", 100).put("completion_tokens", maxTokens);
            res.setContentType("application/json");
            res.getOutputStream().write(Json.write(n).getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (user.contains("[slow]") && user.contains("用户需求")) Thread.sleep(3000); // 让计划任务保持进行中一会儿
        // 带 [vue] 的需求：计划给出 Vue 形态
        String shape = user.contains("[vue]") && user.contains("用户需求") ? "\"shape\": \"vue\", " : "";
        // 带 [big] 的需求：计划按能力上限拆期，只写第一期
        String content = user.contains("[big]") && user.contains("用户需求")
                ? "{\"name\": \"设备管理平台\", \"scale\": \"phased\", \"planDoc\": \"# 设备管理平台\\n\\n## 目标\\n第一期做设备台账。\\n\\n## 分期计划\\n| 期次 | 内容 | 说明 |\\n| --- | --- | --- |\\n| 第一期 | 设备台账 | 本期 |\\n| 第二期 | 点检与保养 | 下一期 |\"}"
                : user.contains("用户需求")
                ? "好的：\n```json\n{" + shape + "\"name\": \"点击计数器\", \"planDoc\": \"# 点击计数器\\n\\n## 应用目标\\n显示点击次数，可以加一和重置。\\n\\n## 验收标准\\n- 按钮可用\"}\n```"
                : "好";
        // 问答的工具循环：支持 [babble_tool]、[read_skill]、[mcp_call:...]、[source_query:key]、[connector_list]、[bitable_list:connId]
        JsonNode last = body.path("messages").get(body.path("messages").size() - 1);
        String bodyStr = body.toString();
        String toolsStr = body.path("tools").toString();
        // 模拟「start_modify 参数因 MAX_TOKENS 被截断成非法 JSON」及「混合工具调用 + 截断 start_modify」的自愈闭环
        if (body.path("stream").asBoolean(false)
                && (bodyStr.contains("[truncated_start_modify]") || bodyStr.contains("[mixed_truncated_start_modify]"))
                && toolsStr.contains("start_modify")) {
            res.setContentType("text/event-stream");
            var out = res.getOutputStream();
            if ("tool".equals(last.path("role").asText())) {
                String toolFeedback = last.path("content").asText("");
                if (toolFeedback.contains("start_modify 参数被截断或无效") && !toolFeedback.contains("未知工具")) {
                    var tc = Json.obj().put("index", 0).put("id", "retry_mod_1").put("type", "function");
                    tc.putObject("function").put("name", "start_modify")
                            .put("arguments", Json.write(Json.obj()
                                    .put("summary", "精简重试修改标题")
                                    .put("instruction", "把标题改成“精简标题”")
                                    .put("scope", "src/App.tsx")
                                    .put("doNotTouch", "不要改动按钮逻辑")));
                    String c2 = Json.write(Json.obj().set("choices", Json.M.createArrayNode().add(Json.obj().put("index", 0)
                            .set("delta", Json.obj().set("tool_calls", Json.M.createArrayNode().add(tc))))));
                    out.write(("data: " + c2 + "\n\n").getBytes(StandardCharsets.UTF_8));
                } else {
                    String cErr = Json.write(Json.obj().set("choices", Json.M.createArrayNode().add(Json.obj().put("index", 0)
                            .set("delta", Json.obj().put("content", "收到错误工具反馈：" + toolFeedback)))));
                    out.write(("data: " + cErr + "\n\n").getBytes(StandardCharsets.UTF_8));
                }
            } else {
                var arr = Json.M.createArrayNode();
                int idx = 0;
                if (bodyStr.contains("[mixed_truncated_start_modify]")) {
                    var tc0 = Json.obj().put("index", idx++).put("id", "mix_list_1").put("type", "function");
                    tc0.putObject("function").put("name", "list_files").put("arguments", "{}");
                    arr.add(tc0);
                }
                var tcMod = Json.obj().put("index", idx).put("id", "trunc_mod_1").put("type", "function");
                tcMod.putObject("function").put("name", "start_modify").put("arguments", "{\"summary\":\"改标题\",\"instruction\":\"很长的未闭合JSON");
                arr.add(tcMod);
                String c1 = Json.write(Json.obj().set("choices", Json.M.createArrayNode().add(Json.obj().put("index", 0)
                        .put("finish_reason", "length")
                        .set("delta", Json.obj().set("tool_calls", arr)))));
                out.write(("data: " + c1 + "\n\n").getBytes(StandardCharsets.UTF_8));
            }
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            return;
        }
        // 模拟「中间轮次先说一句过渡废话再调工具」的场景，验证 AskService 会发 reset_delta 与 status 且落库不含废话
        if (body.path("stream").asBoolean(false) && bodyStr.contains("[babble_tool]") && toolsStr.contains("list_files")) {
            res.setContentType("text/event-stream");
            var out = res.getOutputStream();
            if ("tool".equals(last.path("role").asText())) {
                String c2 = Json.write(Json.obj().set("choices", Json.M.createArrayNode().add(Json.obj().put("index", 0)
                        .set("delta", Json.obj().put("content", "已核对完毕，核心文件结构清晰。")))));
                out.write(("data: " + c2 + "\n\n").getBytes(StandardCharsets.UTF_8));
            } else {
                String c1 = Json.write(Json.obj().set("choices", Json.M.createArrayNode().add(Json.obj().put("index", 0)
                        .set("delta", Json.obj().put("content", "我先核对下当前文件结构…")))));
                var tc = Json.obj().put("index", 0).put("id", "babble_c1").put("type", "function");
                tc.putObject("function").put("name", "list_files").put("arguments", "{}");
                String cTool = Json.write(Json.obj().set("choices", Json.M.createArrayNode().add(Json.obj().put("index", 0)
                        .set("delta", Json.obj().set("tool_calls", Json.M.createArrayNode().add(tc))))));
                out.write(("data: " + c1 + "\n\n").getBytes(StandardCharsets.UTF_8));
                out.write(("data: " + cTool + "\n\n").getBytes(StandardCharsets.UTF_8));
            }
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            return;
        }
        // 应用内悬浮 AI 助手端到端两轮查数+确定性聚合测试脚本：[assistant_agg:<tableName>]
        var astAggM = java.util.regex.Pattern.compile("\\[assistant_agg:([a-zA-Z0-9_]+)\\]").matcher(bodyStr);
        if (body.path("stream").asBoolean(false) && astAggM.find() && toolsStr.contains("aggregate_dataset")) {
            res.setContentType("text/event-stream");
            var out = res.getOutputStream();
            String tableName = astAggM.group(1);
            if (!"tool".equals(last.path("role").asText())) {
                var tc = Json.obj().put("index", 0).put("id", "ast_q1").put("type", "function");
                tc.putObject("function").put("name", "cloud_query")
                        .put("arguments", Json.write(Json.obj().put("table", tableName).put("limit", 100)));
                String chunk = Json.write(Json.obj().set("choices", Json.M.createArrayNode().add(Json.obj().put("index", 0)
                        .set("delta", Json.obj().set("tool_calls", Json.M.createArrayNode().add(tc))))));
                out.write(("data: " + chunk + "\n\n").getBytes(StandardCharsets.UTF_8));
            } else if ("ast_q1".equals(last.path("tool_call_id").asText())) {
                String dsId = Json.read(last.path("content").asText()).path("datasetId").asText("ds_1");
                var spec = Json.obj().put("datasetId", dsId);
                spec.putArray("groupBy").add("dept");
                var metrics = spec.putArray("metrics");
                metrics.addObject().put("field", "benefit").put("op", "sum").put("alias", "total_benefit");
                spec.put("shareOf", "total_benefit").put("sortBy", "total_benefit").put("sortDir", "desc");
                var tc = Json.obj().put("index", 0).put("id", "ast_a2").put("type", "function");
                tc.putObject("function").put("name", "aggregate_dataset").put("arguments", Json.write(spec));
                String chunk = Json.write(Json.obj().set("choices", Json.M.createArrayNode().add(Json.obj().put("index", 0)
                        .set("delta", Json.obj().set("tool_calls", Json.M.createArrayNode().add(tc))))));
                out.write(("data: " + chunk + "\n\n").getBytes(StandardCharsets.UTF_8));
            } else {
                JsonNode aggRes = Json.read(last.path("content").asText());
                double sumAll = 0;
                for (JsonNode r : aggRes.path("rows")) sumAll += r.path("total_benefit").asDouble(0);
                String reply = "已基于云表 `" + tableName + "` 完成精确汇总（总效益 **" + String.format(java.util.Locale.ROOT, "%.2f", sumAll) + "** 万元）：\n\n"
                        + ":::kpi\n{\"items\":[{\"label\":\"今年总效益\",\"value\":\"" + String.format(java.util.Locale.ROOT, "%.2f", sumAll) + "\",\"unit\":\"万元\",\"trend\":\"up\"}]}\n:::\n\n"
                        + ":::chart\n{\"type\":\"bar\",\"title\":\"各厂区效益对比\",\"xKey\":\"dept\",\"yKey\":\"total_benefit\",\"unit\":\"万元\",\"data\":" + Json.write(aggRes.path("rows")) + "}\n:::\n";
                String chunk = Json.write(Json.obj().set("choices", Json.M.createArrayNode().add(Json.obj().put("index", 0)
                        .set("delta", Json.obj().put("content", reply)))));
                out.write(("data: " + chunk + "\n\n").getBytes(StandardCharsets.UTF_8));
            }
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            return;
        }
        boolean wantsSkill = bodyStr.contains("[read_skill]") && toolsStr.contains("read_skill");
        var mcpMatcher = java.util.regex.Pattern.compile("\\[mcp_call:([^:\\]]+):([^:\\]]*):([^\\]]*)\\]").matcher(bodyStr);
        boolean wantsMcp = mcpMatcher.find() && toolsStr.contains("mcp_call");
        var srcMatcher = java.util.regex.Pattern.compile("\\[source_query:([^\\]]+)\\]").matcher(bodyStr);
        boolean wantsSource = srcMatcher.find() && toolsStr.contains("source_query");
        boolean wantsConnList = bodyStr.contains("[connector_list]") && toolsStr.contains("connector_list");
        var bitableMatcher = java.util.regex.Pattern.compile("\\[bitable_list:([^\\]]*)\\]").matcher(bodyStr);
        boolean wantsBitable = bitableMatcher.find() && toolsStr.contains("bitable_list");
        if (body.path("stream").asBoolean(false) && (wantsSkill || wantsMcp || wantsSource || wantsConnList || wantsBitable || "tool".equals(last.path("role").asText()))) {
            res.setContentType("text/event-stream");
            var out = res.getOutputStream();
            String chunk;
            if ("tool".equals(last.path("role").asText())) {
                String r = last.path("content").asText();
                String prefix = bodyStr.contains("[mcp_call:") ? "MCP返回："
                        : bodyStr.contains("[source_query:") ? "数据源返回："
                        : (bodyStr.contains("[connector_list]") || bodyStr.contains("[bitable_list:")) ? "飞书连接器返回："
                        : "技能内容：";
                int cap = (bodyStr.contains("[mcp_call:") || bodyStr.contains("[source_query:") || bodyStr.contains("[connector_list]") || bodyStr.contains("[bitable_list:")) ? 600 : 40;
                chunk = Json.write(Json.obj().set("choices", Json.M.createArrayNode().add(Json.obj().put("index", 0)
                        .set("delta", Json.obj().put("content", prefix + r.substring(0, Math.min(r.length(), cap)))))));
            } else if (wantsMcp) {
                String srv = mcpMatcher.group(1);
                String tool = mcpMatcher.group(2);
                String query = mcpMatcher.group(3);
                var fnArgs = Json.obj().put("server", srv);
                if (!tool.isBlank()) fnArgs.put("tool", tool);
                fnArgs.putObject("arguments").put("query", query);
                var tc = Json.obj().put("index", 0).put("id", "mcp_c1").put("type", "function");
                tc.putObject("function").put("name", "mcp_call").put("arguments", Json.write(fnArgs));
                var delta = Json.obj();
                delta.put("reasoning_content", "先调用企业 MCP 查证。");
                delta.putArray("tool_calls").add(tc);
                chunk = Json.write(Json.obj().set("choices", Json.M.createArrayNode().add(Json.obj().put("index", 0).set("delta", delta))));
            } else if (wantsSource) {
                String key = srcMatcher.group(1);
                var fnArgs = Json.obj().put("key", key);
                var tc = Json.obj().put("index", 0).put("id", "src_c1").put("type", "function");
                tc.putObject("function").put("name", "source_query").put("arguments", Json.write(fnArgs));
                var delta = Json.obj();
                delta.put("reasoning_content", "先调用企业数据源获取实时数据。");
                delta.putArray("tool_calls").add(tc);
                chunk = Json.write(Json.obj().set("choices", Json.M.createArrayNode().add(Json.obj().put("index", 0).set("delta", delta))));
            } else if (wantsConnList) {
                var tc = Json.obj().put("index", 0).put("id", "conn_c1").put("type", "function");
                tc.putObject("function").put("name", "connector_list").put("arguments", "{}");
                var delta = Json.obj();
                delta.put("reasoning_content", "先查看工作空间可用的飞书连接器。");
                delta.putArray("tool_calls").add(tc);
                chunk = Json.write(Json.obj().set("choices", Json.M.createArrayNode().add(Json.obj().put("index", 0).set("delta", delta))));
            } else if (wantsBitable) {
                String cid = bitableMatcher.group(1);
                var fnArgs = Json.obj().put("connectorId", cid).put("pageSize", 10);
                var tc = Json.obj().put("index", 0).put("id", "bit_c1").put("type", "function");
                tc.putObject("function").put("name", "bitable_list").put("arguments", Json.write(fnArgs));
                var delta = Json.obj();
                delta.put("reasoning_content", "先读取飞书多维表格真实字段与数据。");
                delta.putArray("tool_calls").add(tc);
                chunk = Json.write(Json.obj().set("choices", Json.M.createArrayNode().add(Json.obj().put("index", 0).set("delta", delta))));
            } else {
                chunk = "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"read_skill\",\"arguments\":\"{\\\"name\\\":\\\"charts-dashboard\\\"}\"}}]}}]}";
            }
            out.write(("data: " + chunk + "\n\n").getBytes(StandardCharsets.UTF_8));
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            return;
        }
        // 慢速流式（测试「停止回答」）：先给带 [[build]] 的第一段，停 1.5 秒再给第二段
        if (body.path("stream").asBoolean(false) && user.contains("[slowstream]")) {
            res.setContentType("text/event-stream");
            var out = res.getOutputStream();
            JsonNode[] parts = {Json.obj().put("reasoning_content", "想一想。"), Json.obj().put("content", "[[build:日常开发]] 第一段，"), null, Json.obj().put("content", "第二段。")};
            for (JsonNode d : parts) {
                if (d == null) { Thread.sleep(1500); continue; }
                String c = Json.write(Json.obj().set("choices", Json.M.createArrayNode().add(Json.obj().put("index", 0).set("delta", d))));
                out.write(("data: " + c + "\n\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            return;
        }
        // 会话里写文档：先给思考过程，再给带文件块的正文
        if (body.path("stream").asBoolean(false) && user.contains("[doc]")) {
            res.setContentType("text/event-stream");
            var out = res.getOutputStream();
            String answer = "这是一份文档，不需要做成应用，我直接写成文件。\n[[file:示例设计文档.md]]\n# 示例设计文档\n\n## 背景\n示例。\n[[/file]]\n### 文档说明\n- 示例";
            for (JsonNode d : new JsonNode[]{Json.obj().put("reasoning_content", "用户要的是一份文档，"), Json.obj().put("reasoning_content", "不是应用。"), Json.obj().put("content", answer)}) {
                String c = Json.write(Json.obj().set("choices", Json.M.createArrayNode().add(Json.obj().put("index", 0).set("delta", d))));
                out.write(("data: " + c + "\n\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (body.path("stream").asBoolean(false)) {
            res.setContentType("text/event-stream");
            var out = res.getOutputStream();
            String[] chunks = {
                    "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"好\"}}]}",
                    "{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\",\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5}}]}",
                    "{\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5}}"};
            for (String c : chunks) { out.write(("data: " + c + "\n\n").getBytes(StandardCharsets.UTF_8)); out.flush(); }
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            return;
        }
        var n = Json.obj();
        n.put("id", "x");
        n.putArray("choices").addObject().putObject("message").put("role", "assistant").put("content", content);
        n.putObject("usage").put("prompt_tokens", 100).put("completion_tokens", 20);
        res.setContentType("application/json");
        res.getOutputStream().write(Json.write(n).getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping("/models")
    public String models() { return "{\"data\":[{\"id\":\"kimi-for-coding\"}]}"; }

    /** 用户消息可能是多模态数组（带图片）：取其中的 text 部分 */
    private static String userText(JsonNode msg) {
        JsonNode c = msg.path("content");
        if (c.isTextual()) return c.asText();
        StringBuilder sb = new StringBuilder();
        if (c.isArray()) for (JsonNode p : c) if ("text".equals(p.path("type").asText())) sb.append(p.path("text").asText());
        return sb.toString();
    }
}
