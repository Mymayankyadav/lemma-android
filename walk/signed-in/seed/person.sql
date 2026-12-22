-- The made-up person's settings, calendar, Inbox and Money. psql variables: user, zone. Runs after the study rows.
\set ON_ERROR_STOP on
create or replace function walk.day(p_days integer, p_time time default '00:00') returns timestamptz language sql stable as $$
  select (((now() at time zone 'Asia/Kolkata')::date + p_days) + p_time) at time zone 'Asia/Kolkata' $$;
create or replace function walk.on(p_days integer) returns date language sql stable as $$ select (now() at time zone 'Asia/Kolkata')::date + p_days $$;
-- One fixed id per name, the same as seed/study.mjs makes.
create or replace function walk.id(p_name text) returns uuid language sql immutable as $$
  select (substr(h, 1, 8) || '-' || substr(h, 9, 4) || '-4' || substr(h, 14, 3) || '-8' || substr(h, 18, 3) || '-' || substr(h, 21, 12))::uuid
  from (select encode(sha256(convert_to('lemma-walk:' || p_name, 'UTF8')), 'hex') as h) x $$;
-- A Money command exactly as the app sends it; anything but "applied" stops the seed.
create or replace function walk.money(p_resource text, p_operation text, p_name text, p_patch jsonb, p_version integer default 0) returns void language plpgsql as $$
declare receipt jsonb;
begin
  receipt := public.money_command(jsonb_build_object('operationId', gen_random_uuid(), 'schemaVersion', 1, 'resource', p_resource, 'operation', p_operation,
    'target', jsonb_build_object('id', walk.id(p_name)), 'expectedVersion', p_version, 'patch', p_patch));
  if receipt->>'status' is distinct from 'applied' then raise exception 'Money seed "%": %', p_name, receipt; end if;
end $$;
grant usage on schema walk to authenticated, service_role;
grant execute on all functions in schema walk to authenticated, service_role;

insert into public.settings(user_id, time_zone, connector_last_seen_at, connector_last_client, flags, planning, notify)
values (:'user', :'zone', now() - interval '2 hours', 'claude',
  :'flags'::jsonb,
  '{"window_end": "22:00", "gap_minutes": 10, "window_start": "08:00", "daily_minutes": 150}'::jsonb, null)
on conflict (user_id) do update set time_zone = excluded.time_zone, flags = excluded.flags;

-- Today: two study blocks and a class, tasks, one deadline.
insert into public.calendar_blocks(id, user_id, kind, title, starts_at, ends_at, time_zone, project_id, checkpoint_id, subject_id) values
  (walk.id('block-1'), :'user', 'study', 'Compactness: finish the proof', walk.day(0, '10:30'), walk.day(0, '11:15'), :'zone', walk.id('project-analysis'), walk.id('project-analysis-cp-4'), null),
  (walk.id('block-2'), :'user', 'busy', 'Topology seminar', walk.day(0, '15:00'), walk.day(0, '16:30'), :'zone', null, null, null),
  (walk.id('block-3'), :'user', 'study', 'Diagonalization practice', walk.day(0, '18:00'), walk.day(0, '18:45'), :'zone', walk.id('project-linear'), null, null),
  (walk.id('block-4'), :'user', 'study', 'Separation axioms', walk.day(1, '10:00'), walk.day(1, '10:45'), :'zone', walk.id('project-topology'), null, null),
  (walk.id('block-5'), :'user', 'busy', 'Library shift', walk.day(1, '14:00'), walk.day(1, '17:00'), :'zone', null, null, null);
insert into public.tasks(id, user_id, title, project_id, estimate_minutes, priority, due_kind, due_date, position) values
  (walk.id('task-1'), :'user', 'Write up problem 4 cleanly', walk.id('project-analysis'), 30, 'high', 'date', walk.on(0), 0),
  (walk.id('task-2'), :'user', 'Ask about the missing hypothesis in lecture 8', walk.id('project-analysis'), 10, 'normal', 'date', walk.on(1), 1),
  (walk.id('task-3'), :'user', 'Print the topology notes', walk.id('project-topology'), 5, 'low', 'none', null, 2);
insert into public.deadlines(id, user_id, title, kind, due_kind, due_date, project_id, remaining_minutes, estimate_source) values
  (walk.id('deadline-1'), :'user', 'Problem set 6', 'assignment', 'date', walk.on(4), walk.id('project-analysis'), 120, 'owner');

-- Life: mail with a deadline, a parcel, a seminar and an ordinary message.
insert into public.life_policy(user_id, enabled, generation) values (:'user', true, 0) on conflict (user_id) do update set enabled = true;
insert into public.life_sources(user_id, id, kind, label) values
  (:'user', walk.id('source-mail'), 'gmail', 'Gmail'), (:'user', walk.id('source-notices'), 'notification', 'Phone notifications');
