package io.github.mymayankyadav.lemma;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserLayer;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.json.JSONObject;

/** Actual Canary MainActivity, Home, Gecko and B9 media notification. */
public final class MiniPlaybackInstrumentation extends Instrumentation {
    private static final String VIDEO_TITLE = "A24 inline video playing";
    private static final String EMBEDDED_TITLE = "A24 embedded video playing";
    private static final String AUDIO_TITLE = "A24 audio playing";
    private static final String BASE_PAGE = "https://localhost/lemma/a24-playback";

    private Bundle arguments;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        arguments = args == null ? Bundle.EMPTY : args;
        start();
    }

    @Override public void onStart() {
        var result = new Bundle();
        String selectedTest = arguments.getString("class");
        String photoTest = A27PhotoShareDevice.class.getName();
        boolean requireDelivery = photoTest.equals(selectedTest);
        boolean requireRefusal = (photoTest + "#retainsUnavailablePreview").equals(selectedTest);
        boolean imageShare = A33ImageShareDevice.class.getName().equals(selectedTest);
        try {
            if (A61ShareDevice.class.getName().equals(selectedTest)) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) throw new AssertionError("Use Android 10 or later");
                A61ShareDevice.run(this);
                result.putString(REPORT_KEY_STREAMRESULT, "A61_SHARE_PASS");
                finish(Activity.RESULT_OK, result);
                return;
            }
            if (requireDelivery || requireRefusal || imageShare) {
                // The photo fixtures share MediaStore pictures, which carry a real read grant (lemma-android #59).
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    throw new AssertionError("The photo fixtures share MediaStore pictures: use Android 10 or later");
                }
                if (imageShare) {
                    A33ImageShareDevice.run(this);
                    result.putString(REPORT_KEY_STREAMRESULT, "A33_IMAGE_SHARE_PASS a granted PNG and JPEG shared from the"
                        + " shell reach the Ask Claude preview; the walk's ungranted own-provider picture is refused");
                } else {
                    A27PhotoShareDevice.run(this, requireDelivery, arguments);
                    result.putString(REPORT_KEY_STREAMRESULT, requireDelivery
                        ? "A27_PHOTO_PASS exact preview text and JPEG at the B41 entry"
                        : "A27_PHOTO_REFUSAL_PASS preview retained on a Kit without the B41 entry");
                }
                finish(Activity.RESULT_OK, result);
                return;
            }
            Class<?> geckoView;
            try {
                Class.forName("org.lemma.browser.shell.mini.MiniBrowserView");
                geckoView = Class.forName("org.mozilla.geckoview.GeckoView");
            } catch (ClassNotFoundException pinnedBeforeB39) {
                result.putString(REPORT_KEY_STREAMRESULT, "A24_MEDIA_SKIPPED pinned Kit predates B39");
                finish(Activity.RESULT_OK, result);
                return;
            }
            check(getTargetContext().getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE),
                "Use a device with system picture-in-picture support");
            runPlayback(geckoView, false);
            runPlayback(geckoView, true);
            try (var fixture = new PlaybackServer()) {
                A26MenuMiniDevice.run(this, fixture.address("a26-menu"), fixture.address("a26-destination"));
            }
            result.putString(REPORT_KEY_STREAMRESULT, "A24_MEDIA_PASS inline and embedded video Home PiP, same tab, and audio notification without PiP"
                + "\nA26_MENU_PASS cold Preview and warm Open in mini browser on a long-pressed Personal link");
            finish(Activity.RESULT_OK, result);
        } catch (Exception | AssertionError failure) {
            result.putString(REPORT_KEY_STREAMRESULT, (imageShare ? "A33_IMAGE_SHARE_FAIL "
                : requireDelivery || requireRefusal ? "A27_PHOTO_FAIL " : "A24_MEDIA_FAIL ")
                + Log.getStackTraceString(failure));
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void runPlayback(Class<?> geckoType, boolean embedded) throws Exception {
        // The library instrumentation cannot check the installed app's Capacitor window. Check all three here.
        String app = getTargetContext().getPackageName();
        for (String name : new String[] { MainActivity.class.getName(),
                "io.github.mymayankyadav.lemma.browser.BrowserActivity", "org.lemma.browser.shell.PrivateWindowActivity" }) {
            var window = getTargetContext().getPackageManager().getActivityInfo(new android.content.ComponentName(app, name), 0);
            check(app.equals(window.taskAffinity) && window.launchMode == android.content.pm.ActivityInfo.LAUNCH_SINGLE_TOP,
                    name + " needs singleTop and Lemma's task");
        }
        var intent = new Intent(getTargetContext(), MainActivity.class).setAction(Intent.ACTION_MAIN)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        var activity = (MainActivity) startActivitySync(intent);
        var videoController = new AtomicReference<MediaController>();
        try (var fixture = new PlaybackServer()) {
            var layer = await("Canary mini browser did not attach to MainActivity", () -> MiniBrowserLayer.find(activity));
            var state = new AtomicReference<JSONObject>();
            ui(() -> {
                activity.getBridge().getWebView().loadDataWithBaseURL(BASE_PAGE, "<!doctype html><title>Media fixture workspace</title>",
                    "text/html", "UTF-8", BASE_PAGE);
                layer.setStateListener(state::set);
                return null;
            });
            if (!embedded) verifyAudioWithoutPip(activity, fixture, geckoType, layer, state, intent);

            var video = open(activity, layer, state, geckoType, fixture.address(embedded ? "embedded" : "video"));
            tap(video.view());
            String title = embedded ? EMBEDDED_TITLE : VIDEO_TITLE;
            videoController.set(await(title + " never reached the media session", () -> state.get() != null && title.equals(state.get().optString("title"))
                ? playing(embedded ? null : VIDEO_TITLE) : null));
            ui(() -> {
                check(!activity.isInPictureInPictureMode(), "The video must start inline");
                return null;
            });
            home();
            await("Home did not enter PiP for " + title, () -> activity.isInPictureInPictureMode() ? true : null);
            ui(() -> {
                check(session(geckoType, video.view()) == video.session(), "PiP replaced the playing Personal session");
                check(video.id().equals(state.get().optString("tabId")), "PiP selected a different Personal tab");
                return null;
            });
        } finally {
            ui(() -> {
                MediaController controller = videoController.get();
                if (controller != null) controller.getTransportControls().stop();
                activity.finish();
                return null;
            });
            await("The finished playback fixture Activity stayed alive", () -> activity.isDestroyed() ? true : null);
        }
    }

    private void verifyAudioWithoutPip(MainActivity activity, PlaybackServer fixture, Class<?> geckoType,
            MiniBrowserLayer layer, AtomicReference<JSONObject> state, Intent intent) throws Exception {
        var audio = open(activity, layer, state, geckoType, fixture.address("audio"));
        tap(audio.view());
        var controller = await("Audio did not reach the existing B9 playback notification", () -> playing(AUDIO_TITLE));
        home();
        await("Home did not leave the audio tab as a retained bubble", () -> state.get() != null
            && "bubble".equals(state.get().optString("mode")) && !activity.hasWindowFocus() ? true : null);
        ui(() -> {
            check(!activity.isInPictureInPictureMode(), "Audio-only playback opened PiP");
            check(session(geckoType, audio.view()) == audio.session(), "Home replaced the playing audio session");
            check(playing(AUDIO_TITLE) != null, "Audio stopped when MainActivity left the foreground");
            return null;
        });
        getTargetContext().startActivity(intent);
        await("MainActivity did not return after audio Home", () -> activity.hasWindowFocus() ? true : null);
        ui(() -> { controller.getTransportControls().stop(); return null; });
        await("The audio fixture did not stop", () -> playing(AUDIO_TITLE) == null ? true : null);
    }

    private ActiveTab open(MainActivity activity, MiniBrowserLayer layer, AtomicReference<JSONObject> state, Class<?> gecko, String address)
            throws Exception {
        var request = new JSONObject().put("url", address).put("mode", "float").put("from", "other");
        await("The workspace could not open a real Personal page", () -> {
            if (!activity.hasWindowFocus()) return null;
            var opened = new AtomicReference<JSONObject>();
            layer.peek(request, opened::set);
            return opened.get() != null && opened.get().optBoolean("shown") ? true : null;
        });
        return await("The inline media page did not render in Gecko", () -> {
            var page = state.get();
            View view = find(gecko, activity.getWindow().getDecorView());
            if (page == null || view == null || !address.equals(page.optString("url")) || page.optBoolean("loading")
                    || !"A24 playback ready".equals(page.optString("title"))) return null;
            Object session = session(gecko, view);
            return session == null ? null : new ActiveTab(page.optString("tabId"), view, session);
        });
    }

    private record ActiveTab(String id, View view, Object session) {}

    private static View find(Class<?> type, View view) {
        if (view.isShown() && view.getWidth() > 0 && type.isInstance(view)) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            var match = find(type, group.getChildAt(i));
            if (match != null) return match;
        }
        return null;
    }

    private static Object session(Class<?> type, View view) {
        try { return type.getMethod("getSession").invoke(view); }
        catch (ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
    }

    @SuppressWarnings("deprecation")
    private MediaController playing(String title) {
        NotificationManager notifications = getTargetContext().getSystemService(NotificationManager.class);
        for (var posted : notifications.getActiveNotifications()) {
            Notification notification = posted.getNotification();
            if (!"lemma_browser_media".equals(notification.getChannelId())) continue;
            MediaSession.Token token = notification.extras.getParcelable(Notification.EXTRA_MEDIA_SESSION);
            if (token == null) continue;
            var media = new MediaController(getTargetContext(), token);
            var metadata = media.getMetadata();
            var state = media.getPlaybackState();
            if ((title == null || metadata != null && title.equals(metadata.getString(MediaMetadata.METADATA_KEY_TITLE)))
                    && state != null && state.getState() == PlaybackState.STATE_PLAYING) return media;
        }
        return null;
    }

    /** Runs a command as the shell, the way adb does, and returns what it printed. */
    String shell(String command) throws Exception {
        try (var stream = new ParcelFileDescriptor.AutoCloseInputStream(getUiAutomation().executeShellCommand(command))) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private void home() throws Exception {
        try (var stream = new ParcelFileDescriptor.AutoCloseInputStream(
            getUiAutomation().executeShellCommand("input keyevent KEYCODE_HOME"))) {
            stream.readAllBytes();
        }
    }

    private void tap(View view) {
        Rect target = ui(() -> {
            var bounds = new Rect();
            check(view.getGlobalVisibleRect(bounds) && !bounds.isEmpty(), "The media control is outside the visible Gecko page");
            int[] position = new int[2];
            view.getLocationOnScreen(position);
            return new Rect(position[0], position[1], position[0] + view.getWidth(), position[1] + view.getHeight());
        });
        long down = SystemClock.uptimeMillis();
        for (int action : new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, target.exactCenterX(), target.exactCenterY(), 0);
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            try { sendPointerSync(event); } finally { event.recycle(); }
        }
    }

    <T> T await(String failure, Supplier<T> action) {
        long deadline = SystemClock.uptimeMillis() + 12_000;
        while (SystemClock.uptimeMillis() < deadline) {
            T value = ui(action);
            if (value != null) return value;
            SystemClock.sleep(50);
        }
        throw new AssertionError(failure);
    }

    <T> T ui(Supplier<T> action) {
        var reply = new CompletableFuture<T>();
        runOnMainSync(() -> {
            try { reply.complete(action.get()); }
            catch (RuntimeException | AssertionError failure) { reply.completeExceptionally(failure); }
        });
        return reply.join();
    }

    private static void check(boolean condition, String failure) { if (!condition) throw new AssertionError(failure); }

    private final class PlaybackServer implements AutoCloseable {
        private final ServerSocket socket;
        private final ServerSocket child;
        private final byte[] video;
        private final byte[] tone = wav();

        PlaybackServer() throws Exception {
            try (InputStream fixture = getContext().getAssets().open("a24-media/inline-video.webm.b64")) {
                video = Base64.decode(fixture.readAllBytes(), Base64.DEFAULT);
            }
            socket = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
            child = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
            start(socket);
            start(child);
        }

        private void start(ServerSocket listener) {
            Thread server = new Thread(() -> serve(listener), "a24-media-fixture");
            server.setDaemon(true);
            server.start();
        }

        String address(String kind) { return "http://127.0.0.1:" + socket.getLocalPort() + "/" + kind; }

        private void serve(ServerSocket listener) {
            while (!listener.isClosed()) try (var request = listener.accept()) {
                request.setSoTimeout(1_000);
                var reader = new java.io.BufferedReader(new java.io.InputStreamReader(request.getInputStream(), StandardCharsets.US_ASCII));
                String line = reader.readLine();
                if (line == null) continue;
                String path = line.split(" ")[1];
                while ((line = reader.readLine()) != null && !line.isEmpty()) { /* finish HTTP headers */ }
                String type = "text/html";
                byte[] content;
                if (path.equals("/media.webm")) { type = "video/webm"; content = video; }
                else if (path.equals("/tone.wav")) { type = "audio/wav"; content = tone; }
                else if (path.equals("/a26-menu")) content = """
                    <!doctype html><meta name=viewport content='width=device-width,initial-scale=1'>
                    <title>A26 link menu</title><p><a href='/a26-destination'>A26 reference link</a></p>
                    """.getBytes(StandardCharsets.UTF_8);
                else if (path.equals("/a26-destination")) content = "<title>A26 destination</title>".getBytes(StandardCharsets.UTF_8);
                else if (path.equals("/embedded")) content = embeddedPage().getBytes(StandardCharsets.UTF_8);
                else content = page(path.equals("/video") || path.equals("/player"), path.equals("/player")).getBytes(StandardCharsets.UTF_8);
                var output = request.getOutputStream();
                output.write(("HTTP/1.1 200 OK\r\nContent-Type: " + type + "\r\nContent-Length: " + content.length
                        + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                output.write(content);
            } catch (java.io.IOException ignored) { /* socket shutdown or tab navigation */ }
        }

        private String embeddedPage() {
            String origin = "http://127.0.0.1:" + child.getLocalPort();
            return """
                <!doctype html><meta name=viewport content='width=device-width,initial-scale=1'>
                <title>A24 playback ready</title>
                <style>html,body,iframe { width:100%%;height:100%%;margin:0;border:0 }</style>
                <iframe title="Embedded lecture" src="%s/player" allow="autoplay"></iframe>
                <script>
                  window.addEventListener('message', event => {
                    if (event.origin === '%s' && event.source === document.querySelector('iframe').contentWindow &&
                        event.data === 'a24-fixture-playing') document.title = '%s';
                  });
                </script>
                """.formatted(origin, origin, EMBEDDED_TITLE);
        }

        private String page(boolean video, boolean embedded) {
            String media = video ? "<video playsinline loop src=/media.webm></video>" : "<audio loop src=/tone.wav></audio>";
            String title = embedded ? EMBEDDED_TITLE : video ? VIDEO_TITLE : AUDIO_TITLE;
            return """
                <!doctype html><meta name=viewport content='width=device-width,initial-scale=1'>
                <title>A24 playback ready</title>
                <style>html,body { height:100%;margin:0 } button { position:absolute;inset:0;width:100%%;height:100%%;z-index:1 }
                video { width:100%%;height:100%%;object-fit:contain }</style>
                %s<button>Play fixture media</button>
                <script>
                  const media = document.querySelector('video,audio');
                  document.querySelector('button').onclick = async event => {
                    if (navigator.mediaSession) navigator.mediaSession.metadata = new MediaMetadata({title:'%s'});
                    await media.play();
                    event.target.remove();
                    document.title = '%s';
                    if (window !== window.top) window.parent.postMessage('a24-fixture-playing', '%s');
                  };
                </script>
                """.formatted(media, title, title, "http://127.0.0.1:" + socket.getLocalPort());
        }

        @Override public void close() throws java.io.IOException {
            try { socket.close(); } finally { child.close(); }
        }

        private static byte[] wav() {
            int samples = 8_000;
            int bytes = samples * 2;
            var pcm = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
            pcm.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + bytes);
            pcm.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 1);
            pcm.putInt(samples).putInt(samples * 2).putShort((short) 2).putShort((short) 16);
            pcm.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(bytes);
            for (int sample = 0; sample < samples; sample++) pcm.putShort((short) (4_096 * Math.sin(sample * 2 * Math.PI * 440 / samples)));
            return pcm.array();
        }
    }
}
