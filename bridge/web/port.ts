import {
  BROWSER_PEEK_METHODS,
  BROWSER_SEARCH_KINDS,
  LIFE_BRIDGE_VERSION,
  LIFE_CAPABILITIES,
  LIFE_ERRORS,
  LIFE_PERMISSIONS,
  LIFE_PLUGIN_NAME,
  RULE_ACTIONS,
  RULE_DECISIONS,
  RULE_SCOPES,
  type AppliedRuleChange,
  type BrowserPeekMethod,
  type BrowserSearchResult,
  type LifeBridge,
  type LifeCapabilities,
  type LifeFailure,
  type LifeMethod,
  type LifeResult,
  type LifeSecurityMethod,
  type RuleProof,
} from './contract.ts';
import {isBrowserPeekAddress, LIFE_METHODS, readLifeRequest, type WireObject} from './requests.ts';

type CoreCapabilities =
  | {readonly kind: 'unsupported'; readonly methods: readonly []}
  | {readonly kind: 'legacy-android'; readonly methods: readonly string[]};

/** The OS-L4 PlatformPort shape. Type inference retains Core's actual native and discovery types. */
export interface CorePlatformPort<Native extends object, Capabilities extends CoreCapabilities> {
  readonly version: 1;
  discover(): Capabilities;
  native(): Promise<Native>;
}

export interface PlatformPortWithLife<Native extends object, Capabilities extends CoreCapabilities>
  extends CorePlatformPort<Native, Capabilities> {
  readonly life: LifeBridge;
}

interface LifePortOptions {
  readonly enabled: () => boolean;
  /** A local session identity protects both sides of the asynchronous native dispatch. */
  readonly ownerSession: () => string | null;
}

type NativePromise = (plugin: string, method: LifeMethod, options: WireObject) => Promise<unknown>;
type LifeCapacitor = {
  readonly isNativePlatform?: () => boolean;
  readonly getPlatform?: () => string;
  readonly PluginHeaders?: unknown;
  readonly nativePromise?: NativePromise;
};
type LifeWindow = Window & {
  readonly androidBridge?: {
    readonly postMessage?: unknown;
    readonly addEventListener?: unknown;
    readonly removeEventListener?: unknown;
  };
  readonly Capacitor?: LifeCapacitor;
};
type Transport = {
  readonly host: LifeWindow;
  readonly capacitor: LifeCapacitor;
  readonly send: NativePromise;
  readonly ownerSession: string | null;
};
type WireSuccess = Record<string, unknown> & {readonly ok: true};

const unsupported = Object.freeze({ok: false, error: 'unsupported'} as const);
const unavailable = Object.freeze({ok: false, error: 'unavailable'} as const);
const invalidRequest = Object.freeze({ok: false, error: 'invalid_request'} as const);
const stateChanged = Object.freeze({ok: false, error: 'state_changed'} as const);
const securityResponseFields = {setSecureWindow: 'ok', confirmAppLock: 'authenticated'} as const;
const POLICY_EDIT_DOMAIN = 'org.lemma.browser.rules/policy-edit/v1';
const SESSION_EXCEPTION_DOMAIN = 'org.lemma.browser.rules/class-relaxation/v1';
const BASE64 = /^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/;

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function isSecurityMethod(method: LifeMethod): method is LifeSecurityMethod {
  return Object.hasOwn(securityResponseFields, method);
}

function isBrowserPeekMethod(method: LifeMethod): method is BrowserPeekMethod {
  return BROWSER_PEEK_METHODS.some(candidate => candidate === method);
}

function securityResult(method: LifeSecurityMethod, success: boolean): LifeResult<LifeSecurityMethod> {
  return method === 'setSecureWindow' ? {ok: success} : {authenticated: success};
}

function methodFailure(method: LifeMethod, failure: LifeFailure): LifeResult<LifeMethod> {
  return isSecurityMethod(method) ? securityResult(method, false) : failure;
}

