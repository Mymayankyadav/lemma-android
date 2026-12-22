-- Workflow runs: one finished, one running, one that waits for the person's decision in the open Drive. Runs right after
-- live.sql. psql variables: user, session.
\set ON_ERROR_STOP on
select set_config('walk.user', :'user', false) \g /dev/null
create temporary table runs(name text, task text, client text, run uuid);
grant select, insert, update on runs to service_role, authenticated;
create temporary table waiting as select r.ref from lemma_life.drive_requests_all r join lemma_life.drive_tasks t on t.id = r.task_id
  join walk.task w on w.ref = t.ref and w.name = 'grant' where r.state = 'waiting' order by r.created_at desc limit 1;
grant select on waiting to service_role;
-- One step as the assistant's host reports it: take the lease, hand in what was asked for, say where the run is now.
create function pg_temp.step(p_run text, p_state text, p_node text, p_steps integer, p_operation text default null, p_input text default 'walk-input') returns void language plpgsql as $$
declare r record; lease jsonb; owner_id uuid := current_setting('walk.user')::uuid;
begin
  select x.run, x.client, w.ref into r from runs x join walk.task w on w.name = x.task where x.name = p_run;
  lease := public.workflow_claim(owner_id, r.ref, walk.id(r.client), r.run, 'walk-binding', 0);
  if lease is null then raise exception 'Workflow seed: "%" gave no lease', p_run; end if;
  perform public.workflow_advance(owner_id, r.ref, walk.id(r.client), jsonb_build_object('protocol_version', 3, 'run_id', r.run, 'binding_id', 'walk-binding',
    'revision', 1, 'epoch', 0, 'expected_version', lease->'version', 'lease_id', lease->'lease_id', 'event_id', gen_random_uuid(),
    'checkpoint', jsonb_build_object('state', p_state, 'node_id', p_node, 'loop_path', '[]'::jsonb, 'steps', p_steps, 'value_ref', 'walk-journal'),
    'requests', case when p_operation is null then '[]'::jsonb else jsonb_build_array(jsonb_build_object('node_id', p_node, 'loop_path', '[]'::jsonb, 'ordinal', 0, 'attempt', 0,
      'operation', p_operation, 'input_ref', p_input, 'delay_ms', 0, 'ttl_ms', 1200000)) end,
    'receipts', coalesce((select jsonb_agg(jsonb_build_object('delivery_id', x->'delivery_id', 'result_ref', 'walk-result')) from jsonb_array_elements(lease->'pending') x), '[]'::jsonb)));
end $$;
select set_config('request.jwt.claims', json_build_object('sub', :'user', 'session_id', :'session', 'role', 'authenticated', 'aud', 'authenticated',
  'iss', 'https://yemqnhnztlbyxmjxidis.supabase.co/auth/v1', 'is_anonymous', false)::text, false) \g /dev/null
set role authenticated;
select public.workflow_stop(w.ref, (x->>'run_id')::uuid) from walk.task w, jsonb_array_elements(public.workflow_run_views(w.ref)) x
  where w.name in ('routines', 'grant') and x->>'state' not in ('done', 'stopped', 'failed', 'expired') \g /dev/null
insert into runs(name, task, client, run) select v.name, v.task, 'client-claude', public.workflow_start(w.ref, p.body->>'plan_id', 1,
  'walk-' || v.name || '-' || to_char(clock_timestamp(), 'YYYYMMDDHH24MISSMS'), now(), w.main, 'walk-binding', now() + interval '55 minutes', 'walk-snapshot')
  from (values ('loans', 'routines'), ('digest', 'routines'), ('grant', 'grant')) v(name, task) join walk.task w on w.name = v.task join walk.plan p on p.name = v.name;
reset role;
set role service_role;
select pg_temp.step('loans', 'done', 'finish', 2) \g /dev/null
select pg_temp.step('digest', 'running', 'read_the_page', 2, 'read') \g /dev/null
select pg_temp.step('digest', 'running', 'choose_three', 3, 'consult') \g /dev/null
select pg_temp.step('grant', 'running', 'read_the_form', 2, 'read') \g /dev/null
select pg_temp.step('grant', 'running', 'check_the_file', 3, 'consult') \g /dev/null
select pg_temp.step('grant', 'needs_owner', 'your_approval', 6, 'approval', ref) from waiting \g /dev/null
reset role;
