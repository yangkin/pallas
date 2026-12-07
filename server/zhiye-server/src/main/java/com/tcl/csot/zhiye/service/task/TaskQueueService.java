package com.tcl.csot.zhiye.service.task;

import com.tcl.csot.zhiye.entity.TaskRow;
import com.tcl.csot.zhiye.repository.TaskQueueRepository;
import com.tcl.csot.zhiye.repository.TaskRepository;

import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.MessageRepository;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.util.Db;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.repository.TaskQueueRepository.QueuedMessage;
import com.tcl.csot.zhiye.service.workspace.QuotaService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 任务中补充消息的持久队列；新 modify 任务、用户消息和 sent 标记在同一事务里落库。 */
@Service
public class TaskQueueService {
    private static final Set<String> QUEUEABLE = Set.of("generate", "modify");

    private final TaskQueueRepository queued;
    private final TaskRepository tasks;
    private final AppRepository apps;
    private final MessageRepository messages;
    private final QuotaService quota;
    private final TransactionTemplate tx;
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(TaskQueueService.class);
    @org.springframework.beans.factory.annotation.Autowired @org.springframework.context.annotation.Lazy
    private com.tcl.csot.zhiye.service.cloud.CloudService cloud;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.repository.DraftRepository drafts;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.skillhub.SkillRefs skillRefs;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.jdbc.core.simple.JdbcClient jdbc;

    public TaskQueueService(TaskQueueRepository queued, TaskRepository tasks, AppRepository apps,
                            MessageRepository messages, QuotaService quota, PlatformTransactionManager txManager) {
        this.queued = queued;
        this.tasks = tasks;
        this.apps = apps;
        this.messages = messages;
        this.quota = quota;
        this.tx = new TransactionTemplate(txManager);
    }

    public List<Map<String, Object>> list(String workspaceId, String appId) {
        apps.find(workspaceId, appId).orElseThrow(() -> ApiException.notFound("应用"));
        return queued.listPending(workspaceId, appId).stream().map(TaskQueueService::view).toList();
    }

    public Map<String, Object> enqueue(String workspaceId, String taskId, String content) {
        return enqueue(workspaceId, taskId, content, false, null);
    }

    /** enableCloud：轮到这条消息时先启用云服务再执行；撤回就不启用 */
    public Map<String, Object> enqueue(String workspaceId, String taskId, String content, boolean enableCloud) {
        return enqueue(workspaceId, taskId, content, enableCloud, null);
    }

    /** 支持同时保留排队消息附带的模型、计费类型、技能与生态上下文选项 */
    public Map<String, Object> enqueue(String workspaceId, String taskId, String content, boolean enableCloud,
                                       com.fasterxml.jackson.databind.JsonNode rawOptions) {
        String text = content == null ? "" : content.trim();
        if (text.isEmpty()) throw ApiException.validation("请输入要补充的内容");
        if (text.length() > 12000) throw ApiException.validation("补充内容最多 12000 字");
        com.fasterxml.jackson.databind.node.ObjectNode sanitizedOptions = sanitizeOptions(workspaceId, rawOptions);
        QueuedMessage row = quota.withWorkspaceLock(workspaceId, () -> tx.execute(status -> {
            TaskRow task = tasks.find(workspaceId, taskId).orElseThrow(() -> ApiException.notFound("任务"));
            apps.find(workspaceId, task.appId()).orElseThrow(() -> ApiException.notFound("应用"));
            if (!task.active() || !QUEUEABLE.contains(task.type()))
                throw ApiException.conflict("NOT_QUEUEABLE", "只有进行中的生成或修改任务可以接收排队消息");
            return queued.insert(Ids.newId("queue"), task.id(), task.appId(), workspaceId, text, enableCloud, sanitizedOptions);
        }));
        return view(row);
    }