insert into public.life_mail_messages(user_id, id, message_key, dedupe_key, source_id, subject, snippet, received_at, expires_at) values
  (:'user', walk.id('mail-1'), 'walk-mail-1', 'walk-mail-1', walk.id('source-mail'), 'Graduate reading grant: documents due', 'Please upload your transcript and one reference before Thursday, 17:00.', walk.day(-1, '16:20'), walk.day(60)),
  (:'user', walk.id('mail-2'), 'walk-mail-2', 'walk-mail-2', walk.id('source-mail'), 'Your library loan is due soon', 'Principles of Mathematical Analysis is due back on Friday. You can renew it once.', walk.day(-1, '09:05'), walk.day(60)),
  (:'user', walk.id('mail-3'), 'walk-mail-3', 'walk-mail-3', walk.id('source-mail'), 'Seminar room changed to LH-3', 'The topology seminar meets in LH-3 this week. The time is unchanged.', walk.day(-1, '18:40'), walk.day(60)),
  (:'user', walk.id('mail-4'), 'walk-mail-4', 'walk-mail-4', walk.id('source-mail'), 'Notebook order shipped', 'Two ruled notebooks are on the way and should arrive tomorrow.', walk.day(-2, '12:10'), walk.day(60));
insert into public.life_activity_items(user_id, id, dedupe_key, source_id, kind, title, summary, occurred_at, expires_at) values
  (:'user', walk.id('activity-1'), 'walk-mail-1', walk.id('source-mail'), 'deadline', 'Reading grant documents', 'Transcript and one reference, before 17:00', walk.day(2, '17:00'), walk.day(60)),
  (:'user', walk.id('activity-2'), 'walk-mail-2', walk.id('source-mail'), 'mail', 'Your library loan is due soon', 'Principles of Mathematical Analysis is due back on Friday.', walk.day(-1, '09:05'), walk.day(60)),
  (:'user', walk.id('activity-3'), 'walk-mail-3', walk.id('source-mail'), 'seminar', 'Topology seminar in LH-3', 'The room changed this week.', walk.day(0, '15:00'), walk.day(60)),
  (:'user', walk.id('activity-4'), 'walk-mail-4', walk.id('source-mail'), 'delivery', 'Two ruled notebooks', 'Arriving tomorrow', walk.day(1, '12:00'), walk.day(60));
insert into lemma_life.sync_mail_metadata(user_id, message_id, sender, important) values
  (:'user', walk.id('mail-1'), 'Graduate office', true), (:'user', walk.id('mail-2'), 'Library', false),
  (:'user', walk.id('mail-3'), 'Seminar list', false), (:'user', walk.id('mail-4'), 'Paper & Ink', false);
insert into lemma_life.sync_activity_metadata(user_id, activity_id, schedule_precision) values
  (:'user', walk.id('activity-1'), 'exact'), (:'user', walk.id('activity-3'), 'exact');
insert into public.life_proposals(user_id, id, kind, title, payload, created_at) values
  (:'user', walk.id('life-proposal-1'), 'task', 'Ask Prof. Mehta for a reference', '{"title": "Ask Prof. Mehta for a reference", "body": "Needed for the reading grant."}', walk.day(-1, '16:25'));
insert into public.quick_captures(id, user_id, body, created_at, updated_at) values
  (walk.id('capture-1'), :'user', 'Example of a compact set that is not closed? Needs a non-Hausdorff space.', walk.day(-1, '21:10'), walk.day(-1, '21:10'));

-- Money, through the app's own command as the person.
select set_config('request.jwt.claims', json_build_object('sub', :'user', 'session_id', :'session', 'role', 'authenticated', 'aud', 'authenticated',
  'iss', 'https://yemqnhnztlbyxmjxidis.supabase.co/auth/v1', 'is_anonymous', false)::text, false) \g /dev/null
set role authenticated;
select walk.money('money_settings', 'update', 'settings', '{"reserveMinor": 1000000, "horizonDays": 14, "blurAmounts": false}', coalesce((select version from public.money_settings), 1)) \g /dev/null
select walk.money('money_accounts', 'create', name, patch || jsonb_build_object('currency', 'INR', 'openingOn', walk.on(-60))) from (values
  ('account-savings', '{"kind": "bank", "label": "Everyday savings", "mask": "4821", "liquidity": "instant", "openingBalanceMinor": 2650000}'::jsonb),
  ('account-card', '{"kind": "credit_card", "label": "Student card", "mask": "0733", "liquidity": "liability", "openingBalanceMinor": 0, "statementDay": 18, "dueDay": 5, "creditLimitMinor": 5000000}'),
  ('account-cash', '{"kind": "cash", "label": "Cash", "liquidity": "instant", "openingBalanceMinor": 180000}'),
  ('account-fd', '{"kind": "fd", "label": "Fixed deposit", "mask": "9012", "liquidity": "locked", "openingBalanceMinor": 5000000}'),
  ('account-rd', '{"kind": "rd", "label": "Monthly deposit", "mask": "3310", "liquidity": "locked", "openingBalanceMinor": 1200000}')) v(name, patch) \g /dev/null
