package com.studyfriend.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.ai.AiBudgets
import com.studyfriend.app.data.ai.AiConcurrency
import com.studyfriend.app.data.ai.AiLogBus
import com.studyfriend.app.data.ai.AiLogSession
import com.studyfriend.app.data.ai.AiLogState
import com.studyfriend.app.data.ai.ResumableAiTask
import com.studyfriend.app.data.ai.isFinished
import com.studyfriend.app.data.db.AiUsageSummaryRow
import com.studyfriend.app.ui.components.SectionCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * AI 运行日志页（2026-11-28 立项，2026-12-12 升为一级页）。
 *
 * 老板诉求两轮：①「以前完全不知道 AI 有没有运转、速度如何」→ 每次调用一条卡片，
 * 实时看思考/首字/字数/速度/token；②「设置页太冗，日志该单独一页，而且思考别抢正文」
 * → 从设置页二级页升为左侧栏/底栏的一级入口，「AI 最大并发」「讲解批大小」两个
 * 「请求节奏」旋钮一并迁到这里（调完立刻能在下面的日志里看到效果）。
 *
 * 卡片三态：排队（只有等待文案）→ 思考中（思考小栏展开、实时流）→ 出正文（思考
 * 自动收成一行「已思考 X 秒 · 点开看」，正文成为主体）。收起的判定见 [AiLogCard]。
 */
