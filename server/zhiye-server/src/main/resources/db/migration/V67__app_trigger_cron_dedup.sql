-- 自动化 Cron 触发器跨副本原子去重水位（按 epoch 分钟存储，防止多副本并发或节点重启后同一分钟重复触发）
alter table app_trigger
    add column if not exists last_cron_minute bigint;
