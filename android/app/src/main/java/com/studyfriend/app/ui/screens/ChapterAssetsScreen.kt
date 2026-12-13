package com.studyfriend.app.ui.screens

import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import com.studyfriend.app.ui.components.SegmentedTabs
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.db.ChapterAssetEntity
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.QuizAttemptEntity
import com.studyfriend.app.data.study.CheckQuestion
import com.studyfriend.app.data.study.MissingKeyException
import com.studyfriend.app.data.study.QuizCodec
import com.studyfriend.app.data.study.QuizJudgeResult
import com.studyfriend.app.data.study.QuizJudge
import com.studyfriend.app.data.study.QuizQuestion
import com.studyfriend.app.data.study.RecallJudge
import com.studyfriend.app.data.study.SummaryRunState
import com.studyfriend.app.data.study.buildExportMd
import com.studyfriend.app.data.study.decodeCheckQuestions
import com.studyfriend.app.data.tts.TtsState
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.mindmap.TreeText
import com.studyfriend.app.ui.components.MapController
import com.studyfriend.app.ui.components.MdText
import com.studyfriend.app.ui.components.MindMapPanel
import com.studyfriend.app.ui.theme.AdaptiveDimens
import com.studyfriend.app.ui.theme.LocalWindowWidthSizeClass
import com.studyfriend.app.ui.theme.ReadableWidthBox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

/** SAF 文件名清洗：替换 Windows/Android 文件系统非法字符 */
internal fun safeFileName(name: String) = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")

/** 资产页签 id（路由 tab 参数用）与显示名，顺序一一对应：总结/导图/记忆/自测/复述 */
internal val TAB_IDS = listOf("summary", "mindmap", "memory", "quiz", "recall")
internal val TAB_LABELS = mapOf(
    "summary" to "总结",
    "mindmap" to "导图",
    "memory" to "记忆",
    "quiz" to "自测",
    "recall" to "复述",
)

