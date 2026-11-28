package org.localmic.app.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import org.localmic.app.audio.CaptureState
import org.localmic.app.data.BlueprintThemeMode

@Immutable
data class BlueprintColors(
    val canvas: Color,
    val surface: Color,
    val surfaceMuted: Color,
    val hairline: Color,
    val inkPrimary: Color,
    val inkSecondary: Color,
    val signalBlue: Color,
    val activeSpeech: Color,
    val pausedAmber: Color,
    val okGreen: Color,
    val isDark: Boolean,
)

val DarkBlueprintColors = BlueprintColors(
    canvas = Color(0xFF0D0F12),
    surface = Color(0xFF14171D),
    surfaceMuted = Color(0xFF101318),
    hairline = Color(0xFF262B36),
    inkPrimary = Color(0xFFE6E8EC),
    inkSecondary = Color(0xFF8B93A4),
    signalBlue = Color(0xFF4C9AFF),
    activeSpeech = Color(0xFFFF5630),
    pausedAmber = Color(0xFFF59E0B),
    okGreen = Color(0xFF22C55E),
    isDark = true,
)

val LightBlueprintColors = BlueprintColors(
    canvas = Color(0xFFF7F8FA),
    surface = Color(0xFFFFFFFF),
    surfaceMuted = Color(0xFFEEF1F6),
    hairline = Color(0xFFD8DCE6),
    inkPrimary = Color(0xFF111318),
    inkSecondary = Color(0xFF555E6E),
    signalBlue = Color(0xFF0052CC),
    activeSpeech = Color(0xFFD9381E),
    pausedAmber = Color(0xFFD97706),
    okGreen = Color(0xFF15803D),
    isDark = false,
)

@Immutable
data class BlueprintTypography(
    val monoTitle: TextStyle,
    val monoSection: TextStyle,
    val monoMetric: TextStyle,
    val monoLabel: TextStyle,
    val monoSmall: TextStyle,
    val transcriptBody: TextStyle,
    val transcriptSmall: TextStyle,
)

fun createBlueprintTypography(colors: BlueprintColors): BlueprintTypography {
    return BlueprintTypography(
        monoTitle = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontFeatureSettings = "tnum",
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp,
            lineHeight = 20.sp,
            letterSpacing = 0.4.sp,
            color = colors.inkPrimary,
        ),
        monoSection = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontFeatureSettings = "tnum",
            fontWeight = FontWeight.SemiBold,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            letterSpacing = 0.5.sp,
            color = colors.inkSecondary,
        ),
        monoMetric = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontFeatureSettings = "tnum",
            fontWeight = FontWeight.SemiBold,
            fontSize = 14.sp,
            lineHeight = 18.sp,
            color = colors.inkPrimary,
        ),
        monoLabel = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontFeatureSettings = "tnum",
            fontWeight = FontWeight.Medium,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            letterSpacing = 0.2.sp,
            color = colors.inkPrimary,
        ),
        monoSmall = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontFeatureSettings = "tnum",
            fontWeight = FontWeight.Normal,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            color = colors.inkSecondary,
        ),
        transcriptBody = TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.Normal,
            fontSize = 14.sp,
            lineHeight = 20.sp,
            color = colors.inkPrimary,
        ),
        transcriptSmall = TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.Normal,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = colors.inkSecondary,
        ),
    )
}

val LocalBlueprintColors = staticCompositionLocalOf { DarkBlueprintColors }

val LocalBlueprintTypography = staticCompositionLocalOf {
    createBlueprintTypography(DarkBlueprintColors)
}

object BlueprintTheme {
    val colors: BlueprintColors
        @Composable
        @ReadOnlyComposable
        get() = LocalBlueprintColors.current

    val typography: BlueprintTypography
        @Composable
        @ReadOnlyComposable
        get() = LocalBlueprintTypography.current

    val shape = RoundedCornerShape(2.dp)
}

private val BlueprintFlatShapes = Shapes(
    extraSmall = RoundedCornerShape(2.dp),
    small = RoundedCornerShape(2.dp),
    medium = RoundedCornerShape(2.dp),
    large = RoundedCornerShape(2.dp),
    extraLarge = RoundedCornerShape(2.dp),
)

