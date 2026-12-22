package io.github.mymayankyadav.lemma.browser;

import android.app.ActivityManager;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import androidx.room.Room;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.json.JSONObject;
import org.lemma.browser.shell.ManualTabView;
import org.lemma.browser.shell.PrivateTabsActivity;
import org.lemma.browser.shell.PrivateWindowActivity;
import org.lemma.browser.shell.history.Bookmark;
import org.lemma.browser.shell.history.HistoryDatabase;
import org.lemma.browser.shell.history.HistoryEntry;
import org.lemma.browser.shell.omnibox.BrowserChromePreferences;
import org.lemma.browser.shell.settings.BrowserPreferences;
import org.lemma.browser.shell.settings.BuiltInSearchEngine;
import org.lemma.browser.shell.settings.SearchEngine;

/** Probes the actual installed B7 tab snapshot, B8 Room DAO and Strict private activity. */
final class A23SearchInstrumentation {
    private static final String PRIVATE_TITLE = "A23 Private search fixture";
    private static final String STARTED = "/a23-document-started";

    private A23SearchInstrumentation() {}

    static void run(Instrumentation instrumentation) throws Exception {
        Context context = instrumentation.getTargetContext();
        verifySuggestionPreferences(instrumentation.getContext());
        var snapshot = context.getNoBackupFilesDir().toPath().resolve("manual-personal-tabs.v1");
        BrowserEntryInstrumentation.resetFixturePersonalTabs(context);
        try (var server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            // The Private document asks for this picture itself, so the request proves that the page is running.
            var privateStarted = new CountDownLatch(1);
            var fixture = new Thread(() -> serve(server, privateStarted), "a23-search-fixture");
            fixture.setDaemon(true);
            fixture.start();
            String origin = "http://127.0.0.1:" + server.getLocalPort();
            String query = "garden-" + UUID.randomUUID();
            String selected = origin + "/" + query + "-selected";
            String cold = origin + "/" + query + "-cold";
            String background = origin + "/" + query + "-background?part=tree#plot";
            String bookmark = origin + "/bookmark";
            String history = origin + "/history";
            String privatePage = origin + "/" + query + "-private";
            seedPersonalRoom(context, query, bookmark, history);

            openBackground(context, cold);
            var previous = Files.readAllLines(snapshot, StandardCharsets.UTF_8);
            require(previous.size() == 3 && previous.get(2).endsWith("\t" + cold), "Cold open did not add a B7 tab");
            String originalSelection = previous.get(0).split("\t")[2];
            require(previous.get(1).startsWith(originalSelection + "\t"), "Cold background open selected itself");

            var launch = new Intent(context, BrowserActivity.class).setAction(Intent.ACTION_VIEW).setData(Uri.parse(selected))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            var activity = (BrowserActivity) instrumentation.startActivitySync(launch);
            try {
                await(() -> selected.equals(selectedAddress(instrumentation, activity)), "The Personal page did not open");
                openBackground(context, background);
                require(selected.equals(selectedAddress(instrumentation, activity)), "Warm background open changed the visible tab");
                var saved = Files.readAllLines(snapshot, StandardCharsets.UTF_8);
                require(saved.size() == 4 && originalSelection.equals(saved.get(0).split("\t")[2]),
                        "Warm background open changed selection or did not append a tab");
                require(saved.stream().noneMatch(row -> row.contains("part=tree") || row.contains("#plot")),
                        "A23 persisted the background address query or fragment");

                String privateTab = context.getString(org.lemma.browser.shell.R.string.browser_new_private_tab);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    instrumentation.runOnMainSync(() -> PrivateTabsActivity.Companion.open(activity, privatePage));
                    require(privateStarted.await(20, TimeUnit.SECONDS), "The Strict private page did not load");
                    await(() -> visibleNode(instrumentation, privateTab) != null, "The Private browser did not show its page");
                }
                Set<String> expected = new HashSet<>(Arrays.asList("tab " + selected, "tab " + cold, "tab " + background,
                        "bookmark " + bookmark, "history " + history));
                await(() -> {
                    Set<String> matches = search(context, query);
                    require(matches.stream().noneMatch(row -> row.endsWith(privatePage)), "A Private tab or visit reached the bridge");
                    return matches.containsAll(expected);
                }, "Native search did not read the Personal tabs, bookmark and visit");

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    require(visibleNode(instrumentation, privateTab) != null && privateWindowOpen(context),
                            "The Private browser closed before the search ended");
                    instrumentation.runOnMainSync(() -> PrivateTabsActivity.stop(activity));
                    await(() -> !privateWindowOpen(context) && focused(instrumentation, activity),
                            () -> "The Private fixture did not close: Private window open=" + privateWindowOpen(context)
                                    + ", Personal focus=" + focused(instrumentation, activity));
                }
            } finally {
                close(instrumentation, activity);
            }
        } finally {
            BrowserEntryInstrumentation.resetFixturePersonalTabs(context);
        }
    }

    /** Ends Private and waits for the destroyed browser. A finished one can still write its tab file after a reset. */
    private static void close(Instrumentation instrumentation, BrowserActivity activity) {
        instrumentation.runOnMainSync(() -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) PrivateTabsActivity.stop(activity);
            activity.finish();
        });
        BrowserIdle.await(instrumentation, "A23 search");
        await(activity::isDestroyed, "The Personal browser did not close");
        require(BrowserIdle.endProcesses("A23 search", ":lemma_private"), "The Private browser process did not end");
    }

    /**
     * Private has a window in a task of its own or in the browser's task. This test opens one window of each side, so the
     * first and the last window of a task are all it can hold. Android keeps the entry of a task whose windows have all
     * finished, with the Intent that opened it, so the entry alone does not count.
     */
    private static boolean privateWindowOpen(Context context) {
        var names = Set.of(PrivateTabsActivity.class.getName(), PrivateWindowActivity.class.getName());
        for (var task : context.getSystemService(ActivityManager.class).getAppTasks()) {
            try {
                var info = task.getTaskInfo();
                for (var window : new ComponentName[] {info.baseActivity, info.topActivity}) {
                    if (window != null && names.contains(window.getClassName())) return true;
                }
            } catch (IllegalArgumentException ended) {
                // This task ended after the list was made.
            }
        }
        return false;
    }

    private static boolean focused(Instrumentation instrumentation, BrowserActivity activity) {
        var answer = new AtomicReference<>(false);
        instrumentation.runOnMainSync(() -> answer.set(activity.hasWindowFocus()));
        return answer.get();
    }

    private static void verifySuggestionPreferences(Context context) {
        String prefix = "a25-suggestions-" + UUID.randomUUID();
        Context isolated = new ContextWrapper(context) {
            @Override public Context getApplicationContext() { return this; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return super.getSharedPreferences(prefix + name, mode);
            }
        };
        try {
            var adapter = A23BrowserKitAdapter.INSTANCE;
            var settings = BrowserPreferences.from(isolated);
            var suggestions = BrowserPreferences.Companion.getSearchSuggestions();
            require(!adapter.suggestionsEnabled(isolated), "Fresh browser settings must keep native suggestions off");
            settings.set(suggestions, true);
            require(adapter.suggestionsEnabled(isolated), "The browser opt-in did not enable suggestions");
            var legacy = isolated.getSharedPreferences("browser_preferences", Context.MODE_PRIVATE);
            legacy.edit().putBoolean("suggestionsEnabled", false).putString("browser.preference.searchEngine", "BING").apply();
            require(!adapter.suggestionsEnabled(isolated), "Native suggestions ignored a legacy opt-out");
            settings.set(BrowserPreferences.Companion.getSearchEngine(), new SearchEngine.BuiltIn(BuiltInSearchEngine.BRAVE));
            require("BRAVE".equals(adapter.suggestionEngine(isolated)), "The current browser engine lost to a stale setting");
            isolated.getSharedPreferences(BrowserChromePreferences.FILE_NAME, Context.MODE_PRIVATE).edit()
                    .putString(BrowserChromePreferences.KEY_SEARCH_ENGINE, "unknown").apply();
            require(adapter.suggestionEngine(isolated) == null, "Unknown engines must not send suggestions to a fallback");
        } finally {
            context.deleteSharedPreferences(prefix + "browser_preferences");
            context.deleteSharedPreferences(prefix + BrowserChromePreferences.FILE_NAME);
        }
    }

    private static void seedPersonalRoom(Context context, String query, String bookmark, String history) {
        String file = context.getNoBackupFilesDir().toPath().resolve("lemma-browsing.db").toString();
        HistoryDatabase database = Room.databaseBuilder(context, HistoryDatabase.class, file).build();
        try {
            long now = System.currentTimeMillis();
            database.history().bookmark(new Bookmark(bookmark, query + " saved", now));
            database.history().visit(new HistoryEntry(UUID.randomUUID().toString(), history, query + " visited", now));
        } finally {
            database.close();
        }
    }

    private static String selectedAddress(Instrumentation instrumentation, BrowserActivity activity) {
        var answer = new AtomicReference<String>();
        instrumentation.runOnMainSync(() -> {
            var shell = BrowserEntryInstrumentation.find(activity.findViewById(android.R.id.content),
                    ManualTabView.class, view -> true);
            var selected = shell == null ? null : shell.selectedPersonalTab();
            if (selected != null) answer.set(selected.getAddress());
        });
        return answer.get();
    }

    private static void openBackground(Context context, String address) throws Exception {
        var reply = new CompletableFuture<JSONObject>();
        BrowserSearch.openTab(context, address, true, () -> true, reply::complete);
        require(reply.get(2, TimeUnit.SECONDS).getBoolean("ok"), "Browser rejected the background tab");
    }

    private static Set<String> search(Context context, String query) {
        var reply = new CompletableFuture<JSONObject>();
        BrowserSearch.searchLocal(context, query, 20, () -> true, reply::complete);
        try {
            var rows = reply.get(2, TimeUnit.SECONDS).getJSONArray("results");
            var result = new HashSet<String>();
            for (int index = 0; index < rows.length(); index++) {
                var row = rows.getJSONObject(index);
                result.add(row.getString("kind") + " " + row.getString("url"));
            }
            return result;
        } catch (Exception failure) {
            throw new AssertionError("Native search could not return its reply", failure);
        }
    }

    private static AccessibilityNodeInfo visibleNode(Instrumentation instrumentation, String text) {
        var root = instrumentation.getUiAutomation().getRootInActiveWindow();
        if (root == null || !instrumentation.getTargetContext().getPackageName().equals(String.valueOf(root.getPackageName()))) return null;
        for (var node : root.findAccessibilityNodeInfosByText(text)) {
            if (node.isVisibleToUser() && (text.equals(String.valueOf(node.getText()))
                    || text.equals(String.valueOf(node.getContentDescription())))) return node;
        }
        return null;
    }

    private static void await(BooleanSupplier predicate, String failure) {
        await(predicate, () -> failure);
    }

    private static void await(BooleanSupplier predicate, Supplier<String> failure) {
        long deadline = SystemClock.uptimeMillis() + 20_000;
        do {
            if (predicate.getAsBoolean()) return;
            SystemClock.sleep(100);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError(failure.get());
    }

    private static void serve(ServerSocket server, CountDownLatch privateStarted) {
        while (!server.isClosed()) {
            try (Socket socket = server.accept()) {
                socket.setSoTimeout(2_000);
                var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                String request = reader.readLine();
                if (request == null) continue;
                for (String line = reader.readLine(); line != null && !line.isEmpty(); line = reader.readLine()) {
                    // Consume request headers before responding.
                }
                if (request.contains(STARTED)) {
                    socket.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n"
                            .getBytes(StandardCharsets.US_ASCII));
                    privateStarted.countDown();
                    continue;
                }
                String page = request.contains("-private ")
                        ? "<title>" + PRIVATE_TITLE + "</title><img src=\"" + STARTED + "\" alt=\"\">"
                        : "<title>A23 Personal search fixture</title>";
                String response = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nConnection: close\r\n\r\n"
                        + "<!doctype html>" + page;
                socket.getOutputStream().write(response.getBytes(StandardCharsets.US_ASCII));
            } catch (IOException stopped) {
                if (server.isClosed()) return;
            }
        }
    }

    private static void require(boolean value, String failure) {
        if (!value) throw new AssertionError(failure);
    }
}
