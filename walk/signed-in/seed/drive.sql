-- Drive tasks and workflows that last: planning, one ready for a Drive, one finished. psql variables: user, session.
\set ON_ERROR_STOP on
insert into auth.oauth_clients(id, registration_type, redirect_uris, grant_types, client_name, client_type, token_endpoint_auth_method)
select walk.id(name), 'dynamic', 'https://' || name || '.walk.test/callback', 'authorization_code,refresh_token', label, 'public', 'none'
from (values ('client-claude', 'Claude'), ('client-chatgpt', 'ChatGPT')) v(name, label);
insert into public.life_clients(user_id, id, oauth_client_id, label, status) values
  (:'user', walk.id('life-claude'), walk.id('client-claude'), 'Claude', 'active'), (:'user', walk.id('life-chatgpt'), walk.id('client-chatgpt'), 'ChatGPT', 'active');

create or replace function walk.join(p_user uuid, p_task text, p_client text, p_role text, p_name text, p_reports text default null) returns text language plpgsql as $$
declare member text;
begin
  member := public.drive_task_join(p_user, p_task, walk.id(p_client),
    public.drive_task_invite(p_user, p_task, null, p_role, '{}', case p_role when 'main' then 'source' end, p_reports), p_name, '{}');
  if public.drive_task_confirm_participant(p_user, p_task, member, true) is not true then raise exception 'Drive seed: % could not join', p_name; end if;
  return member;
end $$;
create or replace function walk.say(p_user uuid, p_task text, p_client text, p_text text, p_to text[] default '{}') returns void language sql as $$
  select public.drive_task_event_post(p_user, p_task, walk.id(p_client), jsonb_build_object('kind', 'message', 'text', p_text), p_to, null, null, null) $$;
grant execute on all functions in schema walk to authenticated, service_role;
create table if not exists walk.task(name text primary key, ref text, main text);
truncate walk.task;
grant select, insert, update on walk.task to service_role, authenticated;

set role service_role;
-- 1. Still planning; its workflows run without a Drive.
insert into walk.task(name, ref) values ('routines', public.drive_task_create(:'user', 'Weekly study routines', 'Keep the reading digest and the library loans up to date.',
  'Read-only pages. Ask before saving anything.', walk.day(20)));
update walk.task set main = walk.join(:'user', ref, 'client-claude', 'main', 'Claude') where name = 'routines';
insert into walk.task(name, ref) values ('compare', public.drive_task_create(:'user', 'Compare topology textbooks', 'Find two books that cover separation axioms with exercises, and list the differences.',
  null, walk.day(20)));
update walk.task set main = walk.join(:'user', ref, 'client-chatgpt', 'main', 'ChatGPT') where name = 'compare';
select walk.say(:'user', ref, 'client-chatgpt', 'I would start with the library catalogue, then the publishers'' pages. Start a Drive when you are ready.') from walk.task where name = 'compare' \g /dev/null
-- 2. The grant form: two assistants and one admitted file; live.sql starts its Drive.
insert into walk.task(name, ref) values ('grant', public.drive_task_create(:'user', 'Reading grant application', 'Upload the transcript to the grant form. Stop before submitting.',
  'The form is on the graduate office''s site.', walk.day(20)));
update walk.task set main = walk.join(:'user', ref, 'client-claude', 'main', 'Claude') where name = 'grant';
select walk.join(:'user', ref, 'client-chatgpt', 'reviewer', 'ChatGPT') from walk.task where name = 'grant' \g /dev/null
select walk.say(:'user', ref, 'client-claude', 'The form asks for a transcript and one reference. The transcript is in the task files.') from walk.task where name = 'grant' \g /dev/null
select walk.say(:'user', ref, 'client-chatgpt', 'I checked the page: it accepts PDF up to 5 MB. The transcript fits.', '{Claude}') from walk.task where name = 'grant' \g /dev/null
-- 3. Finished yesterday.
insert into walk.task(name, ref) values ('loan', public.drive_task_create(:'user', 'Renew the library loan', 'Renew Rudin for two more weeks.', null, walk.day(20)));
update walk.task set main = walk.join(:'user', ref, 'client-claude', 'main', 'Claude') where name = 'loan';
select walk.say(:'user', ref, 'client-claude', 'Renewed. The new date is in your calendar proposals.') from walk.task where name = 'loan' \g /dev/null
select public.drive_task_stop(:'user', ref, 'Finished') from walk.task where name = 'loan' \g /dev/null
reset role;

insert into lemma_life.drive_task_files(id, task_id, name, state)
select walk.id('file-' || f.name), t.id, f.name, 'admitted' from lemma_life.drive_tasks t join walk.task w on w.ref = t.ref and w.name = 'grant'
cross join (values ('transcript.pdf'), ('grant-notes.pdf')) f(name);
insert into lemma_life.drive_task_file_versions(task_id, file_id, version, sha256, size, mime, purpose, offered_by, generation, staging_path, object_path, staged, admitted, admitted_by, expires)
select t.id, walk.id('file-' || f.name), 1, encode(sha256(convert_to(f.name, 'UTF8')), 'hex'), f.size, f.mime, 'source', p.id, 0,
  'staging/' || f.name, 'admitted/' || f.name, now(), now(), p.id, t.retention_until
from lemma_life.drive_tasks t join walk.task w on w.ref = t.ref and w.name = 'grant' join lemma_life.drive_task_participants p on p.ref = w.main
cross join (values ('transcript.pdf', 412630, 'application/pdf'), ('grant-notes.pdf', 21400, 'application/pdf')) f(name, size, mime);
