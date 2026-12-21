create or replace function public.guard_folder() returns trigger
language plpgsql set search_path = '' as $$
begin
  if new.parent_id is not null and not exists (
      select 1 from public.folders f where f.id = new.parent_id and f.owner_id = new.owner_id) then
    raise exception 'parent folder not found';
  end if;
  if tg_op = 'UPDATE' and new.parent_id is not null and exists (
      with recursive up as (
        select id, parent_id from public.folders where id = new.parent_id
        union all select f.id, f.parent_id from public.folders f join up on f.id = up.parent_id)
      select 1 from up where id = new.id) then
    raise exception 'cannot move a folder into itself';
  end if;
  new.updated_at := now();
  return new;
end $$;

create or replace function public.guard_file() returns trigger
language plpgsql set search_path = '' as $$
begin
  if new.folder_id is not null and not exists (
      select 1 from public.folders f where f.id = new.folder_id and f.owner_id = new.owner_id) then
    raise exception 'folder not found';
  end if;
  new.updated_at := now();
  return new;
end $$;

drop trigger folders_owner_guard on public.folders;
drop trigger files_owner_guard on public.files;
create trigger folders_owner_guard before insert or update on public.folders for each row execute function public.guard_folder();
create trigger files_owner_guard before insert or update on public.files for each row execute function public.guard_file();
drop function public.enforce_same_owner();
