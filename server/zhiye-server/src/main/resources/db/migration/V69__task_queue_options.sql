-- 排队消息可选扩展参数（模型、计费模式、技能、附件、生态上下文），确保续跑时不丢失用户选择
alter table task_message_queue add column if not exists options_json jsonb;
