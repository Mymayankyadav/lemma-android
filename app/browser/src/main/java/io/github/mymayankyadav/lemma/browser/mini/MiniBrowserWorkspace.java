package io.github.mymayankyadav.lemma.browser.mini;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Rect;
import android.os.Build;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import io.github.mymayankyadav.lemma.browser.R;

/** Measures the Capacitor WebView and its native browser sibling in MainActivity's window. */
final class MiniBrowserWorkspace extends ViewGroup {
    interface Listener {
        void onWorkspaceGeometry(boolean keyboard, boolean wide);
        void onOwnerInput();
    }

    private final Activity activity;
    private final WebView webView;
    private final CaptureSafeFrame overlay;
    private final ImageButton options;
    private final Listener listener;
    private final int[] windowLocation = new int[2];
    private final Rect visibleDisplay = new Rect();
    private final Rect protectedCapture = new Rect();
    private final Runnable reportGeometry = this::reportGeometry;
    private final android.view.ViewTreeObserver.OnGlobalFocusChangeListener focusChanged =
            (oldFocus, newFocus) -> scheduleGeometry();
    private final android.view.ViewTreeObserver.OnGlobalLayoutListener windowChanged = this::scheduleGeometry;
    private MiniBrowserKit.Snapshot snapshot;
    private WorkspaceBrowserSafety.Capture capture;
    private MiniBrowserHostLayout.Frame webBounds = new MiniBrowserHostLayout.Frame(0, 0, 0, 0);
    private MiniBrowserHostLayout.Frame browserBounds = webBounds;
    private boolean obscured = true;
    private boolean pictureInPicture;
    private boolean v12;
    private MiniLook lookWatch;
    private MiniBrowserKit kit;
    private View running;

