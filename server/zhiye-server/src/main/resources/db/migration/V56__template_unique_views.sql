-- 社区作品浏览量改为独立访客口径：同一工作空间只计一次，作者自己打开不计。
-- 旧 view_count 记录的是详情请求次数（刷新、作者本人都会累加），没有独立访客含义，这里重置。
create table if not exists template_view (
  template_id  text not null references template(id) on delete cascade,
  workspace_id text not null,
  created_at   timestamptz not null default now(),
  primary key (template_id, workspace_id)
);
create index if not exists template_view_template_idx on template_view(template_id);

update template set view_count = 0;
