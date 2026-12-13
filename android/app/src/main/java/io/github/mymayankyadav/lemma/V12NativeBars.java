package io.github.mymayankyadav.lemma;

import android.app.Activity;
import android.app.Application;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A28 · the v12 detail bar on the native settings screens (lemma-control assets-v12 frames `native-phone-data`,
 * `native-health-*`, `native-imsc-*` and `native-screen-time`): Back, the title over its parent line, a hairline, no
 * bottom navigation (the Settings stack). The screens live in their own modules, which are also built on their own, so
 * the app adds the bar when one starts instead of each module keeping a copy. With the v12 look off nothing changes.
 */
final class V12NativeBars implements Application.ActivityLifecycleCallbacks {
    static final String TAG = "v12-native-bar";

    /** A screen's bar text, as the frames show it. */
    static final class Screen {
        final String title;
        final String parent;

        Screen(String title, String parent) {
            this.title = title;
            this.parent = parent;
        }
    }

    static final Map<String, Screen> SCREENS;

    static {
        Map<String, Screen> screens = new HashMap<>();
        screens.put("io.github.mymayankyadav.lemma.lifedata.CanaryPhoneDataActivity", new Screen("Phone data", "Settings"));
        screens.put("io.github.mymayankyadav.lemma.health.HealthSettingsActivity", new Screen("Health Connect", "Settings · Phone data"));
        screens.put("io.github.mymayankyadav.lemma.health.HealthPrivacyActivity", new Screen("Health Connect privacy", "Settings · Phone data"));
        screens.put("io.github.mymayankyadav.lemma.mail.ImscMailActivity", new Screen("IMSc mail", "Settings · Phone data"));
        screens.put("io.github.mymayankyadav.lemma.usage.ScreenTimeSettingsActivity", new Screen("Screen time", "Settings · Phone data"));
        SCREENS = Collections.unmodifiableMap(screens);
    }

    @Override public void onActivityStarted(Activity activity) {
        Screen screen = SCREENS.get(activity.getClass().getName());
        if (screen == null) return;
        ViewGroup content = activity.findViewById(android.R.id.content);
        if (content == null) return;
        View bar = content.findViewWithTag(TAG);
        boolean on = V12Look.enabled(activity);
        if (on && bar == null) wrap(activity, content, screen);
        else if (!on && bar != null) unwrap(content, (LinearLayout) bar);
    }

    private static void wrap(Activity activity, ViewGroup content, Screen screen) {
        List<View> children = new ArrayList<>();
        for (int index = 0; index < content.getChildCount(); index++) children.add(content.getChildAt(index));
        content.removeAllViews();
        float density = activity.getResources().getDisplayMetrics().density;
        int page = activity.getColor(R.color.v12_page);
        int text = activity.getColor(R.color.v12_text);
        int muted = activity.getColor(R.color.v12_muted);

        LinearLayout root = new LinearLayout(activity);
        root.setTag(TAG);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(page);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });

        LinearLayout bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(px(4, density), 0, px(16, density), 0);
        ImageButton back = new ImageButton(activity);
        back.setImageResource(R.drawable.v12_native_back);
        back.setImageTintList(ColorStateList.valueOf(text));
        back.setBackground(new RippleDrawable(ColorStateList.valueOf((muted & 0x00FFFFFF) | 0x33000000), null, new ColorDrawable(0xFFFFFFFF)));
        back.setContentDescription(activity.getString(R.string.v12_back));
        back.setTooltipText(back.getContentDescription());
        // VP09: Back goes through the screen's own back handling, so a screen showing a step (Health's access review,
        // the IMSc login) returns to its first view, as the system Back does.
        back.setOnClickListener(view -> goBack(activity));
        bar.addView(back, new LinearLayout.LayoutParams(px(48, density), px(48, density)));

        LinearLayout titles = new LinearLayout(activity);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setPadding(px(4, density), 0, 0, 0);
        TextView title = line(activity, screen.title, 17, text);
        // VP09: Instrument Sans, as the frames draw the bar; the screen may retitle it (V12NativePage.barTitle).
        title.setTypeface(V12NativePage.strongFont(activity));
        title.setTag(V12NativePage.BAR_TITLE_TAG);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        titles.addView(title);
        TextView parent = line(activity, screen.parent, 12, muted);
        parent.setTypeface(V12NativePage.regularFont(activity));
        titles.addView(parent);
        bar.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(56, density)));

        View hairline = new View(activity);
        hairline.setBackgroundColor(activity.getColor(R.color.v12_hairline));
        root.addView(hairline, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, px(1, density) / 2)));

        FrameLayout body = new FrameLayout(activity);
        for (View child : children) body.addView(child);
        root.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        content.addView(root, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        activity.setTitle(screen.title);
        lightBars(activity);
        root.requestApplyInsets();
    }

    @SuppressWarnings("deprecation") // The same path as the system Back on every Android version this app supports.
    private static void goBack(Activity activity) {
        activity.onBackPressed();
    }

    private static void unwrap(ViewGroup content, LinearLayout root) {
        FrameLayout body = (FrameLayout) root.getChildAt(root.getChildCount() - 1);
        List<View> children = new ArrayList<>();
        for (int index = 0; index < body.getChildCount(); index++) children.add(body.getChildAt(index));
        body.removeAllViews();
        content.removeView(root);
        for (View child : children) content.addView(child);
    }

    /** Dark status and navigation icons on the Day page, light ones at Night. */
    private static void lightBars(Activity activity) {
        boolean night = (activity.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
            == Configuration.UI_MODE_NIGHT_YES;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = activity.getWindow().getInsetsController();
            if (controller == null) return;
            int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(night ? 0 : light, light);
        } else {
            View decor = activity.getWindow().getDecorView();
            int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            decor.setSystemUiVisibility(night ? decor.getSystemUiVisibility() & ~flags : decor.getSystemUiVisibility() | flags);
        }
    }

    private static TextView line(Activity activity, String value, int sp, int color) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(sp);
        view.setTextColor(color);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        return view;
    }

    private static int px(int dp, float density) {
        return Math.round(dp * density);
    }

    @Override public void onActivityCreated(Activity activity, Bundle state) {}
    @Override public void onActivityResumed(Activity activity) {}
    @Override public void onActivityPaused(Activity activity) {}
    @Override public void onActivityStopped(Activity activity) {}
    @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
    @Override public void onActivityDestroyed(Activity activity) {}
}
