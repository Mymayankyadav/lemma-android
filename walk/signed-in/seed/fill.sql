-- The other side of a task the phone just made: an assistant as Main, its messages and one more assistant that asks to
-- join. That request waits for the person, so the phone draws its decision card. psql variables: user, session, task.
\set ON_ERROR_STOP on
create temporary table made as select t.id, t.ref, walk.join(:'user', t.ref, 'client-claude', 'main', 'Claude') as main
  from lemma_life.drive_tasks t where t.user_id = :'user' and t.ref = :'task' and t.state = 'planning';
do $$ begin if not exists (select from made) then raise exception 'No planning task with that name belongs to the made-up person'; end if; end $$;
grant select on made to service_role;
set role service_role;
select walk.say(:'user', ref, 'client-claude', 'The form asks for a transcript and one reference. The transcript is in the task.') from made \g /dev/null
select walk.say(:'user', ref, 'client-claude', 'I would like ChatGPT to check the page before I use it.') from made \g /dev/null
select public.drive_task_join(:'user', ref, walk.id('client-chatgpt'),
  public.drive_task_invite(:'user', ref, null, 'reviewer', '{}', null, null), 'ChatGPT', '{}') from made \g /dev/null
reset role;
