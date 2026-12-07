package io.github.mymayankyadav.lemma.browser.siteaccess;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.lemma.browser.approvals.LemmaColors;
import org.lemma.browser.approvals.LemmaTokens;

/** An owner approval in the browser's own window. Callers verify and store the signed grant. */
public final class SiteAccessApprovalSheet {
    private static final String READ_ONLY = "read-only";
    private static final String EVERYDAY = "everyday";
    private static final String SESSION = "session";
    private static final String UNTIL_REVOKED = "until-revoked";
    private static final Selection DEFAULT = new Selection(READ_ONLY, SESSION);
    private static final int MATCH = LinearLayout.LayoutParams.MATCH_PARENT;
    private static final int WRAP = LinearLayout.LayoutParams.WRAP_CONTENT;

    public enum Refusal {
        DECLINED("declined"), TIMEOUT("timeout"), INVALID("invalid");

        private final String wire;
        Refusal(String wire) { this.wire = wire; }
        public String wire() { return wire; }
    }

    public record Selection(String level, String duration) {
        public Selection {
            if ((!READ_ONLY.equals(level) && !EVERYDAY.equals(level))
                    || (!SESSION.equals(duration) && !UNTIL_REVOKED.equals(duration))) {
                throw new IllegalArgumentException("Unknown site access choice");
            }
        }
    }

    public record Outcome<T>(Selection selection, T approval, Refusal refusal) {
        public Outcome {
            Objects.requireNonNull(selection);
            if ((approval == null) == (refusal == null)) throw new IllegalArgumentException("Invalid decision");
        }
    }

    @FunctionalInterface
    public interface Passkey<T> {
        /** Starts one native signing attempt. Future cancellation must cancel the system request. */
        CompletableFuture<T> sign(Selection selection);
    }

    private final FrameLayout host;
    private final Consumer<Boolean> visibility;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Prompt<?> active;

    public SiteAccessApprovalSheet(FrameLayout host) { this(host, ignored -> {}); }

    public SiteAccessApprovalSheet(FrameLayout host, Consumer<Boolean> visibility) {
        this.host = Objects.requireNonNull(host);
        this.visibility = Objects.requireNonNull(visibility);
    }

    /** Shows one pending request. Exact origin and request validity are established by the caller. */
    public <T> CompletableFuture<Outcome<T>> show(String exactOrigin, String reason, BooleanSupplier ownerPresent,
            Passkey<T> passkey) {
        return show(exactOrigin, reason, ownerPresent, passkey, Long.MAX_VALUE);
    }

    /** answerBy is an optional earlier cutoff on the same monotonic clock as the tap guard. */
    public <T> CompletableFuture<Outcome<T>> show(String exactOrigin, String reason, BooleanSupplier ownerPresent,
            Passkey<T> passkey, long answerBy) {
        requireMainThread();
        if (active != null || !host.isAttachedToWindow() || !host.hasWindowFocus() || !host.isShown()
                || exactOrigin == null || exactOrigin.isEmpty() || reason == null || passkey == null
                || !isPresent(ownerPresent)) {
            return CompletableFuture.completedFuture(new Outcome<>(DEFAULT, null, Refusal.INVALID));
        }
        if (SystemClock.elapsedRealtime() >= answerBy) {
            return CompletableFuture.completedFuture(new Outcome<>(DEFAULT, null, Refusal.TIMEOUT));
        }
        var prompt = new Prompt<>(exactOrigin, reason, ownerPresent, passkey, answerBy);
        visibility.accept(true);
        active = prompt;
        try { prompt.attach(); }
        catch (RuntimeException failure) {
            prompt.decision.dismiss();
            throw failure;
        }
        return prompt.result;
    }

    /** Use for Back, session cancellation and loss of the owning Activity. */
    public boolean dismiss() {
        requireMainThread();
        if (active == null) return false;
        active.decision.dismiss();
        return true;
    }