@Composable
fun AiLogScreen(vm: AiLogViewModel) {
    val sessions by AiLogBus.snapshots.collectAsState()
    val app = LocalContext.current.applicationContext as? StudyApp
    val scope = rememberCoroutineScope()
    val usageSummary by (app?.database?.aiUsageDao()?.summaryFlow())
        ?.collectAsState(initial = AiUsageSummaryRow(0, 0L, 0L, 0L, 0.0))
        ?: remember { mutableStateOf(AiUsageSummaryRow(0, 0L, 0L, 0L, 0.0)) }
    val usageLogs by (app?.database?.aiUsageDao()?.recentFlow())
        ?.collectAsState(initial = emptyList())
        ?: remember { mutableStateOf(emptyList()) }

    // 活跃调用存在时每 250ms 驱动一次重组：排队时长/思考秒数/已出字数/实时速度跟着跳，
    // 老板能直观看到「在动」。全部终态后停表不再空转
    val hasActive = sessions.any { it.state == AiLogState.QUEUED || it.state == AiLogState.STREAMING }
    val nowMs = remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(hasActive) {
        while (hasActive) {
            delay(250)
            nowMs.value = System.currentTimeMillis()
        }
    }
    val running = sessions.count {
        it.state == AiLogState.QUEUED || it.state == AiLogState.STREAMING
    }
    val isPaused by produceState(false, app) {
        app?.aiPauseController?.paused?.collect { withContext(Dispatchers.Main) { value = it } }
    }
    val inFlightCount by produceState(0, app) {
        app?.aiPauseController?.inFlightCount?.collect { withContext(Dispatchers.Main) { value = it } }
    }
    val resumable by produceState<ResumableAiTask?>(null, app) {
        app?.aiPauseController?.resumableTask?.collect { withContext(Dispatchers.Main) { value = it } }
    }
    val gateLabel by produceState<String?>(null, app) {
        app?.aiGate?.label?.collect { withContext(Dispatchers.Main) { value = it } }
    }
    val hasActiveWork = running > 0 || inFlightCount > 0 || gateLabel != null
    val showPauseControl = hasActiveWork || isPaused || resumable != null
    // 所有任务池合计的此刻在途请求数：并发调小后它会短暂高于新上限，节奏卡据此解释原因
    val activeTotal by AiConcurrency.activeTotal.collectAsState()

    // 每次进页重读「请求节奏」旋钮（备份恢复可能整套换掉了设置，VM 却还活着）
    LaunchedEffect(Unit) { vm.reload() }

    // 「清零」删的是落库的累计账本，找不回来：先问一句（2026-12-13）
    var confirmClearLedger by remember { mutableStateOf(false) }
    if (confirmClearLedger) {
        AlertDialog(
            onDismissRequest = { confirmClearLedger = false },
            title = { Text("清零成本账本？") },
            text = { Text("累计的调用次数、token 和估算花费会全部删除，找不回来。每次调用各自的运行日志不受影响。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClearLedger = false
                    scope.launch { app?.database?.aiUsageDao()?.clearAll() }
                }) { Text("清零", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearLedger = false }) { Text("先不清") }
            },
        )
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = 720.dp)
                .fillMaxSize(),
            contentPadding = PaddingValues(16.dp, 16.dp, 16.dp, 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "head") {
                // 只清已结束的：正在跑的请求卡片留着，不然请求还在跑、页面上却找不到它了
                AiLogHeader(
                    running = running,
                    canClear = sessions.any { it.state.isFinished },
                    onClear = { AiLogBus.clearFinished() },
                )
            }
            if (showPauseControl) {
                item(key = "pause-control") {
                    AiPauseControlCard(
                        hasActiveWork = hasActiveWork,
                        isPaused = isPaused,
                        inFlightCount = maxOf(inFlightCount, running),
                        gateLabel = gateLabel,
                        resumableLabel = resumable?.label,
                        onPause = { app?.aiPauseController?.requestPause() },
                        onForceStop = {
                            app?.bookAnalysisRunner?.stopIfActive()
                            app?.chapterAnalysisRunner?.stopIfActive()
                            app?.roughReadRunner?.stopIfActive()
                            app?.noteRunner?.stopIfActive()
                            app?.summaryRunner?.stopIfActive()
                            app?.overviewRunner?.stopIfActive()
                            app?.aiPauseController?.clearPause(clearResumable = true)
                        },
                        onResume = { resumable?.resume?.invoke() },
                        onDismiss = { app?.aiPauseController?.clearPause(clearResumable = true) },
                    )
                }
            }
            item(key = "pacing") { RequestPacingCard(vm, activeTotal) }

            if (usageSummary.calls > 0) {
                item(key = "usage-ledger-summary") {
                    UsageLedgerCard(
                        summary = usageSummary,
                        onClear = { confirmClearLedger = true },
                    )
                }
            }

            items(sessions, key = { it.id }) { s -> AiLogCard(s, nowMs.value) }

            // 本进程还没有调用、但有历史账本：给个标题，说明这些是重启前的（内存日志不落库）
            if (sessions.isEmpty() && usageLogs.isNotEmpty()) {
                item(key = "history-head") {
                    Text(
                        "历史账本（上次启动前的记录，只有汇总没有流式内容）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                items(usageLogs.take(30), key = { "u-${it.id}" }) { row -> UsageHistoryRow(row) }
            }

            if (sessions.isEmpty() && usageSummary.calls == 0) {
                item(key = "empty") { AiLogEmptyHint() }
            }
        }
    }
}

/** 页头：标题 + 进行中计数 + 清空已结束的日志。一级页，不再有返回箭头 */
@Composable
private fun AiLogHeader(running: Int, canClear: Boolean, onClear: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f)) {
            Text("AI 运行日志", style = MaterialTheme.typography.headlineSmall)
            Text(
                if (running > 0) "正在干活：$running 路请求在跑" else "每次调用一条：思考、首字、速度、花费都在这",
                style = MaterialTheme.typography.bodySmall,
                color = if (running > 0) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onClear, enabled = canClear) {
            Icon(Icons.Filled.Delete, contentDescription = "清空已结束的日志")
        }
    }
}

/**
 * 优雅暂停控制条：点击「暂停新请求」后立刻停发任何新批次/新阶段/补跑/重试，
 * 等待当前正在流式传输的请求全部收尾保存后再进入「已暂停」态，随时可一键继续。
 */
