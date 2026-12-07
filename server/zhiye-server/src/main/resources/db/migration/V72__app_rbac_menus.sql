alter table app_site_access
  add column if not exists rbac_config jsonb not null default '{}'::jsonb;
