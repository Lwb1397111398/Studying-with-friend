package com.studyfriend.app.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.BookRepository
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.BookProgress
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.VisionProgress
import com.studyfriend.app.data.study.BookAnalysisBadge
import com.studyfriend.app.data.study.BookAnalysisState
import com.studyfriend.app.data.study.BookAnalysisSummary
import com.studyfriend.app.data.study.computeShelfAnalysisStatus
import com.studyfriend.app.data.vision.VisionScheduler
import com.studyfriend.app.ui.components.rememberNotificationPermissionRequester
import com.studyfriend.app.ui.theme.AdaptiveDimens
import com.studyfriend.app.ui.theme.LocalWindowWidthSizeClass
import com.studyfriend.app.ui.theme.WindowWidthSizeClass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 封面色板（上→下渐变）：低饱和书房色，与米白纸感主题协调；按 book.id 稳定取色，同一本书永远同色 */
private val COVER_PALETTES = listOf(
    Color(0xFF41608C) to Color(0xFF2C4465), // 藏青
    Color(0xFF56806F) to Color(0xFF3A5B4E), // 墨绿
    Color(0xFFA56868) to Color(0xFF7F4B4B), // 绛红
    Color(0xFF8D6E50) to Color(0xFF6B503A), // 茶棕
    Color(0xFF776089) to Color(0xFF584666), // 藕紫
    Color(0xFF5B7A8C) to Color(0xFF425B69), // 黛蓝
    Color(0xFFB08968) to Color(0xFF8C6A4A), // 驼色
    Color(0xFF7A8A70) to Color(0xFF5C6B54), // 橄榄
)

/**
 * 进程级书单缓存（体验优化轮旋转 Bug 修复）：旋转/主题切换等场景会重建 Activity，
 * Room Flow 重新收集前的首帧窗口期里 collectAsState 拿到的是 initialValue——真机大库
 * 慢盘时窗口期肉眼可见（书架空白）。进程存活期间静态字段不会丢，重建首帧直接用
 * 上一次的书单渲染，Room 重发后无缝刷新。
 */
private var cachedShelfBooks: List<BookEntity>? = null

