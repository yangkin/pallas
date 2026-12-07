-- V73: 补齐热点查询性能索引（任务看板/租约回收/消息关联/日志清理与筛选/应用台账与回收站/数据源/限流清理/PV/部署/帮助反馈）
-- 注：model_usage 索引已在 V71 创建，此处不重复创建。

-- task 热点索引
create index if not exists idx_task_ws_created_desc
    on task (workspace_id, created_at desc);

create index if not exists idx_task_created_desc
    on task (created_at desc);

create index if not exists idx_task_ws_active_created
    on task (workspace_id, created_at)
    where status in ('QUEUED', 'PREPARING', 'RUNNING', 'VERIFYING', 'COMMITTING', 'CANCELLING');

create index if not exists idx_task_lease_active
    on task (lease_owner, lease_until)
    where status in ('PREPARING', 'RUNNING', 'VERIFYING', 'COMMITTING', 'CANCELLING');

-- message 热点索引
create index if not exists idx_message_task_id
    on message (task_id)
    where task_id is not null;

create index if not exists idx_message_created_at
    on message (created_at);

-- app_fn_log 热点索引
create index if not exists idx_app_fn_log_created_desc
    on app_fn_log (created_at desc);

-- platform_event_log 热点索引
create index if not exists idx_platform_event_log_ws_created_desc
    on platform_event_log (workspace_id, created_at desc)
    where workspace_id is not null;

create index if not exists idx_platform_event_log_err_created_desc
    on platform_event_log (created_at desc)
    where ok = false;

create index if not exists idx_platform_event_log_level_created_desc
    on platform_event_log (level, created_at desc);

-- app 热点索引
create index if not exists idx_app_active_updated_desc
    on app (updated_at desc)
    where deleted_at is null;

create index if not exists idx_app_deleted_at_desc
    on app (deleted_at desc)
    where deleted_at is not null;

create index if not exists idx_app_active_created_desc
    on app (created_at desc)
    where deleted_at is null;

create index if not exists idx_app_ws_published
    on app (workspace_id)
    where deleted_at is null and published_version_id is not null;

-- data_source_call 热点索引
create index if not exists idx_data_source_call_created_desc
    on data_source_call (created_at desc);

create index if not exists idx_data_source_call_app_created_desc
    on data_source_call (app_id, created_at desc);

-- rate_limit_hit 清理索引
create index if not exists idx_rate_limit_hit_created_at
    on rate_limit_hit (created_at);

-- app_pageview_daily 按日统计索引
create index if not exists idx_app_pageview_daily_day
    on app_pageview_daily (day);

-- task_event 按任务与事件类型过滤索引
create index if not exists idx_task_event_task_type
    on task_event (task_id, type);

-- version 构建产物反查索引
create index if not exists idx_version_build_id
    on version (build_id)
    where build_id is not null;

-- deployment 历史查询索引
create index if not exists idx_deployment_app_created_desc
    on deployment (app_id, created_at desc);

create index if not exists idx_deployment_created_desc
    on deployment (created_at desc);

-- help_feedback 管理台分诊与时间统计索引
create index if not exists idx_help_feedback_status_created_desc
    on help_feedback (status, created_at desc);

create index if not exists idx_help_feedback_created_at
    on help_feedback (created_at);

-- help_conversation 全空间关联索引（含软删除用于配额统计）
create index if not exists idx_help_conversation_ws_all
    on help_conversation (workspace_id);
