-- V57: 将帮助文档与助手知识库（help_knowledge）中的「织页 / 织页 AI / 小织」统一更名为「Pallas」
-- 单一事实来源：同步生效于左侧「帮助文档」抽屉、管理台知识库维护面板以及 Pallas 助手 System Prompt。
-- 仅替换中文品牌称呼，绝不改动技术标识（window.zhiye.* / zhiye-deploy-preflight / ZHIYE_* / X-Zhiye-*）。

UPDATE help_knowledge
SET
  title = TRIM(REGEXP_REPLACE(
    REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(title,
      '问小织', '问 Pallas'),
      '小织帮助助手', 'Pallas 帮助助手'),
      '小织', 'Pallas'),
      '织页 AI', 'Pallas'),
      '织页AI', 'Pallas'),
      '织页', 'Pallas'),
    '[[:space:]]{2,}', ' ', 'g'
  )),
  short_title = TRIM(REGEXP_REPLACE(
    REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(short_title,
      '问小织', '问 Pallas'),
      '小织帮助助手', 'Pallas 帮助助手'),
      '小织', 'Pallas'),
      '织页 AI', 'Pallas'),
      '织页AI', 'Pallas'),
      '织页', 'Pallas'),
    '[[:space:]]{2,}', ' ', 'g'
  )),
  summary = TRIM(REGEXP_REPLACE(
    REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(summary,
      '问小织', '问 Pallas'),
      '小织帮助助手', 'Pallas 帮助助手'),
      '小织', 'Pallas'),
      '织页 AI', 'Pallas'),
      '织页AI', 'Pallas'),
      '织页', 'Pallas'),
    '[[:space:]]{2,}', ' ', 'g'
  )),
  content_md = REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(content_md,
      '「问小织」', '「问 Pallas」'),
      '问小织', '问 Pallas'),
      '小织帮助助手', 'Pallas 帮助助手'),
      '小织', 'Pallas'),
      '织页 AI', 'Pallas'),
      '织页AI', 'Pallas'),
      '织页', 'Pallas'),
  ask_prompt = TRIM(REGEXP_REPLACE(
    REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(ask_prompt,
      '问小织', '问 Pallas'),
      '小织帮助助手', 'Pallas 帮助助手'),
      '小织', 'Pallas'),
      '织页 AI', 'Pallas'),
      '织页AI', 'Pallas'),
      '织页', 'Pallas'),
    '[[:space:]]{2,}', ' ', 'g'
  )),
  keywords = CASE
    WHEN keywords IS NULL OR keywords = '' THEN 'Pallas'
    WHEN POSITION('Pallas' IN keywords) > 0 THEN REPLACE(REPLACE(keywords, '小织', 'Pallas'), '织页', 'Pallas')
    ELSE 'Pallas,' || REPLACE(REPLACE(keywords, '小织', 'Pallas'), '织页', 'Pallas')
  END,
  updated_at = now()
WHERE title ~ '织页|小织'
   OR short_title ~ '织页|小织'
   OR summary ~ '织页|小织'
   OR content_md ~ '织页|小织'
   OR ask_prompt ~ '织页|小织'
   OR keywords ~ '织页|小织'
   OR (id = 'hk_workflow' AND POSITION('Pallas' IN COALESCE(keywords, '')) = 0);
