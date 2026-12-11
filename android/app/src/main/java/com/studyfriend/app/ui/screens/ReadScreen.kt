package com.studyfriend.app.ui.screens

import android.app.Activity
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.studyfriend.app.R
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.ParaMemoEntity
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.study.DoubtBatchAssistant
import com.studyfriend.app.data.study.NotePlanner
import com.studyfriend.app.data.study.NoteRunState
import com.studyfriend.app.data.study.ParaIdsCodec
import com.studyfriend.app.data.study.QuickQa
import com.studyfriend.app.data.study.enumerateUnits
import com.studyfriend.app.data.tts.TtsSourceKind
import com.studyfriend.app.data.tts.TtsState
import com.studyfriend.app.ui.components.DoubtBatchDialog
import com.studyfriend.app.ui.theme.AdaptiveDimens
import com.studyfriend.app.ui.theme.LocalDarkTheme
import com.studyfriend.app.ui.theme.LocalWindowWidthSizeClass
import com.studyfriend.app.ui.theme.ReadableWidthBox
import com.studyfriend.app.ui.theme.findActivity
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlin.math.ceil

/** 长按划词选中态：段 id + 字符区间（闭）+ 浮条锚点（window 坐标） */
internal data class TextSelection(val paraId: Long, val range: IntRange, val anchor: IntOffset)

/** 打开随手问弹层的输入：问答上下文 + 首问；guessMode=true 打开「先猜再看」弹层（不自动发问，先校对猜测） */
internal data class QaTarget(val ctx: QuickQa.Ctx, val defaultQuestion: String, val guessMode: Boolean = false)

/**
 * 跳转回位（实景体验轮第八波）：抽屉跳章/书签/批注跨章跳转前记下原位置，
 * 目标章底部浮「回到刚才的位置」chip 一键回原章原段——跨 ReadScreen 实例传递。
 */
internal object ReadJumpBack {
    var chapterId: Long = -1
    var paraId: Long = -1
    var chapterTitle: String = ""

    fun clear() {
        chapterId = -1
        paraId = -1
        chapterTitle = ""
    }
}

