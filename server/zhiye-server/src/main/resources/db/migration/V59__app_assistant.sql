-- Pallas 生态级「应用 AI 助手」：工作空间可复用预设 + 应用级实时开关与配置（零侵入热注入）

create table if not exists workspace_assistant_preset (
  id                  text primary key,
  workspace_id        text not null references workspace(id) on delete cascade,
  name                text not null,
  description         text not null default '',
  welcome_message     text not null default '',
  system_persona      text not null default '',
  knowledge_text      text not null default '',
  quick_prompts       jsonb not null default '[]'::jsonb,
  mcp_server_keys     jsonb not null default '[]'::jsonb,
  feishu_connector_id text,
  capabilities        jsonb not null default '{"pageContext":true,"cloudDb":true,"dataSources":true,"bitable":true,"mcp":true,"reportExport":true,"feishuPush":true}'::jsonb,
  created_at          timestamptz not null default now(),
  updated_at          timestamptz not null default now()
);

create index if not exists idx_ws_assistant_preset_ws
  on workspace_assistant_preset(workspace_id, updated_at desc);

create table if not exists app_assistant (
  app_id              text primary key references app(id) on delete cascade,
  enabled             boolean not null default false,
  preset_id           text references workspace_assistant_preset(id) on delete set null,
  name                text not null default 'Pallas 应用助手',
  welcome_message     text not null default '',
  system_persona      text not null default '',
  knowledge_text      text not null default '',
  quick_prompts       jsonb not null default '[]'::jsonb,
  mcp_server_keys     jsonb not null default '[]'::jsonb,
  feishu_connector_id text,
  capabilities        jsonb not null default '{"pageContext":true,"cloudDb":true,"dataSources":true,"bitable":true,"mcp":true,"reportExport":true,"feishuPush":true}'::jsonb,
  updated_at          timestamptz not null default now()
);
