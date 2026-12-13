package io.github.mymayankyadav.lemma.health;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.MetricAffectingSpan;
import android.text.style.ReplacementSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

/**
 * VP09 · the v12 body of the native settings screens (lemma-control assets-v12 frames `native-*`): the kicker, a page
 * title, sections, cards of rows, notices, facts, switches, check rows, fields and buttons, in the v12 tokens (v12-spec
 * section 1) and the sizes the frames draw at 390 wide (Instrument Sans and Newsreader, bundled for Drive). The bar
 * above it is {@code V12NativeBars} (A28). Health, Screen time and mail are modules that are also built on their own,
 * so each keeps a copy of this file in its own package; {@code V12NativePageCopiesTest} keeps the copies the same.
 * Actions are real buttons, switches and check boxes, so a screen's existing logic drives either look.
 */
@SuppressWarnings("deprecation") // Drawable.getOpacity: still called by the framework.
public final class V12NativePage {
    /** The app's copy of the v12 look ({@code V12Look.HOST_PREFERENCES} and {@code HOST_KEY}). */
    static final String PREFERENCES = "lemma.v12";
    static final String KEY = "look";
    /** The bar's title view ({@code V12NativeBars}), for a screen that changes its title in place. */
    public static final String BAR_TITLE_TAG = "v12-native-bar-title";
    private static final String FACT_TAG = "v12-fact";
    private static final String LINE_TAG = "v12-line";

    public enum Glyph { CHEVRON, PULSE, CLOCK, MAIL, SHIELD, LINK, LOCK, REFRESH, CHECK }

    public enum Tone { NEUTRAL, SUCCESS }

    public final Activity activity;
    public final boolean night;
    public final ScrollView scroll;
    public final LinearLayout body;
    public final int page;
    public final int card;
    public final int sunken;
    public final int border;
    public final int text;
    public final int muted;
    public final int tertiary;
    public final int control;
    public final int accent;
    public final int accentSoft;
    public final int accentInk;
    public final int onAccent;
    public final int success;
    public final int successBorder;
    public final int danger;
    private final int box;
    private final int boxStroke;
    private final float density;
    private boolean head;

    private static Typeface regular;
    private static Typeface strong;
    private static Typeface display;

    public static boolean enabled(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getBoolean(KEY, false);
    }

    /** Sets the screen's title, and the v12 bar's when one shows. */
    public static void barTitle(Activity activity, String title) {
        activity.setTitle(title);
        View bar = activity.getWindow().getDecorView().findViewWithTag(BAR_TITLE_TAG);
        if (bar instanceof TextView view) view.setText(title);
    }