@Composable
fun ShelfScreen(
    onImport: () -> Unit,
    // 体验优化轮：点书直达上次阅读位置——有阅读记忆（status=READY 且 lastReadChapterId
    // 非空）直接进阅读页并恢复到段；没读过的书才进章目录页挑选。整本 BookEntity 传出
    onOpenBook: (BookEntity) -> Unit = {},
    onContinueRead: (chapterId: Long) -> Unit = {},
    // 长按菜单「查看章节目录」：章目录页仍有全书搜索/总览入口
    onOpenChapters: (bookId: Long) -> Unit = {},
    onOpenGlobalSearch: () -> Unit = {},
) {
    val app = LocalContext.current.applicationContext as StudyApp
    val repo = remember { BookRepository(app.database, app.filesDir) }
    // 旋转修复：initialValue 取进程缓存，重建首帧即有书；Room 重发后照常刷新并回写缓存
    val books by repo.shelfFlow().collectAsStateWithLifecycle(initialValue = cachedShelfBooks)
    LaunchedEffect(books) { books?.let { cachedShelfBooks = it } }
    // v7 全书架进度（已读 x/y 章）：书卡进度条数据源
    val progressAll by app.database.bookDao().progressAllFlow()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val progressByBook = remember(progressAll) { progressAll.associateBy { it.id } }
    // v7 继续读：最近在读的书（getAllFlow 已按 lastReadAt DESC 排序）
    val continueBook = books?.firstOrNull { it.lastReadAt != null && it.lastReadChapterId != null }
    var continueChapterTitle by remember { mutableStateOf("") }
    LaunchedEffect(continueBook?.lastReadChapterId) {
        val cid = continueBook?.lastReadChapterId ?: return@LaunchedEffect
        continueChapterTitle = app.database.chapterDao().byIdOnce(cid)?.title.orEmpty()
    }
    // 书架复习徽标（M6 计划 §3.3）：待复习章数角标；now 进页固化
    val now = remember { System.currentTimeMillis() }
    val dueCounts by repo.dueCountByBookFlow(now).collectAsStateWithLifecycle(initialValue = emptyList())
    val dueByBook = remember(dueCounts) { dueCounts.associate { it.bookId to it.cnt } }
    // 视觉增强徽标（OPT-F）：后台转写进度 "视觉增强 x/y"，有队列的书才显示
    val visionProgress by repo.visionProgressFlow().collectAsStateWithLifecycle(initialValue = emptyList())
    val visionByBook = remember(visionProgress) { visionProgress.associate { it.bookId to it } }
    // 书架 AI 分析完成度与一键自动读书队列状态
    val analysisRows by app.database.chapterDao().allLevel1AnalysisRowsFlow()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val analysisByBook = remember(books, analysisRows) {
        computeShelfAnalysisStatus(books.orEmpty(), analysisRows)
    }
    val analysisState by produceState<BookAnalysisState>(BookAnalysisState.Idle) {
        app.bookAnalysisRunner.state.collect { withContext(Dispatchers.Main) { value = it } }
    }
    val aiPaused by produceState(false) {
        app.aiPauseController.paused.collect { withContext(Dispatchers.Main) { value = it } }
    }
    val inFlightCount by produceState(0) {
        app.aiPauseController.inFlightCount.collect { withContext(Dispatchers.Main) { value = it } }
    }
    val requestNotifyPermission = rememberNotificationPermissionRequester()
    var showAutoReadConfirm by remember { mutableStateOf(false) }
    var selectedAutoReadIds by remember { mutableStateOf<List<Long>>(emptyList()) }
    // 长按菜单（v7 重命名/删除）：数据层 removeBook 已有，重命名走 bookDao.update
    var pendingDelete by remember { mutableStateOf<BookEntity?>(null) }
    var pendingRename by remember { mutableStateOf<BookEntity?>(null) }
    var menuFor by remember { mutableStateOf<BookEntity?>(null) }
    var renameInput by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    Box(Modifier.fillMaxSize()) {
        val list = books
        when {
            // 首帧加载中且没有缓存可画：给个安静的加载圈，不再整屏空白
            list == null -> Box(
                Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) { CircularProgressIndicator() }
            list.isEmpty() -> EmptyState(
                title = "书架还是空的",
                // 实景体验轮：格式列全——支持 TXT、Markdown、DOCX、PDF、Kit 图包
                subtitle = "点右下角 + 导入 TXT / MD / DOCX / PDF 或 Kit 图包，开始和搭子一起读书",
                icon = Icons.Filled.Add,
            )
            else -> BookShelf(
                list, dueByBook, visionByBook, progressByBook,
                analysisByBook = analysisByBook,
                analysisState = analysisState,
                aiPaused = aiPaused,
                inFlightCount = inFlightCount,
                continueBook = continueBook?.takeIf { it.status == DbValues.BOOK_READY },
                continueChapterTitle = continueChapterTitle,
                onContinueRead = onContinueRead,
                onOpenBook = onOpenBook,
                onMenu = { menuFor = it },
                onOpenGlobalSearch = onOpenGlobalSearch,
                onOpenAutoRead = { pending ->
                    selectedAutoReadIds = pending.map { it.id }
                    showAutoReadConfirm = true
                },
                onPauseAutoRead = { app.aiPauseController.requestPause() },
                onStopAutoRead = { app.bookAnalysisRunner.stop() },
                onResumeAutoRead = {
                    requestNotifyPermission()
                    app.bookAnalysisRunner.resumeLast()
                },
                onClearAutoRead = { app.bookAnalysisRunner.clearResult() },
            )
        }

        FloatingActionButton(
            onClick = onImport,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(20.dp),
        ) {
            Icon(Icons.Filled.Add, contentDescription = "导入书籍")
        }
    }

    // v7 长按书卡：章节目录 / 重命名 / 删除 / 视觉增强重试（批B） / 取消
    menuFor?.let { book ->
        val vstat = visionByBook[book.id]
        val failedPages = vstat?.failed ?: 0
        val pendingPages = (vstat?.total ?: 0) - (vstat?.done ?: 0) - failedPages
        val ctx = LocalContext.current
        AlertDialog(
            onDismissRequest = { menuFor = null },
            title = { Text("《${book.title}》") },
            text = {
                // 2026-11-15 UI 打磨轮：去掉突兀的「书架共 N 本」计数行，操作按常用度纵排
                Column {
                    // 体验优化轮：点书直达阅读位置后，章目录页从这里进（保留全书搜索/总览入口）
                    if (book.status == DbValues.BOOK_READY) {
                        TextButton(onClick = {
                            menuFor = null
                            onOpenChapters(book.id)
                        }) { Text("查看章节目录") }
                    }
                    Text(
                        "学科提示词模板",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp, bottom = 4.dp),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            DbValues.SUBJECT_LAW to "法学",
                            DbValues.SUBJECT_HUMANITIES to "社科",
                            DbValues.SUBJECT_STEM to "理工",
                        ).forEach { (code, label) ->
                            FilterChip(
                                selected = book.subject == code,
                                onClick = {
                                    scope.launch {
                                        app.database.studyLoopDao().updateBookSubject(
                                            book.id, code, System.currentTimeMillis(),
                                        )
                                    }
                                    menuFor = null
                                },
                                label = { Text(label) },
                            )
                        }
                    }
                    TextButton(onClick = {
                        pendingRename = book
                        renameInput = book.title
                        menuFor = null
                    }) { Text("重命名") }
                    // 导出笔记（第六波）：讲解+批注拼 Markdown 经系统分享——法学生笔记进
                    // Obsidian/微信的出口；无内容 Toast 提示不生成空文件
                    TextButton(onClick = {
                        menuFor = null
                        scope.launch {
                            val r = com.studyfriend.app.data.export.NotesExporter.build(app.database, book, ctx.cacheDir)
                            if (!r.hasContent || r.file == null) {
                                android.widget.Toast.makeText(ctx, r.summary, android.widget.Toast.LENGTH_SHORT).show()
                            } else {
                                val uri = androidx.core.content.FileProvider.getUriForFile(
                                    ctx, "${ctx.packageName}.update", r.file,
                                )
                                val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                    type = "text/markdown"
                                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                                    putExtra(android.content.Intent.EXTRA_SUBJECT, "《${book.title}》读书笔记")
                                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                ctx.startActivity(android.content.Intent.createChooser(send, "导出读书笔记"))
                            }
                        }
                    }) { Text("导出笔记") }
                    if (failedPages > 0) {
                        Text(
                            "视觉增强 ${vstat!!.done}/${vstat.total}，${failedPages} 页失败",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else if (pendingPages > 0) {
                        Text(
                            "待视觉补识别 ${pendingPages} 页（配置视觉模型后自动后台补齐）",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (failedPages > 0 || pendingPages > 0) {
                        TextButton(onClick = {
                            menuFor = null
                            scope.launch {
                                if (app.settingsRepo.buildVisionTranscriber() == null) {
                                    android.widget.Toast.makeText(
                                        ctx, "未配置视觉模型：设置 → 模型页配置后自动补齐", android.widget.Toast.LENGTH_LONG,
                                    ).show()
                                } else {
                                    VisionScheduler.retryFailedByBook(app.database, app, book.id)
                                }
                            }
                        }) { Text(if (failedPages > 0) "重试视觉增强（${failedPages} 页失败）" else "开始视觉补识别") }
                    }
                    TextButton(onClick = {
                        pendingDelete = book
                        menuFor = null
                    }) { Text("删除", color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { menuFor = null }) { Text("取消") }
            },
        )
    }

    // v7 重命名弹层：预填现名，确认即存（title + updatedAt，书架/章节页/总览同步刷新）
    pendingRename?.let { book ->
        AlertDialog(
            onDismissRequest = { pendingRename = null },
            title = { Text("重命名书籍") },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val t = renameInput.trim()
                        pendingRename = null
                        if (t.isNotEmpty() && t != book.title) {
                            scope.launch {
                                app.database.bookDao().update(book.copy(title = t, updatedAt = System.currentTimeMillis()))
                            }
                        }
                    },
                    enabled = renameInput.isNotBlank(),
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { pendingRename = null }) { Text("取消") }
            },
        )
    }

    pendingDelete?.let { book ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除《${book.title}》？") },
            text = { Text("章节、复习记录和插图会一并删除，无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    scope.launch { repo.removeBook(book) }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            },
        )
    }

    if (showAutoReadConfirm) {
        val pendingBooks = remember(books, analysisByBook) {
            books.orEmpty().filter { analysisByBook[it.id]?.needsAnalysis == true }
        }
        AlertDialog(
            onDismissRequest = { showAutoReadConfirm = false },
            title = { Text("一键自动读书") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        "按次计费下将自动跨章合批执行「粗读 → 讲解 → 总结 → 全书总览」，已分析章自动跳过；可在 AI 页随时点「暂停新请求」。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    pendingBooks.forEach { book ->
                        val checked = book.id in selectedAutoReadIds
                        val summary = analysisByBook[book.id]
                        val statusText = when {
                            summary == null -> ""
                            summary.badge == BookAnalysisBadge.UNANALYZED -> "未分析 · 共 ${summary.targetChapters} 章"
                            else -> "已分析 ${summary.summarizedChapters}/${summary.targetChapters} 章"
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    selectedAutoReadIds = if (checked) {
                                        selectedAutoReadIds - book.id
                                    } else {
                                        selectedAutoReadIds + book.id
                                    }
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { on ->
                                    selectedAutoReadIds = if (on) {
                                        (selectedAutoReadIds + book.id).distinct()
                                    } else {
                                        selectedAutoReadIds - book.id
                                    }
                                },
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "《${book.title}》",
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (statusText.isNotEmpty()) {
                                    Text(
                                        statusText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = selectedAutoReadIds.isNotEmpty(),
                    onClick = {
                        val queue = pendingBooks.map { it.id }.filter { it in selectedAutoReadIds }
                        showAutoReadConfirm = false
                        if (queue.isNotEmpty()) {
                            requestNotifyPermission()
                            app.bookAnalysisRunner.startQueue(queue)
                        }
                    },
                ) { Text("开始自动读书（${selectedAutoReadIds.size} 本）") }
            },
            dismissButton = {
                TextButton(onClick = { showAutoReadConfirm = false }) { Text("取消") }
            },
        )
    }
}

/** 书架主体：封面网格。Adaptive 列宽——手机竖屏约 3 列、横屏/平板更多，随宽度自适应 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BookShelf(
    books: List<BookEntity>,
    dueByBook: Map<Long, Int>,
    visionByBook: Map<Long, VisionProgress>,
    progressByBook: Map<Long, BookProgress>,
    analysisByBook: Map<Long, BookAnalysisSummary>,
    analysisState: BookAnalysisState,
    aiPaused: Boolean,
    inFlightCount: Int,
    continueBook: BookEntity?,
    continueChapterTitle: String,
    onContinueRead: (Long) -> Unit,
    onOpenBook: (BookEntity) -> Unit,
    onMenu: (BookEntity) -> Unit,
    onOpenGlobalSearch: () -> Unit = {},
    onOpenAutoRead: (List<BookEntity>) -> Unit = {},
    onPauseAutoRead: () -> Unit = {},
    onStopAutoRead: () -> Unit = {},
    onResumeAutoRead: () -> Unit = {},
    onClearAutoRead: () -> Unit = {},
) {
    val widthClass = LocalWindowWidthSizeClass.current
    val (minCoverWidth, hPad, colGap) = when (widthClass) {
        WindowWidthSizeClass.Expanded -> Triple(152.dp, 28.dp, 22.dp)
        WindowWidthSizeClass.Medium -> Triple(132.dp, 24.dp, 20.dp)
        WindowWidthSizeClass.Compact -> Triple(108.dp, 20.dp, 18.dp)
    }
    val hasContinue = continueBook != null && continueChapterTitle.isNotBlank()
    val pendingBooks = remember(books, analysisByBook) {
        books.filter { analysisByBook[it.id]?.needsAnalysis == true }
    }
    val showAutoReadCard = analysisState !is BookAnalysisState.Idle || pendingBooks.isNotEmpty()

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = minCoverWidth),
            modifier = Modifier
                .widthIn(max = AdaptiveDimens.MaxShelfWidth)
                .fillMaxSize(),
            contentPadding = PaddingValues(start = hPad, end = hPad, top = 12.dp, bottom = 104.dp),
            horizontalArrangement = Arrangement.spacedBy(colGap),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            if (widthClass.isAtLeastMedium && hasContinue) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ShelfHeaderBlock(
                            bookCount = books.size,
                            onOpenGlobalSearch = onOpenGlobalSearch,
                        )
                        Spacer(Modifier.width(20.dp))
                        ContinueReadingCard(
                            book = continueBook!!,
                            chapterTitle = continueChapterTitle,
                            progress = progressByBook[continueBook.id],
                            onContinueRead = onContinueRead,
                            modifier = Modifier.widthIn(min = 320.dp, max = 460.dp),
                        )
                    }
                }
            } else {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    ShelfHeaderBlock(
                        bookCount = books.size,
                        onOpenGlobalSearch = onOpenGlobalSearch,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                    )
                }
                if (hasContinue) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        ContinueReadingCard(
                            book = continueBook!!,
                            chapterTitle = continueChapterTitle,
                            progress = progressByBook[continueBook.id],
                            onContinueRead = onContinueRead,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            if (showAutoReadCard) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    ShelfAutoReadCard(
                        pendingBooks = pendingBooks,
                        analysisState = analysisState,
                        aiPaused = aiPaused,
                        inFlightCount = inFlightCount,
                        onStartAutoRead = { onOpenAutoRead(pendingBooks) },
                        onPause = onPauseAutoRead,
                        onStop = onStopAutoRead,
                        onResume = onResumeAutoRead,
                        onClear = onClearAutoRead,
                    )
                }
            }
            items(books, key = { it.id }) { book ->
                val isAnalyzing = (analysisState as? BookAnalysisState.Running)?.bookId == book.id ||
                    (analysisState as? BookAnalysisState.Queued)?.bookId == book.id
                BookCard(
                    book,
                    due = dueByBook[book.id] ?: 0,
                    vision = visionByBook[book.id],
                    progress = progressByBook[book.id],
                    analysis = analysisByBook[book.id],
                    isAnalyzing = isAnalyzing,
                    onClick = { onOpenBook(book) },
                    onLongClick = { onMenu(book) },
                )
            }
        }
    }
}

@Composable
private fun ShelfHeaderBlock(
    bookCount: Int,
    modifier: Modifier = Modifier,
    onOpenGlobalSearch: () -> Unit = {},
) {
    Column(modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom,
        ) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text("书架", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.width(10.dp))
                Text(
                    "共 $bookCount 本",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 3.dp),
                )
            }
            TextButton(onClick = onOpenGlobalSearch) {
                Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("全库检索")
            }
        }
        Spacer(Modifier.height(6.dp))
        Box(
            Modifier
                .width(36.dp)
                .height(3.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
                    ),
                    RoundedCornerShape(2.dp),
                ),
        )
    }
}

@Composable
private fun ContinueReadingCard(
    book: BookEntity,
    chapterTitle: String,
    progress: BookProgress?,
    onContinueRead: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val (ctop, cbottom) = COVER_PALETTES[(book.id % COVER_PALETTES.size).toInt()]
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = modifier.clickable { book.lastReadChapterId?.let(onContinueRead) },
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(width = 40.dp, height = 56.dp)
                    .shadow(3.dp, RoundedCornerShape(6.dp))
                    .clip(RoundedCornerShape(6.dp))
                    .background(Brush.verticalGradient(listOf(ctop, cbottom))),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    book.title.take(1).ifBlank { "书" },
                    color = Color.White.copy(alpha = 0.92f),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "继续读",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    "《${book.title}》· $chapterTitle",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (progress != null && progress.totalChapters > 0) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "粗读 ${progress.readChapters}/${progress.totalChapters} 章",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = "继续阅读",
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

/** 书架顶部「未分析提示 + 一键自动读书」卡片 */
@Composable
private fun ShelfAutoReadCard(
    pendingBooks: List<BookEntity>,
    analysisState: BookAnalysisState,
    aiPaused: Boolean,
    inFlightCount: Int,
    onStartAutoRead: () -> Unit,
    onPause: () -> Unit,
    onStop: () -> Unit,
    onResume: () -> Unit,
    onClear: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        when (analysisState) {
            is BookAnalysisState.Running -> {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            val queueLabel = if (analysisState.queueTotal > 1) {
                                " · 第 ${analysisState.queueIndex}/${analysisState.queueTotal} 本"
                            } else {
                                ""
                            }
                            Text(
                                if (aiPaused) "正在等待在途收尾$queueLabel" else "自动读书中$queueLabel",
                                style = MaterialTheme.typography.titleSmall,
                                color = if (aiPaused) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
                            )
                            val bookPrefix = if (analysisState.bookTitle.isNotBlank()) "《${analysisState.bookTitle}》 · " else ""
                            Text(
                                if (aiPaused) {
                                    "已暂停发新请求，等待当前 $inFlightCount 路输出保存…"
                                } else {
                                    when (analysisState.phase) {
                                        "总览" -> "${bookPrefix}正在生成全书总览"
                                        "讲解" -> if (analysisState.subTotal > 0) {
                                            "${bookPrefix}跨章讲解 ${analysisState.subDone}/${analysisState.subTotal} 处"
                                        } else {
                                            "${bookPrefix}准备跨章讲解…"
                                        }
                                        else -> "${bookPrefix}${analysisState.phase} ${analysisState.doneChapters}/${analysisState.totalChapters} 章"
                                    }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (!aiPaused) {
                            TextButton(onClick = onPause) { Text("暂停") }
                        }
                        TextButton(onClick = onStop) { Text(if (aiPaused) "强停" else "停止") }
                    }
                    Spacer(Modifier.height(6.dp))
                    val ratio = if (analysisState.subTotal > 0) {
                        (analysisState.subDone.toFloat() / analysisState.subTotal).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    val frac = when (analysisState.phase) {
                        "粗读" -> ratio * 0.28f
                        "讲解" -> 0.28f + ratio * 0.40f
                        "总结" -> 0.68f + ratio * 0.28f
                        else -> 0.98f
                    }
                    LinearProgressIndicator(progress = { frac.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                }
            }

            is BookAnalysisState.Queued -> {
                Row(
                    Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("自动读书排队中", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "搭子正在忙别的 AI 任务，轮到后自动开始",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = onStop) { Text("停止") }
                }
            }

            is BookAnalysisState.Succeeded, is BookAnalysisState.Interrupted, is BookAnalysisState.Failed -> {
                val msg = when (analysisState) {
                    is BookAnalysisState.Succeeded -> analysisState.message
                    is BookAnalysisState.Interrupted -> analysisState.message
                    is BookAnalysisState.Failed -> analysisState.message
                    else -> ""
                }
                val isPaused = (analysisState as? BookAnalysisState.Interrupted)?.paused == true
                val headline = when {
                    analysisState is BookAnalysisState.Succeeded -> "自动读书完成"
                    isPaused -> "自动读书已暂停"
                    analysisState is BookAnalysisState.Interrupted -> "自动读书已中断"
                    else -> "自动读书失败"
                }
                Row(
                    Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            headline,
                            style = MaterialTheme.typography.titleSmall,
                            color = when {
                                analysisState is BookAnalysisState.Succeeded -> MaterialTheme.colorScheme.tertiary
                                isPaused -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.error
                            },
                        )
                        Text(
                            msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (analysisState is BookAnalysisState.Interrupted) {
                        TextButton(onClick = onResume) { Text("继续") }
                    }
                    TextButton(onClick = onClear) { Text("知道了") }
                }
            }

            BookAnalysisState.Idle -> {
                val preview = pendingBooks.take(2).joinToString("、") { "《${it.title}》" } +
                    if (pendingBooks.size > 2) " 等 ${pendingBooks.size} 本" else ""
                Row(
                    Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "还有 ${pendingBooks.size} 本书未完成分析",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            preview,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    FilledTonalButton(
                        onClick = onStartAutoRead,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text("一键自动读书", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

/** 一张书卡：实体书封面（渐变+书脊+纸页纹+厚度阴影+装饰框）+ 封面下状态行 + 阅读进度条（v7） */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BookCard(
    book: BookEntity,
    due: Int,
    vision: VisionProgress?,
    progress: BookProgress?,
    analysis: BookAnalysisSummary?,
    isAnalyzing: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val ready = book.status == DbValues.BOOK_READY
    val (top, bottom) = COVER_PALETTES[(book.id % COVER_PALETTES.size).toInt()]
    // 书脊在左侧：左缘窄圆角、右缘（翻口）稍大圆角
    val shape = RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp, topEnd = 10.dp, bottomEnd = 10.dp)

    Column {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.72f),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .shadow(5.dp, shape, spotColor = Color.Black.copy(alpha = 0.30f))
                    .clip(shape)
                    .background(Brush.verticalGradient(listOf(top, bottom)))
                    .combinedClickable(enabled = ready, onClick = onClick, onLongClick = onLongClick),
            ) {
            // 书脊：左缘向右渐隐的暗色，营造装订边的凹陷感
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            0f to Color.Black.copy(alpha = 0.30f),
                            0.14f to Color.Transparent,
                        ),
                    ),
            )
            // 翻口：右缘厚度阴影，模拟纸页叠出来的立体感
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            0.86f to Color.Transparent,
                            1f to Color.Black.copy(alpha = 0.28f),
                        ),
                    ),
            )
            // 纸页纹（体验优化轮）：右缘一组细白横线，封面立刻有「一本书」的辨识度
            Box(
                Modifier
                    .fillMaxSize()
                    .drawBehind {
                        val stripeW = size.width * 0.04f
                        val x0 = size.width - stripeW - size.width * 0.02f
                        val top = size.height * 0.07f
                        val bottom = size.height * 0.93f
                        val lines = 6
                        val gap = (bottom - top) / lines
                        for (i in 1 until lines) {
                            val y = top + gap * i
                            drawLine(
                                Color.White.copy(alpha = 0.20f),
                                Offset(x0, y),
                                Offset(x0 + stripeW, y),
                                strokeWidth = 1.2f,
                            )
                        }
                    },
            )
            // 经典精装书的细装饰框
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(9.dp)
                    .border(1.dp, Color.White.copy(alpha = 0.32f), RectangleShape),
            )
            // 封面文字：书名居中，作者沉底
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 18.dp, vertical = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier
                        .padding(top = 6.dp)
                        .width(26.dp)
                        .height(1.dp)
                        .background(Color.White.copy(alpha = 0.55f)),
                )
                Spacer(Modifier.height(12.dp))
                // 封面书名自适应字号（第七波）：短名大字、长名小字不再挤成一坨——
                // 《中国民法典评注·条文选注（第3册）》15sp 恒定字号实录观感差
                // 断行优化（第八波实景）：《债法原理-王泽鉴2022》按字符断行拆成
                // 「债法原/理-王泽鉴/2022」词全碎——书名含「-」（书名-作者分隔符惯例）
                // 且较长时在首个「-」处换行显示（连字符悬行尾难看一并去掉）；显示层
                // 替换不动库。字号档改按「最长一行」算：断行后短行能拿大一号字
                val coverTitle = book.title.let { t ->
                    val i = t.indexOf('-')
                    if (t.length >= 8 && i > 1 && i < t.length - 2) t.replaceRange(i, i + 1, "\n") else t
                }
                val coverFontSize = when (coverTitle.lines().maxOfOrNull { it.length } ?: 0) {
                    in 0..4 -> 22.sp
                    in 5..8 -> 18.sp
                    in 9..14 -> 15.sp
                    else -> 13.sp
                }
                Text(
                    coverTitle,
                    color = Color.White.copy(alpha = 0.96f),
                    fontSize = coverFontSize,
                    fontWeight = FontWeight.SemiBold,
                    lineHeight = (coverFontSize.value * 1.25f).sp,
                    textAlign = TextAlign.Center,
                    maxLines = 5,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.weight(1f))
                if (book.author.isNotBlank()) {
                    Text(
                        book.author,
                        color = Color.White.copy(alpha = 0.72f),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            // 解析未完成：整面蒙层，不可点
            if (!ready) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("导入中", color = Color.White, fontSize = 12.sp)
                }
            }
        }
            // 待复习角标（M6）：放在内层 clip(shape) 之外，避免被封面圆角裁掉一半
            if (ready && due > 0) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 6.dp, y = (-6).dp)
                        .size(24.dp)
                        .background(MaterialTheme.colorScheme.primary, CircleShape)
                        .border(2.dp, MaterialTheme.colorScheme.surface, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        due.toString(),
                        color = MaterialTheme.colorScheme.onPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
        // 封面下状态行（2026-11-15 UI 打磨轮）：固定高度占位——同排卡片有没有状态文字，
        // 下面的进度条都齐平（原先「视觉增强 x/y」把进度条压低一截，同排错位）
        Box(Modifier.fillMaxWidth().height(22.dp)) {
            when {
                !ready -> Unit
                isAnalyzing -> Text(
                    "AI 分析中…",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.align(Alignment.CenterStart),
                )
                due > 0 -> Text(
                    "$due 章待复习",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.align(Alignment.CenterStart),
                )
                vision != null && vision.done < vision.total -> Text(
                    "视觉增强 ${vision.done}/${vision.total}",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.CenterStart),
                )
                analysis?.badge == BookAnalysisBadge.UNANALYZED -> Text(
                    "未分析",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.align(Alignment.CenterStart),
                )
                analysis?.badge == BookAnalysisBadge.PARTIAL -> Text(
                    "已分析 ${analysis.summarizedChapters}/${analysis.targetChapters} 章",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.CenterStart),
                )
                analysis?.badge == BookAnalysisBadge.ANALYZED -> Text(
                    "已分析 ✓",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.CenterStart),
                )
                else -> Unit
            }
        }
        // v7 阅读进度条：已读 x/y 章（总计划 §4.2 书卡进度条落地）
        if (ready && progress != null && progress.totalChapters > 0) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                LinearProgressIndicator(
                    progress = { progress.readChapters.toFloat() / progress.totalChapters },
                    modifier = Modifier.weight(1f).height(4.dp),
                )
                Text(
                    "${progress.readChapters}/${progress.totalChapters}",
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
