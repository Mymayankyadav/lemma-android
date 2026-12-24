import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { readFileSync, mkdtempSync, appendFileSync, rmSync, existsSync, writeFileSync, readdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, resolve, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '../../../..');
const source = readFileSync(join(root, 'scripts/build-community-android.sh'), 'utf8');
const session = 'app/browser/session';
const browserKotlin = `${session}/src/main/kotlin/io/github/mymayankyadav/lemma/browser`;
const read = (path) => readFileSync(join(root, path), 'utf8');

test('the browser host instrumentation APK targets the app SDK', () => {
    assert.match(read('app/browser/build.gradle'),
        /^\s*testOptions\s*\{\s*targetSdk\s*=\s*rootProject\.ext\.targetSdkVersion\s*\}\s*$/m);
});

test('the Android 11/12 picker harness restores the previous platform Autofill service', () => {
    const directory = mkdtempSync(join(tmpdir(), 'a19-picker-'));
    const adb = join(directory, 'adb');
    const calls = join(directory, 'calls');
    const runner = join(root, session, 'test/run-password-fill-emulator.sh');
    const packageName = 'io.github.mymayankyadav.lemma.browser.test';
    try {
        writeFileSync(adb, String.raw`#!/usr/bin/env bash
printf '%s\n' "$*" >> "$A19_PICKER_CALLS"
case "$*" in
    get-serialno) echo emulator-5554 ;;
    'install -r -t fixture.apk'|'shell wm dismiss-keyguard') ;;
    'shell pm list instrumentation '*)
        echo 'instrumentation:${packageName}/io.github.mymayankyadav.lemma.browser.BrowserEntryInstrumentation (target=${packageName})'
        echo 'instrumentation:${packageName}/io.github.mymayankyadav.lemma.browser.session.fixture.PasswordFillInstrumentation (target=${packageName})' ;;
    'shell am get-current-user') echo 10 ;;
    'shell settings --user 10 get secure autofill_service') echo "$A19_PICKER_EXISTING" ;;
    'shell settings --user 10 put secure autofill_service '*|'shell settings --user 10 delete secure autofill_service') ;;
    'shell am instrument -w -r -e mode picker '*)
        if [[ $A19_PICKER_STATUS != 0 ]]; then exit "$A19_PICKER_STATUS"; fi
        printf 'A19_PASSWORD_PICKER_PASS\nINSTRUMENTATION_CODE: -1\n' ;;
    'shell am instrument -w -r '*)
        printf 'A19_PASSWORD_MANAGER_UNAVAILABLE_AND_STALE_TARGET_PASS\nINSTRUMENTATION_CODE: -1\n' ;;
    *) exit 2 ;;
esac
`, { mode: 0o700 });
        for (const [original, status, restoration] of [
            ['other/.Vault', 0, "put secure autofill_service 'other/.Vault'"],
            ['null', 1, 'delete secure autofill_service'],
        ]) {
            writeFileSync(calls, '');
            const result = spawnSync('bash', [runner, 'fixture.apk', '--picker'], { encoding: 'utf8', env: {
                ...process.env, ADB: adb, A19_PICKER_CALLS: calls, A19_PICKER_EXISTING: original,
                A19_PICKER_STATUS: String(status),
            } });
            assert.equal(result.status, status, result.stderr);
            const commands = readFileSync(calls, 'utf8').trimEnd().split('\n');
            const selected = commands.findIndex(command => command.endsWith('/io.github.mymayankyadav.lemma.browser.session.fixture.FixturePasswordVault'));
            const instrumented = commands.findIndex(command => command.includes('-e mode picker'));
            assert.ok(selected >= 0 && instrumented > selected);
            assert.equal(commands.at(-1), `shell settings --user 10 ${restoration}`);
        }
    } finally {
        rmSync(directory, { recursive: true, force: true });
    }
});