    public V12NativePage(Activity activity) {
        this.activity = activity;
        Resources resources = activity.getResources();
        density = resources.getDisplayMetrics().density;
        night = (resources.getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        page = night ? 0xFF262624 : 0xFFFAF9F5;
        card = night ? 0xFF30302E : 0xFFFFFFFF;
        sunken = night ? 0xFF1F1E1D : 0xFFF0EEE6;
        border = night ? 0xFF50504D : 0xFFD4D1C9;
        text = night ? 0xFFFAF9F5 : 0xFF141413;
        muted = night ? 0xFFC2C0B6 : 0xFF5E5D59;
        tertiary = night ? 0xFF9C9A92 : 0xFF6C6B66;
        control = night ? 0xFF9C9A92 : 0xFF73726C;
        accent = night ? 0xFFD885A2 : 0xFFA8476D;
        accentSoft = night ? 0xFF443138 : 0xFFF3E4E8;
        accentInk = night ? 0xFFF2B8CB : 0xFF7E3150;
        onAccent = night ? 0xFF141413 : 0xFFFFFFFF;
        success = night ? 0xFF8BAF78 : 0xFF3C744A;
        successBorder = night ? 0xFF66745D : 0xFF9AAE99;
        danger = night ? 0xFFF28570 : 0xFFB83A2E;
        // The frames' check boxes: the browser's own box in each scheme.
        box = night ? 0xFF393937 : 0xFFFFFFFF;
        boxStroke = night ? 0xFF898884 : 0xFF7A7976;
        loadFonts(activity);

        body = column();
        body.setPadding(dp(16), dp(20), dp(16), dp(24));
        scroll = new ScrollView(activity);
        scroll.setBackgroundColor(page);
        scroll.setFillViewport(true);
        scroll.addView(body, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    /** Empties the page, so the screen can show another of its states. */
    public void clear() {
        body.removeAllViews();
        head = false;
        scroll.scrollTo(0, 0);
    }

    /** The kicker over the page (12/16, accent): the stack the screen belongs to. */
    public TextView kicker(String value) {
        TextView view = type(new TextView(activity), strong, 12, 16, 0.025f, accent);
        view.setText(value);
        body.addView(view, margins(0));
        head = true;
        return view;
    }

    /** A page title the bar does not repeat (Newsreader 36/38). */
    public TextView title(String value) {
        TextView view = type(new TextView(activity), display, 36, 38, -0.038f, text);
        view.setText(value);
        heading(view);
        body.addView(view, margins(head ? 8 : 0));
        head = true;
        return view;
    }

    /** The line under a page title (16/24, muted). */
    public TextView lead(String value) {
        TextView view = type(new TextView(activity), regular, 16, 24, 0, muted);
        view.setText(value);
        body.addView(view, margins(5));
        return view;
    }

    /** A section of the page: its heading (20/28) and the column its cards go in. */
    public LinearLayout section(String heading) {
        LinearLayout section = column();
        TextView title = type(new TextView(activity), strong, 20, 28, -0.02f, text);
        title.setText(heading);
        heading(title);
        section.addView(title);
        LinearLayout content = column();
        section.addView(content, margins(8));
        body.addView(section, margins(16));
        return content;
    }

    /** A card (radius 12, 14 inside). */
    public LinearLayout card(LinearLayout parent) {
        LinearLayout view = column();
        view.setBackground(shape(card, border, dp(12)));
        view.setPadding(dp(15), dp(15), dp(15), dp(15));
        parent.addView(view, margins(gap(parent)));
        return view;
    }

    /** An inline confirmation inside a card (radius 10, 12 inside, the controls' edge). */
    public LinearLayout confirmation(LinearLayout parent) {
        LinearLayout view = column();
        view.setBackground(shape(card, control, dp(10)));
        view.setPadding(dp(13), dp(13), dp(13), dp(13));
        parent.addView(view, margins(gap(parent)));
        return view;
    }

    /** A card of rows that each open something. */
    public LinearLayout rows(LinearLayout parent) {
        LinearLayout view = column();
        view.setBackground(shape(card, border, dp(12)));
        view.setPadding(dp(1), dp(1), dp(1), dp(1));
        view.setClipToOutline(true);
        parent.addView(view, margins(gap(parent)));
        return view;
    }

    public final class Row {
        public final LinearLayout view;
        public final TextView title;
        public final TextView meta;

        Row(LinearLayout view, TextView title, TextView meta) {
            this.view = view;
            this.title = title;
            this.meta = meta;
        }

        public void setEnabled(boolean enabled) {
            view.setEnabled(enabled);
            view.setAlpha(enabled ? 1f : 0.57f);
        }
    }

    /** A row: its 36 glyph, the title (15/20) over a line (12/16) and a chevron. */
    public Row row(LinearLayout rows, Glyph glyph, boolean accented, String title, String meta, Runnable action) {
        if (rows.getChildCount() > 0) rows.addView(line(), lineParams());
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPadding(dp(12), dp(10), dp(12), dp(10));

        FrameLayout tile = new FrameLayout(activity);
        tile.setBackground(shape(accented ? accentSoft : sunken, 0, dp(9)));
        tile.addView(icon(glyph, accented ? accentInk : muted, 1.65f),
            new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        row.addView(tile, new LinearLayout.LayoutParams(dp(36), dp(36)));

        LinearLayout copy = column();
        TextView titleView = type(new TextView(activity), strong, 15, 20, 0, text);
        titleView.setText(title);
        copy.addView(titleView);
        TextView metaView = type(new TextView(activity), regular, 12, 16, 0, tertiary);
        metaView.setText(meta);
        copy.addView(metaView, margins(2));
        LinearLayout.LayoutParams copyParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        copyParams.setMarginStart(dp(12));
        copyParams.setMarginEnd(dp(12));
        row.addView(copy, copyParams);
        row.addView(icon(Glyph.CHEVRON, muted, 1.65f), new LinearLayout.LayoutParams(dp(16), dp(16)));

        row.setBackground(ripple(null, 0));
        row.setOnClickListener(view -> action.run());
        row.setAccessibilityDelegate(new Role(Button.class.getName()));
        rows.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT));
        return new Row(row, titleView, metaView);
    }

    public final class Notice {
        public final LinearLayout view;
        public final TextView title;
        public final TextView detail;
        private final LinearLayout copy;
        private final ImageView icon;
        private Glyph glyph;

        Notice(LinearLayout view, LinearLayout copy, ImageView icon, TextView title, TextView detail) {
            this.view = view;
            this.copy = copy;
            this.icon = icon;
            this.title = title;
            this.detail = detail;
        }

        /** Shows a state: a success notice is green; an empty line hides it. */
        public void set(Glyph glyph, Tone tone, String heading, String line) {
            boolean good = tone == Tone.SUCCESS;
            this.glyph = glyph;
            view.setBackground(shape(card, good ? successBorder : border, dp(8)));
            icon.setImageDrawable(new Icon(glyph, good ? success : V12NativePage.this.text, 1.65f));
            title.setTextColor(good ? success : V12NativePage.this.text);
            title.setText(heading);
            detail.setText(line);
            detail.setVisibility(TextUtils.isEmpty(line) ? View.GONE : View.VISIBLE);
        }

        public void set(Tone tone, String heading, String line) {
            set(glyph, tone, heading, line);
        }

        /** An action inside the notice, under its line. */
        public Button action(Button button) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
            params.topMargin = dp(8);
            copy.addView(button, params);
            return button;
        }
    }

    /** A notice: a glyph, the title (16/24) and a line (14/20, muted). */
    public Notice notice(LinearLayout parent, Glyph glyph, Tone tone, String title, String detail) {
        LinearLayout view = new LinearLayout(activity);
        view.setOrientation(LinearLayout.HORIZONTAL);
        view.setPadding(dp(13), dp(13), dp(13), dp(13));
        ImageView icon = new ImageView(activity);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(20), dp(20));
        iconParams.topMargin = dp(2);
        view.addView(icon, iconParams);
        LinearLayout copy = column();
        TextView heading = type(new TextView(activity), strong, 16, 24, 0, text);
        heading.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        copy.addView(heading);
        TextView line = type(new TextView(activity), regular, 14, 20, 0, muted);
        copy.addView(line, margins(2));
        LinearLayout.LayoutParams copyParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        copyParams.setMarginStart(dp(12));
        view.addView(copy, copyParams);
        parent.addView(view, margins(gap(parent)));
        Notice notice = new Notice(view, copy, icon, heading, line);
        notice.set(glyph, tone, title, detail);
        return notice;
    }

