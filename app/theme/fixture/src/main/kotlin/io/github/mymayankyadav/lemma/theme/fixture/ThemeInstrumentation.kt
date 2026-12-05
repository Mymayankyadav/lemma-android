package io.github.mymayankyadav.lemma.theme.fixture

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.createFontFamilyResolver
import io.github.mymayankyadav.lemma.theme.AppearanceMode
import io.github.mymayankyadav.lemma.theme.ColourFamily
import io.github.mymayankyadav.lemma.theme.LemmaAppearance
import io.github.mymayankyadav.lemma.theme.LemmaFonts
import io.github.mymayankyadav.lemma.theme.LemmaPalette
import io.github.mymayankyadav.lemma.theme.resolvePalette
import io.github.mymayankyadav.lemma.tokens.LemmaColors
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.pow
import org.json.JSONObject

class ThemeInstrumentation : Instrumentation() {
    private var phase = "full"
    private val canChangeSystemMode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    // The disposable Android 10 image locks changes to the system night mode.
    private val nightCommand = if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
        "su 0 cmd uimode night"
    } else {
        "cmd uimode night"
    }
    private val restartChoice = LemmaAppearance(AppearanceMode.Night, ColourFamily.CatppuccinOled, highContrast = true)

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        phase = arguments?.getString("phase") ?: "full"
        start()
    }

    override fun onStart() {
        try {
            check(targetContext.packageName == "io.github.mymayankyadav.lemma.a15fixture")
            val expected = targetContext.assets.open("core-palettes.json").bufferedReader()
                .use { JSONObject(it.readText()).getJSONObject("palettes") }
            val originalMode = if (canChangeSystemMode) shell(nightCommand).substringAfterLast(' ').trim() else null
            try {
                when (phase) {
                    "full" -> checkFullAppearance(expected)
                    "reopen", "reset" -> checkRestart(expected, reset = phase == "reset")
                    else -> error("Unknown fixture phase $phase")
                }
            } finally {
                if (originalMode in setOf("yes", "no", "auto", "custom")) {
                    shell("$nightCommand $originalMode")
                }
            }
            report("A15_PASS phase=$phase pid=${Process.myPid()}")
            finish(Activity.RESULT_OK, Bundle())
        } catch (error: Throwable) {
            report("A15_FAIL ${error.stackTraceToString()}")
            finish(Activity.RESULT_CANCELED, Bundle())
        }
    }

    private fun launch(): ThemeActivity = startActivitySync(
        Intent(targetContext, ThemeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    ) as ThemeActivity

    private fun checkFullAppearance(expected: JSONObject) {
        if (canChangeSystemMode) setSystemMode("yes")
        var activity = launch()
        try {
            checkFontResources(activity)
            checkRenderedChoice(activity, LemmaAppearance())
            if (canChangeSystemMode) {
                validateRendered(activity, expected, "warm-graphite")
            } else {
                validateRendered(activity, expected, warmSystemPalette(activity))
                select(activity, LemmaAppearance(AppearanceMode.Night))
            }
            screenshot(activity, expected.getJSONObject("warm-graphite"), "warm-graphite")

            if (canChangeSystemMode) {
                setSystemMode("no")
            } else {
                select(activity, LemmaAppearance(AppearanceMode.Day))
            }
            validateRendered(activity, expected, "warm-paper")
            screenshot(activity, expected.getJSONObject("warm-paper"), "warm-paper")
            checkActionFocus(activity, expected.getJSONObject("warm-paper"))

            select(activity, restartChoice)
            validateRendered(activity, expected, "catppuccin-latte-dark-oled-high")
            activity = recreate(activity)
            checkRenderedChoice(activity, restartChoice)
            validateRendered(activity, expected, "catppuccin-latte-dark-oled-high")
            tapControl(activity, "action")
            checkRenderedChoice(activity, LemmaAppearance())
            validateRendered(activity, expected, warmSystemPalette(activity))
            report("A15_FIXTURE_CONTROLS fresh_auto_warm mode_family_contrast_recreated reset")

            checkAppPreferences(activity, expected)
            checkMatrix(activity, expected)
            checkSystemMode(activity, expected)
            verifyLegacyChoice()
            report("A15_APPEARANCE all_palette_variants app_preferences legacy")
            select(activity, restartChoice)
            validateRendered(activity, expected, "catppuccin-latte-dark-oled-high")
        } finally {
            runOnMainSync { activity.finish() }
        }
    }

    private fun checkRestart(expected: JSONObject, reset: Boolean) {
        if (canChangeSystemMode) setSystemMode("no")
        val activity = launch()
        try {
            if (!reset) {
                checkRenderedChoice(activity, restartChoice)
                validateRendered(activity, expected, "catppuccin-latte-dark-oled-high")
                tapControl(activity, "action")
            }
            checkRenderedChoice(activity, LemmaAppearance())
            validateRendered(activity, expected, warmSystemPalette(activity))
        } finally {
            runOnMainSync { activity.finish() }
        }
    }

    private fun checkAppPreferences(activity: ThemeActivity, expected: JSONObject) {
        tapControl(activity, "contrast")
        val highContrast = LemmaAppearance(highContrast = true)
        checkRenderedChoice(activity, highContrast)

        activity.appearancePreferences.updateAppChoice("day", "catppuccin", "graph-night")
        val day = highContrast.copy(mode = AppearanceMode.Day, family = ColourFamily.Catppuccin)
        checkRenderedChoice(activity, day)
        validateRendered(activity, expected, "catppuccin-latte-high")

        activity.appearancePreferences.updateAppChoice(null, null, "warm-graphite-oled")
        val night = highContrast.copy(mode = AppearanceMode.Night, family = ColourFamily.WarmOled)
        checkRenderedChoice(activity, night)
        validateRendered(activity, expected, "warm-graphite-oled-high")

        activity.appearancePreferences.updateAppChoice("auto", "warm")
        checkRenderedChoice(activity, highContrast)
        validateRendered(activity, expected, "${warmSystemPalette(activity)}-high")
        tapControl(activity, "contrast")
        checkRenderedChoice(activity, LemmaAppearance())
        validateRendered(activity, expected, warmSystemPalette(activity))
    }

    private fun checkMatrix(activity: ThemeActivity, expected: JSONObject) {
        for (palette in LemmaPalette.entries) {
            for (contrast in listOf(false, true)) {
                val id = palette.id + if (contrast) "-high" else ""
                val mode = if (palette.night) AppearanceMode.Night else AppearanceMode.Day
                select(activity, LemmaAppearance(mode, palette.fixtureFamily(), contrast))
                val colors = validateRendered(activity, expected, id)
                contrast(colors.textPrimary, colors.surfacePage, 4.5, "$id primary/page")
                contrast(colors.textSecondary, colors.surfaceRaised, 4.5, "$id secondary/panel")
                contrast(colors.linkFg, colors.surfacePage, 4.5, "$id link/page")
                contrast(colors.textOnAction, colors.actionBg, 4.5, "$id action")
                contrast(colors.textOnAction, colors.actionHover, 4.5, "$id hover")
                contrast(colors.textOnAction, colors.actionPressed, 4.5, "$id pressed")
                contrast(colors.focusRing, colors.surfacePage, 3.0, "$id focus/page")
                contrast(colors.focusRing, colors.surfaceRaised, 3.0, "$id focus/panel")
                contrast(colors.borderDefault, colors.surfaceRaised, 3.0, "$id border/panel")
            }
        }
        report("A15_CONTRAST 12_variants 9_pairs_each")
    }

    private fun checkSystemMode(activity: ThemeActivity, expected: JSONObject) {
        val families = listOf(
            Triple(ColourFamily.Warm, "warm-paper", "warm-graphite"),
            Triple(ColourFamily.WarmOled, "warm-paper", "warm-graphite-oled"),
            Triple(ColourFamily.Catppuccin, "catppuccin-latte", "catppuccin-latte-dark"),
            Triple(ColourFamily.CatppuccinOled, "catppuccin-latte", "catppuccin-latte-dark-oled"),
        )
        val night = isSystemNight(activity)
        for ((family, day, dark) in families) {
            select(activity, LemmaAppearance(AppearanceMode.Auto, family, highContrast = true))
            validateRendered(activity, expected, "${if (night) dark else day}-high")
        }
        if (!canChangeSystemMode) {
            report("A15_SYSTEM auto_uses_device_configuration")
            return
        }
        check(!night) { "Expected system Day before live Day/Night check" }
        setSystemMode("yes")
        validateRendered(activity, expected, "catppuccin-latte-dark-oled-high")
        for ((family, _, night) in families) {
            select(activity, LemmaAppearance(AppearanceMode.Auto, family, highContrast = true))
            validateRendered(activity, expected, "$night-high")
        }
        select(activity, LemmaAppearance(AppearanceMode.Day, ColourFamily.WarmOled))
        validateRendered(activity, expected, "warm-paper")
        setSystemMode("no")
        report("A15_SYSTEM live_day_night_all_families explicit_day")
    }

    private fun isSystemNight(activity: ThemeActivity): Boolean =
        (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun warmSystemPalette(activity: ThemeActivity): String =
        if (isSystemNight(activity)) "warm-graphite" else "warm-paper"

    private fun setSystemMode(mode: String) {
        val result = shell("$nightCommand $mode").trim()
        check(result == "Night mode: $mode") { "Could not set system night mode to $mode: $result" }
    }

    private fun LemmaPalette.fixtureFamily(): ColourFamily = when (this) {
        LemmaPalette.WarmPaper, LemmaPalette.WarmGraphite -> ColourFamily.Warm
        LemmaPalette.WarmGraphiteOled -> ColourFamily.WarmOled
        LemmaPalette.CatppuccinLatte, LemmaPalette.CatppuccinLatteDark -> ColourFamily.Catppuccin
        LemmaPalette.CatppuccinLatteDarkOled -> ColourFamily.CatppuccinOled
    }

    private fun recreate(activity: ThemeActivity): ThemeActivity {
        val replacement = AtomicReference<ThemeActivity>()
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(candidate: Activity) {
                if (candidate is ThemeActivity && candidate !== activity) replacement.set(candidate)
            }
            override fun onActivityCreated(candidate: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(candidate: Activity) = Unit
            override fun onActivityPaused(candidate: Activity) = Unit
            override fun onActivityStopped(candidate: Activity) = Unit
            override fun onActivitySaveInstanceState(candidate: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(candidate: Activity) = Unit
        }
        val application = activity.application
        runOnMainSync {
            application.registerActivityLifecycleCallbacks(callbacks)
            activity.recreate()
        }
        return try {
            await("recreated theme activity") { replacement.get() }
        } finally {
            runOnMainSync { application.unregisterActivityLifecycleCallbacks(callbacks) }
        }
    }

    private fun checkRenderedChoice(activity: ThemeActivity, choice: LemmaAppearance) {
        await("rendered appearance $choice") { activity.rendered?.takeIf { it.appearance == choice } }
    }

    private fun select(activity: ThemeActivity, choice: LemmaAppearance) {
        var selected = requireNotNull(activity.rendered).appearance
        if (selected.mode != choice.mode) {
            tapControl(activity, "mode:${choice.mode.value}")
            selected = selected.copy(mode = choice.mode)
            checkRenderedChoice(activity, selected)
        }
        if (selected.family != choice.family) {
            tapControl(activity, "family:${choice.family.value}")
            selected = selected.copy(family = choice.family)
            checkRenderedChoice(activity, selected)
        }
        if (selected.highContrast != choice.highContrast) {
            tapControl(activity, "contrast")
            checkRenderedChoice(activity, choice)
        }
    }

    private fun verifyLegacyChoice() {
        check(LemmaAppearance.fromApp(null, null, "graph").resolvePalette(true) == LemmaPalette.WarmPaper) {
            "Legacy graph must stay in Day when Android is in Night"
        }
        check(LemmaAppearance.fromApp(null, null, "graph-night").resolvePalette(false) == LemmaPalette.WarmGraphite) {
            "Legacy graph-night must stay in Night when Android is in Day"
        }
        check(LemmaAppearance.fromApp("day", null, "graph-night").resolvePalette(true) == LemmaPalette.WarmPaper) {
            "The current app setting must override the legacy palette's mode"
        }
        check(LemmaAppearance.fromApp(null, null, "catppuccin-latte-dark-oled").resolvePalette(false) ==
            LemmaPalette.CatppuccinLatteDarkOled)
        check(LemmaAppearance.fromApp("unknown", "unknown").resolvePalette(true) == LemmaPalette.WarmGraphite)
    }

    private fun validateRendered(activity: ThemeActivity, expected: JSONObject, id: String): LemmaColors {
        val rendered = await("palette $id") { activity.rendered?.takeIf { it.label == id } }
        val palettes = expected.getJSONObject(id)
        val colors = rendered.colors
        val actual = mapOf(
            "surface.page" to colors.surfacePage, "surface.raised" to colors.surfaceRaised,
            "text.primary" to colors.textPrimary, "text.secondary" to colors.textSecondary,
            "text.tertiary" to colors.textTertiary, "text.on-action" to colors.textOnAction,
            "action.bg" to colors.actionBg, "action.hover" to colors.actionHover, "action.pressed" to colors.actionPressed,
            "focus.ring" to colors.focusRing, "border.default" to colors.borderDefault,
            "border.strong" to colors.borderStrong, "link.fg" to colors.linkFg,
        )
        actual.forEach { (role, value) ->
            check(value.toInt() == Color.parseColor(palettes.getString(role))) { "$id differs from Core for $role" }
        }
        return colors
    }

    private fun screenshot(activity: ThemeActivity, expected: JSONObject, id: String) {
        val regions = screenBounds(activity, "page", "panel", "action")
        val page = regions.getValue("page")
        val panel = regions.getValue("panel")
        val action = regions.getValue("action")
        val samples = listOf(
            PaintSample("surface.page", page.left + page.width * 0.02f, page.top + page.height * 0.12f),
            PaintSample("surface.raised", panel.left + panel.width * 0.92f, panel.center.y),
            PaintSample("action.bg", action.left + action.width * 0.90f, action.center.y),
        )
        val bitmap = capturePaints(expected, samples, id)
        try {
            val directory = requireNotNull(activity.getExternalFilesDir(null))
            File(directory, "$id.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
        report("A15_SCREENSHOT $id page_panel_action_match_core_reference")
    }

    private fun checkActionFocus(activity: ThemeActivity, expected: JSONObject) {
        repeat(AppearanceMode.entries.size + ColourFamily.entries.size + 2) {
            if (!activity.resetFocused) {
                sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
                waitForIdleSync()
            }
        }
        check(activity.resetFocused) { "Keyboard navigation did not focus the reset action" }
        val action = screenBounds(activity, "action").getValue("action")
        val density = activity.resources.displayMetrics.density
        capturePaints(
            expected,
            listOf(
                PaintSample("focus.ring", action.left + density, action.center.y),
                PaintSample("surface.page", action.left + 3 * density, action.center.y),
            ),
            "keyboard focus",
        ).recycle()
        report("A15_ACTION_FOCUS keyboard_outline_and_surface_gap")
    }

    private fun screenBounds(activity: ThemeActivity, vararg names: String): Map<String, Rect> =
        await("placed theme surfaces") {
            var regions = emptyMap<String, Rect>()
            runOnMainSync {
                if (activity.hasWindowFocus()) {
                    val origin = IntArray(2)
                    activity.window.decorView.getLocationOnScreen(origin)
                    val offset = Offset(origin[0].toFloat(), origin[1].toFloat())
                    regions = activity.bounds.mapValues { (_, bounds) -> bounds.translate(offset) }
                }
            }
            regions.takeIf { it.keys.containsAll(names.toList()) }
        }

    private data class PaintSample(val role: String, val x: Float, val y: Float)

    private fun capturePaints(expected: JSONObject, samples: List<PaintSample>, id: String): Bitmap {
        waitForIdleSync()
        var lastMismatch = "no screen capture"
        return try {
            await("screenshot paints for $id") {
                val screen = uiAutomation.takeScreenshot() ?: return@await null
                val capture = if (screen.config == Bitmap.Config.ARGB_8888) {
                    screen
                } else {
                    val copy = screen.copy(Bitmap.Config.ARGB_8888, false)
                    screen.recycle()
                    checkNotNull(copy) { "Could not read back the screenshot pixels" }
                }
                for ((role, x, y) in samples) {
                    val observed = capture.getPixel(x.toInt(), y.toInt())
                    if (observed != Color.parseColor(expected.getString(role))) {
                        lastMismatch = "$role at $x,$y was ${Integer.toHexString(observed)}"
                        capture.recycle()
                        return@await null
                    }
                }
                capture
            }
        } catch (failure: IllegalStateException) {
            throw IllegalStateException("$id screenshot did not match Core: $lastMismatch", failure)
        }
    }

    private fun checkFontResources(activity: ThemeActivity) {
        val fonts = listOf(
            Triple(LemmaFonts.body, FontWeight.Normal, FontStyle.Normal),
            Triple(LemmaFonts.body, FontWeight.SemiBold, FontStyle.Normal),
            Triple(LemmaFonts.display, FontWeight.Medium, FontStyle.Normal),
            Triple(LemmaFonts.display, FontWeight.Normal, FontStyle.Italic),
            Triple(LemmaFonts.math, FontWeight.Normal, FontStyle.Normal),
            Triple(LemmaFonts.math, FontWeight.Normal, FontStyle.Italic),
            Triple(LemmaFonts.numbers, FontWeight.Normal, FontStyle.Normal),
        )
        val resolver = createFontFamilyResolver(activity)
        val probes = listOf("Study review 42", "iii", "WWW", "f(x) = x + 1")
        val paint = Paint().apply { textSize = 36f }
        val fallback = probes.map { paint.measureText(it) }
        val metrics = fonts.map { (family, weight, style) ->
            paint.typeface = resolver.resolve(family, weight, style).value as Typeface
            probes.map { paint.measureText(it) }
        }
        check(metrics.none { it == fallback } && metrics.toSet().size == fonts.size) { "A fixture font fell back" }
        check(metrics.last()[1] == metrics.last()[2]) { "Numbers font must be monospaced" }
        report("A15_FONTS distinct_metrics=7 monospaced_numbers=true")
    }

    private fun contrast(first: Long, second: Long, minimum: Double, pair: String) {
        fun luminance(value: Long): Double {
            fun channel(shift: Int): Double {
                val component = ((value shr shift) and 255).toDouble() / 255
                return if (component <= 0.04045) component / 12.92 else ((component + 0.055) / 1.055).pow(2.4)
            }
            check((value shr 24) == 255L)
            return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
        }
        val a = luminance(first)
        val b = luminance(second)
        check((maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05) >= minimum) { "Contrast failed for $pair" }
    }

    private fun tapControl(activity: ThemeActivity, control: String) {
        val point = await("fixture focus and the $control control") {
            var pointOnScreen: Offset? = null
            runOnMainSync {
                if (activity.hasWindowFocus()) {
                    activity.bounds[control]?.let { rect ->
                        val origin = IntArray(2)
                        activity.window.decorView.getLocationOnScreen(origin)
                        pointOnScreen = rect.center + Offset(origin[0].toFloat(), origin[1].toFloat())
                    }
                }
            }
            pointOnScreen
        }
        val start = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                sendPointerSync(event)
            } finally {
                event.recycle()
            }
        }
    }

    private fun shell(command: String): String = android.os.ParcelFileDescriptor.AutoCloseInputStream(
        uiAutomation.executeShellCommand(command),
    ).bufferedReader().use { it.readText() }

    private fun <T : Any> await(description: String, observation: () -> T?): T {
        val limit = SystemClock.elapsedRealtime() + 25_000
        while (SystemClock.elapsedRealtime() < limit) {
            observation()?.let { return it }
            SystemClock.sleep(150)
        }
        error("Timed out waiting for $description")
    }

    private fun report(value: String) {
        sendStatus(0, Bundle().apply { putString("stream", "$value\n") })
    }
}