/**
 * 阅读页（第 2 期接入 [ReadViewModel] 与平板伴读分栏）：
 * - 窄屏：正文流 + 底部悬浮随手问/目录/换个讲法 ModalBottomSheet；
 * - 宽屏（≥840dp）：正文限宽 700dp 居中 + 右侧 380dp 伴读分栏（目录/书签/批注/随手问/换个讲法同屏对照）。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ReadScreen(
    chapterId: Long,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit = {},
    onOpenSummary: () -> Unit = {},
    /** 一章到底轮（2026-11-29）：直达总结包导图 Tab（本章导图 chip） */
    onOpenSummaryMindmap: () -> Unit = {},
    /** 跳章（v7 第二参 paraId：书签/搜索定位段锚，-1=章头；freshOpen 口径落章头） */
    onOpenChapter: (Long, Long) -> Unit = { _, _ -> },
    onOpenSearch: (Long) -> Unit = {},
    onOpenBookDetail: (Long) -> Unit = {},
    /** P5 章节树节行锚：非空时滚动定位到节标题段 */
    highlight: String? = null,
    /** v7 全书搜索跳转锚：>=0 时直接滚到该段 */
    scrollParaId: Long = -1L,
    /** 第九波切章落章头：true=箭头/章尾卡/抽屉跳章过来（-1 口径），落章头不恢复旧位置 */
    freshOpen: Boolean = false,
) {
    val app = LocalContext.current.applicationContext as StudyApp
    val vm: ReadViewModel = viewModel(
        key = "read_$chapterId",
        factory = ReadViewModel.factory(app, chapterId),
    )

    val chapter by vm.chapter.collectAsStateWithLifecycle()
    val paragraphs by vm.paragraphs.collectAsStateWithLifecycle()
    val figures by vm.figures.collectAsStateWithLifecycle()
    val notes by vm.notes.collectAsStateWithLifecycle()
    val chapterAsset by vm.chapterAsset.collectAsStateWithLifecycle()
    val memos by vm.memos.collectAsStateWithLifecycle()
    val memosByParaId = remember(memos) { memos.groupBy { it.paraId } }

    val tocChapters by vm.tocChapters.collectAsStateWithLifecycle()
    val bookmarks by vm.bookmarks.collectAsStateWithLifecycle()
    val bookMemos by vm.bookMemos.collectAsStateWithLifecycle()
    val bookProgress by vm.bookProgress.collectAsStateWithLifecycle()

    val pageMode by vm.pageMode.collectAsStateWithLifecycle()
    val readThemeId by vm.readThemeId.collectAsStateWithLifecycle()
    val readingTheme = remember(readThemeId) { ReadingTheme.byId(readThemeId) }
    val volumeKey by vm.volumeKey.collectAsStateWithLifecycle()
    val fingerTrace by vm.fingerTrace.collectAsStateWithLifecycle()
    val readFontFamilyId by vm.readFontFamilyId.collectAsStateWithLifecycle()
    val readFontFamily = remember(readFontFamilyId) {
        if (readFontFamilyId == SettingsRepository.READ_FONT_LXGW) {
            FontFamily(Font(R.font.lxgw_wenkai_lite_regular))
        } else null
    }
    val readBrightnessSaved by vm.readBrightnessSaved.collectAsStateWithLifecycle()
    LaunchedEffect(readBrightnessSaved) {
        vm.syncBrightnessFromSaved(readBrightnessSaved)
    }

    val isExpanded = LocalWindowWidthSizeClass.current.isExpanded
    val hasCurrentSummary = remember(chapterAsset) { vm.hasCurrentSummary(chapterAsset) }
    val hasMindmap = !chapterAsset?.mindmapTree.isNullOrBlank() || !chapterAsset?.mindmapJson.isNullOrBlank()
    val scope = rememberCoroutineScope()
    val requestNotifyPermission = com.studyfriend.app.ui.components.rememberNotificationPermissionRequester()

    // 章尾自动连播切到下一章时，平滑跟随翻开新章（不绑定当前页面销毁生命周期，离开/息屏继续播）
    LaunchedEffect(chapterId) {
        app.ttsController.autoChapterSwitch.collect { nextCid ->
            if (nextCid != chapterId) onOpenChapter(nextCid, -1L)
        }
    }

    // 屏幕常亮与亮度覆写
    val window = (LocalContext.current as? Activity)?.window
    val readBrightness = vm.readBrightness
    DisposableEffect(readBrightness, window) {
        if (readBrightness in 0.15f..1.0f) {
            window?.attributes = window?.attributes?.apply { screenBrightness = readBrightness }
        }
        onDispose { window?.attributes = window?.attributes?.apply { screenBrightness = -1f } }
    }
    DisposableEffect(window) {
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // 阅读时长计时（零头结转）
    val bookIdForMark = chapter?.bookId
    var readingSinceMs by remember { mutableStateOf(System.currentTimeMillis()) }
    val readingLifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(bookIdForMark, readingLifecycleOwner) {
        fun flush() {
            val bid = bookIdForMark ?: return
            val since = readingSinceMs
            if (since < 0) return
            readingSinceMs = -1L
            vm.flushReadingMinutes(bid, System.currentTimeMillis() - since)
        }
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> flush()
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> readingSinceMs = System.currentTimeMillis()
                else -> {}
            }
        }
        readingLifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            readingLifecycleOwner.lifecycle.removeObserver(observer)
            flush()
        }
    }

    var chromeVisible by rememberSaveable { mutableStateOf(true) }
    BackHandler(enabled = !chromeVisible) { chromeVisible = true }

    val selectionDraggingLatest by rememberUpdatedState(vm.selectionDragging)
    val filesRoot = app.filesDir
    val clipboard = LocalClipboardManager.current
    var rootOrigin by remember { mutableStateOf(IntOffset.Zero) }

    // 固定纸色时同步系统栏图标亮暗
    val globalDark = LocalDarkTheme.current
    val effectiveDark = readingTheme?.isDark ?: globalDark
    val activeView = LocalView.current
    if (!activeView.isInEditMode) {
        DisposableEffect(effectiveDark, globalDark, window) {
            val w = window ?: activeView.context.findActivity()?.window
            if (w != null) {
                WindowCompat.getInsetsController(w, activeView).apply {
                    isAppearanceLightStatusBars = !effectiveDark
                    isAppearanceLightNavigationBars = !effectiveDark
                }
            }
            onDispose {
                val restoreW = window ?: activeView.context.findActivity()?.window
                if (restoreW != null) {
                    WindowCompat.getInsetsController(restoreW, activeView).apply {
                        isAppearanceLightStatusBars = !globalDark
                        isAppearanceLightNavigationBars = !globalDark
                    }
                }
            }
        }
    }

    MaterialTheme(
        colorScheme = readingTheme?.toColorScheme(MaterialTheme.colorScheme) ?: MaterialTheme.colorScheme,
    ) {
        CompositionLocalProvider(
            LocalReadingTheme provides readingTheme,
            LocalReadFontFamily provides readFontFamily,
            LocalDarkTheme provides effectiveDark,
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(readingTheme?.bg ?: MaterialTheme.colorScheme.background)
                    .onGloballyPositioned { rootOrigin = it.boundsInWindow().topLeft.round() },
            ) {
                CompositionLocalProvider(
                    LocalContentColor provides (readingTheme?.text ?: MaterialTheme.colorScheme.onBackground),
                ) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                            .navigationBarsPadding(),
                    ) {
                        val siblings = vm.siblings
                        val prevChapter = siblings.lastOrNull { it.idx < (chapter?.idx ?: 0) }
                        val nextChapter = siblings.firstOrNull { it.idx > (chapter?.idx ?: 0) }

                        // 沉浸模式顶栏
                        AnimatedVisibility(visible = chromeVisible) {
                            val topBarText = readingTheme?.text ?: LocalContentColor.current
                            TopAppBar(
                                windowInsets = WindowInsets(0, 0, 0, 0),
                                colors = TopAppBarDefaults.topAppBarColors(
                                    containerColor = readingTheme?.bg ?: MaterialTheme.colorScheme.surface,
                                    titleContentColor = topBarText,
                                    navigationIconContentColor = topBarText,
                                    actionIconContentColor = topBarText,
                                ),
                                title = {
                                    Column {
                                        Text(
                                            chapter?.title.orEmpty().ifBlank { "阅读" },
                                            style = MaterialTheme.typography.titleMedium,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val bp = bookProgress
                                        if (bp != null && bp.totalChapters > 0) {
                                            Text(
                                                "粗读 ${bp.readChapters}/${bp.totalChapters} 章 · ${vm.bookTitle}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = readingTheme?.secondary ?: MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                },
                                navigationIcon = {
                                    IconButton(onClick = onBack) {
                                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                                    }
                                },
                                actions = {
                                    IconButton(onClick = {
                                        if (isExpanded) vm.toggleToc() else vm.openToc()
                                    }) {
                                        Icon(Icons.Filled.Menu, contentDescription = "目录与书签")
                                    }
                                    IconButton(
                                        enabled = prevChapter != null,
                                        onClick = { prevChapter?.let { onOpenChapter(it.id, -1L) } },
                                    ) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "上一章") }
                                    IconButton(
                                        enabled = nextChapter != null,
                                        onClick = { nextChapter?.let { onOpenChapter(it.id, -1L) } },
                                    ) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "下一章") }
                                    IconButton(onClick = { vm.openFontSheet() }) {
                                        Text(
                                            "Aa",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                },
                            )
                        }

                        val bodyParagraphs = remember(paragraphs) {
                            paragraphs.filter {
                                it.role != DbValues.ROLE_TOC && it.role != DbValues.ROLE_FOOTNOTE &&
                                    it.role != DbValues.ROLE_FIGURE
                            }
                        }
                        val markedCount = bodyParagraphs.count { it.aiAction != DbValues.ACT_NONE }
                        val ttsParagraphs = remember(bodyParagraphs) {
                            bodyParagraphs.filter { it.role == DbValues.ROLE_BODY }
                        }
                        val units = remember(paragraphs) { enumerateUnits(paragraphs) }
                        val anchorById = remember(units) { units.associateBy { it.anchor.id } }
                        val noteValidCount = remember(units, notes) { vm.isNoteValidCount(units, notes) }
                        val noteRunningThis = (vm.noteState as? NoteRunState.Running)?.chapterId == chapterId
                        val notesByParaIds = remember(notes) { notes.associateBy { it.paraIds } }

                        AnimatedVisibility(visible = chromeVisible) {
                            Box(
                                Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.Center,
                            ) {
                                ChapterToolsRow(
                                    chapterId = chapterId,
                                    hasGist = !chapter?.gist.isNullOrBlank(),
                                    gistExpanded = vm.gistExpanded,
                                    onToggleGist = { vm.toggleGistExpanded() },
                                    readDone = chapter?.readState == DbValues.READ_DONE,
                                    paragraphCount = bodyParagraphs.size,
                                    pureToc = bodyParagraphs.isEmpty() && paragraphs.isNotEmpty(),
                                    markedCount = markedCount,
                                    runState = vm.runState,
                                    noteState = vm.noteState,
                                    gateLabel = vm.gateLabel,
                                    noteUnitCount = units.size,
                                    noteValidCount = noteValidCount,
                                    chapterAnalysisState = vm.chapterAnalysisState,
                                    hasCurrentSummary = hasCurrentSummary,
                                    hasMindmap = hasMindmap,
                                    fingerTrace = fingerTrace,
                                    pageMode = pageMode,
                                    volumeKey = volumeKey,
                                    onToggleFingerTrace = { vm.saveFingerTrace(!fingerTrace) },
                                    onTogglePageMode = { vm.savePageMode(!pageMode) },
                                    onToggleVolumeKey = { vm.saveVolumeKey(!volumeKey) },
                                    onOpenFontSheet = { vm.openFontSheet() },
                                    ttsActive = vm.ttsState is TtsState.Speaking || vm.ttsState is TtsState.Preparing || vm.ttsState is TtsState.Paused,
                                    ttsPaused = vm.ttsState is TtsState.Paused,
                                    ttsAvailable = ttsParagraphs.isNotEmpty(),
                                    onToggleTts = {
                                        if (vm.ttsState is TtsState.Idle || vm.ttsState is TtsState.Error) {
                                            requestNotifyPermission()
                                        }
                                        vm.toggleTts(ttsParagraphs)
                                    },
                                    onStart = { vm.startRoughRead(force = false) },
                                    onForce = { vm.startRoughRead(force = true) },
                                    onMerge = { vm.mergeRoughRead() },
                                    onStop = { vm.stopRoughRead() },
                                    onNoteGenerate = { vm.startNote(force = false) },
                                    onNoteForce = { vm.startNote(force = true) },
                                    onNoteStop = { vm.stopNote() },
                                    onMarkDone = { vm.markChapterDone() },
                                    onOpenSettings = onOpenSettings,
                                    onOpenSummary = onOpenSummary,
                                    onChapterStart = {
                                        requestNotifyPermission()
                                        vm.startChapterAnalysis()
                                    },
                                    onChapterStop = { vm.stopChapterAnalysis() },
                                    onChapterClear = { vm.clearChapterAnalysis() },
                                    onOpenMindmap = onOpenSummaryMindmap,
                                )
                            }
                        }

                        (vm.ttsState as? TtsState.Error)?.let { err ->
                            ReadableWidthBox {
                                Text(
                                    err.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                                )
                            }
                        }
                        if (vm.ttsState is TtsState.Speaking || vm.ttsState is TtsState.Preparing) {
                            vm.ttsNotice?.let { n ->
                                ReadableWidthBox {
                                    Text(
                                        n,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }

                        if (paragraphs.isEmpty()) {
                            EmptyState(title = "本章还没有内容", subtitle = "段落解析可能没有完成")
                            return@Column
                        }

                        val rows = remember(paragraphs, figures) { buildReadRows(paragraphs, figures) }
                        val listState = rememberLazyListState()
                        LaunchedEffect(listState.isScrollInProgress) {
                            if (listState.isScrollInProgress) vm.updateSelection(null)
                        }

                        var contentWidthPx by remember { mutableIntStateOf(0) }
                        val density = LocalDensity.current
                        val maxReadWidthPx = with(density) { AdaptiveDimens.MaxReadingWidth.toPx() }
                        val estFontPx = with(density) { vm.readFontSize.sp.toPx() }
                        val estLineHpx = estFontPx * vm.readLineHeight
                        val estGapPx = with(density) { 16.dp.toPx() }
                        val estHpadPx = with(density) { 16.dp.toPx() }
                        val extraHeadItems = 1 + if (vm.gistExpanded && !chapter?.gist.isNullOrBlank()) 1 else 0
                        val extraHeadItemsLatest by rememberUpdatedState(extraHeadItems)

                        fun turnPage(dir: Int) {
                            val vh = listState.layoutInfo.viewportSize.height.toFloat()
                            if (vh <= 0f || rows.isEmpty()) return
                            scope.launch {
                                val effectiveW = minOf(contentWidthPx.toFloat(), maxReadWidthPx)
                                val textW = (effectiveW - estHpadPx * 2).coerceAtLeast(estFontPx)
                                val charsPerLine = (textW / estFontPx).coerceAtLeast(1f)
                                val fromRows = (listState.firstVisibleItemIndex - extraHeadItems).coerceIn(0, rows.size - 1)
                                val targetRows = PageTurn.target(
                                    rows = rows,
                                    fromRows = fromRows,
                                    dir = dir,
                                    budgetPx = vh * 0.88f,
                                    charsPerLine = charsPerLine,
                                    lineHpx = estLineHpx,
                                    gapPx = estGapPx,
                                    textW = textW,
                                    extraHeightPx = { row ->
                                        if (row is ReadRow.Para) {
                                            val unit = anchorById[row.p.id]
                                            val note = unit?.let { u ->
                                                notesByParaIds[ParaIdsCodec.encode(u.members.map { it.id })]
                                                    ?.takeIf { NotePlanner.isCurrentNote(it.promptVersion) && it.friendly.isNotBlank() }
                                            }
                                            if (note != null) {
                                                val approxChars = note.title.length + note.friendly.length +
                                                    (note.analogy?.length ?: 0) + (note.memoryHook?.length ?: 0) + 40
                                                val cardLinePx = estLineHpx * 0.9f
                                                ceil(approxChars / charsPerLine).coerceAtLeast(4f) * cardLinePx + estGapPx * 3f
                                            } else 0f
                                        } else 0f
                                    },
                                )
                                listState.animateScrollToItem((targetRows + extraHeadItems).coerceAtLeast(0))
                            }
                        }

                        DisposableEffect(volumeKey, chapterId) {
                            val hook: (Int) -> Boolean = { dir -> turnPage(dir); true }
                            if (volumeKey) app.volumeKeyTurnHook = hook
                            onDispose {
                                if (app.volumeKeyTurnHook === hook) app.volumeKeyTurnHook = null
                            }
                        }

                        fun handleBodyTap(pos: Offset, refWidthPx: Float = contentWidthPx.toFloat()) {
                            if (!pageMode && !fingerTrace) {
                                chromeVisible = !chromeVisible
                                return
                            }
                            when {
                                refWidthPx <= 0f -> chromeVisible = !chromeVisible
                                pos.x < refWidthPx / 3f -> turnPage(-1)
                                pos.x > refWidthPx * 2f / 3f -> turnPage(1)
                                else -> chromeVisible = !chromeVisible
                            }
                        }

                        LaunchedEffect(highlight, rows) {
                            if (highlight != null && rows.isNotEmpty()) {
                                findHighlightIndex(paragraphs, highlight)?.let { paraIdx ->
                                    val pid = paragraphs.getOrNull(paraIdx)?.id
                                    if (pid != null) {
                                        rows.indexOfFirst { it is ReadRow.Para && it.p.id == pid }
                                            .takeIf { it >= 0 }
                                            ?.let { listState.animateScrollToItem(it + extraHeadItemsLatest) }
                                    }
                                }
                            }
                        }

                        LaunchedEffect(scrollParaId, rows) {
                            if (scrollParaId >= 0 && rows.isNotEmpty()) {
                                rows.indexOfFirst { it is ReadRow.Para && it.p.id == scrollParaId }
                                    .takeIf { it >= 0 }
                                    ?.let { listState.scrollToItem(it + extraHeadItemsLatest) }
                            }
                        }

                        val savedParaIdx = chapter?.lastReadParaIdx
                        LaunchedEffect(chapter?.id, rows) {
                            if (freshOpen) {
                                if (savedParaIdx != null && savedParaIdx > 0) {
                                    vm.resetLastReadParaIfFresh()
                                }
                            } else if (scrollParaId < 0 && highlight.isNullOrBlank() && savedParaIdx != null && rows.isNotEmpty()) {
                                val pid = paragraphs.firstOrNull { it.idx == savedParaIdx }?.id
                                if (pid != null) {
                                    rows.indexOfFirst { it is ReadRow.Para && it.p.id == pid }
                                        .takeIf { it >= 0 }
                                        ?.let { listState.scrollToItem(it + extraHeadItemsLatest) }
                                }
                            }
                        }

                        val latestParagraphs by rememberUpdatedState(paragraphs)
                        LaunchedEffect(listState, rows) {
                            snapshotFlow { listState.isScrollInProgress }
                                .filter { !it }
                                .collect {
                                    val paraIdx = listState.layoutInfo.visibleItemsInfo.firstNotNullOfOrNull { info ->
                                        (info.key as? String)?.takeIf { k -> k.startsWith("p") }
                                            ?.removePrefix("p")?.toLongOrNull()
                                            ?.let { pid -> latestParagraphs.firstOrNull { p -> p.id == pid }?.idx }
                                    } ?: return@collect
                                    vm.saveLastReadPara(paraIdx)
                                }
                        }

                        LaunchedEffect(vm.ttsParaId) {
                            val pid = vm.ttsParaId ?: return@LaunchedEffect
                            val rowIdx = rows.indexOfFirst { it is ReadRow.Para && it.p.id == pid }
                            if (rowIdx >= 0) {
                                val itemIdx = rowIdx + extraHeadItemsLatest
                                val inView = listState.layoutInfo.visibleItemsInfo.any { it.index == itemIdx }
                                if (!inView) listState.animateScrollToItem(itemIdx)
                            }
                        }

                        fun currentVisibleParaId(): Long =
                            listState.layoutInfo.visibleItemsInfo.firstNotNullOfOrNull { info ->
                                (info.key as? String)?.takeIf { k -> k.startsWith("p") }
                                    ?.removePrefix("p")?.toLongOrNull()
                            } ?: -1L

                        fun recordJumpBack() {
                            ReadJumpBack.chapterId = chapterId
                            ReadJumpBack.paraId = currentVisibleParaId()
                            ReadJumpBack.chapterTitle = chapter?.title.orEmpty()
                        }

                        fun addBookmarkAtCurrent() {
                            val para = listState.layoutInfo.visibleItemsInfo.firstNotNullOfOrNull { info ->
                                (info.key as? String)?.takeIf { k -> k.startsWith("p") }
                                    ?.removePrefix("p")?.toLongOrNull()
                                    ?.let { pid -> paragraphs.firstOrNull { p -> p.id == pid } }
                            } ?: return
                            val bid = bookIdForMark ?: return
                            vm.addBookmark(bid, para)
                        }

                        fun openBookmark(bm: com.studyfriend.app.data.db.BookmarkWithChapter) {
                            if (!isExpanded) vm.closeCompanion()
                            scope.launch {
                                val pid = vm.resolveBookmarkParaId(bm.bookmark.chapterId, bm.bookmark.paraIdx)
                                if (bm.bookmark.chapterId == chapterId) {
                                    if (pid >= 0) {
                                        rows.indexOfFirst { it is ReadRow.Para && it.p.id == pid }
                                            .takeIf { it >= 0 }
                                            ?.let { listState.scrollToItem(it + extraHeadItemsLatest) }
                                    }
                                } else {
                                    recordJumpBack()
                                    onOpenChapter(bm.bookmark.chapterId, pid)
                                }
                            }
                        }

                        fun openMemo(m: com.studyfriend.app.data.db.ParaMemoWithChapter) {
                            if (!isExpanded) vm.closeCompanion()
                            scope.launch {
                                if (m.memo.chapterId == chapterId) {
                                    rows.indexOfFirst { it is ReadRow.Para && it.p.id == m.memo.paraId }
                                        .takeIf { it >= 0 }
                                        ?.let { listState.scrollToItem(it + extraHeadItemsLatest) }
                                } else {
                                    recordJumpBack()
                                    onOpenChapter(m.memo.chapterId, m.memo.paraId)
                                }
                            }
                        }

                        // 主阅读区 + 平板右侧伴读分栏（宽屏 >=840dp 开启分栏对照）
                        Row(Modifier.fillMaxWidth().weight(1f)) {
                            // 左侧：正文列表 + TTS 悬浮条 + 回位 chip + 底部 2dp 进度线
                            Column(Modifier.weight(1f).fillMaxHeight()) {
                                val bodyTapWidthPx = minOf(contentWidthPx.toFloat(), maxReadWidthPx)
                                LazyColumn(
                                    state = listState,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .weight(1f)
                                        .onSizeChanged { contentWidthPx = it.width }
                                        .pointerInput(fingerTrace) {
                                            if (!fingerTrace) return@pointerInput
                                            val gate = FingerTraceGate(viewConfiguration.touchSlop * 3f)
                                            awaitEachGesture {
                                                gate.reset()
                                                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                                var lastPos = down.position
                                                var total = 0f
                                                while (true) {
                                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                                    if (event.changes.count { it.pressed } >= 2) gate.noteSecondPointerDown()
                                                    val main = event.changes.firstOrNull { it.id == down.id }
                                                    if (main != null && main.pressed) {
                                                        total += (main.position - lastPos).getDistance()
                                                        lastPos = main.position
                                                    }
                                                    if (gate.shouldBlock(total) && !selectionDraggingLatest) {
                                                        event.changes.forEach { it.consume() }
                                                    }
                                                    if (event.changes.none { it.pressed }) break
                                                }
                                            }
                                        }
                                        .pointerInput(pageMode) {
                                            if (!pageMode) return@pointerInput
                                            var totalDrag = 0f
                                            detectHorizontalDragGestures(
                                                onDragStart = { totalDrag = 0f },
                                                onDragEnd = {
                                                    val threshold = size.width / 6f
                                                    when {
                                                        totalDrag < -threshold -> turnPage(1)
                                                        totalDrag > threshold -> turnPage(-1)
                                                    }
                                                },
                                            ) { change, dragAmount ->
                                                change.consume()
                                                totalDrag += dragAmount
                                            }
                                        }
                                        .pointerInput(Unit) { detectTapGestures(onTap = { handleBodyTap(it) }) },
                                ) {
                                    item(key = "chapter-hero") {
                                        ReadableWidthBox {
                                            val heroTitle = chapter?.title.orEmpty().ifBlank { "阅读" }
                                            val parts = remember(heroTitle) { ParaHeadings.splitChapterTitle(heroTitle) }
                                            ChapterHero(kicker = parts.kicker, title = parts.title)
                                        }
                                    }
                                    if (vm.gistExpanded && !chapter?.gist.isNullOrBlank()) {
                                        item(key = "gist-card") {
                                            ReadableWidthBox {
                                                GistCard(
                                                    gist = chapter?.gist.orEmpty(),
                                                    keyTermsJson = chapter?.keyTermsJson,
                                                )
                                            }
                                        }
                                    }
                                    itemsIndexed(rows, key = { _, row ->
                                        when (row) {
                                            is ReadRow.Para -> "p${row.p.id}"
                                            is ReadRow.Fig -> "f${row.f.id}"
                                        }
                                    }) { _, row ->
                                        ReadableWidthBox {
                                            when (row) {
                                                is ReadRow.Para -> {
                                                    Column(Modifier.fillMaxWidth()) {
                                                        ParaRow(
                                                            p = row.p,
                                                            fontSize = vm.readFontSize,
                                                            lineHeightMult = vm.readLineHeight,
                                                            selectedRange = vm.selection?.takeIf { it.paraId == row.p.id }?.range,
                                                            ttsActive = vm.ttsParaId == row.p.id,
                                                            hasMemo = memosByParaId.containsKey(row.p.id),
                                                            onOpenMemo = { vm.openMemoDetail(row.p.id) },
                                                            onLongPress = { range, anchor ->
                                                                vm.updateSelection(TextSelection(row.p.id, range, anchor))
                                                            },
                                                            onSelectionChange = { range ->
                                                                vm.updateSelection(
                                                                    vm.selection?.takeIf { it.paraId == row.p.id }?.copy(range = range),
                                                                )
                                                            },
                                                            onAnchorChange = { anchor ->
                                                                vm.updateSelection(vm.selection?.copy(anchor = anchor))
                                                            },
                                                            onDragStateChange = { vm.updateSelectionDragging(it) },
                                                            onTap = { pos ->
                                                                if ((vm.ttsState is TtsState.Speaking || vm.ttsState is TtsState.Paused) &&
                                                                    row.p.id == vm.ttsParaId
                                                                ) {
                                                                    vm.pauseOrResumeTts()
                                                                } else {
                                                                    handleBodyTap(pos, bodyTapWidthPx)
                                                                }
                                                            },
                                                        )
                                                        val unit = anchorById[row.p.id]
                                                        if (unit != null) {
                                                            val note = notesByParaIds[ParaIdsCodec.encode(unit.members.map { it.id })]
                                                                ?.takeIf { NotePlanner.isCurrentNote(it.promptVersion) && it.friendly.isNotBlank() }
                                                            NoteCard(
                                                                note = note,
                                                                generating = note == null && noteRunningThis,
                                                                onReNote = { n ->
                                                                    vm.openReNote(n, unit.members.joinToString("\n") { it.text })
                                                                },
                                                                onJumpPara = { pid ->
                                                                    scope.launch {
                                                                        rows.indexOfFirst { it is ReadRow.Para && it.p.id == pid }
                                                                            .takeIf { it >= 0 }
                                                                            ?.let { listState.animateScrollToItem(it + extraHeadItemsLatest) }
                                                                    }
                                                                },
                                                            )
                                                        }
                                                    }
                                                }
                                                is ReadRow.Fig -> FigureRow(
                                                    f = row.f,
                                                    filesRoot = filesRoot,
                                                    visionDonePages = vm.visionDonePages,
                                                    onOpenPreview = { vm.openPreviewFigure(row.f) },
                                                    onBodyTap = if (pageMode || fingerTrace) {
                                                        { pos -> handleBodyTap(pos, bodyTapWidthPx) }
                                                    } else null,
                                                )
                                            }
                                        }
                                    }
                                    nextChapter?.let { nc ->
                                        item(key = "next-chapter") {
                                            ReadableWidthBox {
                                                NextChapterCard(title = nc.title, onClick = { onOpenChapter(nc.id, -1L) })
                                            }
                                        }
                                    }
                                    item { Spacer(Modifier.height(32.dp)) }
                                }

                                val ttsUi = vm.ttsState
                                AnimatedVisibility(
                                    visible = ttsUi is TtsState.Speaking || ttsUi is TtsState.Preparing || ttsUi is TtsState.Paused,
                                ) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.Center,
                                    ) {
                                        Surface(
                                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                            shape = RoundedCornerShape(20.dp),
                                            shadowElevation = 6.dp,
                                        ) {
                                            Row(
                                                Modifier.padding(start = 4.dp, end = 12.dp, top = 2.dp, bottom = 2.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                IconButton(onClick = { vm.jumpTts(-1) }, modifier = Modifier.size(36.dp)) {
                                                    TtsPrevParaGlyph(tint = MaterialTheme.colorScheme.primary)
                                                }
                                                IconButton(
                                                    onClick = { vm.pauseOrResumeTts() },
                                                    modifier = Modifier
                                                        .size(36.dp)
                                                        .semantics {
                                                            contentDescription = if (ttsUi is TtsState.Paused) "继续朗读" else "暂停朗读"
                                                        },
                                                ) {
                                                    if (ttsUi is TtsState.Paused) {
                                                        Icon(
                                                            Icons.Filled.PlayArrow,
                                                            contentDescription = "继续朗读",
                                                            tint = MaterialTheme.colorScheme.primary,
                                                            modifier = Modifier.size(22.dp),
                                                        )
                                                    } else {
                                                        TtsPauseGlyph(tint = MaterialTheme.colorScheme.primary)
                                                    }
                                                }
                                                IconButton(onClick = { vm.jumpTts(1) }, modifier = Modifier.size(36.dp)) {
                                                    TtsNextParaGlyph(tint = MaterialTheme.colorScheme.primary)
                                                }
                                                IconButton(
                                                    onClick = { vm.stopTts() },
                                                    modifier = Modifier
                                                        .size(36.dp)
                                                        .semantics { contentDescription = "停止朗读" },
                                                ) {
                                                    TtsStopGlyph(tint = MaterialTheme.colorScheme.primary)
                                                }
                                                val otherChapterHint = vm.ttsSession
                                                    ?.takeIf {
                                                        it.sourceKind == TtsSourceKind.CHAPTER_BODY &&
                                                            it.chapterId != chapterId &&
                                                            it.chapterTitle.isNotBlank()
                                                    }
                                                    ?.let { "正在朗读：${it.chapterTitle} · " }
                                                    .orEmpty()
                                                Text(
                                                    otherChapterHint + when (val s = ttsUi) {
                                                        is TtsState.Speaking -> "句 ${s.sentenceIdx + 1}/${s.total}"
                                                        is TtsState.Paused -> "已暂停 ${s.sentenceIdx + 1}/${s.total}"
                                                        else -> "正在准备…"
                                                    },
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = readingTheme?.secondary ?: MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                }

                                val readFrac by remember {
                                    derivedStateOf {
                                        val n = listState.layoutInfo.totalItemsCount
                                        if (n > 1) (listState.firstVisibleItemIndex / (n - 1f)).coerceIn(0f, 1f) else 0f
                                    }
                                }
                                val jumpBack = remember(chapterId) {
                                    ReadJumpBack.takeIf { it.chapterId > 0 && it.paraId > 0 && it.chapterId != chapterId }
                                }
                                AnimatedVisibility(visible = chromeVisible && jumpBack != null) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.Center,
                                    ) {
                                        Surface(
                                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                            shape = RoundedCornerShape(20.dp),
                                            shadowElevation = 6.dp,
                                            modifier = Modifier
                                                .padding(bottom = 6.dp)
                                                .clickable {
                                                    val jb = jumpBack ?: return@clickable
                                                    val cid = jb.chapterId
                                                    val pid = jb.paraId
                                                    ReadJumpBack.clear()
                                                    onOpenChapter(cid, pid)
                                                },
                                        ) {
                                            Row(
                                                Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                Icon(
                                                    Icons.Filled.Refresh,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(15.dp),
                                                )
                                                Text(
                                                    buildString {
                                                        append("回到刚才的位置")
                                                        jumpBack?.chapterTitle?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
                                                    },
                                                    style = MaterialTheme.typography.labelMedium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.widthIn(max = 300.dp),
                                                )
                                            }
                                        }
                                    }
                                }

                                AnimatedVisibility(visible = chromeVisible) {
                                    LinearProgressIndicator(
                                        progress = { readFrac },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(2.dp),
                                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f),
                                        trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                    )
                                }
                            }

                            // 右侧：平板伴读分栏（≥840dp）
                            val pane = vm.companionPane
                            AnimatedVisibility(
                                visible = isExpanded && pane !is ReadCompanionPane.None,
                                enter = fadeIn(tween(180)) + expandHorizontally(tween(180)),
                                exit = fadeOut(tween(160)) + shrinkHorizontally(tween(160)),
                            ) {
                                Row(Modifier.fillMaxHeight()) {
                                    VerticalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
                                    Surface(
                                        color = readingTheme?.cardBg ?: MaterialTheme.colorScheme.surfaceContainerLow,
                                        modifier = Modifier
                                            .width(380.dp)
                                            .fillMaxHeight()
                                            .testTag("read_companion_pane"),
                                    ) {
                                        Column(Modifier.fillMaxSize()) {
                                            ReadCompanionHeader(
                                                pane = pane,
                                                onSwitchToc = { vm.openToc() },
                                                onClose = { vm.closeCompanion() },
                                            )
                                            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
                                            when (pane) {
                                                is ReadCompanionPane.Toc -> ReadTocSheetContent(
                                                    chapters = tocChapters,
                                                    currentChapterId = chapterId,
                                                    bookmarks = bookmarks,
                                                    memos = bookMemos,
                                                    memoTab = pane.memoTab,
                                                    onTabChange = { vm.setTocTab(it) },
                                                    onOpenChapter = { target ->
                                                        if (target != chapterId) recordJumpBack()
                                                        onOpenChapter(target, -1L)
                                                    },
                                                    onAddBookmark = { addBookmarkAtCurrent() },
                                                    onOpenBookmark = { openBookmark(it) },
                                                    onDeleteBookmark = { vm.deleteBookmark(it.bookmark.id) },
                                                    onOpenMemo = { openMemo(it) },
                                                    onDeleteMemo = { vm.deleteMemo(it.memo.id) },
                                                    onDismiss = { vm.closeCompanion() },
                                                    onOpenSearch = bookIdForMark?.let { bid -> { onOpenSearch(bid) } },
                                                    onOpenBookDetail = bookIdForMark?.let { bid -> { onOpenBookDetail(bid) } },
                                                    isSidePanel = true,
                                                    onResolveDoubt = { id, res -> vm.resolveDoubt(id, res) },
                                                    onOpenBatchDoubts = { vm.openDoubtBatch() },
                                                )
                                                is ReadCompanionPane.QuickQa -> QuickQaContent(
                                                    ctx = pane.target.ctx,
                                                    defaultQuestion = pane.target.defaultQuestion,
                                                    onClose = { vm.closeCompanion() },
                                                    onOpenSettings = onOpenSettings,
                                                    guessMode = pane.target.guessMode,
                                                    isSidePanel = true,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                is ReadCompanionPane.ReNote -> ReNoteContent(
                                                    note = pane.note,
                                                    paragraphText = pane.paragraphText,
                                                    onClose = { vm.closeCompanion() },
                                                    onOpenSettings = onOpenSettings,
                                                    isSidePanel = true,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                ReadCompanionPane.None -> Unit
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // 划词浮条
                        vm.selection?.let { sel ->
                            val selPara = paragraphs.firstOrNull { it.id == sel.paraId }
                            if (selPara != null && selPara.text.isNotEmpty() &&
                                sel.range.last < selPara.text.length && !vm.selectionDragging
                            ) {
                                SelectionFloatBar(
                                    anchor = sel.anchor,
                                    boxOrigin = rootOrigin,
                                    onMeaning = {
                                        val noteFriendly = notes.firstOrNull { selPara.id in ParaIdsCodec.decode(it.paraIds) }?.friendly
                                        val target = buildQaTarget(
                                            chapter = chapter,
                                            paragraphs = paragraphs,
                                            para = selPara,
                                            selectionText = selPara.text.substring(sel.range.first, sel.range.last + 1),
                                            question = QuickQa.ASK_MEANING,
                                            bookTitle = vm.bookTitle,
                                            author = vm.bookAuthor,
                                            subject = vm.bookSubject,
                                            existingNote = noteFriendly,
                                        )
                                        vm.openQuickQa(target)
                                    },
                                    onGuess = {
                                        val noteFriendly = notes.firstOrNull { selPara.id in ParaIdsCodec.decode(it.paraIds) }?.friendly
                                        val target = buildQaTarget(
                                            chapter = chapter,
                                            paragraphs = paragraphs,
                                            para = selPara,
                                            selectionText = selPara.text.substring(sel.range.first, sel.range.last + 1),
                                            question = QuickQa.ASK_GUESS_CHECK,
                                            guessMode = true,
                                            bookTitle = vm.bookTitle,
                                            author = vm.bookAuthor,
                                            subject = vm.bookSubject,
                                            existingNote = noteFriendly,
                                        )
                                        vm.openQuickQa(target)
                                    },
                                    onExpandSentence = {
                                        val expanded = SelectionBounds.expandToSentence(selPara.text, sel.range.first, sel.range.last)
                                        vm.updateSelection(sel.copy(range = expanded))
                                    },
                                    onExpandPara = {
                                        vm.updateSelection(sel.copy(range = 0 until selPara.text.length))
                                    },
                                    onMemo = { vm.openMemoDraft(sel) },
                                    onSpeakFrom = {
                                        val idx = ttsParagraphs.indexOfFirst { it.id == sel.paraId }
                                        if (idx >= 0) {
                                            requestNotifyPermission()
                                            vm.updateSelection(null)
                                            vm.startTtsFrom(ttsParagraphs, idx)
                                        }
                                    },
                                    onCopy = {
                                        clipboard.setText(AnnotatedString(selPara.text.substring(sel.range.first, sel.range.last + 1)))
                                        vm.updateSelection(null)
                                    },
                                    onDismiss = { vm.updateSelection(null) },
                                )
                            }
                        }

                        // 窄屏弹层出口（非宽屏时，伴读状态映射为对应 ModalBottomSheet）
                        if (!isExpanded) {
                            when (val pane = vm.companionPane) {
                                is ReadCompanionPane.Toc -> ReadTocSheet(
                                    chapters = tocChapters,
                                    currentChapterId = chapterId,
                                    bookmarks = bookmarks,
                                    memos = bookMemos,
                                    onOpenChapter = { target ->
                                        vm.closeCompanion()
                                        if (target != chapterId) recordJumpBack()
                                        onOpenChapter(target, -1L)
                                    },
                                    onAddBookmark = { addBookmarkAtCurrent() },
                                    onOpenBookmark = { openBookmark(it) },
                                    onDeleteBookmark = { vm.deleteBookmark(it.bookmark.id) },
                                    onOpenMemo = { openMemo(it) },
                                    onDeleteMemo = { vm.deleteMemo(it.memo.id) },
                                    onDismiss = { vm.closeCompanion() },
                                    onOpenSearch = bookIdForMark?.let { bid ->
                                        { vm.closeCompanion(); onOpenSearch(bid) }
                                    },
                                    onOpenBookDetail = bookIdForMark?.let { bid ->
                                        { vm.closeCompanion(); onOpenBookDetail(bid) }
                                    },
                                    onResolveDoubt = { id, res -> vm.resolveDoubt(id, res) },
                                    onOpenBatchDoubts = {
                                        vm.closeCompanion()
                                        vm.openDoubtBatch()
                                    },
                                )
                                is ReadCompanionPane.QuickQa -> QuickQaSheet(
                                    ctx = pane.target.ctx,
                                    defaultQuestion = pane.target.defaultQuestion,
                                    onDismiss = { vm.closeCompanion() },
                                    onOpenSettings = onOpenSettings,
                                    guessMode = pane.target.guessMode,
                                )
                                is ReadCompanionPane.ReNote -> ReNoteSheet(
                                    note = pane.note,
                                    paragraphText = pane.paragraphText,
                                    onDismiss = { vm.closeCompanion() },
                                    onOpenSettings = onOpenSettings,
                                )
                                ReadCompanionPane.None -> Unit
                            }
                        }
                    } // Column
                } // CompositionLocalProvider(LocalContentColor)
            } // Box

            if (vm.showFontSheet) {
                FontSizeSheet(
                    fontSize = vm.readFontSize,
                    lineHeightMult = vm.readLineHeight,
                    pageMode = pageMode,
                    onPageModeChange = { vm.savePageMode(it) },
                    fingerTrace = fingerTrace,
                    onFingerTraceChange = { vm.saveFingerTrace(it) },
                    themeId = readThemeId,
                    onThemeChange = { vm.saveTheme(it) },
                    volumeKey = volumeKey,
                    onVolumeKeyChange = { vm.saveVolumeKey(it) },
                    fontFamilyId = readFontFamilyId,
                    onFontFamilyChange = { vm.saveFontFamily(it) },
                    brightness = vm.readBrightness,
                    onBrightnessChange = { vm.updateBrightnessPreview(it) },
                    onChange = { size, line -> vm.updateFontAndLineHeight(size, line) },
                    onDismiss = { vm.closeFontSheetAndSave() },
                )
            }

            vm.previewFigure?.let { f ->
                FigurePreviewDialog(f = f, filesRoot = filesRoot, onDismiss = { vm.dismissPreviewFigure() })
            }

            vm.memoDraft?.let { draft ->
                val draftPara = paragraphs.firstOrNull { it.id == draft.paraId }
                if (draftPara == null || draft.range.last >= draftPara.text.length) {
                    vm.dismissMemoDraft()
                } else {
                    val quote = draftPara.text.substring(draft.range.first, draft.range.last + 1)
                    MemoDraftDialog(
                        quote = quote,
                        onSave = { text, doubt ->
                            val bid = bookIdForMark
                            if (bid != null) {
                                vm.saveMemo(bid, draft.paraId, draftPara.idx, quote, text, doubt)
                            }
                            vm.dismissMemoDraft()
                        },
                        onDismiss = { vm.dismissMemoDraft() },
                    )
                }
            }

            vm.memoDetailParaId?.let { pid ->
                val list = memosByParaId[pid].orEmpty()
                if (list.isEmpty()) {
                    vm.dismissMemoDetail()
                } else {
                    ParaMemosDialog(
                        memos = list,
                        onDelete = { vm.deleteMemo(it) },
                        onDismiss = { vm.dismissMemoDetail() },
                    )
                }
            }

            if (vm.showDoubtBatch) {
                val batchItems = bookMemos
                    .filter { it.memo.kind == ParaMemoEntity.KIND_DOUBT && !it.memo.resolved }
                    .map { m ->
                        DoubtBatchAssistant.DoubtItem(
                            id = m.memo.id,
                            bookTitle = vm.bookTitle,
                            chapterTitle = m.chapterTitle,
                            quote = m.memo.quote,
                            question = m.memo.text,
                        )
                    }
                DoubtBatchDialog(
                    items = batchItems,
                    onDismiss = { vm.dismissDoubtBatch() },
                )
            }
        } // CompositionLocalProvider
    } // MaterialTheme
}

@Composable
private fun ReadCompanionHeader(
    pane: ReadCompanionPane,
    onSwitchToc: () -> Unit,
    onClose: () -> Unit,
) {
    val title = when (pane) {
        is ReadCompanionPane.Toc -> "目录与笔记"
        is ReadCompanionPane.QuickQa -> "随手问"
        is ReadCompanionPane.ReNote -> "换个讲法"
        ReadCompanionPane.None -> ""
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f),
        )
        if (pane !is ReadCompanionPane.Toc) {
            TextButton(onClick = onSwitchToc) { Text("目录") }
        }
        IconButton(
            onClick = onClose,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                Icons.Filled.Close,
                contentDescription = "关闭伴读面板",
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/** 随手问上下文组装：章标题/要点 + 选中文字 + 所在段全文 + 前后段 */
internal fun buildQaTarget(
    chapter: ChapterEntity?,
    paragraphs: List<ParagraphEntity>,
    para: ParagraphEntity,
    selectionText: String,
    question: String,
    guessMode: Boolean = false,
    bookTitle: String = "",
    author: String = "",
    subject: String = com.studyfriend.app.data.db.DbValues.SUBJECT_LAW,
    existingNote: String? = null,
): QaTarget = QaTarget(
    ctx = QuickQa.Ctx(
        chapterTitle = chapter?.title.orEmpty(),
        gist = chapter?.gist,
        selection = selectionText,
        paragraph = para.text,
        prev = paragraphs.firstOrNull { it.idx == para.idx - 1 }?.text,
        next = paragraphs.firstOrNull { it.idx == para.idx + 1 }?.text,
        bookId = chapter?.bookId ?: -1L,
        chapterId = chapter?.id ?: -1L,
        bookTitle = bookTitle,
        author = author,
        existingNote = existingNote,
        subject = subject,
    ),
    defaultQuestion = question,
    guessMode = guessMode,
)

/** 阅读入账结转数学（批A）：(历史零头 + 本次时长) → (入账分钟数, 新零头)。floor 取整不透支 */
internal fun readingFlushMath(pendingMs: Long, elapsedMs: Long): Pair<Int, Long> {
    val total = pendingMs + elapsedMs
    require(total >= 0) { "计时时长为负" }
    return ((total / 60000L).toInt()) to (total % 60000L)
}

/** 暂停图形（第九波）：两根竖条——material-icons-core 没有暂停图标 */
@Composable
internal fun TtsPauseGlyph(tint: Color) {
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Box(
            Modifier
                .size(width = 4.dp, height = 15.dp)
                .background(tint, RoundedCornerShape(1.5.dp)),
        )
        Box(
            Modifier
                .size(width = 4.dp, height = 15.dp)
                .background(tint, RoundedCornerShape(1.5.dp)),
        )
    }
}

/** 停止图形（第九波）：实心小方块 */
@Composable
internal fun TtsStopGlyph(tint: Color) {
    Box(
        Modifier
            .size(12.dp)
            .background(tint, RoundedCornerShape(2.dp)),
    )
}

/** 上一段图形（起点朗读轮）：竖线+尖朝左三角 */
@Composable
internal fun TtsPrevParaGlyph(tint: Color) {
    Canvas(Modifier.size(16.dp)) {
        drawLine(
            tint,
            Offset(size.width * 0.24f, size.height * 0.15f),
            Offset(size.width * 0.24f, size.height * 0.85f),
            strokeWidth = size.width * 0.14f,
        )
        drawPath(prevParaTriangle(size, pointingLeft = true), tint)
    }
}

/** 下一段图形（起点朗读轮）：尖朝右三角+竖线 */
@Composable
internal fun TtsNextParaGlyph(tint: Color) {
    Canvas(Modifier.size(16.dp)) {
        drawPath(prevParaTriangle(size, pointingLeft = false), tint)
        drawLine(
            tint,
            Offset(size.width * 0.76f, size.height * 0.15f),
            Offset(size.width * 0.76f, size.height * 0.85f),
            strokeWidth = size.width * 0.14f,
        )
    }
}

private fun prevParaTriangle(size: Size, pointingLeft: Boolean): Path = Path().apply {
    val tipX = if (pointingLeft) size.width * 0.30f else size.width * 0.70f
    val backX = if (pointingLeft) size.width * 0.82f else size.width * 0.18f
    moveTo(backX, size.height * 0.15f)
    lineTo(tipX, size.height * 0.5f)
    lineTo(backX, size.height * 0.85f)
    close()
}
