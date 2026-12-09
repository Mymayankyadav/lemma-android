export const LIFE_BRIDGE_VERSION = 5;
export const LIFE_PLUGIN_NAME = 'LemmaLife';

export const LIFE_CAPABILITIES = [
  'browser', 'miniBrowser', 'browserWatch', 'browserDrive', 'lookups', 'rulesSigning',
  'activityIntake', 'moneyIntake', 'health', 'usage', 'imap', 'memorySignals',
  'approvals', 'deviceRevocation',
] as const;

export const LIFE_PERMISSIONS = ['granted', 'denied', 'not-asked', 'not-needed'] as const;
export const LIFE_ERRORS = [
  'unsupported', 'invalid_request', 'sign_in_required', 'authentication_failed',
  'state_changed', 'unavailable', 'consent_required',
] as const;

// The wire vocabulary follows the merged B11 engine and the A5 signing statement.
export const RULE_ACTIONS = [
  'navigate', 'read', 'download', 'field.edit', 'form.submit', 'upload',
  'account.sign_in', 'sensitive.input', 'send', 'account.create', 'order', 'payment',
] as const;
export const RULE_DECISIONS = ['blocked', 'ask-every-time', 'session-only', 'allow'] as const;

export const BROWSER_PRESETS = ['research', 'shopping', 'errands', 'custom'] as const;
export const BROWSER_PEEK_MODES = ['float', 'dock', 'bubble', 'full'] as const;
export const BROWSER_PEEK_SOURCES = ['tutor', 'reader', 'money', 'search', 'today', 'other'] as const;
export const BROWSER_PEEK_SIZES = ['small', 'medium', 'large'] as const;
export const BROWSER_PEEK_METHODS = ['browserPeek', 'browserPeekSet', 'browserPeekClose', 'browserPeekContext'] as const;
export const BROWSER_PEEK_STATE_EVENT = 'browserPeekState';
export const BROWSER_PEEK_CONTEXT_READY_EVENT = 'browserPeekContextReady';
export const BROWSER_PEEK_LAYOUT_PROPERTY = '--lemma-peek';
export const BROWSER_PEEK_LAYOUTS = ['none', 'dock-bottom', 'dock-side'] as const;
export const BROWSER_SEARCH_KINDS = ['tab', 'bookmark', 'history'] as const;
export const BROWSER_SEARCH_MAX_QUERY_LENGTH = 512;
export const BROWSER_SEARCH_MAX_LIMIT = 50;
export const LOOKUP_MINUTES = [15, 30, 60] as const;
export const APPROVAL_DECISIONS = ['allow', 'allow_once', 'deny'] as const;
export const RULE_SCOPES = ['all', 'session'] as const;
export const HEALTH_TYPES = ['sleep', 'steps', 'exercise'] as const;

export type LifeCapabilityName = (typeof LIFE_CAPABILITIES)[number];
export type LifePermission = (typeof LIFE_PERMISSIONS)[number];
export type LifeError = (typeof LIFE_ERRORS)[number];
export type RuleAction = (typeof RULE_ACTIONS)[number];
export type RuleDecision = (typeof RULE_DECISIONS)[number];

export interface LifeCapability {
  readonly available: boolean;
  readonly permission: LifePermission;
}

export interface LifeCapabilities {
  readonly bridgeVersion: typeof LIFE_BRIDGE_VERSION;
  readonly enabled: boolean;
  readonly capabilities: Readonly<Record<LifeCapabilityName, LifeCapability>>;
}

export interface RuleChange {
  readonly target: string;
  readonly actionClass: RuleAction;
  readonly decision: RuleDecision;
  readonly scope: (typeof RULE_SCOPES)[number];
}

export interface RuleProof {
  /** The exact ASCII statement signed by the phone, including the final LF. */
  readonly statement: string;
  readonly signatureBase64: string;
}

type UnsignedRuleChange = RuleChange & {
  readonly policyEdit?: never;
  readonly sessionException?: never;
};

