package com.studyfriend.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.studyfriend.app.R
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.study.ChapterAnalysisState
import com.studyfriend.app.data.study.NoteRunState
import com.studyfriend.app.data.study.RoughRunState
import com.studyfriend.app.ui.theme.PaperDark
import com.studyfriend.app.ui.theme.PaperLight
import kotlin.math.roundToInt


// 从 ReadScreen.kt 拆出（2026-10-11 结构批次）：工具 chips 行/状态行/字号弹层/划词浮条

/**
 * 章节「工具 chips 行」（P7 收纳 → 2026-11-29「一章到底」合并轮）：
 * 一行小 chip（一章到底/导图/要点/朗读）常驻，只有「有事发生」（进行中/中断/失败/
 * 待归并/讲解中断/占用提示）时下方才出现状态行；稳态只剩「标记读完」一行小字。
 * 「一章到底」chip = 原「粗读/讲解/总结」三钮合并（老板拍板）：一次点击串行跑完
 * 粗读→讲解→总结，完成态（数据推导三件齐）变「总结包」直达入口；长按弹单步
 * 重做菜单（重读/重新讲解走原 force 确认+原 Runner，状态反馈链不变）。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChapterToolsRow(
    chapterId: Long,
    hasGist: Boolean,
    gistExpanded: Boolean,
    onToggleGist: () -> Unit,
    readDone: Boolean,
    paragraphCount: Int,
    pureToc: Boolean,
    markedCount: Int,
    runState: RoughRunState,
    noteState: NoteRunState,
    gateLabel: String?,
    noteUnitCount: Int,
    noteValidCount: Int,
    /** 一章到底 Runner 状态（2026-11-29） */
    chapterAnalysisState: ChapterAnalysisState = ChapterAnalysisState.Idle,
    /** 本章已有当前版本总结资产（数据推导，完成态 chip 变「总结包」） */
    hasCurrentSummary: Boolean = false,
    /** 本章总结包已有导图（「导图」chip 显示条件） */
    hasMindmap: Boolean = false,
    /** 常用开关 chips（2026-11-29 老板拍板「不进 Aa 弹层找」）：三个手势开关常驻显示 */
    fingerTrace: Boolean = false,
    pageMode: Boolean = false,
    volumeKey: Boolean = false,
    onToggleFingerTrace: () -> Unit = {},
    onTogglePageMode: () -> Unit = {},
    onToggleVolumeKey: () -> Unit = {},
    /** 字号/主题弹层入口（顶栏「Aa」的行内快捷入口，2026-11-29 单行合并轮补） */
    onOpenFontSheet: () -> Unit = {},
    ttsActive: Boolean = false,
    /** 第九波：TTS 暂停中（chip 变「继续朗读」，点击恢复续播） */
    ttsPaused: Boolean = false,
    ttsAvailable: Boolean = false,
    onToggleTts: () -> Unit = {},
    onStart: () -> Unit,
    onForce: () -> Unit,
    onMerge: () -> Unit,
    onStop: () -> Unit,
    onNoteGenerate: () -> Unit,
    onNoteForce: () -> Unit,
    onNoteStop: () -> Unit,
    onMarkDone: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSummary: () -> Unit,
    onChapterStart: () -> Unit = {},
    onChapterStop: () -> Unit = {},
    onChapterClear: () -> Unit = {},
    onOpenMindmap: () -> Unit = {},
) {
    val runningThis = runState is RoughRunState.Running && runState.chapterId == chapterId
    val runningOther = runState is RoughRunState.Running && runState.chapterId != chapterId
    val succeeded = runState is RoughRunState.Succeeded && runState.chapterId == chapterId
    val interrupted = runState is RoughRunState.Interrupted && runState.chapterId == chapterId
    val failed = runState is RoughRunState.Failed && runState.chapterId == chapterId
    // 排队等待中（体验增量轮）：自己的任务在等全局锁（前一个任务没跑完）
    val queuedThis = runState is RoughRunState.Queued && runState.chapterId == chapterId

    val allMarked = paragraphCount > 0 && markedCount == paragraphCount
    val partiallyMarked = markedCount in 1 until paragraphCount

    val noteRunningThis = noteState is NoteRunState.Running && noteState.chapterId == chapterId
    val noteQueuedThis = noteState is NoteRunState.Queued && noteState.chapterId == chapterId
    val roughBusy = runState is RoughRunState.Running || runState is RoughRunState.Queued
    val noteBusy = (gateLabel != null && !noteRunningThis && !noteQueuedThis) || roughBusy

    // 一章到底状态推导（2026-11-29）：Running 分阶段显示子进度；完成态由数据推导
    // （三件齐）判定而非 runner 终态——进程重启后 chip 仍正确显示「总结包」
    val chapterRunning = chapterAnalysisState as? ChapterAnalysisState.Running
    val chapterRunningThis = chapterRunning?.chapterId == chapterId
    val chapterQueuedThis = (chapterAnalysisState as? ChapterAnalysisState.Queued)?.chapterId == chapterId
    val chapterInterruptedThis =
        chapterAnalysisState is ChapterAnalysisState.Interrupted && chapterAnalysisState.chapterId == chapterId
    val chapterFailedThis =
        chapterAnalysisState is ChapterAnalysisState.Failed && chapterAnalysisState.chapterId == chapterId
    val chapterSucceededThis =
        chapterAnalysisState is ChapterAnalysisState.Succeeded && chapterAnalysisState.chapterId == chapterId
    val chapterBusy = chapterAnalysisState is ChapterAnalysisState.Running || chapterAnalysisState is ChapterAnalysisState.Queued
    val hasAllAssets = paragraphCount > 0 && !pureToc && allMarked && hasGist &&
        (noteUnitCount == 0 || noteValidCount == noteUnitCount) && hasCurrentSummary

    // force 重读/重生成会覆盖既有标注：二次确认防误触（原 ActionBar/NoteBar 保留）
    var showRoughForceConfirm by remember { mutableStateOf(false) }
    var showNoteForceConfirm by remember { mutableStateOf(false) }
    // 一章到底长按菜单（单步重做入口）
    var showChapterMenu by remember { mutableStateOf(false) }

    // 阅读主题包（第六波）：固定暗纸色（墨玉/纯黑）下全局浅色主题的 chip 文字/描边
    // 对比不足（装机实录「粗读/朗读」暗琥珀压黑棕几乎不可见）——文字跟随纸色，
    // 描边用主题次级色弱化一档；跟随主题时 Color.Unspecified 回退 M3 现状
    val rt = LocalReadingTheme.current
    val chipText = rt?.text ?: Color.Unspecified
    val chipBorder = rt?.let { BorderStroke(1.dp, it.secondary.copy(alpha = 0.55f)) }

    Column(Modifier.fillMaxWidth()) {
        // 工具行（2026-11-29 单行合并轮，老板诉求「指读/翻页/音量键不该独占第二行，篇幅要留给书本」）：
        // 功能 chips（一章到底/导图/要点/朗读）+ 分隔线 + 手势开关（指读/翻页/音量键）+「Aa」字号，
        // 全部同在一行、横向可滚——省掉整整一行高度（约 40dp）给正文；窄屏滚动时靠细分隔线
        // 仍能看出「功能 / 开关」两组分界。
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 一章到底 chip：未完成→点一下跑完三件套；三件齐→「总结包」直达；
            // 进行中显示阶段进度（规划态显示「规划中」不显示 0/0，装机实录「看不到进度」）；
            // 续跑（断点跳块 skipped>0）明说「续跑」与重读可区分（2026-11-28 口径）
            Box {
                val analysisLabel = when {
                    pureToc || paragraphCount == 0 -> "目录章"
                    chapterRunningThis -> when (chapterRunning!!.phase) {
                        "粗读" -> when {
                            chapterRunning.subTotal == 0 -> "粗读规划中"
                            chapterRunning.skipped > 0 -> "续跑 ${chapterRunning.subDone}/${chapterRunning.subTotal}"
                            else -> "粗读 ${chapterRunning.subDone}/${chapterRunning.subTotal}"
                        }
                        "讲解" -> if (chapterRunning.subTotal == 0) "讲解规划中" else "讲解 ${chapterRunning.subDone}/${chapterRunning.subTotal}"
                        else -> "总结中"
                    }
                    chapterQueuedThis -> "排队中"
                    hasAllAssets -> "总结包"
                    else -> "一章到底"
                }
                val analysisEnabled = paragraphCount > 0 && !pureToc && !chapterBusy && !roughBusy && !noteBusy
                ToolChip(
                    label = analysisLabel,
                    enabled = analysisEnabled,
                    chipText = chipText,
                    chipBorder = chipBorder,
                    onClick = { if (hasAllAssets) onOpenSummary() else onChapterStart() },
                    onLongClick = { showChapterMenu = true },
                )
                DropdownMenu(expanded = showChapterMenu, onDismissRequest = { showChapterMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("重读本章（覆盖现有标注）") },
                        onClick = {
                            showChapterMenu = false
                            showRoughForceConfirm = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("重新生成讲解（覆盖现有讲解）") },
                        onClick = {
                            showChapterMenu = false
                            showNoteForceConfirm = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("打开总结包") },
                        onClick = {
                            showChapterMenu = false
                            onOpenSummary()
                        },
                    )
                }
            }
            // 本章导图直达（2026-11-29 老板拍板「空出来的位置放导图」）：总结包有导图才显示
            if (hasMindmap) {
                ToolChip(label = "导图", chipText = chipText, chipBorder = chipBorder, onClick = onOpenMindmap)
            }
            // 要点卡开关：本章要点存在才显示
            if (hasGist) {
                ToolChip(
                    label = if (gistExpanded) "收起要点" else "要点",
                    chipText = chipText,
                    chipBorder = chipBorder,
                    onClick = onToggleGist,
                )
            }
            // v7 正文听书：有可读段才显示；朗读中变「停止朗读」，暂停中变「继续朗读」（第九波）
            if (ttsAvailable) {
                ToolChip(
                    label = when {
                        ttsActive && ttsPaused -> "继续朗读"
                        ttsActive -> "停止朗读"
                        else -> "朗读"
                    },
                    chipText = chipText,
                    chipBorder = chipBorder,
                    onClick = onToggleTts,
                )
            }

            // 分组分隔线：功能 chips 与手势开关之间的视觉分界（16dp 高细线，不占横向空间）
            Box(
                Modifier
                    .padding(horizontal = 2.dp)
                    .width(1.dp)
                    .height(16.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant),
            )

            // 手势开关（2026-11-29 老板拍板「常用按钮全部显示在页面，不要点进 Aa 找」；
            // 同日单行合并轮把它们从第二行并进本行）：即点即存即生效，Aa 弹层保留同款
            // 开关与详细副文案（双入口同写一个 settings 键）
            ToolChip(
                label = "指读",
                selected = fingerTrace,
                chipText = chipText,
                chipBorder = chipBorder,
                onClick = onToggleFingerTrace,
            )
            ToolChip(
                label = "翻页",
                selected = pageMode,
                chipText = chipText,
                chipBorder = chipBorder,
                onClick = onTogglePageMode,
            )
            ToolChip(
                label = "音量键",
                selected = volumeKey,
                chipText = chipText,
                chipBorder = chipBorder,
                onClick = onToggleVolumeKey,
            )
            // 字号入口（同日补：合并后行尾空出位置）：与顶栏「Aa」同入口，省一次抬手
            ToolChip(
                label = "Aa",
                chipText = chipText,
                chipBorder = chipBorder,
                onClick = onOpenFontSheet,
            )
        }

        // 状态行：只在有事发生时出现（P7 收纳核心）
        when {
            // 一章到底分支（2026-11-29）：优先于单步 Runner 分支（互斥保证同时只有一条链活跃，
            // 长按菜单单步重做走旧 Runner 时落到后面的 rough/note 分支）
            chapterRunningThis -> {
                val r = chapterRunning!!
                val label: String
                val progress: Float
                when (r.phase) {
                    "粗读" -> when {
                        r.subTotal == 0 -> {
                            label = "搭子正在通读本章，规划讲解单元…"
                            progress = -1f
                        }
                        r.skipped > 0 -> {
                            label = "从断点续跑 ${r.subDone}/${r.subTotal}（已完成 ${r.skipped} 块直接跳过）"
                            progress = r.subDone.toFloat() / r.subTotal
                        }
                        else -> {
                            label = "搭子正在粗读 ${r.subDone}/${r.subTotal}"
                            progress = r.subDone.toFloat() / r.subTotal
                        }
                    }
                    "讲解" -> when {
                        r.subTotal == 0 -> {
                            label = "搭子正在准备讲解，先规划讲解单元…"
                            progress = -1f
                        }
                        else -> {
                            label = "搭子正在讲解 ${r.subDone}/${r.subTotal}"
                            progress = r.subDone.toFloat() / r.subTotal
                        }
                    }
                    else -> {
                        label = "搭子正在生成本章总结包…"
                        progress = -1f
                    }
                }
                TaskProgressRow(label = label, progress = progress, onStop = onChapterStop)
            }

            chapterQueuedThis -> {
                TaskProgressRow(label = "排队等待中（搭子正忙别的 AI 任务）", progress = 0f, onStop = onChapterStop)
            }

            chapterInterruptedThis -> {
                ToolStatusRow {
                    Text(
                        chapterAnalysisState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onChapterStart) { Text("续跑") }
                        TextButton(onClick = onChapterClear) { Text("知道了") }
                    }
                }
            }

            chapterFailedThis -> {
                ToolStatusRow {
                    Text(
                        chapterAnalysisState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onChapterStart) { Text("重试") }
                        if (chapterAnalysisState.keyIssue) {
                            TextButton(onClick = onOpenSettings) { Text("去设置") }
                        }
                    }
                }
            }

            chapterSucceededThis -> {
                ToolStatusRow {
                    Text(
                        chapterAnalysisState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = onOpenSummary) { Text("打开总结包") }
                        if (!readDone) {
                            TextButton(onClick = onMarkDone) { Text("标记本章读完") }
                        }
                        if ((runState as? RoughRunState.Succeeded)?.degraded == true) {
                            // 粗读归并降级过：可只补一次归并升级为真要点，不必全量重跑
                            OutlinedButton(onClick = onMerge, enabled = !runningOther && !chapterBusy) { Text("重试归并") }
                        }
                        TextButton(onClick = onChapterClear) { Text("知道了") }
                    }
                }
            }

            runningThis -> {
                val r = runState as RoughRunState.Running
                if (r.total == 0) {
                    // 规划阶段（AI 正在通读本章拆讲解单元，还没有块数）：不定进度条+明说阶段
                    // （装机实录：原来显示「粗读 0/0」死条不动，老板看不到进度）
                    TaskProgressRow(label = "搭子正在通读本章，规划讲解单元…", progress = -1f, onStop = onStop)
                } else {
                    // 断点续跑（skipped>0=已跳过的完成块数）明说，别让老板误判成从头重读
                    TaskProgressRow(
                        label = if (r.skipped > 0) "从断点续跑 ${r.done}/${r.total}（已完成 ${r.skipped} 块直接跳过）"
                        else "搭子正在粗读 ${r.done}/${r.total}",
                        progress = r.done.toFloat() / r.total,
                        onStop = onStop,
                    )
                }
            }

            // 排队等待中（体验增量轮）：前一个任务释放全局锁后自动开跑，可取消
            queuedThis -> {
                TaskProgressRow(label = "排队等待中（搭子正忙别的 AI 任务）", progress = 0f, onStop = onStop)
            }

            noteQueuedThis -> {
                TaskProgressRow(label = "排队等待中（搭子正忙别的 AI 任务）", progress = 0f, onStop = onNoteStop)
            }

            noteRunningThis -> {
                val n = noteState as NoteRunState.Running
                if (n.total == 0) {
                    // 规划阶段：讲解单元还没拆出来，同粗读显示不定进度+阶段文案
                    TaskProgressRow(label = "搭子正在准备讲解，先规划讲解单元…", progress = -1f, onStop = onNoteStop)
                } else {
                    TaskProgressRow(
                        label = "搭子正在讲解 ${n.done}/${n.total}",
                        progress = n.done.toFloat() / n.total,
                        onStop = onNoteStop,
                    )
                }
            }

            interrupted -> {
                ToolStatusRow {
                    Text(
                        (runState as RoughRunState.Interrupted).message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onStart) { Text("从断点继续") }
                        OutlinedButton(onClick = { showRoughForceConfirm = true }) { Text("全部重读") }
                    }
                }
            }

            failed -> {
                val failure = runState as RoughRunState.Failed
                ToolStatusRow {
                    Text(failure.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onStart) { Text("重试") }
                        if (failure.keyIssue) {
                            TextButton(onClick = onOpenSettings) { Text("去设置") }
                        }
                    }
                }
            }

            succeeded -> {
                val success = runState as RoughRunState.Succeeded
                ToolStatusRow {
                    Text(
                        success.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (readDone) {
                            Text("已读完", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        } else {
                            TextButton(onClick = onMarkDone) { Text("标记本章读完") }
                        }
                        if (success.degraded) {
                            // 降级要点可只补一次归并升级为真要点，不必全量重跑
                            OutlinedButton(onClick = onMerge, enabled = !runningOther) { Text("重试归并") }
                        }
                    }
                }
            }

            // 全部已标但没要点：只补一次归并，不必重跑块（质检 P1-2）
            allMarked && !hasGist -> {
                ToolStatusRow {
                    Text(
                        "段落标注已完成，还没有生成本章要点",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onMerge, enabled = !runningOther) { Text("完成归并") }
                        OutlinedButton(onClick = { showRoughForceConfirm = true }, enabled = !runningOther) { Text("重读") }
                    }
                }
            }

            // 讲解中断原因小字（质检 P2-4 保留）：无粗读态抢占时显示
            noteState is NoteRunState.Interrupted && noteState.chapterId == chapterId -> {
                ToolStatusRow {
                    Text(
                        noteState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 另一项 AI 任务占用（总结/总览/他章的一章到底）：自己章的进度行已被上面分支覆盖
            gateLabel != null && !noteRunningThis && !roughBusy && !chapterRunningThis && !chapterQueuedThis -> {
                ToolStatusRow {
                    Text(
                        "另一项 AI 任务进行中，请稍候",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 稳态（全部已标且有要点）：只剩标记读完入口
            allMarked && hasGist -> {
                ToolStatusRow {
                    if (readDone) {
                        Text("已读完", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    } else {
                        TextButton(onClick = onMarkDone) { Text("标记本章读完") }
                    }
                }
            }
        }
    }

    if (showRoughForceConfirm) {
        AlertDialog(
            onDismissRequest = { showRoughForceConfirm = false },
            title = { Text("重新粗读这一章？") },
            text = { Text("搭子会重新阅读全部段落并覆盖现有标注，已生成的内容将被替换。") },
            confirmButton = {
                TextButton(onClick = {
                    showRoughForceConfirm = false
                    onForce()
                }) { Text("覆盖重读") }
            },
            dismissButton = {
                TextButton(onClick = { showRoughForceConfirm = false }) { Text("取消") }
            },
        )
    }

    if (showNoteForceConfirm) {
        AlertDialog(
            onDismissRequest = { showNoteForceConfirm = false },
            title = { Text("重新生成全部讲解？") },
            text = { Text("搭子会重新讲解本章全部段落，现有讲解将被替换。") },
            confirmButton = {
                TextButton(onClick = {
                    showNoteForceConfirm = false
                    onNoteForce()
                }) { Text("重新生成") }
            },
            dismissButton = {
                TextButton(onClick = { showNoteForceConfirm = false }) { Text("取消") }
            },
        )
    }
}

/** 工具行下的状态条：统一内边距的纵向容器 */
@Composable
private fun ToolStatusRow(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) { content() }
}

/**
 * 工具行统一 chip（2026-11-29 老板报「一章到底和朗读高度不齐」+「常用开关直接显示」）：
 * Surface 自绘替代 M3 AssistChip——AssistChip 有 64dp 最小宽且高度规格与自绘链不完全
 * 一致（中文 labelLarge 行高可撑破 heightIn(min) 造成各 chip 高低不一），统一改成固定
 * 32dp 高、无最小宽：一章到底/导图/要点/朗读/指读/翻页/音量键全部同款同高。
 * - onLongClick 非 null = 可长按（一章到底单步重做菜单）；
 * - selected=true = 开关态（指读等）：主色描边+主色字+✓ 前缀，未选中走常规次级观感；
 * - disabled 态文字 38% 透明 + 描边弱化，对齐 AssistChip 语义。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ToolChip(
    label: String,
    enabled: Boolean = true,
    selected: Boolean = false,
    chipText: Color,
    chipBorder: BorderStroke?,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        // 透明底对齐 AssistChip flat 观感：阅读主题包（纯黑/墨玉）下显式 surface 是全局
        // 浅色底板，主题暖白文字压浅底对比不足（装机实录一章到底显灰）
        color = Color.Transparent,
        border = when {
            selected -> BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
            chipBorder != null -> chipBorder
            else -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        },
        modifier = if (onLongClick != null) {
            Modifier.combinedClickable(enabled = enabled, onClick = onClick, onLongClick = onLongClick)
        } else {
            Modifier.clickable(enabled = enabled, onClick = onClick)
        },
    ) {
        Row(
            // 固定 32dp（=M3 ChipMinHeight）：中文 labelLarge 实测行高会超过 20sp，
            // heightIn(min=32) 会被撑破成 33~34dp，与 AssistChip 顶对齐后底边错位
            Modifier
                .height(32.dp)
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (selected) {
                Icon(
                    Icons.Filled.Check,
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            val baseText = if (chipText != Color.Unspecified) chipText else MaterialTheme.colorScheme.onSurfaceVariant
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                color = when {
                    selected -> MaterialTheme.colorScheme.primary
                    !enabled -> baseText.copy(alpha = 0.38f)
                    else -> baseText
                },
            )
        }
    }
}

/** 进行中状态条：文案 + 细进度条 + 停止。progress<0 = 规划阶段不定进度条（来回扫） */
@Composable
private fun TaskProgressRow(label: String, progress: Float, onStop: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        if (progress < 0f) {
            LinearProgressIndicator(modifier = Modifier.weight(1f))
        } else {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.weight(1f),
            )
        }
        TextButton(onClick = onStop) { Text("停止") }
    }
}

/** 阅读字号/行距弹层（功能补齐轮）：无级 Slider 即拖即预览（onChange 由调用方改内存态），
 *  关弹层时由调用方统一存库；「恢复默认」= 18sp / 1.7 倍。
 *  体验优化轮：+翻页模式开关（点屏幕两侧/左右滑翻页，即时存库即时生效）。
 *  第六波：+阅读背景色卡（跟随书房/纸白/羊皮纸/护眼绿/墨玉/纯黑，即点即存即时生效）
 *  与音量键翻页开关（单手翻条文，借鉴 legado）。
 *  2026-11-29：+指读模式开关（单指划线不滚屏、点按翻页、双指滚动） */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FontSizeSheet(
    fontSize: Int,
    lineHeightMult: Float,
    pageMode: Boolean,
    onPageModeChange: (Boolean) -> Unit,
    fingerTrace: Boolean,
    onFingerTraceChange: (Boolean) -> Unit,
    themeId: String,
    onThemeChange: (String) -> Unit,
    volumeKey: Boolean,
    onVolumeKeyChange: (Boolean) -> Unit,
    fontFamilyId: String,
    onFontFamilyChange: (String) -> Unit,
    brightness: Float,
    onBrightnessChange: (Float) -> Unit,
    onChange: (Int, Float) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("阅读字号", style = MaterialTheme.typography.titleMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = {
                        onChange(
                            SettingsRepository.DEFAULT_READ_FONT_SIZE,
                            SettingsRepository.DEFAULT_READ_LINE_HEIGHT,
                        )
                    }) { Text("恢复默认") }
                    // 显式关闭按钮（第八波装机实录）：ModalBottomSheet 点 scrim/下拉关闭
                    // 手势在本机实测无效（BACK 是唯一途径），高频弹层给个可见出口
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Filled.Close, contentDescription = "关闭")
                    }
                }
            }
            // 预览文字按当前字号/行距/字体渲染，拖动即时看到效果
            Text(
                "示例文字：保理合同是应收账款债权人将现有的……",
                fontSize = fontSize.sp,
                lineHeight = (fontSize * lineHeightMult).toInt().sp,
                fontFamily = if (fontFamilyId == SettingsRepository.READ_FONT_LXGW) {
                    FontFamily(Font(R.font.lxgw_wenkai_lite_regular))
                } else null,
            )
            Slider(
                value = fontSize.toFloat(),
                onValueChange = { onChange(it.roundToInt(), lineHeightMult) },
                valueRange = SettingsRepository.READ_FONT_MIN.toFloat()..SettingsRepository.READ_FONT_MAX.toFloat(),
                steps = SettingsRepository.READ_FONT_MAX - SettingsRepository.READ_FONT_MIN - 1,
            )
            Text(
                "字号 $fontSize sp",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(12.dp))
            Text("行距", style = MaterialTheme.typography.titleMedium)
            Slider(
                value = lineHeightMult,
                onValueChange = { onChange(fontSize, (it * 10).roundToInt() / 10f) },
                valueRange = SettingsRepository.READ_LINE_MIN..SettingsRepository.READ_LINE_MAX,
                steps = ((SettingsRepository.READ_LINE_MAX - SettingsRepository.READ_LINE_MIN) * 10).toInt() - 1,
            )
            Text(
                "行距 ${lineHeightMult} 倍",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(12.dp))
            // 翻页模式（体验优化轮）：开=点屏幕左/右 1/3 前后翻一屏 + 左右滑翻页；关=上下滚动
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("翻页模式", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "点屏幕两侧或左右滑动翻页；关闭则上下滚动",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = pageMode, onCheckedChange = onPageModeChange)
            }

            Spacer(Modifier.height(12.dp))
            // 指读模式（2026-11-29 组合版）：单指划动拦截不滚屏（沿行划线指读），
            // 点按翻页分区恒生效、双指划动放行滚动——翻页不用第二根手指
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("指读模式", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "手指划线屏幕不动；点一下翻页，双指可滚动",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = fingerTrace, onCheckedChange = onFingerTraceChange)
            }

            Spacer(Modifier.height(12.dp))
            // 阅读背景（第六波）：色卡行即点即存——圆底色块 + 选中描边，首项是「跟随书房」
            Text("阅读背景", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                // 「跟随书房」色卡：画一个 4 象限示意（浅暖纸 + 深暖墨各半）
                ThemeSwatch(
                    selected = themeId == SettingsRepository.KEY_READ_THEME_DEFAULT,
                    label = "跟随",
                    follow = true,
                    onClick = { onThemeChange(SettingsRepository.KEY_READ_THEME_DEFAULT) },
                )
                ReadingTheme.ALL.forEach { t ->
                    ThemeSwatch(selected = themeId == t.id, label = t.label, bg = t.bg, onClick = { onThemeChange(t.id) })
                }
            }
            Text(
                "护眼绿/纯黑适合长时间夜读；纯黑省电最明显（OLED）",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )

            Spacer(Modifier.height(12.dp))
            // 音量键翻页（第六波，借鉴 legado）：开=音量加/减翻上/下一页，单手翻条文不摸屏幕
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("音量键翻页", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "音量加=上一页、音量减=下一页",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = volumeKey, onCheckedChange = onVolumeKeyChange)
            }

            Spacer(Modifier.height(12.dp))
            // 阅读字体（第七波）：默认系统字体 / 霞鹜文楷 Lite（OFL-1.1 随包再分发）——
            // 正文段与节标题即时切换，即点即存
            Text("阅读字体", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = fontFamilyId == SettingsRepository.READ_FONT_DEFAULT,
                    onClick = { onFontFamilyChange(SettingsRepository.READ_FONT_DEFAULT) },
                    label = { Text("系统默认") },
                )
                FilterChip(
                    selected = fontFamilyId == SettingsRepository.READ_FONT_LXGW,
                    onClick = { onFontFamilyChange(SettingsRepository.READ_FONT_LXGW) },
                    label = {
                        Text(
                            "霞鹜文楷",
                            fontFamily = if (fontFamilyId == SettingsRepository.READ_FONT_LXGW) {
                                FontFamily(Font(R.font.lxgw_wenkai_lite_regular))
                            } else null,
                        )
                    },
                )
            }
            Text(
                "楷体风格开源字体（OFL 许可），正文与节标题生效",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )

            Spacer(Modifier.height(12.dp))
            // 阅读页亮度（第七波，借鉴 legado）：拖动即生效（只覆盖阅读页窗口），
            // 关弹层统一存库；「跟随系统」恢复 -1
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("亮度", style = MaterialTheme.typography.titleMedium)
                if (brightness >= 0f) {
                    TextButton(onClick = { onBrightnessChange(-1f) }) { Text("跟随系统") }
                }
            }
            Slider(
                value = if (brightness >= 0f) brightness else 0.6f,
                onValueChange = { onBrightnessChange((it * 100).roundToInt() / 100f) },
                valueRange = SettingsRepository.READ_BRIGHTNESS_MIN..SettingsRepository.READ_BRIGHTNESS_MAX,
            )
            Text(
                if (brightness >= 0f) "亮度 ${(brightness * 100).roundToInt()}%（只对阅读页生效）" else "跟随系统亮度",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Aa 弹层阅读背景色卡（第六波）：40dp 圆形色块，选中=主色描边 + 底部小字。
 *  follow=true 时画 4 象限示意（浅暖纸+深暖墨），表达「跟随全局主题」的语义 */
@Composable
private fun ThemeSwatch(
    selected: Boolean,
    label: String,
    follow: Boolean = false,
    bg: Color = Color.Transparent,
    onClick: () -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            shape = CircleShape,
            color = bg,
            border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .clickable(onClick = onClick),
        ) {
            if (follow) {
                Row(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).fillMaxSize().background(PaperLight))
                    Box(Modifier.weight(1f).fillMaxSize().background(PaperDark))
                }
            }
        }
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/**
 * 划词浮条（P7 + 划词扩选轮 + 学习闭环轮）：定位在选中文字上方，问含义问的就是当前高亮的整块；
 * 「扩句/扩段」一键改选区（拖拽把手之外的快捷路径），「记一笔」把选中原文带进批注草稿，复制取当前高亮；
 * 「朗读」从选中文字所在段落开始听书（起点朗读轮，2026-11-28）；
 * 「先猜」打开先猜再看的校对问答（提取轮，2026-11-29）。
 * 两行布局（提取轮 8 个按钮）：一行放不下 8 枚按钮，手机（360dp 屏）右端会溢出被裁。
 */
