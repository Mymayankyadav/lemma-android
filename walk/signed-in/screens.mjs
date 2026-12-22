// The signed-in walk's screen list (screens.json): what an entry may say. The walk checks the list before it starts
// anything, so a new entry with a slip is a clear message and not a walk that stops half way.
import {readFileSync} from 'node:fs';

/** One verb per step. The words are explained in walk/README.md, "The signed-in walk". */
export const VERBS = {
  hash: 'text', click: 'control', select: 'option', show: 'text', page: 'text', menu: 'text', tap: 'control', see: 'control', scroll: 'control',
  press: 'control', type: 'typed', key: 'text', finger: 'flag', task: 'text', shot: 'picture', wait: 'number',
};
export const KEYS = {back: 4, enter: 66, home: 3};
/** Which windows a picture shows: the emulator's screen, or the app's own drawing of a protected window. */
export const PROCESSES = {screen: '', app: '', private: ':lemma_private'};
export const TASK_ACTS = ['fill'];

const text = value => typeof value === 'string' && value.length > 0;
const control = value => value && typeof value === 'object' && (text(value.id) || text(value.name)) && Object.keys(value).every(key => ['id', 'name', 'timeout', 'optional'].includes(key));
const valid = {
  text, control, flag: value => value === true, number: value => Number.isInteger(value) && value > 0 && value <= 30_000,
  option: value => text(value?.label) && text(value?.option),
  typed: value => control(value?.into) && text(value?.text),
  picture: value => /^[a-z0-9-]{1,60}$/.test(value?.id ?? '') && text(value?.name) && (value.of === undefined || value.of in PROCESSES),
};

/** Everything wrong with the list, as sentences; empty when it can be walked. */
export function listProblems(list) {
  const problems = [];
  const screens = new Set(), pictures = new Set();
  for (const [index, screen] of (list.screens ?? []).entries()) {
    const who = screen.id ?? `entry ${index + 1}`;
    if (!/^[a-z0-9-]{1,50}$/.test(screen.id ?? '')) problems.push(`${who}: the id must be lower-case words joined by "-"`);
    if (screens.has(screen.id)) problems.push(`${who}: the id is used twice`);
    if (!text(screen.name)) problems.push(`${who}: no name`);
    for (const need of screen.needs ?? []) if (!screens.has(need)) problems.push(`${who}: needs "${need}", which is not an earlier entry`);
    screens.add(screen.id);
    if (!Array.isArray(screen.steps) || !screen.steps.some(step => step.shot)) problems.push(`${who}: no step takes a picture`);
    for (const step of screen.steps ?? []) {
      const verbs = Object.keys(step);
      if (verbs.length !== 1 || !(verbs[0] in VERBS)) { problems.push(`${who}: a step has one verb out of ${Object.keys(VERBS).join(', ')}: ${JSON.stringify(step)}`); continue; }
      const [verb] = verbs, value = step[verb];
      if (!valid[VERBS[verb]](value)) problems.push(`${who}: "${verb}" cannot read ${JSON.stringify(value)}`);
      else if (verb === 'key' && !(value in KEYS)) problems.push(`${who}: unknown key "${value}"`);
      else if (verb === 'task' && !TASK_ACTS.includes(value)) problems.push(`${who}: unknown task step "${value}"`);
      else if (verb === 'shot') {
        if (pictures.has(value.id)) problems.push(`${who}: the picture "${value.id}" is taken twice`);
        pictures.add(value.id);
      }
    }
  }
  for (const entry of list.unreached ?? []) if (!text(entry.name) || !text(entry.why)) problems.push(`unreached "${entry.name ?? entry.id}": say what it is and why the walk cannot reach it`);
  if (!screens.size) problems.push('the list names no screen');
  return problems;
}
export const readList = (file = new URL('./screens.json', import.meta.url)) => JSON.parse(readFileSync(file, 'utf8'));

/** The entries to walk: all, or those named with --only and what they need. */
export function chosen(list, only) {
  if (!only) return list.screens;
  const wanted = new Set(only.split(','));
  for (const screen of [...list.screens].reverse()) if (wanted.has(screen.id)) for (const need of screen.needs ?? []) wanted.add(need);
  return list.screens.filter(screen => wanted.has(screen.id));
}
