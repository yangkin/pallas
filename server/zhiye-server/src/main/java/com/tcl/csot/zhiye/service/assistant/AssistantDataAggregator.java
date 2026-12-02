package com.tcl.csot.zhiye.service.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.util.Json;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.*;

/**
 * 服务端确定性数据分析与聚合引擎（单次对话生命周期内存隔离）：
 * - 数据源/云表/飞书多维表格返回的原始列表自动暂存为 datasetId，只向模型返回字段结构与前 15 行样例，避免大 JSON 撑爆上下文；
 * - 模型通过 aggregate_dataset 工具调用本引擎，使用 BigDecimal 执行精确的筛选、分组、SUM/AVG/COUNT/MIN/MAX、TopN、占比与环比计算，
 *   彻底杜绝大模型肉眼心算误差。
 */
public class AssistantDataAggregator {
    private static final int MAX_DATASETS = 12;
    private static final int MAX_ROWS_PER_DATASET = 5_000;
    private static final int PREVIEW_ROWS = 6;
    private static final int MAX_PREVIEW_CHARS = 4_000;
    private static final MathContext MC = new MathContext(16, RoundingMode.HALF_UP);

    public record Dataset(String id, String label, List<Map<String, Object>> rows, boolean truncated, int rawCount) {}

    private final Map<String, Dataset> datasets = new LinkedHashMap<>();
    private int seq = 0;

    /** 从任意常见 API JSON 载荷里自动抽取记录数组并注册为 datasetId（线程安全，支持并发多工具写入）。 */
    public synchronized ObjectNode store(String label, JsonNode payload) {
        if (datasets.size() >= MAX_DATASETS) {
            String oldest = datasets.keySet().iterator().next();
            datasets.remove(oldest);
        }
        String id = "ds_" + (++seq);
        List<Map<String, Object>> rows = new ArrayList<>();
        ArrayNode arr = extractArray(payload);
        boolean truncated = false;
        int rawCount = arr == null ? 0 : arr.size();
        if (arr != null) {
            for (JsonNode item : arr) {
                if (rows.size() >= MAX_ROWS_PER_DATASET) {
                    truncated = true;
                    break;
                }
                rows.add(flattenRow(item));
            }
        } else if (payload != null && payload.isObject() && !payload.isEmpty()) {
            rows.add(flattenRow(payload));
            rawCount = 1;
        }
        Dataset ds = new Dataset(id, label == null ? id : label, rows, truncated, rawCount);
        datasets.put(id, ds);
        return describe(ds);
    }

    public synchronized Dataset get(String datasetId) {
        return datasetId == null ? null : datasets.get(datasetId.trim());
    }

