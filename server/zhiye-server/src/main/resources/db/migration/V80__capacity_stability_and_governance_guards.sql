-- V80: 容量与稳定性加固字段（单体预览槽位独立空闲时间、定时触发器连续失败熔断、活体工作区副本归属、排队任务局部索引）

-- 1. 单体服务预览槽位独立活跃时间（避免线上访问阻止预览槽位 30 分钟休眠，反之亦然）
ALTER TABLE app_service
    ADD COLUMN IF NOT EXISTS preview_last_access_at TIMESTAMPTZ;

UPDATE app_service
   SET preview_last_access_at = COALESCE(last_access_at, updated_at)
 WHERE preview_last_access_at IS NULL
   AND preview_status IS NOT NULL;

-- 2. 自动化触发器连续失败计数与自动暂停原因（连续失败 >= 5 次自动熔断暂停）
ALTER TABLE app_trigger
    ADD COLUMN IF NOT EXISTS consecutive_failures INT NOT NULL DEFAULT 0;

ALTER TABLE app_trigger
    ADD COLUMN IF NOT EXISTS paused_reason TEXT;

-- 3. 活体工作区进程所属实例标识（多副本下避免 B 副本将 A 副本运行中进程误标为 sleeping）
ALTER TABLE app_live_workspace
    ADD COLUMN IF NOT EXISTS owner_instance_id TEXT;

-- 4. 排队中任务局部索引（加速 claimNext 与全局队列位置/深度查询）
CREATE INDEX IF NOT EXISTS idx_task_queued_created_at
    ON task (created_at)
    WHERE status = 'QUEUED';
