create table public.jarvis_skills (
  skill_id text primary key,
  name text not null,
  description text not null,
  category text not null,
  version text not null,
  publisher text not null,
  trust_level text not null default 'review_required'
    check (trust_level in ('official', 'review_required')),
  status text not null default 'draft'
    check (status in ('draft', 'published', 'retired')),
  min_app_version text,
  manifest jsonb not null
    check (jsonb_typeof(manifest) = 'object'),
  package_sha256 text
    check (package_sha256 is null or package_sha256 ~ '^[0-9a-fA-F]{64}$'),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  constraint jarvis_skills_id_format
    check (skill_id ~ '^[a-z0-9][a-z0-9._-]{1,79}$')
);

create index jarvis_skills_catalog_idx
  on public.jarvis_skills (status, category, name);

alter table public.jarvis_skills enable row level security;

revoke all on table public.jarvis_skills from anon, authenticated;
grant select on table public.jarvis_skills to anon, authenticated;

create policy "Published JARVIS skills are readable"
  on public.jarvis_skills
  for select
  to anon, authenticated
  using (status = 'published');