function advertised(capacitor: LifeCapacitor, method: LifeMethod): boolean {
  if (!Array.isArray(capacitor.PluginHeaders)) return false;
  const headers = capacitor.PluginHeaders.filter(header => isRecord(header) && header.name === LIFE_PLUGIN_NAME);
  if (headers.length !== 1 || !Array.isArray(headers[0].methods)) return false;
  const entries = headers[0].methods.filter((entry: unknown) => isRecord(entry) && entry.name === method);
  return entries.length === 1 && entries[0].rtype === 'promise';
}

function getTransport(
  core: CorePlatformPort<object, CoreCapabilities>,
  options: LifePortOptions | undefined,
  method: LifeMethod,
): Transport | undefined {
  try {
    if (!options || options.enabled() !== true || typeof options.ownerSession !== 'function'
      || typeof window === 'undefined') return undefined;
    const host = window as LifeWindow;
    if (host.top !== host || host.location.origin !== 'https://localhost'
      || !host.location.pathname.startsWith('/lemma/')) return undefined;
    if (core.discover().kind !== 'legacy-android') return undefined;
    const capacitor = host.Capacitor;
    if (typeof host.androidBridge?.postMessage !== 'function' || typeof capacitor?.nativePromise !== 'function'
      || capacitor.isNativePlatform?.() !== true || capacitor.getPlatform?.() !== 'android'
      || !advertised(capacitor, method)) return undefined;
    if (isBrowserPeekMethod(method) && (typeof host.androidBridge.addEventListener !== 'function'
      || typeof host.androidBridge.removeEventListener !== 'function')) return undefined;
    const ownerSession = options.ownerSession();
    if (ownerSession !== null && (typeof ownerSession !== 'string' || ownerSession.length === 0)) return undefined;
    return {host, capacitor, send: capacitor.nativePromise, ownerSession};
  } catch {
    return undefined;
  }
}

function sameTransport(current: Transport | undefined, initial: Transport): current is Transport {
  return current !== undefined && current.host === initial.host && current.capacitor === initial.capacitor
    && current.send === initial.send;
}

function readRuleProof(value: unknown, domain: string): RuleProof | undefined {
  if (!isRecord(value)) return undefined;
  const {statement, signatureBase64} = value;
  if (typeof statement !== 'string' || /[^\x20-\x7e\n]/.test(statement)
    || typeof signatureBase64 !== 'string' || signatureBase64.length < 12
    || signatureBase64.length > 96 || signatureBase64.length % 4 !== 0
    || !BASE64.test(signatureBase64)) return undefined;
  // Each version carries fourteen ASCII lines with a final LF. Keep the signed bytes intact.
  const lines = statement.split('\n');
  if (lines.length !== 15 || lines[0] !== domain || lines[14] !== '') return undefined;
  return {statement, signatureBase64};
}

function readAppliedChanges(response: Record<string, unknown>, request: WireObject): LifeResult<'rulesSet'> {
  const {applied, changes} = response;
  if (typeof applied !== 'number' || !Array.isArray(changes) || applied !== changes.length
    || !Array.isArray(request.changes) || applied > request.changes.length) return unavailable;

  const remaining = [...request.changes];
  const accepted: AppliedRuleChange[] = [];
  for (const change of changes) {
    if (!isRecord(change)) return unavailable;
    const {target, policyEdit, sessionException} = change;
    const actionClass = RULE_ACTIONS.find(action => action === change.actionClass);
    const decision = RULE_DECISIONS.find(value => value === change.decision);
    const scope = RULE_SCOPES.find(value => value === change.scope);
    if (typeof target !== 'string' || !actionClass || !decision || !scope) return unavailable;
    const index = remaining.findIndex(current => isRecord(current) && current.target === target
      && current.actionClass === actionClass && current.decision === decision && current.scope === scope);
    if (index === -1) return unavailable;
    remaining.splice(index, 1);

    const appliedChange = {target, actionClass, decision, scope};
    if (policyEdit === undefined && sessionException === undefined) {
      accepted.push(appliedChange);
      continue;
    }

    const edit = readRuleProof(policyEdit, POLICY_EDIT_DOMAIN);
    if (!edit) return unavailable;
    if (sessionException === undefined) {
      accepted.push({...appliedChange, policyEdit: edit});
      continue;
    }

    const exception = readRuleProof(sessionException, SESSION_EXCEPTION_DOMAIN);
    if (scope !== 'session' || !exception) return unavailable;
    accepted.push({...appliedChange, scope, policyEdit: edit, sessionException: exception});
  }
  return {ok: true, applied, changes: accepted};
}

