package com.tcl.csot.zhiye.service.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.util.Json;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.IsoFields;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 服务端确定性数据分析与聚合引擎（单次对话生命周期内存隔离）：
 * - 数据源/云表/飞书多维表格/页面上下文返回的原始列表自动暂存为 datasetId，只向模型返回字段结构与前 6 行样例，避免大 JSON 撑爆上下文；
 * - 模型通过 aggregate_dataset 与 compare_periods 工具调用本引擎，使用 BigDecimal 执行精确的筛选、时间分桶、分组、
 *   SUM/AVG/COUNT/MIN/MAX、TopN、占比、逐期环比与跨期归因贡献度拆解，彻底杜绝大模型肉眼心算误差。
 */
public class AssistantDataAggregator {
    private static final int MAX_DATASETS = 12;
    private static final int MAX_ROWS_PER_DATASET = 5_000;
    private static final int PREVIEW_ROWS = 6;
    private static final int MAX_PREVIEW_CHARS = 4_000;
    private static final MathContext MC = new MathContext(16, RoundingMode.HALF_UP);

    private static final Pattern YMD_RE = Pattern.compile("^(\\d{4})[-/.年](\\d{1,2})[-/.月](\\d{1,2})日?(?:([T\\s].*))?$");
    private static final Pattern DATE_ONLY_RE = Pattern.compile("^(\\d{4})[-/.年](\\d{1,2})[-/.月](\\d{1,2})日?$");
    private static final Pattern ISO_TZ_RE = Pattern.compile(
            "^\\d{4}-\\d{2}-\\d{2}[T\\s]\\d{2}:\\d{2}(?::\\d{2}(?:\\.\\d{1,9})?)?(?:[Zz]|[+-]\\d{2}(?::?\\d{2})?)$");
    private static final Set<String> SUPPORTED_FILTER_OPS = Set.of(
            "eq", "=", "ne", "!=", "<>", "gt", ">", "gte", ">=", "lt", "<", "lte", "<=",
            "contains", "not_contains", "in", "not_in", "not_empty", "is_empty");
    private static final Set<String> SUPPORTED_METRIC_OPS = Set.of(
            "count", "distinct_count", "sum", "avg", "min", "max");
    private static final Pattern YM_RE = Pattern.compile("^(\\d{4})[-/.年](\\d{1,2})月?$");
    private static final Pattern MONTH_ONLY_RE = Pattern.compile("^0?(\\d{1,2})月$");
    private static final Pattern YQ_RE = Pattern.compile("^(\\d{4})(?:[-/.\\s年]?(?:[Qq]|第))([1-4])(?:季度?)?$");
    private static final Pattern Q_ONLY_RE = Pattern.compile("^(?:[Qq]|第)([1-4])(?:季度?)?$");
    private static final Pattern YW_RE = Pattern.compile("^(\\d{4})(?:[-/.\\s年]?(?:[Ww]|第))(\\d{1,2})周?$");
    private static final Pattern W_ONLY_RE = Pattern.compile("^(?:[Ww]|第)(\\d{1,2})周?$");

    public record Dataset(
            String id,
            String label,
            List<Map<String, Object>> rows,
            boolean truncated,
            int rawCount,
            boolean hasMore,
            boolean sourceTotalUnknown,
            int rawRowCount
    ) {
        public Dataset(String id, String label, List<Map<String, Object>> rows, boolean truncated, int rawCount) {
            this(id, label, rows, truncated, rawCount, false, false, rows == null ? 0 : rows.size());
        }
    }

    private final Map<String, Dataset> datasets = new LinkedHashMap<>();
    private int seq = 0;

    /** 从任意常见 API JSON 载荷里自动抽取记录数组并注册为 datasetId（线程安全，支持并发多工具写入）。 */
    public synchronized ObjectNode store(String label, JsonNode payload) {
        return store(label, payload, -1, false, false);
    }

    /** 注册 JSON 载荷，并允许显式传入上游声明的 sourceTotal 以如实标记是否被分页截断。 */
    public synchronized ObjectNode store(String label, JsonNode payload, int sourceTotal) {
        return store(label, payload, sourceTotal, false, false);
    }

    /** 注册 JSON 载荷，支持显式标记上游分页 hasMore 与总条数未知（sourceTotalUnknown），并向下游聚合与跨期对比传播。 */
    public synchronized ObjectNode store(String label, JsonNode payload, int sourceTotal,
                                         boolean hasMore, boolean sourceTotalUnknown) {
        List<Map<String, Object>> rows = new ArrayList<>();
        ArrayNode arr = extractArray(payload);
        int rawCount = arr == null ? 0 : arr.size();
        if (arr != null) {
            for (JsonNode item : arr) {
                if (rows.size() >= MAX_ROWS_PER_DATASET) break;
                rows.add(flattenRow(item));
            }
        } else if (payload != null && payload.isObject() && !payload.isEmpty()) {
            rows.add(flattenRow(payload));
            rawCount = 1;
        }
        boolean effectiveHasMore = hasMore || detectHasMore(payload);
        boolean effectiveTotalUnknown = sourceTotalUnknown || (effectiveHasMore && sourceTotal <= 0);
        int effectiveTotal = effectiveTotalUnknown
                ? -1
                : (sourceTotal >= 0 ? Math.max(sourceTotal, rawCount) : rawCount);
        return registerDataset(label, rows, effectiveTotal, effectiveHasMore, effectiveTotalUnknown);
    }

    /** 直接注册已结构化的行列表（供 pageContext.tables、pageContext.custom、cloud_query、cloud_aggregate 复用）。 */
    public synchronized ObjectNode storeTableRows(String label, List<Map<String, Object>> rows, int sourceTotal) {
        return storeTableRows(label, rows, sourceTotal, false, false);
    }

