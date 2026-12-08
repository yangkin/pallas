package com.tcl.csot.zhiye.service.app;

import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.DraftRepository;
import com.tcl.csot.zhiye.repository.MessageRepository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.repository.TaskRepository;
import com.tcl.csot.zhiye.entity.TaskRow;
import com.tcl.csot.zhiye.service.task.TaskService;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.entity.VersionRow;
import com.tcl.csot.zhiye.service.version.VersionService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.text.Collator;
import java.util.*;

@Service
public class AppService {
    private final AppRepository apps;
    private final TaskService taskService;
    private final TaskRepository tasks;
    private final MessageRepository messages;
    private final DraftRepository drafts;
    private final VersionRepository versions;
    private final VersionService versionService;
    private final GitService git;
    private final Views views;
    private final JdbcClient jdbc;
    private final com.tcl.csot.zhiye.service.workspace.QuotaService quota;
    @org.springframework.beans.factory.annotation.Autowired
    private com.tcl.csot.zhiye.service.cloud.AccessService accessService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.tcl.csot.zhiye.service.skillhub.SkillRefs skillRefs;
    @org.springframework.beans.factory.annotation.Autowired
    private com.tcl.csot.zhiye.service.source.DataSourceService dataSources;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.runtime.MonolithServiceManager monolithService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.workspace.WorkspaceMemoryService memories;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.config.ZhiyeProperties props;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.conversation.ConversationFileService conversationFiles;

