-- V81: 同步帮助知识库中的共享云数据库单表行数上限（5 万行 → 100 万行）
UPDATE help_knowledge
   SET content_md = REPLACE(content_md, '5 万行每表', '100 万行每表'),
       updated_by = 'system',
       updated_at = now()
 WHERE id = 'hk_limits'
   AND content_md LIKE '%5 万行每表%';
