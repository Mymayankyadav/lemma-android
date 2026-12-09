import {BROWSER_PEEK_CONTEXT_READY_EVENT, BROWSER_PEEK_STATE_EVENT, type AppliedRuleChange, type LifeResult} from './contract.ts';
import {extendPlatformPort} from './port.ts';

declare const core: {
  readonly version: 1;
  discover(): {readonly kind: 'unsupported'; readonly methods: readonly []}
    | {readonly kind: 'legacy-android'; readonly methods: readonly ('timerClear' | 'shareTake')[]};
  native(): Promise<{timerClear(): Promise<void>; shareTake(): Promise<{items: string[]}>}>;
};
declare const appliedChange: AppliedRuleChange;

const port = extendPlatformPort(core);
const legacyPort: typeof core = port;
const rulesResult: Promise<LifeResult<'rulesSet'>> = port.life.rulesSet({
  changes: [{target: 'https://fixture.example', actionClass: 'read', decision: 'allow', scope: 'session'}],
});
const secureWindowResult: Promise<{readonly ok: boolean}> = port.life.setSecureWindow({enabled: true});
const appLockResult: Promise<{readonly authenticated: boolean}> = port.life.confirmAppLock();
const browserPeekResult: Promise<LifeResult<'browserPeek'>> = port.life.browserPeek({
  url: 'https://fixture.example/reference', mode: 'dock', from: 'tutor',
});
const browserPeekAvailable: Promise<boolean> = port.life.supports('browserPeek');
window.addEventListener(BROWSER_PEEK_STATE_EVENT, event => {
  const mode: 'dock' | 'float' | 'bubble' | 'full' | null = event.detail.mode;
  void mode;
});
window.addEventListener(BROWSER_PEEK_CONTEXT_READY_EVENT, event => {
  const destination: 'tutor' | 'notes' = event.detail.destination;
  void destination;
});
const searchResult: Promise<LifeResult<'browserSearchLocal'>> = port.life.browserSearchLocal({q: 'garden', limit: 5});
const suggestions: Promise<LifeResult<'browserSuggest'>> = port.life.browserSuggest({q: 'garden'});
const browserSettingsResult: Promise<LifeResult<'browserSettingsOpen'>> = port.life.browserSettingsOpen();
const browserTabResult: Promise<LifeResult<'browserOpenTab'>> = port.life.browserOpenTab({url: 'https://fixture.example'});

void legacyPort;
void rulesResult;
void secureWindowResult;
void appLockResult;
void browserPeekResult;
void browserPeekAvailable;
void searchResult;
void suggestions;
void browserSettingsResult;
void browserTabResult;

// @ts-expect-error Activation requires a local owner session binding.
void extendPlatformPort(core, {enabled: () => true});
// @ts-expect-error Only the native IMAP dialog takes the password.
void port.life.mailImapConnect({host: 'imap.fixture.example', port: 993, user: 'fixture', password: 'discard'});
// @ts-expect-error No bridge request carries page code.
void port.life.browserDrive({preset: 'research', code: 'discard'});
// @ts-expect-error Only the native owner session determines the signing context.
void port.life.rulesSet({changes: [{target: 'https://fixture.example', actionClass: 'read', decision: 'allow', scope: 'session', ownerId: 'fixture'}]});
// @ts-expect-error Returned changes may contain output-only policy and session proofs.
void port.life.rulesSet({changes: [appliedChange]});
// @ts-expect-error Loosening and tightening use B11's canonical decisions.
void port.life.rulesSet({changes: [{target: 'https://fixture.example', actionClass: 'read', decision: 'block', scope: 'all'}]});
// @ts-expect-error Approval durations come from the contract.
void port.life.approvalDecide({requestId: 'fixture', decision: 'allow', minutes: 5});
// @ts-expect-error The secure-window setting requires a boolean.
void port.life.setSecureWindow({enabled: 'true'});
// @ts-expect-error The app lock always uses the system prompt and takes no arguments.
void port.life.confirmAppLock({reason: 'fixture'});
// @ts-expect-error Secure-window failure has no LifeError field.
void port.life.setSecureWindow({enabled: false}).then(result => result.error);
// @ts-expect-error App-lock confirmation returns authentication status alone.
void port.life.confirmAppLock().then(result => result.ok);
// @ts-expect-error The mini browser only admits Personal tabs and has no profile selector.
void port.life.browserPeek({url: 'https://fixture.example', mode: 'float', from: 'reader', profile: 'private'});
// @ts-expect-error Drive is launched by the native mini-browser menu in the full browser.
void port.life.browserPeekSet({mode: 'drive'});
// @ts-expect-error Only a native owner action can grant page context consent.
void port.life.browserPeekContext({consented: true});
// @ts-expect-error Browser search cannot request a Private profile.
void port.life.browserSearchLocal({q: 'garden', limit: 5, private: true});
// @ts-expect-error Browser settings has no arguments.
void port.life.browserSettingsOpen({section: 'browser'});
// @ts-expect-error The background option requires a boolean.
void port.life.browserOpenTab({url: 'https://fixture.example', background: 'true'});
