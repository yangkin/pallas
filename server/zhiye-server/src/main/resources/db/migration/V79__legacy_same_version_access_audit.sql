-- Final closure migration:
-- 1. Preserve wall-clock timestamp format version & captured timezone on app_cloud_data_snapshot
--    so v2 snapshots round-trip PG timestamp/timestamptz/date accurately and legacy v1 snapshots remain restorable.
-- 2. Support hiding default placeholder `notes` from draft views when still used by the live published version
--    without ever dropping the physical table or making `columns` nullable for existing readers.
-- 3. Application-wide publish lifecycle lease table (cross-instance concurrency guard across publish / approve / rollback / unpublish).
-- 4. Reset legacy same-version published apps whose app_site_access was edited after deployment (and lack an app_release_snapshot)
--    back to published_cloud_state = 'uninitialized' so LegacyReleaseReconciler audits them automatically on upgrade.

alter table app_cloud_data_snapshot
  add column if not exists format_version int not null default 1,
  add column if not exists captured_zone text;

alter table app_cloud_table
  add column if not exists draft_hidden boolean not null default false;

create table if not exists app_publish_lock (
  app_id      text primary key references app(id) on delete cascade,
  owner_token text not null,
  operation   text not null,
  acquired_at timestamptz not null default now(),
  expires_at  timestamptz not null default (now() + interval '15 minutes')
);

-- Legacy same-version published apps that V76 unconditionally marked 'initialized':
-- if no app_release_snapshot exists for published_version_id AND app_site_access.updated_at is newer than
-- the latest deployment.created_at (> 1s margin), reset published_cloud_state = 'uninitialized'
-- so LegacyReleaseReconciler produces published_reconcile_audit automatically without manual reset.
update app a
set published_cloud_state = 'uninitialized'
where a.published_version_id is not null
  and a.current_version_id = a.published_version_id
  and a.published_reconcile_audit is null
  and a.published_cloud_state = 'initialized'
  and not exists (
    select 1 from app_release_snapshot rs
    where rs.app_id = a.id
      and rs.version_id = a.published_version_id
  )
  and exists (
    select 1 from app_site_access sa
    where sa.app_id = a.id
      and sa.updated_at is not null
      and sa.updated_at > (
        select coalesce(
          (select max(d.created_at) from deployment d where d.app_id = a.id and d.version_id = a.published_version_id),
          (select max(d.created_at) from deployment d where d.app_id = a.id)
        ) + interval '1 second'
      )
  );
