package com.studyfriend.app.ui.screens

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.DoubtWithBookRow
import com.studyfriend.app.data.db.DueItem
import com.studyfriend.app.data.study.DAY_MS
import com.studyfriend.app.data.study.DoubtBatchAssistant
import com.studyfriend.app.data.study.Fsrs
import com.studyfriend.app.data.study.QuizQuestion
import com.studyfriend.app.data.study.ReviewVerdict
import com.studyfriend.app.data.study.TermBookGroup
import com.studyfriend.app.data.study.aggregateVerdict
import com.studyfriend.app.data.study.DedupedTerm
import com.studyfriend.app.data.study.nextStreakMilestone
import com.studyfriend.app.data.study.streakMilestoneHit
import com.studyfriend.app.ui.components.DoubtBatchDialog
import com.studyfriend.app.ui.components.SegmentedTabs
import com.studyfriend.app.ui.theme.AdaptiveDimens
import com.studyfriend.app.ui.theme.LocalWindowWidthSizeClass
import com.studyfriend.app.ui.theme.ReadableWidthBox

/**
 * 复习中心（M6 计划 §3.1 + 学习闭环轮 + 第 2 期 ViewModel 解耦与宽屏双栏）：
 * - 窄屏/中等屏：单一 LazyColumn，保持与既有测试/单手滚动一致；
 * - 宽屏（≥840dp）：左栏统计卡+热力图、右栏分段页签与复习/错题/术语流。
 */
@Composable
fun ReviewScreen(
    onContinueRead: (chapterId: Long) -> Unit = {},
    onOpenPara: (chapterId: Long, paraId: Long) -> Unit = { ch, _ -> onContinueRead(ch) },
    onCompareTerm: (term: String) -> Unit = {},
) {
    val app = LocalContext.current.applicationContext as StudyApp
    val vm: ReviewViewModel = viewModel(factory = ReviewViewModel.factory(app))
    // 页面状态跟着底部 tab 一直活着：每次重新进 composition（切回 tab / 从阅读页返回）
    // 都让 ViewModel 对一次「换天没有、读完书回来没有」，再决定刷新哪些数据
    LaunchedEffect(Unit) { vm.onEnter() }
    val isExpanded = LocalWindowWidthSizeClass.current.isExpanded
    val termContext = LocalContext.current

    vm.session?.let { s ->
        ReviewSessionPane(
            session = s,
            onDone = { adv -> vm.completeDueSession(adv) },
            onCancel = { vm.cancelDueSession() },
        )
        return
    }
    vm.wrongSession?.let { s ->
        WrongSessionPane(
            session = s,
            onAnswer = { row, answer, verdict -> vm.submitWrongAnswer(row, answer, verdict) },
            onDone = { vm.finishWrongRetest() },
        )
        return
    }

    val renderTabItems: LazyListScope.() -> Unit = {
        when (vm.tab) {
            0 -> duePaneItems(
                sorted = vm.sortedDue,
                now = vm.now,
                sortMode = vm.sortMode,
                onSortModeChange = { vm.updateSortMode(it) },
                contBookChapter = vm.contBookChapter,
                onContinueRead = onContinueRead,
                onStart = { vm.startDueSession(it) },
            )
            1 -> wrongBookPaneItems(
                rows = vm.wrongRows,
                expandedKey = vm.wrongExpandedKey,
                onToggleExpand = { vm.toggleWrongExpand(it) },
                onRetest = { vm.startWrongRetest(it) },
            )
            2 -> termsPaneItems(
                data = vm.termsData,
                expandedChapter = vm.expandedTermChapter,
                onToggleChapter = { vm.toggleTermChapter(it) },
                onScheduleBookTerms = { g, deduped ->
                    vm.scheduleBookTerms(g, deduped) { count ->
                        android.widget.Toast.makeText(
                            termContext, "已加入 $count 个术语（重复的自动跳过）",
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
                onCompareTerm = onCompareTerm,
            )
            else -> doubtPaneItems(
                rows = vm.doubts,
                onOpenDoubt = { row -> onOpenPara(row.chapterId, row.paraId) },
                onResolveDoubt = { id, resolved -> vm.resolveDoubt(id, resolved) },
                onOpenBatch = { vm.openDoubtBatch() },
            )
        }
    }

    if (vm.showDoubtBatch) {
        val batchItems = vm.doubts.orEmpty()
            .filter { !it.resolved }
            .map { d ->
                DoubtBatchAssistant.DoubtItem(
                    id = d.id,
                    bookTitle = d.bookTitle,
                    chapterTitle = d.chapterTitle,
                    quote = d.quote,
                    question = d.text,
                )
            }
        DoubtBatchDialog(
            items = batchItems,
            onDismiss = { vm.dismissDoubtBatch() },
        )
    }

    if (isExpanded) {
        Row(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column(
                modifier = Modifier
                    .width(340.dp)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 12.dp)
                    .testTag("review_left_summary"),
            ) {
                ReadingStatsCard(vm.stats, vm.goalMinutes)
                if (vm.canUndo) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = {
                            vm.undoLastReview {
                                android.widget.Toast.makeText(
                                    app, "已撤销上次评分", android.widget.Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }) { Text("撤销上次评分") }
                    }
                }
                HeatMapCard(summary = vm.stats, goalMinutes = vm.goalMinutes)
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(top = 12.dp)
                    .testTag("review_right_content"),
            ) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Box(Modifier.widthIn(max = 480.dp)) {
                        ReviewTabs(selected = vm.tab, onSelect = { vm.selectTab(it) })
                    }
                }
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    content = renderTabItems,
                )
            }
        }
    } else {
        // 窄屏/中等屏严格保留单一 LazyColumn，确保顺滑单轴滚动与测试树不变量
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            item(key = "stats_card") { ReadingStatsCard(vm.stats, vm.goalMinutes) }
            if (vm.canUndo) {
                item(key = "undo_row") {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = {
                            vm.undoLastReview {
                                android.widget.Toast.makeText(
                                    app, "已撤销上次评分", android.widget.Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }) { Text("撤销上次评分") }
                    }
                }
            }
            item(key = "heatmap_card") { HeatMapCard(summary = vm.stats, goalMinutes = vm.goalMinutes) }
            item(key = "review_tabs") { ReviewTabs(selected = vm.tab, onSelect = { vm.selectTab(it) }) }
            renderTabItems()
        }
    }
}