export type AppliedRuleChange = UnsignedRuleChange | (RuleChange & {
  readonly policyEdit: RuleProof;
  readonly sessionException?: never;
}) | (RuleChange & {
  readonly scope: 'session';
  readonly policyEdit: RuleProof;
  readonly sessionException: RuleProof;
});

export interface RuleView {
  readonly target: string;
  readonly actionClass: RuleAction;
  readonly decision: RuleDecision;
  readonly source: 'fixed' | 'default' | 'group' | 'site' | 'session';
  readonly signedHere: boolean;
}

export type BrowserPeekMode = (typeof BROWSER_PEEK_MODES)[number];
export type BrowserPeekMethod = (typeof BROWSER_PEEK_METHODS)[number];
export type BrowserPeekLayout = (typeof BROWSER_PEEK_LAYOUTS)[number];

export type BrowserPeekState = {
  readonly mode: BrowserPeekMode;
  readonly tabId: string;
  readonly title: string;
  readonly url: string;
  readonly loading: boolean;
  readonly claude: 'none' | 'watch';
} | {
  readonly mode: null;
  readonly tabId: null;
  readonly title: null;
  readonly url: null;
  readonly loading: false;
  readonly claude: 'none';
};

export interface BrowserPeekContextReady {
  readonly destination: 'tutor' | 'notes';
}

export interface BrowserPeekContext {
  readonly title: string;
  readonly url: string;
  readonly selection?: string;
}

declare global {
  interface WindowEventMap {
    [BROWSER_PEEK_STATE_EVENT]: CustomEvent<BrowserPeekState>;
    [BROWSER_PEEK_CONTEXT_READY_EVENT]: CustomEvent<BrowserPeekContextReady>;
  }
}

interface BrowserSession {
  readonly id: string;
  readonly kind: 'watch' | 'drive';
  readonly state: 'waiting_for_chat' | 'active' | 'paused' | 'handed_over' | 'ended';
  readonly task: string;
  readonly client?: string;
  readonly endsAt: string;
}

export interface BrowserSearchResult {
  readonly kind: (typeof BROWSER_SEARCH_KINDS)[number];
  readonly url: string;
  readonly title: string;
}

interface LookupWindow {
  readonly clientId: string;
  readonly sources: readonly string[];
  readonly endsAt: string;
}

interface Approval {
  readonly id: string;
  readonly clientId: string;
  readonly sources: readonly string[];
  readonly expiresAt: string;
}

interface IntakeOptions {
  readonly activity: boolean;
  readonly money: boolean;
  readonly apps: readonly string[];
}

interface HealthOptions {
  readonly types: readonly (typeof HEALTH_TYPES)[number][];
  readonly background: boolean;
  readonly history: boolean;
}

interface LifeRequests {
  lifeCapabilities: undefined;
  browserOpen: {readonly url?: string; readonly site?: string};
  browserPeek: {
    readonly url: string;
    readonly mode: BrowserPeekMode;
    readonly from: (typeof BROWSER_PEEK_SOURCES)[number];
  };
  browserPeekSet: {readonly mode: BrowserPeekMode; readonly size?: (typeof BROWSER_PEEK_SIZES)[number]};
  browserPeekClose: undefined;
  browserPeekContext: undefined;
  browserSearchLocal: {readonly q: string; readonly limit: number};
  browserSuggest: {readonly q: string};
  browserSettingsOpen: undefined;
  browserOpenTab: {readonly url: string; readonly background?: boolean};
  browserDrive: {readonly task?: string; readonly preset: (typeof BROWSER_PRESETS)[number]};
  browserWatch: undefined;
  browserSessions: undefined;
  browserStop: undefined;
  siteConnect: {readonly site: string};
  siteForget: {readonly site: string};
  siteStatus: undefined;
  rulesGet: undefined;
  rulesSet: {readonly changes: readonly UnsignedRuleChange[]};
  lookupWindowStart: {
    readonly clientId: string;
    readonly sources: readonly string[];
    readonly minutes: (typeof LOOKUP_MINUTES)[number];
  };
  lookupStop: undefined;
  lookupStatus: undefined;
  approvalsPending: undefined;
  approvalDecide: {
    readonly requestId: string;
    readonly decision: (typeof APPROVAL_DECISIONS)[number];
    readonly minutes?: (typeof LOOKUP_MINUTES)[number];
  };
  intakeSettings: undefined;
  intakeSet: IntakeOptions;
  openNotificationAccess: undefined;
  openRestrictedSettingsHelp: undefined;
  healthStatus: undefined;
  healthRequest: HealthOptions;
  usageStatus: undefined;
  openUsageAccess: undefined;
  usageSet: {readonly apps: readonly string[]};
  memorySignals: {readonly enabled: boolean; readonly categories: readonly string[]};
  mailImapStatus: undefined;
  /** The native dialog is the only recipient of the password. */
  mailImapConnect: {readonly host: string; readonly port: number; readonly user: string};
  deviceRevokeSelf: undefined;
  setSecureWindow: {readonly enabled: boolean};
  confirmAppLock: undefined;
}