    /** True while the approved tap is awaiting native authentication or the browser's focus. */
    public boolean isAuthenticating() {
        requireMainThread();
        return active != null && active.decision.isAuthenticating();
    }

    private final class Prompt<T> {
        private final Context context = host.getContext();
        private final LemmaColors palette = (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES ? LemmaTokens.INSTANCE.getWarmGraphite() : LemmaTokens.INSTANCE.getWarmPaper();
        private final CompletableFuture<Outcome<T>> result = new CompletableFuture<>();
        private final ArrayList<BackgroundView> background = new ArrayList<>();
        private final FrameLayout overlay;
        private final RadioGroup access;
        private final RadioGroup duration;
        private final Button approve;
        private final Button decline;
        private final TextView clock;
        private final TextView status;
        private final SiteAccessApprovalDecision<T> decision;
        private final Runnable tick;
        private Selection signedSelection;
        private boolean drawn;

        Prompt(String origin, String reason, BooleanSupplier ownerPresent, Passkey<T> passkey, long answerBy) {
            overlay = new FrameLayout(context) {
                @Override protected void dispatchDraw(Canvas canvas) {
                    super.dispatchDraw(canvas);
                    if (!drawn && isAttachedToWindow() && isShown() && getWindowVisibility() == VISIBLE
                            && getWidth() > 0 && getHeight() > 0) {
                        drawn = true;
                        long firstDraw = SystemClock.elapsedRealtime();
                        main.post(() -> decision.presented(firstDraw));
                    }
                }

                @Override public void onWindowFocusChanged(boolean focused) {
                    super.onWindowFocusChanged(focused);
                    if (focused) main.post(decision::refresh);
                    else if (!decision.isAuthenticating()) main.post(decision::dismiss);
                }

                @Override public void onVisibilityAggregated(boolean visible) {
                    super.onVisibilityAggregated(visible);
                    if (!visible && isAttachedToWindow()) main.post(decision::dismiss);
                }

                @Override protected void onDetachedFromWindow() {
                    super.onDetachedFromWindow();
                    main.post(decision::dismiss);
                }

                @Override public boolean dispatchKeyEvent(KeyEvent event) {
                    if (event.getKeyCode() != KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event);
                    if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) decision.dismiss();
                    return true;
                }

                @Override public boolean onFilterTouchEventForSecurity(MotionEvent event) {
                    return (Build.VERSION.SDK_INT < 29 || (event.getFlags() & MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) == 0)
                            && super.onFilterTouchEventForSecurity(event);
                }
            };
            overlay.setBackgroundColor(0x70141413);
            overlay.setClickable(true);
            overlay.setFilterTouchesWhenObscured(true);
            overlay.setFocusableInTouchMode(true);
            if (Build.VERSION.SDK_INT >= 28) overlay.setAccessibilityPaneTitle("Site access request");

            var sheet = new ScrollView(context) {
                @Override protected void onMeasure(int widthSpec, int heightSpec) {
                    int limit = Math.round(MeasureSpec.getSize(heightSpec) * 0.88f);
                    super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
                }
            };
            sheet.setBackground(rounded(palette.getSurfaceOverlay(), 24));
            sheet.setClipToOutline(true);
            sheet.setElevation(dp(8));
            var content = new LinearLayout(context);
            content.setOrientation(LinearLayout.VERTICAL);
            content.setPadding(dp(20), dp(20), dp(20), dp(20));
            sheet.addView(content, new FrameLayout.LayoutParams(MATCH, WRAP));
            overlay.addView(sheet, new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));

            content.addView(label("Site access request", 14, palette.getTrustAi(), true));
            TextView originHeading = label(origin, 27, palette.getTextPrimary(), true);
            originHeading.setTextDirection(View.TEXT_DIRECTION_LTR);
            originHeading.setContentDescription("Requested origin, " + origin);
            if (Build.VERSION.SDK_INT >= 28) originHeading.setAccessibilityHeading(true);
            add(content, originHeading, 4);