test('ordinary owner Autofill survives flag-off Drive, flag-on Watch and Drive takeover', () => {
    const host = read(`${browserKotlin}/session/GeckoKitSeat.kt`);
    const ports = read(`${browserKotlin}/securefill/BrowserPorts.kt`);
    const binding = read(`${browserKotlin}/session/BrowserSecureFillBinding.kt`);
    const patch = read(`${session}/kit-seat.patch`);

    // The rollout must be on even when an authenticated Drive binding owns the seat.
    assert.match(binding, /\{ BrowserSafetySettings\.featureEnabled\(context\) \}/);
    assert.match(host, /val supervised = ports\?\.ownsDriveAutofill\(\) == true/);
    assert.match(host, /deferOwnerPage = true, supervisedAutofill = supervised/);
    assert.match(host, /guarded\.explainUnverifiedClicks\(policy\.withSecureFill\(BrowserPorts\.secureFill \{ ports \}\)\)/);
    assert.match(host, /policy = installedPolicy/);
    assert.match(host, /Toast\.makeText\(activity, reason, Toast\.LENGTH_LONG\)\.show\(\)/);
    assert.match(host, /approvalAuthority = if \(supervised\) BrowserPorts\.approvalAuthority \{ ports \} else null/);
    // Watch uses the same Gecko seat but a Watch permit cannot own Drive ports.
    assert.match(binding, /fun current\(\): Boolean = !revoked && ownerPaymentCurrent\(\) && !siteAccessObscuresPage\(\)/);
    assert.match(binding, /\{ prepared\.policy\.siteAccess\?\.obscuresPage\(\) == true \}/);
    assert.match(binding, /fun ownerPaymentCurrent\(\): Boolean = enabled\(\) && permit\.mode\(\) == Mode\.DRIVE/);
    assert.match(binding, /bindings\[context\]\?\.takeIf \{ it\.current\(\) \}/);
    assert.match(host, /private var paymentBinding = BrowserSecureFillBinding\.current\(activity\)/);
    assert.match(host, /private var ports = paymentBinding\?\.let\(::openPorts\)/);
    assert.match(ports, /fun ownsDriveAutofill\(\): Boolean = !closed && binding\.current\(\)/);
    assert.equal(existsSync(join(root, `${browserKotlin}/securefill/SecureFillKitAdapter.kt`)), false);

    assert.match(patch, /private val supervisedAutofill: Boolean = false/);
    assert.match(patch, /if \(supervisedAutofill\) setAutofillSuppressed\(true\)/);
    assert.doesNotMatch(patch, /if \(deferOwnerPage\)[^\n]*[Aa]utofill/);
    // Retiring the host request must precede restoring the delegate and the view's original importance.
    assert.match(patch, /hostState\(state\)[\s\S]*?setAutofillSuppressed\(mode == DriveMode\.DRIVING \|\| mode == DriveMode\.WAITING_FOR_YOU\)/);
    assert.match(patch, /gecko\.setAutofillEnabled\(!suppress\)/);
    assert.match(patch, /if \(suppress\) View\.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS else ownerAutofillImportance/);
});

test('Drive calls the gateway for current A18 enrollment in both modes', () => {
    const approval = read(`${browserKotlin}/securefill/AndroidDriveApproval.kt`);
    assert.match(approval, /binding\.gateway\.registerDriveApprovalKey\(connection, replace, authorized\)/);
    assert.doesNotMatch(approval, /connection\.binding\(\)/);
});

test('the pane routes physical Stop through payment cleanup and the session Stop', () => {
    const pane = read(`${session}/src/main/java/io/github/mymayankyadav/lemma/browser/session/BrowserSessionPane.java`);
    assert.match(pane, /stop = button\("Stop", \(\) -> OwnerPaymentSignals\.stop\(activity, host::stop\)\)/);
});

test('a Stop that Core has not confirmed is sent again by the same owner on every reconcile', () => {
    const alarms = read(`${browserKotlin}/drive/WorkflowAlarms.kt`);
    const host = read(`${browserKotlin}/drive/AndroidWorkflowHost.kt`);
    const core = read('app/browser/src/canary/java/io/github/mymayankyadav/lemma/browser/features/CompanionRequest.kt');
    const phone = read('android/app/src/canary/java/io/github/mymayankyadav/lemma/CanaryLifeRuntime.java');
    // Process start, session changes, unlock and return to the app all end in refresh.
    assert.match(alarms, /fun refresh\(\) \{\s*update\(\)\s*sendStops\(\)\s*\}/);
    assert.match(alarms, /override fun onAvailable\(network: Network\) = sendStops\(\)/);
    assert.match(alarms, /androidWorkflowStops\(app, identity\)\.waiting\(run\) \}\.getOrDefault\(true\)/);
    assert.match(alarms, /val identity = owner\?\.takeIf \{ currentOwner\(\) \} \?: return@execute/);
    assert.match(alarms, /currentOwner\(\) && phone\.stopRun\(identity, it\.task, it\.run\)/);
    assert.match(host, /androidWorkflowStops\(context, binding\.owner\), System::currentTimeMillis\)/);
    assert.match(host, /runner\.syncStop\(\)\s*WorkflowAlarms\.sendStops\(\)/);
    assert.match(phone, /return CompanionCore\.stopWorkflow\(owner, task, run\);/);
    assert.match(core, /core\.current\(\)\?\.takeIf \{ it\.owner\(\)\.toString\(\) == owner \} \?: return false/);
});