type Acknowledgement = Record<never, never>;

interface LifeResponses {
  lifeCapabilities: LifeCapabilities;
  browserOpen: Acknowledgement;
  browserPeek: {readonly shown: true; readonly tabId: string} | {readonly shown: false; readonly tabId: null};
  browserPeekSet: Acknowledgement;
  browserPeekClose: Acknowledgement;
  browserPeekContext: BrowserPeekContext;
  browserSearchLocal: {readonly results: readonly BrowserSearchResult[]};
  browserSuggest: {readonly suggestions: readonly string[]};
  browserSettingsOpen: Acknowledgement;
  browserOpenTab: Acknowledgement;
  browserDrive: Acknowledgement;
  browserWatch: Acknowledgement;
  browserSessions: {readonly sessions: readonly BrowserSession[]};
  browserStop: Acknowledgement;
  siteConnect: Acknowledgement;
  siteForget: Acknowledgement;
  siteStatus: {readonly sites: readonly {readonly site: string; readonly connected: boolean}[]};
  rulesGet: {readonly rules: readonly RuleView[]};
  rulesSet: {readonly applied: number; readonly changes: readonly AppliedRuleChange[]};
  lookupWindowStart: Acknowledgement;
  lookupStop: Acknowledgement;
  lookupStatus: {readonly window: LookupWindow | null};
  approvalsPending: {readonly requests: readonly Approval[]};
  approvalDecide: Acknowledgement;
  intakeSettings: IntakeOptions & {readonly notificationAccess: boolean};
  intakeSet: Acknowledgement;
  openNotificationAccess: Acknowledgement;
  openRestrictedSettingsHelp: Acknowledgement;
  healthStatus: LifeCapability & HealthOptions;
  healthRequest: LifeCapability & HealthOptions;
  usageStatus: {readonly access: boolean; readonly apps: readonly string[]};
  openUsageAccess: Acknowledgement;
  usageSet: Acknowledgement;
  memorySignals: Acknowledgement;
  mailImapStatus: {readonly connected: boolean};
  mailImapConnect: Acknowledgement;
  deviceRevokeSelf: Acknowledgement;
}

interface LifeSecurityResponses {
  setSecureWindow: {readonly ok: boolean};
  confirmAppLock: {readonly authenticated: boolean};
}

export type LifeMethod = keyof LifeRequests;
export type LifeSecurityMethod = keyof LifeSecurityResponses;
export type LifeFailure = {readonly ok: false; readonly error: LifeError};
type LifeResults = {
  [Method in keyof LifeResponses]: LifeFailure | ({readonly ok: true} & LifeResponses[Method]);
} & LifeSecurityResponses;
export type LifeResult<Method extends LifeMethod> = LifeResults[Method];

export type LifeBridge = {
  readonly [Method in LifeMethod]: (
    ...args: LifeRequests[Method] extends undefined ? [] : [options: LifeRequests[Method]]
  ) => Promise<LifeResult<Method>>;
} & {
  /** Availability requires both the installed promise and the native feature resource. */
  supports(method: BrowserPeekMethod): Promise<boolean>;
};
