package com.studyfriend.app.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

/** 当前是否处于深色视觉体系（含全局深色与阅读页墨玉/纯黑纸色覆盖） */
val LocalDarkTheme = staticCompositionLocalOf { false }

/** 书房卡片与胶囊圆角梯度：16dp 大卡 / 12dp 中卡与输入框 / 8dp 小芯片 / 4dp 徽标 */
val StudyShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

private val LightColors = lightColorScheme(
    primary = MainBrown,
    onPrimary = PaperLight,
    primaryContainer = Highlight,
    onPrimaryContainer = InkBrown,
    secondary = SoftGreen,
    onSecondary = PaperLight,
    secondaryContainer = Highlight.copy(alpha = 0.45f),
    onSecondaryContainer = InkBrown,
    tertiary = MainBrownDark,
    onTertiary = PaperLight,
    background = PaperLight,
    onBackground = InkBrown,
    surface = PaperLight,
    onSurface = InkBrown,
    onSurfaceVariant = InkMutedLight,
    surfaceVariant = PaperWarm,
    surfaceContainerLowest = PaperLight,
    surfaceContainerLow = PaperWarm,
    surfaceContainer = CardLight,
    surfaceContainerHigh = CardLightHigh,
    surfaceContainerHighest = CardLightHigh,
    outline = OutlineLight,
    outlineVariant = OutlineLight,
    error = ErrorRed,
    onError = PaperLight,
)

private val DarkColors = darkColorScheme(
    primary = MainBrownLight,
    onPrimary = PaperDark,
    primaryContainer = HighlightDark,
    onPrimaryContainer = InkLight,
    secondary = SoftGreenDark,
    onSecondary = PaperDark,
    secondaryContainer = HighlightDark.copy(alpha = 0.55f),
    onSecondaryContainer = InkLight,
    tertiary = TertiaryDark,
    onTertiary = PaperDark,
    background = PaperDark,
    onBackground = InkLight,
    surface = PaperDark,
    onSurface = InkLight,
    onSurfaceVariant = InkMutedDark,
    surfaceVariant = PaperDarkWarm,
    surfaceContainerLowest = PaperDark,
    surfaceContainerLow = PaperDarkWarm,
    surfaceContainer = CardDark,
    surfaceContainerHigh = CardDarkHigh,
    surfaceContainerHighest = CardDarkHigh,
    outline = OutlineDark,
    outlineVariant = OutlineDark,
    error = ErrorRedDark,
    onError = PaperDark,
)

internal fun Context.findActivity(): Activity? =
    generateSequence(this) { (it as? ContextWrapper)?.baseContext }
        .filterIsInstance<Activity>()
        .firstOrNull()

@Composable
fun StudyFriendTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = view.context.findActivity()?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !darkTheme
                isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }
    val widthClass = WindowWidthSizeClass.fromWidth(LocalConfiguration.current.screenWidthDp.dp)
    CompositionLocalProvider(
        LocalDarkTheme provides darkTheme,
        LocalWindowWidthSizeClass provides widthClass,
    ) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkColors else LightColors,
            typography = ReadingTypography,
            shapes = StudyShapes,
            content = content,
        )
    }
}
