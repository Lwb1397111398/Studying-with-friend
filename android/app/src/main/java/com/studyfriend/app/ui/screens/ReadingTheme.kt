package com.studyfriend.app.ui.screens

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import com.studyfriend.app.ui.theme.ErrorRed
import com.studyfriend.app.ui.theme.ErrorRedDark
import com.studyfriend.app.ui.theme.MainBrown
import com.studyfriend.app.ui.theme.MainBrownLight
import com.studyfriend.app.ui.theme.PaperDark
import com.studyfriend.app.ui.theme.PaperLight

/** 阅读页固定纸色的组合局部：null=跟随书房主题（ReadScreen 顶层 provide，正文/卡片消费） */
internal val LocalReadingTheme = androidx.compose.runtime.staticCompositionLocalOf<ReadingTheme?> { null }

/**
 * 阅读背景主题包（实景体验轮第六波，借鉴 legado/Ominididact 思路，色值为通行惯例配色）：
 * 阅读时长长的用户对背景色敏感（图书馆白天 / 夜读 OLED），全局三态主题管不到
 * 「正文纸面」这个层——阅读页允许在「跟随书房」之外选一套固定纸色，正文文字、
 * 次级文字、卡片底色与弹窗色阶成套切换。设计语言仍是「书房」：五套全部是纸的家族，不彩虹。
 */
internal data class ReadingTheme(
    /** settings 存储的稳定 id（"follow"/"paper"/…） */
    val id: String,
    /** Aa 弹层色卡旁的显示名 */
    val label: String,
    /** 纸面背景色 */
    val bg: Color,
    /** 正文文字色（暖墨系，绝不用纯黑 #000） */
    val text: Color,
    /** 次级文字色（日期/摘要/次级角色段） */
    val secondary: Color,
    /** 卡片底色（要点卡/讲解卡/下一章卡） */
    val cardBg: Color,
    /** 是否属于深色系（联动状态栏/导航栏浅色图标及局部主题） */
    val isDark: Boolean,
    /** 划词高亮底色（与纸色匹配） */
    val highlightBg: Color,
    /** 弹层/悬浮条抬升面底色 */
    val elevatedBg: Color,
    /** 主交互强调色 */
    val accent: Color,
) {
    /** 将固定纸色映射为完整 Material ColorScheme，使弹层/按钮/输入框不再退回全局色 */
    fun toColorScheme(base: ColorScheme): ColorScheme {
        val onAccent = if (isDark) bg else PaperLight
        val err = if (isDark) ErrorRedDark else ErrorRed
        val onErr = if (isDark) PaperDark else PaperLight
        return base.copy(
            primary = accent,
            onPrimary = onAccent,
            primaryContainer = highlightBg,
            onPrimaryContainer = text,
            secondary = accent,
            onSecondary = onAccent,
            secondaryContainer = highlightBg.copy(alpha = 0.65f),
            onSecondaryContainer = text,
            tertiary = accent,
            onTertiary = onAccent,
            background = bg,
            onBackground = text,
            surface = bg,
            onSurface = text,
            surfaceVariant = cardBg,
            onSurfaceVariant = secondary,
            surfaceContainerLowest = bg,
            surfaceContainerLow = cardBg,
            surfaceContainer = cardBg,
            surfaceContainerHigh = elevatedBg,
            surfaceContainerHighest = elevatedBg,
            outline = secondary.copy(alpha = if (isDark) 0.45f else 0.35f),
            outlineVariant = secondary.copy(alpha = if (isDark) 0.25f else 0.22f),
            error = err,
            onError = onErr,
        )
    }

    companion object {
        /** 跟随书房主题（默认）：不覆写任何颜色，全部走 MaterialTheme 现状 */
        const val FOLLOW = "follow"

        // 五套固定主题（follow 不在内——它无固定色值）。先声明后引用：companion 属性
        // 按声明顺序初始化，ALL 放在前面会拿到未初始化的 null
        private val PAPER = ReadingTheme(
            id = "paper", label = "纸白",
            bg = Color(0xFFFCFBF7), text = Color(0xFF3A3226),
            secondary = Color(0xFF7B6F5C), cardBg = Color(0xFFF3EFE6),
            isDark = false, highlightBg = Color(0xFFE8C999),
            elevatedBg = Color(0xFFFBF8F1), accent = MainBrown,
        )
        private val PARCHMENT = ReadingTheme(
            id = "parchment", label = "羊皮纸",
            bg = Color(0xFFFAF4E2), text = Color(0xFF4A3B28),
            secondary = Color(0xFF847152), cardBg = Color(0xFFF0E6CD),
            isDark = false, highlightBg = Color(0xFFE6C38A),
            elevatedBg = Color(0xFFFDF8EB), accent = MainBrown,
        )
        private val GREEN = ReadingTheme(
            id = "green", label = "护眼绿",
            bg = Color(0xFFC7E6CF), text = Color(0xFF28372D),
            secondary = Color(0xFF4E6A57), cardBg = Color(0xFFB8DCC1),
            isDark = false, highlightBg = Color(0xFF9AC9A7),
            elevatedBg = Color(0xFFD4EEDB), accent = Color(0xFF346243),
        )
        private val INK = ReadingTheme(
            id = "ink", label = "墨玉",
            bg = Color(0xFF2B2926), text = Color(0xFFD8CFC0),
            secondary = Color(0xFF9E9281), cardBg = Color(0xFF36322D),
            isDark = true, highlightBg = Color(0xFF5A4B35),
            elevatedBg = Color(0xFF423D37), accent = MainBrownLight,
        )
        private val BLACK = ReadingTheme(
            id = "black", label = "纯黑",
            bg = Color(0xFF000000), text = Color(0xFFCFC6B8),
            secondary = Color(0xFF8F867A), cardBg = Color(0xFF171614),
            isDark = true, highlightBg = Color(0xFF4A3B28),
            elevatedBg = Color(0xFF23211E), accent = MainBrownLight,
        )

        /** 五套固定主题（follow 不在内——它无固定色值） */
        val ALL = listOf(PAPER, PARCHMENT, GREEN, INK, BLACK)

        /** 按 settings id 解析；未知值回退 null（调用方按「跟随主题」处理） */
        fun byId(id: String): ReadingTheme? = ALL.firstOrNull { it.id == id }
    }
}
