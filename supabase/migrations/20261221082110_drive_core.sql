-- Profiles with per-user quota
create table public.profiles (
  user_id uuid primary key references auth.users(id) on delete cascade,
  quota_bytes bigint not null default 5368709120, -- 5 GB
  created_at timestamptz not null default now()
);

create or replace function public.handle_new_user() returns trigger
language plpgsql security definer set search_path = '' as $$
begin
  insert into public.profiles(user_id) values (new.id) on conflict do nothing;
  return new;
end $$;
revoke execute on function public.handle_new_user() from public, anon, authenticated;
create trigger on_auth_user_created after insert on auth.users
  for each row execute function public.handle_new_user();

-- Folders
create table public.folders (
  id uuid primary key default gen_random_uuid(),
  owner_id uuid not null default auth.uid() references auth.users(id) on delete cascade,
  parent_id uuid references public.folders(id) on delete cascade,
  name text not null check (char_length(name) between 1 and 255 and name !~ '[/\\]'),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique nulls not distinct (owner_id, parent_id, name)
);
create index folders_parent_idx on public.folders(parent_id);

-- Files (bytes live in Backblaze B2; this is metadata)
create table public.files (
  id uuid primary key default gen_random_uuid(),
  owner_id uuid not null references auth.users(id) on delete cascade,
  folder_id uuid references public.folders(id) on delete cascade,
  name text not null check (char_length(name) between 1 and 255),
  size_bytes bigint not null check (size_bytes >= 0),
  mime text not null default 'application/octet-stream',
  b2_key text not null unique,
  status text not null default 'pending' check (status in ('pending','ready')),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create index files_owner_folder_idx on public.files(owner_id, folder_id);
create index files_folder_idx on public.files(folder_id);

-- Share links
create table public.shares (
  id uuid primary key default gen_random_uuid(),
  file_id uuid not null references public.files(id) on delete cascade,
  owner_id uuid not null references auth.users(id) on delete cascade,
  token text not null unique check (char_length(token) >= 22),
  expires_at timestamptz,
  max_downloads int check (max_downloads is null or max_downloads > 0),
  download_count int not null default 0,
  revoked_at timestamptz,
  created_at timestamptz not null default now()
);
create index shares_file_idx on public.shares(file_id);
create index shares_owner_idx on public.shares(owner_id);

-- Objects waiting to be removed from B2 (service role only)
create table public.purge_queue (
  id bigserial primary key,
  owner_id uuid,
  b2_key text not null,
  created_at timestamptz not null default now()
);

-- Same-owner guard: a folder/file can only point at the caller's own folders
create or replace function public.enforce_same_owner() returns trigger
language plpgsql set search_path = '' as $$
declare parent uuid;
begin
  parent := case when tg_table_name = 'folders' then new.parent_id else new.folder_id end;
  if parent is not null and not exists (
      select 1 from public.folders f where f.id = parent and f.owner_id = new.owner_id) then
    raise exception 'parent folder not found';
  end if;
  if tg_table_name = 'folders' and tg_op = 'UPDATE' and new.parent_id is not null then
    -- prevent cycles
    if exists (
      with recursive up as (
        select id, parent_id from public.folders where id = new.parent_id
        union all select f.id, f.parent_id from public.folders f join up on f.id = up.parent_id)
      select 1 from up where id = new.id) then
      raise exception 'cannot move a folder into itself';
    end if;
  end if;
  new.updated_at := now();
  return new;
end $$;
create trigger folders_owner_guard before insert or update on public.folders
  for each row execute function public.enforce_same_owner();
create trigger files_owner_guard before insert or update on public.files
  for each row execute function public.enforce_same_owner();

-- Queue B2 object deletion whenever a file row disappears (incl. folder cascade)
create or replace function public.queue_purge() returns trigger
language plpgsql security definer set search_path = '' as $$
begin
  insert into public.purge_queue(owner_id, b2_key) values (old.owner_id, old.b2_key);
  return old;
end $$;
revoke execute on function public.queue_purge() from public, anon, authenticated;
create trigger files_queue_purge after delete on public.files
  for each row execute function public.queue_purge();

-- RLS
alter table public.profiles enable row level security;
alter table public.folders enable row level security;
alter table public.files enable row level security;
alter table public.shares enable row level security;
alter table public.purge_queue enable row level security;

create policy "own profile" on public.profiles for select to authenticated
  using (user_id = (select auth.uid()));

create policy "own folders read" on public.folders for select to authenticated using (owner_id = (select auth.uid()));
create policy "own folders insert" on public.folders for insert to authenticated with check (owner_id = (select auth.uid()));
create policy "own folders update" on public.folders for update to authenticated using (owner_id = (select auth.uid())) with check (owner_id = (select auth.uid()));
create policy "own folders delete" on public.folders for delete to authenticated using (owner_id = (select auth.uid()));

create policy "own files read" on public.files for select to authenticated using (owner_id = (select auth.uid()));
create policy "own files update" on public.files for update to authenticated using (owner_id = (select auth.uid())) with check (owner_id = (select auth.uid()));
create policy "own files delete" on public.files for delete to authenticated using (owner_id = (select auth.uid()));

create policy "own shares read" on public.shares for select to authenticated using (owner_id = (select auth.uid()));
create policy "own shares update" on public.shares for update to authenticated using (owner_id = (select auth.uid())) with check (owner_id = (select auth.uid()));
create policy "own shares delete" on public.shares for delete to authenticated using (owner_id = (select auth.uid()));

-- Column-level limits: clients may only rename/move files and revoke shares.
revoke all on public.profiles, public.folders, public.files, public.shares, public.purge_queue from anon;
revoke insert, update on public.files from authenticated;
grant update (name, folder_id) on public.files to authenticated;
revoke insert, update on public.shares from authenticated;
grant update (revoked_at) on public.shares to authenticated;
revoke all on public.purge_queue from authenticated;
revoke insert, update, delete on public.profiles from authenticated;

-- Usage for the signed-in user
create or replace function public.my_usage() returns table(used_bytes bigint, quota_bytes bigint)
language sql stable security invoker set search_path = '' as $$
  select coalesce((select sum(size_bytes) from public.files where owner_id = (select auth.uid())), 0)::bigint,
         coalesce((select p.quota_bytes from public.profiles p where p.user_id = (select auth.uid())), 5368709120);
$$;
revoke execute on function public.my_usage() from public, anon;
grant execute on function public.my_usage() to authenticated;

-- Atomically consume a share link (service role only)
create or replace function public.claim_share(p_token text)
returns table(b2_key text, name text, mime text, size_bytes bigint)
language sql security definer set search_path = '' as $$
  with s as (
    update public.shares sh set download_count = sh.download_count + 1
    where sh.token = p_token and sh.revoked_at is null
      and (sh.expires_at is null or sh.expires_at > now())
      and (sh.max_downloads is null or sh.download_count < sh.max_downloads)
    returning sh.file_id)
  select f.b2_key, f.name, f.mime, f.size_bytes from s join public.files f on f.id = s.file_id and f.status = 'ready';
$$;
revoke execute on function public.claim_share(text) from public, anon, authenticated;
grant execute on function public.claim_share(text) to service_role;