/**
 * 章末总结页（计划 M5 §3.4）：无资产 → 生成面板（CTA / 流式增量 / 失败重试）；
 * 有资产 → 总结 / 导图 / 记忆 / 自测 四 Tab。重新生成会清空本章自测作答（提示确认）。
 * 导图 Tab 步骤④接入 MindMapPanel，自测 Tab 步骤⑥接入作答流。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChapterAssetsScreen(
    chapterId: Long,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit = {},
    /** 导图跳章（体验增量轮）：导图节点文本匹配本书章标题时跳阅读页 */
    onOpenChapter: (Long) -> Unit = {},
    /** P1-③ 引用溯源：总结/串联胶囊点击跳阅读页指定段（章 id + 段 id） */
    onOpenPara: (chapterId: Long, paraId: Long) -> Unit = { _, _ -> },
    /** 一章到底轮（2026-11-29）：路由 tab 参数直达指定页签（如 "mindmap"=导图）；空=总结 */
    initialTabId: String? = null,
) {
    val app = LocalContext.current.applicationContext as StudyApp
    val db = app.database
    val runner = app.summaryRunner

    val chapter by db.chapterDao().byIdFlow(chapterId).collectAsStateWithLifecycle(initialValue = null)
    val asset by db.chapterAssetDao().byChapterFlow(chapterId).collectAsStateWithLifecycle(initialValue = null)
    val paragraphs by db.paragraphDao().byChapterFlow(chapterId).collectAsStateWithLifecycle(initialValue = emptyList())
    // runner 状态由后台任务线程写入；快照写入必须落主线程（收集链在部分调度器上不切线程）
    val runState by produceState<SummaryRunState>(SummaryRunState.Idle) {
        runner.state.collect { withContext(Dispatchers.Main) { value = it } }
    }
    // 初始页签由路由 tab 参数决定（导图 chip 直达）；此后用户切换照常记忆
    var tab by rememberSaveable { mutableIntStateOf(TAB_IDS.indexOf(initialTabId).coerceAtLeast(0)) }
    var confirmRegen by rememberSaveable { mutableStateOf(false) }
    var exportContent by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    // P1-③ 引用溯源：〔p编号〕点击 → 段 idx 反查段 id（openBookmark 同款 byChapterAndIdx）→ 跳阅读页
    fun jumpToPara(paraIdx: Int) {
        scope.launch(Dispatchers.IO) {
            val pid = db.paragraphDao().byChapterAndIdx(chapterId, paraIdx)?.id ?: return@launch
            withContext(Dispatchers.Main) { onOpenPara(chapterId, pid) }
        }
    }

    val context = LocalContext.current
    val mdLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        val content = exportContent
        if (uri != null && content != null) {
            runCatching { context.contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) } }
                .onFailure { Log.w("ChapterAssets", "导出 Markdown 失败", it) }
        }
        exportContent = null
    }

    fun launchExport(currentAsset: ChapterAssetEntity, chapterTitle: String) {
        val ch = chapter ?: return
        scope.launch {
            val bookTitle = db.bookDao().get(ch.bookId)?.title.orEmpty()
            exportContent = buildExportMd(
                bookTitle = bookTitle,
                chapterTitle = chapterTitle,
                asset = currentAsset,
                questions = QuizCodec.decode(currentAsset.quizJson),
                generatedAt = LocalDate.now().toString(),
            )
            mdLauncher.launch("${safeFileName(chapterTitle.ifBlank { "总结包" })}-总结包.md")
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        chapter?.title?.let { "$it · 总结" } ?: "章末总结",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回") }
                },
                actions = {
                    val a = asset
                    if (a != null) {
                        TextButton(onClick = { launchExport(a, chapter?.title.orEmpty()) }) { Text("导出") }
                        TextButton(onClick = { confirmRegen = true }) { Text("重新生成") }
                    }
                },
            )
        },
    ) { padding ->
        val a = asset
        if (a == null) {
            GeneratePane(
                state = runState,
                chapterId = chapterId,
                hasMarks = paragraphs.any { it.aiAction != "NONE" },
                onStart = { runner.start(chapterId) },
                onStop = { runner.stop() },
                onOpenSettings = onOpenSettings,
                modifier = Modifier.padding(padding),
            )
        } else {
            // 重生成进行中给一条进度提示（低危评审项：有资产视图下 Streaming 不可见会让用户以为卡死）
            val regen = runState
            Column(Modifier.padding(padding)) {
                if (regen is SummaryRunState.Streaming && regen.chapterId == chapterId) {
                    Text(
                        "正在重新生成总结包…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }
                AssetTabs(
                    asset = a,
                    chapterId = chapterId,
                    chapterTitle = chapter?.title ?: "",
                    tab = tab,
                    onTab = { tab = it },
                    onOpenSettings = onOpenSettings,
                    onOpenChapter = onOpenChapter,
                    onParaRef = ::jumpToPara,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    if (confirmRegen) {
        AlertDialog(
            onDismissRequest = { confirmRegen = false },
            title = { Text("重新生成总结包？") },
            text = { Text("会覆盖现有总结、导图与自测题，本章已作答的自测记录将被清空。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRegen = false
                        runner.start(chapterId)
                    },
                ) { Text("重新生成") }
            },
            dismissButton = { TextButton(onClick = { confirmRegen = false }) { Text("取消") } },
        )
    }
}

/** 无资产面板：Idle → CTA（粗读未完成则禁用引导回去）；Streaming → 增量；Succeeded → 载入中；Failed → 原因 + 出路 */
@Composable
private fun GeneratePane(
    state: SummaryRunState,
    chapterId: Long,
    hasMarks: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier
                .widthIn(max = AdaptiveDimens.MaxReadingWidth)
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
        when (val s = state) {
            // 排队等待中（体验增量轮）：前一个 AI 任务释放全局锁后自动开跑
            is SummaryRunState.Queued -> if (s.chapterId == chapterId) {
                Text("排队等待中…", style = MaterialTheme.typography.titleMedium)
                Text(
                    "搭子正在忙另一项 AI 任务，完成后自动开始总结本章",
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                )
                Button(onClick = onStop) { Text("取消排队") }
            }

            is SummaryRunState.Streaming -> if (s.chapterId == chapterId) {
                Text("搭子正在总结本章…", style = MaterialTheme.typography.titleMedium)
                Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                    Text(
                        s.partial.ifBlank { "…正在等待输出" },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Button(onClick = onStop) { Text("停止") }
            }

            is SummaryRunState.Failed -> if (s.chapterId == chapterId) {
                Text("生成失败", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
                Text(s.message, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                // Key 问题给出真出路（导航设置页），而不是原地重跑必然再失败
                Button(onClick = if (s.keyIssue) onOpenSettings else onStart) {
                    Text(if (s.keyIssue) "去填写 API Key" else "重试")
                }
            }

            is SummaryRunState.Succeeded -> if (s.chapterId == chapterId) {
                // 资产 Flow 发射前的短暂窗口：显示成功而非闪回"还没有总结包"
                Text("总结包已生成", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                Text("正在载入…", style = MaterialTheme.typography.bodyMedium)
            }

            else -> {
                Text("本章还没有总结包", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (hasMarks) "读完正文后，让搭子把整章串起来：总结、导图、记忆思路、自测一套带走。"
                    else "本章还没有粗读标注，先回阅读页完成粗读，再来生成总结包。",
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                )
                Button(onClick = onStart, enabled = hasMarks) { Text("让搭子总结本章") }
            }
        }
        }
    }
}

/** 有资产视图：五 Tab（总结 / 导图 / 记忆 / 自测 / 复述），宽屏自动居中限宽与双栏 */
@Composable
private fun AssetTabs(
    asset: ChapterAssetEntity,
    chapterId: Long,
    chapterTitle: String,
    tab: Int,
    onTab: (Int) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenChapter: (Long) -> Unit = {},
    /** P1-③ 引用溯源：总结/串联正文〔p编号〕胶囊点击（参数=段落 idx） */
    onParaRef: (Int) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val titles = TAB_IDS.map { TAB_LABELS.getValue(it) }
    val isExpanded = LocalWindowWidthSizeClass.current.isExpanded
    Column(modifier = modifier.fillMaxSize()) {
        if (isExpanded) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Box(Modifier.widthIn(max = 560.dp)) {
                    SegmentedTabs(titles = titles, selectedIndex = tab, onSelect = onTab)
                }
            }
        } else {
            SegmentedTabs(titles = titles, selectedIndex = tab, onSelect = onTab)
        }
        when (tab) {
            0 -> Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ReadableWidthBox(AdaptiveDimens.MaxReadingWidth) {
                    MdText(asset.summaryMd, onParaRef = onParaRef)
                }
            }

            1 -> MindmapPane(asset, chapterTitle, onOpenChapter)

            2 -> MemoryPane(asset, onParaRef, isExpanded = isExpanded)

            // 资产版本换代后题卡状态（展开/输入框）必须重建：rememberSaveable 键不含版本，用 key 隔离
            3 -> key(asset.createdAt) { QuizPane(asset, chapterId, onOpenSettings, isExpanded = isExpanded) }

            // 合书复述（提取轮）：复述输入与资产版本同生命周期，重生成后清空重写
            4 -> key(asset.createdAt) { RecallPane(asset, onOpenSettings, isExpanded = isExpanded) }
        }
    }
}

/** 自测 Tab（计划 M5 §3.5 + 学习闭环轮 AI 判卷）：逐题作答自评落库 + 讲解自问；宽屏下双栏对照 */
@Composable
private fun QuizPane(
    asset: ChapterAssetEntity,
    chapterId: Long,
    onOpenSettings: () -> Unit,
    isExpanded: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val app = LocalContext.current.applicationContext as StudyApp
    val db = app.database
    val repo = remember { com.studyfriend.app.data.BookRepository(db, app.filesDir) }
    val scope = rememberCoroutineScope()
    val questions = remember(asset.quizJson) { QuizCodec.decode(asset.quizJson) }
    // 历史作答实时刷新：verdict 取每题最新一条（重生成清空后从新题重新积累）
    val attempts by db.quizAttemptDao().byChapterFlow(chapterId)
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val latestByIndex = remember(attempts) { attempts.groupBy { it.qIndex }.mapValues { it.value.last() } }
    // M4b 讲解卡的自测题（讲解自问，与错题本/FSRS 闭环打通）
    // lint 误报：lambda 内有显式 value 赋值，但规则对带 keys 重载的顶层赋值不识别（嵌套 collect 形态才识别）
    @Suppress("ProduceStateDoesNotAssignValue")
    val selfQuestions by produceState<List<CheckQuestion>>(emptyList(), chapterId) {
        val qs = db.paraNoteDao().byChapterOnce(chapterId).flatMap { decodeCheckQuestions(it.questionsJson) }
        value = qs
    }

    val renderQuizCards: @Composable () -> Unit = {
        if (questions.isEmpty()) {
            Text("这套总结包没有自测题", style = MaterialTheme.typography.bodyMedium)
        }
        questions.forEachIndexed { qIndex, q ->
            QuizCard(
                qIndex = qIndex,
                question = q,
                latestVerdict = latestByIndex[qIndex]?.verdict,
                onAnswer = { answer, verdict, aiFeedback ->
                    scope.launch {
                        val ch = withContext(Dispatchers.IO) { db.chapterDao().byIdOnce(chapterId) }
                        if (ch != null) {
                            repo.recordQuizOutcomeAndSyncFsrs(
                                bookId = ch.bookId,
                                chapterId = chapterId,
                                chapterTitle = ch.title,
                                qIndex = qIndex,
                                questionText = q.q,
                                answer = answer,
                                verdict = verdict,
                                feedback = aiFeedback?.takeIf { it.isNotBlank() } ?: q.explain.takeIf { it.isNotBlank() },
                                source = "SUMMARY",
                            )
                        } else {
                            db.quizAttemptDao().insert(
                                QuizAttemptEntity(
                                    chapterId = chapterId, qIndex = qIndex, answer = answer,
                                    verdict = verdict, feedback = aiFeedback ?: q.explain.takeIf { it.isNotBlank() },
                                    createdAt = System.currentTimeMillis(),
                                ),
                            )
                        }
                    }
                },
                onOpenSettings = onOpenSettings,
            )
        }
    }
    val renderSelfCheckCards: @Composable () -> Unit = {
        MdText("## 讲解自问")
        selfQuestions.forEachIndexed { i, sq ->
            SelfCheckCard(i, sq, onAnswer = { answer, verdict ->
                scope.launch {
                    val ch = withContext(Dispatchers.IO) { db.chapterDao().byIdOnce(chapterId) }
                    if (ch != null) {
                        repo.recordQuizOutcomeAndSyncFsrs(
                            bookId = ch.bookId,
                            chapterId = chapterId,
                            chapterTitle = ch.title,
                            qIndex = DbValues.NOTE_Q_BASE + i,
                            questionText = sq.q,
                            answer = answer,
                            verdict = verdict,
                            feedback = null,
                            source = "NOTE",
                        )
                    } else {
                        db.quizAttemptDao().insert(
                            QuizAttemptEntity(
                                chapterId = chapterId,
                                qIndex = DbValues.NOTE_Q_BASE + i,
                                answer = answer, verdict = verdict, feedback = null,
                                createdAt = System.currentTimeMillis(),
                                source = "NOTE",
                            ),
                        )
                    }
                }
            })
        }
    }

    if (isExpanded && selfQuestions.isNotEmpty()) {
        Row(
            modifier = modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                renderQuizCards()
            }
            Column(
                modifier = Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                renderSelfCheckCards()
            }
        }
    } else {
        Column(
            modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier.widthIn(max = AdaptiveDimens.MaxContentWidth).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                renderQuizCards()
                if (selfQuestions.isNotEmpty()) renderSelfCheckCards()
            }
        }
    }
}

/**
 * 合书复述 Tab（提取轮）：合上书凭记忆写三句——主张/支撑/存疑，
 * 写完让搭子对照章末总结判卷；宽屏下左栏写、右栏看提示与判卷结果。
 */
@Composable
private fun RecallPane(
    asset: ChapterAssetEntity,
    onOpenSettings: () -> Unit,
    isExpanded: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val app = LocalContext.current.applicationContext as StudyApp
    val db = app.database
    val repo = remember { com.studyfriend.app.data.BookRepository(db, app.filesDir) }
    val scope = rememberCoroutineScope()
    var claim by rememberSaveable { mutableStateOf("") }
    var support by rememberSaveable { mutableStateOf("") }
    var belief by rememberSaveable { mutableStateOf("") }
    var judging by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<QuizJudgeResult?>(null) }
    var savedRecord by remember { mutableStateOf<com.studyfriend.app.data.db.RecallRecordEntity?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var keyIssue by remember { mutableStateOf(false) }

    LaunchedEffect(asset.chapterId) {
        val latest = withContext(Dispatchers.IO) { db.recallRecordDao().latestByChapter(asset.chapterId) }
        if (latest != null) {
            savedRecord = latest
            if (result == null && latest.feedback.isNotBlank()) {
                val cov = runCatching { kotlinx.serialization.json.Json.decodeFromString<List<String>>(latest.coveredJson) }.getOrDefault(emptyList())
                val miss = runCatching { kotlinx.serialization.json.Json.decodeFromString<List<String>>(latest.missedJson) }.getOrDefault(emptyList())
                result = QuizJudgeResult(covered = cov, missing = miss, advice = latest.feedback)
            }
        }
    }

    fun runJudge() {
        judging = true
        error = null
        keyIssue = false
        scope.launch {
            try {
                val recallText = RecallJudge.buildRecall(claim, support, belief)
                val res = RecallJudge.judge(
                    app.settingsRepo, app, asset.summaryMd, recallText,
                )
                result = res
                val ch = withContext(Dispatchers.IO) { db.chapterDao().byIdOnce(asset.chapterId) }
                if (ch != null) {
                    savedRecord = withContext(Dispatchers.IO) {
                        repo.saveRecallResultAndSyncFsrs(
                            bookId = ch.bookId,
                            chapterId = asset.chapterId,
                            recallText = recallText,
                            result = res,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MissingKeyException) {
                keyIssue = true
                error = e.message
            } catch (e: Exception) {
                error = e.message ?: "判卷失败，请重试"
            } finally {
                judging = false
            }
        }
    }

    val renderGuideAndFeedback: @Composable () -> Unit = {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                "先合上书——别翻总结和原文，凭记忆写三句话。写不出来、卡住的地方，就是没读进去的地方。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(10.dp),
            )
        }
        savedRecord?.let { rec ->
            val gradeLabel = when (rec.grade) {
                DbValues.RECALL_GOOD -> "掌握较好"
                DbValues.RECALL_PARTIAL -> "部分命中"
                else -> "需再回顾"
            }
            Text(
                "已入学习档案：${rec.score} 分（$gradeLabel）· 已联动本章复习排期",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (result != null) {
            val r = result!!
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (r.covered.isNotEmpty()) {
                        Text("说到的主干：", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        r.covered.forEach { Text("✓ $it", style = MaterialTheme.typography.bodySmall) }
                    }
                    if (r.missing.isNotEmpty()) {
                        Text("漏掉或说错的主干：", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                        r.missing.forEach { Text("✗ $it", style = MaterialTheme.typography.bodySmall) }
                    }
                    if (r.advice.isNotBlank()) {
                        Text("建议：${r.advice}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        if (error != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    error ?: "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                if (keyIssue) {
                    TextButton(onClick = onOpenSettings) { Text("去填写 API Key") }
                }
            }
        }
    }

    val renderInputs: @Composable () -> Unit = {
        OutlinedTextField(
            value = claim,
            onValueChange = { claim = it },
            label = { Text("这一章主张什么？") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
            maxLines = 4,
        )
        OutlinedTextField(
            value = support,
            onValueChange = { support = it },
            label = { Text("靠什么支撑？") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
            maxLines = 4,
        )
        OutlinedTextField(
            value = belief,
            onValueChange = { belief = it },
            label = { Text("我信不信？哪里存疑？") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
            maxLines = 4,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Button(
                onClick = { runJudge() },
                enabled = !judging && (claim.isNotBlank() || support.isNotBlank() || belief.isNotBlank()),
            ) {
                Text(if (judging) "搭子正在对照判卷…" else "让搭子对照判卷")
            }
        }
    }

    if (isExpanded) {
        Row(
            modifier = modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                renderInputs()
            }
            Column(
                modifier = Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                renderGuideAndFeedback()
            }
        }
    } else {
        Column(
            modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            renderGuideAndFeedback()
            renderInputs()
        }
    }
}

private fun verdictLabel(verdict: String) = when (verdict) {
    "CORRECT" -> "答对"
    "PARTIAL" -> "模糊"
    else -> "答错"
}

private fun QuizQuestion.typeLabel() = when (type) {
    "TRUE_FALSE" -> "判断"
    "CASE" -> "案例"
    else -> "回想"
}

@Composable
private fun QuizCard(
    qIndex: Int,
    question: QuizQuestion,
    latestVerdict: String?,
    onAnswer: (answer: String, verdict: String, aiFeedback: String?) -> Unit,
    onOpenSettings: () -> Unit = {},
) {
    var expanded by rememberSaveable("quiz", qIndex.toString()) { mutableStateOf(false) }
    var revealed by rememberSaveable("quiz", qIndex.toString(), "revealed") { mutableStateOf(false) }
    var answerText by rememberSaveable("quiz", qIndex.toString(), "answer") { mutableStateOf("") }
    // 连点/手抖保护（2026-12-13）：同一次自评只记一条。每点一次都落一条作答——答错还会把这张
    // 错题卡再推进一次 FSRS，重复点等于连罚两遍；换了作答内容或换一档评价才算新的一次
    var lastPick by rememberSaveable("quiz", qIndex.toString(), "lastPick") { mutableStateOf<String?>(null) }

    // 学习闭环轮 AI 判卷（手动触发，单次调用走讲解模型，不落库）
    val app = LocalContext.current.applicationContext as StudyApp
    val scope = rememberCoroutineScope()
    var judging by remember { mutableStateOf(false) }
    var judgeResult by remember { mutableStateOf<QuizJudgeResult?>(null) }
    var judgeError by remember { mutableStateOf<String?>(null) }
    var judgeKeyIssue by remember { mutableStateOf(false) }

    fun runJudge() {
        judging = true
        judgeError = null
        judgeKeyIssue = false
        scope.launch {
            try {
                judgeResult = QuizJudge.judge(
                    app.settingsRepo, app, question.q, answerText, question.a, question.explain,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: MissingKeyException) {
                judgeKeyIssue = true
                judgeError = e.message
            } catch (e: Exception) {
                judgeError = e.message ?: "判卷失败，请重试"
            } finally {
                judging = false
            }
        }
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(question.typeLabel(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                if (latestVerdict != null) {
                    Text("上次：${verdictLabel(latestVerdict)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text(
                question.q,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
            )
            if (expanded) {
                if (!revealed) {
                    OutlinedTextField(
                        value = answerText,
                        onValueChange = { answerText = it },
                        placeholder = { Text("先自己作答，再看答案") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(onClick = { revealed = true }) { Text("对答案") }
                } else {
                    Text("参考答案：${question.a}", style = MaterialTheme.typography.bodyMedium)
                    if (question.explain.isNotBlank()) {
                        Text("解析：${question.explain}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text("对照解析，给自己一个评价：", style = MaterialTheme.typography.bodySmall)
                    val aiSummary = judgeResult?.let { jr ->
                        buildString {
                            if (jr.covered.isNotEmpty()) append("答到：${jr.covered.joinToString("；")}。")
                            if (jr.missing.isNotEmpty()) append("漏点：${jr.missing.joinToString("；")}。")
                            if (jr.advice.isNotBlank()) append("建议：${jr.advice}")
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // 已记录的那一档实心亮起（与讲解自问卡同款）；再点同档不重复落库
                        listOf("答对" to "CORRECT", "模糊" to "PARTIAL", "答错" to "WRONG").forEach { (label, verdict) ->
                            val onPick = {
                                val pick = "$verdict\u0000$answerText"
                                if (lastPick != pick) {
                                    lastPick = pick
                                    onAnswer(answerText, verdict, aiSummary)
                                }
                            }
                            if (latestVerdict == verdict) {
                                Button(onClick = onPick) { Text(label) }
                            } else {
                                OutlinedButton(onClick = onPick) { Text(label) }
                            }
                        }
                    }
                    // 学习闭环轮：让搭子判卷（有作答才可判；结果就地展示）
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { runJudge() }, enabled = !judging && answerText.isNotBlank()) {
                            Text(if (judging) "搭子正在判卷…" else "让搭子判卷")
                        }
                    }
                    if (judgeResult != null) {
                        val jr = judgeResult!!
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (jr.covered.isNotEmpty()) {
                                    Text("答到的要点：", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                    jr.covered.forEach { Text("✓ $it", style = MaterialTheme.typography.bodySmall) }
                                }
                                if (jr.missing.isNotEmpty()) {
                                    Text("漏掉的要点：", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                                    jr.missing.forEach { Text("✗ $it", style = MaterialTheme.typography.bodySmall) }
                                }
                                if (jr.advice.isNotBlank()) {
                                    Text("建议：${jr.advice}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                    if (judgeError != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                judgeError ?: "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.weight(1f),
                            )
                            if (judgeKeyIssue) {
                                TextButton(onClick = onOpenSettings) { Text("去填写 API Key") }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 讲解自问卡：问题点击翻面显示答案 + 三按钮自评落错题本（批D：source=NOTE，
 *  qIndex=10000+序号 与章末自测 qIndex<100 空间隔离；答错/模糊进复习闭环） */
@Composable
private fun SelfCheckCard(
    index: Int,
    question: CheckQuestion,
    onAnswer: (answer: String, verdict: String) -> Unit = { _, _ -> },
) {
    var revealed by rememberSaveable("selfcheck", index.toString()) { mutableStateOf(false) }
    var selectedVerdict by rememberSaveable("selfcheck_verdict", index.toString()) { mutableStateOf<String?>(null) }
    Surface(shape = MaterialTheme.shapes.medium, tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "问：${question.q}",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.fillMaxWidth().clickable { revealed = !revealed },
            )
            if (revealed) {
                Text("答：${question.a}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("答对" to "CORRECT", "模糊" to "PARTIAL", "答错" to "WRONG").forEach { (label, verdict) ->
                        val onPick = {
                            // 已经选在这一档就不重复落库（连点/手抖）
                            if (selectedVerdict != verdict) {
                                selectedVerdict = verdict
                                onAnswer(question.q, verdict)
                            }
                        }
                        if (selectedVerdict == verdict) {
                            Button(onClick = onPick) { Text(label) }
                        } else {
                            OutlinedButton(onClick = onPick) { Text(label) }
                        }
                    }
                }
            }
        }
    }
}

/** 记忆 Tab：记忆思路 + 串联，顶部 TTS 朗读；宽屏下双栏对照 */
@Composable
private fun MemoryPane(
    asset: ChapterAssetEntity,
    onParaRef: (Int) -> Unit = {},
    isExpanded: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val app = context.applicationContext as StudyApp
    val requestNotifyPermission = com.studyfriend.app.ui.components.rememberNotificationPermissionRequester()
    LaunchedEffect(Unit) { app.refreshTtsConfig() }
    val ttsState by app.ttsController.state.collectAsStateWithLifecycle()
    val ttsNotice by app.ttsController.notice.collectAsStateWithLifecycle()
    val ttsSession by app.ttsController.session.collectAsStateWithLifecycle()
    val isThisMemory = ttsSession?.sourceKind == com.studyfriend.app.data.tts.TtsSourceKind.MEMORY_SUMMARY &&
        ttsSession?.chapterId == asset.chapterId

    val renderMemoryBody: @Composable () -> Unit = {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            val busy = isThisMemory && (ttsState is TtsState.Speaking || ttsState is TtsState.Preparing || ttsState is TtsState.Paused)
            OutlinedButton(
                onClick = {
                    if (busy) {
                        app.ttsController.stop()
                    } else {
                        requestNotifyPermission()
                        scope.launch {
                            app.refreshTtsConfig()
                            val ch = withContext(Dispatchers.IO) { app.database.chapterDao().byIdOnce(asset.chapterId) }
                            val b = ch?.bookId?.let { bid -> withContext(Dispatchers.IO) { app.database.bookDao().get(bid) } }
                            app.ttsController.playMemory(
                                bookId = ch?.bookId ?: 0L,
                                bookTitle = b?.title.orEmpty(),
                                chapterId = asset.chapterId,
                                chapterTitle = ch?.title ?: "本章",
                                memoryText = asset.memoryMd,
                            )
                        }
                    }
                },
            ) {
                Text(if (busy) "停止朗读" else "朗读记忆思路")
            }
            if (isThisMemory) {
                when (val s = ttsState) {
                    is TtsState.Speaking -> Text("已读 ${s.sentenceIdx}/${s.total} 句", style = MaterialTheme.typography.bodySmall)
                    is TtsState.Paused -> Text("已暂停 ${s.sentenceIdx}/${s.total} 句", style = MaterialTheme.typography.bodySmall)
                    is TtsState.Error -> Text(s.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    else -> {}
                }
            }
        }
        if (isThisMemory && (ttsState is TtsState.Speaking || ttsState is TtsState.Preparing)) {
            ttsNotice?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        MdText(asset.memoryMd)
    }

    if (isExpanded) {
        Row(
            modifier = modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                renderMemoryBody()
            }
            Column(
                modifier = Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                MdText("## 串联成一条线")
                MdText(asset.chainMd, onParaRef = onParaRef)
            }
        }
    } else {
        Column(
            modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            renderMemoryBody()
            MdText("## 串联成一条线")
            MdText(asset.chainMd, onParaRef = onParaRef)
        }
    }
}

/** 导图 Tab（计划 M5 §3.4）：TAB 树现转 mind-elixir 数据只读渲染，底部导出 PNG（SAF）。
 *  体验增量轮：节点点击匹配本书章标题（去空白后等值）跳对应章阅读页，匹配不上不动 */
@Composable
private fun MindmapPane(
    asset: ChapterAssetEntity,
    chapterTitle: String,
    onOpenChapter: (Long) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val app = context.applicationContext as com.studyfriend.app.StudyApp
    val clickScope = rememberCoroutineScope()
    var controller by remember { mutableStateOf<MapController?>(null) }
    var pendingPng by remember { mutableStateOf<ByteArray?>(null) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val bytes = pendingPng
        if (uri != null && bytes != null) {
            val ok = runCatching {
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            }.onFailure { Log.w("MindmapPane", "导出 PNG 失败", it) }.isSuccess
            Toast.makeText(context, if (ok) "导图已保存" else "导出失败", Toast.LENGTH_SHORT).show()
        }
        pendingPng = null
    }

    // TAB 树 → mind-elixir 数据，转换结果按树文本缓存（避免每次重组重解析）
    val mapJson = remember(asset.mindmapTree, chapterTitle) {
        runCatching { TreeText.toMapData(TreeText.parse(asset.mindmapTree), chapterTitle.ifBlank { "思维导图" }).first }
            .onFailure { Log.w("MindmapPane", "导图树解析失败", it) }
            .getOrNull()
    }

    Column(modifier = modifier.fillMaxSize()) {
        if (mapJson == null) {
            PlaceholderPane("导图数据为空，请重新生成总结包")
        } else {
            MindMapPanel(
                mapJson = mapJson,
                editable = false,
                onMapChanged = {},
                onController = { controller = it },
                modifier = Modifier.weight(1f).fillMaxWidth(),
                onPngReady = { base64 ->
                    // JS 桥回调在 WebView 线程：解码后转主线程再写状态 / 拉起 SAF
                    val b64 = if (base64.startsWith("data:")) base64.substringAfter("base64,") else base64
                    val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                    if (bytes != null) {
                        val safeName = safeFileName(chapterTitle.ifBlank { "导图" })
                        mainHandler.post {
                            pendingPng = bytes
                            exportLauncher.launch("$safeName-导图.png")
                        }
                    }
                },
                onNodeClick = { topic ->
                    // 查本书章标题匹配（level=1 章行；去空白后等值），命中跳阅读页
                    clickScope.launch(Dispatchers.IO) {
                        val bookId = app.database.chapterDao().byIdOnce(asset.chapterId)?.bookId
                            ?: return@launch
                        val norm = { t: String -> t.replace(Regex("\\s+"), "") }
                        val target = app.database.chapterDao().byBook(bookId).firstOrNull {
                            it.level == 1 && norm(it.title) == norm(topic)
                        }
                        if (target != null) {
                            withContext(Dispatchers.Main) { onOpenChapter(target.id) }
                        }
                    }
                },
            )
            Button(
                onClick = { controller?.exportPng() },
                modifier = Modifier.fillMaxWidth().padding(12.dp),
            ) { Text("导出 PNG") }
        }
    }
}

@Composable
private fun PlaceholderPane(text: String, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
    }
}
