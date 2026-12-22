-- Workflows: published and switched on by the person, through the same functions the app calls. Their runs are in
-- live.sql, because a run is current for an hour. psql variables: user, session. Runs after drive.sql and the plans.
\set ON_ERROR_STOP on
select set_config('request.jwt.claims', json_build_object('sub', :'user', 'session_id', :'session', 'role', 'authenticated', 'aud', 'authenticated',
  'iss', 'https://yemqnhnztlbyxmjxidis.supabase.co/auth/v1', 'is_anonymous', false)::text, false) \g /dev/null
set role authenticated;
select public.workflow_publish(w.ref, p.body) from (values ('routines', 'digest'), ('routines', 'loans'), ('grant', 'grant')) v(task, plan)
  join walk.task w on w.name = v.task join walk.plan p on p.name = v.plan \g /dev/null
select public.workflow_set_enabled((select ref from walk.task where name = 'routines'), body->>'plan_id', 1, true) from walk.plan where name in ('digest', 'loans') \g /dev/null
reset role;
