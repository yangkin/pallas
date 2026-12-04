-- 跨副本部署流水事件表：支持多副本 zhiye-api 下任意节点实时订阅构建与部署日志 SSE
create table if not exists app_deploy_log_event (
    seq        bigserial   primary key,
    app_id     text        not null,
    event_type text        not null,
    stage      text        not null,
    line       text        not null,
    created_at timestamptz not null default now()
);

create index if not exists idx_app_deploy_log_event_app_seq
    on app_deploy_log_event (app_id, seq);
