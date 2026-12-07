import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { readFileSync, mkdtempSync, appendFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, resolve, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '../../../..');
const source = readFileSync(join(root, 'scripts/build-community-android.sh'), 'utf8');

test('the actual staging archive includes the three installed AF1 members', () => {
    const command = source.match(/git -C "\$repo" archive "\$android_source" ([\s\S]*?)\| tar -xf/);
    assert.ok(command, 'the shipping archive command must remain inspectable');
    const paths = command[1].replace(/\\\n/g, ' ').trim().split(/\s+/);
    const archive = execFileSync('git', ['archive', 'HEAD', ...paths], { cwd: root, maxBuffer: 32 * 1024 * 1024 });
    const entries = new Set(execFileSync('tar', ['-tf', '-'], { input: archive, encoding: 'utf8' }).trim().split('\n'));
    for (const path of [
        'gateway/src/main/java/io/github/mymayankyadav/lemma/gateway/AndroidLifeGateway.java',
        'gateway/keys/src/main/java/io/github/mymayankyadav/lemma/gateway/keys/DeviceKeyGateway.java',
        'app/browser/session/src/main/java/io/github/mymayankyadav/lemma/browser/session/BrowserSessionPane.java',
        'app/browser/session/src/main/kotlin/io/github/mymayankyadav/lemma/browser/session/RetainedSessionSeat.kt',
        'app/browser/session/kit-guard.patch',
        'app/browser/session/kit-pages.patch',
        'app/browser/session/kit-site-access.patch',
        'app/browser/session/kit-site-access-visibility.patch',
        'app/browser/session/kit-site-access-navigation.patch',
        'app/browser/session/kit-owner-open.patch',
        'app/browser/session/src/kit/kotlin/org/lemma/browser/core/InstalledRuleEvaluation.kt',
        'app/browser/session/src/main/kotlin/io/github/mymayankyadav/lemma/browser/session/SiteAccessDependencyAdapter.kt',
        'app/browser/session/src/main/kotlin/io/github/mymayankyadav/lemma/browser/session/SiteAccessBinding.kt',
        'app/browser/session/src/main/kotlin/io/github/mymayankyadav/lemma/browser/session/SiteAccessTransport.kt',
        'app/browser/session/src/main/kotlin/io/github/mymayankyadav/lemma/browser/session/SiteAccessHistoryDialog.kt',
        'app/browser/src/canary/AndroidManifest.xml',
        'app/browser/src/canary/java/io/github/mymayankyadav/lemma/browser/SiteAccessSettingsProvider.java',
        'app/browser/src/canary/res/values/site_access.xml',
        'bridge/native/src/main/java/io/github/mymayankyadav/lemma/bridge/LifeBridgePlugin.java',
        'android/app/src/main/java/io/github/mymayankyadav/lemma/bridge/LifeBridgeFacade.java',
        'app/browser/session/src/main/java/io/github/mymayankyadav/lemma/browser/siteaccess/SiteAccessCoordinator.java',
        'app/browser/session/src/main/java/io/github/mymayankyadav/lemma/browser/siteaccess/SiteAccessApprovalSheet.java',
        'app/browser/session/src/main/java/io/github/mymayankyadav/lemma/browser/siteaccess/SiteGrantStore.java',
        'app/browser/session/src/main/java/io/github/mymayankyadav/lemma/browser/siteaccess/AndroidSiteGrantStore.java',
        'app/browser/session/src/main/java/io/github/mymayankyadav/lemma/browser/siteaccess/AndroidSiteAccessAudit.java',
        'app/browser/session/src/main/java/io/github/mymayankyadav/lemma/gateway/keys/AndroidSiteGrantSigner.java',
        'app/lookup/src/main/java/io/github/mymayankyadav/lemma/lookup/LookupService.java',
        'app/lookup/src/main/AndroidManifest.xml',
    ]) assert.ok(entries.has(path), `shipping archive omitted ${path}`);
});

test('current Kit preparation is reproducible and refuses modified guarded sources', {
    skip: !process.env.LEMMA_BROWSER_KIT_REPOSITORY && 'Set LEMMA_BROWSER_KIT_REPOSITORY to the pinned public Kit checkout',
}, () => {
    const cache = mkdtempSync(join(tmpdir(), 'af1-kit-cache-'));
    const preparer = join(root, 'app/browser/session/prepare-kit.sh');
    const prepare = () => spawnSync('bash', [preparer, cache, '--offline'], { cwd: root, encoding: 'utf8' });
    try {
        const first = prepare();
        assert.equal(first.status, 0, first.stderr);
        const checkout = first.stdout.trim();
        const pin = readFileSync(join(root, 'app/browser/kit.sha'), 'utf8').trim();
        assert.equal(execFileSync('git', ['rev-parse', 'HEAD'], { cwd: checkout, encoding: 'utf8' }).trim(), pin);
        assert.equal(prepare().stdout.trim(), checkout);
        for (const path of ['agent/StepRunner.kt', 'guard-extension/guard/src/main/kotlin/org/lemma/browser/guard/NetworkGuard.kt',
            'lookups/src/main/kotlin/org/lemma/browser/lookups/RecipeRuntime.kt']) {
            assert.ok(readFileSync(join(checkout, path), 'utf8').length > 0, `${path} must be supplied by the pinned Kit`);
        }
        appendFileSync(join(checkout, 'agent/StepRunner.kt'), '\n// changed after preparation\n');
        const tampered = prepare();
        assert.notEqual(tampered.status, 0);
        assert.match(tampered.stderr, /does not match the pinned source and patch/);
    } finally {
        rmSync(cache, { recursive: true, force: true });
    }
});
