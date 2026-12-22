package com.cutzero.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.cutzero.app.R

val Bg = Color(0xFF08080B)
val Surface1 = Color(0xFF121217)
val Surface2 = Color(0xFF1C1C23)
val Line = Color(0xFF2A2A33)
val TextHi = Color(0xFFF7F5F2)
val TextLo = Color(0xFFA5A3AB)
val Orange = Color(0xFFFF8A1F)
val Amber = Color(0xFFFFB53D)
val Ember = Color(0xFFFF6410)
val OnOrange = Color(0xFF1C0D00)

val OrangeBrush = Brush.horizontalGradient(listOf(Ember, Orange, Amber))

@Composable
fun CutZeroTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Orange,
            onPrimary = OnOrange,
            background = Bg,
            onBackground = TextHi,
            surface = Surface1,
            onSurface = TextHi,
            surfaceVariant = Surface2,
            onSurfaceVariant = TextLo,
            surfaceContainer = Surface2,
            surfaceContainerHigh = Surface2,
            surfaceContainerHighest = Line,
            surfaceContainerLow = Surface1,
            outline = Line,
            error = Color(0xFFFF7A6B),
        ),
        content = content,
    )
}

/** Logo mark plus the two-tone CutZero wordmark. */
@Composable
fun Wordmark(fontSize: TextUnit, markSize: Dp, modifier: Modifier = Modifier) {
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Image(painterResource(R.drawable.ic_logo), contentDescription = null, Modifier.size(markSize))
        Text(
            buildAnnotatedString {
                append("Cut")
                withStyle(SpanStyle(brush = OrangeBrush)) { append("Zero") }
            },
            color = TextHi,
            fontSize = fontSize,
            fontWeight = FontWeight.ExtraBold,
            fontStyle = FontStyle.Italic,
            maxLines = 1,
        )
    }
}

/** Dark option chip that gets the glowing orange outline from the design when selected. */
@Composable
fun OptionChip(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(shape)
            .background(if (selected) Orange.copy(alpha = 0.14f) else Surface2)
            .border(BorderStroke(if (selected) 1.5.dp else 1.dp, if (selected) Orange else Line), shape)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        content = content,
    )
}

/** The main orange button. */
@Composable
fun GlowButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    corner: Dp = 16.dp,
    minHeight: Dp = 56.dp,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier
            .alpha(if (enabled) 1f else 0.4f)
            .defaultMinSize(minHeight = minHeight)
            .clip(RoundedCornerShape(corner))
            .background(OrangeBrush)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        content = content,
    )
}