    private com.fasterxml.jackson.databind.node.ObjectNode sanitizeOptions(String workspaceId, com.fasterxml.jackson.databind.JsonNode raw) {
        if (raw == null || !raw.isObject()) return null;
        com.fasterxml.jackson.databind.node.ObjectNode opt = Json.obj();
        if (raw.hasNonNull("model")) {
            String model = raw.path("model").asText("").trim();
            if (!model.isEmpty()) {
                if (!com.tcl.csot.zhiye.service.app.Catalog.validModel(model)) {
                    throw ApiException.validation("不支持的模型：" + model);
                }
                opt.put("model", model);
            }
        }
        String rawBilling = raw.hasNonNull("modelBilling") ? raw.path("modelBilling").asText(null)
                : (raw.hasNonNull("billingType") ? raw.path("billingType").asText(null) : null);
        String billing = com.tcl.csot.zhiye.service.llm.LlmRouter.normalizeBilling(rawBilling);
        if (billing != null) opt.put("modelBilling", billing);
        if (raw.has("skillAppIds") && raw.get("skillAppIds").isArray() && !raw.get("skillAppIds").isEmpty()) {
            List<String> skills = skillRefs != null
                    ? skillRefs.validate(workspaceId, raw.get("skillAppIds"))
                    : Json.M.convertValue(raw.get("skillAppIds"), new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
            if (!skills.isEmpty()) opt.set("skillAppIds", Json.M.valueToTree(skills));
        }
        if (raw.has("ecosystems") && !raw.get("ecosystems").isNull()) {
            com.fasterxml.jackson.databind.JsonNode eco = raw.get("ecosystems");
            boolean nonEmpty = (eco.isArray() && !eco.isEmpty())
                    || (eco.isObject() && !eco.isEmpty())
                    || (eco.isTextual() && !eco.asText("").isBlank());
            if (nonEmpty) opt.set("ecosystems", eco);
        }
        if (raw.has("assetIds") && !raw.get("assetIds").isNull()) {
            List<String> validAssets = validateAssetIds(workspaceId, raw.get("assetIds"));
            if (!validAssets.isEmpty()) opt.set("assetIds", Json.M.valueToTree(validAssets));
        }
        return opt.isEmpty() ? null : opt;
    }

    /** 严格校验排队消息附带的素材：拒绝非字符串/超限/跨工作空间素材，并去重 */
    List<String> validateAssetIds(String workspaceId, com.fasterxml.jackson.databind.JsonNode rawAssets) {
        if (rawAssets == null || rawAssets.isNull()) return List.of();
        if (!rawAssets.isArray()) throw ApiException.validation("assetIds 必须是数组");
        if (rawAssets.isEmpty()) return List.of();
        if (rawAssets.size() > 20) throw ApiException.validation("一次最多附带 20 个素材");
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        for (com.fasterxml.jackson.databind.JsonNode n : rawAssets) {
            if (n == null || !n.isTextual()) {
                throw ApiException.validation("素材不存在或不属于当前工作空间");
            }
            String id = n.asText("").trim();
            if (id.isEmpty()) {
                throw ApiException.validation("素材不存在或不属于当前工作空间");
            }
            if (out.contains(id)) continue;
            boolean ok = jdbc != null
                    && jdbc.sql("select count(*) from asset where id = ? and workspace_id = ?")
                            .params(id, workspaceId).query(Long.class).single() > 0;
            if (!ok) throw ApiException.validation("素材不存在或不属于当前工作空间");
            out.add(id);
        }
        return List.copyOf(out);
    }

    public void cancel(String workspaceId, String id) {
        queued.find(workspaceId, id).orElseThrow(() -> ApiException.notFound("排队消息"));
        quota.withWorkspaceLock(workspaceId, () -> tx.execute(status -> {
            if (!queued.cancelPending(workspaceId, id))
                throw ApiException.conflict("QUEUE_NOT_PENDING", "这条消息已经发送或撤回，不能再次撤回");
            return null;
        }));
    }

    /**
     * 仅在任务 SUCCEEDED 终态下最多消费一条排队消息（CANCELLED / FAILED 绝不静默续跑，保留队列由用户决定）；
     * 创建失败（APP_BUSY / 配额等）会回滚本次事务，pending 行原样保留。
     */
    public void drainNext(TaskRow ended, TaskService taskService) {
        if (ended == null || !QUEUEABLE.contains(ended.type())) return;
        quota.withWorkspaceLock(ended.workspaceId(), () -> tx.execute(status -> {
            TaskRow current = tasks.findById(ended.id()).orElse(null);
            if (current == null || !"SUCCEEDED".equals(current.status()) || !QUEUEABLE.contains(current.type())) return null;
            var app = apps.find(current.workspaceId(), current.appId()).orElse(null);
            // 删除应用、尚未产生可用版本、已有新任务或手工继续/重试抢占时，不丢消息，也不强行创建。
            if (app == null || tasks.activeForApp(app.id()).isPresent()) return null;
            String baseVer = current.resultVersionId() != null ? current.resultVersionId() : app.currentVersionId();
            if (baseVer == null) return null;
            QueuedMessage next = queued.firstPendingForUpdate(current.workspaceId(), app.id()).orElse(null);
            if (next == null) return null;

            if (next.enableCloud()) {
                // 启用失败不挡住这条消息：AI 照样能写表结构，用户之后可以在「云服务」里重新启用
                try {
                    cloud.enable(current.workspaceId(), app.id());
                } catch (RuntimeException e) {
                    log.warn("排队消息 {} 启用云服务失败：{}", next.id(), e.getMessage());
                }
            }
            var input = Json.obj()
                    .put("content", next.content())
                    .put("rawUserContent", next.content())
                    .put("queuedMessageId", next.id());
            com.fasterxml.jackson.databind.JsonNode opt = next.options();
            com.fasterxml.jackson.databind.JsonNode curIn = current.input();
            String model = opt != null && opt.hasNonNull("model") ? opt.path("model").asText("")
                    : (curIn != null && curIn.hasNonNull("model") ? curIn.path("model").asText("") : "");
            if (!model.isBlank()) input.put("model", model);
            String billing = opt != null && opt.hasNonNull("modelBilling") ? opt.path("modelBilling").asText("")
                    : (curIn != null && curIn.hasNonNull("modelBilling") ? curIn.path("modelBilling").asText("") : "");
            if (!billing.isBlank()) input.put("modelBilling", billing);
            List<String> skillIds = null;
            if (opt != null && opt.has("skillAppIds") && opt.get("skillAppIds").isArray() && !opt.get("skillAppIds").isEmpty()) {
                input.set("skillAppIds", opt.get("skillAppIds"));
                skillIds = Json.M.convertValue(opt.get("skillAppIds"), new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
            }
            List<String> assetIds = null;
            if (opt != null && opt.has("assetIds") && opt.get("assetIds").isArray() && !opt.get("assetIds").isEmpty()) {
                java.util.LinkedHashSet<String> parsedAssets = new java.util.LinkedHashSet<>();
                for (com.fasterxml.jackson.databind.JsonNode n : opt.get("assetIds")) {
                    if (n != null && n.isTextual() && !n.asText("").isBlank()) {
                        parsedAssets.add(n.asText().trim());
                    }
                }
                if (!parsedAssets.isEmpty()) {
                    assetIds = List.copyOf(parsedAssets);
                    input.set("assetIds", Json.M.valueToTree(assetIds));
                }
            }
            if (opt != null && opt.hasNonNull("ecosystems")) {
                input.set("ecosystems", opt.get("ecosystems"));
            }
            if (drafts != null) {
                drafts.find(app.id())
                        .filter(d -> java.util.Objects.equals(d.baseVersionId(), baseVer))
                        .ifPresent(d -> input.set("draftPatches", d.patches()));
            }
            TaskRow created = taskService.create(current.workspaceId(), app.id(), "modify", baseVer,
                    input, null, 1, current.id());
            messages.insert(app.id(), "user", next.content(), null, created.id(), "pending",
                    assetIds == null || assetIds.isEmpty() ? null : assetIds,
                    skillIds == null || skillIds.isEmpty() ? null : skillIds);
            if (!queued.markSent(current.workspaceId(), next.id(), created.id()))
                throw new IllegalStateException("排队消息状态已变化，取消本次自动续跑");
            apps.touch(app.id());
            return null;
        }));
    }

    public static Map<String, Object> view(QueuedMessage row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", row.id());
        m.put("taskId", row.taskId());
        m.put("appId", row.appId());
        m.put("content", row.content());
        m.put("status", row.status());
        m.put("createdAt", Db.iso(row.createdAt()));
        m.put("enableCloud", row.enableCloud());
        return m;
    }
}
