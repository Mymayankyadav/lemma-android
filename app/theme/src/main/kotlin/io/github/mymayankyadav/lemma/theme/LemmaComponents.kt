package io.github.mymayankyadav.lemma.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mymayankyadav.lemma.tokens.LemmaTokens

object LemmaFonts {
    val body = FontFamily(Font(R.font.body_regular), Font(R.font.body_semibold, FontWeight.SemiBold))
    val display = FontFamily(
        Font(R.font.display_medium, FontWeight.Medium),
        Font(R.font.display_italic, style = FontStyle.Italic),
    )
    val math = FontFamily(Font(R.font.math_regular), Font(R.font.math_italic, style = FontStyle.Italic))
    val numbers = FontFamily(Font(R.font.numbers_regular))
}

enum class LemmaTextRole {
    Title, Body, Supporting, Numbers, Math
}

@Composable
fun LemmaText(text: String, role: LemmaTextRole, modifier: Modifier = Modifier) {
    val colors = LemmaTheme.colors
    val style = when (role) {
        LemmaTextRole.Title -> TextStyle(
            color = Color(colors.textPrimary), fontFamily = LemmaFonts.display,
            fontWeight = FontWeight.Medium, fontSize = LemmaTokens.Type.title.sp,
        )
        LemmaTextRole.Body -> TextStyle(
            color = Color(colors.textPrimary), fontFamily = LemmaFonts.body, fontSize = LemmaTokens.Type.body.sp,
        )
        LemmaTextRole.Supporting -> TextStyle(
            color = Color(colors.textSecondary), fontFamily = LemmaFonts.body, fontSize = LemmaTokens.Type.supporting.sp,
        )
        LemmaTextRole.Numbers -> TextStyle(
            color = Color(colors.textPrimary), fontFamily = LemmaFonts.numbers, fontSize = LemmaTokens.Type.numericMd.sp,
        )
        LemmaTextRole.Math -> TextStyle(
            color = Color(colors.textPrimary), fontFamily = LemmaFonts.math, fontSize = LemmaTokens.Type.reading.sp,
        )
    }
    BasicText(text, modifier, style)
}

@Composable
fun LemmaPage(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.background(Color(LemmaTheme.colors.surfacePage)).padding(LemmaTokens.Shape.pageMargin.dp),
        verticalArrangement = Arrangement.spacedBy(LemmaTokens.Space.space4.dp),
        content = content,
    )
}

@Composable
fun LemmaPanel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val colors = LemmaTheme.colors
    val shape = RoundedCornerShape(LemmaTokens.Shape.radius2.dp)
    Column(
        modifier.background(Color(colors.surfaceRaised), shape).border(1.dp, Color(colors.borderDefault), shape)
            .padding(LemmaTokens.Space.space4.dp),
        verticalArrangement = Arrangement.spacedBy(LemmaTokens.Space.space2.dp),
        content = content,
    )
}

@Composable
fun LemmaAction(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = LemmaTheme.colors
    val shape = RoundedCornerShape(LemmaTokens.Shape.radius1.dp)
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val hovered by interactions.collectIsHoveredAsState()
    val focused by interactions.collectIsFocusedAsState()
    val fill = when {
        pressed -> colors.actionPressed
        hovered -> colors.actionHover
        else -> colors.actionBg
    }
    val outline = if (focused) {
        Modifier.border(2.dp, Color(colors.focusRing), RoundedCornerShape(LemmaTokens.Shape.radius2.dp))
    } else {
        Modifier
    }
    Box(
        modifier.then(outline).padding(LemmaTokens.Space.space1.dp)
            .sizeIn(minWidth = LemmaTokens.Shape.button.dp, minHeight = LemmaTokens.Shape.button.dp)
            .clip(shape).background(Color(fill))
            .clickable(interactionSource = interactions, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = LemmaTokens.Space.space4.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            label, style = TextStyle(
                color = Color(colors.textOnAction), fontFamily = LemmaFonts.body,
                fontWeight = FontWeight.SemiBold, fontSize = LemmaTokens.Type.body.sp,
            ),
        )
    }
}