            var explanation = new LinearLayout(context);
            explanation.setOrientation(LinearLayout.VERTICAL);
            explanation.setPadding(dp(12), dp(10), dp(12), dp(10));
            explanation.setBackground(rounded(palette.getSurfaceMuted(), 12));
            explanation.addView(label("Why Claude is asking", 14, palette.getTextPrimary(), true));
            add(explanation, label(reason.trim().isEmpty() ? "No reason was provided." : reason, 16, palette.getTextSecondary(), false), 2);
            add(content, explanation, 12);

            access = options(content, "Access", "Read only", READ_ONLY, "Everyday", EVERYDAY);
            duration = options(content, "How long", "This session only", SESSION, "Until I revoke", UNTIL_REVOKED);
            approve = action("Approve with passkey", "Approve with passkey for " + origin, true);
            decline = action("Don't", "Don't allow access to " + origin, false);
            add(content, approve, 12);
            add(content, decline, 8);

            clock = label("", 13, palette.getTextSecondary(), false);
            add(content, clock, 8);
            status = label("Waiting for passkey confirmation", 13, palette.getTextSecondary(), false);
            status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            add(content, status, 4);

            decision = new SiteAccessApprovalDecision<>(SystemClock::elapsedRealtime, main::post, overlay::hasWindowFocus,
                    () -> !result.isDone() && overlay.isAttachedToWindow() && overlay.isShown()
                            && overlay.getWindowVisibility() == View.VISIBLE && isPresent(ownerPresent),
                    this::render, this::finish, answerBy);
            tick = decision::refresh;
            approve.setOnClickListener(ignored -> decision.approve(() -> {
                signedSelection = selection();
                return passkey.sign(signedSelection);
            }));
            decline.setOnClickListener(ignored -> decision.decline());
            result.whenComplete((value, failure) -> {
                if (result.isCancelled()) {
                    if (Looper.myLooper() == main.getLooper()) decision.dismiss();
                    else main.post(decision::dismiss);
                }
            });
            render();
        }

        void attach() {
            for (int index = 0; index < host.getChildCount(); index++) {
                View sibling = host.getChildAt(index);
                background.add(new BackgroundView(sibling, sibling.getImportantForAccessibility()));
                sibling.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            }
            host.addView(overlay, new FrameLayout.LayoutParams(MATCH, MATCH));
            overlay.requestFocus();
        }

        private Selection selection() {
            return new Selection((String) access.findViewById(access.getCheckedRadioButtonId()).getTag(),
                    (String) duration.findViewById(duration.getCheckedRadioButtonId()).getTag());
        }

        private void finish(T approval, SiteAccessApprovalDecision.Failure failure) {
            if (active != this) return;
            active = null;
            main.removeCallbacks(tick);
            host.removeView(overlay);
            for (var hidden : background) {
                hidden.view().setImportantForAccessibility(hidden.importance());
            }
            visibility.accept(false);
            Refusal refusal = failure == null ? null : switch (failure) {
                case DECLINED -> Refusal.DECLINED;
                case TIMEOUT -> Refusal.TIMEOUT;
                case INVALID -> Refusal.INVALID;
            };
            result.complete(new Outcome<>(signedSelection == null ? selection() : signedSelection, approval, refusal));
        }

        private void render() {
            approve.setEnabled(decision.canApprove());
            decline.setEnabled(decision.canDecline());
            boolean authenticating = decision.isAuthenticating();
            setOptionsEnabled(access, !authenticating);
            setOptionsEnabled(duration, !authenticating);
            status.setVisibility(authenticating ? View.VISIBLE : View.GONE);
            long seconds = (decision.remainingMillis() + 999) / 1_000;
            String time = String.format(Locale.ROOT, "Approval time left %d:%02d", seconds / 60, seconds % 60);
            if (!time.contentEquals(clock.getText())) {
                clock.setText(time);
                clock.setContentDescription("Approval time left, " + seconds / 60 + " minutes " + seconds % 60 + " seconds");
            }
            main.removeCallbacks(tick);
            long delay = decision.nextUpdateMillis();
            if (delay > 0) main.postDelayed(tick, delay);
        }

