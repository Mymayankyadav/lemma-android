package io.github.mymayankyadav.lemma.browser;

import android.app.Instrumentation;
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
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.lemma.browser.shell.ManualTabView;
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
              });
              document.title = 'Draft fixture';
            </script>
            """;

    private BrowserStateInstrumentation() {}

    public static void run(Instrumentation instrumentation) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread fixture = new Thread(() -> serve(server), "browser-state-fixture");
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
                // An address change alone does not mean the form has installed its input listener.
                var editor = focusEditor(instrumentation, before, () -> before.hasWindowFocus()
                        && "Draft fixture".contentEquals(activity.getTitle()));
                require(onEditor(editor, () -> editor.commitText(DRAFT, 1)), "Gecko refused the draft input");
                await(() -> onMain(() -> "Draft edited".contentEquals(activity.getTitle()) ? Boolean.TRUE : null),
                        "The draft input never reached the fixture document");
                require(DRAFT.equals(editorText(editor)), "The fixture did not contain the unsaved draft");
                String tabId = onMain(() -> shell.selectedPersonalTab().getId());

                onMain(shell::suspendForSession).get(5, TimeUnit.SECONDS);
                onMain(() -> {
                    require(!original.isOpen() && before.getSession() == null, "Suspension left the first Gecko session open");
                    require(findShell(activity) == shell, "Suspension discarded the manual shell");
                    require(tabId.equals(shell.selectedPersonalTab().getId()), "Suspension replaced the selected tab");
                    shell.resumeAfterSession();
                    return null;
                });

                GeckoView restored = awaitPage(shell, form);
                var session = onMain(restored::getSession);
                require(session != original && restored != before, "Resume reused the closed Gecko session");
                require(onMain(() -> findShell(activity) == shell && tabId.equals(shell.selectedPersonalTab().getId())),
                        "Resume changed the shell or selected tab");
                var restoredEditor = focusEditor(instrumentation, restored, restored::hasWindowFocus);
                await(() -> DRAFT.equals(editorText(restoredEditor)) ? Boolean.TRUE : null,
                        "The restored form lost the unsaved draft");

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

    private static InputConnection focusEditor(Instrumentation instrumentation, GeckoView view,
                                               BooleanSupplier ready) throws Exception {
        onMain(view::requestFocus);
        return await(() -> {
            if (!onMain(ready::getAsBoolean)) return null;
            InputConnection connection = onMain(() -> {
                var editor = new EditorInfo();
                InputConnection candidate = view.onCreateInputConnection(editor);
                int type = editor.inputType & (InputType.TYPE_MASK_CLASS | InputType.TYPE_MASK_VARIATION);
                return type == InputType.TYPE_CLASS_TEXT && editor.initialSelStart >= 0 ? candidate : null;
            });
            if (connection == null) tapField(instrumentation, view);
            // EditorInfo alone does not establish that Gecko can service the connection yet.
            return connection != null && editorText(connection) != null ? connection : null;
        }, "The fixture's plain text editor did not receive focus");
    }

    /**
     * The textarea fills the page's viewport, so the centre of the Gecko view's visible area is inside it on every
     * device. A point near the view's top edge is not: on a phone the view starts at the top of the window, where the
     * status bar and the test APK's default action bar sit, and an injected touch there misses the page or is
     * rejected because it lands in the system UI's window.
     */
    private static void tapField(Instrumentation instrumentation, GeckoView view) throws Exception {
        PointF position = onMain(() -> {
            var visible = new Rect();
            if (!view.isAttachedToWindow() || !view.isShown() || !view.getLocalVisibleRect(visible)) return null;
            int[] screen = new int[2];
            view.getLocationOnScreen(screen);
            var tap = new PointF(screen[0] + visible.exactCenterX(), screen[1] + visible.exactCenterY());
            var frame = new Rect();
            view.getWindowVisibleDisplayFrame(frame);
            Log.i("BrowserState", "Tapping the draft at " + tap + "; view at " + screen[0] + "," + screen[1]
                    + " visible " + visible.toShortString() + "; window frame without system bars "
                    + frame.toShortString());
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

    private static void serve(ServerSocket server) {
        while (!server.isClosed()) {
            try (Socket socket = server.accept()) {
                socket.setSoTimeout(2_000);
                var request = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                String firstLine = request.readLine();
                if (firstLine == null) continue;
                for (String line = request.readLine(); line != null && !line.isEmpty(); line = request.readLine()) {
                    // Consume this request's headers before replying.
                }
                String markup = firstLine.startsWith("GET /draft ") ? DRAFT_PAGE : "<!doctype html><title>Previous entry</title>";
                byte[] page = markup.getBytes(StandardCharsets.UTF_8);
                var response = socket.getOutputStream();
                response.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nConnection: close\r\n"
                        + "Content-Length: " + page.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                response.write(page);
            } catch (IOException stopped) {
                if (server.isClosed()) return;
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
