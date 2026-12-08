package com.tcl.csot.zhiye.service.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.service.cloud.CloudPolicy;
import com.tcl.csot.zhiye.service.cloud.FunctionService;
import com.tcl.csot.zhiye.service.runtime.ServiceCrypto;
import com.tcl.csot.zhiye.util.Db;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.util.Threads;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 自动化触发器引擎（Phase 4）：
 * - Cron 定时调度（支持标准 5 段 cron，如 *\/5 * * * *、0 9 * * *）
 * - Cloud DB 事件钩子（db_insert / db_update，异步非阻塞触发）
 * - 签名校验入站 Webhook（POST /api/webhooks/triggers/{triggerId}）
 * - 动作执行器：调用 Deno 云函数（cloud_function）或发送公域飞书卡片（feishu_card）
 */
@Service
public class AutomationTriggerService {
    private static final Logger log = LoggerFactory.getLogger(AutomationTriggerService.class);
    private static final Set<String> ALLOWED_KINDS = Set.of("cron", "db_insert", "db_update", "webhook");
    private static final Set<String> ALLOWED_ACTIONS = Set.of("cloud_function", "feishu_card");
    private static final int MIN_CRON_INTERVAL_MINUTES = 5;
    private static final int MAX_CONSECUTIVE_FAILURES = 5;
    private static final String AUTO_PAUSED_REASON = "连续失败 5 次已自动暂停，请排查后重新启用";
    private static final int MAX_CONCURRENT_ROW_EVENTS = 16;
    private static final int ROW_EVENT_BURST_MAX = 10;
    private static final long ROW_EVENT_BURST_WINDOW_MS = 10_000L;

    public record TriggerRow(
            String id, String appId, String workspaceId, String name, String kind, boolean enabled,
            String cronExpr, String tableName, String webhookSecretEnc, String actionType, JsonNode actionConfig,
            Instant lastRunAt, String lastStatus, String lastError, long runCount,
            int consecutiveFailures, String pausedReason,
            Instant createdAt, Instant updatedAt
    ) {}

    private final JdbcClient jdbc;
    private final AppRepository apps;
    private final ServiceCrypto crypto;
    private final EnterpriseConnectorService connectors;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private FunctionService functions;
    @Autowired(required = false)
    private com.tcl.csot.zhiye.service.ops.PlatformLogService platformLogs;
    @Autowired(required = false)
    private Environment springEnv;
    @Value("${zhiye.triggers.timezone:Asia/Shanghai}")
    private String cronTimezone = "Asia/Shanghai";
    private volatile Boolean siteOnlyOverride;
    private final ConcurrentHashMap<String, Long> lastCronMinute = new ConcurrentHashMap<>();
    private final Semaphore rowEventSlots = new Semaphore(MAX_CONCURRENT_ROW_EVENTS);
    private final ConcurrentHashMap<String, ArrayDeque<Long>> rowEventBurst = new ConcurrentHashMap<>();
    private final AtomicInteger rowEventChecks = new AtomicInteger();

    public AutomationTriggerService(JdbcClient jdbc, AppRepository apps, ServiceCrypto crypto,
                                    EnterpriseConnectorService connectors) {
        this.jdbc = jdbc;
        this.apps = apps;
        this.crypto = crypto;
        this.connectors = connectors;
    }

    boolean isSiteOnlyProcess() {
        Boolean ov = siteOnlyOverride;
        if (ov != null) return ov;
        if (springEnv == null) return false;
        List<String> profiles = Arrays.asList(springEnv.getActiveProfiles());
        return profiles.contains("site") && !profiles.contains("api");
    }

    void setSiteOnlyOverrideForTest(Boolean override) {
        this.siteOnlyOverride = override;
    }

    ZoneId cronZone() {
        String tz = cronTimezone == null ? "" : cronTimezone.trim();
        if (tz.isEmpty()) return ZoneId.of("Asia/Shanghai");
        try {
            return ZoneId.of(tz);
        } catch (DateTimeException e) {
            log.warn("无效的触发器时区配置 {}，回退到 Asia/Shanghai", tz);
            return ZoneId.of("Asia/Shanghai");
        }
    }

