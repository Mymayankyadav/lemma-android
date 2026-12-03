package io.github.mymayankyadav.lemma.theme

import android.content.Context
import android.graphics.Rect
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import io.github.mymayankyadav.lemma.tokens.LemmaColors
import kotlin.math.roundToInt

/** Java-facing entry for the offline canary. Core retains ownership of mode and family. */
class CanaryAppearanceView(
    context: Context,
    mode: String,
    family: String,
    close: Runnable,
) : FrameLayout(context) {
    private var choice by mutableStateOf(LemmaAppearance.fromApp(mode, family))
    private val sampleRegions = mutableMapOf<String, Rect>()
    var rendered: Rendered? = null
        private set

    data class Rendered(val palette: String, val mode: String, val family: String, val colors: LemmaColors)

    init {
        isClickable = true
        addView(ComposeView(context).apply {
            setContent {
                val appearance = choice
                LemmaTheme(appearance) {
                    val palette = LemmaTheme.palette.id + if (appearance.highContrast) "-high" else ""
                    val colors = LemmaTheme.colors
                    SideEffect {
                        rendered = Rendered(palette, appearance.mode.value, appearance.family.value, colors)
                    }
                    LemmaPage(Modifier.fillMaxSize().sample("page").verticalScroll(rememberScrollState())) {
                        LemmaText("Native appearance preview", LemmaTextRole.Title)
                        LemmaPanel(Modifier.fillMaxWidth().sample("panel")) {
                            LemmaText("Proof practice", LemmaTextRole.Body)
                            LemmaText("Revisit the last step", LemmaTextRole.Supporting)
                            LemmaText("12:40", LemmaTextRole.Numbers)
                            LemmaText("f(x) = x + 1", LemmaTextRole.Math)
                        }
                        val next = if (appearance.highContrast) "Standard contrast" else "High contrast"
                        LemmaAction(next, { choice = appearance.copy(highContrast = !appearance.highContrast) },
                            Modifier.width(220.dp).sample("contrast"))
                        LemmaAction("Back to Appearance", { close.run() }, Modifier.width(220.dp).sample("action"))
                    }
                }
            }
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun sampleRegion(role: String): Rect? = sampleRegions[role]?.let { Rect(it) }

    private fun Modifier.sample(role: String): Modifier = onGloballyPositioned {
        val bounds = it.boundsInWindow()
        sampleRegions[role] = Rect(bounds.left.roundToInt(), bounds.top.roundToInt(),
            bounds.right.roundToInt(), bounds.bottom.roundToInt())
    }
}
