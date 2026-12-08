package com.tcl.csot.zhiye;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.client.UpstreamClient;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.entity.VersionRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.service.assistant.AppAssistantConfigService;
import com.tcl.csot.zhiye.service.assistant.AppAssistantService;
import com.tcl.csot.zhiye.service.assistant.AssistantDataAggregator;
import com.tcl.csot.zhiye.service.cloud.CloudPolicy;
import com.tcl.csot.zhiye.service.cloud.CloudService;
import com.tcl.csot.zhiye.service.connector.EnterpriseConnectorService;
import com.tcl.csot.zhiye.service.llm.LlmRoute;
import com.tcl.csot.zhiye.service.llm.LlmRouter;
import com.tcl.csot.zhiye.service.llm.UsageHook;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.service.source.DataSourceService;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

import javax.net.ssl.SSLSession;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Group C：应用内 AI 助手统计准确性、统一指标口径（cloud/metrics.json）、
 * 意图/否定/范围守卫、系统核验主数值与 Group B 访客隔离钩子单元测试（纯内存，无慢 LLM 调用）。
 */
class GroupCAssistantAccuracyTest {

    /**
     * 5 行合成巡检表（目标日 2026-10-15，CST +08:00）：
     * - #1: A班, 待处理, remark="温度偏高", created_at="2026-10-14T16:30:00Z"（即 2026-10-15T00:30:00+08:00）
     * - #2: A班, 处理中, remark="",         created_at="2026-10-15T03:20:00Z"（即 2026-10-15T11:20:00+08:00，空白备注）
     * - #3: B班, 待处理, remark="需复检",   created_at="2026-10-15T09:00:00+08:00"
     * - #4: A班, 已处理, remark="已复位",   created_at="2026-10-15T05:00:00Z"（当日已处理）
     * - #5: B班, 待处理, remark="昨日遗留", created_at="2026-10-14T15:59:00Z"（即 2026-10-14T23:59:00+08:00，前一日）
     */
    private static JsonNode fiveRowInspectionTable() {
        return Json.read("""
                [
                  {"id": 1, "shift": "A班", "status": "待处理", "remark": "温度偏高", "created_at": "2026-10-14T16:30:00Z"},
                  {"id": 2, "shift": "A班", "status": "处理中", "remark": "",         "created_at": "2026-10-15T03:20:00Z"},
                  {"id": 3, "shift": "B班", "status": "待处理", "remark": "需复检",   "created_at": "2026-10-15T09:00:00+08:00"},
                  {"id": 4, "shift": "A班", "status": "已处理", "remark": "已复位",   "created_at": "2026-10-15T05:00:00Z"},
                  {"id": 5, "shift": "B班", "status": "待处理", "remark": "昨日遗留", "created_at": "2026-10-14T15:59:00Z"}
                ]
                """);
    }

    @Test
    void syntheticFiveRowInspectionTableCountsGroupsTimestampsAndErrorsExactly() {
        TimeZone prev = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
        try {
            AssistantDataAggregator agg = new AssistantDataAggregator();
            String dsId = agg.store("云表:inspections", fiveRowInspectionTable()).path("datasetId").asText();

            // 1) 直接总计数：date-only eq "2026-10-15" 必须命中 2026-10-14T16:30:00Z（CST 00:30）与 2026-10-15T03:20:00Z
            ObjectNode direct = agg.aggregate(dsId, Json.read("""
                    {
                      "filters": [
                        {"field": "created_at", "op": "eq", "value": "2026-10-15"},
                        {"field": "status", "op": "in", "value": ["待处理", "处理中"]}
                      ],
                      "metrics": [{"op": "count", "alias": "unhandled"}]
                    }
                    """));
            assertThat(direct.has("error")).isFalse();
            assertThat(direct.path("matchedRows").asInt()).isEqualTo(3);
            assertThat(direct.path("matchedRowCount").asInt()).isEqualTo(3);
            assertThat(direct.path("grandTotal").asInt()).isEqualTo(3);
            assertThat(direct.path("countMode").asText()).isEqualTo("row_count");
            assertThat(direct.path("rows").get(0).path("unhandled").asInt()).isEqualTo(3);

            // 2) date-only gte / lte 区间筛选同样命中 3 行
            ObjectNode range = agg.aggregate(dsId, Json.read("""
                    {
                      "filters": [
                        {"field": "created_at", "op": "gte", "value": "2026-10-15"},
                        {"field": "created_at", "op": "lte", "value": "2026-10-15"},
                        {"field": "status", "op": "ne", "value": "已处理"}
                      ]
                    }
                    """));
            assertThat(range.path("matchedRows").asInt()).isEqualTo(3);
            assertThat(range.path("grandTotal").asInt()).isEqualTo(3);

            // 3) 换种写法（not_in / != / <> / not_contains）均严格等于 3
            for (String filterJson : List.of(
                    "{\"field\":\"status\",\"op\":\"not_in\",\"value\":[\"已处理\"]}",
                    "{\"field\":\"status\",\"op\":\"!=\",\"value\":\"已处理\"}",
                    "{\"field\":\"status\",\"op\":\"<>\",\"value\":\"已处理\"}",
                    "{\"field\":\"status\",\"op\":\"not_contains\",\"value\":\"已处理\"}"
            )) {
                ObjectNode res = agg.aggregate(dsId, Json.read(
                        "{\"filters\":[{\"field\":\"created_at\",\"op\":\"eq\",\"value\":\"2026-10-15\"}," + filterJson + "]}"));
                assertThat(res.has("error")).as("filter=%s", filterJson).isFalse();
                assertThat(res.path("matchedRows").asInt()).as("filter=%s", filterJson).isEqualTo(3);
                assertThat(res.path("grandTotal").asInt()).as("filter=%s", filterJson).isEqualTo(3);
            }

            // 4) 按 shift 分组再求和：A班(2) + B班(1) = 3，且 groupSumMatchesTotal == true
            ObjectNode grouped = agg.aggregate(dsId, Json.read("""
                    {
                      "filters": [
                        {"field": "created_at", "op": "eq", "value": "2026-10-15"},
                        {"field": "status", "op": "not_in", "value": ["已处理"]}
                      ],
                      "groupBy": ["shift"],
                      "metrics": [{"op": "count", "alias": "cnt"}],
                      "sortBy": "cnt",
                      "sortDir": "desc"
                    }
                    """));
            assertThat(grouped.path("matchedRows").asInt()).isEqualTo(3);
            assertThat(grouped.path("matchedRowCount").asInt()).isEqualTo(3);
            assertThat(grouped.path("grandTotal").asInt()).isEqualTo(3);
            assertThat(grouped.path("groupCount").asInt()).isEqualTo(2);
            assertThat(grouped.path("groupCountSum").asInt()).isEqualTo(3);
            assertThat(grouped.path("groupSumMatchesTotal").asBoolean()).isTrue();
            assertThat(grouped.path("rows").get(0).path("shift").asText()).isEqualTo("A班");
            assertThat(grouped.path("rows").get(0).path("cnt").asInt()).isEqualTo(2);
            assertThat(grouped.path("rows").get(1).path("shift").asText()).isEqualTo("B班");
            assertThat(grouped.path("rows").get(1).path("cnt").asInt()).isEqualTo(1);
            int sum = grouped.path("rows").get(0).path("cnt").asInt() + grouped.path("rows").get(1).path("cnt").asInt();
            assertThat(sum).isEqualTo(3);

            // 5) 日期分桶（dateGrain=day）：2026-10-14T16:30:00Z 转 CST 后归入 2026-10-15（4行），不偏移到 2026-10-14（1行）
            ObjectNode byDay = agg.aggregate(dsId, Json.read("""
                    {
                      "dateField": "created_at",
                      "dateGrain": "day",
                      "metrics": [{"op": "count", "alias": "cnt"}],
                      "sortBy": "created_at",
                      "sortDir": "asc"
                    }
                    """));
            assertThat(byDay.path("rows")).hasSize(2);
            assertThat(byDay.path("rows").get(0).path("created_at").asText()).isEqualTo("2026-10-14");
            assertThat(byDay.path("rows").get(0).path("cnt").asInt()).isEqualTo(1);
            assertThat(byDay.path("rows").get(1).path("created_at").asText()).isEqualTo("2026-10-15");
            assertThat(byDay.path("rows").get(1).path("cnt").asInt()).isEqualTo(4);
            assertThat(byDay.path("groupSumMatchesTotal").asBoolean()).isTrue();

            // 6) 带空白 remark 的 count(field)：必须明确区分 non_blank_field_count=2 与 matchedRows/grandTotal=3
            ObjectNode nonBlank = agg.aggregate(dsId, Json.read("""
                    {
                      "filters": [
                        {"field": "created_at", "op": "eq", "value": "2026-10-15"},
                        {"field": "status", "op": "not_in", "value": ["已处理"]}
                      ],
                      "metrics": [{"op": "count", "field": "remark", "alias": "remark_cnt"}]
                    }
                    """));
            assertThat(nonBlank.path("matchedRows").asInt()).isEqualTo(3);
            assertThat(nonBlank.path("matchedRowCount").asInt()).isEqualTo(3);
            assertThat(nonBlank.path("grandTotal").asInt()).isEqualTo(3);
            assertThat(nonBlank.path("countMode").asText()).isEqualTo("non_blank_field_count");
            assertThat(nonBlank.path("rows").get(0).path("remark_cnt").asInt()).isEqualTo(2);
            assertThat(nonBlank.path("metricModes").path("remark_cnt").path("countMode").asText())
                    .isEqualTo("non_blank_field_count");
            assertThat(nonBlank.path("metricModes").path("remark_cnt").path("nonBlankTotal").asInt()).isEqualTo(2);
            assertThat(nonBlank.path("countWarning").asText()).contains("2").contains("3");

            // 7) 未知运算符 / 未知列名：必须返回显式 error，绝不静默放行全部 5 行
            ObjectNode badOp = agg.aggregate(dsId, Json.read("""
                    {"filters": [{"field": "status", "op": "approx_eq", "value": "待处理"}]}
                    """));
            assertThat(badOp.has("error")).isTrue();
            assertThat(badOp.path("error").asText()).contains("approx_eq");

            ObjectNode badFilterCol = agg.aggregate(dsId, Json.read("""
                    {"filters": [{"field": "nonexistent_col", "op": "eq", "value": "x"}]}
                    """));
            assertThat(badFilterCol.has("error")).isTrue();
            assertThat(badFilterCol.path("error").asText()).contains("nonexistent_col");
            assertThat(badFilterCol.path("availableColumns")).isNotEmpty();

            ObjectNode badGroupCol = agg.aggregate(dsId, Json.read("""
                    {"groupBy": ["unknown_team"]}
                    """));
            assertThat(badGroupCol.has("error")).isTrue();
            assertThat(badGroupCol.path("error").asText()).contains("unknown_team");

            ObjectNode badMetricCol = agg.aggregate(dsId, Json.read("""
                    {"metrics": [{"op": "count", "field": "ghost_field"}]}
                    """));
            assertThat(badMetricCol.has("error")).isTrue();
            assertThat(badMetricCol.path("error").asText()).contains("ghost_field");

            // contains 筛选正常
            ObjectNode containsRes = agg.aggregate(dsId, Json.read("""
                    {"filters": [{"field": "remark", "op": "contains", "value": "温度"}]}
                    """));
            assertThat(containsRes.path("matchedRows").asInt()).isEqualTo(1);
        } finally {
            TimeZone.setDefault(prev);
        }
    }