    // ==================== CRUD ====================

    public List<Map<String, Object>> list(String ws, String appId) {
        requireApp(ws, appId);
        return jdbc.sql("select * from app_trigger where app_id = ? order by created_at desc")
                .param(appId).query((rs, i) -> toView(mapRow(rs))).list();
    }

    public List<Map<String, Object>> listRuns(String ws, String appId, String triggerId, int limit) {
        requireApp(ws, appId);
        int lim = Math.max(1, Math.min(limit <= 0 ? 30 : limit, 100));
        if (triggerId != null && !triggerId.isBlank()) {
            return jdbc.sql("select * from app_trigger_run where app_id = ? and trigger_id = ? order by created_at desc limit ?")
                    .params(appId, triggerId, lim).query((rs, i) -> mapRun(rs)).list();
        }
        return jdbc.sql("select * from app_trigger_run where app_id = ? order by created_at desc limit ?")
                .params(appId, lim).query((rs, i) -> mapRun(rs)).list();
    }

    public Map<String, Object> createOrUpdate(String ws, String appId, JsonNode body) {
        AppRow app = requireApp(ws, appId);
        String id = body.path("id").asText("").trim();
        boolean isNew = id.isEmpty();
        String whEnc = null;
        // 先校验已有触发器的应用归属，杜绝跨应用 IDOR 越权覆盖（优先于 Cron 等参数校验返回 403）
        if (!isNew) {
            record ExistingTrigger(String appId, String whEnc) {}
            Optional<ExistingTrigger> existing = jdbc.sql("select app_id, webhook_secret_enc from app_trigger where id = ?")
                    .param(id)
                    .query((rs, i) -> new ExistingTrigger(rs.getString(1), rs.getString(2)))
                    .optional();
            if (existing.isPresent()) {
                if (!app.id().equals(existing.get().appId())) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "TRIGGER_FORBIDDEN", "无权修改其他应用的自动化触发器");
                }
                whEnc = existing.get().whEnc();
            }
        } else {
            id = Ids.newId("trg");
        }

        String name = body.path("name").asText("").trim();
        if (name.isEmpty()) throw ApiException.validation("触发器名称不能为空");
        String kind = body.path("kind").asText("cron").trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_KINDS.contains(kind)) throw ApiException.validation("触发类型仅支持：" + ALLOWED_KINDS);
        String actionType = body.path("actionType").asText("feishu_card").trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_ACTIONS.contains(actionType)) throw ApiException.validation("动作类型仅支持：" + ALLOWED_ACTIONS);
        boolean enabled = body.path("enabled").asBoolean(true);
        String cronExpr = body.path("cronExpr").asText("").trim();
        String tableName = body.path("tableName").asText("").trim();
        if ("cron".equals(kind)) {
            if (cronExpr.isEmpty()) cronExpr = "*/5 * * * *";
            validateCron(cronExpr);
        }
        if (("db_insert".equals(kind) || "db_update".equals(kind)) && tableName.isEmpty()) {
            throw ApiException.validation("数据库事件触发器必须指定监听表名 tableName");
        }
        JsonNode actionConfig = body.has("actionConfig") && body.get("actionConfig").isObject() ? body.get("actionConfig") : Json.obj();

        String generatedSecret = null;
        String providedSecret = body.path("webhookSecret").asText("").trim();
        if (!providedSecret.isEmpty()) {
            whEnc = crypto.encrypt(providedSecret);
        } else if ("webhook".equals(kind) && (whEnc == null || whEnc.isBlank())) {
            generatedSecret = "trgsec_" + Ids.newId("wh").replace("wh_", "");
            whEnc = crypto.encrypt(generatedSecret);
        }

        int affected = jdbc.sql("""
                insert into app_trigger
                  (id, app_id, workspace_id, name, kind, enabled, cron_expr, table_name, webhook_secret_enc,
                   action_type, action_config, consecutive_failures, paused_reason, updated_at)
                values (?,?,?,?,?,?,?,?,?,?,?::jsonb,0,null,now())
                on conflict (id) do update
                   set name = excluded.name,
                       kind = excluded.kind,
                       enabled = excluded.enabled,
                       cron_expr = excluded.cron_expr,
                       table_name = excluded.table_name,
                       webhook_secret_enc = excluded.webhook_secret_enc,
                       action_type = excluded.action_type,
                       action_config = excluded.action_config,
                       consecutive_failures = case when excluded.enabled then 0 else app_trigger.consecutive_failures end,
                       paused_reason = case when excluded.enabled then null else app_trigger.paused_reason end,
                       updated_at = now()
                 where app_trigger.app_id = excluded.app_id
                """).params(id, app.id(), ws, name, kind, enabled, cronExpr, tableName, whEnc, actionType, Json.write(actionConfig)).update();
        if (affected == 0) {
            throw new ApiException(HttpStatus.FORBIDDEN, "TRIGGER_FORBIDDEN", "无权修改其他应用的自动化触发器");
        }

        TriggerRow saved = findById(id).orElseThrow();
        Map<String, Object> view = new LinkedHashMap<>(toView(saved));
        if (generatedSecret != null) view.put("generatedWebhookSecret", generatedSecret);
        return view;
    }

    public void delete(String ws, String appId, String triggerId) {
        requireApp(ws, appId);
        jdbc.sql("delete from app_trigger where id = ? and app_id = ?").params(triggerId, appId).update();
        lastCronMinute.remove(triggerId);
        rowEventBurst.remove(triggerId);
    }

    // ==================== 1. 手动测试执行 ====================

    public Map<String, Object> runNow(String ws, String appId, String triggerId, JsonNode payload) {
        requireApp(ws, appId);
        TriggerRow t = findById(triggerId).filter(r -> r.appId().equals(appId))
                .orElseThrow(() -> ApiException.notFound("自动化触发器"));
        return executeTrigger(t, "manual_test", payload == null ? Json.obj() : payload);
    }

    // ==================== 2. 入站签名 Webhook 触发 ====================

    public Map<String, Object> handleWebhookTrigger(String triggerId, String tokenHeader, String sigHeader,
                                                    String rawBody, JsonNode payload) {
        TriggerRow t = findActiveById(triggerId).orElseThrow(() -> ApiException.notFound("自动化触发器"));
        if (!"webhook".equals(t.kind())) throw ApiException.validation("该触发器不是 Webhook 类型");
        if (!t.enabled()) throw ApiException.conflict("TRIGGER_DISABLED", "该触发器已禁用");
        if (t.webhookSecretEnc() == null || t.webhookSecretEnc().isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "WEBHOOK_UNCONFIGURED", "触发器未配置签名密钥");
        }
        String secret = crypto.decrypt(t.webhookSecretEnc());
        boolean verified = false;
        if (tokenHeader != null && !tokenHeader.isBlank()) {
            verified = MessageDigest.isEqual(secret.getBytes(StandardCharsets.UTF_8), tokenHeader.trim().getBytes(StandardCharsets.UTF_8));
        } else if (sigHeader != null && sigHeader.startsWith("sha256=")) {
            String expected = "sha256=" + hmacSha256Hex(secret, rawBody == null ? "" : rawBody);
            verified = MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), sigHeader.trim().getBytes(StandardCharsets.UTF_8));
        }
        if (!verified) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE", "Webhook 签名或 Token 校验失败");
        }
        return executeTrigger(t, "webhook", payload == null ? Json.obj() : payload);
    }

    // ==================== 3. Cloud DB 行写入异步钩子 ====================

    public void onCloudRowEvent(String appId, String table, String eventKind, Map<String, Object> row) {
        if (appId == null || table == null) return;
        List<TriggerRow> matching;
        try {
            matching = jdbc.sql("""
                    select t.*
                      from app_trigger t
                      join app a on a.id = t.app_id
                     where t.app_id = ?
                       and t.kind = ?
                       and t.enabled = true
                       and lower(t.table_name) = lower(?)
                       and a.deleted_at is null
                    """).params(appId, eventKind, table).query((rs, i) -> mapRow(rs)).list();
        } catch (Exception e) {
            return;
        }
        if (matching.isEmpty()) return;
        Map<String, Object> evtPayload = Map.of("event", eventKind, "table", table, "row", row == null ? Map.of() : row);
        JsonNode payloadNode = Json.read(Json.write(evtPayload));
        long nowMs = System.currentTimeMillis();
        for (TriggerRow t : matching) {
            if (!allowRowEventBurst(t.id(), nowMs)) {
                log.warn("DB 触发器突发频率受限（10 秒内上限 {} 次）已节流 trigger={} table={}", ROW_EVENT_BURST_MAX, t.id(), table);
                continue;
            }
            if (!rowEventSlots.tryAcquire()) {
                log.warn("DB 触发器并发执行槽位已满（上限 {}）已丢弃事件 trigger={} table={}", MAX_CONCURRENT_ROW_EVENTS, t.id(), table);
                continue;
            }
            try {
                Threads.start("trigger-db-" + t.id(), () -> {
                    try {
                        executeTrigger(t, eventKind + ":" + table, payloadNode);
                    } catch (Exception ex) {
                        log.warn("DB 触发器执行异常 trigger={}: {}", t.id(), ex.getMessage());
                    } finally {
                        rowEventSlots.release();
                    }
                });
            } catch (Throwable startErr) {
                rowEventSlots.release();
                log.warn("DB 触发器启动异步线程失败 trigger={}: {}", t.id(), startErr.getMessage());
            }
        }
    }

    private boolean allowRowEventBurst(String triggerId, long nowMs) {
        if ((rowEventChecks.incrementAndGet() & 255) == 0 && rowEventBurst.size() > 256) {
            long cutoff = nowMs - ROW_EVENT_BURST_WINDOW_MS;
            rowEventBurst.forEach((k, q) -> {
                synchronized (q) {
                    while (!q.isEmpty() && q.peekFirst() < cutoff) q.pollFirst();
                    if (q.isEmpty()) rowEventBurst.remove(k, q);
                }
            });
        }
        ArrayDeque<Long> q = rowEventBurst.computeIfAbsent(triggerId, k -> new ArrayDeque<>());
        synchronized (q) {
            long cutoff = nowMs - ROW_EVENT_BURST_WINDOW_MS;
            while (!q.isEmpty() && q.peekFirst() < cutoff) q.pollFirst();
            if (q.size() >= ROW_EVENT_BURST_MAX) {
                return false;
            }
            q.addLast(nowMs);
            return true;
        }
    }

    // ==================== 4. Cron 定时调度器 ====================

    @Scheduled(fixedDelayString = "${zhiye.triggers.cron-poll-ms:15000}")
    public void pollCronTriggers() {
        pollCronTriggersAt(ZonedDateTime.now(cronZone()));
    }

    /**
     * 执行指定时间点的 Cron 触发器扫描：
     * - 仅控制面 api 进程执行（site-only 进程直接跳过）
     * - 过滤已软删除应用（app.deleted_at is null）
     * - 通过 PostgreSQL 原子条件更新 last_cron_minute 抢占当前分钟执行权，保证多副本并发与重启后每分钟至多触发一次
     */
    int pollCronTriggersAt(ZonedDateTime now) {
        if (isSiteOnlyProcess()) return 0;
        List<TriggerRow> crons;
        try {
            crons = jdbc.sql("""
                    select t.*
                      from app_trigger t
                      join app a on a.id = t.app_id
                     where t.kind = 'cron'
                       and t.enabled = true
                       and a.deleted_at is null
                    """).query((rs, i) -> mapRow(rs)).list();
        } catch (Exception e) {
            log.warn("扫描 Cron 触发器失败: {}", e.getMessage());
            return 0;
        }
        if (lastCronMinute.size() > crons.size() + 128) {
            Set<String> activeIds = new HashSet<>(crons.size());
            for (TriggerRow t : crons) activeIds.add(t.id());
            lastCronMinute.keySet().retainAll(activeIds);
        }
        ZoneId zone = cronZone();
        ZonedDateTime evalTime = now.withZoneSameInstant(zone);
        long minuteKey = Math.floorDiv(evalTime.toEpochSecond(), 60L);
        int dispatched = 0;
        for (TriggerRow t : crons) {
            if (!cronMatches(t.cronExpr(), evalTime)) continue;
            Long localPrev = lastCronMinute.get(t.id());
            if (Objects.equals(localPrev, minuteKey)) continue;
            boolean claimed;
            try {
                claimed = claimCronMinute(t.id(), minuteKey);
            } catch (Exception e) {
                log.warn("抢占 Cron 触发器水位失败 trigger={}: {}", t.id(), e.getMessage());
                continue;
            }
            lastCronMinute.put(t.id(), minuteKey);
            if (!claimed) continue;
            dispatched++;
            JsonNode payload = Json.read(Json.write(Map.of(
                    "triggeredAt", evalTime.toInstant().toString(),
                    "cron", t.cronExpr(),
                    "timezone", zone.getId())));
            Threads.start("trigger-cron-" + t.id(), () -> {
                try {
                    executeTrigger(t, "cron:" + t.cronExpr(), payload);
                } catch (Exception ex) {
                    log.warn("Cron 触发器执行失败 trigger={}: {}", t.id(), ex.getMessage());
                }
            });
        }
        return dispatched;
    }

    /** 跨副本原子抢占某触发器在指定 epoch 分钟内的唯一执行权。 */
    boolean claimCronMinute(String triggerId, long minuteKey) {
        int updated = jdbc.sql("""
                update app_trigger
                   set last_cron_minute = ?
                 where id = ?
                   and kind = 'cron'
                   and enabled = true
                   and (last_cron_minute is null or last_cron_minute < ?)
                   and exists (select 1 from app a where a.id = app_trigger.app_id and a.deleted_at is null)
                """).params(minuteKey, triggerId, minuteKey).update();
        return updated == 1;
    }

    // ==================== 核心动作执行器 ====================

    public Map<String, Object> executeTrigger(TriggerRow t, String eventType, JsonNode payload) {
        long t0 = System.currentTimeMillis();
        String runId = Ids.newId("trun");
        String payloadSummary = truncate(Json.write(payload), 400);
        try {
            Object result;
            if ("feishu_card".equals(t.actionType())) {
                String connId = t.actionConfig().path("connectorId").asText("");
                String titleTpl = t.actionConfig().path("title").asText("Pallas 自动化通知：" + t.name());
                String bodyTpl = t.actionConfig().path("content").asText("触发事件 `{{event}}` 已执行。\n载荷摘要：`{{payload}}`");
                String color = t.actionConfig().path("templateColor").asText("blue");
                String title = interpolate(titleTpl, eventType, payload);
                String content = interpolate(bodyTpl, eventType, payload);
                result = connectors.sendFeishuCard(connId, t.appId(), title, content, color,
                        List.of(Map.of("label", "触发器", "value", t.name()), Map.of("label", "事件", "value", eventType)),
                        List.of());
            } else if ("cloud_function".equals(t.actionType())) {
                if (functions == null) throw new IllegalStateException("云函数服务未就绪");
                String fnName = t.actionConfig().path("functionName").asText("").trim();
                if (fnName.isEmpty()) throw ApiException.validation("cloud_function 触发器缺少 functionName");
                String vid = functions.versionFor(t.appId(), false);
                var who = new CloudPolicy.Who("trigger:" + t.id(), "automation", "自动化触发器", false, "fn:" + fnName);
                var r = functions.call(t.appId(), vid, fnName, payload, who);
                result = Map.of("value", r.value() == null ? Map.of() : r.value(), "logs", r.logs());
            } else {
                throw ApiException.validation("不支持的动作类型：" + t.actionType());
            }
            int dur = (int) (System.currentTimeMillis() - t0);
            String resSummary = truncate(Json.write(result), 500);
            jdbc.sql("insert into app_trigger_run (id, trigger_id, app_id, event_type, status, duration_ms, payload_summary, result_summary) values (?,?,?,?,?,?,?,?)")
                    .params(runId, t.id(), t.appId(), eventType, "ok", dur, payloadSummary, resSummary).update();
            jdbc.sql("""
                    update app_trigger
                       set last_run_at = now(),
                           last_status = 'ok',
                           last_error = null,
                           consecutive_failures = 0,
                           paused_reason = null,
                           run_count = run_count + 1,
                           updated_at = now()
                     where id = ?
                    """).param(t.id()).update();
            return Map.of("runId", runId, "status", "ok", "durationMs", dur, "result", result);
        } catch (Exception e) {
            int dur = (int) (System.currentTimeMillis() - t0);
            String err = truncate(e.getMessage(), 1000);
            jdbc.sql("insert into app_trigger_run (id, trigger_id, app_id, event_type, status, duration_ms, payload_summary, error) values (?,?,?,?,?,?,?,?)")
                    .params(runId, t.id(), t.appId(), eventType, "error", dur, payloadSummary, err).update();
            Integer newFailures = jdbc.sql("""
                    update app_trigger
                       set last_run_at = now(),
                           last_status = 'error',
                           last_error = ?,
                           consecutive_failures = consecutive_failures + 1,
                           enabled = case when consecutive_failures + 1 >= ? then false else enabled end,
                           paused_reason = case when consecutive_failures + 1 >= ? then ? else paused_reason end,
                           run_count = run_count + 1,
                           updated_at = now()
                     where id = ?
                    returning consecutive_failures
                    """).params(err, MAX_CONSECUTIVE_FAILURES, MAX_CONSECUTIVE_FAILURES, AUTO_PAUSED_REASON, t.id())
                    .query(Integer.class).optional().orElse(null);
            if (newFailures != null && newFailures >= MAX_CONSECUTIVE_FAILURES) {
                log.warn("自动化触发器连续失败 {} 次已自动暂停 trigger={} app={} name={} lastError={}",
                        newFailures, t.id(), t.appId(), t.name(), err);
                if (platformLogs != null) {
                    platformLogs.warn("automation_trigger", "TRIGGER_AUTO_PAUSED", t.workspaceId(), null, t.appId(), null,
                            null, dur,
                            "自动化触发器「" + t.name() + "」连续失败 " + newFailures + " 次已自动暂停",
                            err, Map.of("triggerId", t.id(), "consecutiveFailures", newFailures, "pausedReason", AUTO_PAUSED_REASON));
                }
            }
            throw e instanceof ApiException ae ? ae : new ApiException(HttpStatus.BAD_REQUEST, "TRIGGER_EXEC_FAILED", err);
        }
    }

    // ==================== Cron 解析 & 工具 ====================

    public static void validateCron(String expr) {
        if (expr == null || expr.isBlank()) {
            throw ApiException.validation("Cron 表达式不能为空，必须为 5 段（分 时 日 月 周），例如 */5 * * * *");
        }
        String[] p = expr.trim().split("\\s+");
        if (p.length != 5) {
            throw ApiException.validation("Cron 表达式必须为 5 段（分 时 日 月 周），例如 */5 * * * *");
        }
        validateField(p[0], 0, 59, "分钟");
        validateField(p[1], 0, 23, "小时");
        validateField(p[2], 1, 31, "日期");
        validateField(p[3], 1, 12, "月份");
        validateField(p[4], 0, 7, "星期");
        if (minCronGapMinutes(p[0], p[1]) < MIN_CRON_INTERVAL_MINUTES) {
            throw ApiException.validation("定时触发频率不能高于每 " + MIN_CRON_INTERVAL_MINUTES + " 分钟一次");
        }
    }

    private static int minCronGapMinutes(String minSpec, String hourSpec) {
        List<Integer> times = new ArrayList<>();
        for (int h = 0; h < 24; h++) {
            if (!fieldMatch(hourSpec, h, 0, 23, false)) continue;
            for (int m = 0; m < 60; m++) {
                if (fieldMatch(minSpec, m, 0, 59, false)) {
                    times.add(h * 60 + m);
                }
            }
        }
        if (times.size() <= 1) return 24 * 60;
        int minGap = 24 * 60;
        for (int i = 1; i < times.size(); i++) {
            minGap = Math.min(minGap, times.get(i) - times.get(i - 1));
        }
        int wrapGap = 24 * 60 - times.get(times.size() - 1) + times.get(0);
        return Math.min(minGap, wrapGap);
    }

    private static void validateField(String spec, int min, int max, String label) {
        if (spec == null || spec.isBlank() || spec.startsWith(",") || spec.endsWith(",")) {
            throw ApiException.validation("Cron " + label + "字段格式无效：" + spec);
        }
        for (String raw : spec.split(",")) {
            String part = raw.trim();
            if (part.isEmpty()) throw ApiException.validation("Cron " + label + "字段包含空项：" + spec);
            String base = part;
            if (part.contains("/")) {
                String[] sp = part.split("/", -1);
                if (sp.length != 2 || sp[0].isEmpty() || sp[1].isEmpty()) {
                    throw ApiException.validation("Cron " + label + "步长格式无效：" + part);
                }
                int step = parseFieldInt(sp[1], label, part);
                if (step <= 0) {
                    throw ApiException.validation("Cron " + label + "步长必须大于 0：" + part);
                }
                base = sp[0];
            }
            if ("*".equals(base)) continue;
            if (base.contains("-")) {
                String[] rng = base.split("-", -1);
                if (rng.length != 2 || rng[0].isEmpty() || rng[1].isEmpty()) {
                    throw ApiException.validation("Cron " + label + "范围格式无效：" + part);
                }
                int a = parseFieldInt(rng[0], label, part);
                int b = parseFieldInt(rng[1], label, part);
                if (a < min || b > max || a > b) {
                    throw ApiException.validation("Cron " + label + "范围超出合法区间 [" + min + "," + max + "]：" + part);
                }
            } else {
                int v = parseFieldInt(base, label, part);
                if (v < min || v > max) {
                    throw ApiException.validation("Cron " + label + "数值超出合法区间 [" + min + "," + max + "]：" + part);
                }
            }
        }
    }

    private static int parseFieldInt(String s, String label, String rawPart) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw ApiException.validation("Cron " + label + "字段包含非法数字：" + rawPart);
        }
    }

    static boolean cronMatches(String expr, ZonedDateTime dt) {
        if (expr == null || expr.isBlank()) return false;
        String[] p = expr.trim().split("\\s+");
        if (p.length != 5) return false;
        return fieldMatch(p[0], dt.getMinute(), 0, 59, false)
                && fieldMatch(p[1], dt.getHour(), 0, 23, false)
                && fieldMatch(p[2], dt.getDayOfMonth(), 1, 31, false)
                && fieldMatch(p[3], dt.getMonthValue(), 1, 12, false)
                && fieldMatch(p[4], dt.getDayOfWeek().getValue() % 7, 0, 7, true);
    }

    private static boolean fieldMatch(String spec, int value, int min, int max, boolean isDayOfWeek) {
        if ("*".equals(spec)) return true;
        for (String raw : spec.split(",")) {
            String part = raw.trim();
            if (part.isEmpty()) continue;
            if (partMatch(part, value, min, max)) return true;
            if (isDayOfWeek && value == 0 && partMatch(part, 7, min, max)) return true;
        }
        return false;
    }

    private static boolean partMatch(String part, int value, int min, int max) {
        String base = part;
        int step = 1;
        boolean hasStep = part.contains("/");
        if (hasStep) {
            String[] sp = part.split("/", -1);
            if (sp.length != 2 || sp[0].isEmpty() || sp[1].isEmpty()) return false;
            try {
                step = Integer.parseInt(sp[1]);
            } catch (NumberFormatException e) {
                return false;
            }
            if (step <= 0) return false;
            base = sp[0];
        }
        if ("*".equals(base)) {
            return !hasStep || (value - min) % step == 0;
        }
        if (base.contains("-")) {
            String[] rng = base.split("-", -1);
            if (rng.length != 2) return false;
            try {
                int a = Integer.parseInt(rng[0]);
                int b = Integer.parseInt(rng[1]);
                if (a < min || b > max || a > b) return false;
                return value >= a && value <= b && (!hasStep || (value - a) % step == 0);
            } catch (NumberFormatException e) {
                return false;
            }
        }
        try {
            int a = Integer.parseInt(base);
            if (a < min || a > max) return false;
            return hasStep ? (value >= a && (value - a) % step == 0) : value == a;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String interpolate(String tpl, String eventType, JsonNode payload) {
        if (tpl == null) return "";
        String out = tpl.replace("{{event}}", eventType == null ? "" : eventType)
                .replace("{{payload}}", truncate(Json.write(payload), 240));
        if (payload != null && payload.isObject()) {
            out = out.replace("{{table}}", payload.path("table").asText(""));
            JsonNode row = payload.path("row");
            if (row.isObject()) {
                var it = row.fields();
                while (it.hasNext()) {
                    var e = it.next();
                    out = out.replace("{{row." + e.getKey() + "}}", e.getValue().asText(""));
                }
            }
        }
        return out;
    }

    private Optional<TriggerRow> findById(String id) {
        return jdbc.sql("select * from app_trigger where id = ?").param(id).query((rs, i) -> mapRow(rs)).optional();
    }

    private Optional<TriggerRow> findActiveById(String id) {
        return jdbc.sql("""
                select t.*
                  from app_trigger t
                  join app a on a.id = t.app_id
                 where t.id = ?
                   and a.deleted_at is null
                """).param(id).query((rs, i) -> mapRow(rs)).optional();
    }

    private AppRow requireApp(String ws, String appId) {
        return apps.find(ws, appId).orElseThrow(() -> ApiException.notFound("应用"));
    }

    private TriggerRow mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new TriggerRow(
                rs.getString("id"), rs.getString("app_id"), rs.getString("workspace_id"),
                rs.getString("name"), rs.getString("kind"), rs.getBoolean("enabled"),
                rs.getString("cron_expr"), rs.getString("table_name"), rs.getString("webhook_secret_enc"),
                rs.getString("action_type"), Json.read(rs.getString("action_config")),
                Db.ts(rs, "last_run_at"), rs.getString("last_status"), rs.getString("last_error"),
                rs.getLong("run_count"),
                rs.getInt("consecutive_failures"), rs.getString("paused_reason"),
                Db.ts(rs, "created_at"), Db.ts(rs, "updated_at")
        );
    }

    private Map<String, Object> toView(TriggerRow r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("appId", r.appId());
        m.put("name", r.name());
        m.put("kind", r.kind());
        m.put("enabled", r.enabled());
        m.put("cronExpr", r.cronExpr());
        m.put("tableName", r.tableName());
        m.put("hasWebhookSecret", r.webhookSecretEnc() != null && !r.webhookSecretEnc().isBlank());
        m.put("webhookPath", "/api/webhooks/triggers/" + r.id());
        m.put("actionType", r.actionType());
        m.put("actionConfig", r.actionConfig() == null ? Json.obj() : r.actionConfig());
        m.put("lastRunAt", Db.iso(r.lastRunAt()));
        m.put("lastStatus", r.lastStatus());
        m.put("lastError", r.lastError());
        m.put("runCount", r.runCount());
        m.put("consecutiveFailures", r.consecutiveFailures());
        m.put("pausedReason", r.pausedReason());
        m.put("createdAt", Db.iso(r.createdAt()));
        return m;
    }

    private static Map<String, Object> mapRun(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("triggerId", rs.getString("trigger_id"));
        m.put("eventType", rs.getString("event_type"));
        m.put("status", rs.getString("status"));
        m.put("durationMs", rs.getInt("duration_ms"));
        m.put("payloadSummary", rs.getString("payload_summary"));
        m.put("resultSummary", rs.getString("result_summary"));
        m.put("error", rs.getString("error"));
        m.put("createdAt", Db.iso(Db.ts(rs, "created_at")));
        return m;
    }

    private static String hmacSha256Hex(String secret, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
