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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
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
import androidx.compose.ui.unit.dp
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.LlmRole
import com.studyfriend.app.data.ai.ChatRequest
import com.studyfriend.app.data.ai.PromptLoader
import com.studyfriend.app.data.db.ParaNoteEntity
import com.studyfriend.app.data.study.ReNote
import com.studyfriend.app.ui.components.AiStreamErrorBlock
import com.studyfriend.app.ui.components.AiStreamUiState
import com.studyfriend.app.ui.components.AiStreamingBubble
import com.studyfriend.app.ui.components.ThinkingFoldBlock
import com.studyfriend.app.ui.components.runStreamingAiChat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 换个讲法弹层（窄屏 ModalBottomSheet 壳）：内容与流式逻辑下沉至 [ReNoteContent]，
 * 平板横屏可直接嵌进右侧伴读分栏。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReNoteSheet(
    note: ParaNoteEntity,
    paragraphText: String,
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit = {},
) {
    var dismissSignal by remember { mutableStateOf<(() -> Unit)?>(null) }
    ModalBottomSheet(onDismissRequest = {
        dismissSignal?.invoke()
        onDismiss()
    }) {
        ReNoteContent(
            note = note,
            paragraphText = paragraphText,
            onClose = onDismiss,
            onOpenSettings = onOpenSettings,
            isSidePanel = false,
            onRegisterCancel = { cancelFn -> dismissSignal = cancelFn },
        )
    }
}

/**
 * 换个讲法核心内容（底部弹层与平板伴读侧栏共用）：
 * 打开即按旧讲解流式重讲，共用 [runStreamingAiChat]、[ThinkingFoldBlock]、
 * [AiStreamingBubble]、[AiStreamErrorBlock]。结果临时展示不落库。
 */
@Composable
internal fun ReNoteContent(
    note: ParaNoteEntity,
    paragraphText: String,
    onClose: () -> Unit,
    onOpenSettings: () -> Unit = {},
    isSidePanel: Boolean = false,
    onRegisterCancel: ((() -> Unit) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val app = LocalContext.current.applicationContext as StudyApp
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var streamState by remember { mutableStateOf(AiStreamUiState()) }
    var result by remember(note.id, paragraphText) { mutableStateOf<String?>(null) }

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

    fun ask() {
        cancelCurrent()
        job = scope.launch {
            result = null
            runStreamingAiChat(
                resolve = {
                    val prepared = withContext(Dispatchers.IO) {
                        val llm = app.settingsRepo.resolveLlm(LlmRole.NOTE)
                        if (llm == null) null else llm to PromptLoader.load(app, ReNote.PROMPT_RENOTE)
                    } ?: return@runStreamingAiChat null
                    val (llm, systemPrompt) = prepared
                    ChatRequest(
                        baseUrl = llm.baseUrl,
                        apiKey = llm.apiKey,
                        model = llm.model,
                        temperature = 0.6,
                        maxTokens = 4000,
                        source = "换个讲法",
                        reasoningEffort = llm.reasoningEffort.takeIf { it.isNotBlank() },
                        profileId = llm.profileId,
                        profileName = llm.profileName,
                        rpmLimit = llm.rpmLimit,
                        inputPricePerMillion = llm.inputPricePerMillion,
                        outputPricePerMillion = llm.outputPricePerMillion,
                        messages = ReNote.messages(systemPrompt, paragraphText, note),
                    )
                },
                onState = { streamState = it },
                onComplete = { text -> result = text },
            )
        }
    }

    LaunchedEffect(note.id, paragraphText) { ask() }

    val containerMod = if (isSidePanel) {
        modifier
            .fillMaxSize()
            .imePadding()
            .padding(horizontal = 16.dp, vertical = 10.dp)
    } else {
        modifier
            .fillMaxWidth()
            .heightIn(max = 520.dp)
            .imePadding()
            .padding(horizontal = 16.dp)
            .navigationBarsPadding()
            .padding(bottom = 16.dp)
    }

    Column(containerMod) {
        if (!isSidePanel) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("换个讲法", style = MaterialTheme.typography.titleMedium)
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
        Text(
            "「${note.title}」——同一句话，这次讲得更简单",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp),
        )
        Spacer(Modifier.height(10.dp))
        ThinkingFoldBlock(
            thinking = streamState.thinking,
            thinkingDone = streamState.thinkingDone,
            thinkMs = streamState.thinkMs,
            maxExpandedHeight = if (isSidePanel) 200.dp else 160.dp,
        )
        val bodyMod = if (isSidePanel) {
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
        } else {
            Modifier
                .verticalScroll(rememberScrollState())
                .heightIn(max = 340.dp)
        }
        AiStreamingBubble(
            text = result ?: streamState.streaming ?: "搭子正在写…",
            useMarkdown = true,
            // 写完定稿了才开放长按选择；输出途中文字一直在变，不开放
            selectable = result != null,
            modifier = if (isSidePanel) Modifier.weight(1f) else Modifier,
            bodyModifier = bodyMod,
        )
        AiStreamErrorBlock(
            error = streamState.error,
            noKey = streamState.noKey,
            onRetry = { ask() },
            onOpenSettings = onOpenSettings,
            inlineRetry = true,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}
