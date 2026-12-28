package com.xerxes.videodroid.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * VideoDroid's single black + rose palette.
 *
 * `res/values/colors.xml` mirrors these dark tokens for the XML/View screens; change both
 * together. Rose never carries text on a light surface — the light scheme uses a darkened rose.
 */
object VdPalette {
  val InkBase = Color(0xFF0B0F14)
  val InkElevated = Color(0xFF141013)
  val InkCard = Color(0xFF2A1A1D)
  val InkOutline = Color(0xFF3D262A)

  val Rose = Color(0xFFFB7185)
  val RoseSoft = Color(0xFFFDA4AF)
  val RoseOnLight = Color(0xFFBE123C)
  val RoseContainerDark = Color(0xFF4C0519)
  val RoseContainerLight = Color(0xFFFFE4E6)

  val TextOnInk = Color(0xFFFFF1F2)
  val TextMutedOnInk = Color(0xFFD6B4B8)
  val TextOnLight = Color(0xFF241014)
  val TextMutedOnLight = Color(0xFF6B4A4E)

  val Success = Color(0xFF3FB950)
  val Warning = Color(0xFFD29922)
  val Danger = Color(0xFFFF7469)
  val SuccessOnLight = Color(0xFF1A7F37)
  val WarningOnLight = Color(0xFF9A6700)
  val DangerOnLight = Color(0xFFB3261E)
}

/** Semantic colours Material's scheme has no slot for. Copy carries a tone, never a colour. */
data class VdTones(
  val success: Color,
  val warning: Color,
  val danger: Color,
  val muted: Color,
)

private val DarkTones = VdTones(
  VdPalette.Success, VdPalette.Warning, VdPalette.Danger, VdPalette.TextMutedOnInk,
)
private val LightTones = VdTones(
  VdPalette.SuccessOnLight, VdPalette.WarningOnLight, VdPalette.DangerOnLight,
  VdPalette.TextMutedOnLight,
)

val LocalVdTones = staticCompositionLocalOf { DarkTones }

/**
 * 1 dp edge on every card. Dark = ink.outline `#3D262A`; light = `#C7CFDB`.
 * Reads the scheme's `outline` slot so the token lives in one place per mode.
 */
val vdCardBorder: BorderStroke
  @Composable get() = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)

private val DarkScheme = darkColorScheme(
  primary = VdPalette.Rose,
  onPrimary = VdPalette.InkBase,
  primaryContainer = VdPalette.RoseContainerDark,
  onPrimaryContainer = Color(0xFFFFE4E6),
  secondary = VdPalette.RoseSoft,
  onSecondary = VdPalette.RoseContainerDark,
  background = VdPalette.InkBase,
  onBackground = VdPalette.TextOnInk,
  surface = VdPalette.InkElevated,
  onSurface = VdPalette.TextOnInk,
  surfaceVariant = VdPalette.InkCard,
  onSurfaceVariant = VdPalette.TextMutedOnInk,
  error = VdPalette.Danger,
  onError = VdPalette.InkBase,
  outline = VdPalette.InkOutline,
)

private val LightScheme = lightColorScheme(
  primary = VdPalette.RoseOnLight,
  onPrimary = Color.White,
  primaryContainer = VdPalette.RoseContainerLight,
  onPrimaryContainer = VdPalette.RoseContainerDark,
  secondary = Color(0xFF9F1239),
  onSecondary = Color.White,
  background = Color(0xFFF7F8FA),
  onBackground = VdPalette.TextOnLight,
  surface = Color.White,
  onSurface = VdPalette.TextOnLight,
  surfaceVariant = Color(0xFFEEF1F6),
  onSurfaceVariant = VdPalette.TextMutedOnLight,
  error = VdPalette.DangerOnLight,
  onError = Color.White,
  outline = Color(0xFFC7CFDB),
)

private val VdShapes = Shapes(
  extraSmall = RoundedCornerShape(6.dp),
  small = RoundedCornerShape(8.dp),
  medium = RoundedCornerShape(12.dp),
  large = RoundedCornerShape(16.dp),
  extraLarge = RoundedCornerShape(24.dp),
)

private fun style(size: Int, weight: FontWeight = FontWeight.Normal, tracking: Double = 0.0) =
  TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = weight,
    fontSize = size.sp,
    lineHeight = (size * 1.35).sp,
    letterSpacing = tracking.sp,
  )

private val VdTypography = Typography(
  headlineMedium = style(28, FontWeight.SemiBold, -0.2),
  headlineSmall = style(24, FontWeight.SemiBold),
  titleLarge = style(20, FontWeight.SemiBold),
  titleMedium = style(18, FontWeight.SemiBold),
  titleSmall = style(16, FontWeight.SemiBold),
  bodyLarge = style(16),
  bodyMedium = style(14),
  bodySmall = style(12),
  labelLarge = style(14, FontWeight.SemiBold, 0.1),
  labelMedium = style(12, FontWeight.Medium, 0.2),
  labelSmall = style(11, FontWeight.Medium, 0.3),
)

@Composable
fun VideoDroidTheme(
  darkTheme: Boolean = isSystemInDarkTheme(),
  content: @Composable () -> Unit,
) {
  CompositionLocalProvider(LocalVdTones provides if (darkTheme) DarkTones else LightTones) {
    MaterialTheme(
      colorScheme = if (darkTheme) DarkScheme else LightScheme,
      typography = VdTypography,
      shapes = VdShapes,
      content = content,
    )
  }
}
