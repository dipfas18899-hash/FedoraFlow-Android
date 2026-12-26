package org.fedoraflow.app.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.fedoraflow.core.model.BridgeHealth

object FedoraColors {
    val Background = Color(0xFF070B14)
    val Surface = Color(0xFF0D1424)
    val SurfaceVariant = Color(0xFF152038)
    val SurfaceElevated = Color(0xFF1B2A48)

    val Primary = Color(0xFF4B83F0)
    val PrimaryBright = Color(0xFF75A4FF)
    val PrimaryContainer = Color(0xFF162F61)
    val OnPrimary = Color(0xFFF6F9FF)

    val Secondary = Color(0xFF5CE1E6)
    val SecondaryContainer = Color(0xFF0D3841)
    val OnSecondary = Color(0xFF042228)

    val Healthy = Color(0xFF2EE59D)
    val Degraded = Color(0xFFFFB84D)
    val Error = Color(0xFFFF5C77)
    val Neutral = Color(0xFF7C8EAA)

    val TextPrimary = Color(0xFFF1F5FD)
    val TextSecondary = Color(0xFFA8B8D6)
    val TextMuted = Color(0xFF6E82A4)

    val GlassFillTop = Color(0xCC141E34)
    val GlassFillBottom = Color(0xB80B1221)
    val GlassBorderStart = Color(0x458BB6FF)
    val GlassBorderEnd = Color(0x185CE1E6)
    val ChromeBackdrop = Color(0xE0090E1A)
    val GlowBlue = Color(0x284B83F0)
    val GlowCyan = Color(0x1C5CE1E6)
}

private val FedoraDarkColorScheme = darkColorScheme(
    primary = FedoraColors.Primary,
    onPrimary = FedoraColors.OnPrimary,
    primaryContainer = FedoraColors.PrimaryContainer,
    onPrimaryContainer = Color(0xFFD6E4FF),
    secondary = FedoraColors.Secondary,
    onSecondary = FedoraColors.OnSecondary,
    secondaryContainer = FedoraColors.SecondaryContainer,
    onSecondaryContainer = Color(0xFFBDF7F9),
    tertiary = FedoraColors.Healthy,
    onTertiary = Color(0xFF032316),
    background = FedoraColors.Background,
    onBackground = FedoraColors.TextPrimary,
    surface = FedoraColors.Surface,
    onSurface = FedoraColors.TextPrimary,
    surfaceVariant = FedoraColors.SurfaceVariant,
    onSurfaceVariant = FedoraColors.TextSecondary,
    surfaceContainerLowest = Color(0xFF050810),
    surfaceContainerLow = Color(0xFF0A101E),
    surfaceContainer = FedoraColors.Surface,
    surfaceContainerHigh = FedoraColors.SurfaceVariant,
    surfaceContainerHighest = FedoraColors.SurfaceElevated,
    outline = Color(0xFF2A3B5E),
    outlineVariant = Color(0xFF1C2944),
    error = FedoraColors.Error,
    onError = Color(0xFF2C060E),
    errorContainer = Color(0xFF4B1220),
    onErrorContainer = Color(0xFFFFCCD5)
)

private val FedoraShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(22.dp),
    large = RoundedCornerShape(28.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

private val FedoraTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 30.sp,
        lineHeight = 36.sp,
        letterSpacing = (-0.6).sp,
        color = FedoraColors.TextPrimary
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.3).sp,
        color = FedoraColors.TextPrimary
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 24.sp,
        letterSpacing = (-0.1).sp,
        color = FedoraColors.TextPrimary
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 21.sp,
        color = FedoraColors.TextPrimary
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.1.sp,
        color = FedoraColors.TextPrimary
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = FedoraColors.TextSecondary
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        color = FedoraColors.TextSecondary
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.1.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.25.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 10.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.7.sp
    )
)

@Composable
fun FedoraFlowTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = FedoraDarkColorScheme,
        shapes = FedoraShapes,
        typography = FedoraTypography,
        content = content
    )
}

/**
 * Translucent glassmorphic surface with a crisp 1dp hairline gradient border and tonal backdrop.
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(26.dp),
    borderTint: Color? = null,
    fillBrush: Brush = Brush.verticalGradient(
        colors = listOf(FedoraColors.GlassFillTop, FedoraColors.GlassFillBottom)
    ),
    contentPadding: Dp = 18.dp,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val borderBrush = if (borderTint != null) {
        Brush.linearGradient(
            colors = listOf(borderTint.copy(alpha = 0.62f), borderTint.copy(alpha = 0.18f))
        )
    } else {
        Brush.linearGradient(
            colors = listOf(FedoraColors.GlassBorderStart, FedoraColors.GlassBorderEnd)
        )
    }

    val interactionModifier = if (onClick != null) {
        Modifier.clickable(onClick = onClick)
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .clip(shape)
            .background(fillBrush, shape)
            .border(width = 1.dp, brush = borderBrush, shape = shape)
            .then(interactionModifier)
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            content = content
        )
    }
}

/**
 * Compact glassmorphic container accepting arbitrary [BoxScope] content (e.g., floating pills).
 */
@Composable
fun GlassSurfaceBox(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(24.dp),
    borderTint: Color? = null,
    fillColor: Color = FedoraColors.ChromeBackdrop,
    content: @Composable BoxScope.() -> Unit
) {
    val borderBrush = if (borderTint != null) {
        Brush.linearGradient(listOf(borderTint.copy(alpha = 0.6f), borderTint.copy(alpha = 0.2f)))
    } else {
        Brush.linearGradient(listOf(FedoraColors.GlassBorderStart, FedoraColors.GlassBorderEnd))
    }
    Box(
        modifier = modifier
            .clip(shape)
            .background(fillColor, shape)
            .border(1.dp, borderBrush, shape),
        content = content
    )
}

@Composable
fun StatusPill(
    label: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = color.copy(alpha = 0.14f)
    ) {
        Row(
            modifier = Modifier
                .border(1.dp, color.copy(alpha = 0.35f), CircleShape)
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(color, CircleShape)
            )
            Text(
                text = label.uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = color,
                maxLines = 1
            )
        }
    }
}

@Composable
fun AccentTag(
    label: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = color.copy(alpha = 0.12f)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = color,
            modifier = Modifier
                .border(1.dp, color.copy(alpha = 0.28f), CircleShape)
                .padding(horizontal = 10.dp, vertical = 4.dp),
            maxLines = 1
        )
    }
}

fun healthColor(health: BridgeHealth): Color = when (health) {
    BridgeHealth.ACTIVE -> FedoraColors.Healthy
    BridgeHealth.STARTING -> FedoraColors.Secondary
    BridgeHealth.DEGRADED -> FedoraColors.Degraded
    BridgeHealth.ERROR -> FedoraColors.Error
    BridgeHealth.STOPPED -> FedoraColors.Neutral
}

fun healthLabel(health: BridgeHealth): String = when (health) {
    BridgeHealth.ACTIVE -> "Healthy"
    BridgeHealth.STARTING -> "Starting"
    BridgeHealth.DEGRADED -> "Degraded"
    BridgeHealth.ERROR -> "Error"
    BridgeHealth.STOPPED -> "Standby"
}
