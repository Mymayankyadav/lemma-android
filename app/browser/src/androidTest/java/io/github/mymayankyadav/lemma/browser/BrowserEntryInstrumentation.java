package io.github.mymayankyadav.lemma.browser;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.TextView;
import io.github.mymayankyadav.lemma.browser.mini.A35MiniV12Instrumentation;
import io.github.mymayankyadav.lemma.browser.mini.MiniBlankPanelInstrumentation;
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserHostInstrumentation;
import io.github.mymayankyadav.lemma.browser.mini.MiniKitInstrumentation;
import io.github.mymayankyadav.lemma.browser.mini.PersonalBrowserSession;
import io.github.mymayankyadav.lemma.browser.session.A32PaneLookInstrumentation;
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionPane;
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost;
import io.github.mymayankyadav.lemma.browser.session.InstalledBrowserGateway;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway;
import io.github.mymayankyadav.lemma.gateway.CommandGateway;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.lemma.browser.core.InstalledDriveRuntime;
import org.lemma.browser.shell.ManualTabView;
import org.lemma.browser.shell.profiles.PersonalHandoff;
import org.lemma.browser.shell.tabs.TabDatabase;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;

/** Exercises Android's real filters and the Kit instance that receives each launch. */
public final class BrowserEntryInstrumentation extends Instrumentation {
    private static final String FIXTURE_PACKAGE = "io.github.mymayankyadav.lemma.browser.test";
    private static final int MAX_TABS = 24;

    private BrowserEntryShards.Plan shard;
    private String shardProblem;
    /** browser-device's tests input: only these steps, in suite order; null runs the suite or the shard as before. */
    private List<String> tests;
    private String testsProblem;
    private boolean miniHostRan;
    private boolean blankPanelRan;

    /** A40: one named step of the suite. browser-device can run the steps as shards. */
    private interface Body {
        void run() throws Exception;
    }

