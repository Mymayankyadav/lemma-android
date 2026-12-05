package io.github.mymayankyadav.lemma.theme.fixture

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mymayankyadav.lemma.theme.AppearanceMode
import io.github.mymayankyadav.lemma.theme.ColourFamily
import io.github.mymayankyadav.lemma.theme.LemmaAction
import io.github.mymayankyadav.lemma.theme.LemmaAppearance
import io.github.mymayankyadav.lemma.theme.LemmaAppearancePreferences
import io.github.mymayankyadav.lemma.theme.LemmaFonts
import io.github.mymayankyadav.lemma.theme.LemmaPage
import io.github.mymayankyadav.lemma.theme.LemmaPanel
import io.github.mymayankyadav.lemma.theme.LemmaText
import io.github.mymayankyadav.lemma.theme.LemmaTextRole
import io.github.mymayankyadav.lemma.theme.LemmaTheme
import io.github.mymayankyadav.lemma.tokens.LemmaColors
import io.github.mymayankyadav.lemma.tokens.LemmaTokens

class ThemeActivity : ComponentActivity() {
    internal val appearancePreferences by lazy {
        LemmaAppearancePreferences(getSharedPreferences("fixture-appearance", MODE_PRIVATE))
    }

    @Volatile internal var rendered: Rendered? = null
        private set
    @Volatile internal var resetFocused = false
        private set
    internal val bounds = mutableMapOf<String, Rect>()

    internal data class Rendered(val label: String, val colors: LemmaColors, val appearance: LemmaAppearance)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.decorView.isForceDarkAllowed = false
        }
        setContent {
            val choice by appearancePreferences.asState()
            LemmaTheme(choice) {
                val palette = LemmaTheme.palette
                val colors = LemmaTheme.colors
                SideEffect {
                    val label = palette.id + if (choice.highContrast) "-high" else ""
                    rendered = Rendered(label, colors, choice)
                }
                LemmaPage(Modifier.fillMaxSize().sample("page").verticalScroll(rememberScrollState())) {
                    LemmaText("Study review", LemmaTextRole.Title)
                    LemmaPanel(Modifier.fillMaxWidth().sample("panel")) {
                        LemmaText("Proof practice", LemmaTextRole.Body)
                        LemmaText("Revisit the last step", LemmaTextRole.Supporting)
                        LemmaText("12:40", LemmaTextRole.Numbers)
                        LemmaText("f(x) = x + 1", LemmaTextRole.Math)
                    }
                    AppearanceControls(choice)
                    LemmaAction(
                        "Reset appearance",
                        appearancePreferences::reset,
                        Modifier.width(220.dp).sample("action").onFocusChanged { resetFocused = it.isFocused },
                    )
                }
            }
        }
    }

    @Composable
    private fun AppearanceControls(choice: LemmaAppearance) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LemmaText("Mode", LemmaTextRole.Supporting)
            Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (mode in AppearanceMode.entries) {
                    val selected = choice.mode == mode
                    ChoiceChip(
                        mode.name, selected, Modifier.weight(1f).sample("mode:${mode.value}")
                            .selectable(selected, role = Role.RadioButton) {
                                appearancePreferences.updateAppChoice(mode.value, appearancePreferences.read().family.value)
                            },
                    )
                }
            }
            LemmaText("Colour family", LemmaTextRole.Supporting)
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (families in ColourFamily.entries.chunked(2)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (family in families) {
                            val selected = choice.family == family
                            val name = family.name.replace("Oled", " OLED")
                            ChoiceChip(
                                name, selected, Modifier.weight(1f).sample("family:${family.value}")
                                    .selectable(
                                        selected, role = Role.RadioButton,
                                    ) {
                                        appearancePreferences.updateAppChoice(appearancePreferences.read().mode.value, family.value)
                                    },
                            )
                        }
                    }
                }
            }
            ChoiceChip(
                "High contrast", choice.highContrast,
                Modifier.fillMaxWidth().sample("contrast").toggleable(
                    choice.highContrast, role = Role.Switch, onValueChange = appearancePreferences::setHighContrast,
                ),
            )
        }
    }

    @Composable
    private fun ChoiceChip(label: String, selected: Boolean, modifier: Modifier) {
        val colors = LemmaTheme.colors
        val shape = RoundedCornerShape(LemmaTokens.Shape.radius1.dp)
        Box(
            modifier.heightIn(min = 48.dp).clip(shape)
                .background(Color(if (selected) colors.actionBg else colors.surfaceRaised))
                .border(1.dp, Color(if (selected) colors.actionBg else colors.borderDefault), shape)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                label, style = TextStyle(
                    color = Color(if (selected) colors.textOnAction else colors.textPrimary),
                    fontFamily = LemmaFonts.body, fontSize = LemmaTokens.Type.body.sp, textAlign = TextAlign.Center,
                ),
            )
        }
    }

    private fun Modifier.sample(role: String): Modifier =
        onGloballyPositioned { bounds[role] = it.boundsInWindow() }
}
