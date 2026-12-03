ALTER TABLE conversation_message
    ADD COLUMN IF NOT EXISTS skill_app_ids JSONB;