test('a Stop for a whole task is kept on the phone before it is sent, and sent again until Core confirms it', () => {
    const features = 'app/browser/src/canary/java/io/github/mymayankyadav/lemma/browser/features';
    const alarms = read(`${browserKotlin}/drive/WorkflowAlarms.kt`);
    const begin = read(`${browserKotlin}/drive/workflow/WorkflowStops.kt`).match(/fun begin\([\s\S]*?\n    \}/)?.[0];
    assert.ok(begin, 'the first attempt must stay in one function');
    assert.ok(begin.indexOf('add(stop)') > 0 && begin.indexOf('add(stop)') < begin.indexOf('post(stop)'));
    assert.match(alarms, /androidWorkflowStops\(app, identity\)\.begin\(PendingStop\(task\)\) \{ phone\.stopTask\(identity, it\.task\) \}/);
    assert.match(alarms, /if \(result == StopAttempt\.WAITING\) sendStops\(\)/);
    assert.match(alarms, /if \(it\.wholeTask\) currentOwner\(\) && phone\.stopTask\(identity, it\.task\)/);
    assert.match(read(`${features}/DriveTaskController.kt`),
        /host\.stopTask = \{ task -> WorkflowAlarms\.stopTask\(channel\.owner, task\.value, ::stopAttempted\) \}/);
    assert.match(read('android/app/src/canary/java/io/github/mymayankyadav/lemma/CanaryLifeRuntime.java'),
        /return DriveTaskStop\.send\(app, gateway, owner, task\);/);
    assert.match(read(`${features}/DriveDeviceChannel.kt`),
        /core\.current\(\)\?\.takeIf \{ it\.owner\(\)\.toString\(\) == owner \} \?: return false/);
});

