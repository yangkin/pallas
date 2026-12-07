-- Group D: persist conversation waiting-for-materials state so subsequent field/attachment/question
-- turns never prematurely trigger [[build:...]] auto-creation until explicit user confirmation.

alter table conversation
  add column if not exists build_wait_state text not null default 'idle',
  add column if not exists build_wait_reason text,
  add column if not exists build_wait_updated_at timestamptz;

alter table conversation
  drop constraint if exists chk_conversation_build_wait_state;

alter table conversation
  add constraint chk_conversation_build_wait_state
  check (build_wait_state in ('idle', 'waiting_materials', 'ready_to_build', 'building'));
