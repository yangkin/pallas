-- Phase 1 hardening:
-- 1. Explicitly distinguish "published cloud schema snapshot is initialized (possibly empty)"
--    from "published cloud schema snapshot has not been initialized yet" on app.published_cloud_state.
-- 2. Undo blind V75 backfill on diverged legacy apps (published_version_id != current_version_id
--    without an app_release_snapshot), leaving them as 'uninitialized' so Java startup/runtime
--    reconciliation reconstructs the published version strictly from its git commit and records
--    any unrecoverable historical diffs in app.published_reconcile_audit for manual review.

alter table app
  add column if not exists published_cloud_state text not null default 'uninitialized',
  add column if not exists published_reconcile_audit jsonb;

-- Apps with an explicit release snapshot for their currently published version are already initialized.
update app a
set published_cloud_state = 'initialized'
where a.published_version_id is not null
  and a.published_cloud_state = 'uninitialized'
  and exists (
    select 1 from app_release_snapshot s
    where s.app_id = a.id
      and s.version_id = a.published_version_id
  );

-- Apps where published_version_id == current_version_id had no draft/live divergence:
-- V75 backfill accurately reflects the published version (or legitimately has 0 tables if cloud was off).
update app a
set published_cloud_state = 'initialized'
where a.published_version_id is not null
  and a.current_version_id = a.published_version_id
  and a.published_cloud_state = 'uninitialized';

-- Legacy diverged apps (published_version_id != current_version_id and no release snapshot yet):
-- Undo V75's blind copy of draft columns/policy so published runtime never inherits V4 draft changes.
-- Java LegacyReleaseReconciler (at startup and lazily on read) reconstructs V3 from V3's git commit
-- and writes app.published_reconcile_audit with any items requiring manual verification.
update app_cloud_table t
set published_columns = null,
    published_policy = null
from app a
where t.app_id = a.id
  and a.published_version_id is not null
  and (a.current_version_id is null or a.current_version_id <> a.published_version_id)
  and a.published_cloud_state = 'uninitialized'
  and not exists (
    select 1 from app_release_snapshot s
    where s.app_id = a.id
      and s.version_id = a.published_version_id
  );
