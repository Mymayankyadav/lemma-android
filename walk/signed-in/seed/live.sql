-- What expires on its own: a Drive that is on, its open tab and the decision that waits for the person. A Drive lasts at
-- most an hour on the server, so the walk runs this again right before the pictures. psql variables: user, session, device
-- (an enrolled phone that reported Drive tasks; empty = the newest one).
\set ON_ERROR_STOP on
create temporary table phone as select d.id as device, k.id as key, k.key_id from public.app_devices d join public.life_device_keys k
  on k.app_device_id = d.id and k.user_id = d.user_id and k.purpose = 'device' and k.revoked_at is null
  join lemma_life.drive_device_capabilities c on c.device_id = d.id and c.device_key_id = k.id and 'drive_task_v1' = any(c.capabilities)
  where d.user_id = :'user' and (:'device' = '' or d.id::text = :'device') order by c.reported_at desc limit 1;
do $$ begin if not exists (select from phone) then raise exception 'No enrolled phone has reported Drive tasks: sign in and open Drive on the phone first'; end if; end $$;
grant select on phone to service_role;

-- End the Drive an earlier run left, then start a new one on this phone.
create temporary table live(browser uuid, before integer, generation integer, request jsonb, file text);
grant select, insert, update on live to service_role, authenticated;
do $$ declare w walk.task; t lemma_life.drive_tasks; begin
  select * into w from walk.task where name = 'grant';
  select * into t from lemma_life.drive_tasks where ref = w.ref;
  if t.state = 'active' then perform public.drive_task_session_end(t.user_id, t.ref, null, 'Walk restarted'); end if;
end $$;
update public.life_browser_sessions set state = 'ended', ended_at = now(), end_reason = 'done' where user_id = :'user' and mode = 'drive' and state <> 'ended';
-- The Drive tasks page lists Drives: the person has at least three finished ones. Drives that earlier runs of this file
-- ended become older ones too, so the list does not repeat one title.
select set_config('walk.user', :'user', false) \g /dev/null
do $$ declare made uuid; begin
  while (select count(*) from public.life_browser_sessions where user_id = current_setting('walk.user')::uuid and mode = 'drive') < 3 loop
    insert into public.life_browser_sessions(user_id, device_id, device_key_id, generation, mode, client_id, task, state, started_at, expires_at)
    select current_setting('walk.user')::uuid, phone.device, phone.key, (select generation from public.life_policy where user_id = current_setting('walk.user')::uuid), 'drive', walk.id('life-claude'),
      'Finished', 'active', now(), now() + interval '30 minutes' from phone returning id into made;
    update public.life_browser_sessions set state = 'ended', ended_at = now(), end_reason = 'done' where id = made and user_id = current_setting('walk.user')::uuid;
  end loop;
end $$;
update public.life_browser_sessions s set task = (array['Renew the library loan', 'Find the exam timetable', 'Compare two topology textbooks'])[1 + (o.n - 1) % 3],
  started_at = walk.day(-o.n::integer, '16:20'), expires_at = walk.day(-o.n::integer, '17:20')
from (select id, row_number() over (order by ended_at desc, id) as n from public.life_browser_sessions where user_id = :'user' and mode = 'drive' and state = 'ended') o where o.id = s.id;
insert into live(browser, before, file) select gen_random_uuid(), t.generation, (select f.ref from lemma_life.drive_task_files f where f.id = walk.id('file-transcript.pdf')) from lemma_life.drive_tasks t join walk.task w on w.ref = t.ref and w.name = 'grant';
insert into public.life_browser_sessions(id, user_id, device_id, device_key_id, generation, mode, client_id, task, state, started_at, expires_at)
select live.browser, :'user', phone.device, phone.key, (select generation from public.life_policy where user_id = :'user'), 'drive', walk.id('life-claude'),
  'Reading grant application', 'active', now() - interval '1 minute', now() + interval '58 minutes' from live, phone;
create function pg_temp.act(p_action text, p_args jsonb) returns jsonb language sql as $$
  select public.drive_phone_action(current_setting('walk.user')::uuid, current_setting('walk.session')::uuid, jsonb_build_object('task', w.ref, 'domain', 'lemma.drive-device.v1', 'action', p_action,
    'args', p_args, 'device_id', phone.device, 'key_id', phone.key_id, 'statement_id', gen_random_uuid(), 'expires_at', now() + interval '2 minutes'))
  from walk.task w, phone where w.name = 'grant' $$;
select set_config('walk.session', :'session', false), set_config('walk.user', :'user', false) \g /dev/null
set role service_role;
update live set generation = (pg_temp.act('session_start', jsonb_build_object('generation', live.before,
  'browser_session_ref', live.browser))->>'generation')::integer;
\set site 'https://grants.walk.test'
select pg_temp.act('tab', jsonb_build_object('tab_ref', 't1', 'generation', live.generation, 'snapshot', jsonb_build_object('profile', 'personal', 'tab_version', 1,
  'site', :'site', 'frame', 'top', 'recipient', 'form', 'field', 'transcript', 'policy_facts', '[]'::jsonb))) from live \g /dev/null
reset role;
-- The person's earlier yes to this page and this file, as drive_owner_scope records it.
create temporary table given as select public.drive_task_grant(:'user', w.ref, w.main, live.generation, g.resource, g.ref, g.access, now() + interval '57 minutes') as ref, g.resource
  from walk.task w, live, lateral (values ('site', live.browser::text, 'read_page'),
    ('file', (select f.ref from lemma_life.drive_task_files f where f.id = walk.id('file-transcript.pdf')), 'upload')) g(resource, ref, access) where w.name = 'grant';
update lemma_life.drive_task_grants g set file_version = 1 from given where g.ref = given.ref and given.resource = 'file';
insert into lemma_life.drive_task_transient(task_id, generation, tab_ref, category, ref, payload, expires)
select t.id, live.generation, 't1', 'scope', given.ref, jsonb_build_object('site', :'site'), now() + interval '57 minutes'
from given, live, lemma_life.drive_tasks t join walk.task w on w.ref = t.ref and w.name = 'grant' where given.resource = 'site';
set role service_role;
update live set request = public.drive_task_request(:'user', (select ref from walk.task where name = 'grant'), walk.id('client-claude'),
  jsonb_build_object('tab_ref', 't1', 'profile', 'personal', 'tab_version', 1, 'site', :'site', 'frame', 'top', 'recipient', 'form', 'field', 'transcript', 'generation', live.generation,
    'file_ref', live.file, 'file_version', 1), 'send', 'screen_lock', now() + interval '29 minutes');
-- The phone classifies the page for this request; only then does it wait for the person.
select pg_temp.act('tab', jsonb_build_object('tab_ref', 't1', 'generation', live.generation, 'snapshot', jsonb_build_object('profile', 'personal', 'tab_version', 1,
  'site', :'site', 'frame', 'top', 'recipient', live.request->>'ref', 'field', 'transcript', 'policy_facts', '[]'::jsonb, 'policy_request', live.request))) from live \g /dev/null
reset role;
do $$ begin
  if (select r.state from lemma_life.drive_requests_all r, live where r.ref = live.request->>'ref') is distinct from 'waiting' then
    raise exception 'Drive seed: the decision is not waiting for the person'; end if;
end $$;
