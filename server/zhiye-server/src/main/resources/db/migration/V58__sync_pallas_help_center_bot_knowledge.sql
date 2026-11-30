-- V58: 将全新 12 大分类 · 47 篇「Pallas 帮助中心（/help）」增量知识同步注入 Pallas 助手知识库（help_knowledge）
-- 单一事实来源：确保 Pallas AI 助手掌握最新帮助中心路径、自动化与飞书通知触发器、六大表权限预设、
-- 发布站点访客免开通白名单、预览模拟身份与异常一键修复、管理台八大模块及华星三大实战案例。
-- 保留既有 6 条 for_docs=true 官方核心条目顺序与断言兼容；新增条目设 for_docs=false, for_bot=true 专供 Pallas 助手检索与指引。

insert into help_knowledge (
    id, slug, category, title, short_title, badge, summary, content_md,
    keywords, ask_prompt, sort_order, for_docs, for_bot, enabled, updated_by
)
values (
    'hk_help_center_sync', 'help-center-sync', 'guide',
    'Pallas 帮助中心（/help）索引、自动化触发器、权限预设与平台治理全集', '帮助中心全集', '同步',
    '同步 12 大分类 47 篇帮助中心文档导航、共享云服务六大表权限预设、自动化与飞书通知触发器、站点访客免开白名单与平台治理能力。',
    E'### 1. 独立全屏「Pallas 帮助中心」（/help）
- 入口：点击左侧导航栏「帮助」即可进入全屏帮助中心（`/help`；在工作台内点击会在新标签页打开，不打断当前构建）。支持 `/` 或 `⌘K` 全文搜索、左侧 12 大分类可折叠目录树、右侧「本文目录」定位与 **「导出 PDF」**。
- 常用直达链接（回答长流程问题时可直接附给用户点击）：
  - 入门与模板：`[产品概览](/help/getting-started/overview)`、`[5 分钟上手](/help/getting-started/quickstart)`、`[全链路一图看懂](/help/getting-started/architecture-flow)`、`[角色与权限体系](/help/getting-started/roles-and-access)`、`[六大应用形态选型](/help/create/app-modes)`、`[华星场景模板库](/help/create/scene-templates)`、`[上传 Excel/CSV 做看板](/help/create/excel-dashboard)`
  - 工作台与微调：`[工作台五大核心面板](/help/workbench/workbench-overview)`、`[修改页面三板斧](/help/workbench/edit-modes)`、`[版本管理与按日期回滚](/help/workbench/versions-and-history)`、`[下载页面与导出源码](/help/workbench/code-and-export)`
  - 共享云服务：`[共享云服务概览](/help/cloud/cloud-overview)`、`[独立 PG 数据表](/help/cloud/cloud-database)`、`[六大表权限预设与状态流转](/help/cloud/cloud-policies)`、`[Deno 云函数与应用内 AI](/help/cloud/cloud-functions-ai)`、`[应用自动化与飞书通知触发器](/help/cloud/cloud-triggers)`
  - 全栈托管与导入：`[全栈容器托管](/help/hosting/monolith-hosting)`、`[闲置自动休眠](/help/hosting/scale-to-zero)`、`[持久化与 SSO 身份头](/help/hosting/persistence-and-sso)`、`[导入已有代码一键部署](/help/hosting/code-import-guide)`、`[外部 Agent 预检规范](/help/hosting/preflight-skill)`
  - 生态、技能与社区：`[飞书机器人与多维表格](/help/ecosystem/feishu-integration)`、`[AGW 接口数据源](/help/ecosystem/agw-datasources)`、`[团队知识库与 HTTP MCP](/help/ecosystem/knowledge-and-mcp)`、`[技能使用与挂载](/help/skills/using-skills)`、`[发布到 SkillHub](/help/skills/skillhub-publish)`、`[个人工作空间记忆](/help/skills/workspace-memory)`、`[发布审核](/help/publish/publish-and-review)`、`[站点三级访问控制](/help/publish/site-access-control)`、`[灵感社区](/help/publish/community-guide)`
  - 配额、治理与实战：`[平台资源与配额限制总览](/help/security/quotas-and-limits)`、`[多员工安全隔离](/help/security/multi-tenant-security)`、`[能力边界与替代方案](/help/security/capability-boundaries)`、`[平台管理台](/help/admin/admin-governance)`、`[数据看板与运行日志](/help/admin/dashboard-and-logs)`、`[K8s 内网部署参考](/help/admin/deployment-and-ops)`、`[实战 1：T11 良率飞书告警](/help/cases/case-yield-alert)`、`[实战 2：跨部门审批台账](/help/cases/case-approval-app)`、`[实战 3：CodeBuddy 全栈托管](/help/cases/case-codebuddy-import)`

### 2. 共享云服务六大表权限预设、状态机与预览调试
- `cloud/schema.sql` 采取只增不删安全演进（仅允许建表、加列、建索引），每张表自动维护 6 个系统字段：`id`、`created_by`、`created_by_name`、`created_at`、`updated_at`、`updated_by`。
- 六大表权限预设（在 `cloud/policies.json` 声明，由平台服务端接口层强制执行，防抓包越权）：
  - `shared`（默认）：所有人可看可改；
  - `admin_write`：所有人可看，仅应用管理员可改；
  - `own`：每人只看和改自己的记录；
  - `own_admin_read`：本人看改自己提交，应用管理员可看全员并管理（最适合报修工单、请假/物料审批、异常上报）；
  - `anon_submit`：免登录可提交，仅管理员查看（适合问卷、意见箱）；
  - `function_write`：所有人可看，仅 Deno 云函数可写（前端禁止直写，适合扣减库存与多表原子事务）。
- 支持字段规则 `fields`（`required`/`unique`/`min`/`max`/`enum`）与状态机 `transitions`（校验 `by: anyone / admin / owner / function`，新记录必须从起点状态开始）。
- 工作台预览增强：顶栏支持一键切换模拟身份（管理员 / 普通员工 / 未登录）验证权限；页面出现运行时报错时顶部自动弹出「运行异常检测条」，支持「一键让 Pallas 修复」。

### 3. 应用自动化与飞书通知触发器（云服务与全栈均支持）
- 在工作台「自动化 / 触发器」可零代码配置 4 类触发：
  - 定时触发（Cron）：内置「每天早上 09:00」「每个工作日 09:00」「每天傍晚 18:00」「每周一 09:30」「每小时整点」「每 5 分钟」等中文预设及自定义 5 段 Cron；
  - 数据表新增（`db_insert`）与数据表更新（`db_update`）（共享云服务专属）；
  - 入站 Webhook：自动签发带 HMAC 签名密钥的安全回调地址。
- 执行动作支持发送飞书交互卡片（选择已在「生态」页配置的飞书机器人/应用，正文支持 `{{event}}`/`{{table}}`/`{{payload}}` 动态模板）或回调 Deno 云函数，并保留最近执行成功/失败状态与耗时日志。

### 4. 发布站点访客免开通创作平台权限
- 同事打开你发布的「员工登录」站点时，全公司任意员工用华星 SSO 登录即可使用，**完全无需找管理员开通 Pallas 创作平台白名单**。
- 设为「指定人员」时，最多支持 500 人名单，由应用作者在「发布 / 访问与登录」自行添加工号即可，访客同样无需开通创作平台白名单；作者还可指定「应用管理员名单」赋予同事审批与全员查看权限。
- 站点登录采用 60 秒一次性码换取 `host-only` 会话 Cookie（7 天有效，跨站点严格隔离）。

### 5. 平台管理台（/admin）八大模块与监控日志
- 管理员菜单包含「看板（`/dashboard`）」「管理（`/admin`）」「日志（`/logs`）」。
- `/admin` 八大治理标签：发布审核、人员管理（登录白名单与管理员角色）、空间与交接（单应用转移与离职工作空间批量交接、个体配额调整）、站点权限与强行下线、运维与数据库扩容/限写、用户反馈处理闭环、回收站恢复与彻底清除、动态帮助知识库维护（保存后免发版秒级同步帮助中心与 Pallas 助手）。
- `/dashboard` 提供集群沙箱负载与运营趋势监控，服务端同步暴露 `GET /api/meta/metrics` 与 `GET /api/meta/metrics/prometheus` 指标接口；管理员敏感操作自动写入审计日志。',
    'Pallas,帮助中心,/help,导出PDF,自动化,触发器,Cron,Webhook,HMAC,db_insert,db_update,权限预设,shared,admin_write,own,own_admin_read,anon_submit,function_write,policies.json,状态流转,模拟身份,一键修复,免开通白名单,500人,平台管理,离职交接,Prometheus,实战案例',
    'Pallas 帮助中心在哪里？应用自动化触发器和六大表权限预设怎么用？',
    90, false, true, true, 'system'
)
on conflict (id) do update
set title = excluded.title,
    short_title = excluded.short_title,
    badge = excluded.badge,
    summary = excluded.summary,
    content_md = excluded.content_md,
    keywords = excluded.keywords,
    ask_prompt = excluded.ask_prompt,
    sort_order = excluded.sort_order,
    for_docs = excluded.for_docs,
    for_bot = excluded.for_bot,
    enabled = excluded.enabled,
    updated_by = excluded.updated_by,
    updated_at = now();
