-- Group A hardening:
-- 1. Persist pre-publish / pre-rollback auto-backup outcome on app_release_snapshot
--    so UI and release history clearly distinguish succeeded / skipped_oversize / failed / not_applicable.
-- 2. Enforce at most one pending publish_request per app under concurrent submissions.

alter table app_release_snapshot
  add column if not exists backup_status text not null default 'not_applicable',
  add column if not exists backup_snapshot_id text,
  add column if not exists backup_detail jsonb;

-- Clean up any duplicate pending rows defensively before creating the partial unique index
with ranked as (
  select id, row_number() over (partition by app_id order by created_at desc, id desc) as rn
  from publish_request
  where status = 'pending'
)
update publish_request
set status = 'cancelled', updated_at = now()
where id in (select id from ranked where rn > 1);

create unique index if not exists uq_publish_request_app_pending
  on publish_request (app_id)
  where status = 'pending';