/** 统计卡数据（体验增量轮）：minutesByDay 一次查出后内存汇总；P1-⑤ byDay 供热力图复用 */
internal data class ReadingSummary(
    val todayMinutes: Int,
    val streakDays: Int,
    val totalMinutes: Int,
    val byDay: List<com.studyfriend.app.data.db.DayMinutes> = emptyList(),
    val recallCount: Int = 0,
    val recallAvgScore: Int? = null,
    val quizTotal: Int = 0,
    val quizCorrect: Int = 0,
    val unresolvedDoubts: Int = 0,
)

internal const val DEFAULT_GOAL_MINUTES = 30

/** 时长展示：< 60 分钟显示「x 分钟」，满一小时起显示「x.x 小时」（0.1 小时这种读不懂的数不出现） */
private fun formatMinutes(minutes: Int): String = when {
    minutes >= 60 -> "%.1f 小时".format(minutes / 60f)
    else -> "$minutes 分钟"
}

/** 阅读统计卡（2026-11-15 UI 打磨轮 + P1-⑤）：一张卡三格，今日格带每日目标进度环 */
@Composable
private fun ReadingStatsCard(stats: ReadingSummary?, goalMinutes: Int) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(vertical = 14.dp)) {
            // 今日格：目标进度环 + 时长（达成目标后环满圈）
            Row(
                Modifier.weight(1.2f),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ProgressRing(
                    progress = ((stats?.todayMinutes ?: 0).toFloat() / goalMinutes).coerceIn(0f, 1f),
                    goalMet = (stats?.todayMinutes ?: 0) >= goalMinutes,
                )
                Spacer(Modifier.width(8.dp))
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        formatMinutes(stats?.todayMinutes ?: 0),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        "目标 $goalMinutes 分",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            StatCell(
                label = if (streakMilestoneHit(stats?.streakDays ?: 0) != null)
                    "连续 · 已达成" else "连续",
                value = "${stats?.streakDays ?: 0} 天",
                emphasized = streakMilestoneHit(stats?.streakDays ?: 0) != null,
                modifier = Modifier.weight(1f),
            )
            StatCell(
                label = "累计",
                value = formatMinutes(stats?.totalMinutes ?: 0),
                modifier = Modifier.weight(1f),
            )
        }
        if (stats != null && (stats.recallCount > 0 || stats.quizTotal > 0 || stats.unresolvedDoubts > 0)) {
            val parts = buildList {
                if (stats.recallCount > 0) {
                    val avgText = stats.recallAvgScore?.let { "均分 $it" } ?: "已判卷"
                    add("复述 ${stats.recallCount} 次（$avgText）")
                }
                if (stats.quizTotal > 0) {
                    val pct = (stats.quizCorrect * 100) / stats.quizTotal
                    add("自测正确率 $pct%（${stats.quizCorrect}/${stats.quizTotal}）")
                }
                if (stats.unresolvedDoubts > 0) {
                    add("待解存疑 ${stats.unresolvedDoubts} 条")
                }
            }
            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
            Text(
                parts.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
        }
    }
}

