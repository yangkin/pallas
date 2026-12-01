package com.tcl.csot.zhiye.service.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 确定性服务端数据分析与聚合引擎单测：
 * 验证 BigDecimal 精度、嵌套 API 载荷解包、飞书多维表格 fields 展平、多维过滤/分组/排序/占比/环比与容错上限。
 */
class AssistantDataAggregatorTest {

    @Test
    void bigDecimalPrecisionAndMetricsAreExact() {
        AssistantDataAggregator agg = new AssistantDataAggregator();
        JsonNode payload = Json.read("""
                {
                  "code": 0,
                  "data": {
                    "records": [
                      {"dept": "T11", "month": "2026-01", "benefit": "¥100.10", "rate": "95.5%", "project": "P1"},
                      {"dept": "T11", "month": "2026-02", "benefit": "200.20", "rate": "97.5%", "project": "P2"},
                      {"dept": "T9",  "month": "2026-01", "benefit": "1,000.05", "rate": "92.0%", "project": "P1"},
                      {"dept": "T9",  "month": "2026-02", "benefit": "0.15", "rate": "94.0%", "project": "P3"}
                    ]
                  }
                }
                """);
        ObjectNode desc = agg.store("经营效益接口", payload);
        String dsId = desc.path("datasetId").asText();
        assertThat(desc.path("rowCount").asInt()).isEqualTo(4);
        assertThat(desc.path("truncated").asBoolean()).isFalse();

        // 全局聚合：0.10 + 0.20 + 0.05 + 0.15 = 0.50 -> 1300.5（无 IEEE-754 浮点尾差）
        ObjectNode total = agg.aggregate(dsId, Json.read("""
                {
                  "metrics": [
                    {"field": "benefit", "op": "sum", "alias": "total_benefit"},
                    {"field": "benefit", "op": "avg", "alias": "avg_benefit"},
                    {"field": "benefit", "op": "max", "alias": "max_benefit"},
                    {"field": "benefit", "op": "min", "alias": "min_benefit"},
                    {"field": "project", "op": "distinct_count", "alias": "unique_projects"},
                    {"op": "count", "alias": "cnt"}
                  ]
                }
                """));
        JsonNode row = total.path("rows").get(0);
        assertThat(row.path("total_benefit").asDouble()).isEqualTo(1300.5);
        assertThat(row.path("max_benefit").asDouble()).isEqualTo(1000.05);
        assertThat(row.path("min_benefit").asDouble()).isEqualTo(0.15);
        assertThat(row.path("unique_projects").asLong()).isEqualTo(3L);
        assertThat(row.path("cnt").asLong()).isEqualTo(4L);
    }

    @Test
    void groupByFiltersShareAndSortWorkDeterministically() {
        AssistantDataAggregator agg = new AssistantDataAggregator();
        JsonNode payload = Json.read("""
                [
                  {"dept": "T11", "status": "已验收", "benefit": 300},
                  {"dept": "T11", "status": "已验收", "benefit": 100},
                  {"dept": "T9",  "status": "已验收", "benefit": 600},
                  {"dept": "T4",  "status": "推进中", "benefit": 500}
                ]
                """);
        String dsId = agg.store("效益明细", payload).path("datasetId").asText();

        ObjectNode res = agg.aggregate(dsId, Json.read("""
                {
                  "filters": [
                    {"field": "status", "op": "eq", "value": "已验收"}
                  ],
                  "groupBy": ["dept"],
                  "metrics": [
                    {"field": "benefit", "op": "sum", "alias": "sum_benefit"},
                    {"op": "count", "alias": "projects"}
                  ],
                  "shareOf": "sum_benefit",
                  "sortBy": "sum_benefit",
                  "sortDir": "desc"
                }
                """));

        assertThat(res.path("matchedRows").asInt()).isEqualTo(3);
        assertThat(res.path("groupCount").asInt()).isEqualTo(2);
        JsonNode r0 = res.path("rows").get(0);
        JsonNode r1 = res.path("rows").get(1);
        assertThat(r0.path("dept").asText()).isEqualTo("T9");
        assertThat(r0.path("sum_benefit").asDouble()).isEqualTo(600.0);
        assertThat(r0.path("sum_benefit_share_pct").asDouble()).isEqualTo(60.0);
        assertThat(r1.path("dept").asText()).isEqualTo("T11");
        assertThat(r1.path("sum_benefit").asDouble()).isEqualTo(400.0);
        assertThat(r1.path("sum_benefit_share_pct").asDouble()).isEqualTo(40.0);
    }

    @Test
    void compareSeriesCalculatesMonthOverMonthPercentage() {
        AssistantDataAggregator agg = new AssistantDataAggregator();
        JsonNode payload = Json.read("""
                [
                  {"month": "2026-03", "benefit": 150},
                  {"month": "2026-01", "benefit": 100},
                  {"month": "2026-02", "benefit": 120}
                ]
                """);
        String dsId = agg.store("月度效益", payload).path("datasetId").asText();

        ObjectNode res = agg.aggregate(dsId, Json.read("""
                {
                  "groupBy": ["month"],
                  "metrics": [{"field": "benefit", "op": "sum", "alias": "total"}],
                  "compareSeries": true
                }
                """));

        JsonNode rows = res.path("rows");
        assertThat(rows.size()).isEqualTo(3);
        assertThat(rows.get(0).path("month").asText()).isEqualTo("2026-01");
        assertThat(rows.get(0).path("total_mom_pct").isNull()).isTrue();
        assertThat(rows.get(1).path("month").asText()).isEqualTo("2026-02");
        assertThat(rows.get(1).path("total_mom_pct").asDouble()).isEqualTo(20.0);
        assertThat(rows.get(2).path("month").asText()).isEqualTo("2026-03");
        assertThat(rows.get(2).path("total_mom_pct").asDouble()).isEqualTo(25.0);
    }

    @Test
    void flattensFeishuBitableFieldsAndHandlesMissingDataset() {
        AssistantDataAggregator agg = new AssistantDataAggregator();
        JsonNode bitablePayload = Json.read("""
                {
                  "records": [
                    {"record_id": "rec_1", "fields": {"厂区": "T11", "降本金额": 80.5}},
                    {"record_id": "rec_2", "fields": {"厂区": "T11", "降本金额": 19.5}}
                  ]
                }
                """);
        String dsId = agg.store("飞书降本台账", bitablePayload).path("datasetId").asText();
        ObjectNode res = agg.aggregate(dsId, Json.read("""
                {
                  "groupBy": ["厂区"],
                  "metrics": [{"field": "降本金额", "op": "sum", "alias": "total"}]
                }
                """));
        assertThat(res.path("rows").get(0).path("厂区").asText()).isEqualTo("T11");
        assertThat(res.path("rows").get(0).path("total").asDouble()).isEqualTo(100.0);

        ObjectNode err = agg.aggregate("ds_missing", Json.obj());
        assertThat(err.path("error").asText()).contains("未找到数据集");
    }
}