    /** 确定性聚合：支持 filters / groupBy / metrics / sortBy / sortDir / limit / shareOf / compareSeries。 */
    public ObjectNode aggregate(String datasetId, JsonNode spec) {
        Dataset ds = get(datasetId);
        if (ds == null) {
            return Json.obj().put("error", "未找到数据集 " + datasetId + "，请先调用查数工具获取数据。");
        }
        JsonNode s = spec == null || !spec.isObject() ? Json.obj() : spec;
        List<Map<String, Object>> filtered = applyFilters(ds.rows(), s.get("filters"));

        List<String> groupBy = readStrings(s.get("groupBy"));
        List<MetricSpec> metrics = parseMetrics(s.get("metrics"));
        if (metrics.isEmpty()) {
            metrics = List.of(new MetricSpec("count", null, "count"));
        }

        // 按分组键聚合（保持插入顺序）
        Map<List<String>, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (Map<String, Object> row : filtered) {
            List<String> key = new ArrayList<>(groupBy.size());
            for (String g : groupBy) {
                key.add(asString(row.get(g)));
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

        // 排序
        String sortBy = s.path("sortBy").asText("").trim();
        boolean desc = !"asc".equalsIgnoreCase(s.path("sortDir").asText("desc"));
        if (!sortBy.isEmpty()) {
            outRows.sort((a, b) -> {
                int cmp = compareValues(a.get(sortBy), b.get(sortBy));
                return desc ? -cmp : cmp;
            });
        }

        // 可选：按单维有序序列自动算逐期环比（例如月度趋势）
        boolean compareSeries = s.path("compareSeries").asBoolean(false);
        if (compareSeries && groupBy.size() == 1 && outRows.size() >= 2) {
            String targetMetric = s.path("compareMetric").asText("").trim();
            if (targetMetric.isEmpty()) {
                for (MetricSpec m : metrics) {
                    if (!"count".equals(m.op()) || metrics.size() == 1) {
                        targetMetric = m.alias();
                        break;
                    }
                }
            }
            if (!targetMetric.isEmpty()) {
                // 环比计算默认按当前分组顺序（若未指定 sortBy，则按分组键升序更符合时间轴）
                if (sortBy.isEmpty()) {
                    String g0 = groupBy.get(0);
                    outRows.sort((a, b) -> compareValues(a.get(g0), b.get(g0)));
                }
                BigDecimal prev = null;
                for (Map<String, Object> r : outRows) {
                    BigDecimal cur = toDecimal(r.get(targetMetric));
                    if (prev != null && cur != null && prev.compareTo(BigDecimal.ZERO) != 0) {
                        BigDecimal mom = cur.subtract(prev).multiply(BigDecimal.valueOf(100), MC)
                                .divide(prev.abs(), 2, RoundingMode.HALF_UP);
                        r.put(targetMetric + "_mom_pct", mom.doubleValue());
                    } else {
                        r.put(targetMetric + "_mom_pct", null);
                    }
                    prev = cur;
                }
            }
        }

        int limit = Math.max(1, Math.min(200, s.path("limit").asInt(50)));
        boolean sliced = outRows.size() > limit;
        List<Map<String, Object>> finalRows = sliced ? outRows.subList(0, limit) : outRows;

        ObjectNode res = Json.obj();
        res.put("datasetId", ds.id());
        res.put("sourceLabel", ds.label());
        res.put("totalRows", ds.rows().size());
        res.put("matchedRows", filtered.size());
        res.put("groupCount", outRows.size());
        res.put("truncatedSource", ds.truncated());
        res.put("truncatedGroups", sliced);
        res.set("rows", Json.M.valueToTree(finalRows));
        return res;
    }

    private ObjectNode describe(Dataset ds) {
        ObjectNode o = Json.obj();
        o.put("datasetId", ds.id());
        o.put("label", ds.label());
        o.put("rowCount", ds.rows().size());
        o.put("rawCount", ds.rawCount());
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
        return switch (m.op()) {
            case "count" -> {
                if (m.field() == null) yield bucket.size();
                long c = 0;
                for (var r : bucket) {
                    Object v = r.get(m.field());
                    if (v != null && !String.valueOf(v).isBlank()) c++;
                }
                yield c;
            }
            case "distinct_count" -> {
                Set<String> set = new HashSet<>();
                for (var r : bucket) {
                    Object v = r.get(m.field());
                    if (v != null && !String.valueOf(v).isBlank()) set.add(String.valueOf(v).trim());
                }
                yield set.size();
            }
            case "sum" -> {
                BigDecimal sum = BigDecimal.ZERO;
                int n = 0;
                for (var r : bucket) {
                    BigDecimal d = toDecimal(r.get(m.field()));
                    if (d != null) { sum = sum.add(d); n++; }
                }
                yield n == 0 ? 0 : cleanNumber(sum);
            }
            case "avg" -> {
                BigDecimal sum = BigDecimal.ZERO;
                int n = 0;
                for (var r : bucket) {
                    BigDecimal d = toDecimal(r.get(m.field()));
                    if (d != null) { sum = sum.add(d); n++; }
                }
                yield n == 0 ? 0 : cleanNumber(sum.divide(BigDecimal.valueOf(n), 4, RoundingMode.HALF_UP));
            }
            case "min" -> {
                BigDecimal min = null;
                for (var r : bucket) {
                    BigDecimal d = toDecimal(r.get(m.field()));
                    if (d != null && (min == null || d.compareTo(min) < 0)) min = d;
                }
                yield min == null ? null : cleanNumber(min);
            }
            case "max" -> {
                BigDecimal max = null;
                for (var r : bucket) {
                    BigDecimal d = toDecimal(r.get(m.field()));
                    if (d != null && (max == null || d.compareTo(max) > 0)) max = d;
                }
                yield max == null ? null : cleanNumber(max);
            }
            default -> bucket.size();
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

    private static int compareValues(Object a, Object b) {
        if (a == null && b == null) return 0;
        if (a == null) return -1;
        if (b == null) return 1;
        BigDecimal da = toDecimal(a), db = toDecimal(b);
        if (da != null && db != null) return da.compareTo(db);
        return String.valueOf(a).trim().compareToIgnoreCase(String.valueOf(b).trim());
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
