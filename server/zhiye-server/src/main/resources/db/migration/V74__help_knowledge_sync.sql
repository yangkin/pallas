-- V74: 同步 Pallas 帮助知识库（云数据库批量事务限流、Deno 云函数分级超时、本地/星Claw Skill 迁移路径、应用菜单与行级数据权限）
-- 保持既有 6 条 for_docs=true 核心条目顺序与所有测试断言兼容；所有 /help 链接采用标准 Markdown 链接且不含反引号包裹。

-- 1) 更新「平台资源与配额限制总览」（slug = 'limits'）：云数据库限流细节与 Deno 云函数分级超时
update help_knowledge
set content_md = replace(
        replace(
            content_md,
            '写入限流 **30 次/秒**；超限保留删除与清空自救',
            '写入限流 **30 次/秒**（单次 `transaction` 批量事务与 `insertMany` 仅计 1 次，云函数支持突发窗口）；超限保留删除与清空自救'
        ),
        '| Deno 云函数 | **单次超时 10 秒** | 无外网与本地文件读写，安全沙箱执行 |',
        '| Deno 云函数 | **默认 10 秒（外部 I/O 30 秒 / AI 90 秒）** | 调用 `ctx.source/bitable/feishu/org` 外部 I/O 自动放宽至 **30 秒**，调用 `ctx.ai` 自动放宽至 **90 秒**，无本地文件读写安全沙箱执行 |'
    ),
    keywords = case
        when position('突发窗口' in coalesce(keywords, '')) > 0 then keywords
        else coalesce(keywords, '') || ',30次/秒,transaction,insertMany,突发窗口,30秒,90秒,分级超时,ctx.ai,ctx.source'
    end,
    updated_by = 'system',
    updated_at = now()
where slug = 'limits';

-- 2) 更新「对话创造、云服务与能力边界」（slug = 'cloud'）：分级超时 + 菜单与行级数据权限
update help_knowledge
set content_md = replace(
        replace(
            content_md,
            '后端校验/聚合逻辑写进云函数（10 秒内）',
            '后端校验/聚合逻辑写进云函数（默认 10 秒；调用 `ctx.source/bitable/feishu/org` 外部 I/O 自动放宽至 30 秒，调用 `ctx.ai` 自动放宽至 90 秒）'
        ),
        'Excel/CSV 批量导入导出、6 种权限预设。',
        'Excel/CSV 批量导入导出、6 种权限预设，并在 `cloud/policies.json` 中支持 `menus` 菜单声明、`allowMenus` 成员菜单授权与 `own` 行级数据权限（「访问与登录」提供成员菜单矩阵配置）。'
    ),
    keywords = case
        when position('allowMenus' in coalesce(keywords, '')) > 0 then keywords
        else coalesce(keywords, '') || ',分级超时,30秒,90秒,menus,allowMenus,own,成员菜单矩阵,行级权限'
    end,
    updated_by = 'system',
    updated_at = now()
where slug = 'cloud';

-- 3) 更新「Pallas 完整使用手册」（slug = 'workflow'）：补充本地 / 星Claw Skill 迁移路径
update help_knowledge
set content_md = replace(
        content_md,
        '跳过计划直接生成，可一键发布至公司 **SkillHub** 共享 |',
        '跳过计划直接生成，可一键发布至公司 **SkillHub** 共享；本地或星Claw Skill 目前没有一键导入按钮，可选「开发 Skill」上传 `.md`/`.zip` 附件或脱敏后粘贴 `SKILL.md` 还原重构后再发布 |'
    ),
    keywords = case
        when position('星Claw' in coalesce(keywords, '')) > 0 then keywords
        else coalesce(keywords, '') || ',星Claw,本地Skill迁移,SKILL.md,SkillHub'
    end,
    updated_by = 'system',
    updated_at = now()
where slug = 'workflow';