    public AppService(AppRepository apps, TaskService taskService, TaskRepository tasks, MessageRepository messages,
                      DraftRepository drafts, VersionRepository versions, VersionService versionService, GitService git,
                      Views views, JdbcClient jdbc, com.tcl.csot.zhiye.service.workspace.QuotaService quota) {
        this.apps = apps;
        this.taskService = taskService;
        this.tasks = tasks;
        this.messages = messages;
        this.drafts = drafts;
        this.versions = versions;
        this.versionService = versionService;
        this.git = git;
        this.views = views;
        this.jdbc = jdbc;
        this.quota = quota;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.assistant.AppAssistantConfigService appAssistants;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ReleaseSnapshotService releaseSnapshots;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.tcl.csot.zhiye.service.cloud.CloudService cloudService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.transaction.PlatformTransactionManager txManager;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AppPublishLockService publishLockService;
    private volatile AppPublishLockService fallbackPublishLockService;

    private AppPublishLockService publishLocks() {
        AppPublishLockService svc = this.publishLockService;
        if (svc != null) return svc;
        AppPublishLockService fb = this.fallbackPublishLockService;
        if (fb == null) {
            synchronized (this) {
                fb = this.fallbackPublishLockService;
                if (fb == null) {
                    fb = new AppPublishLockService(jdbc, txManager);
                    this.fallbackPublishLockService = fb;
                }
            }
        }
        return fb;
    }

    public void setPublishLifecycleHookForTest(java.util.function.Consumer<String> hook) {
        publishLocks().setLifecycleHookForTest(hook);
    }

    private void firePublishLifecycleHook(String phase) {
        publishLocks().fireLifecycleHook(phase);
    }

    /**
     * 在统一应用级发布生命周期临界区内执行操作（委托给共享 AppPublishLockService，支持同线程可重入）：
     * - 同 JVM 并发请求通过 ReentrantLock.tryLock 零连接开销立即拒绝（409 PUBLISH_IN_PROGRESS）；
     * - 跨实例并发请求通过 app_publish_lock 原子租约表（独立 REQUIRES_NEW 短事务，不长占连接池）互斥；
     * - 全栈服务运行时部署/停止与数据库指针/策略/快照更新均包裹在同一临界区内，杜绝半成品或错位状态。
     */
    public <T> T withPublishLifecycleLock(String appId, String operationLabel, java.util.function.Supplier<T> action) {
        return publishLocks().withLock(appId, operationLabel, action);
    }

    private <T> T executeInTx(java.util.function.Supplier<T> work) {
        if (txManager == null) return work.get();
        var tt = new org.springframework.transaction.support.TransactionTemplate(txManager);
        return tt.execute(st -> work.get());
    }

    public AppRow require(String ws, String id) {
        return apps.find(ws, id).orElseThrow(() -> ApiException.notFound("应用"));
    }

    public record CreateRequest(String type, String prompt, String mode, String model, List<String> assetIds, String name,
                                List<String> skillAppIds, List<String> sourceIds, String billingType,
                                Boolean skipPlan, String preferredShape, Boolean assistantEnabled, String assistantPresetId) {
        public CreateRequest(String type, String prompt, String mode, String model, List<String> assetIds, String name,
                             List<String> skillAppIds, List<String> sourceIds, String billingType) {
            this(type, prompt, mode, model, assetIds, name, skillAppIds, sourceIds, billingType, null, null, null, null);
        }
        public CreateRequest(String type, String prompt, String mode, String model, List<String> assetIds, String name,
                             List<String> skillAppIds, List<String> sourceIds, String billingType,
                             Boolean skipPlan, String preferredShape) {
            this(type, prompt, mode, model, assetIds, name, skillAppIds, sourceIds, billingType, skipPlan, preferredShape, null, null);
        }
    }

    public Map<String, Object> create(String ws, CreateRequest req, String idemKey) throws Exception {
        try {
            return quota.withWorkspaceLock(ws, () -> {
                try { return createLocked(ws, req, idemKey); }
                catch (RuntimeException e) { throw e; }
                catch (Exception e) { throw new java.util.concurrent.CompletionException(e); }
            });
        } catch (java.util.concurrent.CompletionException e) {
            throw (Exception) e.getCause();
        }
    }

    private Map<String, Object> createLocked(String ws, CreateRequest req, String idemKey) throws Exception {
        Optional<TaskRow> dup = taskService.byIdem(ws, idemKey);
        if (dup.isPresent()) return views.detail(require(ws, dup.get().appId()));
        String prompt = req.prompt() == null ? "" : req.prompt().trim();
        if (prompt.isEmpty()) throw ApiException.validation("请先描述你的应用需求");
        if (prompt.length() > 12000) throw ApiException.validation("需求描述最多 12000 字");
        String type = req.type() == null || req.type().isBlank() ? Catalog.DEFAULT_TYPE : req.type();
        if (!Catalog.TYPES.contains(type)) throw ApiException.validation(Catalog.TYPE_ERROR);
        quota.checkCanCreateApp(ws);
        quota.checkCanStart(ws, false);
        String mode = req.mode() == null || !Catalog.MODES.contains(req.mode()) ? "适中" : req.mode();
        String model = req.model() == null || req.model().isBlank() ? "auto" : req.model();
        if (!Catalog.validModel(model)) throw ApiException.validation("不支持的模型：" + model);
        List<String> assetIds = validAssets(ws, req.assetIds());
        List<String> skillAppIds = skillRefs.validate(ws, req.skillAppIds());
        List<String> sourceIds = dataSources.validateIds(ws, req.sourceIds());
        boolean named = req.name() != null && !req.name().isBlank();
        String name = named ? req.name().trim() : placeholderName(prompt);
        String id = Ids.newId("app");
        // 开发skill 跳过创造计划：计划文档就是用户需求，直接进入生成
        boolean skill = Catalog.SKILL_TYPE.equals(type);
        // 明显是无页面 Python/JS/命令行脚本的需求（例如「写一个 python / js 脚本清洗数据」）→ 脚本项目，支持在线运行与导出代码
        boolean script = ("日常开发".equals(type) && Catalog.looksLikeScript(prompt))
                || (!skill && !Catalog.FULLSTACK_TYPE.equals(type) && Catalog.explicitlyNoPageScript(prompt));
        // 用户明确要求 Vue+Java / Spring Boot / FastAPI / Go 等后端全栈栈，即使未手动切到「全栈应用」也自动按全栈服务初始化
        // 只检查用户发言且尊重「纯 HTML / 不要后端」意图，避免粘贴文档/助手回复里的关键词误触发服务托管
        String userIntent = Catalog.extractUserOnlyText(prompt);
        boolean explicitBackendStack = !skill && !script && Catalog.shouldForceFullstack(userIntent);
        if (explicitBackendStack && !Catalog.FULLSTACK_TYPE.equals(type)) {
            type = Catalog.FULLSTACK_TYPE;
        }
        String kind = script ? "script" : Catalog.projectKindFor(type);
        // 尊重会话模型识别出的轻量形态提示（如 static 纯静态 HTML / vue），但不越权降级或升格全栈服务
        String prefKind = normalizePreferredKind(req.preferredShape());
        if (prefKind != null && !skill && !script && !"service".equals(kind) && !"service".equals(prefKind)) {
            kind = prefKind;
        }
        // 开发skill 或简单/明确需求（skipPlan=true）跳过创造计划，直接进入代码生成
        boolean direct = skill || Boolean.TRUE.equals(req.skipPlan());
        boolean cleanWorkspace = "service".equals(kind) && Catalog.prefersCleanWorkspace(userIntent);
        boolean vueSpringBoot = "service".equals(kind) && !cleanWorkspace && Catalog.looksLikeVueSpringBoot(userIntent);
        String desc = userText(prompt);
        AppRow row = new AppRow(id, ws, name, named, type, desc.length() > 60 ? desc.substring(0, 60) : desc, prompt,
                skill ? prompt : "", "lavender", false, mode, model, false,
                direct ? "generating" : "planning", "create", vueSpringBoot ? "Java (Spring Boot) + Vue" : null,
                kind, true, Ids.slug(), assetIds, null, null, null, null, null);
        apps.insert(row);
        if (memories != null) memories.learnFromPrompt(ws, prompt);
        if (!skillAppIds.isEmpty())
            jdbc.sql("update app set skill_app_ids = ?::jsonb where id = ?").params(Json.write(skillAppIds), id).update();
        dataSources.bindAll(id, sourceIds);
        if (!row.noPreview() && Boolean.TRUE.equals(req.assistantEnabled()) && appAssistants != null) {
            appAssistants.enableOnCreate(ws, id, req.assistantPresetId());
        }
        try {
            if (cleanWorkspace) {
                git.initCleanWorkspace(id, name);
            } else {
                String tpl = switch (kind) {
                    case "skill" -> "skill-template";
                    case "script" -> "script-template";
                    case "static" -> "static-template";
                    case "vue" -> "vue-template";
                    case "service" -> vueSpringBoot ? "vue-springboot-template" : "fullstack-template";
                    default -> "app-template";
                };
                git.initFromTemplate(id, tpl);
            }
        } catch (Exception e) {
            apps.softDelete(id);
            git.deleteRepo(id);
            throw e;
        }
        try {
            ObjectNode planInput = Json.obj();
            String billing = com.tcl.csot.zhiye.service.llm.LlmRouter.normalizeBilling(req.billingType());
            if (billing != null) planInput.put("modelBilling", billing);
            taskService.create(ws, id, direct ? "generate" : "plan", null, planInput, idemKey, 1, null);
        } catch (RuntimeException e) {
            apps.softDelete(id);
            git.deleteRepo(id);
            throw e;
        }
        messages.insert(id, "user", prompt, null, null, "ok");
        return views.detail(require(ws, id));
    }

    /** 从对话创建时 prompt 是「请根据以下…多轮对话…」的整理稿：名称和简介取首条用户消息，而不是这句固定开头 */
    static String userText(String prompt) {
        if (!prompt.startsWith("请根据以下按时间顺序排列的多轮对话")) {
            String stripped = com.tcl.csot.zhiye.service.conversation.ConversationService.stripEcosystemBlock(prompt);
            return stripped.isEmpty() ? prompt : stripped;
        }
        int i = prompt.indexOf("user（用户）：");
        if (i < 0) return prompt;
        String rest = prompt.substring(i + "user（用户）：".length()).strip();
        int end = rest.indexOf("\n\nassistant（助手）：");
        String first = end > 0 ? rest.substring(0, end).strip() : rest;
        String stripped = com.tcl.csot.zhiye.service.conversation.ConversationService.stripEcosystemBlock(first);
        return stripped.isEmpty() ? first : stripped;
    }

    private static final java.util.regex.Pattern QUOTED_TITLE = java.util.regex.Pattern.compile("[「《“\"]([^」》”\"\\r\\n]{2,20})[」》”\"]");

    static String placeholderName(String prompt) {
        prompt = userText(prompt);
        var qm = QUOTED_TITLE.matcher(prompt);
        if (qm.find()) {
            String quoted = qm.group(1).trim();
            if (!quoted.isEmpty()) return quoted.length() > 16 ? quoted.substring(0, 16) : quoted;
        }
        String p = prompt
                .replaceAll("https?://\\S+", " ")
                .replaceAll("\\s+", " ")
                .trim()
                .replaceFirst("^(帮我|请|我想|我要|麻烦)?(做|创建|生成|设计|写|搭建|开发|实现|制作)?(一个|一款|一套|份|个)?", "")
                .replaceFirst("^(纯静态|纯|静态)?\\s*(HTML5?|html5?|网页|页面|单页|前端|React|Vue\\s*3?)\\s*(的|版|页面|网页)?\\s*", "");
        p = p.split("[，,。.：:；;！!？?]")[0].trim();
        p = p.replaceAll("[「《“\"『]+$", "")
                .replaceFirst("(?i)\\s*(的)?(技能|skill|工具|助手|应用|页面|网站)$", "")
                .trim();
        if (p.isEmpty()) p = "我的应用";
        if (p.length() > 16) p = p.substring(0, 16).replaceAll("[的与和及·\\-\\s]+$", "");
        return p;
    }

    public List<Map<String, Object>> list(String ws, String q, String type, String favorite, String published, String sort) {
        List<AppRow> rows = new ArrayList<>(apps.listVisible(ws));
        if (q != null && !q.isBlank()) {
            String k = q.trim().toLowerCase();
            rows.removeIf(a -> !(a.name().toLowerCase().contains(k) || a.description().toLowerCase().contains(k)));
        }
        if (type != null && !type.isBlank() && !"all".equals(type)) rows.removeIf(a -> !a.type().equals(type));
        if ("true".equals(favorite)) rows.removeIf(a -> !a.favorite());
        if ("published".equals(published)) rows.removeIf(a -> a.publishedVersionId() == null);
        if ("unpublished".equals(published)) rows.removeIf(a -> a.publishedVersionId() != null);
        Collator zh = Collator.getInstance(Locale.CHINA);
        switch (sort == null ? "updated" : sort) {
            case "created" -> rows.sort(Comparator.comparing(AppRow::createdAt).reversed());
            case "name" -> rows.sort((a, b) -> zh.compare(a.name(), b.name()));
            default -> rows.sort(Comparator.comparing(AppRow::updatedAt).reversed());
        }
        return views.summaries(rows);
    }

    public Map<String, Object> detail(String ws, String id) { return views.detail(require(ws, id)); }

    /** 技能选择器用：自己的「开发skill」应用（已生成）→ {id, name, description, version, source: app} */
    public List<Map<String, Object>> listSkillsForPicker(String ws) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (AppRow a : apps.listVisible(ws)) {
            if (!a.isSkill() || a.currentVersionId() == null) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a.id());
            m.put("name", a.name());
            m.put("description", a.description());
            m.put("version", versions.find(a.currentVersionId()).map(VersionRow::number).map(n -> "V" + n).orElse(null));
            m.put("source", "app");
            out.add(m);
        }
        return out;
    }

    /** 计划阶段用对话补充计划：追加到「补充反馈」，不重新生成整份计划（保留兼容旧调用） */
    public Map<String, Object> planFeedback(String ws, String id, String content) {
        String text = content == null ? "" : content.trim();
        if (text.isEmpty()) throw ApiException.validation("请输入对计划的补充");
        if (text.length() > 2000) throw ApiException.validation("补充最多 2000 字");
        AppRow app = requirePlanApp(ws, id);
        String doc = app.planDoc() == null ? "" : app.planDoc();
        String next = doc + "\n\n## 补充反馈\n- " + text.replace("\n", "\n- ") + "\n";
        apps.setPlan(app.id(), null, next, "plan");
        return detail(ws, id);
    }

    /** 校验应用存在且处于「待确认计划」阶段 */
    public AppRow requirePlanApp(String ws, String id) {
        AppRow app = apps.find(ws, id).orElseThrow(() -> ApiException.notFound("应用"));
        if (!"plan".equals(app.phase())) throw ApiException.conflict("NOT_IN_PLAN", "当前不在计划阶段，直接发送修改需求即可");
        return app;
    }

    /** 计划阶段对话：先落库用户消息，同时把新上传的参考素材与选中的技能并入应用配置（否则后续 generate 时不会加载） */
    public String recordPlanUserMessage(String appId, String content, List<String> assetIds) {
        return messages.insert(appId, "user", content, null, null, "ok", assetIds == null || assetIds.isEmpty() ? null : assetIds).id();
    }

    public String recordPlanUserMessage(String ws, String appId, String content, List<String> assetIds) {
        return recordPlanUserMessage(ws, appId, content, assetIds, null);
    }

    public String recordPlanUserMessage(String ws, String appId, String content, List<String> assetIds, List<String> skillAppIds) {
        List<String> validAssets = mergeAppAssets(ws, appId, assetIds);
        List<String> validSkills = mergeAppSkills(ws, appId, skillAppIds);
        return messages.insert(appId, "user", content, null, null, "ok",
                validAssets.isEmpty() ? null : validAssets,
                validSkills.isEmpty() ? null : validSkills).id();
    }

    /** 将计划/对话阶段选中的技能（去重、校验归属，新选优先、最多 MAX_SKILLS 个）合并到 app.skill_app_ids，确保开始生成时自动加载 */
    public List<String> mergeAppSkills(String ws, String appId, List<String> extraSkillAppIds) {
        if (extraSkillAppIds == null || extraSkillAppIds.isEmpty()) return List.of();
        List<String> valid = new ArrayList<>();
        for (String sid : skillRefs.validate(ws, extraSkillAppIds)) {
            if (!appId.equals(sid)) valid.add(sid);
        }
        if (valid.isEmpty()) return List.of();
        require(ws, appId);
        List<String> existing = jdbc.sql("select skill_app_ids from app where id = ?").param(appId)
                .query(String.class).optional()
                .map(js -> Json.read(js, new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}))
                .orElse(List.of());
        LinkedHashSet<String> merged = new LinkedHashSet<>();
        for (String sid : valid) {
            if (merged.size() < com.tcl.csot.zhiye.service.skillhub.SkillRefs.MAX_SKILLS) merged.add(sid);
        }
        if (existing != null) {
            for (String sid : existing) {
                if (sid != null && !sid.isBlank() && !appId.equals(sid)
                        && merged.size() < com.tcl.csot.zhiye.service.skillhub.SkillRefs.MAX_SKILLS) {
                    merged.add(sid);
                }
            }
        }
        List<String> next = List.copyOf(merged);
        if (!next.equals(existing == null ? List.of() : existing)) {
            jdbc.sql("update app set skill_app_ids = ?::jsonb, updated_at = now() where id = ?")
                    .params(Json.write(next), appId).update();
        }
        return valid;
    }

    /** 若当前确认轮未显式点选技能，但紧邻的上一轮纯对话刚选过技能讨论方案（中间未执行过代码任务），自动继承那一轮的技能 */
    public List<String> recentDiscussionSkills(String appId) {
        if (appId == null || appId.isBlank()) return List.of();
        List<MessageRepository.MessageRow> list = messages.list(appId);
        boolean skippedLatestEmptyUser = false;
        for (int i = list.size() - 1; i >= 0; i--) {
            MessageRepository.MessageRow m = list.get(i);
            if (m.taskId() != null && !m.taskId().isBlank()) break;
            if (!"user".equals(m.role()) || m.steer()) continue;
            List<String> ids = new ArrayList<>();
            if (m.skillAppIds() != null && m.skillAppIds().isArray()) {
                for (JsonNode n : m.skillAppIds()) {
                    if (n.isTextual() && !n.asText().isBlank()) ids.add(n.asText().trim());
                }
            }
            if (!ids.isEmpty()) return ids;
            if (!skippedLatestEmptyUser) {
                skippedLatestEmptyUser = true;
                continue;
            }
            break;
        }
        return List.of();
    }

    /** 将对话阶段新上传的素材（去重、校验归属）合并到 app.asset_ids，确保构建/恢复生成时自动拷入并解包 */
    public List<String> mergeAppAssets(String ws, String appId, List<String> extraAssetIds) {
        List<String> valid = validAssets(ws, extraAssetIds);
        if (valid.isEmpty()) return List.of();
        AppRow app = require(ws, appId);
        LinkedHashSet<String> merged = new LinkedHashSet<>();
        if (app.assetIds() != null) merged.addAll(app.assetIds());
        int before = merged.size();
        merged.addAll(valid);
        if (merged.size() != before) {
            jdbc.sql("update app set asset_ids = ?::jsonb, updated_at = now() where id = ?")
                    .params(Json.write(List.copyOf(merged)), app.id()).update();
        }
        return valid;
    }

    /** 计划阶段对话被用户手动停止：标记用户消息为已取消并写入轻量停止记录（不污染后续历史、不覆盖计划） */
    public void recordPlanChatStopped(String appId, String userMsgId, String partialShown) {
        if (userMsgId != null && !userMsgId.isBlank()) {
            messages.setStatus(userMsgId, "cancelled");
        }
        String shown = partialShown == null ? "" : partialShown.trim();
        if (!shown.isEmpty()) {
            messages.insert(appId, "assistant", shown + "\n\n（已停止回答）", null, null, "cancelled");
        } else {
            messages.insert(appId, "system", "Pallas 的回复被用户取消", null, null, "ok");
        }
    }

    static String normalizePreferredKind(String shape) {
        if (shape == null || shape.isBlank()) return null;
        return switch (shape.trim().toLowerCase(Locale.ROOT)) {
            case "static" -> "static";
            case "vue" -> "vue";
            case "web", "template" -> "template";
            case "script" -> "script";
            case "service", "fullstack" -> "service";
            default -> null;
        };
    }

    /** 计划阶段对话完成后的综合结果：可能更新了计划/形态，也可能自主启动了生成任务 */
    public record PlanChatOutcome(Map<String, Object> updatedApp, Map<String, Object> startedTask) {}

    /** 计划阶段对话完成：按需切换形态、更新 planDoc、落库助手回复，并在用户确认时自主启动生成 */
    public Map<String, Object> applyPlanChatResult(String ws, String appId, com.tcl.csot.zhiye.service.chat.AskService.PlanChatResult res) {
        return applyPlanChatOutcome(ws, appId, res).updatedApp();
    }

    public PlanChatOutcome applyPlanChatOutcome(String ws, String appId, com.tcl.csot.zhiye.service.chat.AskService.PlanChatResult res) {
        AppRow cur = apps.find(ws, appId).orElse(null);
        boolean inPlan = cur != null && "plan".equals(cur.phase());
        boolean shapeChanged = false;
        String targetKind = normalizePreferredKind(res.switchProjectKind());
        if (inPlan && cur.currentVersionId() == null && !cur.isSkill()
                && targetKind != null && !targetKind.equals(cur.projectKind())) {
            try {
                String tpl = switch (targetKind) {
                    case "static" -> "static-template";
                    case "vue" -> "vue-template";
                    case "script" -> "script-template";
                    case "service" -> "fullstack-template";
                    default -> "app-template";
                };
                git.initFromTemplate(appId, tpl);
                apps.update(appId, "project_kind", targetKind);
                if (("script".equals(targetKind) || "skill".equals(targetKind)) && appAssistants != null) {
                    appAssistants.disable(appId);
                }
                if ("service".equals(targetKind) && !Catalog.FULLSTACK_TYPE.equals(cur.type())) {
                    apps.update(appId, "type", Catalog.FULLSTACK_TYPE);
                } else if (!"service".equals(targetKind) && Catalog.FULLSTACK_TYPE.equals(cur.type())) {
                    apps.update(appId, "type", Catalog.DEFAULT_TYPE);
                }
                shapeChanged = true;
                cur = apps.find(ws, appId).orElse(cur);
            } catch (Exception e) {
                // 形态切换失败不影响对话落库
            }
        }
        boolean updated = res.planDoc() != null && !res.planDoc().isBlank();
        if (updated) {
            if (cur != null && "plan".equals(cur.phase())) {
                apps.setPlan(appId, null, res.planDoc(), "plan");
            } else {
                updated = false;
            }
        }
        String reply = res.reply() == null ? "" : res.reply().trim();
        Map<String, Object> startedTask = null;
        if (res.startGenerate() && cur != null && "plan".equals(cur.phase())) {
            try {
                startedTask = generate(ws, appId, null);
            } catch (Exception e) {
                // 若因并发任务上限等原因无法立刻启动，保留计划与对话，在回复末尾明确提示原因
                reply = (reply.isEmpty() ? "" : reply + "\n\n") + "> ⚠️ 暂时未能自动启动生成：" + e.getMessage();
            }
        }
        if ((updated || shapeChanged) && startedTask == null) {
            String badge = "> ✓ 已同步更新「创造计划」，可直接说「开始做」或点击「立即执行」。";
            int nextIdx = reply.indexOf("\n[[next]]");
            if (nextIdx >= 0) {
                reply = reply.substring(0, nextIdx).trim() + "\n\n" + badge + "\n" + reply.substring(nextIdx + 1);
            } else if (reply.startsWith("[[next]]")) {
                reply = badge + "\n" + reply;
            } else if (reply.isEmpty()) {
                reply = badge;
            } else {
                reply = reply + "\n\n" + badge;
            }
        }
        if (!reply.isEmpty()) {
            messages.insertAssistant(appId, reply, res.thinking(), null, "ok");
        }
        Map<String, Object> appDetail = (updated || shapeChanged || startedTask != null) ? detail(ws, appId) : null;
        return new PlanChatOutcome(appDetail, startedTask);
    }

    public Map<String, Object> patch(String ws, String id, JsonNode body) {
        AppRow app = require(ws, id);
        if (body.has("name")) {
            String n = body.path("name").asText("").trim();
            if (n.isEmpty() || n.length() > 40) throw ApiException.validation("应用名称需要 1～40 个字");
            jdbc.sql("update app set name = ?, name_locked = true, updated_at = now() where id = ?").params(n, id).update();
        }
        if (body.has("type")) {
            String t = body.path("type").asText();
            if (!Catalog.TYPES.contains(t)) throw ApiException.validation(Catalog.TYPE_ERROR);
            if ("create".equals(app.source()) && !Catalog.projectKindFor(t).equals(app.projectKind()))
                throw ApiException.validation("开发skill 与其他类型之间不能互相切换，请新建应用");
            apps.update(id, "type", t);
        }
        if (body.has("favorite")) jdbc.sql("update app set favorite = ? where id = ?").params(body.path("favorite").asBoolean(), id).update();
        if (body.has("planDoc")) {
            String doc = body.path("planDoc").asText("");
            if (doc.length() > 20000) throw ApiException.validation("创造计划最多 20000 字");
            apps.update(id, "plan_doc", doc);
        }
        if (body.has("style")) {
            String s = body.path("style").asText();
            if (!Catalog.STYLES.containsKey(s)) throw ApiException.validation("不支持的设计风格");
            apps.update(id, "style", s);
        }
        if (body.has("materials")) apps.update(id, "materials", body.path("materials").asBoolean());
        // 工作台里随时切换模型与强度：只影响之后的修改任务
        if (body.has("model")) {
            String m = body.path("model").asText("auto");
            if (!Catalog.validModel(m)) throw ApiException.validation("不支持的模型：" + (m.length() > 40 ? m.substring(0, 40) + "…" : m));
            apps.update(id, "model", m);
        }
        if (body.has("skillAppIds")) {
            List<String> ids = skillRefs.validate(ws, body.get("skillAppIds"));
            if (ids.contains(app.id())) throw ApiException.validation("不能引用自己");
            jdbc.sql("update app set skill_app_ids = ?::jsonb where id = ?").params(Json.write(ids), id).update();
        }
        if (body.has("mode")) {
            String m = body.path("mode").asText("");
            if (!Catalog.MODES.contains(m)) throw ApiException.validation("不支持的生成强度");
            apps.update(id, "mode", m);
        }
        return views.detail(require(ws, app.id()));
    }

    public void delete(String ws, String id) {
        AppRow pre = require(ws, id);
        withPublishLifecycleLock(pre.id(), "删除应用", () -> {
            AppRow app = require(ws, id);
            if (tasks.activeForApp(app.id()).isPresent())
                throw ApiException.conflict("APP_BUSY", "应用有正在进行的任务，请先停止任务再删除");
            String prevPubVid = app.publishedVersionId();
            firePublishLifecycleHook("delete:after_lock");
            // 软删除进入「最近删除」：线上链接立即停服下线，单体应用仅停进程、保留持久化 Schema 与 /data 卷，供管理员恢复时数据无损；永久清除（purge）时才彻底销毁
            boolean stoppedService = false;
            if (app.isService() && monolithService != null) {
                monolithService.stopForTrash(app);
                stoppedService = true;
            }
            try {
                firePublishLifecycleHook("delete:after_stop_before_db");
                executeInTx(() -> {
                    apps.lock(app.id());
                    jdbc.sql("update app set published_version_id = null, updated_at = now() where id = ?").param(app.id()).update();
                    jdbc.sql("update deployment set status = 'inactive' where app_id = ? and status = 'active'").param(app.id()).update();
                    drafts.delete(app.id());
                    apps.softDelete(app.id());
                    return null;
                });
            } catch (RuntimeException | Error ex) {
                if (stoppedService && app.isService() && monolithService != null
                        && prevPubVid != null && !prevPubVid.isBlank()) {
                    monolithService.bestEffortRevertLiveDeploy(app, prevPubVid);
                }
                throw ex;
            }
            if (cloudService != null) {
                cloudService.invalidateMetaCache(app.id());
            }
            firePublishLifecycleHook("delete:after_db");
            return null;
        });
    }

    // ---------- 任务入口 ----------
    public Map<String, Object> generate(String ws, String id, String idemKey) {
        return generate(ws, id, idemKey, null);
    }

    public Map<String, Object> generate(String ws, String id, String idemKey, List<String> extraAssetIds) {
        return generate(ws, id, idemKey, extraAssetIds, null);
    }

    public Map<String, Object> generate(String ws, String id, String idemKey, List<String> extraAssetIds, String triggerContent) {
        Optional<TaskRow> dup = taskService.byIdem(ws, idemKey);
        if (dup.isPresent()) return views.task(dup.get());
        AppRow app = require(ws, id);
        if (tasks.activeForApp(app.id()).isPresent()) throw ApiException.busy();
        if (!"plan".equals(app.phase()) && !"failed".equals(app.phase()) && !"stopped".equals(app.phase()))
            throw ApiException.conflict("INVALID_PHASE", "当前阶段不能执行生成");
        List<String> validAssets = List.of();
        if (extraAssetIds != null && !extraAssetIds.isEmpty()) {
            validAssets = mergeAppAssets(ws, app.id(), extraAssetIds);
        }
        String note = triggerContent == null ? "" : triggerContent.trim();
        if ("import".equals(app.source()) && app.currentVersionId() == null) {
            TaskRow lastClone = tasks.listByApp(app.id(), false).stream()
                    .filter(tk -> "clone".equals(tk.type()))
                    .findFirst().orElse(null);
            if (lastClone != null) {
                taskService.discardPendingStoppedCheckpoints(app.id());
                TaskRow t = taskService.create(ws, app.id(), "clone", null, lastClone.input(), idemKey, lastClone.attempt() + 1, lastClone.id());
                apps.markVisibleAndPhase(app.id(), "generating");
                if (!note.isEmpty() || !validAssets.isEmpty()) {
                    messages.insert(app.id(), "user", note.isEmpty() ? "附上了参考文件，请重新复刻" : note, null, t.id(), "ok",
                            validAssets.isEmpty() ? null : validAssets);
                }
                return views.task(t);
            }
        }
        taskService.discardPendingStoppedCheckpoints(app.id());
        TaskRow t = taskService.create(ws, app.id(), "generate", app.currentVersionId(), Json.obj(), idemKey, 1, null);
        apps.setPhase(app.id(), "generating");
        if (!note.isEmpty() || !validAssets.isEmpty()) {
            messages.insert(app.id(), "user", note.isEmpty() ? "附上了参考文件，请重新生成" : note, null, t.id(), "ok",
                    validAssets.isEmpty() ? null : validAssets);
        }
        return views.task(t);
    }

    public Map<String, Object> postMessage(String ws, String id, JsonNode body, String idemKey) throws Exception {
        Optional<TaskRow> dup = taskService.byIdem(ws, idemKey);
        if (dup.isPresent()) {
            var msg = messages.findUserByTask(dup.get().id());
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("message", msg.map(views::message).orElse(null));
            r.put("task", views.task(dup.get()));
            return r;
        }
        AppRow app = require(ws, id);
        String content = body.path("content").asText("").trim();
        if (content.isEmpty()) throw ApiException.validation("请输入要修改的内容");
        if (content.length() > 12000) throw ApiException.validation("内容最多 12000 字");
        JsonNode ctx = body.get("elementContext");
        if (ctx != null && ctx.isNull()) ctx = null;
        if (ctx != null) {
            if (!app.id().equals(ctx.path("appId").asText())) throw ApiException.validation("选中的元素不属于当前应用，请重新选择");
            String loc = ctx.path("loc").asText("");
            if (!loc.matches("^[^:]+:\\d+:\\d+$")) throw ApiException.validation("元素位置格式不正确");
        }
        if (tasks.activeForApp(app.id()).isPresent()) throw ApiException.busy();
        if (app.currentVersionId() == null) throw ApiException.conflict("INVALID_PHASE", "应用还没有生成完成，暂时不能修改");
        VersionRow base = versions.find(app.currentVersionId()).orElseThrow();
        if (ctx != null) {
            String file = ctx.path("loc").asText().replaceFirst(":\\d+:\\d+$", "");
            if (!git.fileExists(app.id(), base.gitCommit(), file)) throw ApiException.validation("选中元素所在的文件在当前版本中不存在，请刷新后重新选择");
        }
        boolean handoff = body.path("handoff").asBoolean(false);
        String summary = body.path("summary").asText("").trim();
        ObjectNode input = Json.obj();
        input.put("content", content);
        if (handoff) {
            input.put("handoff", true);
            if (!summary.isEmpty()) input.put("displayTitle", summary);
        }
        if (ctx != null) input.set("elementContext", ctx);
        drafts.find(app.id())
                .filter(d -> Objects.equals(d.baseVersionId(), app.currentVersionId()))
                .ifPresent(d -> input.set("draftPatches", d.patches()));
        List<String> msgAssets = validAssets(ws, body.has("assetIds") && !body.get("assetIds").isNull()
                ? Json.M.convertValue(body.get("assetIds"), new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}) : null);
        List<String> msgSkills = skillRefs.validate(ws, body.get("skillAppIds"));
        if (body.hasNonNull("model")) {
            String model = body.path("model").asText();
            if (!Catalog.validModel(model)) throw ApiException.validation("不支持的模型：" + model);
            input.put("model", model);
        }
        String billing = com.tcl.csot.zhiye.service.llm.LlmRouter.normalizeBilling(
                body.hasNonNull("billingType") ? body.path("billingType").asText() : null);
        if (billing != null) input.put("modelBilling", billing);
        if (!msgAssets.isEmpty()) {
            mergeAppAssets(ws, app.id(), msgAssets);
            input.set("assetIds", Json.M.valueToTree(msgAssets));
        }
        if (!msgSkills.isEmpty()) input.set("skillAppIds", Json.M.valueToTree(msgSkills));
        // 用户发起全新修改时，收口上一轮已停止/失败的遗留检查点，始终从当前稳定版本干净开始（想接着做请点「继续」）
        taskService.discardPendingStoppedCheckpoints(app.id());
        TaskRow t = taskService.create(ws, app.id(), "modify", base.id(), input, idemKey, 1, null);
        // 助手 handoff 自动转入代码修改：用户的确认话语与助手说明均已落库，绝不把模型内部技术指令伪造成「用户消息」
        Map<String, Object> r = new LinkedHashMap<>();
        if (handoff) {
            r.put("message", null);
        } else {
            var msg = messages.insert(app.id(), "user", content, ctx, t.id(), "pending", msgAssets.isEmpty() ? null : msgAssets,
                    msgSkills.isEmpty() ? null : msgSkills);
            if (memories != null) memories.learnFromPrompt(ws, content);
            r.put("message", views.message(msg));
        }
        apps.touch(app.id());
        r.put("task", views.task(t));
        return r;
    }

    /**
     * 工作台单入口主控模型自主拉起代码修改任务（由 AskService.start_modify 在服务端内部直接调用）：
     * 用户的真实消息已由 AskController 落库，这里绝不伪造新的 user 气泡，直接携带完整附件、技能、模型配置与简洁摘要启动 modify 任务。
     */
    public Map<String, Object> startAutonomousModify(String ws, String appId,
                                                     String instruction, String summary, String rawUserContent,
                                                     List<String> assetIds, List<String> skillAppIds,
                                                     String modelRef, String billingType) {
        return startAutonomousModify(ws, appId, instruction, summary, rawUserContent, assetIds, skillAppIds, modelRef, billingType, null);
    }

    public Map<String, Object> startAutonomousModify(String ws, String appId,
                                                     String instruction, String summary, String rawUserContent,
                                                     List<String> assetIds, List<String> skillAppIds,
                                                     String modelRef, String billingType, String userMessageId) {
        AppRow app = require(ws, appId);
        String clean = instruction == null ? "" : instruction.trim();
        if (clean.isEmpty()) throw ApiException.validation("修改指令不能为空");
        if (clean.length() > 12000) clean = clean.substring(0, 12000);
        if (tasks.activeForApp(app.id()).isPresent()) throw ApiException.busy();
        if (app.currentVersionId() == null) throw ApiException.conflict("INVALID_PHASE", "应用还没有生成完成，暂时不能修改");
        VersionRow base = versions.find(app.currentVersionId()).orElseThrow();
        ObjectNode input = Json.obj();
        String finalInstruction = appendEcosystemBlockIfMissing(clean, rawUserContent);
        input.put("content", finalInstruction);
        if (rawUserContent != null && !rawUserContent.isBlank()) {
            input.put("rawUserContent", rawUserContent.trim());
        }
        input.put("handoff", true);
        String display = summary == null ? "" : summary.trim();
        if (display.isEmpty() && rawUserContent != null) {
            display = com.tcl.csot.zhiye.service.conversation.ConversationService.stripEcosystemBlock(rawUserContent).trim();
        }
        if (!display.isEmpty()) input.put("displayTitle", display);
        drafts.find(app.id())
                .filter(d -> Objects.equals(d.baseVersionId(), app.currentVersionId()))
                .ifPresent(d -> input.set("draftPatches", d.patches()));
        List<String> msgAssets = validAssets(ws, assetIds);
        if (!msgAssets.isEmpty()) {
            mergeAppAssets(ws, app.id(), msgAssets);
        }
        // 多轮对话中用户在更早轮次上传过 ZIP/图片/文档，但本轮仅说「按刚才的文件改」：
        // 自动将应用素材库中尚未落盘到项目素材目录（public/assets/、assets/、references/assets/）的附件一并交给本次修改任务，绝不重复重传已落盘文件
        LinkedHashSet<String> effectiveAssets = new LinkedHashSet<>(msgAssets);
        AppRow freshApp = apps.find(ws, app.id()).orElse(app);
        if (freshApp.assetIds() != null && !freshApp.assetIds().isEmpty()) {
            java.util.Set<String> existingAssetNames = new java.util.HashSet<>();
            try {
                for (var f : git.listFiles(app.id(), base.gitCommit())) {
                    String assetRel = extractRepoAssetName(f.path());
                    if (assetRel != null) existingAssetNames.add(assetRel);
                }
            } catch (Exception ignored) { }
            for (String aid : freshApp.assetIds()) {
                if (aid == null || aid.isBlank() || effectiveAssets.contains(aid)) continue;
                String fname = jdbc.sql("select name from asset where id = ? and workspace_id = ?")
                        .params(aid, ws).query(String.class).optional().orElse(null);
                if (fname == null) continue;
                if (!isAssetAlreadyInRepo(existingAssetNames, fname)) {
                    effectiveAssets.add(aid);
                }
            }
        }
        List<String> requestedSkills = skillAppIds == null ? List.of() : skillAppIds;
        if (requestedSkills.isEmpty()) {
            // 若用户上一轮工作台问答刚挂载了技能讨论方案、本轮回复「按这个改」，自动继承上一轮纯对话消息的技能
            requestedSkills = recentDiscussionSkills(app.id());
        }
        List<String> msgSkills = requestedSkills.isEmpty() ? List.of()
                : skillRefs.validate(ws, Json.M.valueToTree(requestedSkills));
        if (modelRef != null && !modelRef.isBlank() && Catalog.validModel(modelRef)) {
            input.put("model", modelRef);
        }
        String billing = com.tcl.csot.zhiye.service.llm.LlmRouter.normalizeBilling(billingType);
        if (billing != null) input.put("modelBilling", billing);
        if (!effectiveAssets.isEmpty()) input.set("assetIds", Json.M.valueToTree(List.copyOf(effectiveAssets)));
        if (!msgSkills.isEmpty()) input.set("skillAppIds", Json.M.valueToTree(msgSkills));
        taskService.discardPendingStoppedCheckpoints(app.id());
        TaskRow t = taskService.create(ws, app.id(), "modify", base.id(), input, null, 1, null);
        if (userMessageId != null && !userMessageId.isBlank()) {
            messages.attachTask(userMessageId, t.id(), "pending");
        } else if (memories != null && rawUserContent != null && !rawUserContent.isBlank()) {
            // 通过 AskService 触发时已在 baseMessages 调用过 learnFromPrompt；仅直接调用方在此补记（且剥离生态块）
            String stripped = com.tcl.csot.zhiye.service.conversation.ConversationService.stripEcosystemBlock(rawUserContent);
            memories.learnFromPrompt(ws, stripped.isEmpty() ? rawUserContent : stripped);
        }
        apps.touch(app.id());
        return views.task(t);
    }

    /** 兼容前端传入的「【已选企业生态能力」与历史「【已选生态能力」标记，防止主控改写指令时丢弃已选生态能力块 */
    static String appendEcosystemBlockIfMissing(String clean, String rawUserContent) {
        if (rawUserContent == null || rawUserContent.isBlank()) return clean;
        if (clean.contains("【已选企业生态能力") || clean.contains("【已选生态能力")) return clean;
        int idx = rawUserContent.indexOf("【已选企业生态能力");
        if (idx < 0) idx = rawUserContent.indexOf("【已选生态能力");
        if (idx < 0) return clean;
        return clean + "\n\n" + rawUserContent.substring(idx).trim();
    }

    static String extractRepoAssetName(String path) {
        if (path == null) return null;
        for (String prefix : List.of("public/assets/", "assets/", "references/assets/")) {
            if (path.startsWith(prefix)) return path.substring(prefix.length());
        }
        return null;
    }

    static boolean isAssetAlreadyInRepo(java.util.Set<String> existingAssetNames, String fname) {
        if (existingAssetNames == null || existingAssetNames.isEmpty() || fname == null || fname.isBlank()) return false;
        String executorSafe = com.tcl.csot.zhiye.service.task.TaskExecutor.safeName(fname);
        String legacySafe = fname.replaceAll("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]", "_");
        return existingAssetNames.contains(fname)
                || existingAssetNames.contains(executorSafe)
                || existingAssetNames.contains(legacySafe);
    }

    /** 素材必须属于当前工作空间 */
    List<String> validAssets(String ws, List<String> ids) {
        List<String> out = new ArrayList<>();
        if (ids == null) return out;
        if (ids.size() > 20) throw ApiException.validation("一次最多附带 20 个素材");
        for (String a : ids) {
            boolean ok = a != null && jdbc.sql("select count(*) from asset where id = ? and workspace_id = ?").params(a, ws).query(Long.class).single() > 0;
            if (!ok) throw ApiException.validation("素材不存在或不属于当前工作空间");
            if (!out.contains(a)) out.add(a);
        }
        return out;
    }

    public List<Map<String, Object>> messages(String ws, String id) {
        AppRow app = require(ws, id);
        return messages.list(app.id()).stream().map(views::message).toList();
    }

    /**
     * 工作台「文件」页签数据：汇总该应用全生命周期中上传的所有附件（创建时、工作台每轮对话、来源会话）
     * 以及来源会话中 AI 生成的文档文件（不含源码，支持预览与下载）。
     */
    public Map<String, Object> files(String ws, String id) {
        AppRow app = require(ws, id);
        LinkedHashSet<String> assetIds = new LinkedHashSet<>();
        // 1. 工作台每轮对话上传的附件（新到旧）
        List<String> msgAssetJsonList = jdbc.sql(
                        "select asset_ids::text from message where app_id = ? and asset_ids is not null order by created_at desc")
                .param(app.id()).query(String.class).list();
        for (String raw : msgAssetJsonList) collectAssetIds(raw, assetIds);
        // 2. 应用创建时附带的素材
        if (app.assetIds() != null) {
            for (String aid : app.assetIds()) if (aid != null && !aid.isBlank()) assetIds.add(aid);
        }
        // 3. 来源会话中的上传附件与 AI 生成文档
        String convId = jdbc.sql("select conversation_id from app_conversation where app_id = ?")
                .param(app.id()).query(String.class).optional().orElse(null);
        List<Map<String, Object>> chatFiles = new ArrayList<>();
        if (convId != null && !convId.isBlank()) {
            List<String> convAssetJsonList = jdbc.sql(
                            "select asset_ids::text from conversation_message where conversation_id = ? and asset_ids is not null order by created_at desc")
                    .param(convId).query(String.class).list();
            for (String raw : convAssetJsonList) collectAssetIds(raw, assetIds);
            if (conversationFiles != null) {
                for (Map<String, Object> cf : conversationFiles.list(convId)) {
                    Map<String, Object> item = new LinkedHashMap<>(cf);
                    item.put("conversationId", convId);
                    chatFiles.add(item);
                }
            }
        }
        List<Map<String, Object>> uploaded = new ArrayList<>();
        for (String aid : assetIds) {
            jdbc.sql("select * from asset where id = ? and workspace_id = ?").params(aid, ws)
                    .query((rs, i) -> {
                        Map<String, Object> m = views.asset(rs);
                        m.put("downloadUrl", "/api/assets/" + rs.getString("id") + "/content?download=1");
                        return m;
                    }).optional().ifPresent(uploaded::add);
        }
        uploaded.sort(Comparator.comparing((Map<String, Object> m) -> String.valueOf(m.getOrDefault("createdAt", ""))).reversed());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("uploaded", uploaded);
        out.put("chatFiles", chatFiles);
        return out;
    }

    private static void collectAssetIds(String rawJson, Set<String> out) {
        if (rawJson == null || rawJson.isBlank()) return;
        try {
            JsonNode arr = Json.M.readTree(rawJson);
            if (arr != null && arr.isArray()) {
                for (JsonNode n : arr) {
                    if (n.isTextual() && !n.asText().isBlank()) out.add(n.asText());
                }
            }
        } catch (Exception ignored) { }
    }

    public List<Map<String, Object>> tasks(String ws, String id, boolean active) {
        AppRow app = require(ws, id);
        return tasks.listByApp(app.id(), active).stream().map(views::task).toList();
    }

    // ---------- 草稿 ----------
    public Map<String, Object> draft(String ws, String id) {
        AppRow app = require(ws, id);
        return drafts.find(app.id()).map(views::draft).orElse(null);
    }

    public Map<String, Object> putDraft(String ws, String id, JsonNode body) {
        AppRow app = require(ws, id);
        // 修改一律串行：AI 任务进行中不接受手动修改，避免补丁落在过期的位置上或被悄悄丢掉
        if (tasks.activeForApp(app.id()).isPresent()) throw ApiException.busy();
        String base = body.path("baseVersionId").asText(null);
        if (base == null || !base.equals(app.currentVersionId()))
            throw ApiException.conflict("VERSION_MISMATCH", "编辑的基线不是当前版本，请刷新后重新编辑");
        if (app.isSkill()) throw skillNoVisual();
        if (!app.visualEditable()) throw ApiException.validation("这个应用不支持可视化编辑");
        JsonNode patches = body.path("patches");
        if (!patches.isArray()) throw ApiException.validation("patches 必须是数组");
        if (patches.size() > 500) throw ApiException.validation("修改太多，请先保存一次");
        for (JsonNode p : patches) {
            if (!p.path("loc").asText("").matches("^[^:]+:\\d+:\\d+$")) throw ApiException.validation("修改中的元素位置格式不正确");
            // 列表项（.map() 渲染）的单项修改：index = 同一 loc 的第几个元素，match = 该项的文字，用于 runner 定位
            if (p.has("index") && !p.get("index").isNull()
                    && (!p.get("index").isIntegralNumber() || p.get("index").asLong() < 0 || p.get("index").asLong() > 100000))
                throw ApiException.validation("修改中的 index 必须是不小于 0 的整数");
            if (p.has("match") && !p.get("match").isNull()
                    && (!p.get("match").isTextual() || p.get("match").asText().length() > 200))
                throw ApiException.validation("修改中的 match 必须是不超过 200 字的文字");
            if (p.has("href") && !p.path("href").asText().matches("(?i)^(https?://|mailto:|tel:|#|/).*"))
                throw ApiException.validation("请输入网址或页面锚点");
            JsonNode st = p.path("styles");
            if (st.isObject()) st.fields().forEachRemaining(e -> {
                String v = e.getValue().asText();
                if (v.length() > 120 || v.matches("(?i).*(url\\(|expression|javascript:).*")) throw ApiException.validation("样式值不合法");
            });
        }
        drafts.upsert(app.id(), base, patches);
        apps.touch(app.id());
        return views.draft(drafts.find(app.id()).orElseThrow());
    }

    public void deleteDraft(String ws, String id) {
        AppRow app = require(ws, id);
        if (tasks.activeForApp(app.id()).isPresent()) throw ApiException.busy();
        drafts.delete(app.id());
    }

    public Map<String, Object> commitDraft(String ws, String id, JsonNode body, String idemKey) {
        Optional<TaskRow> dup = taskService.byIdem(ws, idemKey);
        if (dup.isPresent()) return views.task(dup.get());
        AppRow app = require(ws, id);
        if (app.isSkill()) throw skillNoVisual();
        if (tasks.activeForApp(app.id()).isPresent()) throw ApiException.busy();
        var d = drafts.find(app.id()).orElseThrow(() -> ApiException.validation("没有需要保存的可视化编辑"));
        if (!d.baseVersionId().equals(app.currentVersionId()))
            throw ApiException.conflict("VERSION_MISMATCH", "草稿的基线不是当前版本，请放弃后重新编辑");
        if (!d.patches().isArray() || d.patches().isEmpty()) {
            drafts.delete(app.id());
            throw ApiException.validation("没有需要保存的可视化编辑");
        }
        ObjectNode input = Json.obj();
        input.set("patches", d.patches());
        String title = body == null ? null : body.path("title").asText(null);
        if (title != null && !title.isBlank()) input.put("title", title.length() > 40 ? title.substring(0, 40) : title);
        TaskRow t = taskService.create(ws, app.id(), "visual_save", d.baseVersionId(), input, idemKey, 1, null);
        return views.task(t);
    }

    // ---------- 代码编辑 ----------
    public Map<String, Object> saveCode(String ws, String id, JsonNode body, String idemKey) {
        Optional<TaskRow> dup = taskService.byIdem(ws, idemKey);
        if (dup.isPresent()) return views.task(dup.get());
        AppRow app = require(ws, id);
        JsonNode files = body == null ? null : body.get("files");
        if (files == null || !files.isArray() || files.isEmpty()) throw ApiException.validation("没有要保存的文件");
        if (files.size() > 50) throw ApiException.validation("一次最多保存 50 个文件");
        Set<String> seen = new HashSet<>();
        com.fasterxml.jackson.databind.node.ArrayNode clean = Json.M.createArrayNode();
        for (JsonNode f : files) {
            String path = validCodePath(f.path("path").asText(""));
            if (!seen.add(path)) throw ApiException.validation("文件「" + path + "」重复出现");
            boolean del = f.path("delete").asBoolean(false);
            ObjectNode n = clean.addObject().put("path", path);
            if (del) { n.put("delete", true); continue; }
            JsonNode content = f.get("content");
            if (content == null || !content.isTextual()) throw ApiException.validation("文件「" + path + "」缺少内容");
            String text = content.asText();
            if (text.indexOf('\0') >= 0) throw ApiException.validation("文件「" + path + "」不是文本文件");
            if (text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > (1 << 20)) throw ApiException.validation("文件「" + path + "」超过 1 MB");
            n.put("content", text);
        }
        if (tasks.activeForApp(app.id()).isPresent()) throw ApiException.busy();
        String base = body.path("baseVersionId").asText("");
        if (app.currentVersionId() == null || !app.currentVersionId().equals(base))
            throw ApiException.conflict("VERSION_MISMATCH", "代码的基线不是当前版本，请刷新后重新编辑");
        if (drafts.exists(app.id())) throw ApiException.draftPending();
        ObjectNode input = Json.obj();
        input.set("files", clean);
        TaskRow t = taskService.create(ws, app.id(), "code_save", base, input, idemKey, 1, null);
        return views.task(t);
    }

    public static String validCodePath(String raw) {
        String p = raw.trim();
        if (p.isEmpty()) throw ApiException.validation("文件路径不能为空");
        if (p.contains("\\")) throw ApiException.validation("文件路径不能包含反斜杠：" + p);
        if (p.startsWith("/") || p.matches("^[A-Za-z]:.*")) throw ApiException.validation("只能使用相对路径：" + p);
        if (p.length() > 300 || p.indexOf('\0') >= 0) throw ApiException.validation("文件路径不合法：" + p);
        String[] parts = p.split("/");
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) throw ApiException.validation("文件路径不合法：" + p);
        }
        if (Set.of(".git", "node_modules", ".zhiye").contains(parts[0])) throw ApiException.validation("不能修改 " + parts[0] + "/ 下的文件");
        return p;
    }

    // ---------- 发布 ----------
    public Map<String, Object> publish(String ws, String id, String versionId) {
        if (props != null && props.publish().reviewRequired()) {
            throw new ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "PUBLISH_REVIEW_REQUIRED",
                    "正式发布需填写《Vibe Coding 应用登记表》并经管理员审核通过后方可上线");
        }
        return publishApproved(ws, id, versionId);
    }

    /** 审核通过后（或未开启发布审核门禁时）执行正式发布上线。 */
    public Map<String, Object> publishApproved(String ws, String id, String versionId) {
        return publishApproved(ws, id, versionId, null, null, "publish", null, null);
    }

    public Map<String, Object> publishApproved(String ws, String id, String versionId,
                                               com.tcl.csot.zhiye.service.cloud.AccessService.Access accessOverride,
                                               Map<String, JsonNode> policyOverrides,
                                               String source, String actor, String note) {
        return publishApproved(ws, id, versionId, accessOverride, policyOverrides, source, actor, note, false);
    }

    public Map<String, Object> publishApproved(String ws, String id, String versionId,
                                               com.tcl.csot.zhiye.service.cloud.AccessService.Access accessOverride,
                                               Map<String, JsonNode> policyOverrides,
                                               String source, String actor, String note, boolean explicitEmptySchema) {
        return publishApprovedWithMetadataCallback(
                ws, id, versionId, accessOverride, policyOverrides, source, actor, note, explicitEmptySchema, null);
    }

    /**
     * 正式发布上线（可选在同一元数据提交事务内执行附加回调，例如审批单置 approved 与写审计日志）：
     * - 对全栈单体服务，运行态 deploy 在数据库元数据提交事务之外执行；
     * - 若 deploy 后、DB 元数据提交前或事务提交过程中发生任何 RuntimeException/Error，在事务已回滚后立即
     *   将线上运行服务切回原已发布版本（或首次发布无旧版时直接停止孤儿实例），确保运行态与 DB 元数据 100% 一致。
     */
    public Map<String, Object> publishApprovedWithMetadataCallback(
            String ws, String id, String versionId,
            com.tcl.csot.zhiye.service.cloud.AccessService.Access accessOverride,
            Map<String, JsonNode> policyOverrides,
            String source, String actor, String note, boolean explicitEmptySchema,
            java.util.function.Consumer<VersionService.PublishOutcome> inSameMetadataTx) {
        AppRow pre = require(ws, id);
        String opLabel = "approve".equals(source) ? "审批发布上线" : "promote".equals(source) ? "预览零重建晋升上线" : "发布上线";
        return withPublishLifecycleLock(pre.id(), opLabel, () -> {
            AppRow app = require(ws, id);
            if (app.isSkill()) throw skillNotPublishable();
            if (app.isScript()) throw scriptNotPublishable();
            if (tasks.activeForApp(app.id()).isPresent()) throw ApiException.busy();
            if (drafts.exists(app.id())) throw ApiException.draftPending();
            String vid = versionId == null || versionId.isBlank() ? app.currentVersionId() : versionId;
            if (vid == null) throw ApiException.conflict("INVALID_PHASE", "请先完成生成再发布");
            VersionRow v = versions.find(vid).filter(x -> x.appId().equals(app.id())).orElseThrow(() -> ApiException.notFound("版本"));
            var acc = accessOverride != null ? accessOverride : accessService.get(app.id());
            List<String> sourcesNeedLogin = acc.needsLogin() ? List.of() : accessService.sourcesNeedingLogin(app.id());
            if (!sourcesNeedLogin.isEmpty())
                throw ApiException.conflict("ACCESS_MISMATCH", "数据源 " + String.join("、", sourcesNeedLogin)
                        + " 按当前登录员工身份鉴权，但应用现在是「内网公开」。请在发布设置里改成「员工登录」或「指定人员」");
            firePublishLifecycleHook("publish:after_lock");
            if (app.isService()) {
                if (monolithService == null) throw ApiException.conflict("SERVICE_DISABLED", "当前环境未启用单体后端托管服务");
                String prevPubVid = app.publishedVersionId();
                try {
                    monolithService.publishDeploy(app, v);
                } catch (ApiException e) {
                    throw e;
                } catch (Exception e) {
                    throw new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "DEPLOY_FAILED", "单体服务部署失败：" + e.getMessage());
                }
                VersionService.PublishOutcome outcome;
                try {
                    firePublishLifecycleHook("publish:after_deploy_before_db");
                    outcome = executeInTx(() -> {
                        VersionService.PublishOutcome res = versionService.publishInternal(
                                app.id(), v.id(), acc, policyOverrides, source, actor, note, explicitEmptySchema);
                        if (inSameMetadataTx != null) {
                            inSameMetadataTx.accept(res);
                        }
                        return res;
                    });
                } catch (RuntimeException | Error ex) {
                    if (prevPubVid == null || prevPubVid.isBlank()) {
                        monolithService.bestEffortStopOrphanLiveDeploy(app);
                    } else if (!prevPubVid.equals(v.id())) {
                        monolithService.bestEffortRevertLiveDeploy(app, prevPubVid);
                    }
                    throw ex;
                }
                firePublishLifecycleHook("publish:after_db");
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("siteUrl", views.siteUrl(app.slug()));
                out.put("versionId", v.id());
                out.put("versionNumber", v.number());
                out.put("releaseSnapshotId", outcome.releaseSnapshotId());
                out.put("autoBackup", outcome.autoBackup() == null ? null : outcome.autoBackup().toMap());
                return out;
            }
            if (versions.build(v.buildId()).isEmpty()) throw ApiException.conflict("BUILD_MISSING", "这个版本没有可用的构建产物");
            // 20.4.3：表的权限需要知道「是谁」，但应用是内网公开（谁都能打开、没人登录）——发布出去就会全部报错，先拦下
            List<String> needLogin = acc.needsLogin() || explicitEmptySchema ? List.of()
                    : accessService.tablesNeedingLoginForVersion(app.id(), v.id(), policyOverrides);
            if (!needLogin.isEmpty())
                throw ApiException.conflict("ACCESS_MISMATCH", "数据表 " + String.join("、", needLogin)
                        + " 的权限需要知道是谁在用，但应用现在是「内网公开」。请在发布设置里改成「员工登录」，或在数据控制台把这些表改成「所有人可看可改」/「免登录可提交」");
            if (!explicitEmptySchema && cloudService != null && cloudService.isOn(app.id())) {
                List<Map<String, Object>> incompat = cloudService.checkSchemaTypeCompatibility(app.id(), v.id());
                if (!incompat.isEmpty()) {
                    throw com.tcl.csot.zhiye.service.cloud.CloudService.schemaTypeIncompatibleException(v.number(), incompat);
                }
            }
            firePublishLifecycleHook("publish:after_deploy_before_db");
            var outcome = executeInTx(() -> {
                var res = versionService.publishInternal(
                        app.id(), v.id(), acc, policyOverrides, source, actor, note, explicitEmptySchema);
                if (inSameMetadataTx != null) {
                    inSameMetadataTx.accept(res);
                }
                return res;
            });
            firePublishLifecycleHook("publish:after_db");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("siteUrl", views.siteUrl(app.slug()));
            out.put("versionId", v.id());
            out.put("versionNumber", v.number());
            out.put("releaseSnapshotId", outcome.releaseSnapshotId());
            out.put("autoBackup", outcome.autoBackup() == null ? null : outcome.autoBackup().toMap());
            return out;
        });
    }

    /** 预览本次发布与当前线上的版本、权限、表结构、数据影响和验证结果差异 */
    public Map<String, Object> releasePreview(String ws, String id, String versionId) {
        AppRow app = require(ws, id);
        String vid = versionId == null || versionId.isBlank() ? app.currentVersionId() : versionId;
        if (vid == null) throw ApiException.conflict("INVALID_PHASE", "还没有可发布的版本");
        VersionRow v = versions.find(vid).filter(x -> x.appId().equals(app.id())).orElseThrow(() -> ApiException.notFound("版本"));
        if (releaseSnapshots == null) return Map.of("versionId", v.id(), "versionNumber", v.number());
        return releaseSnapshots.buildReleaseManifest(app, v, accessService.get(app.id()));
    }

    /** 「将线上切回旧版」执行前预览：明确展示将恢复的页面/权限快照以及已有业务数据的处理方式 */
    public Map<String, Object> rollbackLivePreview(String ws, String id, String targetVersionId) {
        AppRow app = require(ws, id);
        if (app.publishedVersionId() == null) {
            throw ApiException.conflict("NOT_PUBLISHED", "应用尚未发布上线，无需切换线上版本");
        }
        VersionRow currentLive = versions.find(app.publishedVersionId()).orElseThrow(() -> ApiException.notFound("线上版本"));
        VersionRow target = versions.find(targetVersionId).filter(x -> x.appId().equals(app.id()))
                .orElseThrow(() -> ApiException.notFound("目标版本"));
        boolean runtimeDrifted = app.isService() && monolithService != null
                && monolithService.find(app.id())
                .map(sr -> sr.runningVersionId() != null && !target.id().equals(sr.runningVersionId()))
                .orElse(false);
        if (target.id().equals(app.publishedVersionId()) && !runtimeDrifted) {
            throw ApiException.conflict("ALREADY_PUBLISHED", "线上当前已经是 V" + target.number());
        }
        boolean wasPublished = releaseSnapshots != null && releaseSnapshots.previouslyPublishedVersionIds(app.id()).contains(target.id());
        var targetSnapOpt = releaseSnapshots == null ? Optional.<ReleaseSnapshotService.ReleaseSnapshot>empty()
                : releaseSnapshots.latestForVersion(app.id(), target.id());
        var targetAccess = targetSnapOpt.map(ReleaseSnapshotService.ReleaseSnapshot::access)
                .orElseGet(() -> accessService.getPublished(app.id()));
        var targetSchema = targetSnapOpt.isPresent()
                ? new com.tcl.csot.zhiye.service.cloud.CloudService.PublishedSchemaSnapshot(
                targetSnapOpt.get().tableSchemas(), targetSnapOpt.get().tablePolicies())
                : (cloudService != null && cloudService.isOn(app.id())
                ? cloudService.inspectVersionSchemaSnapshot(app.id(), target.id())
                : com.tcl.csot.zhiye.service.cloud.CloudService.PublishedSchemaSnapshot.EMPTY);

        var liveAccess = accessService.getPublished(app.id());
        var liveSchema = (cloudService != null && cloudService.isOn(app.id()))
                ? cloudService.readPublishedSchemaSnapshot(app.id())
                : com.tcl.csot.zhiye.service.cloud.CloudService.PublishedSchemaSnapshot.EMPTY;
        Map<String, Long> rowCounts = (cloudService != null && cloudService.isOn(app.id()))
                ? cloudService.rowCounts(cloudService.forSite(app.id()))
                : Map.of();
        Map<String, Object> diff = releaseSnapshots == null ? Map.of()
                : releaseSnapshots.computeDiff(currentLive, liveAccess, liveSchema, target, targetAccess, targetSchema, rowCounts);
        long totalRows = rowCounts.values().stream().mapToLong(Long::longValue).sum();
        boolean reviewBlocked = props != null && props.publish().reviewRequired() && !wasPublished;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("appId", app.id());
        out.put("currentPublishedVersion", views.versionRef(currentLive));
        out.put("targetVersion", views.versionRef(target));
        out.put("wasPublished", wasPublished);
        out.put("hasReleaseSnapshot", targetSnapOpt.isPresent());
        out.put("canRollbackDirect", !reviewBlocked);
        if (reviewBlocked) {
            out.put("blockedReason", "V" + target.number() + " 从未通过发布审核上线，不能跳过审批直接切回；请先恢复到编辑区并提交发布审核。");
        }
        out.put("restoredAccess", ReleaseSnapshotService.accessToMap(targetAccess));
        out.put("currentPublishedAccess", ReleaseSnapshotService.accessToMap(liveAccess));
        out.put("diff", diff);
        out.put("totalExistingRows", totalRows);
        out.put("rowCounts", rowCounts);
        out.put("whatWillRestore", "将线上站点从 V" + currentLive.number() + " 切回 V" + target.number()
                + (targetSnapOpt.isPresent() ? "（同步恢复 V" + target.number() + " 上线时的访问范围、角色菜单与表权限快照）" : "（同步恢复 V" + target.number() + " 的表结构与权限声明）")
                + "；编辑区当前草稿保持不变。");
        boolean oversizeForAutoBackup = totalRows > 10_000L;
        String backupHint = (cloudService == null || !cloudService.isOn(app.id()))
                ? "当前未启用云数据库，无需备份业务数据。"
                : oversizeForAutoBackup
                ? "当前云表共 " + totalRows + " 条记录（超过 10,000 行自动快照上限），切回时自动备份会超限跳过，建议先按表导出 CSV 备份。"
                : "切回前系统会尝试自动备份一份当前数据（成功、超限跳过或失败均会明确展示）。";
        out.put("estimatedBackupStatus", (cloudService == null || !cloudService.isOn(app.id()))
                ? "not_applicable" : (oversizeForAutoBackup ? "may_skip_oversize" : "will_backup"));
        out.put("estimatedBackupMessage", backupHint);
        out.put("dataHandling", "已有 " + totalRows + " 条业务记录全部保留，不会被删除或覆盖；" + backupHint + " 若新版曾新增字段，已写入的数据继续安全保存在数据库中。");
        return out;
    }

    /** 「将线上切回旧版」：切换 published_version_id 与线上权限/表策略快照回指定历史版本，保留全部业务记录与当前草稿 */
    public Map<String, Object> rollbackLive(String ws, String id, String targetVersionId, String actor) {
        return rollbackLive(ws, id, targetVersionId, actor, null);
    }

    /** 统一线上切回实现：支持全栈应用传入优先复用的历史构建发布记录 ID（0 重建秒级切流），并受应用级发布互斥锁保护 */
    public Map<String, Object> rollbackLive(String ws, String id, String targetVersionId, String actor, String preferredServiceReleaseId) {
        AppRow pre = require(ws, id);
        return withPublishLifecycleLock(pre.id(), "线上切回旧版", () -> {
            AppRow app = require(ws, id);
            if (app.isSkill()) throw skillNotPublishable();
            if (app.isScript()) throw scriptNotPublishable();
            if (app.publishedVersionId() == null) {
                throw ApiException.conflict("NOT_PUBLISHED", "应用尚未发布上线，无需切换线上版本");
            }
            if (tasks.activeForApp(app.id()).isPresent()) throw ApiException.busy();
            VersionRow currentLive = versions.find(app.publishedVersionId()).orElseThrow(() -> ApiException.notFound("线上版本"));
            VersionRow target = versions.find(targetVersionId).filter(x -> x.appId().equals(app.id()))
                    .orElseThrow(() -> ApiException.notFound("目标版本"));
            boolean runtimeDrifted = app.isService() && monolithService != null
                    && monolithService.find(app.id())
                    .map(sr -> sr.runningVersionId() != null && !target.id().equals(sr.runningVersionId()))
                    .orElse(false);
            if (target.id().equals(app.publishedVersionId()) && !runtimeDrifted) {
                throw ApiException.conflict("ALREADY_PUBLISHED", "线上当前已经是 V" + target.number());
            }
            boolean wasPublished = releaseSnapshots != null && releaseSnapshots.previouslyPublishedVersionIds(app.id()).contains(target.id());
            if (props != null && props.publish().reviewRequired() && !wasPublished) {
                throw new ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "PUBLISH_REVIEW_REQUIRED",
                        "V" + target.number() + " 从未通过发布审核上线，不能跳过审批直接切回线上；请先恢复到编辑区再提交发布审核");
            }
            if (!app.isService() && versions.build(target.buildId()).isEmpty()) {
                throw ApiException.conflict("BUILD_MISSING", "V" + target.number() + " 没有可用的构建产物，无法切回线上");
            }
            var snapOpt = releaseSnapshots == null ? Optional.<ReleaseSnapshotService.ReleaseSnapshot>empty()
                    : releaseSnapshots.latestForVersion(app.id(), target.id());
            var restoredAccess = snapOpt.map(ReleaseSnapshotService.ReleaseSnapshot::access)
                    .orElseGet(() -> accessService.getPublished(app.id()));
            Map<String, JsonNode> restoredPolicies = snapOpt.map(ReleaseSnapshotService.ReleaseSnapshot::tablePolicies).orElse(null);

            firePublishLifecycleHook("rollback:after_lock");
            String prevLiveVid = app.publishedVersionId();
            String prevRunningVid = prevLiveVid;
            if (app.isService()) {
                if (monolithService == null) throw ApiException.conflict("SERVICE_DISABLED", "当前环境未启用单体后端托管服务");
                prevRunningVid = monolithService.find(app.id())
                        .map(com.tcl.csot.zhiye.service.runtime.MonolithServiceManager.ServiceRow::runningVersionId)
                        .filter(s -> s != null && !s.isBlank())
                        .orElse(currentLive.id());
                try {
                    monolithService.rollbackDeploy(app, target, preferredServiceReleaseId);
                } catch (ApiException e) {
                    throw e;
                } catch (Exception e) {
                    throw new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "DEPLOY_FAILED", "单体服务切回部署失败：" + e.getMessage());
                }
            }
            String note = "将线上从 V" + currentLive.number() + " 切回 V" + target.number();
            boolean explicitEmptySchema = snapOpt.isPresent() && snapOpt.get().tableSchemas().isEmpty();
            VersionService.PublishOutcome outcome;
            try {
                firePublishLifecycleHook("rollback:after_deploy_before_db");
                outcome = executeInTx(() -> {
                    var res = versionService.publishInternal(app.id(), target.id(), restoredAccess, restoredPolicies, "rollback", actor, note, explicitEmptySchema);
                    var bk = res.autoBackup();
                    String backupMsg = "";
                    if (bk != null) {
                        if ("succeeded".equals(bk.status())) {
                            backupMsg = " 切回前自动备份成功（快照 " + bk.snapshotId() + "，共 " + bk.totalRows() + " 条）。";
                        } else if ("skipped_oversize".equals(bk.status())) {
                            backupMsg = " ⚠️ 切回前自动备份已超限跳过（" + bk.reason() + "；" + bk.nextAction() + "）。";
                        } else if ("failed".equals(bk.status())) {
                            backupMsg = " ⚠️ 切回前自动备份失败（" + bk.reason() + "；" + bk.nextAction() + "）。";
                        }
                    }
                    messages.insert(app.id(), "system",
                            "已将线上站点从 V" + currentLive.number() + " 切回 V" + target.number()
                                    + "（已恢复 V" + target.number() + " 的线上页面与权限规则，已有业务记录与编辑区草稿均完整保留）。" + backupMsg,
                            null, null, "ok");
                    return res;
                });
            } catch (RuntimeException | Error ex) {
                if (app.isService() && monolithService != null) {
                    if (prevRunningVid == null || prevRunningVid.isBlank()) {
                        monolithService.bestEffortStopOrphanLiveDeploy(app);
                    } else if (!prevRunningVid.equals(target.id())) {
                        monolithService.bestEffortRevertLiveDeploy(app, prevRunningVid);
                    }
                }
                throw ex;
            }
            firePublishLifecycleHook("rollback:after_db");
            var backup = outcome.autoBackup();

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("siteUrl", views.siteUrl(app.slug()));
            out.put("previousPublishedVersionId", currentLive.id());
            out.put("previousPublishedVersionNumber", currentLive.number());
            out.put("publishedVersionId", target.id());
            out.put("publishedVersionNumber", target.number());
            out.put("restoredFromSnapshot", snapOpt.isPresent());
            out.put("releaseSnapshotId", outcome.releaseSnapshotId());
            out.put("autoBackup", backup == null ? null : backup.toMap());
            return out;
        });
    }

    public static ApiException skillNotPublishable() {
        return new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "SKILL_NOT_PUBLISHABLE", "技能不需要发布，可以下载技能包使用");
    }

    /** 脚本项目没有页面，不能发布成网站 */
    public static ApiException scriptNotPublishable() {
        return new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "SCRIPT_NOT_PUBLISHABLE", "脚本项目没有页面，不能发布成网站，可以用「导出源码」下载");
    }

    static ApiException skillNoVisual() {
        return new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "SKILL_NOT_EDITABLE", "技能包没有页面，不支持可视化编辑，请在对话中描述修改");
    }

    public void unpublish(String ws, String id) {
        AppRow pre = require(ws, id);
        withPublishLifecycleLock(pre.id(), "下线站点", () -> {
            AppRow app = require(ws, id);
            String prevPubVid = app.publishedVersionId();
            firePublishLifecycleHook("unpublish:after_lock");
            boolean stoppedService = false;
            if (app.isService() && monolithService != null) {
                try {
                    monolithService.stop(ws, id);
                    stoppedService = true;
                } catch (Exception ignored) {}
            }
            try {
                firePublishLifecycleHook("unpublish:after_stop_before_db");
                executeInTx(() -> {
                    apps.lock(app.id());
                    jdbc.sql("update app set published_version_id = null, updated_at = now() where id = ?").param(app.id()).update();
                    jdbc.sql("update deployment set status = 'inactive' where app_id = ? and status = 'active'").param(app.id()).update();
                    return null;
                });
            } catch (RuntimeException | Error ex) {
                if (stoppedService && app.isService() && monolithService != null
                        && prevPubVid != null && !prevPubVid.isBlank()) {
                    monolithService.bestEffortRevertLiveDeploy(app, prevPubVid);
                }
                throw ex;
            }
            if (cloudService != null) {
                cloudService.invalidateMetaCache(app.id());
            }
            firePublishLifecycleHook("unpublish:after_db");
            return null;
        });
    }

    public List<Map<String, Object>> deployments(String ws, String id) {
        AppRow app = require(ws, id);
        return jdbc.sql("select * from deployment where app_id = ? order by created_at desc").param(app.id())
                .query((rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("versionId", rs.getString("version_id"));
                    m.put("status", rs.getString("status"));
                    m.put("url", rs.getString("url"));
                    m.put("createdAt", com.tcl.csot.zhiye.util.Db.iso(com.tcl.csot.zhiye.util.Db.ts(rs, "created_at")));
                    return m;
                }).list();
    }
}
