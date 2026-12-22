// The made-up person's workflows, in core's own plan format (contracts/v3/workflow-plan.schema.json).
const text = name => ({name, value_type: 'text', unit: 'none'});
const doc = name => ({name, value_type: 'document', unit: 'none'});
const from = (node_id, port) => ({kind: 'output', node_id, port});
const resource = (alias, kind, ports = []) => ({alias, kind, version: 1, grant_ref: `walk-${alias}`, ports});
const plan = (plan_id, fields) => ({
  protocol_version: 3, plan_version: 1, plan_id, revision: 1, input_schema: [], trigger: {kind: 'manual'}, resources: [], permitted_operations: [], output_schema: [],
  budgets: {steps: 100, loop_passes: 12, agent_calls: 4, read_retries: 2, repairs_per_failure: 1, reads: 10, captures: 3, approvals: 1, writes: 1, notifications: 3, deadline_ms: 3600000},
  on_missing: 'pause', on_failure: 'fail', ...fields,
});

const page = {name: 'reading', value_type: 'number', unit: 'seconds'};
const read = (node_id, alias, port) => ({kind: 'observe', node_id, effect: 'read', alias, outputs: [port], retries: 1});
const consult = (node_id, port, source) => ({kind: 'consult', node_id, effect: 'consult', alias: 'assistant', inputs: [{...port, source}], outputs: [text('message')],
  timeout_ms: 600000, on_timeout: 'pause'});
const save = (source, alias) => [
  {kind: 'transform', node_id: 'write_it_up', effect: 'none', operation: 'format_document', inputs: [{...text('notes'), source}], output: doc('summary')},
  {kind: 'stage', node_id: 'prepare_file', effect: 'stage', alias, document: from('write_it_up', 'summary'), expected_version: 1},
  {kind: 'request_approval', node_id: 'your_approval', effect: 'approval', staged_by: 'prepare_file', on_denied: 'fail', timeout_ms: 1200000, on_timeout: 'pause'},
  {kind: 'write', node_id: 'save_file', effect: 'write', alias, expected_version: 1, staged_by: 'prepare_file', approved_by: 'your_approval'},
];
const start = {kind: 'start', node_id: 'start', effect: 'none'};
const end = {kind: 'end', node_id: 'finish', effect: 'none', outputs: [{...doc('summary'), source: from('write_it_up', 'summary')}]};
const withAssistant = tab => [resource(tab, 'tab', [page]), resource('assistant', 'agent'), resource('task_files', 'workspace')];
const operations = ['read', 'consult', 'stage', 'approval', 'write'];

export const PLANS = {
  digest: plan('Morning_reading_digest', {
    trigger: {kind: 'calendar', zone: 'Asia/Kolkata', weekdays: [1, 2, 3, 4, 5], minute_of_day: 450, latest_minute: 480, active: 'skip', missed: 'keep_one'},
    resources: withAssistant('reading_page'), permitted_operations: operations, output_schema: [doc('summary')],
    root: {nodes: [start, read('read_the_page', 'reading_page', page), consult('choose_three', page, from('read_the_page', 'reading')),
      ...save(from('choose_three', 'message'), 'task_files'), end]},
  }),
  loans: plan('Library_loans_check', {
    trigger: {kind: 'calendar', zone: 'Asia/Kolkata', weekdays: [1], minute_of_day: 540, latest_minute: 600, active: 'skip', missed: 'skip'},
    root: {nodes: [start, {kind: 'end', node_id: 'finish', effect: 'none', outputs: []}]},
  }),
  grant: plan('Grant_form_upload', {
    resources: withAssistant('form_page'), permitted_operations: operations, output_schema: [doc('summary')],
    root: {nodes: [start, read('read_the_form', 'form_page', page), consult('check_the_file', page, from('read_the_form', 'reading')),
      ...save(from('check_the_file', 'message'), 'task_files'), end]},
  }),
};

/** The plans as rows the seed's SQL reads. */
export const plansSql = () => `create table if not exists walk.plan(name text primary key, body jsonb not null);
grant select on walk.plan to authenticated, service_role;
${Object.entries(PLANS).map(([name, body]) => `insert into walk.plan values ('${name}', $walk$${JSON.stringify(body)}$walk$) on conflict (name) do update set body = excluded.body;`).join('\n')}
`;