-- 4) 幂等写入/同步运行期配额、云函数超时、Skill 迁移与菜单权限专项知识（for_docs=false, for_bot=true，专供 Pallas 帮助助手精准检索）
insert into help_knowledge (
    id, slug, category, title, short_title, badge, summary, content_md,
    keywords, ask_prompt, sort_order, for_docs, for_bot, enabled, updated_by
)
values (
    'hk_runtime_policy_skill_sync',
    'runtime-policy-skill-sync',
    'guide',
    '云数据库限流、云函数分级超时、Skill 迁移与应用菜单行级权限速查',
    '限流超时与权限',
    '更新',
    '汇总共享云数据库 30 次/秒批量事务限流口径、Deno 云函数 10s/30s/90s 分级超时、本地或星Claw Skill 迁移方式以及应用菜单与行级数据权限配置方法。',
    E'### 1. 共享云数据库写入限流（30 次/秒与批量优化）
- 详见 [平台资源与配额限制总览](/help/security/quotas-and-limits) 与 [共享云服务概览](/help/cloud/cloud-overview)。
- 共享云数据库写入限流为 **30 次/秒**，但单次 `transaction` 批量事务与 `insertMany` 批量写入均**仅计 1 次**请求；同时 Deno 云函数调用云表享有独立的**突发窗口**，批量同步或循环导入时应优先合并为 `insertMany` 或 `transaction` 避免触发限流。

### 2. Deno 云函数分级超时机制（10 秒 / 30 秒 / 90 秒）
- 详见 [Deno 云函数与应用内 AI](/help/cloud/cloud-functions-ai)。
- 云函数默认超时为 **10 秒**；当函数体内调用 `ctx.source`、`ctx.bitable`、`ctx.feishu`、`ctx.org` 等外部受控 I/O 时，平台自动将超时放宽至 **30 秒**；当函数调用 `ctx.ai` 模型推理时，自动放宽至 **90 秒**，满足复杂报表汇总与 AI 研判场景而无需额外配置。

### 3. 本地 / 星Claw Skill 迁移到 Pallas 与 SkillHub
- 详见 [技能使用与挂载](/help/skills/using-skills) 与 [发布到 SkillHub](/help/skills/skillhub-publish)。
- 目前没有面向本地或星Claw Skill 的一键导入按钮；如需将已有 Skill 迁移至 Pallas，可在左侧「创造」页选择 **「开发 Skill」**，直接上传 `.md` / `.zip` 附件，或将敏感凭据脱敏后粘贴 `SKILL.md` 内容，让 Pallas 按标准规范还原重构，确认无误后即可一键发布至公司 **SkillHub** 供团队复用。

### 4. 应用菜单级权限与行级数据隔离（menus + allowMenus + own）
- 详见 [六大表权限预设与状态流转](/help/cloud/cloud-policies) 与 [站点三级访问控制](/help/publish/site-access-control)。
- 在 `cloud/policies.json` 中，除了表级权限预设（如 `own` 仅看改本人数据、`own_admin_read` 本人看改且管理员看全员），还可声明 `menus` 菜单清单并为各业务表配置 `allowMenus`（将特定页面/菜单与数据访问范围绑定）。
- 站点开启「员工登录」或「指定人员」后，应用作者可在工作台 **「访问与登录」** 的 **成员菜单矩阵** 中按成员勾选可见菜单，服务端同时在菜单展示与云表查询双层强制校验，确保未授权成员既看不到对应菜单，也无法通过接口越权读取数据。',
    '30次/秒,写入限流,transaction,insertMany,突发窗口,Deno,云函数,分级超时,10秒,30秒,90秒,ctx.source,ctx.bitable,ctx.feishu,ctx.org,ctx.ai,星Claw,本地Skill,迁移,SKILL.md,SkillHub,menus,allowMenus,own,行级权限,成员菜单矩阵,访问与登录',
    '云函数超时时间是多少？怎么把星Claw的 Skill 迁移到 Pallas？怎么配置应用菜单和行级数据权限？',
    94,
    false,
    true,
    true,
    'system'
)
on conflict (slug) do update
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
