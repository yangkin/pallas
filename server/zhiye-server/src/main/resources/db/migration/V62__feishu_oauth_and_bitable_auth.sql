-- V62: 工作区级飞书个人授权（OAuth 2.0 Device Flow，优先引导复用星Claw已有飞书应用凭证，免全局应用、免回调域名、免给每张多维表格添加文档应用，并支持对话直读飞书云文档/知识库/电子表格）

CREATE TABLE IF NOT EXISTS workspace_feishu_oauth (
    workspace_id       TEXT PRIMARY KEY,
    brand              TEXT NOT NULL DEFAULT 'feishu',
    app_id             TEXT NOT NULL DEFAULT '',
    app_secret_enc     TEXT NOT NULL DEFAULT '',
    api_base           TEXT NOT NULL DEFAULT 'https://open.feishu.cn',
    accounts_base      TEXT NOT NULL DEFAULT 'https://accounts.feishu.cn',
    feishu_open_id     TEXT,
    feishu_union_id    TEXT,
    feishu_name        TEXT,
    feishu_avatar      TEXT,
    granted_scopes     TEXT,
    tokens_enc         TEXT NOT NULL DEFAULT '',
    access_expires_at  TIMESTAMPTZ,
    refresh_expires_at TIMESTAMPTZ,
    status             TEXT NOT NULL DEFAULT 'app_only',
    last_error         TEXT,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_workspace_feishu_oauth_status
    ON workspace_feishu_oauth (status, updated_at DESC);

-- 帮助机器人知识库同步（注意：面向用户的文档统一使用产品名 Pallas）
INSERT INTO help_knowledge (id, slug, category, title, short_title, badge, summary, content_md, keywords, ask_prompt, sort_order, for_docs, for_bot, enabled)
VALUES (
    'hk_feishu_personal_auth_guide',
    'feishu-personal-device-auth',
    'ecosystem',
    '飞书个人授权接入指南（复用星Claw应用，免给每张表加文档应用）',
    '飞书个人授权与直读文档',
    '推荐',
    '在五星AI岛星Claw页面复制自己已有飞书应用的 App ID 与 App Secret，完成一次 5 秒 Device Flow 个人授权（免全局应用、免配回调域名、不顶掉星Claw），即可在对话中直接粘贴飞书多维表格/云文档/知识库链接或按名称检索，并在生成应用时自动锁定具体表白名单通过 window.zhiye.bitable 安全读写。',
    '在 Pallas「生态管理 → 飞书与多维表格」顶部可开启工作区级「飞书个人授权」：\n1）复用星Claw现有应用（最推荐）：打开五星AI岛星Claw页面（或飞书开发者后台）复制你的飞书应用 App ID 与 App Secret 贴入 Pallas，点击「获取飞书授权链接」并在飞书页面点「同意授权」。无需配置任何回调域名（Redirect URL），也不会顶掉星Claw的登录状态，后台自动长期续期；并自动继承星Claw已开通的多维表格、知识库 Wiki、云文档 Docx、电子表格与云空间搜索权限。\n2）对话中免预配置直读：授权完成后，无需提前在生态页一张张登记连接器，直接在「创造」或「对话」页粘贴任意你有权限的 /base/、/wiki/、/docx/ 或 /sheets/ 链接，或者直接说文档名字让 AI 搜索，AI 即可直接读取内容并帮你搭建看板或应用。\n3）做成应用时的安全锁定与双身份回退：将多维表格做成网页应用时，系统会自动将该表固化为受控连接器白名单（运行态严格锁定只能访问绑定表，绝不越权暴露你的其他私人文档），普通网页无需开云服务即可通过 window.zhiye.bitable.{list, create, update} 调用。对于团队公用表，连接器也支持「应用身份（无需个人授权）」并可选开启「无权限时自动回退个人飞书授权」。',
    '飞书 个人授权 星Claw 五星AI岛 Device Flow 免添加文档应用 多维表格 云文档 docx 知识库 wiki 检索 探测数据表 window.zhiye.bitable 应用身份 自动回退',
    '怎么复用星Claw的飞书应用免添加文档应用读取我的多维表格和飞书文档？',
    85,
    false,
    true,
    true
)
ON CONFLICT (id) DO UPDATE SET
    title = EXCLUDED.title,
    short_title = EXCLUDED.short_title,
    badge = EXCLUDED.badge,
    summary = EXCLUDED.summary,
    content_md = EXCLUDED.content_md,
    keywords = EXCLUDED.keywords,
    ask_prompt = EXCLUDED.ask_prompt,
    sort_order = EXCLUDED.sort_order,
    for_docs = EXCLUDED.for_docs,
    for_bot = EXCLUDED.for_bot,
    enabled = EXCLUDED.enabled,
    updated_at = NOW();
