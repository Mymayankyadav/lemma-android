package io.github.mymayankyadav.lemma.theme.fixture

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PixelCopy
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import io.github.mymayankyadav.lemma.theme.LemmaAppearance
import io.github.mymayankyadav.lemma.theme.LemmaPalette
import io.github.mymayankyadav.lemma.theme.resolvePalette
import io.github.mymayankyadav.lemma.tokens.LemmaColors
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.pow
import org.json.JSONObject

class ThemeInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        try {
            check(targetContext.packageName == "io.github.mymayankyadav.lemma.a15fixture")
            val expected = targetContext.assets.open("core-palettes.json").bufferedReader()
                .use { JSONObject(it.readText()).getJSONObject("palettes") }
            val activity = startActivitySync(
                Intent(targetContext, ThemeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ) as ThemeActivity
            try {
                checkFontResources(activity)
                val originalMode = shell("cmd uimode night").substringAfterLast(' ').trim()
                try {
                    shell("cmd uimode night no")
                    validateRendered(activity, expected, "warm-paper")
                    screenshot(activity, expected.getJSONObject("warm-paper"), "warm-paper")
                    tapRenderedAction(activity)
                    validateRendered(activity, expected, "warm-graphite")
                    screenshot(activity, expected.getJSONObject("warm-graphite"), "warm-graphite")
                    checkMatrix(activity, expected)
                    checkSystemMode(activity, expected)
                    verifyLegacyChoice()
                    report("A15_APPEARANCE all_palette_variants auto_night explicit_day app_action legacy")
                } finally {
                    if (originalMode in setOf("yes", "no", "auto", "custom")) {
                        shell("cmd uimode night $originalMode")
                    }
                }
            } finally {
                runOnMainSync { activity.finish() }
            }
            report("A15_PASS")
            finish(Activity.RESULT_OK, Bundle())
        } catch (error: Throwable) {
            report("A15_FAIL ${error.stackTraceToString()}")
            finish(Activity.RESULT_CANCELED, Bundle())
        }
    }

    private fun checkMatrix(activity: ThemeActivity, expected: JSONObject) {
        for (palette in LemmaPalette.entries) {
            for (contrast in listOf(false, true)) {
                val id = palette.id + if (contrast) "-high" else ""
                val mode = if (palette.night) "night" else "day"
                runOnMainSync { activity.applyAppChoice(mode, palette.familyValue(), contrast) }
                val colors = validateRendered(activity, expected, id)
                contrast(colors.textPrimary, colors.surfacePage, 4.5, "$id primary/page")
                contrast(colors.textSecondary, colors.surfaceRaised, 4.5, "$id secondary/panel")
                contrast(colors.linkFg, colors.surfacePage, 4.5, "$id link/page")
                contrast(colors.textOnAction, colors.actionBg, 4.5, "$id action")
                contrast(colors.textOnAction, colors.actionHover, 4.5, "$id hover")
                contrast(colors.textOnAction, colors.actionPressed, 4.5, "$id pressed")
                contrast(colors.focusRing, colors.surfacePage, 3.0, "$id focus/page")
                contrast(colors.borderDefault, colors.surfaceRaised, 3.0, "$id border/panel")
            }
        }
        report("A15_CONTRAST 12_variants 8_pairs_each")
    }

    private fun checkSystemMode(activity: ThemeActivity, expected: JSONObject) {
        val families = listOf(
            Triple("warm", "warm-paper", "warm-graphite"),
            Triple("warm-oled", "warm-paper", "warm-graphite-oled"),
            Triple("catppuccin", "catppuccin-latte", "catppuccin-latte-dark"),
            Triple("catppuccin-oled", "catppuccin-latte", "catppuccin-latte-dark-oled"),
        )
        for ((family, day) in families) {
            runOnMainSync { activity.applyAppChoice("auto", family, true) }
            validateRendered(activity, expected, "$day-high")
        }
        shell("cmd uimode night yes")
        validateRendered(activity, expected, "catppuccin-latte-dark-oled-high")
        for ((family, _, night) in families) {
            runOnMainSync { activity.applyAppChoice("auto", family, true) }
            validateRendered(activity, expected, "$night-high")
        }
        runOnMainSync { activity.applyAppChoice("day", "warm-oled", false) }
        validateRendered(activity, expected, "warm-paper")
        shell("cmd uimode night no")
    }

    private fun LemmaPalette.familyValue(): String = when (this) {
        LemmaPalette.WarmPaper, LemmaPalette.WarmGraphite -> "warm"
        LemmaPalette.WarmGraphiteOled -> "warm-oled"
        LemmaPalette.CatppuccinLatte, LemmaPalette.CatppuccinLatteDark -> "catppuccin"
        LemmaPalette.CatppuccinLatteDarkOled -> "catppuccin-oled"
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
        var regions = emptyMap<String, Rect>()
        lateinit var bitmap: Bitmap
        val done = CountDownLatch(1)
        var result = -1
        await("placed theme surfaces") {
            runOnMainSync { regions = activity.bounds.toMap() }
            regions.takeIf { it.keys.containsAll(listOf("page", "panel", "action")) }
        }
        waitForIdleSync()
        runOnMainSync {
            val decor = activity.window.decorView
            bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
            PixelCopy.request(activity.window, bitmap, { result = it; done.countDown() }, Handler(Looper.getMainLooper()))
        }
        check(done.await(20, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS) { "PixelCopy $result for $id" }
        val samples = listOf(
            Triple("surface.page", regions.getValue("page"), 0.02f),
            Triple("surface.raised", regions.getValue("panel"), 0.92f),
            Triple("action.bg", regions.getValue("action"), 0.85f),
        )
        for ((role, rect, xFraction) in samples) {
            val x = (rect.left + rect.width * xFraction).toInt()
            val y = if (role == "surface.page") (rect.top + rect.height * 0.12f).toInt() else rect.center.y.toInt()
            val observed = bitmap.getPixel(x, y)
            check(observed == Color.parseColor(expected.getString(role))) {
                "$id screenshot $role at $x,$y was ${Integer.toHexString(observed)}"
            }
        }
        val directory = requireNotNull(activity.getExternalFilesDir(null))
        File(directory, "$id.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
        report("A15_SCREENSHOT $id page_panel_action_match_core_reference")
    }

    private fun checkFontResources(activity: ThemeActivity) {
        val fonts = listOf(
            io.github.mymayankyadav.lemma.theme.R.font.body_regular,
            io.github.mymayankyadav.lemma.theme.R.font.body_semibold,
            io.github.mymayankyadav.lemma.theme.R.font.display_medium,
            io.github.mymayankyadav.lemma.theme.R.font.display_italic,
            io.github.mymayankyadav.lemma.theme.R.font.math_regular,
            io.github.mymayankyadav.lemma.theme.R.font.math_italic,
            io.github.mymayankyadav.lemma.theme.R.font.numbers_regular,
        )
        val probes = listOf("Study review 42", "iii", "WWW", "f(x) = x + 1")
        val paint = Paint().apply { textSize = 36f }
        val fallback = probes.map { paint.measureText(it) }
        val metrics = fonts.map { id ->
            paint.typeface = activity.resources.getFont(id)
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

    private fun tapRenderedAction(activity: ThemeActivity) {
        val point = await("the focused fixture action") {
            var pointOnScreen: Offset? = null
            runOnMainSync {
                if (activity.hasWindowFocus()) {
                    activity.bounds["action"]?.let { rect ->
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
