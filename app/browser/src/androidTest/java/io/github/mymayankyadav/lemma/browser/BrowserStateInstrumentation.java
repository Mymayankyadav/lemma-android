package io.github.mymayankyadav.lemma.browser;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.graphics.PointF;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.util.Log;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.inputmethod.CursorAnchorInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.widget.FrameLayout;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import org.json.JSONObject;
import org.lemma.browser.shell.ManualTabView;
import org.lemma.browser.shell.SharedPersonalTabs;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoView;

/** Exercises the installed shell's opaque Gecko checkpoint with an unsaved local draft. */
public final class BrowserStateInstrumentation {
    private static final String DRAFT = "unsaved owner draft";
    private static final String DRAFT_PAGE = """
            <!doctype html>
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <style>
              body { margin: 0 }
              textarea { display: block; width: 100%; height: 100vh; box-sizing: border-box; font-size: 16px }
            </style>
            <form><textarea id="draft" name="draft" aria-label="Draft"></textarea></form>
            <script>
              document.getElementById('draft').addEventListener('input', () => {
                document.title = 'Draft edited';
                // Bodyless loopback diagnostic only. The title and exact text remain mandatory.
                fetch('/draft-input', {cache: 'no-store', credentials: 'omit', referrerPolicy: 'no-referrer'});
              });
              document.title = 'Draft fixture';
            </script>
            """;

    /** A57: how often one run gives the shared tab back. Each time is one chance for a late first page to take the form. */
    private static final int SHARED_ROUNDS = 8;
    /** Gecko sends an input event for each value that it restores, so this page names what its form holds. */
    private static final String SHARED_PAGE = """
            <!doctype html>
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <style>
              body { margin: 0 }
              textarea { display: block; width: 100%; height: 100vh; box-sizing: border-box; font-size: 16px }
            </style>
            <form><textarea id="draft" name="draft" aria-label="Draft"></textarea></form>
            <script>
              document.getElementById('draft').addEventListener('input', event => {
                document.title = event.target.value === EXPECTED ? 'Draft edited' : 'Draft changed';
              });
              document.title = 'Draft fixture';
            </script>
            """.replace("EXPECTED", JSONObject.quote(DRAFT));

    private BrowserStateInstrumentation() {}

