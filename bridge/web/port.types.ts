import type {AppliedRuleChange, LifeResult} from './contract.ts';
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

void legacyPort;
void rulesResult;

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
