package io.github.mymayankyadav.lemma.browser;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.ViewGroup;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import org.lemma.browser.shell.ManualTabView;

/** Exercises Android's real filters and the Kit instance that receives each launch. */
public final class BrowserEntryInstrumentation extends Instrumentation {
    private static final String FIXTURE_PACKAGE = "io.github.mymayankyadav.lemma.browser.test";

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override
    public void onStart() {
        Bundle result = new Bundle();
        try {
            require(FIXTURE_PACKAGE.equals(getTargetContext().getPackageName()), "Expected the dedicated test package");
            filtersResolveToTheBrowser();
            internationalLinksPreserveTheirOrigin();
            coldAndWarmLinksPreservePersonalTabs();
            result.putString(REPORT_KEY_STREAMRESULT, "A7_PASS browser filters, cold links and warm links");
            finish(Activity.RESULT_OK, result);
        } catch (Exception | AssertionError failure) {
            result.putString(REPORT_KEY_STREAMRESULT, "A7_FAIL " + Log.getStackTraceString(failure));
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void filtersResolveToTheBrowser() {
        PackageManager packages = getTargetContext().getPackageManager();
        String appId = getTargetContext().getPackageName();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(appId);
        require(packages.queryIntentActivities(launcher, 0).stream().anyMatch(resolved ->
            (appId + ".LemmaBrowserLauncher").equals(resolved.activityInfo.name)
                && BrowserActivity.class.getName().equals(resolved.activityInfo.targetActivity)
                && "Lemma Browser".contentEquals(resolved.loadLabel(packages))), "Launcher alias did not resolve");

        for (String scheme : new String[] {"http", "https"}) {
            Intent link = linkIntent(scheme + "://example.invalid/");
            var resolved = packages.resolveActivity(link, PackageManager.MATCH_DEFAULT_ONLY);
            require(resolved != null && BrowserActivity.class.getName().equals(resolved.activityInfo.name),
                scheme + " link did not resolve to BrowserActivity");
            require((appId + ".browser").equals(resolved.activityInfo.taskAffinity), "Wrong browser task affinity");
        }
    }

    private void coldAndWarmLinksPreservePersonalTabs() throws IOException {
        Path tabs = getTargetContext().getNoBackupFilesDir().toPath().resolve("manual-personal-tabs.v1");
        Files.deleteIfExists(tabs);
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread fixture = new Thread(() -> serveFixture(server), "browser-entry-fixture");
            fixture.setDaemon(true);
            fixture.start();
            String origin = "http://127.0.0.1:" + server.getLocalPort();
            String original = origin + "/original";
            String cold = origin + "/cold";
            String warm = origin + "/warm";

            BrowserActivity initial = (BrowserActivity) startActivitySync(linkIntent(original));
            try {
                awaitAddress(initial, original);
            } finally {
                runOnMainSync(initial::finish);
                waitForIdleSync();
            }

            BrowserActivity restored = (BrowserActivity) startActivitySync(linkIntent(cold));
            try {
                require(restored != initial, "Cold link reused the finished activity");
                awaitAddress(restored, cold);
                getTargetContext().startActivity(linkIntent(warm));
                awaitAddress(restored, warm);
                String snapshot = new String(Files.readAllBytes(tabs), StandardCharsets.UTF_8);
                for (String address : new String[] {original, cold, warm}) {
                    require(snapshot.contains("\t" + address + "\n"), "Missing saved tab for " + address);
                }
            } finally {
                runOnMainSync(restored::finish);
            }
        } finally {
            Files.deleteIfExists(tabs);
        }
    }

    private static void internationalLinksPreserveTheirOrigin() {
        String address = BrowserIntent.webAddress("https://faß.example/lesson");
        require("https://xn--fa-hia.example/lesson".equals(address), "The link changed to a different origin");
    }

    private Intent linkIntent(String address) {
        return new Intent(Intent.ACTION_VIEW, Uri.parse(address))
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .setPackage(getTargetContext().getPackageName());
    }

    private void awaitAddress(BrowserActivity activity, String address) {
        AtomicBoolean matched = new AtomicBoolean();
        long deadline = SystemClock.uptimeMillis() + 20_000;
        while (SystemClock.uptimeMillis() < deadline) {
            runOnMainSync(() -> {
                ViewGroup content = activity.findViewById(android.R.id.content);
                if (!(content.getChildAt(0) instanceof ManualTabView shell)) return;
                ManualTabView.SelectedTab selected = shell.selectedPersonalTab();
                matched.set(selected != null && address.equals(selected.getAddress()));
            });
            if (matched.get()) return;
            SystemClock.sleep(100);
        }
        throw new AssertionError("The expected browser task did not receive " + address);
    }

    private static void serveFixture(ServerSocket server) {
        byte[] response = ("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nConnection: close\r\n\r\n"
            + "<!doctype html><title>Browser entry test</title>").getBytes(StandardCharsets.US_ASCII);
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