    private record Step(String name, Body body) {}

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        try {
            shard = BrowserEntryShards.parse(argument(arguments, "numShards"), argument(arguments, "shardIndex"),
                    argument(arguments, "shardOffset"));
        } catch (IllegalArgumentException invalid) {
            shardProblem = invalid.getMessage();
        }
        try {
            tests = BrowserEntryShards.parseTests(argument(arguments, "tests"));
        } catch (IllegalArgumentException invalid) {
            testsProblem = invalid.getMessage();
        }
        start();
    }

    private static String argument(Bundle arguments, String name) {
        return arguments == null ? null : arguments.getString(name);
    }

    /** The whole suite, in the order it has always run. A new fixture adds one step here. */
    private List<Step> suite() {
        return List.of(
                new Step("filtersResolveToTheBrowser", this::filtersResolveToTheBrowser),
                new Step("internationalLinksPreserveTheirOrigin",
                        BrowserEntryInstrumentation::internationalLinksPreserveTheirOrigin),
                new Step("missingLifeContractKeepsTheMountedBrowserManual",
                        this::missingLifeContractKeepsTheMountedBrowserManual),
                new Step("linksPreservePersonalTabs", this::linksPreservePersonalTabs),
                new Step("BrowserStateInstrumentation", () -> BrowserStateInstrumentation.run(this)),
                new Step("A26MediaInstrumentation", () -> A26MediaInstrumentation.run(this)),
                new Step("A26MenuHooksInstrumentation", () -> A26MenuHooksInstrumentation.run(this)),
                new Step("CompanionHostInstrumentation", () -> CompanionHostInstrumentation.run(this)),
                new Step("A23SearchInstrumentation", () -> A23SearchInstrumentation.run(this)),
                new Step("unavailableNativeGatewayCompletesWithoutMounting",
                        this::unavailableNativeGatewayCompletesWithoutMounting),
                new Step("A32PaneLookInstrumentation", () -> A32PaneLookInstrumentation.run(this)),
                new Step("A32BrowserLookInstrumentation", () -> A32BrowserLookInstrumentation.run(this)),
                new Step("A37ProfilesInstrumentation", () -> A37ProfilesInstrumentation.run(this)),
                new Step("MiniBrowserHostInstrumentation", () -> miniHostRan = MiniBrowserHostInstrumentation.run(this)),
                new Step("MiniKitInstrumentation", () -> MiniKitInstrumentation.run(this)),
                new Step("A35MiniV12Instrumentation", () -> A35MiniV12Instrumentation.run(this)),
                new Step("sharedTabKeepsATypedDraft", () -> BrowserStateInstrumentation.runShared(this)),
                new Step("A58BrowserStartInstrumentation", () -> A58BrowserStartInstrumentation.run(this)),
                // Last, so that a kit regression here cannot hide the results above.
                new Step("MiniBlankPanelInstrumentation",
                        () -> blankPanelRan = MiniBlankPanelInstrumentation.run(this)));
    }

    @Override
    public void onStart() {
        Bundle result = new Bundle();
        try {
            require(FIXTURE_PACKAGE.equals(getTargetContext().getPackageName()), "Expected the dedicated test package");
            if (shardProblem != null) throw new IllegalArgumentException("Invalid shard arguments: " + shardProblem);
            if (testsProblem != null) throw new IllegalArgumentException("Invalid tests argument: " + testsProblem);
            if (tests != null && shard != null) throw new IllegalArgumentException("tests cannot be sharded");
            List<Step> steps = suite();
            List<String> names = new ArrayList<>();
            for (Step step : steps) names.add(step.name());
            List<String> selected = tests != null ? BrowserEntryShards.focus(names, tests)
                    : shard == null ? names : BrowserEntryShards.select(names, shard.count, shard.index, shard.offset);
            if (shard != null) Log.w(BrowserEntryShards.TAG, BrowserEntryShards.planLine(shard, names, selected));
            if (tests != null) Log.w(BrowserEntryShards.TAG, BrowserEntryShards.focusLine(names, selected));
            // Keep going (Mayank, 16 Dec 2026): a failed step no longer hides the steps after it. Every selected step runs,
            // each failure is recorded with its reason, and the run fails at the end with all of them. Whatever a failed
            // step left open is closed before the next step, so a later failure is that step's own.
            List<BrowserEntryShards.Failure> failures = new ArrayList<>();
            for (Step step : steps) {
                // After a failure, record what Gecko state the next selected step inherits (classes and counts
                // only). Kept above the selection guard: CI's device run adds its START/END lines at that guard.
                if (!failures.isEmpty() && selected.contains(step.name())) BrowserIdle.census("before " + step.name());
                if (!selected.contains(step.name())) continue;
                long started = SystemClock.uptimeMillis();
                try {
                    step.body().run();
                    if (logsSteps()) {
                        Log.w(BrowserEntryShards.TAG, "pass index=" + logIndex() + " step=" + step.name() + " ms="
                                + (SystemClock.uptimeMillis() - started));
                    }
                } catch (Exception | AssertionError failure) {
                    failures.add(new BrowserEntryShards.Failure(step.name(), Log.getStackTraceString(failure)));
                    if (logsSteps()) {
                        Log.e(BrowserEntryShards.TAG, "fail index=" + logIndex() + " step=" + step.name());
                        Log.e(BrowserEntryShards.TAG, BrowserEntryShards.reasonLine(logIndex(), step.name(), failure));
                    }
                    String leftOpen = closeLeftoverActivities(step.name());
                    BrowserIdle.census("after failed " + step.name());
                    if (leftOpen != null) {
                        // The device is in an unknown state: running more steps would only report this step again.
                        failures.add(new BrowserEntryShards.Failure("cleanup-after-" + step.name(), leftOpen));
                        if (logsSteps()) {
                            Log.e(BrowserEntryShards.TAG, "stop index=" + logIndex() + " after=" + step.name() + " " + leftOpen);
                        }
                        break;
                    }
                }
            }
            if (!failures.isEmpty()) {
                result.putString(REPORT_KEY_STREAMRESULT, BrowserEntryShards.failureReport(failures));
                finish(Activity.RESULT_CANCELED, result);
                return;
            }
            if (tests != null) {
                result.putString(REPORT_KEY_STREAMRESULT, "A40_TESTS_PASS " + String.join(", ", selected));
                finish(Activity.RESULT_OK, result);
                return;
            }
            if (shard != null) {
                result.putString(REPORT_KEY_STREAMRESULT, "A40_SHARD_PASS shard " + shard.index + " of " + shard.count
                        + " (offset " + shard.offset + "): " + String.join(", ", selected));
                finish(Activity.RESULT_OK, result);
                return;
            }
            result.putString(REPORT_KEY_STREAMRESULT, "A7_PASS browser filters, cold links, warm links and tab capacity\n"
                    + "A8_INSTALLED_PASS personal form/history restoration, session setup and closed Core update state\n"
                    + "A26_FEATURES_PASS Personal media, menu hooks and Companion host\n"
                    + "A23_SEARCH_PASS native Personal tabs and Room search, Private isolation and background selection\n"
                    + "A35_V12_PASS no options button in the v12 look, the app rows at the end of the kit menu and the Owner gate\n"
                    + "A32_V12_PASS Menu rows for Picture-in-picture, Watch and Drive, the v12 session pane and the look switch\n"
                    + (blankPanelRan ? "AB58_PASS nothing native over the workspace on a cold start or after closing a restored "
                    + "tab, and only the restored bubble on a relaunch\n" : "")
                    + (miniHostRan ? "A24_HOST_PASS native/Capture ordering, WebView sizing, and Owner consent"
                    : "A24_HOST_B39_ABSENT the pinned build has no MiniBrowserView"));
            finish(Activity.RESULT_OK, result);
        } catch (Exception | AssertionError failure) {
            // Setup failures only: a failed step is recorded above, with the others.
            if (logsSteps()) {
                Log.e(BrowserEntryShards.TAG, "fail index=" + logIndex() + " step=-");
            }
            result.putString(REPORT_KEY_STREAMRESULT, "A7_FAIL " + Log.getStackTraceString(failure));
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    /** A shard and a tests run write LemmaShard pass and fail lines for browser-device; a plain run writes none. */
    private boolean logsSteps() {
        return shard != null || tests != null || testsProblem != null;
    }

    /** A tests run is one leg, so its lines carry index 0. */
    private int logIndex() {
        return shard != null ? shard.index : 0;
    }

    /** Activities of the test package that are created and not yet destroyed, in creation order. */
    private final List<Activity> liveActivities = new ArrayList<>();

    @Override
    public void callActivityOnCreate(Activity activity, Bundle icicle) {
        synchronized (liveActivities) { liveActivities.add(activity); }
        super.callActivityOnCreate(activity, icicle);
    }

    @Override
    public void callActivityOnCreate(Activity activity, Bundle icicle, android.os.PersistableBundle persistentState) {
        synchronized (liveActivities) { liveActivities.add(activity); }
        super.callActivityOnCreate(activity, icicle, persistentState);
    }

    @Override
    public void callActivityOnDestroy(Activity activity) {
        super.callActivityOnDestroy(activity);
        synchronized (liveActivities) { liveActivities.remove(activity); }
    }

    /**
     * After a failed step: finish every activity it left open and wait until Android has destroyed them, within the
     * same 20 seconds that the suite's UI waits use. Returns null when nothing is left, or what is still open.
     */
    private String closeLeftoverActivities(String failedStep) {
        List<Activity> open;
        synchronized (liveActivities) { open = new ArrayList<>(liveActivities); }
        if (open.isEmpty()) return null;
        runOnMainSync(() -> { for (Activity activity : open) if (!activity.isFinishing()) activity.finish(); });
        long deadline = SystemClock.uptimeMillis() + 20_000;
        boolean busy = false;
        while (SystemClock.uptimeMillis() < deadline) {
            // Bounded: a main thread that never goes idle must not hold the suite until the job limit.
            // Once it has missed the deadline (and been reported), keep checking without waiting for idle.
            if (!busy) {
                busy = !BrowserIdle.tryAwait(this, "cleanup after " + failedStep, deadline - SystemClock.uptimeMillis());
            }
            synchronized (liveActivities) { if (liveActivities.isEmpty()) return null; }
            SystemClock.sleep(100);
        }
        List<String> left = new ArrayList<>();
        synchronized (liveActivities) { for (Activity activity : liveActivities) left.add(activity.getClass().getName()); }
        return "activities still open after the failed step: " + String.join(", ", left);
    }

    /** Run this fixture on API 26/30 as well as current Android: failedFuture is only API 31+. */
    private void unavailableNativeGatewayCompletesWithoutMounting() throws Exception {
        require(AndroidLifeGateway.instance() == null, "The dedicated browser fixture unexpectedly installed Life");
        var mounts = new AtomicInteger();
        var address = new AtomicReference<String>();
        try (var nativeGateway = new InstalledBrowserGateway(getTargetContext(), address::get,
                (binding, current) -> {
                    mounts.incrementAndGet();
                    return CompletableFuture.completedFuture(kotlin.Unit.INSTANCE);
                }, () -> kotlin.Unit.INSTANCE, () -> kotlin.Unit.INSTANCE)) {
            var chat = new BrowserSessionHost.Setup(CommandGateway.Mode.DRIVE, UUID.randomUUID(), UUID.randomUUID(),
                    "Read the selected page", "research", false);
            for (String unavailable : new String[] {null, "about:blank", "http://example.com/", "https://owner@example.com/"}) {
                address.set(unavailable);
                require(!nativeGateway.hasStartPage(), "The gateway admitted an unusable start page");
                requireFailure(nativeGateway.start(chat), IllegalStateException.class);
            }
            address.set("https://example.com/");
            require(nativeGateway.hasStartPage(), "The gateway did not admit a selected HTTPS page");
            requireFailure(nativeGateway.start(chat), BrowserSessionHost.UpdateRequired.class);
            for (var mode : new CommandGateway.Mode[] {CommandGateway.Mode.WATCH, CommandGateway.Mode.DRIVE}) {
                var setup = new BrowserSessionHost.Setup(mode, null, null, "Read the selected page", "research", false);
                requireFailure(nativeGateway.start(setup), BrowserSessionHost.UpdateRequired.class);
            }
            var permit = new CommandGateway.Permit(CommandGateway.Mode.WATCH, UUID.randomUUID(), null, null,
                    1, java.time.Instant.now().plusSeconds(900));
            requireFailure(nativeGateway.resume(new BrowserSessionHost.Started(permit, null)), IllegalStateException.class);
            require(mounts.get() == 0, "Unavailable native requests mounted an authorized seat");
        }
    }

    private static void requireFailure(CompletableFuture<?> request, Class<? extends Throwable> expected) throws Exception {
        try {
            request.get(2, TimeUnit.SECONDS);
            throw new AssertionError("Unavailable native request succeeded");
        } catch (ExecutionException failure) {
            require(expected.isInstance(failure.getCause()), "Wrong unavailable native request failure");
        }
    }

    /** B29 imports the B7 file on the first Room open. Reset both between isolated fixture launches. */
    static void resetFixturePersonalTabs(Context context) throws IOException {
        require(FIXTURE_PACKAGE.equals(context.getPackageName()), "Expected the dedicated test package");
        // The standalone browser fixture runs before MiniKitInstrumentation enables its in-process registry.
        require(PersonalBrowserSession.INSTANCE.activeRegistry() == null, "A live mini registry owns the fixture tabs");
        var directory = context.getNoBackupFilesDir().toPath();
        var room = directory.resolve(TabDatabase.FILE_NAME).toFile();
        if (room.exists() && !SQLiteDatabase.deleteDatabase(room)) throw new IOException("Could not reset fixture tab database");
        Files.deleteIfExists(directory.resolve("manual-personal-tabs.v1"));
    }

    /** lemma-android #50: on an edge-to-edge screen the session pane ends above the gesture bar, not under it. */
    private static void paneClearsTheGestureBar(View pane) {
        var insets = pane.getRootWindowInsets();
        if (android.os.Build.VERSION.SDK_INT < 30 || insets == null) return;
        int bar = insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom;
        int[] at = new int[2];
        pane.getLocationInWindow(at);
        require(at[1] + pane.getHeight() <= pane.getRootView().getHeight() - bar,
                "The session pane sits under the gesture bar");
    }

    private void missingLifeContractKeepsTheMountedBrowserManual() throws IOException {
        resetFixturePersonalTabs(getTargetContext());
        var launcher = new Intent(getTargetContext(), BrowserActivity.class).setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        var video = new ByteArrayOutputStream();
        try (var input = getContext().getAssets().open("a26/lecture.mp4")) {
            byte[] buffer = new byte[4096];
            for (int n; (n = input.read(buffer)) != -1;) video.write(buffer, 0, n);
        }
        var activity = (BrowserActivity) startActivitySync(launcher);
        try (var fixture = new A26MediaLoopback(video.toByteArray())) {
            awaitUi(() -> find(activity.findViewById(android.R.id.content), ManualTabView.class,
                    shell -> shell.isShown()) != null, "The cold browser did not mount its manual shell");
            awaitUi(() -> {
                var pane = find(activity.findViewById(android.R.id.content), BrowserSessionPane.class, view -> true);
                if (pane == null || !pane.visibleAndUnlocked()) return false;
                var startWatch = label(pane, "Watch with Claude");
                if (startWatch == null) return false;
                paneClearsTheGestureBar(pane);
                startWatch.performClick();
                var task = find(pane, EditText.class, view -> true);
                require(task != null, "The installed browser did not show session setup");
                task.setText("Read the selected page");
                var start = label(pane, "Start");
                require(start != null && start.performClick(), "The installed browser could not submit setup");
                return true;
            }, "The mounted Watch control did not become available");
            runOnMainSync(() -> {
                View content = activity.findViewById(android.R.id.content);
                require(label(content, "Open an HTTPS page in this browser") != null
                                && label(content, "Watch and Drive need a Lemma update") == null,
                        "Blank-page Start reached Core or discarded the setup");
            });
            String selected = fixture.getAddress();
            openFixture(this, activity, fixture, linkIntent(selected), () -> awaitAddress(activity, selected));
            awaitUi(() -> {
                View content = activity.findViewById(android.R.id.content);
                var pane = find(content, BrowserSessionPane.class, view -> true);
                if (pane == null || !pane.visibleAndUnlocked()) return false;
                var continueSetup = label(pane, "Continue setup");
                require(continueSetup != null && continueSetup.performClick(), "Page selection discarded setup");
                require(label(pane, "Read the selected page") instanceof EditText, "Page selection discarded the task");
                var start = label(pane, "Start");
                require(start != null && start.performClick(), "The installed browser could not retry setup");
                return true;
            }, "The selected page did not return to the browser");
            awaitUi(() -> {
                View content = activity.findViewById(android.R.id.content);
                if (label(content, "Watch and Drive need a Lemma update") == null) return false;
                require(find(content, ManualTabView.class, shell -> shell.isShown()) != null,
                        "Unavailable Core replaced the personal shell");
                require((activity.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) == 0,
                        "Unavailable Core held the browser awake");
                require(label(content, "Copy") == null, "Unavailable Core rendered an attach code");
                return true;
            }, "The unavailable Life runtime did not display an update state");
        } finally {
            runOnMainSync(activity::finish);
            waitForIdleSync();
        }
    }

    private void filtersResolveToTheBrowser() {
        PackageManager packages = getTargetContext().getPackageManager();
        String appId = getTargetContext().getPackageName();
        // Owner, 11 Dec 2026 (lemma-android #47): one Lemma icon. The alias is no launcher entry, but it still opens
        // the browser when started explicitly (the dock and the long-press shortcut open BrowserEntrance).
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(appId);
        require(packages.queryIntentActivities(launcher, 0).stream().noneMatch(resolved ->
            List.of(BrowserActivity.class.getName(), BrowserEntrance.class.getName()).stream().anyMatch(name ->
                name.equals(resolved.activityInfo.targetActivity) || name.equals(resolved.activityInfo.name))),
            "The browser has a launcher icon");
        Intent alias = new Intent(Intent.ACTION_MAIN).setClassName(appId, appId + ".LemmaBrowserLauncher");
        var aliasResolved = packages.resolveActivity(alias, 0);
        require(aliasResolved != null && BrowserEntrance.class.getName().equals(aliasResolved.activityInfo.targetActivity)
            && "Lemma Browser".contentEquals(aliasResolved.loadLabel(packages)), "Browser alias did not resolve");

        for (String scheme : new String[] {"http", "https"}) {
            Intent link = linkIntent(scheme + "://example.invalid/");
            var resolved = packages.resolveActivity(link, PackageManager.MATCH_DEFAULT_ONLY);
            require(resolved != null && BrowserEntrance.class.getName().equals(resolved.activityInfo.name),
                scheme + " link did not resolve to BrowserEntrance");
            // A54: the entrance has no task of its own. Both installed windows use the application task.
            require(resolved.activityInfo.taskAffinity == null || resolved.activityInfo.taskAffinity.isEmpty(),
                "The entrance has a task of its own");
        }
        var window = packages.resolveActivity(new Intent().setClassName(appId, BrowserActivity.class.getName()), 0);
        require(window != null && appId.equals(window.activityInfo.taskAffinity), "Wrong browser task affinity");
        require(window.activityInfo.launchMode == ActivityInfo.LAUNCH_SINGLE_TOP, "The browser window is not singleTop");
        var privateWindow = packages.resolveActivity(new Intent().setClassName(appId, "org.lemma.browser.shell.PrivateWindowActivity"), 0);
        require(privateWindow != null && appId.equals(privateWindow.activityInfo.taskAffinity)
                && privateWindow.activityInfo.launchMode == ActivityInfo.LAUNCH_SINGLE_TOP, "Private is outside the app task");
        require("android.permission.DUMP".equals(window.activityInfo.permission), "Other apps can start the browser window");
    }

    private void linksPreservePersonalTabs() throws IOException {
        Path tabs = getTargetContext().getNoBackupFilesDir().toPath().resolve("manual-personal-tabs.v1");
        resetFixturePersonalTabs(getTargetContext());
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread fixture = new Thread(() -> serveFixture(server), "browser-entry-fixture");
            fixture.setDaemon(true);
            fixture.start();
            String origin = "http://127.0.0.1:" + server.getLocalPort();
            coldAndWarmLinksPreservePersonalTabs(tabs, origin);
            linksAtCapacityReuseTheSelectedTab(tabs, origin);
        } finally {
            resetFixturePersonalTabs(getTargetContext());
        }
    }

    private void coldAndWarmLinksPreservePersonalTabs(Path tabs, String origin) throws IOException {
        String original = origin + "/original";
        String cold = origin + "/cold";
        String warm = origin + "/warm";
        String encoded = origin + "/encoded?query=one%20two#details";

        BrowserActivity initial = openLink(original);
        try {
            awaitAddress(initial, original);
        } finally {
            runOnMainSync(initial::finish);
            BrowserIdle.await(this, "Personal links after first launch");
        }

        BrowserActivity restored = openLink(cold);
        try {
            require(restored != initial, "Cold link reused the finished activity");
            awaitAddress(restored, cold);
            require(BrowserEntry.open(getTargetContext(), warm), "The explicit warm browser launch failed");
            awaitAddress(restored, warm);
            String snapshot = new String(Files.readAllBytes(tabs), StandardCharsets.UTF_8);
            for (String address : new String[] {original, cold, warm}) {
                require(snapshot.contains("\t" + address + "\n"), "Missing saved tab for " + address);
            }
            require(BrowserEntry.open(getTargetContext(), encoded), "The encoded warm browser launch failed");
            awaitAddress(restored, encoded);
            String privateSnapshot = new String(Files.readAllBytes(tabs), StandardCharsets.UTF_8);
            require(!privateSnapshot.contains("?query=") && !privateSnapshot.contains("#details"),
                "The browser persisted a query or fragment from the external URL");
            startsByNameReachTheWindow(restored, origin + "/named");
        } finally {
            closeBeforeReset(restored, "Personal links after cold and warm launches");
        }
    }

    private void linksAtCapacityReuseTheSelectedTab(Path tabs, String origin) throws IOException {
        int selectedIndex = 12;
        String selectedId = new UUID(0, selectedIndex).toString();
        String selectedAddress = origin + "/saved/" + selectedIndex;
        List<String> rows = new ArrayList<>();
        for (int index = 0; index < MAX_TABS; index++) {
            rows.add(new UUID(0, index) + "\t" + origin + "/saved/" + index);
        }
        String seeded = "lemma-tabs-v1\t1\t" + selectedId + "\t" + MAX_TABS + "\n" + String.join("\n", rows) + "\n";
        resetFixturePersonalTabs(getTargetContext());
        Files.write(tabs, seeded.getBytes(StandardCharsets.UTF_8));

        Intent launcher = new Intent(getTargetContext(), BrowserActivity.class)
            .setAction(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        BrowserActivity activity = (BrowserActivity) startActivitySync(launcher);
        try {
            awaitAddress(activity, selectedAddress);
            String incoming = origin + "/incoming-at-capacity";
            require(BrowserEntry.open(getTargetContext(), incoming), "The browser launch at capacity failed");
            awaitAddress(activity, incoming);

            List<String> saved = Files.readAllLines(tabs, StandardCharsets.UTF_8);
            require(saved.size() == MAX_TABS + 1, "The browser changed the tab count at capacity");
            String[] header = saved.get(0).split("\t", -1);
            require(header.length == 4 && selectedId.equals(header[2]) && Integer.toString(MAX_TABS).equals(header[3]),
                "The browser changed the saved selection or count at capacity");
            rows.set(selectedIndex, selectedId + "\t" + incoming);
            require(rows.equals(saved.subList(1, saved.size())), "The browser changed other tabs at capacity");
        } finally {
            closeBeforeReset(activity, "Personal links after launch at capacity");
        }
    }

    /**
     * An idle main thread does not mean that Android has destroyed the finished browser. Until then it can still open
     * its tab database. After a reset that open creates an empty one, and the next launch skips the B7 file.
     */
    private void closeBeforeReset(BrowserActivity activity, String stage) {
        runOnMainSync(activity::finish);
        BrowserIdle.await(this, stage);
        awaitUi(activity::isDestroyed, stage + ": the browser did not close");
    }

    private static void internationalLinksPreserveTheirOrigin() {
        String address = BrowserIntent.webAddress("https://faß.example/lesson");
        require("https://xn--fa-hia.example/lesson".equals(address), "The link changed to a different origin");
    }

    /** A failed DNS load has no actionable tab address. Learn the existing fixture's exact ephemeral leaf in a
     * detached session, then send the link. Only ACTION_VIEW can change the selected tab. */
    static void openFixture(Instrumentation instrumentation, Activity activity, A26MediaLoopback fixture, Intent link,
            Runnable awaitSelected) {
        var probe = new AtomicReference<GeckoSession>();
        try {
            instrumentation.runOnMainSync(() -> {
                var session = new GeckoSession(new GeckoSessionSettings.Builder().contextId("personal").build());
                probe.set(session);
                session.setNavigationDelegate(new GeckoSession.NavigationDelegate() {});
                session.setContentDelegate(new GeckoSession.ContentDelegate() {
                    @Override public void onTitleChange(GeckoSession source, String title) {
                        if (!"A26 media ready".equals(title) || source != probe.get()) return;
                        source.setContentDelegate(null);
                        instrumentation.getTargetContext().startActivity(link);
                    }
                });
                session.open(InstalledDriveRuntime.INSTANCE.personalRuntime(activity));
                session.setActive(true);
                fixture.load(session);
            });
            awaitSelected.run();
        } finally {
            instrumentation.runOnMainSync(() -> {
                var session = probe.getAndSet(null);
                if (session != null && session.isOpen()) session.close();
            });
        }
    }

    /** Sends a link as another app does. The entrance passes it on, so the window that opens is awaited by its name. */
    private BrowserActivity openLink(String address) {
        ActivityMonitor window = addMonitor(BrowserActivity.class.getName(), null, false);
        try {
            getTargetContext().startActivity(linkIntent(address));
            Activity opened = waitForMonitorWithTimeout(window, 20_000);
            require(opened instanceof BrowserActivity, "The link did not open the browser window");
            return (BrowserActivity) opened;
        } finally {
            removeMonitor(window);
        }
    }

    /** A54: adb starts the window by name, as the phone walk does. It reaches the open window and hands it nothing else. */
    private void startsByNameReachTheWindow(BrowserActivity open, String address) throws IOException {
        String start = "am start -W -n " + getTargetContext().getPackageName() + "/" + BrowserActivity.class.getName();
        shell(start + " -a " + Intent.ACTION_VIEW + " -d " + address);
        awaitAddress(open, address);
        for (String forged : new String[] {" -a " + PersonalHandoff.ACTION, " -a " + PersonalHandoff.ACTION + " --es org.lemma.browser.personalHandoff x",
                " -a " + Intent.ACTION_VIEW + " -d content://example.invalid/x", " --es " + BrowserRequest.KEY + " x"}) {
            shell(start + forged);
            awaitAddress(open, address);
            require(!open.isFinishing(), "A forged start closed the browser window");
        }
    }

    private void shell(String command) throws IOException {
        try (var output = new ParcelFileDescriptor.AutoCloseInputStream(getUiAutomation().executeShellCommand(command))) {
            var bytes = new ByteArrayOutputStream();
            for (int next = output.read(); next != -1; next = output.read()) bytes.write(next);
            String text = bytes.toString(StandardCharsets.UTF_8.name());
            require(!text.contains("Exception") && !text.contains("Error"), "adb could not start the browser window");
        }
    }

    private Intent linkIntent(String address) {
        return new Intent(Intent.ACTION_VIEW, Uri.parse(address))
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .setPackage(getTargetContext().getPackageName());
    }

    private void awaitAddress(BrowserActivity activity, String address) {
        awaitUi(() -> {
            ManualTabView shell = find(activity.findViewById(android.R.id.content), ManualTabView.class, view -> true);
            if (shell == null) return false;
            ManualTabView.SelectedTab selected = shell.selectedPersonalTab();
            return selected != null && address.equals(selected.getAddress());
        }, "The expected browser task did not receive " + address);
    }

    private void awaitUi(java.util.function.BooleanSupplier condition, String failure) {
        AtomicBoolean matched = new AtomicBoolean();
        long deadline = SystemClock.uptimeMillis() + 20_000;
        while (SystemClock.uptimeMillis() < deadline) {
            runOnMainSync(() -> matched.set(condition.getAsBoolean()));
            if (matched.get()) return;
            SystemClock.sleep(100);
        }
        throw new AssertionError(failure);
    }

    private static TextView label(View root, String text) {
        return find(root, TextView.class, view -> view.isShown() && text.contentEquals(view.getText()));
    }

    static <T extends View> T find(View root, Class<T> type, Predicate<T> matches) {
        if (type.isInstance(root) && matches.test(type.cast(root))) return type.cast(root);
        if (root instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                T result = find(group.getChildAt(index), type, matches);
                if (result != null) return result;
            }
        }
        return null;
    }

    public static void serveFixture(ServerSocket server) {
        serveFixture(server, "<!doctype html><title>Browser entry test</title>");
    }

    public static void serveFixture(ServerSocket server, String html) {
        byte[] response = ("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nConnection: close\r\n\r\n"
            + html).getBytes(StandardCharsets.UTF_8);
        while (!server.isClosed()) {
            try (Socket request = server.accept()) {
                request.setSoTimeout(2_000);
                var headers = new BufferedReader(new InputStreamReader(request.getInputStream(), StandardCharsets.US_ASCII));
                for (String line = headers.readLine(); line != null && !line.isEmpty(); line = headers.readLine()) {
                    // Consume the headers before closing the connection with the response.
                }
                request.getOutputStream().write(response);
            } catch (IOException stopped) {
                if (server.isClosed()) return;
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