function readBrowserPeekReply(method: BrowserPeekMethod, response: Record<string, unknown>): WireSuccess | LifeFailure {
  const size = Object.keys(response).length;
  switch (method) {
    case 'browserPeek': {
      const {shown, tabId} = response;
      const hasTab = shown === true && typeof tabId === 'string' && tabId.length > 0;
      const noTab = shown === false && tabId === null;
      return size === 3 && (hasTab || noTab) ? {ok: true, shown, tabId} : unavailable;
    }
    case 'browserPeekContext': {
      const {title, url, selection} = response;
      if (typeof title !== 'string' || !isBrowserPeekAddress(url)) return unavailable;
      if (selection === undefined && size === 3) return {ok: true, title, url};
      return typeof selection === 'string' && size === 4 ? {ok: true, title, url, selection} : unavailable;
    }
    case 'browserPeekSet':
    case 'browserPeekClose':
      return size === 1 ? {ok: true} : unavailable;
  }
}

function readBrowserSearchResults(response: WireSuccess, limit: unknown): LifeResult<'browserSearchLocal'> {
  if (!Array.isArray(response.results) || typeof limit !== 'number' || response.results.length > limit) return unavailable;
  const results: BrowserSearchResult[] = [];
  for (const result of response.results) {
    if (!isRecord(result) || typeof result.url !== 'string' || typeof result.title !== 'string') return unavailable;
    const kind = BROWSER_SEARCH_KINDS.find(candidate => candidate === result.kind);
    if (!kind) return unavailable;
    results.push({kind, url: result.url, title: result.title});
  }
  return {ok: true, results};
}

function readBrowserSuggestions(response: WireSuccess): LifeResult<'browserSuggest'> {
  if (!Array.isArray(response.suggestions)) return unavailable;
  const suggestions: string[] = [];
  for (const suggestion of response.suggestions) {
    if (typeof suggestion !== 'string') return unavailable;
    suggestions.push(suggestion);
  }
  return {ok: true, suggestions};
}

async function dispatch(
  transport: Transport,
  method: Exclude<LifeMethod, LifeSecurityMethod>,
  body: WireObject,
): Promise<WireSuccess | LifeFailure> {
  try {
    const response = await transport.send.call(transport.capacitor, LIFE_PLUGIN_NAME, method, body);
    if (!isRecord(response)) return unavailable;
    if (response.ok === true) {
      if (isBrowserPeekMethod(method)) return readBrowserPeekReply(method, response);
      const success = {...response, ok: true} as const;
      switch (method) {
        case 'rulesSet': return readAppliedChanges(success, body);
        case 'browserSearchLocal': return readBrowserSearchResults(success, body.limit);
        case 'browserSuggest': return readBrowserSuggestions(success);
        case 'browserSettingsOpen':
        case 'browserOpenTab': return {ok: true};
        default: return success;
      }
    }
    const error = LIFE_ERRORS.find(candidate => candidate === response.error);
    return response.ok === false && error && (error !== 'consent_required' || method === 'browserPeekContext')
      ? {ok: false, error} : unavailable;
  } catch {
    return unavailable;
  }
}

async function dispatchSecurity(
  transport: Transport,
  method: LifeSecurityMethod,
  body: WireObject,
): Promise<LifeResult<LifeSecurityMethod>> {
  try {
    const response = await transport.send.call(transport.capacitor, LIFE_PLUGIN_NAME, method, body);
    const key = securityResponseFields[method];
    if (isRecord(response)) {
      const prototype = Object.getPrototypeOf(response);
      const keys = Reflect.ownKeys(response);
      if ((prototype === Object.prototype || prototype === null) && keys.length === 1 && keys[0] === key) {
        const field = Object.getOwnPropertyDescriptor(response, key);
        return securityResult(method, field?.enumerable === true && field.value === true);
      }
    }
  } catch {
    // A rejected or invalid native reply fails closed.
  }
  return securityResult(method, false);
}

