alter table public.profiles
  add column username text unique check (username ~ '^[a-z0-9_.]{3,24}$');

create or replace function public.handle_new_user() returns trigger
language plpgsql security definer set search_path = '' as $$
begin
  insert into public.profiles(user_id, username)
  values (new.id, nullif(lower(new.raw_user_meta_data->>'username'), ''))
  on conflict do nothing;
  return new;
end $$;
revoke execute on function public.handle_new_user() from public, anon, authenticated;

-- sign-up attempts per IP (service role only)
create table public.register_attempts (
  id bigserial primary key,
  ip text not null,
  created_at timestamptz not null default now()
);
create index register_attempts_ip_time on public.register_attempts(ip, created_at);
alter table public.register_attempts enable row level security;
revoke all on public.register_attempts from anon, authenticated;