        private RadioGroup options(LinearLayout content, String title, String firstLabel, String firstValue,
                String secondLabel, String secondValue) {
            TextView heading = label(title, 16, palette.getTextPrimary(), true);
            if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
            add(content, heading, 12);
            var group = new RadioGroup(context);
            group.setOrientation(LinearLayout.VERTICAL);
            group.setId(View.generateViewId());
            heading.setLabelFor(group.getId());
            RadioButton first = option(title, firstLabel, firstValue);
            group.addView(first, new RadioGroup.LayoutParams(MATCH, WRAP));
            group.addView(option(title, secondLabel, secondValue), new RadioGroup.LayoutParams(MATCH, WRAP));
            group.check(first.getId());
            add(content, group, 2);
            return group;
        }

        private RadioButton option(String group, String text, String value) {
            var option = new RadioButton(context);
            option.setId(View.generateViewId());
            option.setTag(value);
            option.setText(text);
            option.setContentDescription(group + ", " + text);
            option.setTextSize(16);
            option.setTextColor((int) palette.getTextPrimary());
            option.setMinHeight(dp(48));
            option.setPadding(dp(4), 0, dp(4), 0);
            option.setButtonTintList(new ColorStateList(new int[][] {
                    {-android.R.attr.state_enabled}, {android.R.attr.state_checked}, {}
            }, new int[] {(int) palette.getTextDisabled(), (int) palette.getActionBg(), (int) palette.getTextSecondary()}));
            option.setFilterTouchesWhenObscured(true);
            return option;
        }

        private Button action(String text, String description, boolean primary) {
            var button = new Button(context);
            button.setText(text);
            button.setContentDescription(description);
            button.setAllCaps(false);
            button.setTextSize(16);
            button.setMinHeight(dp(48));
            button.setPadding(dp(12), dp(8), dp(12), dp(8));
            button.setFilterTouchesWhenObscured(true);
            long fill = primary ? palette.getActionBg() : palette.getSurfaceMuted();
            long foreground = primary ? palette.getTextOnAction() : palette.getStatusDangerMenu();
            var colors = new StateListDrawable();
            colors.addState(new int[] {-android.R.attr.state_enabled}, rounded(palette.getSurfaceTrack(), 12));
            colors.addState(new int[0], new RippleDrawable(ColorStateList.valueOf(0x33a8476d), rounded(fill, 12), null));
            button.setBackgroundTintList(null);
            button.setBackground(colors);
            button.setTextColor(new ColorStateList(new int[][] {{-android.R.attr.state_enabled}, {}},
                    new int[] {(int) palette.getTextDisabled(), (int) foreground}));
            return button;
        }

        private TextView label(String text, float size, long color, boolean bold) {
            var label = new TextView(context);
            label.setText(text);
            label.setTextSize(size);
            label.setTextColor((int) color);
            if (bold) label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            return label;
        }

        private GradientDrawable rounded(long color, int radius) {
            var shape = new GradientDrawable();
            shape.setColor((int) color);
            shape.setCornerRadius(dp(radius));
            return shape;
        }

        private void add(LinearLayout parent, View child, int top) {
            var layout = new LinearLayout.LayoutParams(MATCH, WRAP);
            layout.topMargin = dp(top);
            parent.addView(child, layout);
        }

        private int dp(int dp) { return Math.round(dp * context.getResources().getDisplayMetrics().density); }
    }

    private record BackgroundView(View view, int importance) {}

    private static void setOptionsEnabled(RadioGroup group, boolean enabled) {
        for (int index = 0; index < group.getChildCount(); index++) group.getChildAt(index).setEnabled(enabled);
    }

    private static boolean isPresent(BooleanSupplier ownerPresent) {
        try {
            return ownerPresent != null && ownerPresent.getAsBoolean();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static void requireMainThread() {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Approval needs the UI thread");
    }
}