@Composable
internal fun AiPauseControlCard(
    hasActiveWork: Boolean,
    isPaused: Boolean,
    inFlightCount: Int,
    gateLabel: String?,
    resumableLabel: String?,
    onPause: () -> Unit,
    onForceStop: () -> Unit,
    onResume: () -> Unit,
    onDismiss: () -> Unit,
) {
    val containerColor = when {
        isPaused && hasActiveWork -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f)
        isPaused -> MaterialTheme.colorScheme.surfaceContainerHigh
        else -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f)) {
                when {
                    !isPaused && hasActiveWork -> {
                        val taskName = gateLabel ?: "AI 请求"
                        Text(
                            "$taskName 运行中 · 当前 $inFlightCount 路在途",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            "点击暂停后，正在流式传输的请求会继续接收并保存，但不再发起新调用",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    isPaused && hasActiveWork -> {
                        Text(
                            "正在暂停 · 等待当前 $inFlightCount 路流式输出收尾并保存…",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                        Text(
                            "已阻止新请求与自动补跑，在途输出写完后自动停稳",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    else -> {
                        Text(
                            "已暂停 · 在途内容已全部保存",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            if (resumableLabel != null) "随时可从断点继续：$resumableLabel" else "新任务可随时启动",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            when {
                !isPaused && hasActiveWork -> {
                    FilledTonalButton(
                        onClick = onPause,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    ) {
                        Text("暂停新请求")
                    }
                }
                isPaused && hasActiveWork -> {
                    TextButton(onClick = onForceStop) {
                        Text("立即强停", color = MaterialTheme.colorScheme.error)
                    }
                }
                else -> {
                    if (resumableLabel != null) {
                        FilledTonalButton(onClick = onResume) {
                            Text("继续$resumableLabel")
                        }
                    }
                    TextButton(onClick = onDismiss) {
                        Text("关闭")
                    }
                }
            }
        }
    }
}

/**
 * 请求节奏（2026-12-12 从设置页迁入 + 四阶段跨章合批升级）：调完立刻能在下面日志看出变化。
 * 「最大并发」改动即时生效（2026-12-13）；三项合批大小只影响之后新启动的任务。
 *
 * @param inFlight 所有任务池合计的此刻在途请求数（[AiConcurrency.activeTotal]）
 */
@Composable
private fun RequestPacingCard(vm: AiLogViewModel, inFlight: Int) {
    SectionCard {
        Text("请求节奏与合批策略", style = MaterialTheme.typography.labelLarge)
        StepperRow(
            label = "最大并发",
            hint = "同时跑几路；改动即时生效：调大马上多开，调小等在途的跑完再减",
            valueText = if (vm.aiConcurrency <= 1) "1 路（全排队）" else "${vm.aiConcurrency} 路",
            canDec = vm.aiConcurrency > AiConcurrency.MIN,
            canInc = vm.aiConcurrency < AiConcurrency.MAX,
            onDec = { vm.changeAiConcurrency(vm.aiConcurrency - 1) },
            onInc = { vm.changeAiConcurrency(vm.aiConcurrency + 1) },
        )
        // 调小后的过渡窗口：在途数还没降到新上限，说清楚「为什么还有这么多路在跑」
        concurrencyNote(vm.aiConcurrency, inFlight)?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
        StepperRow(
            label = "粗读合批",
            hint = "全书分析时一次粗读几章（单批上限 180 段）",
            valueText = if (vm.roughBatch <= 1) "逐章" else "${vm.roughBatch} 章/批",
            canDec = vm.roughBatch > AiBudgets.ROUGH_BATCH_MIN,
            canInc = vm.roughBatch < AiBudgets.ROUGH_BATCH_MAX,
            onDec = { vm.changeRoughBatch(vm.roughBatch - 1) },
            onInc = { vm.changeRoughBatch(vm.roughBatch + 1) },
        )
        StepperRow(
            label = "讲解批大小",
            hint = "一次打包几段讲解（全书分析自动跨章拼批）",
            valueText = if (vm.noteBatch <= 1) "逐段" else "${vm.noteBatch} 段/批",
            canDec = vm.noteBatch > AiBudgets.NOTE_BATCH_MIN,
            canInc = vm.noteBatch < AiBudgets.NOTE_BATCH_MAX,
            onDec = { vm.changeNoteBatch(vm.noteBatch - 1) },
            onInc = { vm.changeNoteBatch(vm.noteBatch + 1) },
        )
        StepperRow(
            label = "总结合批",
            hint = "全书分析时几章合写一次总结（≤10 万字，不爆上下文）",
            valueText = if (vm.summaryBatch <= 1) "逐章" else "${vm.summaryBatch} 章/批",
            canDec = vm.summaryBatch > AiBudgets.SUMMARY_BATCH_MIN,
            canInc = vm.summaryBatch < AiBudgets.SUMMARY_BATCH_MAX,
            onDec = { vm.changeSummaryBatch(vm.summaryBatch - 1) },
            onInc = { vm.changeSummaryBatch(vm.summaryBatch + 1) },
        )
        Text(
            "按次计费下合批可大幅减少调用次数且保持同等深度；若某模型容易截断，可将对应项调小（调到 1 即退回逐段/逐章旧模式）。" +
                "最大并发改动立即生效；三项合批大小影响之后新启动的任务，正在跑的按启动时排好的批计划走完。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 并发调小后的过渡提示：在途请求比新上限多时不掐它们，等降到上限以下才恢复补位
 * （5 路调到 4 路：跑完的前 1 路不补位，之后一直保持 4 路）。
 * 只在这段窗口返回一句话，其余时候返回 null 不占位。
 */
internal fun concurrencyNote(limit: Int, inFlight: Int): String? {
    val extra = inFlight - limit
    if (extra <= 0) return null
    return "已调小：在途 $inFlight 路照常跑完、不打断；跑完的前 $extra 路不补位，之后保持 $limit 路"
}

/** 一行步进器：左侧标签+一句说明，右侧 − N + */
@Composable
private fun StepperRow(
    label: String,
    hint: String,
    valueText: String,
    canDec: Boolean,
    canInc: Boolean,
    onDec: () -> Unit,
    onInc: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(
                hint,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(
                onClick = onDec,
                enabled = canDec,
                modifier = Modifier.size(34.dp),
                contentPadding = PaddingValues(0.dp),
            ) { Text("−") }
            Text(
                valueText,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(horizontal = 10.dp),
            )
            OutlinedButton(
                onClick = onInc,
                enabled = canInc,
                modifier = Modifier.size(34.dp),
                contentPadding = PaddingValues(0.dp),
            ) { Text("+") }
        }
    }
}

/**
 * 单次调用卡片。
 *
 * 视觉分三档：进行中（primaryContainer 底 + 左侧竖色条）一眼就能在列表里挑出来；
 * 失败/系统提示条（errorContainer 底 + 红条）；已完成（安静的中性底）。
 *
 * 思考的显隐规则（2026-12-12 老板诉求「思考放小栏、思考完自动收起只留正文」）：
 * - 还在思考（有思考但正文一个字都还没出、且请求未终结）→ 小栏默认展开，实时跟着流；
 * - 一旦出正文或落终态 → 自动收起成一行「已思考 X 秒 · 点开看」；
 * - 老板手动点过后以手动为准（[thinkOverride]），不会因为状态推进又被强行弹开。
 */
@Composable
internal fun AiLogCard(s: AiLogSession, nowMs: Long) {
    var bodyExpanded by remember(s.id) { mutableStateOf(false) }
    var thinkOverride by remember(s.id) { mutableStateOf<Boolean?>(null) }

    val active = s.state == AiLogState.QUEUED || s.state == AiLogState.STREAMING
    val streaming = s.state == AiLogState.STREAMING
    val failed = s.state == AiLogState.ERROR
    val isTruncated = s.chars > AiLogBus.TEXT_TAIL_MAX && s.text.startsWith("…")
    val omittedChars = if (isTruncated) (s.chars - AiLogBus.TEXT_TAIL_MAX).coerceAtLeast(0) else 0
    val thinkingActive = s.thinkFirstMs != null && s.firstDeltaMs == null && active
    val thinkExpanded = thinkOverride ?: thinkingActive
    val thinkMs = s.thinkFirstMs?.let { start ->
        if (thinkingActive) nowMs - start else ((s.firstDeltaMs ?: s.endMs ?: nowMs) - start)
    } ?: 0L

    val cardColor = when {
        s.isNotice -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
        active -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.38f)
        failed -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.30f)
        else -> MaterialTheme.colorScheme.surfaceContainer
    }
    val barColor = when {
        s.isNotice || failed -> MaterialTheme.colorScheme.error
        active -> MaterialTheme.colorScheme.primary
        else -> Color.Transparent
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = cardColor,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { bodyExpanded = !bodyExpanded },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (barColor == Color.Transparent) Modifier
                    else Modifier.drawBehind {
                        drawRect(color = barColor, size = Size(3.dp.toPx(), size.height))
                    },
                )
                .padding(start = 15.dp, top = 12.dp, end = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    s.source,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                StateBadge(s.state, notice = s.isNotice)
            }

            Text(
                if (s.model.isBlank()) timeLabel(s.startMs) else "${s.model} · ${timeLabel(s.startMs)}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            Text(
                timingLine(s, nowMs),
                style = MaterialTheme.typography.bodySmall,
                color = if (failed && !s.isNotice) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            volumeLine(s)?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // 思考小栏：思考中实时流，出正文后自动收起成一行（点开可回看）
            if (s.thinkFirstMs != null) {
                ThinkingPanel(
                    thinking = s.thinking,
                    active = thinkingActive,
                    thinkMs = thinkMs,
                    expanded = thinkExpanded,
                    onToggle = { thinkOverride = !thinkExpanded },
                )
            }

            if (s.text.isNotEmpty()) {
                if (isTruncated && bodyExpanded) {
                    Text(
                        "日志仅保留末尾 ${AiLogBus.TEXT_TAIL_MAX} 字（前面 $omittedChars 字已省略显示，实际输出完整未丢失）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                StreamingBody(
                    text = s.text,
                    streaming = streaming,
                    expanded = bodyExpanded,
                )
            } else if (active && !thinkingActive) {
                // 既没思考也没正文：首字还没到，给个明确的「在等」而不是留白
                Text(
                    "等首字…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (!bodyExpanded && s.text.length >= BODY_PREVIEW_CHARS) {
                Text(
                    if (isTruncated) "点开看已保留内容（末尾 ${AiLogBus.TEXT_TAIL_MAX} 字）" else "点开看全文",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

/** 正文：流式中末尾挂一个呼吸光标，未展开时 6 行截断 */
@Composable
private fun StreamingBody(text: String, streaming: Boolean, expanded: Boolean) {
    val cursorAlpha = if (streaming) {
        val transition = rememberInfiniteTransition(label = "cursor")
        transition.animateFloat(
            initialValue = 0.15f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(620), RepeatMode.Reverse),
            label = "cursor-alpha",
        ).value
    } else {
        0f
    }
    val displayText = if (expanded || text.length <= BODY_COLLAPSED_SLICE) text else text.take(BODY_COLLAPSED_SLICE)
    val primary = MaterialTheme.colorScheme.primary
    val body = remember(displayText, streaming, cursorAlpha, primary) {
        buildAnnotatedString {
            append(displayText)
            if (streaming) {
                withStyle(SpanStyle(color = primary.copy(alpha = cursorAlpha))) { append("▌") }
            }
        }
    }
    Text(
        body,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurface,
        lineHeight = 22.sp,
        maxLines = if (expanded) Int.MAX_VALUE else BODY_PREVIEW_LINES,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(top = 2.dp),
    )
}

/**
 * 思考小栏（2026-12-12）：日志面板语境的紧凑版。交互与讲解卡的 `ThinkingFoldBlock`
 * 一致（思考中展开 / 完了自动收起 / 点开回看），但刻意不复用那个组件——它挂着聊天
 * 口吻与流式气泡的排版，且被讲解卡回归测试盯着，不该为日志页改动它。
 */
@Composable
internal fun ThinkingPanel(
    thinking: String,
    active: Boolean,
    thinkMs: Long,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.55f),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle),
    ) {
        Column(Modifier.padding(horizontal = 11.dp, vertical = 8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                if (active) PulsingDot()
                Text(
                    if (active) "搭子正在想… ${AiLogBus.fmtSec(thinkMs / 1000.0)}"
                    else "已思考 ${AiLogBus.fmtSec(thinkMs / 1000.0)} · ${if (expanded) "收起" else "点开看"}",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (active) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = if (expanded) "收起思考过程" else "展开思考过程",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
            AnimatedVisibility(visible = expanded) {
                Text(
                    if (thinking.isBlank()) "（模型还没吐出思考内容）" else thinking,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 18.sp,
                    maxLines = THINKING_PREVIEW_LINES,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 5.dp),
                )
            }
        }
    }
}

/** 思考中的呼吸圆点：比静态色块更能说明「它真的在动」 */
@Composable
private fun PulsingDot() {
    val transition = rememberInfiniteTransition(label = "think-dot")
    val alpha = transition.animateFloat(
        initialValue = 0.25f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "think-dot-alpha",
    ).value
    Box(
        Modifier
            .size(7.dp)
            .background(MaterialTheme.colorScheme.primary.copy(alpha = alpha), CircleShape),
    )
}

@Composable
private fun StateBadge(state: AiLogState, notice: Boolean = false) {
    val (label, color) = when (state) {
        AiLogState.QUEUED -> "已提交" to MaterialTheme.colorScheme.tertiary
        AiLogState.STREAMING -> "输出中" to MaterialTheme.colorScheme.primary
        AiLogState.DONE -> "完成" to MaterialTheme.colorScheme.primary
        AiLogState.ERROR -> (if (notice) "已停止" else "失败") to MaterialTheme.colorScheme.error
        AiLogState.CANCELLED -> "已取消" to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(shape = RoundedCornerShape(6.dp), color = color.copy(alpha = 0.12f)) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

/** 计时行：按状态给不同口径——排队看等待，思考看思考秒数，流式看首字/速度，终态看汇总 */
internal fun timingLine(s: AiLogSession, nowMs: Long): String = when (s.state) {
    AiLogState.QUEUED ->
        "已提交，等待发出 ${AiLogBus.fmtSec((nowMs - s.startMs) / 1000.0)}"
    AiLogState.STREAMING -> {
        val parts = mutableListOf<String>()
        val first = s.firstDeltaMs
        if (first == null) {
            if (s.thinkFirstMs != null) {
                // 推理模型思考流出中：思考时长跳动，正文首字前的等待不再是黑盒
                parts.add("思考中 ${AiLogBus.fmtSec((nowMs - (s.thinkFirstMs ?: nowMs)) / 1000.0)}")
            } else {
                parts.add("已发出，等首字… ${AiLogBus.fmtSec((nowMs - (s.connectMs ?: s.startMs)) / 1000.0)}")
            }
        } else {
            s.thinkFirstMs?.let { t -> parts.add("思考 ${AiLogBus.fmtSec((first - t) / 1000.0)}") }
            parts.add("首字 ${AiLogBus.fmtSec((first - (s.connectMs ?: s.startMs)) / 1000.0)}")
            val span = nowMs - first
            if (span > 300) parts.add(AiLogBus.fmtSpeed(s.chars, span))
        }
        s.connectMs?.let { q -> if (q - s.startMs >= 500) parts.add("排队 ${AiLogBus.fmtSec((q - s.startMs) / 1000.0)}") }
        parts.joinToString(" · ")
    }
    AiLogState.DONE -> {
        val parts = mutableListOf<String>()
        s.thinkFirstMs?.let { t ->
            // 思考时长=思考首段→正文首字（思考吃满预算无正文时→结束时刻）
            parts.add("思考 ${AiLogBus.fmtSec(((s.firstDeltaMs ?: s.endMs ?: 0L) - t) / 1000.0)}")
        }
        s.firstDeltaMs?.let { first ->
            parts.add("首字 ${AiLogBus.fmtSec((first - (s.connectMs ?: s.startMs)) / 1000.0)}")
            s.endMs?.let { end ->
                val span = end - first
                if (span > 0) parts.add(AiLogBus.fmtSpeed(s.chars, span))
            }
        }
        s.endMs?.let { end -> parts.add("用时 ${AiLogBus.fmtSec((end - s.startMs) / 1000.0)}") }
        parts.joinToString(" · ")
    }
    // 提示条不是一次失败：正文直接给出「为什么停、该怎么做」，不加「失败：」前缀
    AiLogState.ERROR -> if (s.isNotice) s.error ?: "已停止" else "失败：${s.error ?: "未知错误"}"
    AiLogState.CANCELLED -> "已取消（已出 ${s.chars} 字）"
}

/** 体量行：字数 + token + 花费。没有任何数据时返回 null 不占位 */
internal fun volumeLine(s: AiLogSession): String? {
    val parts = mutableListOf<String>()
    if (s.chars > 0) parts.add("共 ${s.chars} 字")
    if (s.totalTokens > 0) {
        parts.add("${s.totalTokens} tok（入${s.promptTokens}/出${s.completionTokens}）")
    }
    if (s.costCny > 0.0) parts.add("¥${"%.4f".format(s.costCny)}")
    return if (parts.isEmpty()) null else parts.joinToString(" · ")
}

@Composable
private fun UsageLedgerCard(
    summary: AiUsageSummaryRow,
    onClear: () -> Unit,
) {
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Token 与成本账本", style = MaterialTheme.typography.labelLarge)
                Text(
                    "已记录 ${summary.calls} 次 · 总 ${summary.totalTokens} tok（入 ${summary.promptTokens} / 出 ${summary.completionTokens}）" +
                        " · 估算 ¥${"%.4f".format(summary.totalCostCny)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(onClick = onClear) { Text("清零") }
        }
    }
}

/** 历史账本单行（本进程内存日志没有、但数据库里有记录的调用汇总） */
@Composable
private fun UsageHistoryRow(row: com.studyfriend.app.data.db.AiUsageEntity) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    row.source,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    row.model,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val costText = if (row.costCny > 0.0) " · ¥${"%.4f".format(row.costCny)}" else ""
            Text(
                "${row.totalTokens} tok$costText",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 空态：内联在页面里（不整页覆盖），保证并发旋钮随时能调 */
@Composable
private fun AiLogEmptyHint() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            Icons.Filled.Refresh,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(30.dp),
        )
        Spacer(Modifier.height(8.dp))
        Text("还没有 AI 调用记录", style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(4.dp))
        Text(
            "粗读、讲解、随手问、总结等触发后，这里会实时显示每次调用的思考、首字速度、正文与花费",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/** 正文折叠预览行数：够看清在讲什么，又不至于把一条长输出铺满整个屏幕 */
internal const val BODY_PREVIEW_LINES = 6

/** 折叠状态下送入排版的最大字符切片，避免 24K 字长文在未展开时每帧重排卡顿 */
internal const val BODY_COLLAPSED_SLICE = 800

/** 折叠状态下超过这个字数才给「点开看全文」提示（短输出提示是噪音） */
internal const val BODY_PREVIEW_CHARS = 120

/** 思考小栏展开时的行数上限（思考都可能很长，日志场景不需要全文） */
internal const val THINKING_PREVIEW_LINES = 12

private fun timeLabel(startMs: Long): String =
    java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(startMs))
