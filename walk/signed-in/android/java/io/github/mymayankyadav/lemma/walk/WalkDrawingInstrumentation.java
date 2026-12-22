package io.github.mymayankyadav.lemma.walk;

import android.app.Application;
import android.app.Instrumentation;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inspector.WindowInspector;
import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Pictures of windows that a screenshot rightly shows as black. This runs inside the app's own processes, in the test APK
 * only, and asks the app's views to draw themselves into a bitmap. It never touches a window's flags: it reports them, so
 * the walk can check that a protected window still is one. Every picture carries a strip that says how it was made.
 * Only the emulator's shell can ask (the request needs android.permission.DUMP), and the file stays in the app's folder.
 */
public final class WalkDrawingInstrumentation extends Instrumentation {
    static final String DRAW = "io.github.mymayankyadav.lemma.walk.DRAW";
    private static final String LABEL = "Rendered inside the app by the walk's test build. On the phone this window is ";
    private static final int STRIP = 72;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        String process = Application.getProcessName();
        getTargetContext().registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent request) {
                // Each process of the app hears the request; the one it names answers.
                if (!process.equals(request.getStringExtra("process"))) return;
                PendingResult reply = goAsync();
                draw(context, String.valueOf(request.getStringExtra("name")), reply);
            }
        }, new IntentFilter(DRAW), android.Manifest.permission.DUMP, null, Context.RECEIVER_EXPORTED);
    }

    /** One visible window, bottom first. */
    private record Seen(View root, WindowManager.LayoutParams params, int x, int y) {}

    /** A web page's own pixels: the page is drawn by the engine, not by a view. */
    private record Page(Object pixels, int x, int y) {}

    private void draw(Context context, String name, BroadcastReceiver.PendingResult reply) {
        try {
            if (!name.matches("[a-z0-9-]{1,80}")) throw new IllegalArgumentException("Unexpected picture name");
            List<Seen> windows = new ArrayList<>();
            List<Page> pages = new ArrayList<>();
            JSONArray told = new JSONArray();
            int width = 0;
            int height = 0;
            for (View root : WindowInspector.getGlobalWindowViews()) {
                if (!root.isShown() || root.getWidth() == 0 || !(root.getLayoutParams() instanceof WindowManager.LayoutParams params)) continue;
                int[] at = new int[2];
                root.getLocationOnScreen(at);
                windows.add(new Seen(root, params, at[0], at[1]));
                width = Math.max(width, at[0] + root.getWidth());
                height = Math.max(height, at[1] + root.getHeight());
                boolean secure = (params.flags & WindowManager.LayoutParams.FLAG_SECURE) != 0;
                told.put(new JSONObject().put("title", String.valueOf(params.getTitle())).put("secure", secure));
                collectPages(root, pages);
            }
            if (windows.isEmpty()) throw new IllegalStateException("This process shows no window");
            // The views are drawn now, on the main thread; the engine hands its pixels over a little later.
            List<Bitmap> layers = new ArrayList<>();
            for (Seen window : windows) {
                Bitmap layer = Bitmap.createBitmap(window.root().getWidth(), window.root().getHeight(), Bitmap.Config.ARGB_8888);
                window.root().draw(new Canvas(layer));
                layers.add(layer);
            }
            int wide = width;
            int high = height;
            new Thread(() -> compose(context, name, windows, layers, pages, told, wide, high, reply), "walk-drawing").start();
        } catch (Exception | LinkageError failure) {
            answer(reply, null, failure);
        }
    }

    private static void collectPages(View view, List<Page> pages) throws ReflectiveOperationException {
        if (!view.isShown()) return;
        // By name, so the walk's helpers need no copy of the engine.
        if (view.getClass().getName().equals("org.mozilla.geckoview.GeckoView") && view.getWidth() > 0) {
            int[] at = new int[2];
            view.getLocationOnScreen(at);
            pages.add(new Page(view.getClass().getMethod("capturePixels").invoke(view), at[0], at[1]));
            return;
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) collectPages(group.getChildAt(i), pages);
        }
    }

    private static void compose(Context context, String name, List<Seen> windows, List<Bitmap> layers, List<Page> pages,
            JSONArray told, int width, int height, BroadcastReceiver.PendingResult reply) {
        try {
            Bitmap picture = Bitmap.createBitmap(width, height + STRIP, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(picture);
            int shown = 0;
            for (Page page : pages) {
                Object pixels = page.pixels().getClass().getMethod("poll", long.class).invoke(page.pixels(), 10_000L);
                if (pixels instanceof Bitmap bitmap) {
                    Bitmap plain = bitmap.getConfig() == Bitmap.Config.HARDWARE ? bitmap.copy(Bitmap.Config.ARGB_8888, false) : bitmap;
                    canvas.drawBitmap(plain, page.x(), page.y(), null);
                    shown++;
                }
            }
            boolean secure = false;
            for (int i = 0; i < windows.size(); i++) {
                Seen window = windows.get(i);
                secure |= (window.params().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0;
                if ((window.params().flags & WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0) {
                    canvas.drawColor(Color.argb(Math.round(255 * window.params().dimAmount), 0, 0, 0));
                }
                canvas.drawBitmap(layers.get(i), window.x(), window.y(), null);
            }
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(Color.WHITE);
            canvas.drawRect(0, height, width, height + STRIP, paint);
            paint.setColor(Color.BLACK);
            paint.setTextSize(22);
            String label = LABEL + (secure ? "protected and black in screenshots." : "not protected.");
            paint.setTextSize(Math.min(22, 22 * (width - 24) / paint.measureText(label)));
            canvas.drawText(label, 12, height + 45, paint);
            File folder = new File(context.getFilesDir(), "walk-drawings");
            if (!folder.isDirectory() && !folder.mkdirs()) throw new java.io.IOException("No folder for the picture");
            File file = new File(folder, name + ".png");
            try (FileOutputStream out = new FileOutputStream(file)) {
                picture.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
            answer(reply, new JSONObject().put("file", file.getAbsolutePath()).put("windows", told).put("pages", shown)
                .put("pagesAsked", pages.size()), null);
        } catch (Exception | LinkageError failure) {
            answer(reply, null, failure);
        }
    }

    private static void answer(BroadcastReceiver.PendingResult reply, JSONObject said, Throwable failure) {
        reply.setResultCode(failure == null ? 1 : 2);
        reply.setResultData(failure == null ? said.toString() : String.valueOf(failure));
        reply.finish();
    }
}