    @Test
    void classifiesIntentWithNegationAndDomainNounGuards() {
        assertThat(AppAssistantService.classifyResponseMode("昨天日报里还有几条没处理"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("今天巡检日报有几条待处理"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("别写报告，给我待处理条数"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("不要生成报告"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("不用出报告"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("只告诉我待处理条数，不要生成报告"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("今天异常有几条"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("昨天日报有哪些待处理巡检"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("解释日报里这一列"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("解释一下巡检日报里的状态列"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("日报里备注字段是什么意思"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("昨天日报完成率是多少"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("本周完成率"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("昨天合格率是多少"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("达成率是多少"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("占比是多少"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("比率是多少"))
                .isEqualTo(AppAssistantService.ResponseMode.DIRECT_LOOKUP);
        assertThat(AppAssistantService.classifyResponseMode("给我一份可以转发的班组汇总"))
                .isEqualTo(AppAssistantService.ResponseMode.REPORT);
        assertThat(AppAssistantService.classifyResponseMode("帮我生成一份可转发的巡检周报"))
                .isEqualTo(AppAssistantService.ResponseMode.REPORT);
        assertThat(AppAssistantService.classifyResponseMode("写一份正式分析报告"))
                .isEqualTo(AppAssistantService.ResponseMode.REPORT);
    }

    @Test
    void detectsSingleDayAndCrossPeriodScopes() {
        assertThat(AppAssistantService.detectScope("昨天日报里还有几条没处理"))
                .isEqualTo(AppAssistantService.QueryScope.SINGLE_DAY);
        assertThat(AppAssistantService.detectScope("今天异常有几条"))
                .isEqualTo(AppAssistantService.QueryScope.SINGLE_DAY);
        assertThat(AppAssistantService.detectScope("给我一份2026-10-15的巡检汇总"))
                .isEqualTo(AppAssistantService.QueryScope.SINGLE_DAY);
        assertThat(AppAssistantService.detectScope("10月15日待处理数量"))
                .isEqualTo(AppAssistantService.QueryScope.SINGLE_DAY);

        assertThat(AppAssistantService.detectScope("10月比9月增长多少"))
                .isEqualTo(AppAssistantService.QueryScope.CROSS_PERIOD);
        assertThat(AppAssistantService.detectScope("今天比昨天多了几条"))
                .isEqualTo(AppAssistantService.QueryScope.CROSS_PERIOD);
        assertThat(AppAssistantService.detectScope("过去7天异常趋势"))
                .isEqualTo(AppAssistantService.QueryScope.CROSS_PERIOD);
        assertThat(AppAssistantService.detectScope("待处理工单总数是多少"))
                .isEqualTo(AppAssistantService.QueryScope.GENERAL);
    }

    @Test
    void buildsVerifiedMetricsReconcilesContradictoryProseAndNormalizesCloudAggSpec() {
        TimeZone prev = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
        try {
            AssistantDataAggregator agg = new AssistantDataAggregator();
            String dsId = agg.store("云表:inspections", fiveRowInspectionTable()).path("datasetId").asText();

            JsonNode groupArgs = Json.read("""
                    {
                      "datasetId": "ds_1",
                      "filters": [
                        {"field": "created_at", "op": "eq", "value": "2026-10-15"},
                        {"field": "status", "op": "not_in", "value": ["已处理"]}
                      ],
                      "groupBy": ["shift"],
                      "metrics": [{"op": "count", "alias": "cnt"}]
                    }
                    """);
            ObjectNode aggOut = agg.aggregate(dsId, groupArgs);
            ObjectNode vm = AppAssistantService.buildVerifiedMetricFromAggregate(groupArgs, aggOut);
            assertThat(vm).isNotNull();
            assertThat(vm.path("value").asInt()).isEqualTo(3);
            assertThat(vm.path("matchedRows").asInt()).isEqualTo(3);
            assertThat(vm.path("totalRows").asInt()).isEqualTo(5);
            assertThat(vm.path("groupSum").asInt()).isEqualTo(3);
            assertThat(vm.path("groupSumMatchesTotal").asBoolean()).isTrue();
            assertThat(vm.path("dateScope").asText()).isEqualTo("2026-10-15");
            assertThat(vm.path("table").asText()).isEqualTo("inspections");
            assertThat(vm.path("sourceTool").asText()).isEqualTo("aggregate_dataset");
            assertThat(vm.path("groups")).hasSize(2);

            // 一致的正文不追加纠偏
            assertThat(AppAssistantService.reconcileProseWithVerifiedMetric(
                    "昨天还有 **3** 条未处理（A班 2 条，B班 1 条）。", List.of(vm))).isNull();
            assertThat(AppAssistantService.reconcileProseWithVerifiedMetric(
                    "共 5 条记录，其中 **3** 条未处理。", List.of(vm))).isNull();

            // 矛盾的正文（把 3 行说成 2 条或 4 条）→ 单一权威结论原地替换，不再保留“2 条 + 系统核验口径 3 条”的矛盾双结论
            String fixed2 = AppAssistantService.reconcileProseWithVerifiedMetric("昨天还有 **2** 条未处理。", List.of(vm));
            assertThat(fixed2).isEqualTo("昨天还有 **3** 条未处理。");
            assertThat(fixed2).doesNotContain("2 条").doesNotContain("**2**").doesNotContain("系统核验口径");

            String fixed4 = AppAssistantService.reconcileProseWithVerifiedMetric("昨天共有 4 条待处理。", List.of(vm));
            assertThat(fixed4).isEqualTo("昨天共有 3 条待处理。");
            assertThat(fixed4).doesNotContain("4 条");

            // 原地纠偏保护日期、行 ID、设备码、序号与正确的分组小计
            String fixedProtected = AppAssistantService.reconcileProseWithVerifiedMetric(
                    "2026-12-06 巡检中，设备 EQ-A2（id 13，第 2 条）等合计 2 条待处理（A班 2 条、B班 1 条）。",
                    List.of(vm));
            assertThat(fixedProtected)
                    .isEqualTo("2026-12-06 巡检中，设备 EQ-A2（id 13，第 2 条）等合计 3 条待处理（A班 2 条、B班 1 条）。");

            // 裸主计数（无量词）正确替换，但不误伤“共 2 组”或“2 个月”
            assertThat(AppAssistantService.reconcileProseWithVerifiedMetric("剩余 2", List.of(vm)))
                    .isEqualTo("剩余 3");
            assertThat(AppAssistantService.reconcileProseWithVerifiedMetric("近 2 个月共 2 组数据，待处理 3 条。", List.of(vm)))
                    .isNull();
            assertThat(AppAssistantService.reconcileProseWithVerifiedMetric("共 2 组数据，合计 2 条。", List.of(vm)))
                    .isEqualTo("共 2 组数据，合计 3 条。");

            // 分组小计本身也错（A班 1 + B班 1 != 3）或出现多个不同矛盾主数字 → 回退为干净单一权威结论
            String fixedBadGroups = AppAssistantService.reconcileProseWithVerifiedMetric(
                    "共 2 条：A班 1 条、B班 1 条。", List.of(vm));
            assertThat(fixedBadGroups).isNotNull()
                    .contains("**3** 条")
                    .contains("A班 2 条")
                    .contains("B班 1 条")
                    .doesNotContain("共 2 条");
            String fixedAmbiguous = AppAssistantService.reconcileProseWithVerifiedMetric(
                    "共 2 条未处理，合计 4 条。", List.of(vm));
            assertThat(fixedAmbiguous).isNotNull()
                    .contains("**3** 条")
                    .doesNotContain("共 2 条")
                    .doesNotContain("合计 4 条");

            // non_blank_field_count=2 与 matchedRows=3 区分（单一主数字 3 条 + 内联非空说明）
            JsonNode nbArgs = Json.read("""
                    {
                      "datasetId": "ds_1",
                      "filters": [
                        {"field": "created_at", "op": "eq", "value": "2026-10-15"},
                        {"field": "status", "op": "not_in", "value": ["已处理"]}
                      ],
                      "metrics": [{"op": "count", "field": "remark", "alias": "remark_cnt"}]
                    }
                    """);
            ObjectNode nbVm = AppAssistantService.buildVerifiedMetricFromAggregate(nbArgs, agg.aggregate(dsId, nbArgs));
            assertThat(nbVm.path("value").asInt()).isEqualTo(3);
            assertThat(nbVm.path("nonBlankCount").asInt()).isEqualTo(2);
            String nbFixed = AppAssistantService.reconcileProseWithVerifiedMetric("共 2 条未处理。", List.of(nbVm));
            assertThat(nbFixed).isNotNull()
                    .startsWith("共 3 条未处理")
                    .contains("非空计数为 2 条")
                    .doesNotContain("共 2 条");

            // normalizeCloudAggregateSpec: dateGroupBy {field, grain} -> {column, unit} & where 数组 -> 逗号分隔
            ObjectNode normalized = AppAssistantService.normalizeCloudAggregateSpec(Json.read("""
                    {
                      "groupBy": ["shift"],
                      "dateGroupBy": {"field": "created_at", "grain": "day"},
                      "where": {"status__in": ["待处理", "处理中"], "shift": "A班"}
                    }
                    """));
            assertThat(normalized.path("dateGroupBy").path("column").asText()).isEqualTo("created_at");
            assertThat(normalized.path("dateGroupBy").path("unit").asText()).isEqualTo("day");
            assertThat(normalized.path("dateGroupBy").has("field")).isFalse();
            assertThat(normalized.path("dateGroupBy").has("grain")).isFalse();
            assertThat(normalized.path("where").path("status__in").asText()).isEqualTo("待处理,处理中");

            // hasMalformedClosedReportBlock
            assertThat(AppAssistantService.hasMalformedClosedReportBlock(
                    ":::report\n{\"title\":\"正常\",\"markdown\":\"## 结论\"}\n:::")).isFalse();
            assertThat(AppAssistantService.hasMalformedClosedReportBlock(
                    ":::report\n{\"title\":\"坏JSON\",\"markdown\":\"含\"未转义引号\"}\n:::")).isTrue();
            assertThat(AppAssistantService.hasMalformedClosedReportBlock(
                    ":::report\n{\"title\":\"缺正文\",\"markdown\":\"\"}\n:::")).isTrue();
        } finally {
            TimeZone.setDefault(prev);
        }
    }

    @Test
    void loadsPublishedMetricsAndRepoKnowledgeEnforcesFeishuAuthAndStreamsVerifiedMetric() throws Exception {
        AppAssistantConfigService configs = mock(AppAssistantConfigService.class);
        AppRepository apps = mock(AppRepository.class);
        VersionRepository versions = mock(VersionRepository.class);
        GitService git = mock(GitService.class);
        CloudService cloud = mock(CloudService.class);
        DataSourceService sources = mock(DataSourceService.class);
        UpstreamClient upstream = mock(UpstreamClient.class);
        LlmRouter router = mock(LlmRouter.class);
        UsageHook usage = mock(UsageHook.class);

        AppRow app = new AppRow(
                "app_c", "ws_c", "产线巡检", true, "日常开发", "班组巡检台账",
                "", "", "", false, "", "", false, "ready", "create", null, "template",
                true, "sc", List.of(), "ver_draft", "ver_pub", Instant.now(), Instant.now(), null);
        when(apps.findById("app_c")).thenReturn(Optional.of(app));
        when(versions.find("ver_pub")).thenReturn(Optional.of(new VersionRow(
                "ver_pub", "app_c", 1, "V1", "build", "sha_pub", "tree_pub", null, null, null, null, false, "", Instant.now())));
        when(versions.find("ver_draft")).thenReturn(Optional.of(new VersionRow(
                "ver_draft", "app_c", 2, "V2", "build", "sha_draft", "tree_draft", "ver_pub", null, null, null, false, "", Instant.now())));

        String pubMetrics = """
                {
                  "metrics": [
                    {
                      "key": "unhandled_count",
                      "label": "待处理巡检条数",
                      "aliases": ["未处理", "没处理"],
                      "table": "inspections",
                      "dateColumn": "created_at",
                      "filter": {"status__in": ["待处理", "处理中"]},
                      "aggregation": "count",
                      "description": "线上统一口径：待处理+处理中"
                    }
                  ]
                }
                """;
        when(git.readFile("app_c", "sha_pub", "cloud/metrics.json"))
                .thenReturn(Optional.of(pubMetrics.getBytes(StandardCharsets.UTF_8)));
        when(git.readFile("app_c", "sha_pub", "docs/PROJECT_NOTES.md"))
                .thenReturn(Optional.of("PUBLISHED_NOTE_ONLY".getBytes(StandardCharsets.UTF_8)));
        when(git.readFile(eq("app_c"), eq("sha_pub"), argThat(p -> !"cloud/metrics.json".equals(p) && !"docs/PROJECT_NOTES.md".equals(p))))
                .thenReturn(Optional.empty());
        when(git.readFile("app_c", "sha_draft", "docs/PROJECT_NOTES.md"))
                .thenReturn(Optional.of("SECRET_DRAFT_NOTE".getBytes(StandardCharsets.UTF_8)));

        when(configs.runtimeConfig("app_c")).thenReturn(new AppAssistantConfigService.AppConfig(
                "app_c", true, "builtin-default", "巡检助手",
                "", "", "", List.of(), List.of(), null,
                AppAssistantConfigService.Capabilities.ALL, Instant.now().toString()));
        LlmRoute route = new LlmRoute("http://mock.local/v1", "k", "deepseek-v4", "mock", Map.of(), null, "mock/deepseek-v4", true, false);
        when(router.forWorkspace(eq("ws_c"), any())).thenReturn(route);
        when(cloud.isOn("app_c")).thenReturn(true);
        when(cloud.canReadTable(eq("app_c"), eq("inspections"), any(), eq(true))).thenReturn(true);
        JsonNode tablePolicy = Json.read("""
                {
                  "preset": "own_admin_read",
                  "ownerField": "reporter",
                  "assigneeField": "assignee",
                  "readAllRoles": ["supervisor"],
                  "fields": {"status": {"enum": ["待处理", "处理中", "已处理"]}},
                  "transitions": {"status": [{"from": "待处理", "to": ["处理中", "已处理"]}]}
                }
                """);
        when(cloud.tables("app_c", true)).thenReturn(List.of(Map.of(
                "name", "inspections",
                "description", "班组巡检异常台账",
                "columns", Json.read("{\"shift\":\"text\",\"status\":\"text\",\"created_at\":\"timestamptz\"}"),
                "policy", tablePolicy)));
        CloudService.Cloud pubCloud = new CloudService.Cloud("app_c", "on", "app_app_c", "cloud/app_c/", new CloudService.Instant0("now"), true);
        when(cloud.forPublishedSite("app_c")).thenReturn(pubCloud);
        when(cloud.listWithCap(eq(pubCloud), eq("inspections"), anyMap(), any(), eq(5000))).thenReturn(Map.of(
                "rows", List.of(
                        Map.of("id", 1, "shift", "A班", "status", "待处理", "created_at", "2026-10-15T01:00:00+08:00"),
                        Map.of("id", 2, "shift", "A班", "status", "处理中", "created_at", "2026-10-15T09:00:00+08:00"),
                        Map.of("id", 3, "shift", "B班", "status", "待处理", "created_at", "2026-10-15T10:00:00+08:00")),
                "total", 3L));
        when(sources.boundSources("app_c")).thenReturn(List.of());

        List<JsonNode> requests = new ArrayList<>();
        AtomicInteger seq = new AtomicInteger();
        when(upstream.send(any(), eq("POST"), eq("/chat/completions"), any(byte[].class))).thenAnswer(inv -> {
            byte[] b = inv.getArgument(3);
            requests.add(Json.read(new String(b, StandardCharsets.UTF_8)));
            int step = seq.getAndIncrement();
            if (step == 0) {
                return fakeSseTool("call_1", "cloud_query",
                        "{\"table\":\"inspections\",\"where\":{\"status__in\":[\"待处理\",\"处理中\"]},\"limit\":100}");
            }
            if (step == 1) {
                // 先故意发一个非法运算符，验证 step_done.ok == false
                return fakeSseTool("call_2", "aggregate_dataset",
                        "{\"datasetId\":\"ds_1\",\"filters\":[{\"field\":\"status\",\"op\":\"bad_op\",\"value\":\"x\"}]}");
            }
            if (step == 2) {
                return fakeSseTool("call_3", "aggregate_dataset",
                        "{\"datasetId\":\"ds_1\",\"groupBy\":[\"shift\"],\"metrics\":[{\"op\":\"count\",\"alias\":\"cnt\"}]}");
            }
            // 模型故意口误输出 2 条（实际精确聚合 3 条），验证服务端自动附核验校正
            return fakeSseText("昨天还有 **2** 条未处理。");
        });

        AppAssistantService svc = new AppAssistantService(configs, apps, versions, git, cloud, sources, upstream, router, usage);

        // 1) pushReportToFeishu 拒绝匿名调用者（401）
        assertThatThrownBy(() -> svc.pushReportToFeishu("app_c", CloudPolicy.Who.ANON, Json.obj().put("summary", "hi")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(HttpStatus.UNAUTHORIZED));
        assertThatThrownBy(() -> svc.pushReportToFeishu("app_c", null, Json.obj().put("summary", "hi")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(HttpStatus.UNAUTHORIZED));

        // 2) 直接调用 loadMetricDefinitions 读取 published 版本
        var defs = svc.loadMetricDefinitions("app_c", "ver_pub");
        assertThat(defs).hasSize(1);
        assertThat(defs.get(0).key()).isEqualTo("unhandled_count");
        assertThat(defs.get(0).aliases()).containsExactly("未处理", "没处理");

        // 3) 发布态 site_assistant 流式对话
        CloudPolicy.Who visitor = new CloudPolicy.Who("u2", "zhangsan", "张三", false, null, Set.of("supervisor"), Set.of("m_inspect"), false);
        List<Map.Entry<String, JsonNode>> events = new ArrayList<>();
        StringBuilder deltas = new StringBuilder();
        svc.chatStream("app_c", visitor, "site_assistant",
                Json.obj().put("message", "昨天日报里还有几条没处理"),
                () -> false,
                (ev, data) -> {
                    JsonNode node = Json.M.valueToTree(data);
                    if ("reset_delta".equals(ev)) deltas.setLength(0);
                    else if ("delta".equals(ev)) deltas.append(node.path("text").asText(""));
                    events.add(Map.entry(ev, node));
                });

        // 绝不读取草稿 commit
        verify(git, never()).readFile(eq("app_c"), eq("sha_draft"), anyString());

        // cloud_query 使用 listWithCap(..., 5000) 且将 where 数组序列化为逗号串
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> qCap = ArgumentCaptor.forClass(Map.class);
        verify(cloud).listWithCap(eq(pubCloud), eq("inspections"), qCap.capture(), eq(visitor), eq(5000));
        assertThat(qCap.getValue().get("status__in")).isEqualTo("待处理,处理中");

        // system prompt 包含统一指标、表描述、策略/枚举/流转、访客角色、单日范围、权威优先级、线上笔记（不含草稿）
        String sysPrompt = requests.get(0).path("messages").get(0).path("content").asText();
        assertThat(sysPrompt)
                .contains("unhandled_count")
                .contains("待处理巡检条数")
                .contains("班组巡检异常台账")
                .contains("preset=own_admin_read")
                .contains("ownerField=reporter")
                .contains("assigneeField=assignee")
                .contains("readAllRoles=supervisor")
                .contains("待处理,处理中,已处理")
                .contains("状态流转")
                .contains("角色：supervisor")
                .contains("SINGLE_DAY")
                .contains("永远优先于")
                .contains("PUBLISHED_NOTE_ONLY")
                .doesNotContain("SECRET_DRAFT_NOTE");

        // step_done 携带 ok 布尔值（第 2 步 bad_op 为 false）
        List<JsonNode> stepDones = events.stream().filter(e -> "step_done".equals(e.getKey())).map(Map.Entry::getValue).toList();
        assertThat(stepDones).hasSize(3);
        assertThat(stepDones.get(0).path("ok").asBoolean()).isTrue();
        assertThat(stepDones.get(1).path("ok").asBoolean()).isFalse();
        assertThat(stepDones.get(2).path("ok").asBoolean()).isTrue();

        // verified_metric SSE 事件与 provenance 透传
        JsonNode vmEv = events.stream().filter(e -> "verified_metric".equals(e.getKey())).map(Map.Entry::getValue).findFirst().orElseThrow();
        assertThat(vmEv.path("value").asInt()).isEqualTo(3);
        assertThat(vmEv.path("matchedRows").asInt()).isEqualTo(3);
        assertThat(vmEv.path("groupSum").asInt()).isEqualTo(3);

        JsonNode provEv = events.stream().filter(e -> "provenance".equals(e.getKey())).map(Map.Entry::getValue).findFirst().orElseThrow();
        assertThat(provEv.path("visitorScope").asText()).contains("supervisor");
        assertThat(provEv.path("visitorRoles").get(0).asText()).isEqualTo("supervisor");
        assertThat(provEv.path("tableScopes").get(0).path("assigneeField").asText()).isEqualTo("assignee");
        assertThat(provEv.path("verifiedMetrics").get(0).path("value").asInt()).isEqualTo(3);
        assertThat(provEv.path("steps").get(1).path("ok").asBoolean()).isFalse();

        // DIRECT_LOOKUP 事后核验纠偏：模型口误 2 条 → reset_delta + 单一权威结论 3 条（绝不同时出现 2 条与尾注）
        long resetCount = events.stream().filter(e -> "reset_delta".equals(e.getKey())).count();
        assertThat(resetCount).isGreaterThanOrEqualTo(1);
        assertThat(deltas.toString()).isEqualTo("昨天还有 **3** 条未处理。");
        assertThat(deltas.toString()).doesNotContain("2 条").doesNotContain("**2**").doesNotContain("系统核验口径");

        // done 事件始终包含 verifiedMetrics、expectedVerifiedMetric、verifiedValue、verifiedCorrected、canonicalContent
        JsonNode doneEv = events.stream().filter(e -> "done".equals(e.getKey())).map(Map.Entry::getValue).findFirst().orElseThrow();
        assertThat(doneEv.path("incomplete").asBoolean(false)).isFalse();
        assertThat(doneEv.path("verifiedValue").asInt()).isEqualTo(3);
        assertThat(doneEv.path("verifiedCorrected").asBoolean()).isTrue();
        assertThat(doneEv.path("canonicalContent").asText()).isEqualTo("昨天还有 **3** 条未处理。");
        assertThat(doneEv.path("expectedVerifiedMetric").asBoolean()).isTrue();
        assertThat(doneEv.path("verifiedMetrics")).hasSize(1);
        assertThat(doneEv.path("verifiedMetrics").get(0).path("value").asInt()).isEqualTo(3);

        // provenance 逐源凭据身份：云表为 visitor，cloud/metrics.json 与文档为 repo_snapshot
        List<JsonNode> provSources = new ArrayList<>();
        provEv.path("sources").forEach(provSources::add);
        assertThat(provSources).anySatisfy(s -> {
            assertThat(s.path("name").asText()).contains("inspections");
            assertThat(s.path("authIdentity").asText()).isEqualTo("visitor");
            assertThat(s.path("authLabel").asText()).contains("当前访客本人权限").contains("zhangsan").contains("supervisor");
            assertThat(s.path("totalRows").asInt()).isEqualTo(3);
            assertThat(s.path("returnedRows").asInt()).isEqualTo(3);
            assertThat(s.path("partial").asBoolean()).isFalse();
        });
        assertThat(provSources).anySatisfy(s -> {
            assertThat(s.path("authIdentity").asText()).isEqualTo("repo_snapshot");
            assertThat(s.path("authLabel").asText()).isEqualTo("已发布应用文档快照");
        });
    }

    @Test
    void computesTrueGlobalAggregationsWithoutSummingGroupAvgMinMax() {
        AssistantDataAggregator agg = new AssistantDataAggregator();

        // 1) 等规模分组：A=[2, 2] (avg=2), B=[6, 6] (avg=6) -> 全局 avg=4, min=2, max=6, sum=16（绝不是 8！）
        String equalDs = agg.store("equal_scores", Json.read("""
                [
                  {"team": "A", "score": 2},
                  {"team": "A", "score": 2},
                  {"team": "B", "score": 6},
                  {"team": "B", "score": 6}
                ]
                """)).path("datasetId").asText();
        ObjectNode eqRes = agg.aggregate(equalDs, Json.read("""
                {
                  "groupBy": ["team"],
                  "metrics": [
                    {"op": "avg", "field": "score", "alias": "avg_score"},
                    {"op": "min", "field": "score", "alias": "min_score"},
                    {"op": "max", "field": "score", "alias": "max_score"},
                    {"op": "sum", "field": "score", "alias": "sum_score"}
                  ]
                }
                """));
        assertThat(eqRes.path("metricTotals").path("avg_score").asDouble()).isEqualTo(4.0);
        assertThat(eqRes.path("metricTotals").path("min_score").asDouble()).isEqualTo(2.0);
        assertThat(eqRes.path("metricTotals").path("max_score").asDouble()).isEqualTo(6.0);
        assertThat(eqRes.path("metricTotals").path("sum_score").asDouble()).isEqualTo(16.0);
        assertThat(eqRes.path("metricModes").path("avg_score").path("weighted").asBoolean()).isTrue();

        // 2) 不等规模分组：A=[2, 2, 2] (3行, avg=2), B=[6] (1行, avg=6) -> 全局加权 avg=(6+6)/4=3（绝不是 8，也不是非加权 4！）
        String weightedDs = agg.store("weighted_scores", Json.read("""
                [
                  {"team": "A", "score": 2},
                  {"team": "A", "score": 2},
                  {"team": "A", "score": 2},
                  {"team": "B", "score": 6}
                ]
                """)).path("datasetId").asText();
        JsonNode avgArgs = Json.read("""
                {
                  "groupBy": ["team"],
                  "metrics": [
                    {"op": "avg", "field": "score", "alias": "avg_score"},
                    {"op": "min", "field": "score", "alias": "min_score"},
                    {"op": "max", "field": "score", "alias": "max_score"}
                  ]
                }
                """);
        ObjectNode wRes = agg.aggregate(weightedDs, avgArgs);
        assertThat(wRes.path("metricTotals").path("avg_score").asDouble()).isEqualTo(3.0);
        assertThat(wRes.path("metricTotals").path("min_score").asDouble()).isEqualTo(2.0);
        assertThat(wRes.path("metricTotals").path("max_score").asDouble()).isEqualTo(6.0);

        ObjectNode wVm = AppAssistantService.buildVerifiedMetricFromAggregate(avgArgs, wRes);
        assertThat(wVm.path("aggregationOp").asText()).isEqualTo("avg");
        assertThat(wVm.path("value").asDouble()).isEqualTo(3.0);
        assertThat(wVm.path("weighted").asBoolean()).isTrue();
        assertThat(wVm.has("groupSum")).isFalse();

        // 3) 含 null 值行不计入 avg 分母：A=[2, null], B=[6] -> (2+6)/2 = 4
        String nullDs = agg.store("null_scores", Json.read("""
                [
                  {"team": "A", "score": 2},
                  {"team": "A", "score": null},
                  {"team": "B", "score": 6}
                ]
                """)).path("datasetId").asText();
        ObjectNode nullRes = agg.aggregate(nullDs, Json.read("""
                {"groupBy": ["team"], "metrics": [{"op": "avg", "field": "score", "alias": "avg_score"}]}
                """));
        assertThat(nullRes.path("metricTotals").path("avg_score").asDouble()).isEqualTo(4.0);
        assertThat(nullRes.path("metricModes").path("avg_score").path("nonNullCount").asInt()).isEqualTo(2);

        // 4) cloud_aggregate 分组 avg/min/max/sum：绝不对 avg/min/max 求和成 8
        ObjectNode caAvgWeighted = AppAssistantService.buildVerifiedMetricFromCloudAggregate(
                "scores",
                Json.read("{\"groupBy\":[\"team\"],\"avg\":[\"score\"],\"count\":true}"),
                List.of(
                        Map.of("team", "A", "avg_score", 2, "count", 3),
                        Map.of("team", "B", "avg_score", 6, "count", 1)));
        assertThat(caAvgWeighted.path("aggregationOp").asText()).isEqualTo("avg");
        assertThat(caAvgWeighted.path("value").asDouble()).isEqualTo(3.0);
        assertThat(caAvgWeighted.path("weighted").asBoolean()).isTrue();
        assertThat(caAvgWeighted.path("matchedRows").asInt()).isEqualTo(4);
        assertThat(caAvgWeighted.has("groupSum")).isFalse();

        ObjectNode caAvgNoWeight = AppAssistantService.buildVerifiedMetricFromCloudAggregate(
                "scores",
                Json.read("{\"groupBy\":[\"team\"],\"avg\":[\"score\"],\"count\":false}"),
                List.of(
                        Map.of("team", "A", "avg_score", 2),
                        Map.of("team", "B", "avg_score", 6)));
        assertThat(caAvgNoWeight.path("aggregationOp").asText()).isEqualTo("avg");
        assertThat(caAvgNoWeight.get("value").isNull()).isTrue();
        assertThat(caAvgNoWeight.path("totalOmitted").asBoolean()).isTrue();
        assertThat(caAvgNoWeight.path("weighted").asBoolean()).isFalse();
        assertThat(caAvgNoWeight.has("groupSum")).isFalse();

        ObjectNode caMin = AppAssistantService.buildVerifiedMetricFromCloudAggregate(
                "scores",
                Json.read("{\"groupBy\":[\"team\"],\"min\":[\"score\"]}"),
                List.of(Map.of("team", "A", "min_score", 2), Map.of("team", "B", "min_score", 6)));
        assertThat(caMin.path("aggregationOp").asText()).isEqualTo("min");
        assertThat(caMin.path("value").asDouble()).isEqualTo(2.0);
        assertThat(caMin.has("groupSum")).isFalse();

        ObjectNode caMax = AppAssistantService.buildVerifiedMetricFromCloudAggregate(
                "scores",
                Json.read("{\"groupBy\":[\"team\"],\"max\":[\"score\"]}"),
                List.of(Map.of("team", "A", "max_score", 2), Map.of("team", "B", "max_score", 6)));
        assertThat(caMax.path("aggregationOp").asText()).isEqualTo("max");
        assertThat(caMax.path("value").asDouble()).isEqualTo(6.0);
        assertThat(caMax.has("groupSum")).isFalse();
    }

    @Test
    void tracksExplicitPartialCoverageScopeAndGroupTruncation() {
        AssistantDataAggregator agg = new AssistantDataAggregator();
        // 源表共 30 行，但仅返回 3 行
        ObjectNode desc = agg.storeTableRows("云表:inspections", List.of(
                Map.of("id", 1, "shift", "A班", "status", "待处理"),
                Map.of("id", 2, "shift", "A班", "status", "待处理"),
                Map.of("id", 3, "shift", "B班", "status", "待处理")
        ), 30);
        assertThat(desc.path("sourceTotalRows").asInt()).isEqualTo(30);
        assertThat(desc.path("returnedRows").asInt()).isEqualTo(3);
        assertThat(desc.path("truncated").asBoolean()).isTrue();
        assertThat(desc.path("partial").asBoolean()).isTrue();
        assertThat(desc.path("coverageNote").asText()).contains("3").contains("30").contains("部分数据");

        JsonNode spec = Json.read("""
                {"groupBy": ["shift"], "metrics": [{"op": "count", "alias": "cnt"}], "limit": 1}
                """);
        ObjectNode aggOut = agg.aggregate(desc.path("datasetId").asText(), spec);
        assertThat(aggOut.path("sourceTotalRows").asInt()).isEqualTo(30);
        assertThat(aggOut.path("returnedRows").asInt()).isEqualTo(3);
        assertThat(aggOut.path("matchedRows").asInt()).isEqualTo(3);
        assertThat(aggOut.path("groupCount").asInt()).isEqualTo(2);
        assertThat(aggOut.path("returnedGroupCount").asInt()).isEqualTo(1);
        assertThat(aggOut.path("truncated").asBoolean()).isTrue();
        assertThat(aggOut.path("groupTruncated").asBoolean()).isTrue();
        assertThat(aggOut.path("partial").asBoolean()).isTrue();
        assertThat(aggOut.path("coverageNote").asText()).contains("3 / 共 30").contains("1 / 共 2");

        ObjectNode vm = AppAssistantService.buildVerifiedMetricFromAggregate(spec, aggOut);
        assertThat(vm.path("sourceTotalRows").asInt()).isEqualTo(30);
        assertThat(vm.path("totalRows").asInt()).isEqualTo(30);
        assertThat(vm.path("returnedRows").asInt()).isEqualTo(3);
        assertThat(vm.path("matchedRows").asInt()).isEqualTo(3);
        assertThat(vm.path("groupCount").asInt()).isEqualTo(2);
        assertThat(vm.path("returnedGroupCount").asInt()).isEqualTo(1);
        assertThat(vm.path("truncated").asBoolean()).isTrue();
        assertThat(vm.path("groupTruncated").asBoolean()).isTrue();
        assertThat(vm.path("partial").asBoolean()).isTrue();
        assertThat(vm.path("coverageNote").asText()).contains("部分数据");

        // cloud_aggregate 命中 1000 组上限时标记 groupTruncated / truncated / partial
        List<Map<String, Object>> thousandGroups = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            thousandGroups.add(Map.of("shift", "S" + i, "count", 1));
        }
        ObjectNode capVm = AppAssistantService.buildVerifiedMetricFromCloudAggregate(
                "inspections", Json.read("{\"groupBy\":[\"shift\"],\"count\":true}"), thousandGroups);
        assertThat(capVm.path("groupCount").asInt()).isEqualTo(1000);
        assertThat(capVm.path("returnedGroupCount").asInt()).isEqualTo(200);
        assertThat(capVm.path("groupTruncated").asBoolean()).isTrue();
        assertThat(capVm.path("truncated").asBoolean()).isTrue();
        assertThat(capVm.path("partial").asBoolean()).isTrue();
        assertThat(capVm.path("coverageNote").asText()).contains("1000");
    }

    @Test
    void separatesPerSourceCredentialIdentitiesAcrossVisitorConnectorAppCredentialAndSnapshot() throws Exception {
        // 1) 云表身份标签区分：访客本人 / 预览角色 / 作者管理员预览 / 匿名
        CloudPolicy.Who emp = new CloudPolicy.Who("u2", "lisi", "李四", false, null, Set.of("ops"), Set.of(), false);
        assertThat(AppAssistantService.resolveCloudAuthLabel(emp, true)).contains("当前访客本人权限").contains("lisi").contains("ops");
        CloudPolicy.Who previewRole = new CloudPolicy.Who("u1", "author", "作者", false, "preview", Set.of("inspector"), Set.of(), false);
        assertThat(AppAssistantService.resolveCloudAuthLabel(previewRole, false)).contains("预览身份").contains("inspector");
        CloudPolicy.Who previewAdmin = new CloudPolicy.Who("u1", "author", "作者", true, "preview");
        assertThat(AppAssistantService.resolveCloudAuthLabel(previewAdmin, false)).contains("作者/管理员权限").contains("预览");
        assertThat(AppAssistantService.resolveCloudAuthLabel(CloudPolicy.Who.ANON, true)).contains("访客公开视图");

        // 2) 多源混查流式对话：同时查询云表(visitor, 3/30 部分)、数据源(app_credential)、飞书多维表(connector)、指标快照(repo_snapshot)
        AppAssistantConfigService configs = mock(AppAssistantConfigService.class);
        AppRepository apps = mock(AppRepository.class);
        VersionRepository versions = mock(VersionRepository.class);
        GitService git = mock(GitService.class);
        CloudService cloud = mock(CloudService.class);
        DataSourceService sources = mock(DataSourceService.class);
        EnterpriseConnectorService connectors = mock(EnterpriseConnectorService.class);
        UpstreamClient upstream = mock(UpstreamClient.class);
        LlmRouter router = mock(LlmRouter.class);
        UsageHook usage = mock(UsageHook.class);

        AppRow app = new AppRow(
                "app_m", "ws_m", "综合看板", true, "日常开发", "多源看板",
                "", "", "", false, "", "", false, "ready", "create", null, "template",
                true, "sc", List.of(), "ver_d", "ver_p", Instant.now(), Instant.now(), null);
        when(apps.findById("app_m")).thenReturn(Optional.of(app));
        when(versions.find("ver_d")).thenReturn(Optional.of(new VersionRow(
                "ver_d", "app_m", 1, "V1", "build", "sha_d", "tree_d", null, null, null, null, false, "", Instant.now())));
        when(git.readFile("app_m", "sha_d", "cloud/metrics.json"))
                .thenReturn(Optional.of("{\"metrics\":[{\"key\":\"m1\",\"label\":\"待办\",\"table\":\"t1\"}]}".getBytes(StandardCharsets.UTF_8)));
        when(git.readFile(eq("app_m"), eq("sha_d"), argThat(p -> !"cloud/metrics.json".equals(p)))).thenReturn(Optional.empty());
        when(configs.runtimeConfig("app_m")).thenReturn(new AppAssistantConfigService.AppConfig(
                "app_m", true, "builtin-default", "综合助手", "", "", "", List.of(), List.of(), null,
                AppAssistantConfigService.Capabilities.ALL, Instant.now().toString()));
        when(router.forWorkspace(eq("ws_m"), any())).thenReturn(
                new LlmRoute("http://mock.local/v1", "k", "deepseek-v4", "mock", Map.of(), null, "mock/deepseek-v4", true, false));
        when(cloud.isOn("app_m")).thenReturn(true);
        when(cloud.canReadTable(eq("app_m"), eq("t1"), any(), eq(false))).thenReturn(true);
        when(cloud.tables("app_m", false)).thenReturn(List.of(Map.of("name", "t1", "columns", Map.of("id", "int"))));
        CloudService.Cloud draftCloud = new CloudService.Cloud("app_m", "on", "app_app_m", "cloud/app_m/", new CloudService.Instant0("now"), false);
        when(cloud.forSite("app_m")).thenReturn(draftCloud);
        when(cloud.listWithCap(eq(draftCloud), eq("t1"), anyMap(), any(), eq(5000))).thenReturn(Map.of(
                "rows", List.of(Map.of("id", 1), Map.of("id", 2), Map.of("id", 3)),
                "total", 30L));
        DataSourceService.Source erpSrc = new DataSourceService.Source(
                "src_1", "ws_m", "erp_api", "ERP接口", "外部工单", "GET", "https://erp.local/api",
                List.of(), "", "bearer", "", "", "", "2026-10-15T00:00:00Z");
        when(sources.boundSources("app_m")).thenReturn(List.of(erpSrc));
        when(sources.query(eq("app_m"), eq("erp_api"), any(), anyString(), any()))
                .thenReturn(Map.of("data", Map.of("rows", List.of(Map.of("order", "O1")), "total", 1)));
        when(connectors.listEnabledForWorkspace("ws_m")).thenReturn(List.of(
                Map.of("id", "conn_bt1", "kind", "feishu_bitable", "name", "巡检多维表")));
        when(connectors.bitableList(eq("conn_bt1"), eq("app_m"), anyMap()))
                .thenReturn(Map.of("data", Map.of("items", List.of(Map.of("record_id", "r1", "fields", Map.of("k", "v"))), "total", 5, "has_more", true)));

        AtomicInteger step = new AtomicInteger();
        when(upstream.send(any(), eq("POST"), eq("/chat/completions"), any(byte[].class))).thenAnswer(inv -> switch (step.getAndIncrement()) {
            case 0 -> fakeSseTool("c1", "cloud_query", "{\"table\":\"t1\",\"limit\":3}");
            case 1 -> fakeSseTool("c2", "source_query", "{\"key\":\"erp_api\"}");
            case 2 -> fakeSseTool("c3", "bitable_list", "{\"connectorId\":\"conn_bt1\"}");
            default -> fakeSseText("已核对三方来源（云表仅返回 3/30 行）。");
        });

        AppAssistantService svc = new AppAssistantService(configs, apps, versions, git, cloud, sources, upstream, router, usage);
        var connField = AppAssistantService.class.getDeclaredField("connectors");
        connField.setAccessible(true);
        connField.set(svc, connectors);

        List<Map.Entry<String, JsonNode>> evs = new ArrayList<>();
        svc.chatStream("app_m", previewRole, "preview_assistant",
                Json.obj().put("message", "对比三方数据"), () -> false,
                (ev, data) -> evs.add(Map.entry(ev, Json.M.valueToTree(data))));

        JsonNode prov = evs.stream().filter(e -> "provenance".equals(e.getKey())).map(Map.Entry::getValue).findFirst().orElseThrow();
        assertThat(prov.path("visitorScope").asText()).contains("外部源按各自凭据").doesNotContain("全部按员工本人权限");
        List<JsonNode> srcList = new ArrayList<>();
        prov.path("sources").forEach(srcList::add);
        assertThat(srcList).anySatisfy(s -> {
            assertThat(s.path("authIdentity").asText()).isEqualTo("visitor");
            assertThat(s.path("totalRows").asInt()).isEqualTo(30);
            assertThat(s.path("returnedRows").asInt()).isEqualTo(3);
            assertThat(s.path("partial").asBoolean()).isTrue();
        });
        assertThat(srcList).anySatisfy(s -> {
            assertThat(s.path("authIdentity").asText()).isEqualTo("app_credential");
            assertThat(s.path("authLabel").asText()).isEqualTo("数据源/应用凭据");
        });
        assertThat(srcList).anySatisfy(s -> {
            assertThat(s.path("authIdentity").asText()).isEqualTo("connector");
            assertThat(s.path("authLabel").asText()).isEqualTo("飞书连接器/机器人身份");
            assertThat(s.path("partial").asBoolean()).isTrue();
        });
        assertThat(srcList).anySatisfy(s -> {
            assertThat(s.path("authIdentity").asText()).isEqualTo("repo_snapshot");
            assertThat(s.path("authLabel").asText()).isEqualTo("草稿应用文档快照");
        });

        JsonNode done = evs.stream().filter(e -> "done".equals(e.getKey())).map(Map.Entry::getValue).findFirst().orElseThrow();
        assertThat(done.path("expectedVerifiedMetric").asBoolean()).isFalse();
        assertThat(done.path("verifiedMetrics").isArray()).isTrue();
        assertThat(done.path("verifiedMetrics")).isEmpty();
    }

    @Test
    void reconcilesChineseNumeralsZeroNegationAndDualNumbersInSameParagraph() {
        AssistantDataAggregator agg = new AssistantDataAggregator();
        String dsId = agg.store("云表:inspections", Json.read("""
                [
                  {"id": 1, "shift": "A班", "status": "待处理", "created_at": "2026-10-15"},
                  {"id": 2, "shift": "B班", "status": "待处理", "created_at": "2026-10-15"},
                  {"id": 3, "shift": "C班", "status": "待处理", "created_at": "2026-10-15"},
                  {"id": 4, "shift": "A班", "status": "已处理", "created_at": "2026-10-15"},
                  {"id": 5, "shift": "B班", "status": "已处理", "created_at": "2026-10-15"}
                ]
                """)).path("datasetId").asText();
        JsonNode args = Json.read("""
                {
                  "datasetId": "ds_1",
                  "filters": [
                    {"field": "created_at", "op": "eq", "value": "2026-10-15"},
                    {"field": "status", "op": "ne", "value": "已处理"}
                  ],
                  "metrics": [{"op": "count", "alias": "unhandled"}]
                }
                """);
        ObjectNode vmNoGroup = AppAssistantService.buildVerifiedMetricFromAggregate(args, agg.aggregate(dsId, args));
        assertThat(vmNoGroup.path("value").asInt()).isEqualTo(3);

        // Case A: 中文数字（还有两条 / 共二条 / 剩下两条 / 四项 / 零条）→ 改写为 3 条 / 3 项，有三条保持一致
        assertThat(AppAssistantService.reconcileProseWithVerifiedMetric("昨天还有两条未处理。", List.of(vmNoGroup)))
                .isEqualTo("昨天还有 3 条未处理。");
        assertThat(AppAssistantService.reconcileProseWithVerifiedMetric("昨天共二条待处理。", List.of(vmNoGroup)))
                .isEqualTo("昨天共 3 条待处理。");
        assertThat(AppAssistantService.reconcileProseWithVerifiedMetric("剩下两条未处理。", List.of(vmNoGroup)))
                .isEqualTo("剩下 3 条未处理。");
        assertThat(AppAssistantService.reconcileProseWithVerifiedMetric("四项待处理。", List.of(vmNoGroup)))
                .isEqualTo("3 项待处理。");
        assertThat(AppAssistantService.reconcileProseWithVerifiedMetric("昨天还有零条未处理。", List.of(vmNoGroup)))
                .isEqualTo("昨天还有 3 条未处理。");
        assertThat(AppAssistantService.reconcileProseWithVerifiedMetric("昨天有三条未处理。", List.of(vmNoGroup)))
                .isNull();

        // Case B: 零值/否定矛盾（verified=3 但正文说没有待处理记录 / 无待处理 / 暂无未处理 / 不存在待处理 / 均为已处理）
        for (String negProse : List.of(
                "昨天没有待处理记录。",
                "目前无待处理。",
                "昨天暂无未处理记录。",
                "不存在待处理工单。",
                "昨天记录均为已处理。"
        )) {
            String fixed = AppAssistantService.reconcileProseWithVerifiedMetric(negProse, List.of(vmNoGroup));
            assertThat(fixed).as("negProse=%s", negProse).isNotNull()
                    .contains("**3** 条")
                    .doesNotContain("没有待处理")
                    .doesNotContain("无待处理")
                    .doesNotContain("暂无未处理")
                    .doesNotContain("不存在待处理")
                    .doesNotContain("均为已处理");
        }

        // Case C: 同段出现两个矛盾数字（无对应分组小计时，统一回退为唯一权威结论 3 条）
        for (String dualProse : List.of(
                "昨天共 3 条，待处理还有 2 条。",
                "共 3 条待处理，也就是 2 条。",
                "昨天有 3 条，其中未处理共 2 条。"
        )) {
            String fixed = AppAssistantService.reconcileProseWithVerifiedMetric(dualProse, List.of(vmNoGroup));
            assertThat(fixed).as("dualProse=%s", dualProse).isNotNull()
                    .contains("**3** 条")
                    .doesNotContain("2 条");
        }

        // 正当补集表述（共 5 条，已处理 2 条，待处理 3 条）不误伤
        assertThat(AppAssistantService.reconcileProseWithVerifiedMetric(
                "昨天共 5 条记录，已处理 2 条，待处理 3 条。", List.of(vmNoGroup))).isNull();
    }

    @Test
    void enforcesNonNullAvgDenominatorAndPropagatesFeishuHasMoreUnknownTotalToSecondaryAgg() throws Exception {
        // 1) [2, null, 6] 与 [2, "", "  ", null, 6] 均按非空数值个数 2 作分母得 avg=4；全 null 得 null
        AssistantDataAggregator agg = new AssistantDataAggregator();
        String dsBlank = agg.store("score_blanks", Json.read("""
                [
                  {"team": "A", "score": 2},
                  {"team": "A", "score": ""},
                  {"team": "A", "score": "  "},
                  {"team": "A", "score": null},
                  {"team": "A", "score": 6}
                ]
                """)).path("datasetId").asText();
        ObjectNode avgRes = agg.aggregate(dsBlank, Json.read("""
                {"metrics": [{"op": "avg", "field": "score", "alias": "avg_score"}]}
                """));
        assertThat(avgRes.path("rows").get(0).path("avg_score").asDouble()).isEqualTo(4.0);
        assertThat(avgRes.path("metricTotals").path("avg_score").asDouble()).isEqualTo(4.0);
        assertThat(avgRes.path("metricModes").path("avg_score").path("nonNullCount").asInt()).isEqualTo(2);

        String dsAllNull = agg.store("score_all_null", Json.read("""
                [{"score": null}, {"score": ""}]
                """)).path("datasetId").asText();
        ObjectNode nullAvg = agg.aggregate(dsAllNull, Json.read("""
                {"metrics": [{"op": "avg", "field": "score", "alias": "avg_score"}]}
                """));
        assertThat(nullAvg.path("rows").get(0).get("avg_score").isNull()).isTrue();
        assertThat(nullAvg.path("metricTotals").get("avg_score").isNull()).isTrue();

        // 2) 3/30 截断数据集传入 compare_periods 也必须继承 partial=true / truncated=true / sourceTotalRows=30 / rawRowCount=3
        String truncDs = agg.storeTableRows("云表:inspections", List.of(
                Map.of("month", "9月", "shift", "A班", "val", 10),
                Map.of("month", "10月", "shift", "A班", "val", 20),
                Map.of("month", "10月", "shift", "B班", "val", 30)
        ), 30).path("datasetId").asText();
        ObjectNode cmpTrunc = agg.comparePeriods(truncDs, Json.read("""
                {
                  "periodField": "month",
                  "basePeriod": "9月",
                  "targetPeriod": "10月",
                  "groupBy": ["shift"],
                  "metrics": [{"op": "sum", "field": "val", "alias": "total"}]
                }
                """));
        assertThat(cmpTrunc.path("partial").asBoolean()).isTrue();
        assertThat(cmpTrunc.path("truncated").asBoolean()).isTrue();
        assertThat(cmpTrunc.path("sourceTotalRows").asInt()).isEqualTo(30);
        assertThat(cmpTrunc.path("rawRowCount").asInt()).isEqualTo(3);
        assertThat(cmpTrunc.path("returnedRows").asInt()).isEqualTo(3);
        assertThat(cmpTrunc.path("coverageNote").asText()).contains("3 / 共 30");

        // 3) 飞书 bitable_list 返回 has_more=true 且无 total → 端到端通过二次 aggregate_dataset 传播到 verified_metric
        AppAssistantConfigService configs = mock(AppAssistantConfigService.class);
        AppRepository apps = mock(AppRepository.class);
        VersionRepository versions = mock(VersionRepository.class);
        GitService git = mock(GitService.class);
        CloudService cloud = mock(CloudService.class);
        DataSourceService sources = mock(DataSourceService.class);
        EnterpriseConnectorService connectors = mock(EnterpriseConnectorService.class);
        UpstreamClient upstream = mock(UpstreamClient.class);
        LlmRouter router = mock(LlmRouter.class);
        UsageHook usage = mock(UsageHook.class);

        AppRow app = new AppRow(
                "app_fs", "ws_fs", "飞书巡检", true, "日常开发", "飞书多维表看板",
                "", "", "", false, "", "", false, "ready", "create", null, "template",
                true, "sfs", List.of(), null, null, Instant.now(), Instant.now(), null);
        when(apps.findById("app_fs")).thenReturn(Optional.of(app));
        when(configs.runtimeConfig("app_fs")).thenReturn(new AppAssistantConfigService.AppConfig(
                "app_fs", true, "builtin-default", "飞书助手", "", "", "", List.of(), List.of(), null,
                AppAssistantConfigService.Capabilities.ALL, Instant.now().toString()));
        when(router.forWorkspace(eq("ws_fs"), any())).thenReturn(
                new LlmRoute("http://mock.local/v1", "k", "deepseek-v4", "mock", Map.of(), null, "mock/deepseek-v4", true, false));
        when(cloud.isOn("app_fs")).thenReturn(false);
        when(sources.boundSources("app_fs")).thenReturn(List.of());
        when(connectors.listEnabledForWorkspace("ws_fs")).thenReturn(List.of(
                Map.of("id", "conn_bt_nometa", "kind", "feishu_bitable", "name", "无总数多维表")));
        when(connectors.bitableList(eq("conn_bt_nometa"), eq("app_fs"), anyMap())).thenReturn(Map.of(
                "data", Map.of(
                        "items", List.of(
                                Map.of("record_id", "r1", "fields", Map.of("shift", "A班", "status", "待处理")),
                                Map.of("record_id", "r2", "fields", Map.of("shift", "A班", "status", "待处理")),
                                Map.of("record_id", "r3", "fields", Map.of("shift", "B班", "status", "待处理"))
                        ),
                        "has_more", true,
                        "page_token", "next_tok_1"
                )));

        AtomicInteger step = new AtomicInteger();
        when(upstream.send(any(), eq("POST"), eq("/chat/completions"), any(byte[].class))).thenAnswer(inv -> switch (step.getAndIncrement()) {
            case 0 -> fakeSseTool("bt_1", "bitable_list", "{\"connectorId\":\"conn_bt_nometa\"}");
            case 1 -> fakeSseTool("bt_2", "aggregate_dataset",
                    "{\"datasetId\":\"ds_1\",\"groupBy\":[\"shift\"],\"metrics\":[{\"op\":\"count\",\"alias\":\"cnt\"}]}");
            default -> fakeSseText("当前分页共 3 条（A班 2 条，B班 1 条），飞书仍有后续分页且未提供总条数。");
        });

        AppAssistantService svc = new AppAssistantService(configs, apps, versions, git, cloud, sources, upstream, router, usage);
        var connField = AppAssistantService.class.getDeclaredField("connectors");
        connField.setAccessible(true);
        connField.set(svc, connectors);

        List<Map.Entry<String, JsonNode>> evs = new ArrayList<>();
        svc.chatStream("app_fs", new CloudPolicy.Who("u1", "emp_a", "员工A", false), "site_assistant",
                Json.obj().put("message", "飞书表里还有几条待处理"), () -> false,
                (ev, data) -> evs.add(Map.entry(ev, Json.M.valueToTree(data))));

        JsonNode vm = evs.stream().filter(e -> "verified_metric".equals(e.getKey())).map(Map.Entry::getValue).findFirst().orElseThrow();
        assertThat(vm.path("partial").asBoolean()).isTrue();
        assertThat(vm.path("truncated").asBoolean()).isTrue();
        assertThat(vm.path("hasMore").asBoolean()).isTrue();
        assertThat(vm.path("sourceTotalUnknown").asBoolean()).isTrue();
        assertThat(vm.get("sourceTotalRows").isNull()).isTrue();
        assertThat(vm.path("rawRowCount").asInt()).isEqualTo(3);
        assertThat(vm.path("groupCount").asInt()).isEqualTo(2);
        assertThat(vm.path("coverageNote").asText())
                .isEqualTo("仅获取当前分页 3 行（飞书返回 has_more=true 且未提供总条数），以下统计仅为部分数据，不可当成全量结论");
    }

    @Test
    void synthesizesVerifiedDirectAnswerWhenModelReturnsEmptyProseAfterVerifiedMetric() throws Exception {
        AppAssistantConfigService configs = mock(AppAssistantConfigService.class);
        AppRepository apps = mock(AppRepository.class);
        VersionRepository versions = mock(VersionRepository.class);
        GitService git = mock(GitService.class);
        CloudService cloud = mock(CloudService.class);
        DataSourceService sources = mock(DataSourceService.class);
        UpstreamClient upstream = mock(UpstreamClient.class);
        LlmRouter router = mock(LlmRouter.class);
        UsageHook usage = mock(UsageHook.class);

        AppRow app = new AppRow(
                "app_empty", "ws_e", "巡检看板", true, "日常开发", "巡检台账",
                "", "", "", false, "", "", false, "ready", "create", null, "template",
                true, "se", List.of(), null, null, Instant.now(), Instant.now(), null);
        when(apps.findById("app_empty")).thenReturn(Optional.of(app));
        when(configs.runtimeConfig("app_empty")).thenReturn(new AppAssistantConfigService.AppConfig(
                "app_empty", true, "builtin-default", "巡检助手", "", "", "", List.of(), List.of(), null,
                AppAssistantConfigService.Capabilities.ALL, Instant.now().toString()));
        when(router.forWorkspace(eq("ws_e"), any())).thenReturn(
                new LlmRoute("http://mock.local/v1", "k", "deepseek-v4", "mock", Map.of(), null, "mock/deepseek-v4", true, false));
        when(cloud.isOn("app_empty")).thenReturn(true);
        when(cloud.canReadTable(eq("app_empty"), eq("inspections"), any(), eq(true))).thenReturn(true);
        when(cloud.tables("app_empty", true)).thenReturn(List.of(Map.of(
                "name", "inspections",
                "columns", Map.of("shift", "text", "status", "text", "report_date", "text"))));
        CloudService.Cloud pubCloud = new CloudService.Cloud("app_empty", "on", "app_app_empty", "cloud/app_empty/", new CloudService.Instant0("now"), true);
        when(cloud.forPublishedSite("app_empty")).thenReturn(pubCloud);
        when(cloud.listWithCap(eq(pubCloud), eq("inspections"), anyMap(), any(), eq(5000))).thenReturn(Map.of(
                "rows", List.of(
                        Map.of("id", 1, "shift", "A班", "status", "待处理", "report_date", "2026-10-15"),
                        Map.of("id", 2, "shift", "A班", "status", "待处理", "report_date", "2026-10-15"),
                        Map.of("id", 3, "shift", "B班", "status", "待处理", "report_date", "2026-10-15")),
                "total", 3L));
        when(sources.boundSources("app_empty")).thenReturn(List.of());

        String emptyStopSse = "data: " + Json.write(Map.of("choices", List.of(Map.of(
                "index", 0, "delta", Map.of("reasoning_content", "已核对完"), "finish_reason", "stop")))) + "\n\n"
                + "data: [DONE]\n\n";
        AtomicInteger step = new AtomicInteger();
        when(upstream.send(any(), eq("POST"), eq("/chat/completions"), any(byte[].class))).thenAnswer(inv -> switch (step.getAndIncrement()) {
            case 0 -> fakeSseTool("q1", "cloud_query", "{\"table\":\"inspections\",\"limit\":100}");
            case 1 -> fakeSseTool("a1", "aggregate_dataset",
                    "{\"datasetId\":\"ds_1\",\"filters\":[{\"field\":\"report_date\",\"op\":\"eq\",\"value\":\"2026-10-15\"}],\"groupBy\":[\"shift\"],\"metrics\":[{\"op\":\"count\",\"alias\":\"cnt\"}]}");
            default -> rawResp(200, emptyStopSse);
        });

        AppAssistantService svc = new AppAssistantService(configs, apps, versions, git, cloud, sources, upstream, router, usage);
        List<Map.Entry<String, JsonNode>> evs = new ArrayList<>();
        StringBuilder deltas = new StringBuilder();
        svc.chatStream("app_empty", new CloudPolicy.Who("u1", "emp_a", "员工A", false), "site_assistant",
                Json.obj().put("message", "昨天日报里还有几条没处理"), () -> false,
                (ev, data) -> {
                    JsonNode node = Json.M.valueToTree(data);
                    if ("reset_delta".equals(ev)) deltas.setLength(0);
                    else if ("delta".equals(ev)) deltas.append(node.path("text").asText(""));
                    evs.add(Map.entry(ev, node));
                });

        JsonNode done = evs.stream().filter(e -> "done".equals(e.getKey())).map(Map.Entry::getValue).findFirst().orElseThrow();
        assertThat(done.path("incomplete").asBoolean()).isFalse();
        assertThat(done.path("verifiedDriven").asBoolean()).isTrue();
        assertThat(done.path("verifiedValue").asInt()).isEqualTo(3);
        assertThat(done.path("canonicalContent").asText())
                .contains("**3** 条")
                .contains("2026-10-15")
                .contains("inspections");
        assertThat(deltas.toString()).isEqualTo(done.path("canonicalContent").asText());
        assertThat(evs.stream().noneMatch(e -> "error".equals(e.getKey()))).isTrue();
    }

    private static HttpResponse<InputStream> fakeSseTool(String id, String fnName, String argsJson) {
        Map<String, Object> fn = Map.of("name", fnName, "arguments", argsJson);
        Map<String, Object> tc = Map.of("index", 0, "id", id, "type", "function", "function", fn);
        String body = "data: " + Json.write(Map.of("choices", List.of(Map.of("index", 0, "delta", Map.of("tool_calls", List.of(tc)))))) + "\n\n"
                + "data: " + Json.write(Map.of("choices", List.of(Map.of("index", 0, "delta", Map.of(), "finish_reason", "tool_calls")))) + "\n\n"
                + "data: [DONE]\n\n";
        return rawResp(200, body);
    }

    private static HttpResponse<InputStream> fakeSseText(String content) {
        String body = "data: " + Json.write(Map.of("choices", List.of(Map.of("index", 0, "delta", Map.of("content", content), "finish_reason", "stop")))) + "\n\n"
                + "data: [DONE]\n\n";
        return rawResp(200, body);
    }

    private static HttpResponse<InputStream> rawResp(int status, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return new HttpResponse<>() {
            @Override public int statusCode() { return status; }
            @Override public HttpRequest request() { return null; }
            @Override public Optional<HttpResponse<InputStream>> previousResponse() { return Optional.empty(); }
            @Override public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (a, b) -> true); }
            @Override public InputStream body() { return new ByteArrayInputStream(bytes); }
            @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
            @Override public URI uri() { return URI.create("http://mock.local/v1/chat/completions"); }
            @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
        };
    }
}