    void running(View view) {
        if (running == view) return;
        if (running != null) removeView(running);
        running = view;
        if (view != null) {
            addView(view, indexOfChild(overlay), new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            showRunningControl();
        }
    }

    private void showRunningControl() {
        if (running == null) return;
        boolean show = !obscured && !pictureInPicture && overlay.getVisibility() != VISIBLE;
        running.setVisibility(show ? VISIBLE : INVISIBLE);
    }

    MiniBrowserWorkspace(Activity activity, WebView webView, Listener listener) {
        super(activity);
        this.activity = activity;
        this.webView = webView;
        this.listener = listener;
        v12 = MiniLook.enabled(activity);
        setClipChildren(true);
        overlay = new CaptureSafeFrame();
        // Laid out but not drawn until a snapshot shows a window or bubble (lemma-android #58).
        overlay.setVisibility(INVISIBLE);
        options = new ImageButton(activity);
        options.setImageResource(android.R.drawable.ic_menu_more);
        options.setContentDescription(activity.getText(R.string.mini_host_options));
        options.setFilterTouchesWhenObscured(true);
        options.setVisibility(GONE);
        options.setElevation(dp(8));
        setOnApplyWindowInsetsListener((view, insets) -> {
            requestLayout();
            scheduleGeometry();
            return insets;
        });
    }

    void mount(MiniBrowserKit kit) {
        this.kit = kit;
        addView(webView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        overlay.addView(kit.view(), new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        overlay.addView(options, new FrameLayout.LayoutParams(0, 0));
        addView(overlay, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        updatePageColor();
    }

    ImageButton options() { return options; }

    void render(MiniBrowserKit.Snapshot next, boolean covered, boolean pip) {
        MiniBrowserKit.Layout previous = snapshot == null ? null : snapshot.layout();
        MiniBrowserKit.Layout layout = next == null ? null : next.layout();
        boolean changed = !java.util.Objects.equals(previous, layout) || obscured != covered
                || pictureInPicture != pip || (snapshot == null ? next != null : next == null || snapshot.mode() != next.mode());
        snapshot = next;
        obscured = covered;
        pictureInPicture = pip;
        // INVISIBLE, not GONE: the kit still needs its size to place a window or bubble when one opens.
        overlay.setVisibility(MiniBrowserHostLayout.showsNativeLayer(next, covered, pip) ? VISIBLE : INVISIBLE);
        webView.setVisibility(pip ? INVISIBLE : VISIBLE);
        showRunningControl();
        if (changed) requestLayout();
    }

    void setCapture(WorkspaceBrowserSafety.Capture next) {
        if (java.util.Objects.equals(capture, next)) return;
        capture = next;
        requestLayout();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        lookWatch = MiniLook.watch(activity, this::refreshLook);
        refreshLook();
        getViewTreeObserver().addOnGlobalFocusChangeListener(focusChanged);
        getViewTreeObserver().addOnGlobalLayoutListener(windowChanged);
        requestApplyInsets();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (lookWatch != null) {
            lookWatch.close();
            lookWatch = null;
        }
        removeCallbacks(reportGeometry);
        getViewTreeObserver().removeOnGlobalFocusChangeListener(focusChanged);
        getViewTreeObserver().removeOnGlobalLayoutListener(windowChanged);
        super.onDetachedFromWindow();
    }

    private void refreshLook() {
        v12 = MiniLook.enabled(activity);
        if (v12) options.setVisibility(GONE);
        updatePageColor();
        requestLayout();
    }

    private void updatePageColor() {
        if (v12 && kit != null) {
            boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
            setBackgroundColor(kit.v12PageColor(night));
        } else {
            setBackground(null);
        }
    }

    @Override
    protected void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (v12) updatePageColor();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int height = MeasureSpec.getSize(heightSpec);
        setMeasuredDimension(width, height);
        calculateFrames(width, height);
        webView.measure(exact(webBounds.width()), exact(webBounds.height()));
        if (running != null) running.measure(exact(webBounds.width()), exact(webBounds.height()));
        configureOptions();
        overlay.measure(exact(browserBounds.width()), exact(browserBounds.height()));
    }

    private void calculateFrames(int width, int height) {
        Rect insets = localInsets(width, height);
        MiniBrowserHostLayout.Dock dock = MiniBrowserHostLayout.dockFor(snapshot, !obscured && !pictureInPicture);
        int captureHeight = 0;
        if (dock == MiniBrowserHostLayout.Dock.NONE) {
            captureHeight = dp(56);
            if (capture != null) {
                int captureSpace = (int) Math.ceil(height * (1f - capture.top()));
                captureHeight = Math.max(captureHeight, captureSpace - insets.bottom);
            }
        }
        browserBounds = MiniBrowserHostLayout.browser(width, height, insets.left, insets.top, insets.right,
                insets.bottom, captureHeight, pictureInPicture);
        MiniBrowserKit.Frame workspace = snapshot == null || snapshot.layout() == null ? null : snapshot.layout().workspace();
        webBounds = MiniBrowserHostLayout.workspace(width, height, browserBounds, dock,
                workspace == null ? width : dp(workspace.width()), workspace == null ? height : dp(workspace.height()),
                pictureInPicture);

        if (capture == null || pictureInPicture) {
            protectedCapture.setEmpty();
        } else {
            protectedCapture.set(
                    (int) Math.floor(webBounds.width() * capture.left()) - browserBounds.left(),
                    (int) Math.floor(webBounds.height() * capture.top()) - browserBounds.top(),
                    (int) Math.ceil(webBounds.width() * capture.right()) - browserBounds.left(),
                    (int) Math.ceil(webBounds.height() * capture.bottom()) - browserBounds.top());
        }
    }

    private Rect localInsets(int width, int height) {
        WindowInsets current = getRootWindowInsets();
        if (current == null) return new Rect();
        int left, top, right, bottom;
        Rect window;
        getLocationOnScreen(windowLocation);
        if (Build.VERSION.SDK_INT >= 30) {
            Insets bars = current.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            left = bars.left;
            top = bars.top;
            right = bars.right;
            bottom = Math.max(bars.bottom, current.getInsets(WindowInsets.Type.ime()).bottom);
            window = activity.getWindowManager().getCurrentWindowMetrics().getBounds();
        } else {
            left = current.getStableInsetLeft();
            top = current.getStableInsetTop();
            right = current.getStableInsetRight();
            bottom = current.getStableInsetBottom();
            if (Build.VERSION.SDK_INT >= 28 && current.getDisplayCutout() != null) {
                var cutout = current.getDisplayCutout();
                left = Math.max(left, cutout.getSafeInsetLeft());
                top = Math.max(top, cutout.getSafeInsetTop());
                right = Math.max(right, cutout.getSafeInsetRight());
                bottom = Math.max(bottom, cutout.getSafeInsetBottom());
            }
            View decor = activity.getWindow().getDecorView();
            int[] decorLocation = new int[2];
            decor.getLocationOnScreen(decorLocation);
            window = new Rect(decorLocation[0], decorLocation[1], decorLocation[0] + decor.getWidth(),
                    decorLocation[1] + decor.getHeight());
            getWindowVisibleDisplayFrame(visibleDisplay);
            if (visibleDisplay.bottom > window.top && visibleDisplay.bottom < window.bottom) {
                bottom = Math.max(bottom, window.bottom - visibleDisplay.bottom);
            }
        }
        return new Rect(Math.max(0, window.left + left - windowLocation[0]),
                Math.max(0, window.top + top - windowLocation[1]),
                Math.max(0, windowLocation[0] + width - (window.right - right)),
                Math.max(0, windowLocation[1] + height - (window.bottom - bottom)));
    }

    private void configureOptions() {
        if (!MiniBrowserHostLayout.showsOptions(snapshot, obscured, pictureInPicture, v12)) {
            options.setVisibility(GONE);
            return;
        }
        MiniBrowserKit.Frame card = snapshot.layout().browser();
        int size = dp(48);
        int gap = dp(4);
        var captureBounds = protectedCapture.isEmpty() ? null : new MiniBrowserHostLayout.Frame(
                protectedCapture.left, protectedCapture.top, protectedCapture.right, protectedCapture.bottom);
        int left = dp(card.left()), top = dp(card.top());
        int right = left + dp(card.width()), bottom = top + dp(card.height());
        MiniBrowserHostLayout.Frame placement;
        if (snapshot.mode() == MiniBrowserKit.Mode.FLOAT) {
            var cardBounds = new MiniBrowserHostLayout.Frame(left, top, right, bottom);
            placement = MiniBrowserHostLayout.floatingOptions(cardBounds, captureBounds, browserBounds.width(),
                    browserBounds.height(), size, gap);
        } else {
            var dock = MiniBrowserHostLayout.dockFor(snapshot, true);
            int x = dock == MiniBrowserHostLayout.Dock.SIDE ? left - size - gap : Math.max(0, right - size);
            int y = dock == MiniBrowserHostLayout.Dock.SIDE ? top + gap : top - size - gap;
            if (dock == MiniBrowserHostLayout.Dock.BOTTOM && y < 0) y = bottom + gap;
            var preferred = new MiniBrowserHostLayout.Frame(x, y, x + size, y + size);
            placement = MiniBrowserHostLayout.optionsFrame(preferred, captureBounds, browserBounds.width(),
                    browserBounds.height(), dock, gap);
        }
        if (placement == null) {
            options.setVisibility(GONE);
            return;
        }
        options.setVisibility(VISIBLE);
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) options.getLayoutParams();
        if (params.width != size || params.height != size
                || params.leftMargin != placement.left() || params.topMargin != placement.top()) {
            params.width = size;
            params.height = size;
            params.leftMargin = placement.left();
            params.topMargin = placement.top();
            // Capture can move while the overlay keeps the same size. Relayout its child only on a change.
            options.setLayoutParams(params);
        }
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        applyFrame(webView, webBounds);
        if (running != null) applyFrame(running, webBounds);
        applyFrame(overlay, browserBounds);
        scheduleGeometry();
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) listener.onOwnerInput();
        return super.dispatchTouchEvent(event);
    }

    private void scheduleGeometry() {
        removeCallbacks(reportGeometry);
        post(reportGeometry);
    }

    private void reportGeometry() {
        if (!isAttachedToWindow()) return;
        WindowInsets insets = getRootWindowInsets();
        boolean imeVisible;
        if (Build.VERSION.SDK_INT >= 30 && insets != null) {
            imeVisible = insets.isVisible(WindowInsets.Type.ime());
        } else {
            getWindowVisibleDisplayFrame(visibleDisplay);
            int difference = getRootView().getHeight() - visibleDisplay.height();
            imeVisible = difference > dp(96);
        }
        Configuration config = getResources().getConfiguration();
        boolean wide = getWidth() >= dp(600) || config.orientation == Configuration.ORIENTATION_LANDSCAPE;
        listener.onWorkspaceGeometry(imeVisible && webView.hasFocus(), wide);
    }

    private int dp(float size) { return Math.round(size * getResources().getDisplayMetrics().density); }

    private static int exact(int dimension) { return MeasureSpec.makeMeasureSpec(dimension, MeasureSpec.EXACTLY); }

    private static void applyFrame(View view, MiniBrowserHostLayout.Frame frame) {
        view.layout(frame.left(), frame.top(), frame.right(), frame.bottom());
    }

    private final class CaptureSafeFrame extends FrameLayout {
        CaptureSafeFrame() { super(MiniBrowserWorkspace.this.activity); }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            int save = canvas.save();
            if (!protectedCapture.isEmpty()) canvas.clipOutRect(protectedCapture);
            super.dispatchDraw(canvas);
            canvas.restoreToCount(save);
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN && protectedCapture.contains(
                    (int) event.getX(), (int) event.getY())) return false;
            return super.dispatchTouchEvent(event);
        }
    }
}