/** 每日目标进度环（P1-⑤）：38dp 圆环，达成后满圈琥珀/鼠尾草强调色 + 中心对勾 */
@Composable
private fun ProgressRing(progress: Float, goalMet: Boolean) {
    val track = MaterialTheme.colorScheme.surfaceVariant
    val doneColor = MaterialTheme.colorScheme.secondary
    val arcColor = if (goalMet) doneColor else MaterialTheme.colorScheme.primary
    Box(contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(38.dp)) {
            val stroke = 4.dp.toPx()
            val inset = stroke / 2
            drawArc(
                color = track,
                startAngle = 0f, sweepAngle = 360f, useCenter = false,
                style = Stroke(width = stroke),
                topLeft = Offset(inset, inset),
                size = Size(size.width - stroke, size.height - stroke),
            )
            if (progress > 0f) {
                drawArc(
                    color = arcColor,
                    startAngle = -90f, sweepAngle = 360f * progress, useCenter = false,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - stroke, size.height - stroke),
                )
            }
        }
        if (goalMet) {
            Text("✓", style = MaterialTheme.typography.labelMedium, color = doneColor)
        }
    }
}

/** 热力图卡（P1-⑤，koreader/AnkiDroid 格子风）：近 17 周每日阅读分钟，Canvas 自绘格子矩阵。
 *  色阶按「当日分钟 ÷ 每日目标」分四档；点格子显示当日数据；副标题提示距下一里程碑天数。 */
