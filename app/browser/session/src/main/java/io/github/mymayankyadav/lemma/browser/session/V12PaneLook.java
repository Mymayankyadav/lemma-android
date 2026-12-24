package io.github.mymayankyadav.lemma.browser.session;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.TextView;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * A32 · the session pane in the kit's v12 look (lemma-control assets-v12 {@code v12/docs/v12-spec.md} sections 1 to 3,
 * as B42 draws the browser chrome). With the look off the pane keeps the platform widgets it was built with, and a
 * view drawn in the v12 look goes back to them when the look is turned off.
 */
final class V12PaneLook {
    /** What a view the pane built is for. The look of each role is fixed here, not at the call site. */
    enum Role { HEADING, STATUS, LABEL, BODY, MUTED, PRIMARY, TONAL, OUTLINE, FIELD, CHOICE, FORM, ROW }

    /** B42 {@code V12Tokens}: spec section 1. The kit keeps its copy internal, so the values are repeated here. */
    record Palette(int page, int surface, int sunken, int border, int hairline, int text, int muted, int tertiary,
                   int accent, int accentSoft, int accentInk, int onAccent) {}

    static final Palette DAY = new Palette(0xFFFAF9F5, 0xFFFFFFFF, 0xFFF0EEE6, 0xFFD4D1C9, 0xFFE3E0D7, 0xFF141413,
            0xFF5E5D59, 0xFF6C6B66, 0xFFA8476D, 0xFFF3E4E8, 0xFF7E3150, 0xFFFFFFFF);
    static final Palette NIGHT = new Palette(0xFF262624, 0xFF30302E, 0xFF1F1E1D, 0xFF50504D, 0xFF3D3D3A, 0xFFFAF9F5,
            0xFFC2C0B6, 0xFF9C9A92, 0xFFD885A2, 0xFF443138, 0xFFF2B8CB, 0xFF141413);

    /** Spec section 3 and B42: sheet top corners 24, controls 12, a 16 inset, 44 targets drawn at 48. */
    static final int SHEET_RADIUS_DP = 24;
    static final int CONTROL_RADIUS_DP = 12;
    static final int INSET_DP = 16;
    static final int TARGET_DP = 48;
    static final int SHEET_ELEVATION_DP = 6;
    /** Spec section 2: the sheet title, then the body and supporting sizes. No pane text is under 14. */
    static final float TITLE_SP = 18;
    static final float BODY_SP = 15;
    static final float SUPPORTING_SP = 14;
    /** The platform form the pane builds: {@code setupForm} pads 16 and its heading is 18. */
    private static final int PLAIN_FORM_PADDING_DP = 16;
    private static final float PLAIN_HEADING_SP = 18;

    private final Context context;
    private boolean line;

    void setLine(boolean enabled) { line = enabled; }

    private Palette colours() {
        return line ? LineNative.palette(context) : palette(context);
    }
    private final Map<View, Role> roles = new WeakHashMap<>();
    private final Map<TextView, Float> beforeLine = new WeakHashMap<>();
    private final Map<View, ViewGroup.LayoutParams> plainParams = new WeakHashMap<>();

    V12PaneLook(Context context) {
        this.context = context;
    }

    /** Night mode follows the app: the same configuration the kit's v12 chrome reads. */
    static Palette palette(Context context) {
        int night = context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return night == Configuration.UI_MODE_NIGHT_YES ? NIGHT : DAY;
    }

    <T extends View> T role(T view, Role role) {
        roles.put(view, role);
        return view;
    }

    Role roleOf(View view) {
        return roles.get(view);
    }

