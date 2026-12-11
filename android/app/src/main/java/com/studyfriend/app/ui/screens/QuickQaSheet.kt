package com.studyfriend.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.LlmRole
import com.studyfriend.app.data.ai.ChatRequest
import com.studyfriend.app.data.ai.PromptLoader
import com.studyfriend.app.data.db.QaHistoryEntity
import com.studyfriend.app.data.study.QuickQa
import com.studyfriend.app.ui.components.AiStreamErrorBlock
import com.studyfriend.app.ui.components.AiStreamUiState
import com.studyfriend.app.ui.components.AiStreamingBubble
import com.studyfriend.app.ui.components.MdText
import com.studyfriend.app.ui.components.ThinkingFoldBlock
import com.studyfriend.app.ui.components.runStreamingAiChat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** v7 问答历史每书保留条数（与 QaHistoryDao.trim 口径一致） */
private const val QA_HISTORY_KEEP = 50

/**
 * 随手问底部问答卡（窄屏 ModalBottomSheet 壳）：内容逻辑全部由 [QuickQaContent] 承担，
 * 以便宽屏平板在右侧伴读分栏内直接内嵌同一套交互。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QuickQaSheet(
    ctx: QuickQa.Ctx,
    defaultQuestion: String,
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit,
    guessMode: Boolean = false,
) {
    var dismissSignal by remember { mutableStateOf<(() -> Unit)?>(null) }
    ModalBottomSheet(onDismissRequest = {
        dismissSignal?.invoke()
        onDismiss()
    }) {
        QuickQaContent(
            ctx = ctx,
            defaultQuestion = defaultQuestion,
            onClose = onDismiss,
            onOpenSettings = onOpenSettings,
            guessMode = guessMode,
            isSidePanel = false,
            onRegisterCancel = { cancelFn -> dismissSignal = cancelFn },
        )
    }
}

/**
 * 随手问主交互内容（抽屉 ModalBottomSheet 与平板右侧伴读分栏共用）：
 * - 打开即按默认问题自动发问（[guessMode] 下等用户先写猜测再校对）；
 * - 思考过程实时展示、正文到达后折叠（复用 [ThinkingFoldBlock]）；
 * - [isSidePanel]=true 时占满侧栏高度，历史列表直接在侧栏内切屏展示，不再二次弹出 BottomSheet。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QuickQaContent(
    ctx: QuickQa.Ctx,
    defaultQuestion: String,
    onClose: () -> Unit,
    onOpenSettings: () -> Unit,
    guessMode: Boolean = false,
    isSidePanel: Boolean = false,
    onRegisterCancel: ((() -> Unit) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val app = LocalContext.current.applicationContext as StudyApp
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var history by remember { mutableStateOf(listOf<QuickQa.Turn>()) }
    var streamState by remember { mutableStateOf(AiStreamUiState()) }
    var lastQuestion by remember(ctx, defaultQuestion) { mutableStateOf(defaultQuestion) }
    // 重试要把校对模式带上：先猜请求失败后点重试，若只重发 lastQuestion 不带 myGuess，
    // 校对请求会降级成普通提问（AI 直接讲解剧透）
    var lastGuess by remember(ctx, defaultQuestion) { mutableStateOf<String?>(null) }
    var input by remember { mutableStateOf("") }
    var showHistory by remember { mutableStateOf(false) }
    var historyRows by remember { mutableStateOf(listOf<QaHistoryEntity>()) }

    LaunchedEffect(showHistory, ctx.bookId) {
        if (showHistory && ctx.bookId >= 0) {
            historyRows = withContext(Dispatchers.IO) {
                app.database.qaHistoryDao().latestByBook(ctx.bookId)
            }
        }
    }
    val listState = rememberLazyListState()

    fun cancelCurrent() {
        job?.cancel()
        job = null
    }

    LaunchedEffect(Unit) {
        onRegisterCancel?.invoke { cancelCurrent() }
    }
    DisposableEffect(Unit) {
        onDispose { cancelCurrent() }
    }

    fun ask(question: String, myGuess: String? = null, currentHistory: List<QuickQa.Turn> = history) {
        if (streamState.streaming != null) return
        lastQuestion = question
        lastGuess = myGuess
        job = scope.launch {
            runStreamingAiChat(
                resolve = {
                    val prepared = withContext(Dispatchers.IO) {
                        val llm = app.settingsRepo.resolveLlm(LlmRole.NOTE)
                        if (llm == null) null else llm to PromptLoader.load(app, "quick_qa", ctx.subject)
                    } ?: return@runStreamingAiChat null
                    val (llm, systemPrompt) = prepared
                    ChatRequest(
                        baseUrl = llm.baseUrl,
                        apiKey = llm.apiKey,
                        model = llm.model,
                        temperature = 0.5,
                        maxTokens = 4000,
                        source = "随手问",
                        reasoningEffort = llm.reasoningEffort.takeIf { it.isNotBlank() },
                        profileId = llm.profileId,
                        profileName = llm.profileName,
                        rpmLimit = llm.rpmLimit,
                        inputPricePerMillion = llm.inputPricePerMillion,
                        outputPricePerMillion = llm.outputPricePerMillion,
                        messages = QuickQa.messages(systemPrompt, ctx, currentHistory, question, myGuess),
                    )
                },
                onState = { streamState = it },
                onComplete = { result ->
                    history = history + QuickQa.Turn(question, result, myGuess = myGuess)
                    if (ctx.bookId >= 0) {
                        app.appScope.launch {
                            val dao = app.database.qaHistoryDao()
                            dao.insert(
                                QaHistoryEntity(
                                    bookId = ctx.bookId,
                                    chapterId = ctx.chapterId,
                                    chapterTitle = ctx.chapterTitle,
                                    question = question,
                                    answer = result,
                                    createdAt = System.currentTimeMillis(),
                                    quote = ctx.selection.take(300),
                                    myGuess = myGuess?.trim().orEmpty().take(500),
                                ),
                            )
                            dao.trim(ctx.bookId, keep = QA_HISTORY_KEEP)
                        }
                    }
                },
            )
        }
    }

    // 在侧栏不销毁的情况下切换选词/段落：取消上一条流式任务、重置本轮并重新发问
    LaunchedEffect(ctx, defaultQuestion, guessMode) {
        cancelCurrent()
        history = emptyList()
        streamState = AiStreamUiState()
        input = ""
        showHistory = false
        lastQuestion = defaultQuestion
        lastGuess = null
        if (!guessMode) ask(defaultQuestion, currentHistory = emptyList())
    }

    LaunchedEffect(
        history.size,
        streamState.streaming?.length,
        streamState.thinking?.length,
        streamState.error,
        streamState.noKey,
    ) {
        if (history.isNotEmpty() || streamState.streaming != null ||
            streamState.thinking != null || streamState.error != null || streamState.noKey
        ) {
            val last = listState.layoutInfo.totalItemsCount - 1
            if (last >= 0) listState.scrollToItem(last)
        }
    }

    val containerMod = if (isSidePanel) {
        modifier
            .fillMaxSize()
            .imePadding()
            .padding(horizontal = 16.dp, vertical = 10.dp)
    } else {
        modifier
            .fillMaxWidth()
            .heightIn(max = 560.dp)
            .imePadding()
            .padding(horizontal = 16.dp)
            .navigationBarsPadding()
    }

    if (isSidePanel && showHistory) {
        Column(containerMod) {
            QaHistoryBody(
                historyRows = historyRows,
                onBack = { showHistory = false },
                onClose = {
                    cancelCurrent()
                    onClose()
                },
                showBackToQa = true,
                modifier = Modifier.fillMaxSize(),
            )
        }
        return
    }

    Column(containerMod) {
        // 引用块：正在问的文字
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "「${ctx.selection.take(120)}${if (ctx.selection.length > 120) "…" else ""}」",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (ctx.bookId >= 0) {
                    TextButton(onClick = { showHistory = true }) { Text("历史") }
                }
                if (!isSidePanel) {
                    IconButton(
                        onClick = {
                            cancelCurrent()
                            onClose()
                        },
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = "关闭",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))

        if (guessMode && history.isEmpty()) {
            Text(
                "先猜再看：写下你的猜测（哪怕写错），搭子只校对、不剧透答案。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(4.dp))
        }

        // 问答流
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = isSidePanel),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            itemsIndexed(history) { _, turn ->
                Column {
                    Text(
                        turn.question,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        textAlign = TextAlign.End,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (!turn.myGuess.isNullOrBlank()) {
                        Text(
                            "我的理解：${turn.myGuess}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.End,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(10.dp)) { MdText(md = turn.answer) }
                    }
                }
            }
            if (streamState.thinking != null) {
                item {
                    ThinkingFoldBlock(
                        thinking = streamState.thinking,
                        thinkingDone = streamState.thinkingDone,
                        thinkMs = streamState.thinkMs,
                    )
                }
            }
            if (streamState.streaming != null) {
                item {
                    AiStreamingBubble(text = streamState.streaming.orEmpty(), useMarkdown = false)
                }
            }
            if (streamState.error != null || streamState.noKey) {
                item {
                    AiStreamErrorBlock(
                        error = streamState.error,
                        noKey = streamState.noKey,
                        onRetry = { ask(lastQuestion, lastGuess) },
                        onOpenSettings = onOpenSettings,
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))

        // 追问输入行
        val guessing = guessMode && history.isEmpty()
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text(if (guessing) "写下你的猜测…" else "继续问…") },
                maxLines = 3,
                shape = RoundedCornerShape(20.dp),
            )
            Button(
                onClick = {
                    val q = input.trim()
                    if (q.isNotEmpty()) {
                        input = ""
                        if (guessing) ask(QuickQa.ASK_GUESS_CHECK, myGuess = q) else ask(q)
                    }
                },
                enabled = streamState.streaming == null && input.isNotBlank(),
            ) { Text(if (guessing) "让搭子校对" else "发送") }
        }
        Spacer(Modifier.height(8.dp))
    }

    // 窄屏二级历史弹层
    if (!isSidePanel && showHistory) {
        ModalBottomSheet(onDismissRequest = { showHistory = false }) {
            QaHistoryBody(
                historyRows = historyRows,
                onBack = { showHistory = false },
                onClose = { showHistory = false },
                showBackToQa = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .navigationBarsPadding()
                    .padding(bottom = 24.dp),
            )
        }
    }
}

@Composable
private fun QaHistoryBody(
    historyRows: List<QaHistoryEntity>,
    onBack: () -> Unit,
    onClose: () -> Unit,
    showBackToQa: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (showBackToQa) {
                    TextButton(onClick = onBack) { Text("返回问答") }
                }
                Text("随手问历史", style = MaterialTheme.typography.titleMedium)
            }
            if (!showBackToQa) {
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "关闭",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        if (historyRows.isEmpty()) {
            Text(
                "还没有历史。问过的每一条都会存在这里（本书最近 50 条）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = showBackToQa),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                itemsIndexed(historyRows) { _, row ->
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(10.dp)) {
                            Text(
                                "${row.chapterTitle} · ${java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(row.createdAt))}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (row.quote.isNotBlank()) {
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    "「${row.quote}」",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (row.myGuess.isNotBlank()) {
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    "我的猜测：${row.myGuess}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.tertiary,
                                )
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                row.question,
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.height(2.dp))
                            MdText(md = row.answer)
                        }
                    }
                }
            }
        }
    }
}
