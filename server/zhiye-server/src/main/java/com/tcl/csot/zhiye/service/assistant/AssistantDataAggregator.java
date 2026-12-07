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
    private static final Pattern YM_RE = Pattern.compile("^(\\d{4})[-/.年](\\d{1,2})月?$");
    private static final Pattern MONTH_ONLY_RE = Pattern.compile("^0?(\\d{1,2})月$");
    private static final Pattern YQ_RE = Pattern.compile("^(\\d{4})(?:[-/.\\s年]?(?:[Qq]|第))([1-4])(?:季度?)?$");
    private static final Pattern Q_ONLY_RE = Pattern.compile("^(?:[Qq]|第)([1-4])(?:季度?)?$");
    private static final Pattern YW_RE = Pattern.compile("^(\\d{4})(?:[-/.\\s年]?(?:[Ww]|第))(\\d{1,2})周?$");
    private static final Pattern W_ONLY_RE = Pattern.compile("^(?:[Ww]|第)(\\d{1,2})周?$");

    public record Dataset(String id, String label, List<Map<String, Object>> rows, boolean truncated, int rawCount) {}

    private final Map<String, Dataset> datasets = new LinkedHashMap<>();
    private int seq = 0;

    /** 从任意常见 API JSON 载荷里自动抽取记录数组并注册为 datasetId（线程安全，支持并发多工具写入）。 */
    public synchronized ObjectNode store(String label, JsonNode payload) {
        return store(label, payload, -1);
    }

    /** 注册 JSON 载荷，并允许显式传入上游声明的 sourceTotal 以如实标记是否被分页截断。 */
    public synchronized ObjectNode store(String label, JsonNode payload, int sourceTotal) {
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
        int effectiveTotal = sourceTotal >= 0 ? Math.max(sourceTotal, rawCount) : rawCount;
        return registerDataset(label, rows, effectiveTotal);
    }

    /** 直接注册已结构化的行列表（供 pageContext.tables、pageContext.custom、cloud_query、cloud_aggregate 复用）。 */
    public synchronized ObjectNode storeTableRows(String label, List<Map<String, Object>> rows, int sourceTotal) {
        List<Map<String, Object>> copied = new ArrayList<>();
        int inputSize = rows == null ? 0 : rows.size();
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                if (copied.size() >= MAX_ROWS_PER_DATASET) break;
                copied.add(row == null ? new LinkedHashMap<>() : new LinkedHashMap<>(row));
            }
        }
        int effectiveTotal = Math.max(sourceTotal, inputSize);
        return registerDataset(label, copied, effectiveTotal);
    }

    private ObjectNode registerDataset(String label, List<Map<String, Object>> rows, int sourceTotal) {
        if (datasets.size() >= MAX_DATASETS) {
            String oldest = datasets.keySet().iterator().next();
            datasets.remove(oldest);
        }
        String id = "ds_" + (++seq);
        boolean truncated = sourceTotal > rows.size();
        Dataset ds = new Dataset(id, label == null || label.isBlank() ? id : label, rows, truncated, sourceTotal);
        datasets.put(id, ds);
        return describe(ds);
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
        List<Map<String, Object>> filtered = applyFilters(ds.rows(), s.get("filters"));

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

        List<MetricSpec> metrics = parseMetrics(s.get("metrics"));
        if (metrics.isEmpty()) {
            metrics = List.of(new MetricSpec("count", null, "count"));
        }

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

        ObjectNode res = Json.obj();
        res.put("datasetId", ds.id());
        res.put("sourceLabel", ds.label());
        res.put("totalRows", ds.rows().size());
        res.put("sourceTotal", ds.rawCount());
        res.put("matchedRows", filtered.size());
        res.put("groupCount", outRows.size());
        res.put("truncatedSource", ds.truncated());
        res.put("truncatedGroups", sliced);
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
        List<Map<String, Object>> filtered = applyFilters(ds.rows(), s.get("filters"));

        List<String> groupBy = new ArrayList<>(readStrings(s.get("groupBy")));
        if (groupBy.size() > 2) groupBy = new ArrayList<>(groupBy.subList(0, 2));

        List<MetricSpec> metrics = parseMetrics(s.get("metrics"));
        if (metrics.isEmpty()) {
            metrics = List.of(new MetricSpec("count", null, "rows"));
        }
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
        res.put("totalRows", ds.rows().size());
        res.put("sourceTotal", ds.rawCount());
        res.put("truncatedSource", ds.truncated());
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
            res.put("truncatedBreakdown", sliced);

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
        ObjectNode o = Json.obj();
        o.put("datasetId", ds.id());
        o.put("label", ds.label());
        o.put("rowCount", ds.rows().size());
        o.put("rawCount", ds.rawCount());
        o.put("sourceTotal", ds.rawCount());
        o.put("truncated", ds.truncated());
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
        if (f == null || !f.isObject()) return true;
        String field = f.path("field").asText("").trim();
        if (field.isEmpty()) return true;
        String op = f.path("op").asText("eq").trim().toLowerCase(Locale.ROOT);
        Object actual = row.get(field);
        JsonNode valNode = f.get("value");
        return switch (op) {
            case "not_empty" -> actual != null && !String.valueOf(actual).isBlank();
            case "eq", "=" -> compareValues(actual, unwrap(valNode)) == 0;
            case "ne", "!=" -> compareValues(actual, unwrap(valNode)) != 0;
            case "gt", ">" -> compareValues(actual, unwrap(valNode)) > 0;
            case "gte", ">=" -> compareValues(actual, unwrap(valNode)) >= 0;
            case "lt", "<" -> compareValues(actual, unwrap(valNode)) < 0;
            case "lte", "<=" -> compareValues(actual, unwrap(valNode)) <= 0;
            case "contains" -> actual != null && valNode != null
                    && String.valueOf(actual).toLowerCase(Locale.ROOT).contains(valNode.asText("").toLowerCase(Locale.ROOT));
            case "in" -> {
                if (valNode == null || !valNode.isArray()) yield false;
                for (JsonNode v : valNode) {
                    if (compareValues(actual, unwrap(v)) == 0) yield true;
                }
                yield false;
            }
            default -> true;
        };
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
                yield n == 0 ? BigDecimal.ZERO : sum.divide(BigDecimal.valueOf(n), 4, RoundingMode.HALF_UP);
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

        // 1) 兼容 13 位毫秒 / 10 位秒时间戳（如飞书多维表格日期字段）
        BigDecimal num = toDecimal(value);
        if (num != null && num.scale() <= 0) {
            try {
                long lv = num.longValueExact();
                LocalDate ld = null;
                if (lv >= 1_000_000_000_000L && lv <= 9_999_999_999_999L) {
                    ld = Instant.ofEpochMilli(lv).atZone(ZoneId.systemDefault()).toLocalDate();
                } else if (lv >= 1_000_000_000L && lv <= 9_999_999_999L) {
                    ld = Instant.ofEpochSecond(lv).atZone(ZoneId.systemDefault()).toLocalDate();
                }
                if (ld != null) return formatDateGrain(ld, grain);
            } catch (ArithmeticException ignored) { }
        }

        // 2) YYYY-MM-DD / YYYY/MM/DD / YYYY.MM.DD / YYYY年MM月DD日（含可选时间后缀）
        Matcher mYmd = YMD_RE.matcher(s);
        if (mYmd.matches()) {
            try {
                int y = Integer.parseInt(mYmd.group(1));
                int m = Integer.parseInt(mYmd.group(2));
                int d = Integer.parseInt(mYmd.group(3));
                LocalDate ld = LocalDate.of(y, m, d);
                return formatDateGrain(ld, grain);
            } catch (Exception ignored) { }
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
