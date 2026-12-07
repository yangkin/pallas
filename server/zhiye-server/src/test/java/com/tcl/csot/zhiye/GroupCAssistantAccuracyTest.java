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
        assertThat(AppAssistantService.classifyResponseMode("给我一份可以转发的班组汇总"))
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

            // 矛盾的正文（把 3 行说成 2 条或 4 条）自动追加系统核验口径
            String note2 = AppAssistantService.reconcileProseWithVerifiedMetric("昨天还有 **2** 条未处理。", List.of(vm));
            assertThat(note2).isNotNull().contains("**3** 条").contains("A班 2").contains("B班 1");
            String note4 = AppAssistantService.reconcileProseWithVerifiedMetric("昨天共有 4 条待处理。", List.of(vm));
            assertThat(note4).isNotNull().contains("**3** 条");

            // non_blank_field_count=2 与 matchedRows=3 区分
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
            String nbNote = AppAssistantService.reconcileProseWithVerifiedMetric("共 2 条未处理。", List.of(nbVm));
            assertThat(nbNote).isNotNull().contains("**3** 条").contains("非空计数为 2 条");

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

        // DIRECT_LOOKUP 事后核验纠偏：模型口误 2 条 → 追加系统核验 3 条 + done 携带 verifiedValue=3 & verifiedCorrected=true
        assertThat(deltas.toString()).contains("系统核验口径").contains("**3** 条");
        JsonNode doneEv = events.stream().filter(e -> "done".equals(e.getKey())).map(Map.Entry::getValue).findFirst().orElseThrow();
        assertThat(doneEv.path("incomplete").asBoolean(false)).isFalse();
        assertThat(doneEv.path("verifiedValue").asInt()).isEqualTo(3);
        assertThat(doneEv.path("verifiedCorrected").asBoolean()).isTrue();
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
