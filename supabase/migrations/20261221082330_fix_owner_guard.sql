create or replace function public.enforce_same_owner() returns trigger
language plpgsql set search_path = '' as $$
declare parent uuid;
begin
  if tg_table_name = 'folders' then parent := new.parent_id; else parent := new.folder_id; end if;
  if parent is not null and not exists (
      select 1 from public.folders f where f.id = parent and f.owner_id = new.owner_id) then
    raise exception 'parent folder not found';
  end if;
  if tg_table_name = 'folders' and tg_op = 'UPDATE' and new.parent_id is not null then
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