async function capabilities(transport: Transport): Promise<LifeResult<'lifeCapabilities'>> {
  const result = await dispatch(transport, 'lifeCapabilities', {bridgeVersion: LIFE_BRIDGE_VERSION});
  if (!result.ok) return result;
  if (result.bridgeVersion !== LIFE_BRIDGE_VERSION || typeof result.enabled !== 'boolean'
    || !isRecord(result.capabilities)) return unsupported;
  const entries: [string, LifeCapabilities['capabilities'][keyof LifeCapabilities['capabilities']]][] = [];
  for (const name of LIFE_CAPABILITIES) {
    const capability = result.capabilities[name];
    if (!isRecord(capability) || typeof capability.available !== 'boolean') return unsupported;
    const permission = LIFE_PERMISSIONS.find(candidate => candidate === capability.permission);
    if (!permission) return unsupported;
    entries.push([name, {available: capability.available, permission}]);
  }
  const fields = Object.fromEntries(entries) as LifeCapabilities['capabilities'];
  return {ok: true, bridgeVersion: LIFE_BRIDGE_VERSION, enabled: result.enabled, capabilities: fields};
}

/** Add Life without replacing Core's existing version, discovery, or native adapter. */
export function extendPlatformPort<Native extends object, Capabilities extends CoreCapabilities>(
  core: CorePlatformPort<Native, Capabilities>,
  options?: LifePortOptions,
): PlatformPortWithLife<Native, Capabilities> {
  async function invoke(method: LifeMethod, input?: unknown): Promise<LifeResult<LifeMethod>> {
    const transport = getTransport(core, options, 'lifeCapabilities');
    if (!transport) return methodFailure(method, unsupported);
    const argumentsOnWire = readLifeRequest(method, input);
    if (!argumentsOnWire) return methodFailure(method, invalidRequest);
    const status = await capabilities(transport);
    if (!status.ok) return methodFailure(method, status);
    const current = getTransport(core, options, method);
    if (!sameTransport(current, transport)) return methodFailure(method, unsupported);
    if (current.ownerSession !== transport.ownerSession) return methodFailure(method, stateChanged);
    if (method === 'lifeCapabilities') return status;
    if (!status.enabled || (isBrowserPeekMethod(method) && !status.capabilities.miniBrowser.available)) {
      return methodFailure(method, unsupported);
    }
    // The matching contract version determines each method's success payload.
    const result = isSecurityMethod(method)
      ? await dispatchSecurity(current, method, argumentsOnWire)
      : await dispatch(current, method, argumentsOnWire) as LifeResult<LifeMethod>;
    const settled = getTransport(core, options, method);
    if (!sameTransport(settled, current)) return methodFailure(method, unsupported);
    return settled.ownerSession === current.ownerSession ? result : methodFailure(method, stateChanged);
  }

  async function supports(method: BrowserPeekMethod): Promise<boolean> {
    if (!isBrowserPeekMethod(method)) return false;
    const transport = getTransport(core, options, 'lifeCapabilities');
    if (!transport || !sameTransport(getTransport(core, options, method), transport)) return false;
    const status = await capabilities(transport);
    const current = getTransport(core, options, method);
    return status.ok && status.enabled && status.capabilities.miniBrowser.available
      && sameTransport(current, transport) && current.ownerSession === transport.ownerSession;
  }

  const life = Object.fromEntries(LIFE_METHODS.map(method => [
    method,
    isSecurityMethod(method)
      ? (input?: unknown) => invoke(method, input).catch(() => securityResult(method, false))
      : (input?: unknown) => invoke(method, input),
  ])) as Omit<LifeBridge, 'supports'>;
  return {
    version: core.version,
    discover: () => core.discover(),
    native: () => core.native(),
    life: Object.freeze(Object.assign(life, {supports})),
  };
}