    /** Draws every view with a role under {@code root} in the v12 look, or back in its platform look. */
    void apply(View root, boolean v12) {
        Role role = roles.get(root);
        if (role != null) {
            if (v12 && line && root instanceof TextView text) {
                beforeLine.putIfAbsent(text, text.getLetterSpacing());
            }
            if (v12) v12(root, role, colours());
            else plain(root, role);
            if (root instanceof TextView text) {
                if (v12 && line) LineNative.type(text, role);
                else {
                    Float spacing = beforeLine.remove(text);
                    if (spacing != null) text.setLetterSpacing(spacing);
                }
            }
        }
        if (root instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) apply(group.getChildAt(index), v12);
        }
    }

    /** The pane at rest takes no space; while it holds a setup form or a session it is a raised v12 sheet. */
    void surface(View pane, boolean raised) {
        if (!raised) {
            pane.setBackground(null);
            pane.setPadding(0, 0, 0, 0);
            pane.setElevation(0);
            return;
        }
        Palette colors = colours();
        var sheet = new GradientDrawable();
        sheet.setColor(colors.surface());
        float radius = dp(SHEET_RADIUS_DP);
        sheet.setCornerRadii(new float[] {radius, radius, radius, radius, 0, 0, 0, 0});
        pane.setBackground(sheet);
        int inset = dp(INSET_DP);
        pane.setPadding(inset, inset, inset, inset);
        pane.setElevation(dp(SHEET_ELEVATION_DP));
    }

    private void v12(View view, Role role, Palette colors) {
        switch (role) {
            case HEADING, STATUS -> text((TextView) view, TITLE_SP, 600, colors.text(), 0);
            case LABEL -> text((TextView) view, BODY_SP, 600, colors.text(), dp(12));
            case BODY -> text((TextView) view, BODY_SP, 400, colors.text(), dp(8));
            case MUTED -> text((TextView) view, SUPPORTING_SP, 400, colors.muted(), dp(8));
            case PRIMARY -> button((Button) view, colors.accent(), 0, colors.onAccent());
            case TONAL -> button((Button) view, colors.accentSoft(), 0, colors.accentInk());
            case OUTLINE -> button((Button) view, colors.surface(), colors.border(), colors.text());
            case FIELD -> field((EditText) view, colors);
            case CHOICE -> choice((CompoundButton) view, colors);
            case FORM -> view.setPadding(0, 0, 0, 0);
            case ROW -> row((LinearLayout) view);
        }
    }

    private void text(TextView view, float sp, int weight, int color, int top) {
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setTypeface(weight(weight));
        view.setTextColor(color);
        view.setPadding(0, top, 0, 0);
    }

    private void button(Button view, int fill, int stroke, int ink) {
        var shape = new GradientDrawable();
        shape.setCornerRadius(dp(line ? 28 : CONTROL_RADIUS_DP));
        shape.setColor(fill);
        if (stroke != 0) shape.setStroke(dp(1), stroke);
        int ripple = (ink & 0x00FFFFFF) | 0x29000000;
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), shape, null));
        view.setStateListAnimator(null);
        view.setElevation(0);
        view.setTextColor(ink);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, BODY_SP);
        view.setTypeface(weight(500));
        view.setAllCaps(false);
        int target = dp(TARGET_DP);
        view.setMinHeight(target);
        view.setMinimumHeight(target);
        view.setMinWidth(target);
        view.setMinimumWidth(target);
        view.setPadding(dp(16), 0, dp(16), 0);
    }

    private void field(EditText view, Palette colors) {
        var shape = new GradientDrawable();
        shape.setCornerRadius(dp(CONTROL_RADIUS_DP));
        shape.setColor(colors.surface());
        shape.setStroke(dp(1), colors.border());
        view.setBackground(shape);
        view.setTextColor(colors.text());
        view.setHintTextColor(colors.muted());
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, BODY_SP);
        view.setTypeface(weight(400));
        int target = dp(TARGET_DP);
        view.setMinHeight(target);
        view.setMinimumHeight(target);
        view.setPadding(dp(14), dp(12), dp(14), dp(12));
        keepPlainParams(view);
        var params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(8);
        view.setLayoutParams(params);
    }

    private void choice(CompoundButton view, Palette colors) {
        int[][] states = {{android.R.attr.state_checked}, {}};
        view.setButtonTintList(new ColorStateList(states, new int[] {colors.accent(), colors.muted()}));
        view.setTextColor(colors.text());
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, BODY_SP);
        view.setTypeface(weight(400));
        int target = dp(TARGET_DP);
        view.setMinHeight(target);
        view.setMinimumHeight(target);
    }

    /** A row of buttons shares the width, 8 apart, 12 under what precedes it. A hidden button takes no space. */
    private void row(LinearLayout row) {
        int count = row.getChildCount();
        for (int index = 0; index < count; index++) {
            View child = row.getChildAt(index);
            keepPlainParams(child);
            var params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            params.topMargin = dp(12);
            if (index < count - 1) params.setMarginEnd(dp(8));
            child.setLayoutParams(params);
        }
    }

    private void keepPlainParams(View view) {
        if (!plainParams.containsKey(view) && view.getLayoutParams() != null) {
            plainParams.put(view, view.getLayoutParams());
        }
    }

    /** Copies the platform look from a view the pane would build today, so a later theme stays the source. */
    private void plain(View view, Role role) {
        if (role == Role.ROW) {
            var row = (ViewGroup) view;
            for (int index = 0; index < row.getChildCount(); index++) restoreParams(row.getChildAt(index));
            return;
        }
        if (role == Role.FORM) {
            int padding = dp(PLAIN_FORM_PADDING_DP);
            view.setPadding(padding, padding, padding, padding);
            return;
        }
        View fresh = fresh(view);
        // Detach the platform drawable and animator from the throwaway view before this view takes them.
        Drawable background = fresh.getBackground();
        fresh.setBackground(null);
        view.setBackground(background);
        var animator = fresh.getStateListAnimator();
        fresh.setStateListAnimator(null);
        view.setStateListAnimator(animator);
        view.setElevation(fresh.getElevation());
        view.setMinimumHeight(fresh.getMinimumHeight());
        view.setMinimumWidth(fresh.getMinimumWidth());
        view.setPadding(fresh.getPaddingLeft(), fresh.getPaddingTop(), fresh.getPaddingRight(), fresh.getPaddingBottom());
        if (view instanceof TextView text && fresh instanceof TextView platform) {
            text.setTextColor(platform.getTextColors());
            text.setHintTextColor(platform.getHintTextColors());
            text.setTypeface(platform.getTypeface());
            if (platform.getMinHeight() >= 0) text.setMinHeight(platform.getMinHeight());
            else text.setMinLines(platform.getMinLines());
            if (platform.getMinWidth() >= 0) text.setMinWidth(platform.getMinWidth());
            else text.setMinEms(platform.getMinEms());
            if (role == Role.HEADING) text.setTextSize(TypedValue.COMPLEX_UNIT_SP, PLAIN_HEADING_SP);
            else text.setTextSize(TypedValue.COMPLEX_UNIT_PX, platform.getTextSize());
        }
        if (view instanceof CompoundButton choice && fresh instanceof CompoundButton platform) {
            choice.setButtonTintList(platform.getButtonTintList());
        }
        restoreParams(view);
    }

    private void restoreParams(View view) {
        ViewGroup.LayoutParams params = plainParams.remove(view);
        if (params != null) view.setLayoutParams(params);
    }

    private View fresh(View view) {
        if (view instanceof RadioButton) return new RadioButton(context);
        if (view instanceof CheckBox) return new CheckBox(context);
        if (view instanceof EditText) return new EditText(context);
        if (view instanceof Button) return new Button(context);
        return new TextView(context);
    }

    private static Typeface weight(int weight) {
        if (Build.VERSION.SDK_INT >= 28) return Typeface.create(Typeface.DEFAULT, weight, false);
        if (weight >= 600) return Typeface.DEFAULT_BOLD;
        return weight >= 500 ? Typeface.create("sans-serif-medium", Typeface.NORMAL) : Typeface.DEFAULT;
    }

    int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