@Composable
private fun HeatMapCard(summary: ReadingSummary?, goalMinutes: Int) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            var selectedInfo by remember { mutableStateOf<String?>(null) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("近 17 周", style = MaterialTheme.typography.titleSmall)
                    val streak = summary?.streakDays ?: 0
                    val next = nextStreakMilestone(streak)
                    Text(
                        selectedInfo
                            ?: next?.let { "连续 $streak 天 · 距 ${it} 天里程碑还差 ${it - streak} 天" }
                            ?: "连续 $streak 天，坚持得漂亮",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // 图例：少 → 多
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("少", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    listOf(0f, 0.35f, 0.65f, 1f).forEach { a ->
                        Box(
                            Modifier
                                .padding(horizontal = 2.dp)
                                .size(10.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(
                                    if (a == 0f) MaterialTheme.colorScheme.surfaceVariant
                                    else MaterialTheme.colorScheme.primary.copy(alpha = a),
                                ),
                        )
                    }
                    Text("多", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(8.dp))
            val emptyColor = MaterialTheme.colorScheme.surfaceVariant
            val primary = MaterialTheme.colorScheme.primary
            ReadingHeatMap(
                byDay = summary?.byDay.orEmpty(),
                goalMinutes = goalMinutes,
                emptyColor = emptyColor,
                lowColor = primary.copy(alpha = 0.30f),
                midColor = primary.copy(alpha = 0.62f),
                highColor = primary,
                onPickDay = { info -> selectedInfo = info },
            )
        }
    }
}

/** 格子矩阵：列=周（周一顶行），近 17 周含本周；自适应格子宽，支持点按看当日详情 */
@Composable
private fun ReadingHeatMap(
    byDay: List<com.studyfriend.app.data.db.DayMinutes>,
    goalMinutes: Int,
    emptyColor: Color,
    lowColor: Color,
    midColor: Color,
    highColor: Color,
    onPickDay: (String) -> Unit,
) {
    val gap = 3.dp
    val weeks = 17
    val minutesMap = remember(byDay) { byDay.associate { it.day to it.minutes } }
    // 本周周一（中国习惯周一为一周之首），列 0 = 16 周前的周一
    val today = remember { java.time.LocalDate.now() }
    val mondayThisWeek = remember(today) { today.minusDays((today.dayOfWeek.value - 1).toLong()) }
    val gridStart = remember(mondayThisWeek) { mondayThisWeek.minusWeeks((weeks - 1).toLong()) }
    val density = LocalDensity.current
    val dayOf = { col: Int, row: Int -> gridStart.plusWeeks(col.toLong()).plusDays(row.toLong()) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cell = remember(maxWidth) {
            ((maxWidth - gap * (weeks - 1)) / weeks).coerceIn(8.dp, 16.dp)
        }
        val totalW = cell * weeks + gap * (weeks - 1)
        val totalH = cell * 7 + gap * 6
        val latestOnPick by rememberUpdatedState(onPickDay)
        val cellStepPx = with(density) { (cell + gap).toPx() }
        Canvas(
            Modifier
                .size(width = totalW, height = totalH)
                .pointerInput(gridStart, minutesMap, cellStepPx) {
                    detectTapGestures { offset ->
                        val col = (offset.x / cellStepPx).toInt()
                        val row = (offset.y / cellStepPx).toInt()
                        if (col in 0 until weeks && row in 0..6) {
                            val d = dayOf(col, row)
                            if (!d.isAfter(today)) {
                                val m = minutesMap[d.toString()] ?: 0
                                latestOnPick("$d · 阅读 $m 分钟")
                            }
                        }
                    }
                },
        ) {
            val side = cell.toPx()
            for (col in 0 until weeks) {
                for (row in 0..6) {
                    val d = dayOf(col, row)
                    if (d.isAfter(today)) continue
                    val m = minutesMap[d.toString()] ?: 0
                    val color = when {
                        m == 0 -> emptyColor
                        m < goalMinutes / 2 -> lowColor
                        m < goalMinutes -> midColor
                        else -> highColor
                    }
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(col * cellStepPx, row * cellStepPx),
                        size = Size(side, side),
                        cornerRadius = CornerRadius(side * 0.2f),
                    )
                }
            }
        }
    }
}

@Composable
private fun StatCell(label: String, value: String, emphasized: Boolean = false, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            value,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = if (emphasized) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        )
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 四 Tab 胶囊分段：统一走共享 SegmentedTabs 组件 */
@Composable
private fun ReviewTabs(selected: Int, onSelect: (Int) -> Unit) {
    SegmentedTabs(
        titles = listOf("今日复习", "错题本", "术语", "存疑"),
        selectedIndex = selected,
        onSelect = onSelect,
    )
}

/** 评估会话：到期行 + 进页时固化的题目快照（空列表 = 无题退化单问） */
internal data class ReviewSession(val due: DueItem, val questions: List<QuizQuestion>)

// ---------- Tab 0：今日复习 ----------