    /** 直接注册已结构化的行列表，并显式记录 hasMore / sourceTotalUnknown。 */
    public synchronized ObjectNode storeTableRows(String label, List<Map<String, Object>> rows, int sourceTotal,
                                                  boolean hasMore, boolean sourceTotalUnknown) {
        List<Map<String, Object>> copied = new ArrayList<>();
        int inputSize = rows == null ? 0 : rows.size();
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                if (copied.size() >= MAX_ROWS_PER_DATASET) break;
                copied.add(row == null ? new LinkedHashMap<>() : new LinkedHashMap<>(row));
            }
        }
        boolean effectiveTotalUnknown = sourceTotalUnknown || (hasMore && sourceTotal <= 0);
        int effectiveTotal = effectiveTotalUnknown ? -1 : Math.max(sourceTotal, inputSize);
        return registerDataset(label, copied, effectiveTotal, hasMore, effectiveTotalUnknown);
    }

    private ObjectNode registerDataset(String label, List<Map<String, Object>> rows, int sourceTotal,
                                       boolean hasMore, boolean sourceTotalUnknown) {
        if (datasets.size() >= MAX_DATASETS) {
            String oldest = datasets.keySet().iterator().next();
            datasets.remove(oldest);
        }
        String id = "ds_" + (++seq);
        boolean truncated = hasMore || sourceTotalUnknown || (sourceTotal > rows.size());
        int storedRawCount = sourceTotalUnknown ? -1 : Math.max(sourceTotal, rows.size());
        Dataset ds = new Dataset(
                id,
                label == null || label.isBlank() ? id : label,
                rows,
                truncated,
                storedRawCount,
                hasMore,
                sourceTotalUnknown,
                rows.size());
        datasets.put(id, ds);
        return describe(ds);
    }

    private static boolean detectHasMore(JsonNode payload) {
        if (payload == null || !payload.isObject()) return false;
        if (payload.path("has_more").asBoolean(false) || payload.path("hasMore").asBoolean(false)) return true;
        JsonNode data = payload.get("data");
        return data != null && data.isObject()
                && (data.path("has_more").asBoolean(false) || data.path("hasMore").asBoolean(false));
    }

    public synchronized Dataset get(String datasetId) {
        return datasetId == null ? null : datasets.get(datasetId.trim());
    }

    /** 确定性聚合：支持 filters / dateGrain / dateField / groupBy / metrics / sortBy / sortDir / limit / shareOf / compareSeries / compareMetric。 */
    public ObjectNode aggregate(String datasetId, JsonNode spec) {
        Dataset ds = get(datasetId);
        if (ds == null) {
            return Json.obj().put("error", "未找到数据集 " + datasetId + "，请先调用查数工具获取数据。");
        }
        JsonNode s = spec == null || !spec.isObject() ? Json.obj() : spec;
        Set<String> knownColumns = collectKnownColumns(ds.rows());
        ObjectNode filterErr = validateFilters(s.get("filters"), knownColumns, !ds.rows().isEmpty());
        if (filterErr != null) return filterErr;

        List<String> groupBy = new ArrayList<>(readStrings(s.get("groupBy")));
        String dateGrain = normalizeGrain(s.path("dateGrain").asText(""));
        String dateField = s.path("dateField").asText("").trim();
        String grainCol = "";
        if (!dateGrain.isEmpty()) {
            if (!dateField.isEmpty()) {
                grainCol = dateField;
                if (!groupBy.contains(dateField)) groupBy.add(0, dateField);
            } else if (!groupBy.isEmpty()) {
                grainCol = groupBy.get(0);
            }
        }
        if (!ds.rows().isEmpty()) {
            if (!dateField.isEmpty() && !knownColumns.contains(dateField)) {
                return unknownColumnError("日期字段", dateField, knownColumns);
            }
            for (String g : groupBy) {
                if (!knownColumns.contains(g)) {
                    return unknownColumnError("分组字段", g, knownColumns);
                }
            }
        }

        List<MetricSpec> metrics = parseMetrics(s.get("metrics"));
        if (metrics.isEmpty()) {
            metrics = List.of(new MetricSpec("count", null, "count"));
        }
        ObjectNode metricErr = validateMetrics(metrics, knownColumns, !ds.rows().isEmpty());
        if (metricErr != null) return metricErr;

        List<Map<String, Object>> filtered = applyFilters(ds.rows(), s.get("filters"));

        // 按分组键聚合（保持插入顺序）
        Map<List<String>, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (Map<String, Object> row : filtered) {
            List<String> key = new ArrayList<>(groupBy.size());
            for (String g : groupBy) {
                Object raw = row.get(g);
                if (!grainCol.isEmpty() && g.equals(grainCol)) {
                    key.add(extractDateBucket(raw, dateGrain));
                } else {
                    key.add(asString(raw));
                }
            }
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
        }
        if (groups.isEmpty() && groupBy.isEmpty()) {
            groups.put(List.of(), List.of());
        }

        List<Map<String, Object>> outRows = new ArrayList<>(groups.size());
        for (var entry : groups.entrySet()) {
            Map<String, Object> r = new LinkedHashMap<>();
            List<String> gk = entry.getKey();
            for (int i = 0; i < groupBy.size(); i++) {
                r.put(groupBy.get(i), gk.get(i));
            }
            List<Map<String, Object>> bucket = entry.getValue();
            for (MetricSpec m : metrics) {
                r.put(m.alias(), computeMetric(bucket, m));
            }
            outRows.add(r);
        }

        // 可选：计算占比（shareOf 指向某个数值指标别名）
        String shareOf = s.path("shareOf").asText("").trim();
        if (!shareOf.isEmpty() && outRows.size() > 1) {
            BigDecimal total = BigDecimal.ZERO;
            for (Map<String, Object> r : outRows) {
                BigDecimal v = toDecimal(r.get(shareOf));
                if (v != null) total = total.add(v);
            }
            for (Map<String, Object> r : outRows) {
                BigDecimal v = toDecimal(r.get(shareOf));
                if (v != null && total.compareTo(BigDecimal.ZERO) != 0) {
                    BigDecimal pct = v.multiply(BigDecimal.valueOf(100), MC).divide(total, 2, RoundingMode.HALF_UP);
                    r.put(shareOf + "_share_pct", pct.doubleValue());
                } else {
                    r.put(shareOf + "_share_pct", 0.0);
                }
            }
        }

        // 可选：按单维有序序列自动算逐期环比（强制先按时间/自然顺序升序排列再算所有数值指标的 _mom_delta 和 _mom_pct）
        boolean compareSeries = s.path("compareSeries").asBoolean(false);
        if (compareSeries && groupBy.size() == 1 && outRows.size() >= 2) {
            String g0 = groupBy.get(0);
            outRows.sort((a, b) -> compareValues(a.get(g0), b.get(g0)));

            String explicitMetric = s.path("compareMetric").asText("").trim();
            List<String> targetMetrics = new ArrayList<>();
            if (!explicitMetric.isEmpty() && outRows.get(0).containsKey(explicitMetric)) {
                targetMetrics.add(explicitMetric);
            } else {
                for (MetricSpec m : metrics) {
                    targetMetrics.add(m.alias());
                }
            }
            for (String tm : targetMetrics) {
                BigDecimal prev = null;
                for (Map<String, Object> r : outRows) {
                    BigDecimal cur = toDecimal(r.get(tm));
                    if (prev != null && cur != null) {
                        BigDecimal delta = cur.subtract(prev);
                        r.put(tm + "_mom_delta", cleanNumber(delta));
                        if (prev.compareTo(BigDecimal.ZERO) != 0) {
                            BigDecimal mom = delta.multiply(BigDecimal.valueOf(100), MC)
                                    .divide(prev.abs(), 2, RoundingMode.HALF_UP);
                            r.put(tm + "_mom_pct", mom.doubleValue());
                        } else {
                            r.put(tm + "_mom_pct", null);
                        }
                    } else {
                        r.put(tm + "_mom_delta", null);
                        r.put(tm + "_mom_pct", null);
                    }
                    prev = cur;
                }
            }
        }

        // 排序（放在 compareSeries 之后，保证环比始终按时间先后计算，同时保留用户期望的展示排序）
        String sortBy = s.path("sortBy").asText("").trim();
        boolean desc = !"asc".equalsIgnoreCase(s.path("sortDir").asText("desc"));
        if (!sortBy.isEmpty()) {
            outRows.sort((a, b) -> {
                int cmp = compareValues(a.get(sortBy), b.get(sortBy));
                return desc ? -cmp : cmp;
            });
        }

        int limit = Math.max(1, Math.min(200, s.path("limit").asInt(50)));
        boolean sliced = outRows.size() > limit;
        List<Map<String, Object>> finalRows = sliced ? outRows.subList(0, limit) : outRows;

        int groupCountSum = 0;
        for (List<Map<String, Object>> bucket : groups.values()) {
            groupCountSum += bucket.size();
        }

        int returnedRows = ds.rows().size();
        int rawRowCount = ds.rawRowCount();
        boolean hasMore = ds.hasMore();
        boolean sourceTotalUnknown = ds.sourceTotalUnknown();
        int sourceTotalRows = sourceTotalUnknown ? -1 : Math.max(ds.rawCount(), returnedRows);
        boolean truncated = ds.truncated() || hasMore || sourceTotalUnknown || (!sourceTotalUnknown && returnedRows < sourceTotalRows);
        int returnedGroupCount = finalRows.size();
        boolean groupTruncated = sliced;
        boolean partial = truncated || hasMore || sourceTotalUnknown || groupTruncated;

        ObjectNode res = Json.obj();
        res.put("datasetId", ds.id());
        res.put("sourceLabel", ds.label());
        res.put("rawRowCount", rawRowCount);
        res.put("totalRows", returnedRows);
        if (sourceTotalUnknown) {
            res.putNull("sourceTotal");
            res.putNull("sourceTotalRows");
        } else {
            res.put("sourceTotal", sourceTotalRows);
            res.put("sourceTotalRows", sourceTotalRows);
        }
        res.put("returnedRows", returnedRows);
        res.put("hasMore", hasMore);
        res.put("sourceTotalUnknown", sourceTotalUnknown);
        res.put("matchedRows", filtered.size());
        res.put("matchedRowCount", filtered.size());
        res.put("grandTotal", filtered.size());
        res.put("groupCount", outRows.size());
        res.put("returnedGroupCount", returnedGroupCount);
        if (!groupBy.isEmpty()) {
            res.put("groupCountSum", groupCountSum);
            res.put("groupSumMatchesTotal", groupCountSum == filtered.size());
        }
        boolean hasCountMetric = false;
        boolean hasNonBlankCount = false;
        ObjectNode metricModes = Json.obj();
        ObjectNode metricTotals = Json.obj();
        List<String> nonBlankWarnings = new ArrayList<>();
        for (MetricSpec m : metrics) {
            // 直接基于全部命中行 filtered 计算真实全局聚合值，严禁对分组 avg/min/max 求和
            BigDecimal totalVal = computeMetricDecimal(filtered, m);
            putCleanNumber(metricTotals, m.alias(), totalVal);
            if ("count".equals(m.op())) {
                hasCountMetric = true;
                String modeStr = m.field() == null ? "row_count" : "non_blank_field_count";
                ObjectNode mm = metricModes.putObject(m.alias());
                mm.put("op", "count");
                mm.put("countMode", modeStr);
                mm.put("globalMode", modeStr);
                if (m.field() != null) {
                    hasNonBlankCount = true;
                    mm.put("field", m.field());
                    long nb = totalVal == null ? 0L : totalVal.longValue();
                    mm.put("nonBlankTotal", nb);
                    mm.put("matchedRowCount", filtered.size());
                    if (nb != filtered.size()) {
                        nonBlankWarnings.add(m.alias() + "=count(" + m.field() + ")=" + nb
                                + " 为非空字段计数，不同于匹配总行数 matchedRows/grandTotal=" + filtered.size());
                    }
                }
            } else {
                ObjectNode mm = metricModes.putObject(m.alias());
                mm.put("op", m.op());
                if (m.field() != null) mm.put("field", m.field());
                if ("avg".equals(m.op())) {
                    mm.put("globalMode", "row_weighted_avg");
                    mm.put("weighted", true);
                    mm.put("nonNullCount", countNonNullNumeric(filtered, m.field()));
                } else if ("min".equals(m.op()) || "max".equals(m.op()) || "sum".equals(m.op())) {
                    mm.put("globalMode", "global_" + m.op());
                    mm.put("nonNullCount", countNonNullNumeric(filtered, m.field()));
                } else if ("distinct_count".equals(m.op())) {
                    mm.put("globalMode", "global_distinct_count");
                }
            }
        }
        if (hasCountMetric) {
            res.put("countMode", hasNonBlankCount ? "non_blank_field_count" : "row_count");
        }
        res.set("metricModes", metricModes);
        res.set("metricTotals", metricTotals);
        if (!nonBlankWarnings.isEmpty()) {
            res.put("countWarning", String.join("；", nonBlankWarnings));
        }
        res.put("truncatedSource", truncated);
        res.put("truncatedGroups", groupTruncated);
        res.put("truncated", truncated);
        res.put("groupTruncated", groupTruncated);
        res.put("partial", partial);
        String coverageNote = buildCoverageNote(ds.label(), truncated, hasMore, sourceTotalUnknown, returnedRows, sourceTotalRows,
                groupTruncated, returnedGroupCount, outRows.size(), filtered.size());
        if (coverageNote != null) {
            res.put("coverageNote", coverageNote);
        }
        res.set("rows", Json.M.valueToTree(finalRows));
        return res;
    }

    /**
     * 精确 BigDecimal 跨期对比与归因贡献度拆解引擎：
     * - 对比 basePeriod 与 targetPeriod 的整体指标（base / current / delta / growth_pct）；
     * - 传入 groupBy（1~2 个归因维度）时，覆盖任一期出现过的全部分组，计算每组对整体变化的 contribution_pct，
     *   按 |primaryDelta| 倒序排列并在超限时自动汇总为 other；
     * - 若任一期命中 0 行，自动附上按时间升序排列的 availablePeriods，帮助模型精准对齐周期取值。
     */
    public ObjectNode comparePeriods(String datasetId, JsonNode spec) {
        Dataset ds = get(datasetId);
        if (ds == null) {
            return Json.obj().put("error", "未找到数据集 " + datasetId + "，请先调用查数工具获取数据。");
        }
        JsonNode s = spec == null || !spec.isObject() ? Json.obj() : spec;
        String periodField = s.path("periodField").asText("").trim();
        if (periodField.isEmpty()) {
            return Json.obj().put("error", "缺少 periodField 参数（时间或周期字段名）。");
        }
        String basePeriodRaw = s.path("basePeriod").asText("").trim();
        String targetPeriodRaw = s.path("targetPeriod").asText("").trim();
        if (basePeriodRaw.isEmpty() || targetPeriodRaw.isEmpty()) {
            return Json.obj().put("error", "缺少 basePeriod 或 targetPeriod 参数。");
        }

        String dateGrain = normalizeGrain(s.path("dateGrain").asText(""));
        Set<String> knownColumns = collectKnownColumns(ds.rows());
        if (!ds.rows().isEmpty() && !knownColumns.contains(periodField)) {
            return unknownColumnError("周期字段", periodField, knownColumns);
        }
        ObjectNode filterErr = validateFilters(s.get("filters"), knownColumns, !ds.rows().isEmpty());
        if (filterErr != null) return filterErr;

        List<String> groupBy = new ArrayList<>(readStrings(s.get("groupBy")));
        if (groupBy.size() > 2) groupBy = new ArrayList<>(groupBy.subList(0, 2));
        if (!ds.rows().isEmpty()) {
            for (String g : groupBy) {
                if (!knownColumns.contains(g)) {
                    return unknownColumnError("分组字段", g, knownColumns);
                }
            }
        }

        List<MetricSpec> metrics = parseMetrics(s.get("metrics"));
        if (metrics.isEmpty()) {
            metrics = List.of(new MetricSpec("count", null, "rows"));
        }
        ObjectNode metricErr = validateMetrics(metrics, knownColumns, !ds.rows().isEmpty());
        if (metricErr != null) return metricErr;

        List<Map<String, Object>> filtered = applyFilters(ds.rows(), s.get("filters"));
        String primaryMetric = s.path("primaryMetric").asText("").trim();
        final String resolvedPrimary;
        if (!primaryMetric.isEmpty() && metrics.stream().anyMatch(m -> m.alias().equals(primaryMetric))) {
            resolvedPrimary = primaryMetric;
        } else {
            resolvedPrimary = metrics.get(0).alias();
        }

        String normBase = canonicalPeriodValue(basePeriodRaw, dateGrain);
        String normTarget = canonicalPeriodValue(targetPeriodRaw, dateGrain);

        List<Map<String, Object>> baseRows = new ArrayList<>();
        List<Map<String, Object>> targetRows = new ArrayList<>();
        Set<String> seenPeriods = new LinkedHashSet<>();

        for (Map<String, Object> row : filtered) {
            String bucket = canonicalPeriodValue(row.get(periodField), dateGrain);
            if (!bucket.isEmpty() && !"（空）".equals(bucket)) {
                seenPeriods.add(bucket);
            }
            if (periodMatches(bucket, normBase)) {
                baseRows.add(row);
            }
            if (periodMatches(bucket, normTarget)) {
                targetRows.add(row);
            }
        }

        // 计算整体指标（exact BigDecimal）
        Map<String, BigDecimal> overallDeltas = new LinkedHashMap<>();
        ObjectNode overallMetricsNode = Json.obj();
        for (MetricSpec m : metrics) {
            BigDecimal baseVal = computeMetricDecimal(baseRows, m);
            BigDecimal curVal = computeMetricDecimal(targetRows, m);
            BigDecimal delta = (baseVal != null && curVal != null) ? curVal.subtract(baseVal) : null;
            overallDeltas.put(m.alias(), delta);
            overallMetricsNode.set(m.alias(), buildPeriodMetricNode(baseVal, curVal, delta, false, null));
        }

        ObjectNode overallNode = Json.obj();
        overallNode.put("baseRows", baseRows.size());
        overallNode.put("targetRows", targetRows.size());
        overallNode.put("totalMatchedRows", filtered.size());
        overallNode.set("metrics", overallMetricsNode);

        ObjectNode res = Json.obj();
        res.put("datasetId", ds.id());
        res.put("sourceLabel", ds.label());
        res.put("periodField", periodField);
        if (!dateGrain.isEmpty()) res.put("dateGrain", dateGrain);
        res.put("basePeriod", normBase);
        res.put("targetPeriod", normTarget);
        res.put("primaryMetric", resolvedPrimary);
        int cmpReturnedRows = ds.rows().size();
        int cmpRawRowCount = ds.rawRowCount();
        boolean cmpHasMore = ds.hasMore();
        boolean cmpTotalUnknown = ds.sourceTotalUnknown();
        int cmpSourceTotalRows = cmpTotalUnknown ? -1 : Math.max(ds.rawCount(), cmpReturnedRows);
        boolean cmpTruncated = ds.truncated() || cmpHasMore || cmpTotalUnknown || (!cmpTotalUnknown && cmpReturnedRows < cmpSourceTotalRows);
        res.put("rawRowCount", cmpRawRowCount);
        res.put("totalRows", cmpReturnedRows);
        if (cmpTotalUnknown) {
            res.putNull("sourceTotal");
            res.putNull("sourceTotalRows");
        } else {
            res.put("sourceTotal", cmpSourceTotalRows);
            res.put("sourceTotalRows", cmpSourceTotalRows);
        }
        res.put("returnedRows", cmpReturnedRows);
        res.put("hasMore", cmpHasMore);
        res.put("sourceTotalUnknown", cmpTotalUnknown);
        res.put("truncatedSource", cmpTruncated);
        res.put("truncated", cmpTruncated);
        res.put("partial", cmpTruncated);
        String cmpNote = buildCoverageNote(ds.label(), cmpTruncated, cmpHasMore, cmpTotalUnknown, cmpReturnedRows, cmpSourceTotalRows,
                false, 0, 0, filtered.size());
        if (cmpNote != null) {
            res.put("coverageNote", cmpNote);
        }
        res.set("overall", overallNode);

        // 维度归因拆解（当指定 groupBy 时）
        if (!groupBy.isEmpty()) {
            Map<List<String>, List<Map<String, Object>>> baseGroups = new LinkedHashMap<>();
            Map<List<String>, List<Map<String, Object>>> targetGroups = new LinkedHashMap<>();
            Set<List<String>> allKeys = new LinkedHashSet<>();

            for (Map<String, Object> row : baseRows) {
                List<String> gk = extractGroupKey(row, groupBy);
                allKeys.add(gk);
                baseGroups.computeIfAbsent(gk, k -> new ArrayList<>()).add(row);
            }
            for (Map<String, Object> row : targetRows) {
                List<String> gk = extractGroupKey(row, groupBy);
                allKeys.add(gk);
                targetGroups.computeIfAbsent(gk, k -> new ArrayList<>()).add(row);
            }

            record BreakdownEntry(
                    List<String> key,
                    List<Map<String, Object>> bRows,
                    List<Map<String, Object>> tRows,
                    BigDecimal primaryAbsDelta,
                    BigDecimal primaryCurrent,
                    ObjectNode node
            ) {}

            List<BreakdownEntry> entries = new ArrayList<>(allKeys.size());
            for (List<String> gk : allKeys) {
                List<Map<String, Object>> bList = baseGroups.getOrDefault(gk, List.of());
                List<Map<String, Object>> tList = targetGroups.getOrDefault(gk, List.of());
                ObjectNode item = Json.obj();
                for (int i = 0; i < groupBy.size(); i++) {
                    item.put(groupBy.get(i), gk.get(i));
                }
                item.put("baseRows", bList.size());
                item.put("targetRows", tList.size());
                ObjectNode mNode = Json.obj();
                BigDecimal primAbs = BigDecimal.ZERO;
                BigDecimal primCur = BigDecimal.ZERO;
                for (MetricSpec m : metrics) {
                    BigDecimal bVal = computeMetricDecimal(bList, m);
                    BigDecimal tVal = computeMetricDecimal(tList, m);
                    BigDecimal delta = (bVal != null && tVal != null) ? tVal.subtract(bVal) : null;
                    BigDecimal ovDelta = overallDeltas.get(m.alias());
                    mNode.set(m.alias(), buildPeriodMetricNode(bVal, tVal, delta, true, ovDelta));
                    if (m.alias().equals(resolvedPrimary)) {
                        primAbs = delta == null ? BigDecimal.ZERO : delta.abs();
                        primCur = tVal == null ? BigDecimal.ZERO : tVal;
                    }
                }
                item.set("metrics", mNode);
                entries.add(new BreakdownEntry(gk, bList, tList, primAbs, primCur, item));
            }

            entries.sort((a, b) -> {
                int c = b.primaryAbsDelta().compareTo(a.primaryAbsDelta());
                if (c != 0) return c;
                c = b.primaryCurrent().compareTo(a.primaryCurrent());
                if (c != 0) return c;
                return compareKeyLists(a.key(), b.key());
            });

            int limit = Math.max(1, Math.min(100, s.path("limit").asInt(30)));
            boolean sliced = entries.size() > limit;
            ArrayNode breakdownArr = res.putArray("breakdown");
            int take = sliced ? limit : entries.size();
            for (int i = 0; i < take; i++) {
                breakdownArr.add(entries.get(i).node());
            }
            res.put("breakdownTotalGroups", entries.size());
            res.put("returnedGroupCount", take);
            res.put("truncatedBreakdown", sliced);
            res.put("groupTruncated", sliced);
            if (sliced) {
                res.put("partial", true);
                String note = buildCoverageNote(ds.label(), cmpTruncated, cmpHasMore, cmpTotalUnknown, cmpReturnedRows, cmpSourceTotalRows,
                        true, take, entries.size(), filtered.size());
                if (note != null) res.put("coverageNote", note);
            }

            if (sliced) {
                List<Map<String, Object>> otherBase = new ArrayList<>();
                List<Map<String, Object>> otherTarget = new ArrayList<>();
                for (int i = limit; i < entries.size(); i++) {
                    otherBase.addAll(entries.get(i).bRows());
                    otherTarget.addAll(entries.get(i).tRows());
                }
                ObjectNode otherNode = Json.obj();
                otherNode.put("groupCount", entries.size() - limit);
                otherNode.put("baseRows", otherBase.size());
                otherNode.put("targetRows", otherTarget.size());
                ObjectNode otherMetrics = Json.obj();
                for (MetricSpec m : metrics) {
                    BigDecimal bVal = computeMetricDecimal(otherBase, m);
                    BigDecimal tVal = computeMetricDecimal(otherTarget, m);
                    BigDecimal delta = (bVal != null && tVal != null) ? tVal.subtract(bVal) : null;
                    otherMetrics.set(m.alias(), buildPeriodMetricNode(bVal, tVal, delta, true, overallDeltas.get(m.alias())));
                }
                otherNode.set("metrics", otherMetrics);
                res.set("other", otherNode);
            }
        }

        // 若基期或目标期未命中任何行，附上按时间正序排列的 availablePeriods
        if (baseRows.isEmpty() || targetRows.isEmpty()) {
            List<String> sortedPeriods = new ArrayList<>(seenPeriods);
            sortedPeriods.sort(AssistantDataAggregator::compareValues);
            ArrayNode avail = res.putArray("availablePeriods");
            int maxAvail = Math.min(60, sortedPeriods.size());
            for (int i = 0; i < maxAvail; i++) {
                avail.add(sortedPeriods.get(i));
            }
        }
        return res;
    }

    private static ObjectNode buildPeriodMetricNode(BigDecimal baseVal, BigDecimal curVal, BigDecimal delta,
                                                    boolean includeContribution, BigDecimal overallDelta) {
        ObjectNode node = Json.obj();
        putCleanNumber(node, "base", baseVal);
        putCleanNumber(node, "current", curVal);
        putCleanNumber(node, "delta", delta);
        if (baseVal != null && curVal != null && delta != null && baseVal.compareTo(BigDecimal.ZERO) != 0) {
            BigDecimal growthPct = delta.multiply(BigDecimal.valueOf(100), MC)
                    .divide(baseVal.abs(), 2, RoundingMode.HALF_UP);
            node.put("growth_pct", growthPct.doubleValue());
        } else {
            node.putNull("growth_pct");
        }
        if (includeContribution) {
            if (delta != null && overallDelta != null && overallDelta.compareTo(BigDecimal.ZERO) != 0) {
                BigDecimal contribPct = delta.multiply(BigDecimal.valueOf(100), MC)
                        .divide(overallDelta, 2, RoundingMode.HALF_UP);
                node.put("contribution_pct", contribPct.doubleValue());
            } else {
                node.putNull("contribution_pct");
            }
        }
        return node;
    }

    private static void putCleanNumber(ObjectNode node, String field, BigDecimal val) {
        if (val == null) {
            node.putNull(field);
            return;
        }
        Object clean = cleanNumber(val);
        if (clean instanceof Long l) node.put(field, l);
        else if (clean instanceof Double d) node.put(field, d);
        else node.put(field, val.doubleValue());
    }

    private static List<String> extractGroupKey(Map<String, Object> row, List<String> groupBy) {
        List<String> key = new ArrayList<>(groupBy.size());
        for (String g : groupBy) {
            key.add(asString(row.get(g)));
        }
        return key;
    }

    private static int compareKeyLists(List<String> a, List<String> b) {
        int n = Math.min(a.size(), b.size());
        for (int i = 0; i < n; i++) {
            int c = compareValues(a.get(i), b.get(i));
            if (c != 0) return c;
        }
        return Integer.compare(a.size(), b.size());
    }

    private ObjectNode describe(Dataset ds) {
        int returnedRows = ds.rows().size();
        int rawRowCount = ds.rawRowCount();
        boolean hasMore = ds.hasMore();
        boolean sourceTotalUnknown = ds.sourceTotalUnknown();
        int sourceTotalRows = sourceTotalUnknown ? -1 : Math.max(ds.rawCount(), returnedRows);
        boolean truncated = ds.truncated() || hasMore || sourceTotalUnknown || (!sourceTotalUnknown && returnedRows < sourceTotalRows);
        ObjectNode o = Json.obj();
        o.put("datasetId", ds.id());
        o.put("label", ds.label());
        o.put("rowCount", returnedRows);
        o.put("rawRowCount", rawRowCount);
        o.put("returnedRows", returnedRows);
        if (sourceTotalUnknown) {
            o.put("rawCount", returnedRows);
            o.putNull("sourceTotal");
            o.putNull("sourceTotalRows");
        } else {
            o.put("rawCount", sourceTotalRows);
            o.put("sourceTotal", sourceTotalRows);
            o.put("sourceTotalRows", sourceTotalRows);
        }
        o.put("hasMore", hasMore);
        o.put("sourceTotalUnknown", sourceTotalUnknown);
        o.put("truncated", truncated);
        o.put("partial", truncated);
        String note = buildCoverageNote(ds.label(), truncated, hasMore, sourceTotalUnknown, returnedRows, sourceTotalRows,
                false, 0, 0, returnedRows);
        if (note != null) {
            o.put("coverageNote", note);
        }
        Map<String, String> colTypes = new LinkedHashMap<>();
        Map<String, Object> samples = new LinkedHashMap<>();
        int scan = Math.min(ds.rows().size(), 100);
        for (int i = 0; i < scan; i++) {
            for (var e : ds.rows().get(i).entrySet()) {
                String k = e.getKey();
                Object v = e.getValue();
                if (v == null || String.valueOf(v).isBlank()) continue;
                samples.putIfAbsent(k, v);
                String t = toDecimal(v) != null ? "number" : (v instanceof Boolean ? "boolean" : "string");
                colTypes.merge(k, t, (a, b) -> a.equals(b) ? a : "string");
            }
        }
        ArrayNode cols = o.putArray("columns");
        for (var e : colTypes.entrySet()) {
            ObjectNode c = cols.addObject();
            c.put("name", e.getKey());
            c.put("type", e.getValue());
            Object sample = samples.get(e.getKey());
            if (sample != null) c.put("sample", cap(String.valueOf(sample), 60));
        }
        ArrayNode previewArr = o.putArray("previewRows");
        int previewBudget = MAX_PREVIEW_CHARS;
        int limit = Math.min(PREVIEW_ROWS, ds.rows().size());
        for (int i = 0; i < limit && previewBudget > 0; i++) {
            Map<String, Object> compact = new LinkedHashMap<>();
            for (var e : ds.rows().get(i).entrySet()) {
                Object v = e.getValue();
                if (v instanceof String s && s.length() > 120) compact.put(e.getKey(), cap(s, 120));
                else compact.put(e.getKey(), v);
            }
            JsonNode rowNode = Json.M.valueToTree(compact);
            int rowLen = Json.write(rowNode).length();
            if (previewArr.size() > 0 && rowLen > previewBudget) break;
            previewArr.add(rowNode);
            previewBudget -= rowLen;
        }
        return o;
    }

    private static ArrayNode extractArray(JsonNode payload) {
        if (payload == null || payload.isNull()) return null;
        if (payload.isArray()) return (ArrayNode) payload;
        if (!payload.isObject()) return null;
        // 常见企业 API 与云表/飞书多维表格载荷路径
        for (String key : List.of("rows", "items", "list", "records", "result", "results", "data")) {
            JsonNode child = payload.get(key);
            if (child != null && child.isArray()) return (ArrayNode) child;
        }
        JsonNode data = payload.get("data");
        if (data != null && data.isObject()) {
            for (String key : List.of("rows", "items", "list", "records", "content", "result", "data")) {
                JsonNode child = data.get(key);
                if (child != null && child.isArray()) return (ArrayNode) child;
            }
        }
        // 兜底：找对象里最大的子数组
        ArrayNode best = null;
        var fields = payload.fields();
        while (fields.hasNext()) {
            var f = fields.next();
            if (f.getValue().isArray() && (best == null || f.getValue().size() > best.size())) {
                best = (ArrayNode) f.getValue();
            }
        }
        return best;
    }

    private static Map<String, Object> flattenRow(JsonNode item) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (item == null || item.isNull()) return map;
        if (!item.isObject()) {
            map.put("value", unwrap(item));
            return map;
        }
        // 飞书多维表格记录形如 { record_id, fields: { ... } }：自动把 fields 提升到顶层方便聚合
        if (item.has("fields") && item.get("fields").isObject()) {
            if (item.has("record_id")) map.put("record_id", item.path("record_id").asText(""));
            var ff = item.get("fields").fields();
            while (ff.hasNext()) {
                var e = ff.next();
                map.put(e.getKey(), unwrap(e.getValue()));
            }
            return map;
        }
        var fields = item.fields();
        while (fields.hasNext()) {
            var e = fields.next();
            JsonNode v = e.getValue();
            if (v.isObject() && v.size() <= 8) {
                var sub = v.fields();
                while (sub.hasNext()) {
                    var se = sub.next();
                    map.put(e.getKey() + "." + se.getKey(), unwrap(se.getValue()));
                }
            } else {
                map.put(e.getKey(), unwrap(v));
            }
        }
        return map;
    }

    private static Object unwrap(JsonNode v) {
        if (v == null || v.isNull()) return null;
        if (v.isNumber()) return v.decimalValue();
        if (v.isBoolean()) return v.booleanValue();
        if (v.isTextual()) return v.asText();
        if (v.isArray()) {
            List<String> parts = new ArrayList<>();
            for (JsonNode n : v) {
                if (n.isObject() && n.has("text")) parts.add(n.path("text").asText(""));
                else if (n.isObject() && n.has("name")) parts.add(n.path("name").asText(""));
                else parts.add(n.asText(""));
            }
            return String.join(", ", parts);
        }
        return v.toString();
    }

    private record MetricSpec(String op, String field, String alias) {}

    private static List<MetricSpec> parseMetrics(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        List<MetricSpec> out = new ArrayList<>();
        for (JsonNode n : arr) {
            if (!n.isObject()) continue;
            String op = n.path("op").asText("count").trim().toLowerCase(Locale.ROOT);
            String field = n.path("field").asText("").trim();
            String alias = n.path("alias").asText("").trim();
            if (alias.isEmpty()) alias = field.isEmpty() ? op : op + "_" + field;
            out.add(new MetricSpec(op, field.isEmpty() ? null : field, alias));
        }
        return out;
    }

    private static Set<String> collectKnownColumns(List<Map<String, Object>> rows) {
        Set<String> cols = new LinkedHashSet<>();
        for (Map<String, Object> row : rows) {
            if (row != null) cols.addAll(row.keySet());
        }
        return cols;
    }

    private static ObjectNode unknownColumnError(String kind, String col, Set<String> knownColumns) {
        ObjectNode err = Json.obj();
        err.put("error", "未知" + kind + "「" + col + "」，可用字段：" + String.join(", ", knownColumns));
        ArrayNode avail = err.putArray("availableColumns");
        for (String c : knownColumns) avail.add(c);
        return err;
    }

    private static ObjectNode validateFilters(JsonNode filters, Set<String> knownColumns, boolean checkColumns) {
        if (filters == null || filters.isNull()) return null;
        if (!filters.isArray()) {
            return Json.obj().put("error", "filters 参数必须是数组。");
        }
        for (JsonNode f : filters) {
            if (f == null || !f.isObject()) {
                return Json.obj().put("error", "filters 中的每一项必须是 JSON 对象（{field, op, value}）。");
            }
            String field = f.path("field").asText("").trim();
            if (field.isEmpty()) {
                return Json.obj().put("error", "filter 缺少 field 字段名。");
            }
            if (checkColumns && !knownColumns.contains(field)) {
                return unknownColumnError("筛选字段", field, knownColumns);
            }
            String rawOp = f.hasNonNull("op") ? f.path("op").asText("").trim() : "";
            String op = rawOp.isEmpty() ? "eq" : rawOp.toLowerCase(Locale.ROOT);
            if (!SUPPORTED_FILTER_OPS.contains(op)) {
                return Json.obj().put("error", "不支持的筛选运算符「" + rawOp
                        + "」，支持：eq/=/ne/!=/<>/gt/>/gte/>=/lt/</lte/<=/contains/not_contains/in/not_in/not_empty/is_empty。");
            }
            if (("in".equals(op) || "not_in".equals(op)) && (f.get("value") == null || !f.get("value").isArray())) {
                return Json.obj().put("error", "筛选运算符「" + op + "」的 value 必须是数组。");
            }
        }
        return null;
    }

    private static ObjectNode validateMetrics(List<MetricSpec> metrics, Set<String> knownColumns, boolean checkColumns) {
        for (MetricSpec m : metrics) {
            if (!SUPPORTED_METRIC_OPS.contains(m.op())) {
                return Json.obj().put("error", "不支持的统计指标运算符「" + m.op()
                        + "」，支持：count / distinct_count / sum / avg / min / max。");
            }
            if (checkColumns && m.field() != null && !knownColumns.contains(m.field())) {
                return unknownColumnError("指标字段", m.field(), knownColumns);
            }
        }
        return null;
    }

    private static List<Map<String, Object>> applyFilters(List<Map<String, Object>> rows, JsonNode filters) {
        if (filters == null || !filters.isArray() || filters.isEmpty()) return rows;
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            boolean ok = true;
            for (JsonNode f : filters) {
                if (!matchesFilter(row, f)) {
                    ok = false;
                    break;
                }
            }
            if (ok) out.add(row);
        }
        return out;
    }

    private static boolean matchesFilter(Map<String, Object> row, JsonNode f) {
        if (f == null || !f.isObject()) return false;
        String field = f.path("field").asText("").trim();
        if (field.isEmpty()) return false;
        String rawOp = f.hasNonNull("op") ? f.path("op").asText("").trim() : "";
        String op = rawOp.isEmpty() ? "eq" : rawOp.toLowerCase(Locale.ROOT);
        Object actual = row.get(field);
        JsonNode valNode = f.get("value");
        boolean actualBlank = actual == null || (actual instanceof String s && s.isBlank());
        return switch (op) {
            case "not_empty" -> !actualBlank;
            case "is_empty" -> actualBlank;
            case "eq", "=" -> compareFilterValues(actual, unwrap(valNode)) == 0;
            case "ne", "!=", "<>" -> compareFilterValues(actual, unwrap(valNode)) != 0;
            case "gt", ">" -> !actualBlank && compareFilterValues(actual, unwrap(valNode)) > 0;
            case "gte", ">=" -> !actualBlank && compareFilterValues(actual, unwrap(valNode)) >= 0;
            case "lt", "<" -> !actualBlank && compareFilterValues(actual, unwrap(valNode)) < 0;
            case "lte", "<=" -> !actualBlank && compareFilterValues(actual, unwrap(valNode)) <= 0;
            case "contains" -> actual != null && valNode != null && !valNode.isNull()
                    && String.valueOf(actual).toLowerCase(Locale.ROOT).contains(valNode.asText("").toLowerCase(Locale.ROOT));
            case "not_contains" -> valNode == null || valNode.isNull() || actual == null
                    || !String.valueOf(actual).toLowerCase(Locale.ROOT).contains(valNode.asText("").toLowerCase(Locale.ROOT));
            case "in" -> {
                if (valNode == null || !valNode.isArray()) yield false;
                for (JsonNode v : valNode) {
                    if (compareFilterValues(actual, unwrap(v)) == 0) yield true;
                }
                yield false;
            }
            case "not_in" -> {
                if (valNode == null || !valNode.isArray()) yield false;
                for (JsonNode v : valNode) {
                    if (compareFilterValues(actual, unwrap(v)) == 0) yield false;
                }
                yield true;
            }
            default -> false;
        };
    }

    /** 筛选专用值比较：支持 date-only（YYYY-MM-DD）与 ISO UTC/带时区时间戳按本地日期对齐比较。 */
    private static int compareFilterValues(Object actual, Object expected) {
        if (expected instanceof String es) {
            LocalDate expDate = parseDateOnly(es);
            if (expDate != null && actual != null) {
                LocalDate actDate = extractLocalDate(actual, ZoneId.systemDefault());
                if (actDate != null) return actDate.compareTo(expDate);
            }
        }
        return compareValues(actual, expected);
    }

    private static LocalDate parseDateOnly(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        Matcher m = DATE_ONLY_RE.matcher(s);
        if (!m.matches()) return null;
        try {
            return LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
        } catch (Exception e) {
            return null;
        }
    }

    private static Instant parseIsoInstant(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (!ISO_TZ_RE.matcher(s).matches()) return null;
        String iso = s.replace(' ', 'T');
        if (iso.endsWith("z")) iso = iso.substring(0, iso.length() - 1) + "Z";
        // 兼容 PG 短偏移量 +00 / +08 或无冒号 +0800
        int len = iso.length();
        if (len >= 3 && (iso.charAt(len - 3) == '+' || iso.charAt(len - 3) == '-')) {
            iso = iso + ":00";
        } else if (len >= 5 && (iso.charAt(len - 5) == '+' || iso.charAt(len - 5) == '-')
                && Character.isDigit(iso.charAt(len - 4)) && Character.isDigit(iso.charAt(len - 1))) {
            iso = iso.substring(0, len - 2) + ":" + iso.substring(len - 2);
        }
        try {
            return OffsetDateTime.parse(iso).toInstant();
        } catch (Exception ignored) {
            try {
                return Instant.parse(iso);
            } catch (Exception ignored2) {
                return null;
            }
        }
    }

    static LocalDate extractLocalDate(Object value, ZoneId zone) {
        if (value == null) return null;
        ZoneId z = zone == null ? ZoneId.systemDefault() : zone;
        // 1) 13 位毫秒 / 10 位秒时间戳
        BigDecimal num = toDecimal(value);
        if (num != null && num.scale() <= 0) {
            try {
                long lv = num.longValueExact();
                if (lv >= 1_000_000_000_000L && lv <= 9_999_999_999_999L) {
                    return Instant.ofEpochMilli(lv).atZone(z).toLocalDate();
                } else if (lv >= 1_000_000_000L && lv <= 9_999_999_999L) {
                    return Instant.ofEpochSecond(lv).atZone(z).toLocalDate();
                }
            } catch (ArithmeticException ignored) { }
        }
        String s = String.valueOf(value).trim();
        if (s.isEmpty()) return null;
        // 2) 带 Z 或时区偏移的 ISO 时间戳 → 先转本地时区再取 YYYY-MM-DD
        Instant inst = parseIsoInstant(s);
        if (inst != null) {
            return inst.atZone(z).toLocalDate();
        }
        // 3) 无时区偏移的本地日期 / 日期时间字符串
        Matcher mYmd = YMD_RE.matcher(s);
        if (mYmd.matches()) {
            try {
                return LocalDate.of(Integer.parseInt(mYmd.group(1)), Integer.parseInt(mYmd.group(2)), Integer.parseInt(mYmd.group(3)));
            } catch (Exception ignored) { }
        }
        return null;
    }

    private static Object computeMetric(List<Map<String, Object>> bucket, MetricSpec m) {
        BigDecimal d = computeMetricDecimal(bucket, m);
        return d == null ? null : cleanNumber(d);
    }

    private static BigDecimal computeMetricDecimal(List<Map<String, Object>> bucket, MetricSpec m) {
        return switch (m.op()) {
            case "count" -> {
                if (m.field() == null) yield BigDecimal.valueOf(bucket.size());
                long c = 0;
                for (var r : bucket) {
                    Object v = r.get(m.field());
                    if (v != null && !String.valueOf(v).isBlank()) c++;
                }
                yield BigDecimal.valueOf(c);
            }
            case "distinct_count" -> {
                Set<String> set = new HashSet<>();
                for (var r : bucket) {
                    Object v = r.get(m.field());
                    if (v != null && !String.valueOf(v).isBlank()) set.add(String.valueOf(v).trim());
                }
                yield BigDecimal.valueOf(set.size());
            }
            case "sum" -> {
                BigDecimal sum = BigDecimal.ZERO;
                for (var r : bucket) {
                    BigDecimal d = toDecimal(r.get(m.field()));
                    if (d != null) sum = sum.add(d);
                }
                yield sum;
            }
            case "avg" -> {
                BigDecimal sum = BigDecimal.ZERO;
                int n = 0;
                for (var r : bucket) {
                    BigDecimal d = toDecimal(r.get(m.field()));
                    if (d != null) { sum = sum.add(d); n++; }
                }
                yield n == 0 ? null : sum.divide(BigDecimal.valueOf(n), 4, RoundingMode.HALF_UP);
            }
            case "min" -> {
                BigDecimal min = null;
                for (var r : bucket) {
                    BigDecimal d = toDecimal(r.get(m.field()));
                    if (d != null && (min == null || d.compareTo(min) < 0)) min = d;
                }
                yield min;
            }
            case "max" -> {
                BigDecimal max = null;
                for (var r : bucket) {
                    BigDecimal d = toDecimal(r.get(m.field()));
                    if (d != null && (max == null || d.compareTo(max) > 0)) max = d;
                }
                yield max;
            }
            default -> BigDecimal.valueOf(bucket.size());
        };
    }

    private static int countNonNullNumeric(List<Map<String, Object>> bucket, String field) {
        if (bucket == null || field == null || field.isBlank()) return 0;
        int n = 0;
        for (var r : bucket) {
            if (r != null && toDecimal(r.get(field)) != null) n++;
        }
        return n;
    }

    static String buildCoverageNote(boolean truncated, int returnedRows, int sourceTotalRows,
                                    boolean groupTruncated, int returnedGroupCount, int groupCount, int matchedRows) {
        return buildCoverageNote(null, truncated, false, false, returnedRows, sourceTotalRows,
                groupTruncated, returnedGroupCount, groupCount, matchedRows);
    }

    static String buildCoverageNote(String sourceLabel, boolean truncated, boolean hasMore, boolean sourceTotalUnknown,
                                    int returnedRows, int sourceTotalRows,
                                    boolean groupTruncated, int returnedGroupCount, int groupCount, int matchedRows) {
        boolean isFeishu = sourceLabel != null && sourceLabel.contains("飞书");
        if (hasMore && sourceTotalUnknown) {
            String base = "仅获取当前分页 " + returnedRows + " 行（"
                    + (isFeishu ? "飞书" : "上游")
                    + "返回 has_more=true 且未提供总条数）";
            if (groupTruncated) {
                return base + "，且分组仅返回前 " + returnedGroupCount + " / 共 " + groupCount
                        + " 组，以下统计仅为部分数据，不可当成全量结论";
            }
            return base + "，以下统计仅为部分数据，不可当成全量结论";
        }
        if (sourceTotalUnknown && truncated) {
            String base = "仅获取当前分页 " + returnedRows + " 行（未提供总条数）";
            if (groupTruncated) {
                return base + "，且分组仅返回前 " + returnedGroupCount + " / 共 " + groupCount
                        + " 组，以下统计仅为部分数据，不可当成全量结论";
            }
            return base + "，以下统计仅为部分数据，不可当成全量结论";
        }
        if (truncated && groupTruncated) {
            return "仅获取 " + returnedRows + " / 共 " + sourceTotalRows + " 行，且分组仅返回前 "
                    + returnedGroupCount + " / 共 " + groupCount + " 组，以下统计仅覆盖已返回的部分数据，不可当成全量结论";
        }
        if (truncated) {
            return "仅获取 " + returnedRows + " / 共 " + sourceTotalRows + " 行，以下统计仅覆盖已返回的部分数据，不可当成全量结论";
        }
        if (groupTruncated) {
            return "分组仅返回前 " + returnedGroupCount + " / 共 " + groupCount + " 组（全局指标已基于全部 "
                    + matchedRows + " 条命中行计算）";
        }
        return null;
    }

    private static Object cleanNumber(BigDecimal d) {
        BigDecimal norm = d.stripTrailingZeros();
        if (norm.scale() <= 0) {
            try { return norm.longValueExact(); } catch (ArithmeticException ignored) { }
        }
        return norm.setScale(Math.min(4, Math.max(0, norm.scale())), RoundingMode.HALF_UP).doubleValue();
    }

    static BigDecimal toDecimal(Object v) {
        if (v == null) return null;
        if (v instanceof BigDecimal bd) return bd;
        if (v instanceof Number num) {
            double dv = num.doubleValue();
            if (Double.isNaN(dv) || Double.isInfinite(dv)) return null;
            return BigDecimal.valueOf(dv);
        }
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        // 清理常见千分位逗号、货币符号、百分号
        String cleaned = s.replace(",", "").replace("￥", "").replace("$", "").replace("¥", "").trim();
        if (cleaned.endsWith("%")) cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        try {
            return new BigDecimal(cleaned);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private record PeriodKey(int kind, int major, int minor, int day, String tail) {}

    private static String normalizeGrain(String raw) {
        if (raw == null) return "";
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "month", "day", "week", "quarter" -> raw.trim().toLowerCase(Locale.ROOT);
            default -> "";
        };
    }

    static String extractDateBucket(Object value, String dateGrain) {
        if (value == null) return "（空）";
        String grain = normalizeGrain(dateGrain);
        String s = String.valueOf(value).trim();
        if (s.isEmpty()) return "（空）";
        if (grain.isEmpty()) return s;

        // 1) 毫秒/秒时间戳、带 Z/时区偏移的 ISO 时间戳（先转本地时区防 00:00-07:59 CST 跨日偏移）、以及本地 YYYY-MM-DD
        LocalDate parsedDate = extractLocalDate(value, ZoneId.systemDefault());
        if (parsedDate != null) {
            return formatDateGrain(parsedDate, grain);
        }

        // 3) YYYY-MM / YYYY/MM / YYYY年M月
        Matcher mYm = YM_RE.matcher(s);
        if (mYm.matches()) {
            int y = Integer.parseInt(mYm.group(1));
            int m = Integer.parseInt(mYm.group(2));
            if (m >= 1 && m <= 12) {
                return switch (grain) {
                    case "quarter" -> String.format("%04d-Q%d", y, (m - 1) / 3 + 1);
                    default -> String.format("%04d-%02d", y, m);
                };
            }
        }

        // 4) YYYYQ1 / YYYY-Q1 / YYYY年第1季度
        Matcher mYq = YQ_RE.matcher(s);
        if (mYq.matches() && "quarter".equals(grain)) {
            int y = Integer.parseInt(mYq.group(1));
            int q = Integer.parseInt(mYq.group(2));
            return String.format("%04d-Q%d", y, q);
        }

        // 5) YYYY-W09 / YYYYW9 / YYYY年第9周
        Matcher mYw = YW_RE.matcher(s);
        if (mYw.matches() && "week".equals(grain)) {
            int y = Integer.parseInt(mYw.group(1));
            int w = Integer.parseInt(mYw.group(2));
            if (w >= 1 && w <= 53) return String.format("%04d-W%02d", y, w);
        }

        // 6) 纯中文月份：09月 / 9月 / 10月
        Matcher mMo = MONTH_ONLY_RE.matcher(s);
        if (mMo.matches()) {
            int m = Integer.parseInt(mMo.group(1));
            if (m >= 1 && m <= 12) {
                return switch (grain) {
                    case "quarter" -> "Q" + ((m - 1) / 3 + 1);
                    default -> m + "月";
                };
            }
        }
        return s;
    }

    private static String formatDateGrain(LocalDate ld, String grain) {
        return switch (grain) {
            case "day" -> String.format("%04d-%02d-%02d", ld.getYear(), ld.getMonthValue(), ld.getDayOfMonth());
            case "month" -> String.format("%04d-%02d", ld.getYear(), ld.getMonthValue());
            case "week" -> String.format("%04d-W%02d",
                    ld.get(IsoFields.WEEK_BASED_YEAR), ld.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR));
            case "quarter" -> String.format("%04d-Q%d", ld.getYear(), (ld.getMonthValue() - 1) / 3 + 1);
            default -> ld.toString();
        };
    }

    private static String canonicalPeriodValue(Object value, String dateGrain) {
        if (value == null) return "（空）";
        if (dateGrain != null && !dateGrain.isEmpty()) {
            return extractDateBucket(value, dateGrain);
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? "（空）" : s;
    }

    private static boolean periodMatches(String bucket, String target) {
        if (bucket == null || target == null) return false;
        if (bucket.equalsIgnoreCase(target)) return true;
        PeriodKey ka = parsePeriodKey(bucket);
        PeriodKey kb = parsePeriodKey(target);
        if (ka != null && kb != null) {
            return ka.kind() == kb.kind()
                    && ka.major() == kb.major()
                    && ka.minor() == kb.minor()
                    && ka.day() == kb.day()
                    && ka.tail().equalsIgnoreCase(kb.tail());
        }
        return false;
    }

    private static PeriodKey parsePeriodKey(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;

        Matcher mYmd = YMD_RE.matcher(s);
        if (mYmd.matches()) {
            int y = Integer.parseInt(mYmd.group(1));
            int m = Integer.parseInt(mYmd.group(2));
            int d = Integer.parseInt(mYmd.group(3));
            if (m >= 1 && m <= 12 && d >= 1 && d <= 31) {
                String tail = mYmd.group(4) == null ? "" : mYmd.group(4).trim();
                return new PeriodKey(1, y, m, d, tail);
            }
        }
        Matcher mYm = YM_RE.matcher(s);
        if (mYm.matches()) {
            int y = Integer.parseInt(mYm.group(1));
            int m = Integer.parseInt(mYm.group(2));
            if (m >= 1 && m <= 12) return new PeriodKey(1, y, m, 0, "");
        }
        Matcher mMo = MONTH_ONLY_RE.matcher(s);
        if (mMo.matches()) {
            int m = Integer.parseInt(mMo.group(1));
            if (m >= 1 && m <= 12) return new PeriodKey(2, 0, m, 0, "");
        }
        Matcher mYq = YQ_RE.matcher(s);
        if (mYq.matches()) {
            int y = Integer.parseInt(mYq.group(1));
            int q = Integer.parseInt(mYq.group(2));
            return new PeriodKey(3, y, q, 0, "");
        }
        Matcher mQ = Q_ONLY_RE.matcher(s);
        if (mQ.matches()) {
            int q = Integer.parseInt(mQ.group(1));
            return new PeriodKey(4, 0, q, 0, "");
        }
        Matcher mYw = YW_RE.matcher(s);
        if (mYw.matches()) {
            int y = Integer.parseInt(mYw.group(1));
            int w = Integer.parseInt(mYw.group(2));
            if (w >= 1 && w <= 53) return new PeriodKey(5, y, w, 0, "");
        }
        Matcher mW = W_ONLY_RE.matcher(s);
        if (mW.matches()) {
            int w = Integer.parseInt(mW.group(1));
            if (w >= 1 && w <= 53) return new PeriodKey(6, 0, w, 0, "");
        }
        return null;
    }

    /** 严格全序比较：支持纯数字、自然时间周期（9月<10月、2026-9<2026-10、Q1..Q4、2026Q1..Q4、第1周..第52周）与文本。 */
    static int compareValues(Object a, Object b) {
        if (a == null && b == null) return 0;
        if (a == null) return -1;
        if (b == null) return 1;

        BigDecimal da = toDecimal(a), db = toDecimal(b);
        if (da != null || db != null) {
            if (da != null && db != null) return da.compareTo(db);
            return da != null ? -1 : 1;
        }

        String sa = String.valueOf(a).trim();
        String sb = String.valueOf(b).trim();
        Instant ia = parseIsoInstant(sa);
        Instant ib = parseIsoInstant(sb);
        if (ia != null && ib != null) {
            return ia.compareTo(ib);
        }
        PeriodKey ka = parsePeriodKey(sa);
        PeriodKey kb = parsePeriodKey(sb);
        if (ka != null || kb != null) {
            if (ka != null && kb != null) {
                int c = Integer.compare(ka.kind(), kb.kind());
                if (c != 0) return c;
                c = Integer.compare(ka.major(), kb.major());
                if (c != 0) return c;
                c = Integer.compare(ka.minor(), kb.minor());
                if (c != 0) return c;
                c = Integer.compare(ka.day(), kb.day());
                if (c != 0) return c;
                return ka.tail().compareToIgnoreCase(kb.tail());
            }
            return ka != null ? -1 : 1;
        }
        return sa.compareToIgnoreCase(sb);
    }

    private static String asString(Object v) {
        return v == null ? "（空）" : String.valueOf(v).trim();
    }

    private static List<String> readStrings(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        List<String> out = new ArrayList<>();
        for (JsonNode n : arr) {
            String s = n.asText("").trim();
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    private static String cap(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
