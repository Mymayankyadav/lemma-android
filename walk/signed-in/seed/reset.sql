-- Empties the disposable stack back to what core's migrations left. The first run notes which tables the migrations had
-- filled themselves (reference rows); later runs empty every other table, so seeding twice gives the same person once.
set session_replication_role = replica;
create schema if not exists walk;
alter schema walk owner to postgres;
do $$
declare t record; filled boolean;
begin
  if to_regclass('walk.kept') is null then
    create table walk.kept(name text primary key);
    for t in select format('%I.%I', schemaname, tablename) as name from pg_tables
      where schemaname in ('public', 'lemma_life', 'lemma_money', 'auth', 'storage') loop
      execute format('select exists(select from %s)', t.name) into filled;
      if filled then insert into walk.kept values (t.name); end if;
    end loop;
  end if;
  for t in select string_agg(format('%I.%I', schemaname, tablename), ', ') as names from pg_tables
    where schemaname in ('public', 'lemma_life', 'lemma_money', 'auth')
      and format('%I.%I', schemaname, tablename) not in (select name from walk.kept) loop
    execute 'truncate ' || t.names || ' restart identity';
  end loop;
end $$;
delete from storage.objects;
set session_replication_role = origin;
-- The timed jobs would change what the pictures show while the walk runs (and post to the server's own name, which here is
-- an empty container).
update cron.job set active = false;