select walk.money('money_interest_rules', 'create', 'terms-fd', jsonb_build_object('accountId', walk.id('account-fd'), 'annualRate', '0.071', 'compounding', 'quarterly',
  'dayCount', 'actual_365', 'startedOn', walk.on(-60), 'maturityOn', walk.on(305), 'principalMinor', 5000000)) \g /dev/null
-- An entry of the ledger: amounts under zero are money out.
create temporary table walk_entries(name text, account text, days integer, minor bigint, who text, category text, note text);
insert into walk_entries values
  ('entry-1', 'account-savings', -21, 4200000, 'Fellowship stipend', 'income.salary', ''),
  ('entry-2', 'account-savings', -19, -1400000, 'Room rent', 'home.rent', ''),
  ('entry-3', 'account-savings', -14, -154500, 'Green Basket', 'food.groceries', 'Weekly groceries'),
  ('entry-4', 'account-card', -12, -89900, 'Campus Books', 'study.books', 'Rudin, second copy'),
  ('entry-5', 'account-cash', -9, -12000, 'Tea stall', 'food.chai', ''),
  ('entry-6', 'account-savings', -7, -148200, 'Green Basket', 'food.groceries', ''),
  ('entry-7', 'account-savings', -6, -45000, 'Metro card', 'transport.rail', 'Top-up'),
  ('entry-8', 'account-card', -4, -119900, 'Paper & Ink', 'study.stationery', 'Two ruled notebooks'),
  ('entry-9', 'account-savings', -2, -62000, 'Pharmacy', 'health.medicines', ''),
  ('entry-10', 'account-cash', -1, -18000, 'Canteen', 'food.eating_out', 'Lunch after the seminar'),
  ('entry-11', 'account-savings', 0, -26500, 'Print shop', 'study.stationery', 'Lecture notes');
select walk.money('money_entries', 'create_manual', name, jsonb_build_object('accountId', walk.id(account), 'valueOn', walk.on(days), 'amountMinor', minor,
  'merchantText', who, 'noteText', note) || coalesce((select jsonb_build_object('categoryId', c.id) from public.money_categories c where c.key = category), jsonb_build_object('categoryId', 'no category ' || category)))
  from walk_entries order by days, name \g /dev/null
select walk.money('money_obligations', 'create', name, patch || jsonb_build_object('dueOn', walk.on(days), 'accountId', walk.id(account))) from (values
  ('bill-1', 1, 'account-savings', '{"label": "Electricity", "amountMinor": 124000, "kind": "bill", "autopay": false}'::jsonb),
  ('bill-2', 3, 'account-savings', '{"label": "Mobile", "amountMinor": 34900, "kind": "bill", "autopay": true}'),
  ('bill-3', 9, 'account-savings', '{"label": "Room rent", "amountMinor": 1400000, "kind": "bill", "autopay": false}'),
  ('bill-4', 11, 'account-savings', '{"label": "Index fund, monthly", "amountMinor": 200000, "kind": "sip", "autopay": true}'),
  ('bill-5', 8, 'account-savings', '{"label": "Fellowship stipend", "amountMinor": 4200000, "kind": "income", "autopay": false}')) v(name, days, account, patch) \g /dev/null
select walk.money('money_series', 'create', 'series-1', jsonb_build_object('label', 'Fellowship stipend', 'kind', 'income', 'amountMinor', 4200000, 'cadence', 'monthly',
  'nextOn', walk.on(8), 'accountId', walk.id('account-savings'))) \g /dev/null
select walk.money('money_series', 'confirm', 'series-1', '{}', 1) \g /dev/null
select walk.money('money_envelopes', 'create', 'envelope-1', jsonb_build_object('label', 'Books and paper', 'period', to_char(walk.on(0), 'YYYY-MM'),
  'categoryId', (select id from public.money_categories where key = 'study.stationery'), 'budgetMinor', 250000, 'hard', false)) \g /dev/null
select walk.money('invest_goals', 'create', 'goal-1', jsonb_build_object('label', 'Six months of rent', 'targetMinor', 8400000, 'targetOn', walk.on(400),
  'allocatedMinor', 5000000, 'monthlyMinor', 300000, 'priority', 1)) \g /dev/null
select walk.money('money_wishlist', 'add', 'wish-1', jsonb_build_object('title', 'Desk lamp', 'amountMinor', 189900, 'checkOn', walk.on(5))) \g /dev/null
select walk.money('supply_items', 'create', name, patch || jsonb_build_object('observedOn', walk.on(days))) from (values
  ('supply-1', -10, '{"label": "Pens", "area": "Study", "unit": "pens", "quantity": "6", "reorderAt": 2}'::jsonb),
  ('supply-2', -3, '{"label": "Rice", "area": "Kitchen", "unit": "kg", "quantity": "3", "reorderAt": 1}')) v(name, days, patch) \g /dev/null
reset role;