    /** Text in a card (16/24). */
    public TextView paragraph(LinearLayout parent, String value) {
        TextView view = type(new TextView(activity), regular, 16, 24, 0, text);
        view.setText(value);
        parent.addView(view, margins(parent.getChildCount() > 0 ? 12 : 0));
        return view;
    }

    /** A line for what the screen's work reports (14/20, muted, announced); hidden while it has no text. */
    public TextView status(LinearLayout parent) {
        TextView view = type(new TextView(activity), regular, 14, 20, 0, muted);
        view.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        view.setVisibility(View.GONE);
        view.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) {}

            @Override public void onTextChanged(CharSequence value, int start, int before, int count) {}

            @Override public void afterTextChanged(Editable value) {
                view.setVisibility(value.length() == 0 ? View.GONE : View.VISIBLE);
            }
        });
        parent.addView(view, margins(parent == body || parent.getChildCount() > 0 ? 12 : 0));
        return view;
    }

    public static void say(TextView status, CharSequence message) {
        status.setText(message);
        status.setVisibility(TextUtils.isEmpty(message) ? View.GONE : View.VISIBLE);
    }

    /** A fact: its label (14/20, muted) and value (14/20, strong, at the end); lines between facts. */
    public TextView fact(LinearLayout parent, String label, String value) {
        int last = parent.getChildCount() - 1;
        if (last >= 0 && FACT_TAG.equals(parent.getChildAt(last).getTag())) parent.addView(line(), lineParams());
        LinearLayout row = new LinearLayout(activity);
        row.setTag(FACT_TAG);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBaselineAligned(true);
        row.setPadding(0, dp(9), 0, dp(9));
        TextView name = type(new TextView(activity), regular, 14, 20, 0, muted);
        name.setText(label);
        name.setMaxWidth(dp(180));
        row.addView(name, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView shown = type(new TextView(activity), strong, 14, 20, 0, text);
        shown.setText(value);
        shown.setGravity(Gravity.END);
        LinearLayout.LayoutParams valueParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        valueParams.setMarginStart(dp(12));
        row.addView(shown, valueParams);
        // Under a field, the facts stand 12 from its box, as the fields stand from each other.
        parent.addView(row, margins(last >= 0 && parent.getChildAt(last) instanceof EditText ? 3 : 0));
        return shown;
    }

    /** The heading of a group of rows in a card (16/24, strong). */
    public TextView legend(LinearLayout parent, String value) {
        TextView view = type(new TextView(activity), strong, 16, 24, 0, text);
        view.setText(value);
        heading(view);
        parent.addView(view, margins(parent.getChildCount() > 0 ? 12 : 0));
        LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) view.getLayoutParams();
        params.bottomMargin = dp(8);
        return view;
    }

    /** A switch row: the title (14/20, strong) over its line (14/20, muted), the 44 by 24 switch, a line under it. */
    public Switch toggle(LinearLayout parent, String title, String meta) {
        Switch control = new Switch(activity);
        type(control, regular, 14, 20, 0, text);
        control.setText(twoLines(title, meta, text));
        control.setShowText(false);
        control.setThumbDrawable(thumb());
        control.setTrackDrawable(track());
        control.setThumbTintList(null);
        control.setTrackTintList(null);
        control.setSwitchMinWidth(dp(44));
        control.setSwitchPadding(dp(12));
        control.setMinHeight(dp(48));
        control.setPadding(0, control.getPaddingTop() + dp(6), 0, control.getPaddingBottom() + dp(6));
        control.setBackground(null);
        parent.addView(control, margins(0));
        parent.addView(line(), lineParams());
        return control;
    }

    /** A check row: the box, the title (14/20, strong; accent when checked) over its line, a line under it. */
    public CheckBox check(LinearLayout parent, String title, String meta, boolean checked) {
        CheckBox control = new CheckBox(activity);
        type(control, regular, 14, 20, 0, text);
        control.setButtonDrawable(checkbox());
        control.setButtonTintList(null);
        control.setChecked(checked);
        control.setText(twoLines(title, meta, checked ? accent : text));
        control.setOnCheckedChangeListener((view, on) -> view.setText(twoLines(title, meta, on ? accent : text)));
        control.setMinHeight(dp(48));
        control.setPadding(dp(12), control.getPaddingTop() + dp(6), 0, control.getPaddingBottom() + dp(6));
        control.setBackground(null);
        parent.addView(control, margins(0));
        parent.addView(line(), lineParams());
        return control;
    }

    /** A labelled field (the label 14/20, strong; the box 48 high, 16/24). */
    public EditText field(LinearLayout parent, String label, int inputType) {
        TextView name = type(new TextView(activity), strong, 14, 20, 0, text);
        name.setText(label);
        parent.addView(name, margins(parent.getChildCount() > 0 ? 12 : 0));
        EditText field = new EditText(activity);
        type(field, regular, 16, 24, 0, text);
        // One line from the input type itself: setSingleLine would drop a hidden-text type's masking.
        field.setInputType(inputType);
        field.setHintTextColor(tertiary);
        // The label above is the field's TalkBack name; the hint names it too for tools that read only the field.
        field.setHint(label);
        field.setMinHeight(dp(48));
        field.setPadding(dp(12), dp(11), dp(12), dp(11));
        field.setBackground(shape(card, control, dp(8)));
        field.setId(View.generateViewId());
        name.setLabelFor(field.getId());
        parent.addView(field, margins(4));
        return field;
    }

    /** The main action (accent; 48 high, 14/20 strong). */
    public Button primary(String label, Glyph glyph, Runnable action) {
        return button(label, glyph, accent, 0, onAccent, action);
    }

    /** A second action, outlined. */
    public Button secondary(String label, Glyph glyph, Runnable action) {
        return button(label, glyph, card, control, text, action);
    }

    /** An action that removes something (outlined, in the danger colour). */
    public Button danger(String label, Runnable action) {
        return button(label, null, card, control, danger, action);
    }

    /** One action across the card. */
    public Button full(LinearLayout parent, Button action) {
        parent.addView(action, margins(actionGap(parent)));
        return action;
    }

    /** One action at the start of the card, as wide as its label. */
    public Button start(LinearLayout parent, Button action) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(actionGap(parent));
        parent.addView(action, params);
        return action;
    }

    /** Two actions side by side, the same width. */
    public LinearLayout pair(LinearLayout parent, Button first, Button second) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(first, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        right.setMarginStart(dp(8));
        row.addView(second, right);
        parent.addView(row, margins(actionGap(parent)));
        return row;
    }

    /** Sets an action's label and keeps its glyph; a button without one just takes the text. */
    public static void label(TextView button, CharSequence value) {
        if (!(button.getTag() instanceof IconSpan glyph)) {
            button.setText(value);
            return;
        }
        SpannableStringBuilder label = new SpannableStringBuilder("￼").append(value);
        label.setSpan(glyph, 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        button.setText(label);
        button.setContentDescription(value);
    }

    public ImageView icon(Glyph glyph, int color, float stroke) {
        ImageView view = new ImageView(activity);
        view.setImageDrawable(new Icon(glyph, color, stroke));
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return view;
    }

    public int dp(float value) {
        return Math.round(value * density);
    }

    private Button button(String label, Glyph glyph, int fill, int stroke, int ink, Runnable action) {
        Button view = new Button(activity);
        type(view, strong, 14, 20, 0, ink);
        view.setAllCaps(false);
        view.setGravity(Gravity.CENTER);
        view.setStateListAnimator(null);
        view.setElevation(0);
        view.setMinWidth(0);
        view.setMinimumWidth(dp(48));
        view.setMinHeight(0);
        view.setMinimumHeight(dp(48));
        view.setPadding(dp(15), dp(11), dp(15), dp(11));
        view.setTextColor(new ColorStateList(new int[][] {{-android.R.attr.state_enabled}, {}},
            new int[] {(ink & 0x00FFFFFF) | 0x91000000, ink}));
        GradientDrawable off = shape(fill, stroke, dp(8));
        off.setAlpha(0x91);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] {-android.R.attr.state_enabled}, off);
        states.addState(new int[] {}, ripple(shape(fill, stroke, dp(8)), dp(8)));
        view.setBackground(states);
        view.setBackgroundTintList(null);
        if (glyph != null) view.setTag(new IconSpan(new Icon(glyph, ink, 1.65f), dp(20), dp(8)));
        label(view, label);
        view.setOnClickListener(clicked -> action.run());
        return view;
    }

    /** Sets a text's face, size, colour and spacing, with the line height the frames use (CSS line boxes). */
    private <T extends TextView> T type(T view, Typeface face, float size, float lineHeight, float letterSpacing, int color) {
        view.setTypeface(face);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        view.setLetterSpacing(letterSpacing);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        Paint.FontMetrics metrics = view.getPaint().getFontMetrics();
        float extra = view.getTextSize() * lineHeight / size - (metrics.descent - metrics.ascent);
        view.setLineSpacing(extra, 1f);
        int half = Math.max(0, Math.round(extra / 2f));
        view.setPadding(view.getPaddingLeft(), half, view.getPaddingRight(), half);
        return view;
    }

    /** A title over its line, for a switch or check box that reads them as one. */
    private CharSequence twoLines(String title, String meta, int titleColor) {
        SpannableStringBuilder value = new SpannableStringBuilder(title);
        value.setSpan(new FaceSpan(strong), 0, title.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        value.setSpan(new ForegroundColorSpan(titleColor), 0, title.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (!TextUtils.isEmpty(meta)) {
            int start = value.length() + 1;
            value.append('\n').append(meta);
            value.setSpan(new ForegroundColorSpan(muted), start, value.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return value;
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(activity);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private View line() {
        View line = new View(activity);
        line.setTag(LINE_TAG);
        line.setBackgroundColor(border);
        line.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return line;
    }

    private LinearLayout.LayoutParams lineParams() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
    }

    private LinearLayout.LayoutParams margins(int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(top);
        return params;
    }

    /** Blocks of the page stand 16 apart (also under the page head); cards in one section, 12. */
    private int gap(LinearLayout parent) {
        if (parent == body) return 16;
        return parent.getChildCount() > 0 ? 12 : 0;
    }

    /** Actions stand 12 under text and 16 under a group of rows. */
    private static int actionGap(LinearLayout parent) {
        int last = parent.getChildCount() - 1;
        if (last < 0) return 0;
        return LINE_TAG.equals(parent.getChildAt(last).getTag()) ? 16 : 12;
    }

    private GradientDrawable shape(int fill, int stroke, float radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        if (stroke != 0) shape.setStroke(Math.max(1, dp(1)), stroke);
        shape.setCornerRadius(radius);
        return shape;
    }

    private RippleDrawable ripple(Drawable content, float radius) {
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(radius);
        return new RippleDrawable(ColorStateList.valueOf((text & 0x00FFFFFF) | 0x1F000000), content, mask);
    }

    /** The knob: 16 round, 3 inside the track; muted when off, on-accent when on. */
    private Drawable thumb() {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] {android.R.attr.state_checked}, knob(onAccent));
        states.addState(new int[] {}, knob(muted));
        return states;
    }

    private Drawable knob(int color) {
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(color);
        dot.setSize(dp(16), dp(16));
        return new InsetDrawable(dot, dp(3), dp(4), dp(3), dp(4));
    }

    /** The track: 44 by 24, the border colour with a muted edge when off, accent when on. */
    private Drawable track() {
        GradientDrawable on = shape(accent, accent, dp(12));
        on.setSize(dp(44), dp(24));
        GradientDrawable off = shape(border, muted, dp(12));
        off.setSize(dp(44), dp(24));
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] {android.R.attr.state_checked}, on);
        states.addState(new int[] {}, off);
        return states;
    }

    /** The 19 box: accent with its tick when checked. */
    private Drawable checkbox() {
        GradientDrawable fill = shape(accent, 0, dp(2));
        fill.setSize(dp(19), dp(19));
        LayerDrawable checked = new LayerDrawable(new Drawable[] {fill, new Icon(Glyph.CHECK, box, 2.4f)});
        checked.setLayerInset(1, dp(2), dp(2), dp(2), dp(2));
        GradientDrawable unchecked = shape(box, boxStroke, dp(2));
        unchecked.setSize(dp(19), dp(19));
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] {android.R.attr.state_checked}, checked);
        states.addState(new int[] {}, unchecked);
        return states;
    }

    private static void heading(TextView view) {
        if (Build.VERSION.SDK_INT >= 28) view.setAccessibilityHeading(true);
    }

    /** Tells TalkBack what a tappable row is. */
    private static final class Role extends View.AccessibilityDelegate {
        private final String className;

        Role(String className) {
            this.className = className;
        }

        @Override public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(host, info);
            info.setClassName(className);
        }
    }

    /** Instrument Sans and Newsreader, which the app bundles for Drive (lemma-browser approvals-ui fonts). */
    private static synchronized void loadFonts(Context context) {
        if (regular != null) return;
        regular = font(context, "lemma_drive_body_regular", Typeface.create("sans-serif", Typeface.NORMAL));
        strong = font(context, "lemma_drive_body_semibold", Typeface.create("sans-serif-medium", Typeface.NORMAL));
        display = font(context, "lemma_drive_display_medium", Typeface.create(Typeface.SERIF, Typeface.NORMAL));
    }

    /** The v12 faces, for the bar. */
    static Typeface strongFont(Context context) {
        loadFonts(context);
        return strong;
    }

    static Typeface regularFont(Context context) {
        loadFonts(context);
        return regular;
    }

    @SuppressLint("DiscouragedApi") // The fonts come from another module, by the names it gives them.
    private static Typeface font(Context context, String name, Typeface fallback) {
        Resources resources = context.getResources();
        int id = resources.getIdentifier(name, "font", context.getPackageName());
        if (id == 0) return fallback;
        try {
            Typeface face = resources.getFont(id);
            return face == null ? fallback : face;
        } catch (Resources.NotFoundException missing) {
            return fallback;
        }
    }

    /** A typeface for part of a text (TypefaceSpan takes a Typeface only from Android 9). */
    private static final class FaceSpan extends MetricAffectingSpan {
        private final Typeface face;

        FaceSpan(Typeface face) {
            this.face = face;
        }

        @Override public void updateDrawState(TextPaint paint) {
            paint.setTypeface(face);
        }

        @Override public void updateMeasureState(TextPaint paint) {
            paint.setTypeface(face);
        }
    }

    /** An action's glyph before its label, centred on the line with it. */
    private static final class IconSpan extends ReplacementSpan {
        private final Drawable icon;
        private final int size;
        private final int gap;

        IconSpan(Drawable icon, int size, int gap) {
            this.icon = icon;
            this.size = size;
            this.gap = gap;
        }

        @Override public int getSize(Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt metrics) {
            return size + gap;
        }

        @Override public void draw(Canvas canvas, CharSequence text, int start, int end, float x, int top, int y, int bottom,
                Paint paint) {
            Paint.FontMetricsInt metrics = paint.getFontMetricsInt();
            int middle = y + (metrics.ascent + metrics.descent) / 2;
            icon.setBounds(Math.round(x), middle - size / 2, Math.round(x) + size, middle - size / 2 + size);
            icon.setAlpha(Color.alpha(paint.getColor()));
            icon.draw(canvas);
        }
    }

    /** The v12 icons on their 24 grid, stroked in one colour with round caps and joins. */
    static final class Icon extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path;
        private final float stroke;

        Icon(Glyph glyph, int color, float stroke) {
            this.path = path(glyph);
            this.stroke = stroke;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(color);
        }

        @Override public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            if (bounds.isEmpty()) return;
            float scale = Math.min(bounds.width(), bounds.height()) / 24f;
            paint.setStrokeWidth(stroke);
            int saved = canvas.save();
            canvas.translate(bounds.left + (bounds.width() - 24f * scale) / 2f, bounds.top + (bounds.height() - 24f * scale) / 2f);
            canvas.scale(scale, scale);
            canvas.drawPath(path, paint);
            canvas.restoreToCount(saved);
        }

        @Override public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override public void setColorFilter(ColorFilter filter) {
            paint.setColorFilter(filter);
            invalidateSelf();
        }

        @Override public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        /** The frames' SVG paths (lemma-control assets-v12 v12/frames, `native-*`). */
        static Path path(Glyph glyph) {
            Path path = new Path();
            switch (glyph) {
                case CHEVRON -> { // m9 6 6 6-6 6
                    path.moveTo(9, 6);
                    path.lineTo(15, 12);
                    path.lineTo(9, 18);
                }
                case PULSE -> { // M2 12h5l3-7 4 14 3-7h5
                    path.moveTo(2, 12);
                    path.lineTo(7, 12);
                    path.lineTo(10, 5);
                    path.lineTo(14, 19);
                    path.lineTo(17, 12);
                    path.lineTo(22, 12);
                }
                case CLOCK -> { // circle r10 and M12 7v5l4 2
                    path.addCircle(12, 12, 10, Path.Direction.CW);
                    path.moveTo(12, 7);
                    path.lineTo(12, 12);
                    path.lineTo(16, 14);
                }
                case MAIL -> { // M3 5h18v14H3zm0 0 9 8 9-8
                    path.addRect(3, 5, 21, 19, Path.Direction.CW);
                    path.moveTo(3, 5);
                    path.lineTo(12, 13);
                    path.lineTo(21, 5);
                }
                case SHIELD -> { // M12 2 3 6v6c0 5 5 8 9 10 4-2 9-5 9-10V6zm-4 10 3 3 5-6
                    path.moveTo(12, 2);
                    path.lineTo(3, 6);
                    path.lineTo(3, 12);
                    path.cubicTo(3, 17, 8, 20, 12, 22);
                    path.cubicTo(16, 20, 21, 17, 21, 12);
                    path.lineTo(21, 6);
                    path.close();
                    path.moveTo(8, 12);
                    path.lineTo(11, 15);
                    path.lineTo(16, 9);
                }
                case LINK -> { // m10 8 3-3a4 4 0 0 1 6 6l-3 3m-2 2-3 3a4 4 0 0 1-6-6l3-3m0 6 8-8
                    float r = 4.243f;
                    path.moveTo(10, 8);
                    path.lineTo(13, 5);
                    path.arcTo(new RectF(16 - r, 8 - r, 16 + r, 8 + r), 225, 180, false);
                    path.lineTo(16, 14);
                    path.moveTo(14, 16);
                    path.lineTo(11, 19);
                    path.arcTo(new RectF(8 - r, 16 - r, 8 + r, 16 + r), 45, 180, false);
                    path.lineTo(8, 10);
                    path.moveTo(8, 16);
                    path.lineTo(16, 8);
                }
                case LOCK -> { // M5 10h14v11H5zm2 0V7a5 5 0 0 1 10 0v3m-5 5v2
                    path.addRect(5, 10, 19, 21, Path.Direction.CW);
                    path.moveTo(7, 10);
                    path.lineTo(7, 7);
                    path.arcTo(new RectF(7, 2, 17, 12), 180, 180, false);
                    path.lineTo(17, 10);
                    path.moveTo(12, 15);
                    path.lineTo(12, 17);
                }
                case REFRESH -> { // M20 8a9 9 0 1 0 1 7m-1-12v5h-5
                    path.addArc(new RectF(3, 3, 21, 21), 333.43f, -315f);
                    path.moveTo(20, 3);
                    path.lineTo(20, 8);
                    path.lineTo(15, 8);
                }
                case CHECK -> {
                    path.moveTo(6, 12);
                    path.lineTo(10, 16);
                    path.lineTo(18, 8);
                }
            }
            return path;
        }
    }
}