test('the Menu always leads to Drive, and the row opens the setup of the star', () => {
    const canary = 'app/browser/src/canary/java/io/github/mymayankyadav/lemma/browser';
    const activity = read(`${canary}/BrowserActivity.kt`);
    // Every new shell gets the row, also when the look is turned on later.
    assert.match(activity, /if \(v12Look\) takePictureInPictureRow\(shell\)\n\s+takeDriveTasksRow\(shell\)/);
    assert.match(activity, /DriveTasksRow\(\{ v12Look \}, ::afterMenu, \{\n\s+browser === shell && driveController\?\.openTasks\(shell\.parent\) == true/);
    assert.match(activity, /fun openMenuSetup\(mode: Mode\) = afterMenu \{ pane\.startSetup\(mode\) \}/);
    assert.match(read(`${canary}/features/DriveTaskController.kt`),
        /fun openTasks\(star: Any\?\): Boolean = available\(\) && star is CompanionBrowser && star\.openDriveTasks\(\)/);
    const patch = read('app/browser/session/kit-drive-entry.patch');
    assert.match(patch, /\+    fun openDriveTasks\(\): Boolean \{\n[\s\S]*\+        if \(expanded && !showingDriveTask\) showDriveSetup\(\)/);
});

test('the Private switch reaches the browser, and both ways into the browser decide a link with one function', () => {
    const main = 'app/browser/src/main/java/io/github/mymayankyadav/lemma/browser';
    const canary = 'app/browser/src/canary/java/io/github/mymayankyadav/lemma/browser';
    const activity = read(`${canary}/BrowserActivity.kt`);
    assert.match(activity, /shell\.setBrowserSettingsHost\(BrowserSettingsHost\(privateByDefaultAvailable = true\)\)/);
    assert.match(activity, /if \(BrowserLinks\.opensPrivate\(BrowserLinks\.newTabsPrivate\(this\), Build\.VERSION\.SDK_INT, incomingFromLemma\)\) \{\n\s+PersonalHandoffReceiver\.openPrivate\(this, address\)\n\s+\} else shell\.openPersonalLink\(address\)/);
    // The address of a VIEW always counts as another app's, whatever else the Intent carries.
    assert.match(activity, /val own = if \(launch\.standalone\(\)\) null else BrowserLinks\.takeOwn\(/);
    assert.match(activity, /incomingFromLemma = own != null/);
    assert.equal(activity.match(/incomingFromLemma = /g).length, 2);
    assert.match(read(`${main}/BrowserEntry.java`), /BrowserLinks\.opensPrivate\(BrowserLinks\.newTabsPrivate\(context\), Build\.VERSION\.SDK_INT, false\)/);
    const patch = read('app/browser/session/kit-private-default.patch');
    assert.match(patch, /\+    val privateByDefaultAvailable: Boolean = false,/);
});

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
        'app/browser/session/kit-go-open.patch',
        'app/browser/session/kit-drive-entry.patch',
        'app/browser/session/kit-private-default.patch',
        'app/browser/session/src/kit/kotlin/org/lemma/browser/core/InstalledRuleEvaluation.kt',
        'app/browser/session/src/kit/kotlin/org/lemma/browser/approvals/InstalledFileRule.kt',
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

test('Kit preparation applies every session patch once', () => {
    const preparer = read(`${session}/prepare-kit.sh`);
    const applied = [...preparer.matchAll(/"\$browser\/(kit-[a-z-]+\.patch)"/g)].map(match => match[1]);
    const present = readdirSync(join(root, session)).filter(name => /^kit-.*\.patch$/.test(name));
    assert.deepEqual([...applied].sort(), present.sort());
});

const kit = process.env.LEMMA_BROWSER_KIT_REPOSITORY;
const needsKit = { skip: !kit && 'Set LEMMA_BROWSER_KIT_REPOSITORY to the pinned public Kit checkout' };
// The Kit's own source at the pin, before a session patch.
const pinned = (path) => execFileSync('git', ['show', `${read('app/browser/kit.sha').trim()}:${path}`],
    { cwd: kit, encoding: 'utf8', maxBuffer: 8 * 1024 * 1024 });

test('custom controls keep both of their parts', needsKit, () => {
    // A click on a custom control and the page review of its words belong together.
    assert.match(pinned('agent/classify/DriveClassifier.kt'), /^.*val actionableRoles = setOf\([^)\n]*"clickable"\)$/m);
    assert.match(pinned('agent/classify/ReviewReferences.kt'),
        /^.*prepared\.role == "button" -> role == "clickable" && prepared\.type == "button" && name == prepared\.name$/m);
});

test('the build takes the adapter for the pinned Kit, and its page reader keeps the Kit\'s names', needsKit, () => {
    const build = read('app/browser/build.gradle');
    const signatures = [...build.match(/def journeySources = \[\n([\s\S]*?)\n\]/)[1].matchAll(/^    '([^']+)': '([^']+)',$/gm)];
    assert.equal(signatures.length, 12);
    for (const [, path, signature] of signatures) assert.ok(pinned(path).includes(signature), `${path}: ${signature}`);
    assert.match(pinned(signatures.at(-1)[1]), /fun mountWorkflowBar\(/);
    assert.match(build, /srcDir\(supportsJourneys \? 'session\/kit-b56' : 'session\/kit-b52'\)/);
    const entry = build.match(/def frameEntry = '''([\s\S]*?)'''/)[1];
    assert.match(entry, /name: entry\.masked === true \? pagePrivacy\.MASK : clean\(entry\.name \?\? ''\) \};$/);
    assert.equal(pinned('guard-extension/pagemap/lemma-page-map/page-map.js').split(entry).length, 2);
});

test('the seat asks the Kit\'s own rule for an approved file', () => {
    const host = read(`${browserKotlin}/session/GeckoKitSeat.kt`);
    assert.match(host, /approvedFileRule = driveTask\?\.let \{ approvedFileRule\(engine, it\.session\.toString\(\), inputs\) \}/);
    const rule = read(`${session}/src/kit/kotlin/org/lemma/browser/approvals/InstalledFileRule.kt`);
    assert.match(rule, /runCatching \{ rules\.allowsApprovedUpload\(origins\) \}\.getOrDefault\(false\)/);
});

test('current Kit preparation is reproducible and refuses modified guarded sources', needsKit, () => {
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
        for (const path of ['agent/StepRunner.kt', 'agent/approval/ApprovalFrame.kt', 'secure-fill/src/main/kotlin/SecureFill.kt',
            'secure-fill/src/main/java/org/mozilla/geckoview/LemmaAutofillNodeIdentity.java',
            'guard-extension/guard/src/main/kotlin/org/lemma/browser/guard/NetworkGuard.kt',
            'lookups/src/main/kotlin/org/lemma/browser/lookups/RecipeRuntime.kt']) {
            assert.ok(readFileSync(join(checkout, path), 'utf8').length > 0, `${path} must be supplied by the pinned Kit`);
        }
        const seat = readFileSync(join(checkout, 'approvals-ui/GeckoDriveSeat.kt'), 'utf8');
        assert.match(seat, /private fun setAutofillSuppressed\(suppress: Boolean\)/);
        // Check the installed primary constructor. Other overloads take a narrower DriveRulePolicy.
        assert.match(seat, /^class GeckoDriveSeat @JvmOverloads constructor\(\n(?:    [^\n]*\n)*?    policy: DrivePolicy,$/m);
        assert.match(seat, /else -> browser\.protectTaskPolicy\(policy, ::personalReadNeeded\)/);
        assert.match(seat, /fun runClassified\(\s*steps: List<DriveStep>, bindRenewed: \(DriveStep, DriveStep\) -> Boolean = \{ _, _ -> false \},\s*\) = runSteps\(steps, bindRenewed\)/);
        const chrome = readFileSync(join(checkout, 'approvals-ui/DriveChrome.kt'), 'utf8');
        assert.match(chrome, /button\("Stop", "Cancel payment handover and stop Drive", danger = true, press = stop\)/);
        assert.match(seat, /else resumeToDrive\(\)\s*\}, ::stopFromOwner, \{ id, choice -> runner\.decide/);
        assert.match(seat, /network\.observePayments\(boundary::gatewayRequest, boundary::ownerGateway, runner::stop\)/);
        assert.match(seat, /internal val hasOwnerPaymentPrompt: Boolean get\(\) = payment\?\.prompt != null/);
        const installed = read(`${session}/src/kit/kotlin/org/lemma/browser/core/InstalledDriveRuntime.kt`);
        assert.match(installed, /val hasPrompt = \{ seat\.hasOwnerPaymentPrompt \}\s+seat\.hostPaymentCurrent = current\s+installed\.ownerPaymentPrompt = hasPrompt/);
        assert.match(installed, /val keepCheckout = ownerPaymentPrompt\(\)/);
        const payment = readFileSync(join(checkout, 'agent/payment/DrivePaymentBoundary.kt'), 'utf8');
        assert.match(payment, /tab != null && ownerWindowCurrent\(\) && publishedCheckout\(\)\?\.tab === tab/);
        const classifier = readFileSync(join(checkout, 'agent/classify/DriveClassifier.kt'), 'utf8');
        assert.match(classifier, /val actionableRoles = setOf\([^)\n]*"clickable"\)/);
        const references = readFileSync(join(checkout, 'agent/classify/ReviewReferences.kt'), 'utf8');
        assert.match(references, /!latest\.entries\.getValue\(refs\[index\]\.ref\)\.describes\(bound\[index\]\.fields\)/);
        const coreBuild = readFileSync(join(checkout, 'browser-core/build.gradle'), 'utf8');
        assert.match(coreBuild, /apply from: new File\(projectDir\.parentFile, 'secure-fill\/build.gradle'\)/);
        appendFileSync(join(checkout, 'agent/StepRunner.kt'), '\n// changed after preparation\n');
        const tampered = prepare();
        assert.notEqual(tampered.status, 0);
        assert.match(tampered.stderr, /does not match the pinned source and patch/);
    } finally {
        rmSync(cache, { recursive: true, force: true });
    }
});
