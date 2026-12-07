-- 应用全生命周期 Token 消耗统计（从头到尾：建前对话 / 规划 / 生成 / 修改 / 工作台问答 / 运行期 AI 与助手）
alter table model_usage
  add column if not exists app_id text,
  add column if not exists workspace_id text,
  add column if not exists conversation_id text,
  add column if not exists user_id text,
  add column if not exists stage text not null default 'unknown',
  add column if not exists cached_tokens int not null default 0,
  add column if not exists reasoning_tokens int not null default 0;

-- 回填历史任务关联的用量记录：补全 app_id、workspace_id 与 stage（plan/generate/modify/import/clone 等）
update model_usage mu
set app_id = coalesce(mu.app_id, t.app_id),
    workspace_id = coalesce(mu.workspace_id, t.workspace_id),
    stage = case
              when mu.stage is null or mu.stage = '' or mu.stage = 'unknown'
                then coalesce(nullif(t.type, ''), 'unknown')
              else mu.stage
            end
from task t
where mu.task_id = t.id
  and (mu.app_id is null or mu.workspace_id is null or mu.stage = 'unknown');

-- 历史无 task_id 且无 app_id 的旧记录来自小织帮助助手（HelpService），回填为 help
update model_usage
set stage = 'help'
where task_id is null
  and app_id is null
  and (stage is null or stage = '' or stage = 'unknown');

create index if not exists model_usage_app_created_idx
  on model_usage (app_id, created_at desc) where app_id is not null;

create index if not exists model_usage_ws_created_idx
  on model_usage (workspace_id, created_at desc) where workspace_id is not null;

create index if not exists model_usage_conv_idx
  on model_usage (conversation_id) where conversation_id is not null;

create index if not exists model_usage_created_idx
  on model_usage (created_at desc);
