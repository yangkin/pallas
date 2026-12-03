-- 工作台对话消息（计划讨论与就绪阶段问答）持久化保存模型思考过程，回复完成后默认收起为可展开胶囊
ALTER TABLE message ADD COLUMN IF NOT EXISTS thinking TEXT;