@Composable
internal fun SelectionFloatBar(
    anchor: IntOffset,
    boxOrigin: IntOffset,
    onMeaning: () -> Unit,
    onGuess: () -> Unit,
    onExpandSentence: () -> Unit,
    onExpandPara: () -> Unit,
    onMemo: () -> Unit,
    onSpeakFrom: () -> Unit,
    onCopy: () -> Unit,
    onDismiss: () -> Unit,
) {
    val density = LocalDensity.current
    val screenWdp = LocalConfiguration.current.screenWidthDp
    val screenWpx = with(density) { screenWdp.dp.toPx() }.toInt()
    val edge = with(density) { 16.dp.toPx() }.toInt()
    val barMaxDp = (screenWdp - 32).coerceAtLeast(220).dp
    val barWpx = minOf(
        with(density) { 356.dp.toPx() }.toInt(),
        (screenWpx - edge * 2).coerceAtLeast(with(density) { 220.dp.toPx() }.toInt()),
    )
    val barHpx = with(density) { 104.dp.toPx() }.toInt()
    val gap = with(density) { 8.dp.toPx() }.toInt()
    val linePx = with(density) { 32.dp.toPx() }.toInt()
    // 水平方向留 16dp 屏幕安全边距；上方放不下时自动翻转到选区下方，避免贴顶裁切
    val x = (anchor.x - boxOrigin.x - barWpx / 2)
        .coerceIn(edge, (screenWpx - barWpx - edge).coerceAtLeast(edge))
    val aboveY = anchor.y - boxOrigin.y - barHpx - gap
    val y = if (aboveY < edge) (anchor.y - boxOrigin.y + linePx) else aboveY
    // dismissOnClickOutside 必须显式关：部分 Compose 版本非 focusable Popup 也会把浮条外
    // 的按下判成 outside → onDismissRequest 清选区，拖把手 down 一落选区就没了（模拟器实测）
    Popup(
        alignment = Alignment.TopStart,
        offset = IntOffset(x, y),
        onDismissRequest = onDismiss,
        properties = PopupProperties(dismissOnClickOutside = false),
    ) {
        Surface(
            modifier = Modifier.widthIn(max = barMaxDp),
            shape = RoundedCornerShape(24.dp),
            shadowElevation = 8.dp,
            // 暗色主题下 surface 与页面背景同色系、阴影几乎不可见，浮条「文字叠文字」
            // 没有浮起感（《侵权行为》装机实录）——换 surfaceContainerHighest 提亮一层 +
            // outlineVariant 细描边，深浅两主题都浮得起来
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            // 两行：行1 问答与批注（问含义/先猜主色突出，记一笔/朗读用正文色区分主次），行2 选区调整与复制
            Column(
                Modifier.padding(horizontal = 2.dp, vertical = 2.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = onMeaning,
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text("问含义", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                    TextButton(
                        onClick = onGuess,
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text("先猜", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                    TextButton(
                        onClick = onMemo,
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text("记一笔", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
                    }
                    TextButton(
                        onClick = onSpeakFrom,
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text("朗读", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = onExpandSentence,
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text("扩句", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(
                        onClick = onExpandPara,
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text("扩段", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(
                        onClick = onCopy,
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text("复制", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Filled.Close, contentDescription = "取消划词", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
