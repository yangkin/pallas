-- V60: 将生态级「应用 AI 助手」（含已有应用热开关、多数据源 BigDecimal 确定性聚合、Generative UI 与 Word/PDF 研报导出）同步注入 Pallas 助手知识库（help_knowledge）
-- 保持 for_docs=false, for_bot=true 专供 Pallas 帮助助手检索指引，不影响既有 6 条 for_docs=true 官方核心条目顺序与测试断言。

insert into help_knowledge (
    id, slug, category, title, short_title, badge, summary, content_md,
    keywords, ask_prompt, sort_order, for_docs, for_bot, enabled, updated_by
)
values (
    'hk_app_assistant_guide', 'app-assistant-guide', 'guide',
    '应用 AI 助手：生态单开关热启用、已有应用秒加、多源统计画图与 Word/PDF 研报', '应用 AI 助手', '新增',
    '零配置内置生态能力，无需为每个应用单独搭建；任意新旧应用一键热开启，按访客本人权限查云表与多 AGW 数据源，服务端 BigDecimal 精确聚合、交互式图表呈现并一键导出 Word/PDF 报告。',
    E'### 1. 什么是「应用 AI 助手」（零配置单开关，无需为每个应用重复搭建）
- 入口与详情文档：`[应用 AI 助手](/help/ecosystem/app-assistant)`、`[生态管理总览](/help/ecosystem/ecosystem-overview)`。
- 它是 Pallas 生态内置的应用级智能副驾驶，采用独立 Shadow DOM（`<pallas-app-assistant>`）零侵入注入到应用的预览页与已发布站点右下角（支持静态 HTML、React、Vue 与全栈服务四大形态；社区只读快照 `/t/{id}/` 严禁注入）。
- **无需为每个应用单独新建助手**：打开开关后，助手会自动读取当前应用的结构、云数据库表、已绑定的全部 AGW 数据源与实时页面上下文；仅当多个应用需要复用固定计算公式/话术时，才需要在「生态 → AI 助手」底部的折叠高级区创建业务口径模板。

### 2. 已有老应用如何加上 AI 助手？（零代码改动、无需重新生成）
1. **方式一（生态页批量热开关，最快捷）**：打开左侧 **「生态 → AI 助手」**，在 **「已有应用一键热开关」** 列表中找到你的已有应用，直接打开右侧开关即可；预览页与已发布站点秒级生效。可点旁边的「自定义配置」调整助手名称、欢迎语、专属业务口径、关联 MCP 知识库或指定报告推送飞书群。
2. **方式二（单应用工作台热开关）**：打开已有应用的工作台，点击底部输入框工具栏中的 **「生态」** 按钮，拨开顶部的 **「应用 AI 助手」** 开关，右侧预览立即刷新浮现悬浮球。
3. **新建应用默认开启**：在创造页或会话页点击「生态」开启「应用 AI 助手」开关（或从「生态 → AI 助手」点「带助手去创造应用」）。

### 3. 多数据源精确统计与访客级只读安全
- 支持同时跨云数据库表、已绑定的全部 AGW 企业数据源、飞书多维表格、授权 MCP 知识库以及当前页面上下文做综合分析（例如「统计今年的总效益并按厂区对比」）。
- **确定性服务端聚合**：大表与接口数据在服务端内存暂存为 `datasetId`，通过 `BigDecimal` 精确执行筛选、分组、SUM/AVG/COUNT/MIN/MAX/DISTINCT_COUNT、占比与环比计算，杜绝大模型心算误差。
- **严格访客级只读权限**：云表遵循 `CloudPolicy`，用户态 AGW 数据源严格以当前访客本人的华星 SSO 工号鉴权，工具集仅开放只读查询，绝不暴露写库或越权能力。

### 4. 7 类 Generative UI 视觉呈现与研报导出
- 支持悬浮球 / 440px 抽屉 / 820px 宽屏沉浸研报三态切换，绝不向终端用户输出原始 JSON：
  - **KPI 指标条**、**5 类交互式 SVG 图表**（柱状/折线/面积/环形/横向排行，带悬停 Tooltip、切表格视图与 2x PNG 下载）、**可排序检索数据表**（支持 Excel/CSV 导出）、**分级预警卡片**、**执行轨迹与数据溯源**、**页面感知开关**与**推荐追问胶囊**。
  - 对助手说「帮我做一份分析报告」即可输出结构化研报交付件，支持一键导出 **Word (`.docx`)**、**A4 打印 / PDF**、**Markdown**，以及经访客显式点击后**推送报告摘要卡片到飞书群**。
  - 开发者亦可通过 `window.zhiye.assistant.registerContext(provider)` 向助手注册自定义页面态，或用 `window.zhiye.assistant.open(prompt)` 主动唤起。',
    '应用 AI 助手,AI 助手,悬浮助手,生态开关,已有应用怎么加,老应用,多数据源统计,总效益,BigDecimal,确定性聚合,交互图表,SVG,PNG,Word,docx,PDF,研报,报告导出,飞书群卡片,registerContext',
    '怎么给已有应用加上应用 AI 助手？它支持多数据源统计和导出 Word 报告吗？',
    92, false, true, true, 'system'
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
