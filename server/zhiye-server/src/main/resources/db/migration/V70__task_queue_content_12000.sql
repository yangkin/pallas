-- 与 TaskQueueService / AppService 修改指令长度上限（12000 字）保持一致，避免带生态能力块或长纠偏消息切换为排队模式时触发 CHECK 约束 500
alter table task_message_queue drop constraint if exists task_message_queue_content_check;
alter table task_message_queue add constraint task_message_queue_content_check
    check (char_length(content) >= 1 and char_length(content) <= 12000);
