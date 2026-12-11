package com.studyfriend.app.ui.theme

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 窗口宽度断点分级（第 2 期平板大屏底座）：
 * - Compact (< 600.dp)：手机竖屏
 * - Medium (600..839.dp)：折叠屏展开 / 小平板竖屏
 * - Expanded (>= 840.dp)：平板横屏 / 大屏设备（切换左侧 NavigationRail 与阅读右侧伴读分栏）
 */
enum class WindowWidthSizeClass {
    Compact,
    Medium,
    Expanded,
    ;

    val isExpanded: Boolean
        get() = this == Expanded

    val isAtLeastMedium: Boolean
        get() = this != Compact

    companion object {
        fun fromWidth(width: Dp): WindowWidthSizeClass = when {
            width >= 840.dp -> Expanded
            width >= 600.dp -> Medium
            else -> Compact
        }
    }
}

val LocalWindowWidthSizeClass = staticCompositionLocalOf { WindowWidthSizeClass.Compact }

/** 大屏阅读与列表行宽约束常量 */
object AdaptiveDimens {
    /** 正文 / 总结 / 总览最佳阅读行宽上限（落在 680~720dp 区间） */
    val MaxReadingWidth = 700.dp

    /** 列表 / 设置 / 目录 / 搜索页主列宽上限 */
    val MaxContentWidth = 720.dp

    /** 书架封面网格大屏总宽上限 */
    val MaxShelfWidth = 1200.dp
}

/**
 * 居中限宽阅读容器：宽屏下把内容收敛到最佳阅读行宽，窄屏自动铺满可用宽度。
 */
@Composable
fun ReadableWidthBox(
    maxWidth: Dp = AdaptiveDimens.MaxReadingWidth,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = maxWidth)
                .fillMaxWidth(),
            content = content,
        )
    }
}