    public static void run(Instrumentation instrumentation) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            var inputSeen = new AtomicBoolean();
            var sample = new RestoredDraft();
            Thread fixture = new Thread(() -> serve(server, inputSeen, sample::receive, line -> line.startsWith("GET /draft ")
                    ? sample.page() : "<!doctype html><title>Previous entry</title>"), "browser-state-fixture");
            fixture.setDaemon(true);
            fixture.start();
            String origin = "http://127.0.0.1:" + server.getLocalPort();
            String previous = origin + "/previous";
            String form = origin + "/draft";
            var launch = new Intent(instrumentation.getTargetContext(), BrowserActivity.class)
                    .setAction(Intent.ACTION_VIEW).setData(Uri.parse(previous))
                    .addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            var activity = (BrowserActivity) instrumentation.startActivitySync(launch);
            try {
                ManualTabView shell = await(() -> onMain(() -> findShell(activity)), "Manual browser did not mount");
                GeckoView before = awaitPage(shell, previous);
                var original = onMain(before::getSession);
                onMain(() -> {
                    original.loadUri(form);
                    return null;
                });
                require(awaitPage(shell, form) == before && onMain(before::getSession) == original,
                        "Preparing the draft replaced the original Gecko session");
                enterDraft(instrumentation, activity, before, original, inputSeen);
                String tabId = onMain(() -> shell.selectedPersonalTab().getId());

                long suspendStart = SystemClock.uptimeMillis();
                onMain(shell::suspendForSession).get(5, TimeUnit.SECONDS);
                onMain(() -> {
                    boolean sessionClosed = !original.isOpen();
                    boolean viewReleased = before.getSession() == null;
                    require(sessionClosed && viewReleased, "Suspension left the first Gecko session open"
                            + " sessionClosed=" + sessionClosed + " viewReleased=" + viewReleased
                            + " elapsedMs=" + (SystemClock.uptimeMillis() - suspendStart));
                    require(findShell(activity) == shell, "Suspension discarded the manual shell");
                    require(tabId.equals(shell.selectedPersonalTab().getId()), "Suspension replaced the selected tab");
                    sample.arm();
                    shell.resumeAfterSession();
                    return null;
                });

                GeckoView restored = awaitPage(shell, form);
                var session = onMain(restored::getSession);
                require(session != original && restored != before, "Resume reused the closed Gecko session");
                require(onMain(() -> findShell(activity) == shell && tabId.equals(shell.selectedPersonalTab().getId())),
                        "Resume changed the shell or selected tab");
                var restoredEditor = focusEditor(instrumentation, restored, null);
                try {
                    await(() -> {
                        if (DRAFT.equals(editorText(restoredEditor))) return Boolean.TRUE;
                        if (sample.takesFocusAgain(onMain(() -> "Draft edited".contentEquals(activity.getTitle())))) {
                            tapField(instrumentation, restored);
                        }
                        return null;
                    }, "The restored form lost the unsaved draft");
                } catch (AssertionError failure) {
                    Log.w("BrowserState", "restoredFixtureEquals=" + sample.result());
                    throw new AssertionError(failure.getMessage() + ": secondRestore=" + sample.restoredTwice(), failure);
                }

                onMain(() -> {
                    session.goBack();
                    return null;
                });
                require(awaitPage(shell, previous) == restored, "Back did not restore the prior entry in the replacement session");
                onMain(() -> {
                    session.goForward();
                    return null;
                });
                require(awaitPage(shell, form) == restored, "Forward did not retain the draft page's history entry");
            } finally {
                onMain(() -> {
                    activity.finish();
                    return null;
                });
            }
        }
    }

    /**
     * A57: the same draft in the shared Personal tabs, which the installed Canary app uses. {@link #run} covers the
     * browser's own tabs only: the mini browser's flag is off in this test package.
     */
    public static void runShared(Instrumentation instrumentation) throws Exception {
        var context = instrumentation.getTargetContext();
        var file = new File(context.getCacheDir(), "a57-shared-tabs");
        require(!file.exists() || file.delete(), "Could not reset the shared tab file");
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            var onRequest = new AtomicReference<Runnable>();
            Thread fixture = new Thread(() -> serve(server, new AtomicBoolean(), line -> false, line -> {
                var once = onRequest.getAndSet(null);
                if (once != null) once.run();
                return SHARED_PAGE;
            }), "a57-shared-fixture");
            fixture.setDaemon(true);
            fixture.start();
            String previous = "http://127.0.0.1:" + server.getLocalPort() + "/previous";
            String form = "http://127.0.0.1:" + server.getLocalPort() + "/draft";
            var activity = instrumentation.startActivitySync(
                    new Intent(context, A38JourneyInstrumentation.JourneyActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            ManualTabView shell = null;
            SharedPersonalTabs.Page tab = null;
            try {
                var registry = setUp(instrumentation, () -> new SharedPersonalTabs(activity, "about:blank", file, null));
                var full = shell = setUp(instrumentation, () -> {
                    var created = ManualTabView.Companion.sharedPersonal(activity, "about:blank", registry,
                            () -> kotlin.Unit.INSTANCE, List.of(), id -> false);
                    var content = new FrameLayout(activity);
                    content.addView(created);
                    activity.setContentView(content);
                    return created;
                });
                var page = tab = setUp(instrumentation, () -> registry.create(previous));
                require(page != null && onMain(() -> full.selectSharedTab(page.getId())), "The shared tab did not open");
                GeckoView first = awaitPage(full, previous);
                // A shared tab names its address before Gecko has loaded it. A second load now would replace this page, not follow it.
                await(() -> onMain(() -> "Draft fixture".equals(page.getTitle()) && !page.getLoading() ? Boolean.TRUE : null),
                        "The page before the form did not load");
                var original = onMain(first::getSession);
                onMain(() -> {
                    original.loadUri(form);
                    return null;
                });
                require(awaitPage(full, form) == first, "Preparing the draft replaced the shared tab's view");
                enterDraft(instrumentation, activity, first, original, new AtomicBoolean());

                // A59: in one more round Android warns of low memory while the page is on its way. Gecko then collects its garbage.
                for (int round = 1; round <= SHARED_ROUNDS + 1; round++) {
                    boolean warned = round > SHARED_ROUNDS;
                    String at = warned ? " after a memory warning" : " in round " + round + " of " + SHARED_ROUNDS;
                    var session = onMain(() -> page.getFullView().getSession());
                    onMain(full::suspendForSession).get(5, TimeUnit.SECONDS);
                    long resumed = SystemClock.uptimeMillis();
                    onMain(() -> {
                        require(!session.isOpen(), "Suspension left the shared session open" + at);
                        // Only the replacement page can name the draft again.
                        page.onTitle("");
                        if (warned) onRequest.set(() -> {
                            instrumentation.runOnMainSync(activity.getApplication()::onLowMemory);
                            SystemClock.sleep(1_000);
                        });
                        full.resumeAfterSession();
                        return null;
                    });
                    try {
                        await(() -> onMain(() -> form.equals(page.getAddress()) && "Draft edited".equals(page.getTitle())
                                ? Boolean.TRUE : null), "The shared tab lost the typed draft" + at);
                    } catch (AssertionError failure) {
                        throw new AssertionError(failure.getMessage() + ": " + onMain(() -> "title=" + page.getTitle()
                                + " reached=" + form.equals(page.getAddress()) + " loading=" + page.getLoading()), failure);
                    }
                    require(onMain(() -> page.getFullView().getSession()) != session, "The shared tab reused its closed session" + at);
                    require(onRequest.get() == null, "The page came back without a request, so no warning was sent" + at);
                    Log.w("BrowserState", "shared draft kept round=" + round + " ms=" + (SystemClock.uptimeMillis() - resumed));
                }

                GeckoView restored = awaitPage(full, form);
                var editor = focusEditor(instrumentation, restored, null);
                await(() -> DRAFT.equals(editorText(editor)) ? Boolean.TRUE : null,
                        "The restored editor does not hold the typed draft");
                onMain(() -> {
                    page.getFullView().getSession().goBack();
                    return null;
                });
                try {
                    awaitPage(full, previous);
                } catch (AssertionError failure) {
                    // One entry means that the earlier page is gone, two mean that Back itself did not work.
                    var history = onMain(() -> page.getBrowserPage().captureState()).get(5, TimeUnit.SECONDS);
                    throw new AssertionError(failure.getMessage() + ": history entries=" + history.size()
                            + " index=" + history.getCurrentIndex(), failure);
                }
            } finally {
                var closing = shell;
                var opened = tab;
                onMain(() -> {
                    activity.finish();
                    if (closing != null) closing.close();
                    try {
                        if (opened != null) opened.getBrowserPage().close();
                    } catch (IllegalStateException released) {
                        // A failed round can end while the tab is suspended, with no page to close.
                    }
                    return null;
                });
            }
        } finally {
            file.delete();
        }
    }

    private static ManualTabView findShell(BrowserActivity activity) {
        return find(activity.findViewById(android.R.id.content), ManualTabView.class, View::isShown);
    }

    private static GeckoView awaitPage(ManualTabView shell, String address) throws Exception {
        return await(() -> onMain(() -> {
            ManualTabView.SelectedTab selected = shell.selectedPersonalTab();
            if (selected == null || !address.equals(selected.getAddress())) return null;
            return find(shell, GeckoView.class, view -> view.isShown() && view.getSession() != null && view.getSession().isOpen());
        }), "The manual browser did not reach " + address);
    }

    private static void enterDraft(Instrumentation instrumentation, Activity activity,
                                   GeckoView view, GeckoSession original, AtomicBoolean inputSeen) throws Exception {
        var focus = onMain(() -> new DraftFocus(original, view, activity));
        try {
            var editor = focusEditor(instrumentation, view, focus);
            focus.accepted = onEditor(editor, () -> {
                require(focus.confirmed != 0 && focus.active == focus.confirmed, "Draft editor lost focus before input");
                focus.commitMs = focus.elapsed();
                return editor.commitText(DRAFT, 1);
            });
            require(focus.accepted, "Gecko refused the draft input");
            await(() -> onMain(() -> "Draft edited".contentEquals(activity.getTitle()) ? Boolean.TRUE : null),
                    "The draft input never reached the fixture document");
            focus.titleMs = focus.elapsed();
            focus.textMatches = DRAFT.equals(editorText(editor));
            require(focus.textMatches, "The fixture did not contain the unsaved draft");
        } finally {
            onMain(() -> {
                focus.restore(inputSeen.get());
                return null;
            });
        }
        require(onMain(() -> original.getTextInput().getDelegate() == focus.previous
                && original.getTextInput().getView() == view), "The original text input delegate or view changed");
    }

    /**
     * Gecko can expose a readable shadow editor before it can send edits to its focused child.
     * Its public FOCUS restart follows child selection and synchronization, in either order of
     * the focus and IME-context notifications. Observe that restart for the original tap only.
     */
    private static final class DraftFocus implements GeckoSession.TextInputDelegate {
        private final GeckoSession session;
        private final GeckoView view;
        private final Activity activity;
        private final GeckoSession.TextInputDelegate previous;
        private final long started = SystemClock.uptimeMillis();
        private long lastTapMs = -1;
        private int generation, confirmed;
        private volatile int active;
        private long focusMs = -1, blurMs = -1, commitMs = -1, titleMs = -1;
        private boolean accepted, textMatches;

        DraftFocus(GeckoSession session, GeckoView view, Activity activity) {
            this.session = session;
            this.view = view;
            this.activity = activity;
            previous = session.getTextInput().getDelegate();
            session.getTextInput().setDelegate(this);
        }

        long elapsed() { return SystemClock.uptimeMillis() - started; }

        boolean sameSession() {
            return session.isOpen() && view.getSession() == session && session.getTextInput().getView() == view
                    && session.getTextInput().getDelegate() == this && view.isAttachedToWindow() && view.isShown();
        }

        boolean currentPage() {
            if (!sameSession() || !"Draft fixture".contentEquals(activity.getTitle())) {
                lastTapMs = -1;
                active = 0;
                return false;
            }
            return true;
        }

        boolean ready() { return currentPage() && view.hasWindowFocus(); }

        boolean needsTap() {
            if (!ready() || active != 0) return false;
            // Recover a missed first paint without double-tapping or disturbing an acknowledged editor.
            long now = elapsed();
            if (lastTapMs >= 0 && now - lastTapMs <= ViewConfiguration.getDoubleTapTimeout()) return false;
            lastTapMs = now;
            return true;
        }

        @Override public void restartInput(GeckoSession source, int reason) {
            previous.restartInput(source, reason);
            if (source != session) return;
            if (reason == RESTART_REASON_BLUR) {
                active = 0;
                blurMs = elapsed();
            } else if (reason == RESTART_REASON_FOCUS && lastTapMs >= 0 && currentPage()) {
                active = ++generation;
                focusMs = elapsed();
            }
        }

        @Override public void showSoftInput(GeckoSession source) { previous.showSoftInput(source); }
        @Override public void hideSoftInput(GeckoSession source) { previous.hideSoftInput(source); }
        @Override public void updateSelection(GeckoSession source, int start, int end, int from, int to) {
            previous.updateSelection(source, start, end, from, to);
        }
        @Override public void updateExtractedText(GeckoSession source, ExtractedTextRequest request, ExtractedText text) {
            previous.updateExtractedText(source, request, text);
        }
        @Override public void updateCursorAnchorInfo(GeckoSession source, CursorAnchorInfo info) {
            previous.updateCursorAnchorInfo(source, info);
        }

        void restore(boolean inputSeen) {
            boolean same = sameSession();
            active = 0;
            if (session.getTextInput().getDelegate() == this) session.getTextInput().setDelegate(previous);
            Log.w("BrowserState", "Draft focusMs=" + focusMs + " blurMs=" + blurMs + " commitMs=" + commitMs
                    + " accepted=" + accepted + " inputSeenAtCheck=" + inputSeen + " titleMs=" + titleMs
                    + " sameSession=" + same + " textMatches=" + textMatches);
        }
    }

    private static InputConnection focusEditor(Instrumentation instrumentation, GeckoView view,
                                               DraftFocus focus) throws Exception {
        onMain(view::requestFocus);
        Callable<InputConnection> probe = () -> {
            if (!onMain(() -> focus == null ? view.hasWindowFocus() : focus.ready())) return null;
            if (focus != null && onMain(focus::needsTap)) {
                tapField(instrumentation, view);
                return null;
            }
            int generation = focus == null ? -1 : focus.active;
            if (generation == 0) return null;
            InputConnection connection = onMain(() -> {
                var editor = new EditorInfo();
                InputConnection candidate = view.onCreateInputConnection(editor);
                int type = editor.inputType & (InputType.TYPE_MASK_CLASS | InputType.TYPE_MASK_VARIATION);
                return type == InputType.TYPE_CLASS_TEXT && editor.initialSelStart >= 0 ? candidate : null;
            });
            if (connection == null && focus == null) tapField(instrumentation, view);
            if (connection == null || editorText(connection) == null) return null;
            if (focus != null && !onMain(() -> {
                if (!focus.ready() || !view.hasFocus() || focus.active != generation) return false;
                focus.confirmed = generation;
                return true;
            })) return null;
            return connection;
        };
        try {
            return await(probe, "The fixture's plain text editor did not receive focus");
        } catch (AssertionError failure) {
            throw new AssertionError(failure.getMessage() + ": " + onMain(() -> "windowFocus=" + view.hasWindowFocus()
                    + " pictureInPicture=" + inPictureInPicture(view)), failure);
        }
    }

    private static boolean inPictureInPicture(View view) {
        Context context = view.getContext();
        while (!(context instanceof Activity) && context instanceof ContextWrapper wrapper) context = wrapper.getBaseContext();
        return context instanceof Activity activity && activity.isInPictureInPictureMode();
    }

    /** Far enough into the textarea to miss its edge, and less than the 53 dp of page that the tablet's keyboard leaves. */
    private static final int TAP_BELOW_TOP_DP = 24;

    /**
     * The textarea fills the page's viewport. The keyboard can open between this reading and the touch, and it takes
     * its room from the bottom of the page. The centre of the open page is then outside it: on a phone the browser's
     * own Picture in picture button moves there. So the tap aims just below the top edge of what the window shows of
     * the page, without the system bars. That place is in the textarea with the keyboard open and closed.
     */
    private static void tapField(Instrumentation instrumentation, GeckoView view) throws Exception {
        PointF position = onMain(() -> {
            var visible = new Rect();
            if (!view.isAttachedToWindow() || !view.isShown() || !view.getLocalVisibleRect(visible)) return null;
            int[] screen = new int[2];
            view.getLocationOnScreen(screen);
            var frame = new Rect();
            view.getWindowVisibleDisplayFrame(frame);
            var page = new Rect(visible);
            page.offset(screen[0], screen[1]);
            float below = TAP_BELOW_TOP_DP * view.getResources().getDisplayMetrics().density;
            String seen = "view at " + screen[0] + "," + screen[1] + " visible " + visible.toShortString()
                    + "; window frame without system bars " + frame.toShortString();
            require(page.intersect(frame) && below < page.height(), "The page shows no place for the tap: " + seen);
            require(view.hasWindowFocus() && !inPictureInPicture(view), "The browser was not in front for the tap");
            var tap = new PointF(page.exactCenterX(), page.top + below);
            Log.i("BrowserState", "Tapping the draft at " + tap + "; " + seen);
            return tap;
        });
        require(position != null, "The Gecko view left the window before the fixture could tap its editor");
        long down = SystemClock.uptimeMillis();
        for (int action : new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            var event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, position.x, position.y, 0);
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            try {
                instrumentation.sendPointerSync(event);
            } finally {
                event.recycle();
            }
        }
    }

    private static String editorText(InputConnection editor) throws Exception {
        return onEditor(editor, () -> {
            var extracted = editor.getExtractedText(new ExtractedTextRequest(), 0);
            return extracted == null || extracted.text == null ? null : extracted.text.toString();
        });
    }

    private static <T> T onEditor(InputConnection editor, Callable<T> call) throws Exception {
        Handler handler = editor.getHandler();
        return handler == null ? onMain(call) : onHandler(handler, call);
    }

    /** Gecko can start inside this call, which takes longer than {@link #onHandler} allows. */
    private static <T> T setUp(Instrumentation instrumentation, Callable<T> call) throws Exception {
        var task = new FutureTask<>(call);
        instrumentation.runOnMainSync(task);
        return task.get();
    }

    private static <T> T onMain(Callable<T> call) throws Exception {
        return onHandler(new Handler(Looper.getMainLooper()), call);
    }

    private static <T> T onHandler(Handler handler, Callable<T> call) throws Exception {
        var task = new FutureTask<>(call);
        require(handler.post(task), "Browser callback could not be queued");
        try {
            return task.get(5, TimeUnit.SECONDS);
        } finally {
            task.cancel(false);
        }
    }

    private static <T> T await(Callable<T> probe, String failure) throws Exception {
        long deadline = SystemClock.uptimeMillis() + 20_000;
        do {
            T value = probe.call();
            if (value != null) return value;
            SystemClock.sleep(100);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError(failure);
    }

    private static <T extends View> T find(View root, Class<T> type, Predicate<T> match) {
        if (type.isInstance(root) && match.test(type.cast(root))) return type.cast(root);
        if (root instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                T result = find(group.getChildAt(index), type, match);
                if (result != null) return result;
            }
        }
        return null;
    }

    /** One independent observation on the replacement page. The editor check never waits for it. */
    private static final class RestoredDraft {
        private final String path = "/restored-" + UUID.randomUUID() + "/";
        private boolean armed, served, ambiguous, twice, tapped;
        private long textBackAt;
        private Boolean matches;
        private long receivedAt;

        synchronized void arm() { armed = true; }

        synchronized String page() {
            if (!armed) return DRAFT_PAGE;
            if (served) {
                ambiguous = twice = true;
                return DRAFT_PAGE;
            }
            served = true;
            // Only a document served after the old session closed knows this run's path.
            // Sample once near the existing 20 s read deadline. Never send the value.
            return DRAFT_PAGE + """
                    <script>
                      addEventListener('pageshow', () => {
                        const timer = setTimeout(() => {
                          if (document.visibilityState !== 'visible' || window !== top || location.pathname !== '/draft') return;
                          const same = document.getElementById('draft').value === EXPECTED;
                          fetch('REPORT' + same, {mode: 'same-origin', cache: 'no-store', credentials: 'omit', referrerPolicy: 'no-referrer'});
                        }, 19000);
                        addEventListener('pagehide', () => clearTimeout(timer), {once: true});
                      }, {once: true});
                    </script>
                    """.replace("REPORT", path).replace("EXPECTED", JSONObject.quote(DRAFT));
        }

        synchronized boolean receive(String request) {
            if (armed && request.startsWith("GET /previous ")) ambiguous = true;
            if (!served || !request.startsWith("GET " + path)) return false;
            boolean yes = request.startsWith("GET " + path + "true ");
            if (matches != null || (!yes && !request.startsWith("GET " + path + "false "))) ambiguous = true;
            matches = yes;
            receivedAt = SystemClock.uptimeMillis();
            return true;
        }

        /** A59: the app asks for the page a second time only to bring lost text back. */
        synchronized boolean restoredTwice() { return twice; }

        /**
         * That second load takes the focus of the first tap, so the field needs one more, and never two. It waits until the page
         * has its text and has been drawn, because Gecko drops earlier touches. A lost focus without a second load gets no tap.
         */
        synchronized boolean takesFocusAgain(boolean textIsBack) {
            if (!twice || tapped || !textIsBack) return false;
            if (textBackAt == 0) textBackAt = SystemClock.uptimeMillis();
            return tapped = SystemClock.uptimeMillis() - textBackAt >= 1_000;
        }

        synchronized String result() {
            // A cached document, reload, duplicate signal or early sample cannot identify the failed read.
            return ambiguous || matches == null || SystemClock.uptimeMillis() - receivedAt > 3_000
                    ? "unknown" : matches.toString();
        }
    }

    /** No page is stored, so this server sees each load. */
    private static void serve(ServerSocket server, AtomicBoolean inputSeen, Predicate<String> signal, Function<String, String> page) {
        while (!server.isClosed()) {
            try (Socket socket = server.accept()) {
                socket.setSoTimeout(2_000);
                var request = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                String firstLine = request.readLine();
                if (firstLine == null) continue;
                for (String line = request.readLine(); line != null && !line.isEmpty(); line = request.readLine()) {
                    // Consume this request's headers before replying.
                }
                boolean edited = firstLine.startsWith("GET /draft-input ");
                if (edited || signal.test(firstLine)) {
                    if (edited) inputSeen.set(true);
                    socket.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n"
                            .getBytes(StandardCharsets.US_ASCII));
                    continue;
                }
                byte[] body = page.apply(firstLine).getBytes(StandardCharsets.UTF_8);
                var response = socket.getOutputStream();
                response.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nConnection: close\r\n"
                        + "Cache-Control: no-store\r\nContent-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                response.write(body);
            } catch (IOException stopped) {
                if (server.isClosed()) return;
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