private fun LazyListScope.duePaneItems(
    sorted: List<DueItem>,
    now: Long,
    sortMode: String,
    onSortModeChange: (String) -> Unit,
    contBookChapter: Pair<com.studyfriend.app.data.db.BookEntity, com.studyfriend.app.data.db.ChapterEntity>?,
    onContinueRead: (chapterId: Long) -> Unit,
    onStart: (DueItem) -> Unit,
) {
    if (sorted.isEmpty()) {
        item(key = "due_empty") {
            EmptyState(
                title = "今天没有要复习的",
                subtitle = "读完一章后，这里会帮你安排复习",
                icon = Icons.Filled.Refresh,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp, bottom = 8.dp),
            )
        }
        contBookChapter?.let { (book, ch) ->
            item(key = "due_continue") {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { onContinueRead(ch.id) },
                    ) {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                            Text(
                                "继续读",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "《${book.title}》· ${ch.title}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        return
    }
    item(key = "sort_row") {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "排序",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            listOf(
                "risk" to "最快要忘",
                "due" to "到期序",
                "random" to "随机",
            ).forEach { (mode, label) ->
                val sel = sortMode == mode
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(
                            if (sel) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                        )
                        .clickable { onSortModeChange(mode) }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (sel) MaterialTheme.colorScheme.onSecondaryContainer
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
    items(sorted, key = { it.item.id }) { d ->
        val overdueDays = ((now - d.item.dueAt) / DAY_MS).toInt()
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 5.dp)
                .clickable { onStart(d) },
        ) {
            Row(
                Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(d.item.title, style = MaterialTheme.typography.titleSmall)
                    Text(
                        when (d.item.itemType) {
                            DbValues.ITEM_TERM -> "术语卡 · ${d.bookTitle}"
                            DbValues.ITEM_WRONG -> "错题巩固 · ${d.bookTitle}"
                            else -> d.bookTitle
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val overdue = overdueDays > 0
                Text(
                    if (overdue) "逾期 $overdueDays 天" else "今天到期",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (overdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .background(
                            (if (overdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                                .copy(alpha = 0.10f),
                            RoundedCornerShape(999.dp),
                        )
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
        }
    }
}

// ---------- 章内评估流（计划 §2.2） ----------

/**
 * 3D 翻卡（2026-11-22 实景体验轮第九波，AnkiDroid 复习动画 + FlashcardCompose MIT 参考思路）：
 * rotationY 0→180°，过 90° 换面（背面自身再转 180° 校正镜像，读起来是正字）；
 * 答案面延迟 180ms 渐显（翻转前半程不露内容，「答案渐显」的低配实现——纯 alpha 免 blur）。
 * 卡底走阅读主题包卡色（复习页无阅读主题上下文，恒走 MaterialTheme 卡底）。
 */
@Composable
internal fun FlipCard(
    flipped: Boolean,
    onFlip: () -> Unit,
    modifier: Modifier = Modifier,
    front: @Composable () -> Unit,
    back: @Composable () -> Unit,
) {
    val rotation = animateFloatAsState(
        targetValue = if (flipped) 180f else 0f,
        animationSpec = tween(durationMillis = 420, easing = FastOutSlowInEasing),
        label = "flipRotation",
    )
    val backAlpha = animateFloatAsState(
        targetValue = if (flipped) 1f else 0f,
        animationSpec = tween(durationMillis = 320, delayMillis = 180),
        label = "flipBackAlpha",
    )
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 190.dp)
            .clickable(onClickLabel = "翻面看答案") { onFlip() },
    ) {
        Box(
            Modifier.graphicsLayer {
                rotationY = rotation.value
                cameraDistance = 16 * density
            },
            contentAlignment = Alignment.Center,
        ) {
            if (rotation.value <= 90f) {
                front()
            } else {
                // 背面：自身转 180° 校正容器镜像；alpha 渐显防翻面前半程露答案
                Box(Modifier.graphicsLayer { rotationY = 180f; alpha = backAlpha.value }) { back() }
            }
        }
    }
}

@Composable
private fun ReviewSessionPane(
    session: ReviewSession,
    onDone: (Fsrs.FsrsAdvance) -> Unit,
    onCancel: () -> Unit,
) {
    val qs = session.questions
    var idx by remember { mutableIntStateOf(0) }
    var revealed by remember { mutableStateOf(false) }
    var verdicts by remember { mutableStateOf(listOf<ReviewVerdict>()) }
    // P0-① 按钮预写间隔：进会话时按当前卡模拟四档各一次（fuzz 已关，预写=实际排期）
    val previews = remember(session.due.item) { Fsrs.previewDays(session.due.item, System.currentTimeMillis()) }

    fun selfAssess(v: ReviewVerdict) {
        val next = verdicts + v
        if (qs.isEmpty() || idx + 1 >= qs.size) {
            // 章级聚合一次推进：单按钮场景聚合值即该值；P0-① FSRS 按聚合档评分排出下次间隔
            onDone(Fsrs.review(session.due.item, aggregateVerdict(next), System.currentTimeMillis()))
        } else {
            verdicts = next
            idx += 1
            revealed = false
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = AdaptiveDimens.MaxReadingWidth)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = onCancel) { Text("返回列表") }
            if (qs.isNotEmpty()) {
                Text(
                    "第 ${idx + 1}/${qs.size} 题",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(session.due.item.title, style = MaterialTheme.typography.titleMedium)

        if (qs.isEmpty()) {
            Text("这一章的内容还记得多少？", style = MaterialTheme.typography.titleLarge)
        } else {
            // 术语/自测卡翻面（第九波实景轮，AnkiDroid 复习动画思路）：问题面→点卡 3D 翻转→
            // 答案面渐显。评分按钮常驻下方（不翻面直接评分也不拦，老行为不变）
            val q = qs[idx]
            FlipCard(
                flipped = revealed,
                onFlip = { revealed = true },
                front = {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 24.dp),
                    ) {
                        Text("问题", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(10.dp))
                        Text(q.q, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                        Spacer(Modifier.height(14.dp))
                        Text(
                            "点卡片看答案",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                back = {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 24.dp),
                    ) {
                        Text("参考答案", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(10.dp))
                        Text(q.a, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
                        if (q.explain.isNotBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                q.explain,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                },
            )
        }
        VerdictButtons(previews, ::selfAssess)
        }
    }
}

/** 四档评分按钮（P0-①）：按钮上预写下次间隔（AnkiDroid 思路——评分前知道后果），记得为主按钮 */
@Composable
private fun VerdictButtons(
    previews: Map<ReviewVerdict, Int>,
    onVerdict: (ReviewVerdict) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        VerdictButton("忘了", previews[ReviewVerdict.FORGOT], false, Modifier.weight(1f)) { onVerdict(ReviewVerdict.FORGOT) }
        VerdictButton("模糊", previews[ReviewVerdict.FUZZY], false, Modifier.weight(1f)) { onVerdict(ReviewVerdict.FUZZY) }
        VerdictButton("记得", previews[ReviewVerdict.REMEMBER], true, Modifier.weight(1f)) { onVerdict(ReviewVerdict.REMEMBER) }
        VerdictButton("太简单", previews[ReviewVerdict.EASY], false, Modifier.weight(1f)) { onVerdict(ReviewVerdict.EASY) }
    }
}

@Composable
private fun VerdictButton(
    label: String,
    days: Int?,
    filled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val content: @Composable () -> Unit = {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            Text(
                if (days != null) "约 $days 天" else "",
                style = MaterialTheme.typography.labelSmall,
                color = if (filled) {
                    MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.8f)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
            )
        }
    }
    val padding = PaddingValues(horizontal = 4.dp, vertical = 10.dp)
    if (filled) {
        Button(onClick = onClick, modifier = modifier, contentPadding = padding) { content() }
    } else {
        OutlinedButton(onClick = onClick, modifier = modifier, contentPadding = padding) { content() }
    }
}

// ---------- Tab 1：错题本（M5 契约 #1 + 学习闭环轮重测） ----------

/** 错题行展示数据：题干从该章资产 quizJson 按 qIndex 回查；资产缺失 missing=true（计划 §2.3 文案） */
internal data class WrongRow(
    val bookId: Long,
    val bookTitle: String,
    val chapterTitle: String,
    val chapterId: Long,
    val qIndex: Int,
    val source: String,
    val question: String,
    val correctAnswer: String,
    val explain: String,
    val myAnswer: String,
    val feedback: String?,
    val missing: Boolean,
)

/** 错题重测会话（学习闭环轮）：整书的可重测错题（missing 行剔除） */
internal data class WrongSession(val bookTitle: String, val rows: List<WrongRow>)

private fun LazyListScope.wrongBookPaneItems(
    rows: List<WrongRow>?,
    expandedKey: String?,
    onToggleExpand: (String) -> Unit,
    onRetest: (List<WrongRow>) -> Unit,
) {
    when {
        rows == null -> item(key = "wrong_loading") {
            Box(
                Modifier.fillMaxWidth().padding(vertical = 48.dp),
                contentAlignment = Alignment.Center,
            ) { CircularProgressIndicator() }
        }
        rows.isEmpty() -> item(key = "wrong_empty") {
            EmptyState(
                title = "错题本是空的",
                subtitle = "自测答错的题会出现在这里，方便考前翻看",
                icon = Icons.Filled.Warning,
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 16.dp),
            )
        }
        else -> {
            rows.groupBy { it.bookId }.forEach { (bookId, rs) ->
                val book = rs.first().bookTitle
                item(key = "wrong_book_$bookId") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 20.dp, top = 14.dp, bottom = 4.dp, end = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            book,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        // 学习闭环轮：整书错题重测（总结包已更新的 missing 行不可测）
                        val retestable = rs.filter { !it.missing }
                        if (retestable.isNotEmpty()) {
                            TextButton(onClick = { onRetest(retestable) }) {
                                Text("重测本书错题（${retestable.size}）")
                            }
                        }
                    }
                }
                items(rs, key = { "wrong_${it.chapterId}_${it.source}_${it.qIndex}" }) { r ->
                    val rowKey = "${r.chapterId}_${r.source}_${r.qIndex}"
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onToggleExpand(rowKey) }
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                    ) {
                        Text(r.question, style = MaterialTheme.typography.bodyLarge)
                        Text(
                            if (r.missing) "${r.chapterTitle} · 总结包已更新，题目内容不可用"
                            else "${r.chapterTitle} · 我的作答：${r.myAnswer}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (expandedKey == rowKey) {
                            Text(
                                "参考答案：${r.correctAnswer.ifBlank { "（原题已随总结包更新）" }}",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                            if (r.explain.isNotBlank()) {
                                Text(r.explain, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (!r.feedback.isNullOrBlank()) {
                                Text("当时反馈：${r.feedback}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}

/** 错题重测流（学习闭环轮）：逐题 输入作答 → 对答案 → 三按钮自评落库；答对自动出列 */
@Composable
private fun WrongSessionPane(
    session: WrongSession,
    onAnswer: (row: WrongRow, answer: String, verdict: String) -> Unit,
    onDone: () -> Unit,
) {
    var idx by remember { mutableIntStateOf(0) }
    var revealed by remember { mutableStateOf(false) }
    var answerText by remember { mutableStateOf("") }
    val rows = session.rows
    val finished = idx >= rows.size

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = AdaptiveDimens.MaxReadingWidth)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = onDone) { Text("退出重测") }
            if (!finished) {
                Text(
                    "第 ${idx + 1}/${rows.size} 题",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(session.bookTitle, style = MaterialTheme.typography.titleMedium)

        if (finished) {
            Text("重测完成！", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
            Text(
                "答对的题已自动移出错题本，还在错的题留着下次再练。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("返回错题本") }
        } else {
            val r = rows[idx]
            Text(r.question, style = MaterialTheme.typography.titleLarge)
            Text(
                r.chapterTitle,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            if (!revealed) {
                OutlinedTextField(
                    value = answerText,
                    onValueChange = { answerText = it },
                    placeholder = { Text("先自己作答，再看答案") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(onClick = { revealed = true }, modifier = Modifier.fillMaxWidth()) { Text("对答案") }
            } else {
                Text("参考答案：${r.correctAnswer}", style = MaterialTheme.typography.bodyLarge)
                if (r.explain.isNotBlank()) {
                    Text(r.explain, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("对照解析，给自己一个评价：", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        onAnswer(r, answerText, "CORRECT")
                        answerText = ""; revealed = false; idx += 1
                    }) { Text("答对") }
                    OutlinedButton(onClick = {
                        onAnswer(r, answerText, "PARTIAL")
                        answerText = ""; revealed = false; idx += 1
                    }) { Text("模糊") }
                    OutlinedButton(onClick = {
                        onAnswer(r, answerText, "WRONG")
                        answerText = ""; revealed = false; idx += 1
                    }) { Text("答错") }
                }
            }
        }
        }
    }
}

// ---------- Tab 2：术语卡盒（学习闭环轮） ----------

internal data class TermsData(
    val groups: List<TermBookGroup>,
    val dedupedByBook: Map<Long, List<DedupedTerm>>,
)

private fun LazyListScope.termsPaneItems(
    data: TermsData?,
    expandedChapter: String?,
    onToggleChapter: (String) -> Unit,
    onScheduleBookTerms: (TermBookGroup, List<DedupedTerm>) -> Unit,
    onCompareTerm: (String) -> Unit = {},
) {
    when {
        data == null -> item(key = "terms_loading") {
            Box(
                Modifier.fillMaxWidth().padding(vertical = 48.dp),
                contentAlignment = Alignment.Center,
            ) { CircularProgressIndicator() }
        }
        data.groups.isEmpty() -> item(key = "terms_empty") {
            EmptyState(
                title = "还没有术语卡",
                subtitle = "读完章节、完成粗读后，每章的关键术语和大白话解释会汇集到这里",
                icon = Icons.Filled.Star,
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 16.dp),
            )
        }
        else -> {
            data.groups.forEach { g ->
                item(key = "terms_book_${g.bookId}") {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 20.dp, top = 14.dp, bottom = 4.dp, end = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            g.bookTitle,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        // 批D：全书术语（跨章去重）一键进复习排期——翻转卡走今日复习流
                        val deduped = data.dedupedByBook[g.bookId].orEmpty()
                        if (deduped.isNotEmpty()) {
                            TextButton(onClick = { onScheduleBookTerms(g, deduped) }) {
                                Text("加入复习（${deduped.size} 词）")
                            }
                        }
                    }
                }
                g.chapters.forEachIndexed { ci, ch ->
                    // 章唯一键优先用 chapterId，避免重名章或重名书冲突闪退
                    val chKey = if (ch.chapterId > 0L) "ch_${ch.chapterId}" else "${g.bookId}_${ci}_${ch.chapterTitle}"
                    item(key = "terms_$chKey") {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clickable { onToggleChapter(chKey) }
                                .padding(horizontal = 20.dp, vertical = 10.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(ch.chapterTitle, style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    "${ch.terms.size} 词",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (expandedChapter == chKey) {
                                Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    ch.terms.forEach { t ->
                                        Row(
                                            Modifier
                                                .fillMaxWidth()
                                                .clickable { onCompareTerm(t.term) },
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Text(
                                                t.term,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                            Text(
                                                t.plain,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

// ---------- Tab 3：跨书存疑汇总 ----------

private fun LazyListScope.doubtPaneItems(
    rows: List<DoubtWithBookRow>?,
    onOpenDoubt: (DoubtWithBookRow) -> Unit,
    onResolveDoubt: (id: Long, resolved: Boolean) -> Unit,
    onOpenBatch: () -> Unit,
) {
    when {
        rows == null -> item(key = "doubts_loading") {
            Box(
                Modifier.fillMaxWidth().padding(vertical = 48.dp),
                contentAlignment = Alignment.Center,
            ) { CircularProgressIndicator() }
        }
        rows.isEmpty() -> item(key = "doubts_empty") {
            EmptyState(
                title = "还没有跨书存疑",
                subtitle = "阅读时选中句子点「记一笔」并打开「存疑」，会汇集到这里集中问 AI",
                icon = Icons.Filled.Star,
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 16.dp),
            )
        }
        else -> {
            val unresolved = rows.count { !it.resolved }
            item(key = "doubts_header") {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (unresolved > 0) "待弄懂 $unresolved 条 · 已弄懂 ${rows.size - unresolved} 条"
                        else "全部 ${rows.size} 条均已弄懂",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (unresolved > 0) {
                        OutlinedButton(onClick = onOpenBatch) {
                            Text("一键集中问 AI")
                        }
                    }
                }
            }
            items(rows, key = { "doubt_${it.id}" }) { row ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 5.dp)
                        .clickable { onOpenDoubt(row) },
                ) {
                    Row(
                        Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                "《${row.bookTitle}》· ${row.chapterTitle}" + if (row.resolved) " · 已弄懂" else "",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (row.resolved) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (row.quote.isNotBlank()) {
                                Text(
                                    "「${row.quote}」",
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        textDecoration = if (row.resolved) TextDecoration.LineThrough else null,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (row.text.isNotBlank()) {
                                Text(
                                    "疑问：${row.text}",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                            if (!row.aiAnswer.isNullOrBlank()) {
                                Text(
                                    "AI 解答：${row.aiAnswer}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.secondary,
                                )
                            }
                        }
                        TextButton(onClick = { onResolveDoubt(row.id, !row.resolved) }) {
                            Text(if (row.resolved) "恢复" else "已弄懂")
                        }
                    }
                }
            }
        }
    }
}