@Composable
fun BlueprintTheme(
    themeMode: BlueprintThemeMode = BlueprintThemeMode.DARK,
    content: @Composable () -> Unit,
) {
    val useDark = when (themeMode) {
        BlueprintThemeMode.DARK -> true
        BlueprintThemeMode.LIGHT -> false
        BlueprintThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val blueprintColors = if (useDark) DarkBlueprintColors else LightBlueprintColors
    val blueprintTypography = createBlueprintTypography(blueprintColors)

    val materialColorScheme = if (useDark) {
        darkColorScheme(
            primary = blueprintColors.signalBlue,
            onPrimary = blueprintColors.canvas,
            secondary = blueprintColors.okGreen,
            onSecondary = blueprintColors.canvas,
            tertiary = blueprintColors.pausedAmber,
            onTertiary = blueprintColors.canvas,
            background = blueprintColors.canvas,
            onBackground = blueprintColors.inkPrimary,
            surface = blueprintColors.surface,
            onSurface = blueprintColors.inkPrimary,
            surfaceVariant = blueprintColors.surfaceMuted,
            onSurfaceVariant = blueprintColors.inkSecondary,
            outline = blueprintColors.hairline,
            outlineVariant = blueprintColors.hairline,
            error = blueprintColors.activeSpeech,
            onError = blueprintColors.canvas,
            surfaceTint = Color.Transparent,
        )
    } else {
        lightColorScheme(
            primary = blueprintColors.signalBlue,
            onPrimary = blueprintColors.surface,
            secondary = blueprintColors.okGreen,
            onSecondary = blueprintColors.surface,
            tertiary = blueprintColors.pausedAmber,
            onTertiary = blueprintColors.surface,
            background = blueprintColors.canvas,
            onBackground = blueprintColors.inkPrimary,
            surface = blueprintColors.surface,
            onSurface = blueprintColors.inkPrimary,
            surfaceVariant = blueprintColors.surfaceMuted,
            onSurfaceVariant = blueprintColors.inkSecondary,
            outline = blueprintColors.hairline,
            outlineVariant = blueprintColors.hairline,
            error = blueprintColors.activeSpeech,
            onError = blueprintColors.surface,
            surfaceTint = Color.Transparent,
        )
    }

    val materialTypography = Typography(
        titleMedium = blueprintTypography.monoTitle,
        labelLarge = blueprintTypography.monoLabel,
        labelMedium = blueprintTypography.monoSection,
        labelSmall = blueprintTypography.monoSmall,
        bodyLarge = blueprintTypography.transcriptBody,
        bodyMedium = blueprintTypography.transcriptBody,
        bodySmall = blueprintTypography.transcriptSmall,
    )

    CompositionLocalProvider(
        LocalBlueprintColors provides blueprintColors,
        LocalBlueprintTypography provides blueprintTypography,
    ) {
        MaterialTheme(
            colorScheme = materialColorScheme,
            typography = materialTypography,
            shapes = BlueprintFlatShapes,
            content = content,
        )
    }
}

@Composable
fun BlueprintPanel(
    modifier: Modifier = Modifier,
    borderColor: Color = BlueprintTheme.colors.hairline,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = BlueprintTheme.colors.surface,
        contentColor = BlueprintTheme.colors.inkPrimary,
        shape = BlueprintTheme.shape,
        border = BorderStroke(1.dp, borderColor),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        content = content,
    )
}

@Composable
fun BlueprintHairlineDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier,
        thickness = 1.dp,
        color = BlueprintTheme.colors.hairline,
    )
}

@Composable
fun BlueprintButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selected: Boolean = false,
    accentColor: Color = BlueprintTheme.colors.signalBlue,
    testTag: String? = null,
) {
    val colors = BlueprintTheme.colors
    val borderColor = when {
        !enabled -> colors.hairline
        selected -> accentColor
        else -> accentColor.copy(alpha = 0.65f)
    }
    val containerColor = when {
        !enabled -> colors.surfaceMuted
        selected -> accentColor.copy(alpha = if (colors.isDark) 0.18f else 0.12f)
        else -> colors.surface
    }
    val labelColor = when {
        !enabled -> colors.inkSecondary.copy(alpha = 0.6f)
        selected -> accentColor
        else -> colors.inkPrimary
    }

    val taggedModifier = if (testTag != null) modifier.testTag(testTag) else modifier

    Box(
        modifier = taggedModifier
            .semantics { this.selected = selected }
            .background(color = containerColor, shape = BlueprintTheme.shape)
            .border(width = 1.dp, color = borderColor, shape = BlueprintTheme.shape)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label.uppercase(Locale.US),
            style = BlueprintTheme.typography.monoLabel.copy(
                fontWeight = FontWeight.SemiBold,
                color = labelColor,
            ),
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun BlueprintStatusBadge(
    label: String,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .background(
                color = accentColor.copy(alpha = 0.12f),
                shape = BlueprintTheme.shape,
            )
            .border(
                width = 1.dp,
                color = accentColor,
                shape = BlueprintTheme.shape,
            )
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .background(color = accentColor, shape = BlueprintTheme.shape),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = label.uppercase(Locale.US),
            style = BlueprintTheme.typography.monoSmall.copy(
                fontWeight = FontWeight.Bold,
                color = accentColor,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun BlueprintMetricCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = BlueprintTheme.colors.inkPrimary,
) {
    Column(
        modifier = modifier.padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = label.uppercase(Locale.US),
            style = BlueprintTheme.typography.monoSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            style = BlueprintTheme.typography.monoMetric.copy(color = valueColor),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

fun captureStateColor(state: CaptureState, colors: BlueprintColors): Color {
    return when (state) {
        CaptureState.IDLE -> colors.inkSecondary
        CaptureState.LISTENING -> colors.signalBlue
        CaptureState.RECORDING_SPEECH -> colors.activeSpeech
        CaptureState.PAUSED_CALL,
        CaptureState.PAUSED_MIC_CONFLICT,
        CaptureState.PAUSED_HW_MUTE,
        -> colors.pausedAmber
    }
}
