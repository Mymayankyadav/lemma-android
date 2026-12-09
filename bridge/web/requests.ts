import {
  APPROVAL_DECISIONS,
  BROWSER_PEEK_MODES,
  BROWSER_PEEK_SIZES,
  BROWSER_PEEK_SOURCES,
  BROWSER_PRESETS,
  BROWSER_SEARCH_MAX_LIMIT,
  BROWSER_SEARCH_MAX_QUERY_LENGTH,
  HEALTH_TYPES,
  LOOKUP_MINUTES,
  RULE_ACTIONS,
  RULE_DECISIONS,
  RULE_SCOPES,
  type LifeMethod,
} from './contract.ts';

type WireValue = string | number | boolean | WireObject | WireValue[];
export interface WireObject { [key: string]: WireValue }

const invalid = Symbol('invalid_request');
type Parser = (value: unknown) => WireValue | undefined | typeof invalid;
type Shape = Readonly<Record<string, Parser>>;

const text: Parser = value => typeof value === 'string' ? value : invalid;
const boolean: Parser = value => typeof value === 'boolean' ? value : invalid;
const browserQuery: Parser = value => typeof value === 'string' && value.length <= BROWSER_SEARCH_MAX_QUERY_LENGTH
  ? value
  : invalid;
const browserLimit: Parser = value => typeof value === 'number' && Number.isInteger(value)
  && value >= 1 && value <= BROWSER_SEARCH_MAX_LIMIT ? value : invalid;
const port: Parser = value => typeof value === 'number' && Number.isInteger(value) && value > 0 && value <= 65535
  ? value
  : invalid;
const optional = (parser: Parser): Parser => value => value === undefined ? undefined : parser(value);
const oneOf = (values: readonly (string | number)[]): Parser => value => values.find(member => member === value) ?? invalid;

export function isBrowserPeekAddress(value: unknown): value is string {
  if (typeof value !== 'string' || /[\u0000-\u0020\u007f\\]|%(?![\da-f]{2})/i.test(value)) return false;
  const authority = /^https?:\/\/([^/?#]+)/i.exec(value)?.[1];
  if (!authority || /[@%]/.test(authority)) return false;
  try {
    const parsed = new URL(value);
    return parsed.hostname !== '' && parsed.port !== '0';
  } catch {
    return false;
  }
}

const browserPeekAddress: Parser = value => isBrowserPeekAddress(value) ? value : invalid;

function arrayOf(parser: Parser): Parser {
  return value => {
    if (!Array.isArray(value)) return invalid;
    const items: WireValue[] = [];
    for (let index = 0; index < value.length; index += 1) {
      const property = Object.getOwnPropertyDescriptor(value, index);
      if (!property || !('value' in property)) return invalid;
      const item = parser(property.value);
      if (item === invalid || item === undefined) return invalid;
      items.push(item);
    }
    return items;
  };
}

function readObject(shape: Shape, value: unknown): WireObject | typeof invalid {
  if (typeof value !== 'object' || value === null) return invalid;
  const prototype = Object.getPrototypeOf(value);
  if (prototype !== Object.prototype && prototype !== null) return invalid;
  if (Reflect.ownKeys(value).some(key => !Object.hasOwn(shape, key))) return invalid;
  const result: WireObject = {};
  for (const [key, parser] of Object.entries(shape)) {
    const property = Object.getOwnPropertyDescriptor(value, key);
    if (property && !('value' in property)) return invalid;
    const field = parser(property?.value);
    if (field === invalid) return invalid;
    if (field !== undefined) result[key] = field;
  }
  return result;
}

const empty = {};
const site = {site: text};
const apps = {apps: arrayOf(text)};
const shapes = {
  lifeCapabilities: empty,
  browserOpen: {url: optional(text), site: optional(text)},
  browserPeek: {url: browserPeekAddress, mode: oneOf(BROWSER_PEEK_MODES), from: oneOf(BROWSER_PEEK_SOURCES)},
  browserPeekSet: {mode: oneOf(BROWSER_PEEK_MODES), size: optional(oneOf(BROWSER_PEEK_SIZES))},
  browserPeekClose: empty,
  browserPeekContext: empty,
  browserSearchLocal: {q: browserQuery, limit: browserLimit},
  browserSuggest: {q: browserQuery},
  browserSettingsOpen: empty,
  browserOpenTab: {url: text, background: optional(boolean)},
  browserDrive: {task: optional(text), preset: oneOf(BROWSER_PRESETS)},
  browserWatch: empty,
  browserSessions: empty,
  browserStop: empty,
  siteConnect: site,
  siteForget: site,
  siteStatus: empty,
  rulesGet: empty,
  rulesSet: {changes: arrayOf(value => readObject({
    target: text,
    actionClass: oneOf(RULE_ACTIONS),
    decision: oneOf(RULE_DECISIONS),
    scope: oneOf(RULE_SCOPES),
  }, value))},
  lookupWindowStart: {clientId: text, sources: arrayOf(text), minutes: oneOf(LOOKUP_MINUTES)},
  lookupStop: empty,
  lookupStatus: empty,
  approvalsPending: empty,
  approvalDecide: {requestId: text, decision: oneOf(APPROVAL_DECISIONS), minutes: optional(oneOf(LOOKUP_MINUTES))},
  intakeSettings: empty,
  intakeSet: {activity: boolean, money: boolean, ...apps},
  openNotificationAccess: empty,
  openRestrictedSettingsHelp: empty,
  healthStatus: empty,
  healthRequest: {types: arrayOf(oneOf(HEALTH_TYPES)), background: boolean, history: boolean},
  usageStatus: empty,
  openUsageAccess: empty,
  usageSet: apps,
  memorySignals: {enabled: boolean, categories: arrayOf(text)},
  mailImapStatus: empty,
  mailImapConnect: {host: text, port, user: text},
  deviceRevokeSelf: empty,
  setSecureWindow: {enabled: boolean},
  confirmAppLock: empty,
} satisfies Record<LifeMethod, Shape>;

export const LIFE_METHODS: readonly LifeMethod[] = Object.freeze(Object.keys(shapes) as LifeMethod[]);

/** Reject unexpected fields and snapshot the approved wire data before the asynchronous handshake. */
export function readLifeRequest(method: LifeMethod, value: unknown): WireObject | undefined {
  try {
    const result = readObject(shapes[method], value === undefined ? empty : value);
    return result === invalid ? undefined : result;
  } catch {
    return undefined;
  }
}
