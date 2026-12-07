-- Phase 1: Safe upgrade isolation between published live runtime and draft preview,
-- immutable release snapshots (for live rollback & review diff),
-- business data snapshots (for independent business data restore),
-- and publish review config snapshot + drift fingerprint.

-- 1. Cloud table: separate published live columns/policy from draft columns/policy
alter table app_cloud_table
  add column if not exists published_columns jsonb,
  add column if not exists published_policy jsonb;

-- Backfill already-published apps so live runtime immediately has a snapshot
update app_cloud_table t
set published_columns = t.columns,
    published_policy = t.policy
from app a
where a.id = t.app_id
  and a.published_version_id is not null
  and t.published_columns is null;

-- 2. Site access: separate published live access/RBAC from draft access/RBAC
alter table app_site_access
  add column if not exists published_level text,
  add column if not exists published_members jsonb,
  add column if not exists published_admins jsonb,
  add column if not exists published_rbac_config jsonb,
  add column if not exists published_updated_at timestamptz;

update app_site_access s
set published_level = s.level,
    published_members = s.members,
    published_admins = s.admins,
    published_rbac_config = s.rbac_config,
    published_updated_at = coalesce(s.updated_at, now())
from app a
where a.id = s.app_id
  and a.published_version_id is not null
  and s.published_level is null;

-- 3. Immutable release snapshots (every publish / approve / live rollback)
create table if not exists app_release_snapshot (
  id text primary key,
  app_id text not null references app(id) on delete cascade,
  version_id text not null references version(id) on delete cascade,
  version_number int not null,
  access_level text not null default 'public',
  access_members jsonb not null default '[]'::jsonb,
  access_admins jsonb not null default '[]'::jsonb,
  rbac_config jsonb not null default '{}'::jsonb,
  table_schemas jsonb not null default '{}'::jsonb,
  table_policies jsonb not null default '{}'::jsonb,
  source text not null default 'publish',
  actor text,
  note text,
  created_at timestamptz not null default now()
);

create index if not exists idx_app_release_snapshot_app_created
  on app_release_snapshot (app_id, created_at desc);
create index if not exists idx_app_release_snapshot_app_ver
  on app_release_snapshot (app_id, version_id, created_at desc);

-- 4. Independent cloud business data snapshots (for "恢复业务数据")
create table if not exists app_cloud_data_snapshot (
  id text primary key,
  app_id text not null references app(id) on delete cascade,
  version_id text,
  version_number int,
  trigger_kind text not null default 'manual',
  label text not null,
  table_counts jsonb not null default '{}'::jsonb,
  total_rows bigint not null default 0,
  data_json jsonb not null default '{}'::jsonb,
  created_by text,
  created_at timestamptz not null default now()
);

create index if not exists idx_app_cloud_data_snapshot_app_created
  on app_cloud_data_snapshot (app_id, created_at desc);

-- 5. Publish review snapshot & drift fingerprint
alter table publish_request
  add column if not exists submitted_snapshot jsonb,
  add column if not exists effective_snapshot jsonb,
  add column if not exists config_fingerprint text;
