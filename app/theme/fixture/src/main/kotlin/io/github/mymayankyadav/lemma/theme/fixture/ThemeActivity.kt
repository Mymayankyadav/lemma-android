package io.github.mymayankyadav.lemma.theme.fixture

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import io.github.mymayankyadav.lemma.theme.LemmaAction
import io.github.mymayankyadav.lemma.theme.LemmaAppearance
import io.github.mymayankyadav.lemma.theme.LemmaPage
import io.github.mymayankyadav.lemma.theme.LemmaPanel
import io.github.mymayankyadav.lemma.theme.LemmaText
import io.github.mymayankyadav.lemma.theme.LemmaTextRole
import io.github.mymayankyadav.lemma.theme.LemmaTheme
import io.github.mymayankyadav.lemma.tokens.LemmaColors

class ThemeActivity : ComponentActivity() {
    private var appearance by mutableStateOf(LemmaAppearance.fromApp("day", "warm"))

    @Volatile internal var rendered: Rendered? = null
        private set
    internal val bounds = mutableMapOf<String, Rect>()

    internal data class Rendered(val label: String, val colors: LemmaColors)

    internal fun applyAppChoice(mode: String?, family: String?, highContrast: Boolean) {
        appearance = LemmaAppearance.fromApp(mode, family, highContrast = highContrast)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            LemmaTheme(appearance) {
                val palette = LemmaTheme.palette
                val colors = LemmaTheme.colors
                val contrast = appearance.highContrast
                SideEffect {
                    rendered = Rendered(palette.id + if (contrast) "-high" else "", colors)
                }
                LemmaPage(Modifier.fillMaxSize().sample("page")) {
                    LemmaText("Study review", LemmaTextRole.Title)
                    LemmaPanel(Modifier.fillMaxWidth().sample("panel")) {
                        LemmaText("Proof practice", LemmaTextRole.Body)
                        LemmaText("Revisit the last step", LemmaTextRole.Supporting)
                        LemmaText("12:40", LemmaTextRole.Numbers)
                        LemmaText("f(x) = x + 1", LemmaTextRole.Math)
                    }
                    val next = if (palette.night) "Day" else "Night"
                    LemmaAction("Switch to $next", {
                        applyAppChoice(next.lowercase(), appearance.family.value, contrast)
                    }, Modifier.width(220.dp).sample("action"))
                }
            }
        }
    }

    private fun Modifier.sample(role: String): Modifier =
        onGloballyPositioned { bounds[role] = it.boundsInWindow() }
}
