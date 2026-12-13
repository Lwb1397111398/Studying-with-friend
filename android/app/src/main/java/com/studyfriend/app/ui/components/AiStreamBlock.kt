package com.studyfriend.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.studyfriend.app.data.ai.AiClient
import com.studyfriend.app.data.ai.AiLogBus
import com.studyfriend.app.data.ai.ChatRequest
import kotlinx.coroutines.CancellationException

/** 流式回答的打字机刷新间隔：攒增量至多每 100ms 刷一次状态，避免逐 delta 全卡重组 */
internal const val AI_STREAM_FLUSH_MS = 100L

/** 随手问与换个讲法共用的流式输出状态 */
internal data class AiStreamUiState(
    /** null = 空闲；"" = 请求中还没收到 delta；非空 = 流式正文 */
    val streaming: String? = null,
    val thinking: String? = null,
    val thinkingDone: Boolean = false,
    val thinkMs: Long = 0L,
    val error: String? = null,
    val noKey: Boolean = false,
)

/**
 * 执行一次流式 AI 对话并统一维护 100ms 节流正文刷新、思考过程累积/完成折叠与异常收口。
 * [resolve] 在协程内解析档案与提示词；返回 null 表示未配置 Key。
 */
internal suspend fun runStreamingAiChat(
    resolve: suspend () -> ChatRequest?,
    onState: (AiStreamUiState) -> Unit,
    onComplete: (String) -> Unit,
) {
    var cur = AiStreamUiState(streaming = "")
    onState(cur)
    val stateLock = Any()
    fun update(transform: (AiStreamUiState) -> AiStreamUiState) {
        val next = synchronized(stateLock) {
            cur = transform(cur)
            cur
        }
        onState(next)
    }

    try {
        val baseReq = resolve()
        if (baseReq == null) {
            update { it.copy(noKey = true, streaming = null) }
            return
        }
        val answer = StringBuilder()
        var lastFlush = 0L
        val thinkBuf = StringBuilder()
        var lastThinkFlush = 0L
        var thinkStartMs = 0L

        val result = AiClient.chat(
            baseReq.copy(
                onThink = { t ->
                    var flushText: String? = null
                    synchronized(stateLock) {
                        if (thinkBuf.isEmpty()) thinkStartMs = System.currentTimeMillis()
                        thinkBuf.append(t)
                        val now = System.currentTimeMillis()
                        if (now - lastThinkFlush >= AI_STREAM_FLUSH_MS) {
                            lastThinkFlush = now
                            flushText = thinkBuf.toString()
                        }
                    }
                    flushText?.let { txt -> update { it.copy(thinking = txt) } }
                },
            ),
        ) { delta ->
            var flushAnswer: String? = null
            var finalizeThink: Pair<String, Long>? = null
            synchronized(stateLock) {
                if (!cur.thinkingDone && thinkBuf.isNotEmpty()) {
                    val elapsed = if (thinkStartMs > 0L) System.currentTimeMillis() - thinkStartMs else 0L
                    finalizeThink = thinkBuf.toString() to elapsed
                }
                answer.append(delta)
                val now = System.currentTimeMillis()
                if (now - lastFlush >= AI_STREAM_FLUSH_MS) {
                    lastFlush = now
                    flushAnswer = answer.toString()
                }
            }
            if (finalizeThink != null || flushAnswer != null) {
                update { s ->
                    var next = s
                    finalizeThink?.let { (txt, ms) ->
                        next = next.copy(thinking = txt, thinkingDone = true, thinkMs = ms)
                    }
                    flushAnswer?.let { ans ->
                        next = next.copy(streaming = ans)
                    }
                    next
                }
            }
        }
        // 收尾补刷：把最后一个节流窗口内的尾巴增量同步上屏
        val finalThink = synchronized(stateLock) {
            if (thinkBuf.isNotEmpty() && !cur.thinkingDone) {
                val elapsed = if (thinkStartMs > 0L) System.currentTimeMillis() - thinkStartMs else 0L
                thinkBuf.toString() to elapsed
            } else null
        }
        if (finalThink != null) {
            update { it.copy(thinking = finalThink.first, thinkingDone = true, thinkMs = finalThink.second) }
        }
        onComplete(result)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        update { it.copy(error = e.message ?: "请求失败") }
    } finally {
        update { it.copy(streaming = null) }
    }
}

/**
 * 推理模型思考过程展示与折叠共用组件：
 * - 思考中：展示「搭子正在想…」与实时思考文本；
 * - 正文首字到达后：自动折叠成可展开按钮（「已思考 Xs · 点开看思考过程」/「收起思考过程」）。
 */
@Composable
internal fun ThinkingFoldBlock(
    thinking: String?,
    thinkingDone: Boolean,
    thinkMs: Long,
    modifier: Modifier = Modifier,
    maxExpandedHeight: Dp? = null,
) {
    if (thinking == null) return
    var thinkOpen by remember(thinkingDone) { mutableStateOf(false) }
    val textScrollMod = if (maxExpandedHeight != null) {
        Modifier
            .heightIn(max = maxExpandedHeight)
            .verticalScroll(rememberScrollState())
    } else {
        Modifier
    }

    Column(modifier = modifier) {
        if (!thinkingDone) {
            Text(
                "搭子正在想…",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            if (thinking.isNotBlank()) {
                Text(
                    thinking,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .then(textScrollMod),
                )
            }
        } else {
            TextButton(onClick = { thinkOpen = !thinkOpen }) {
                Text(
                    if (thinkOpen) "收起思考过程"
                    else "已思考 ${AiLogBus.fmtSec(thinkMs / 1000.0)} · 点开看思考过程",
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            if (thinkOpen) {
                Text(
                    thinking,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(bottom = 4.dp)
                        .then(textScrollMod),
                )
            }
        }
    }
}

/** 共用流式正文占位卡片。[selectable] 默认关：输出还在一个字一个字变的时候不开放长按选择，
 *  等文字定稿（调用方传 true）再开，避免选中状态下内容不断变化 */
@Composable
internal fun AiStreamingBubble(
    text: String,
    useMarkdown: Boolean = false,
    modifier: Modifier = Modifier,
    bodyModifier: Modifier = Modifier,
    selectable: Boolean = false,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(12.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        val display = text.ifBlank { "搭子正在写…" }
        if (useMarkdown) {
            MdText(
                md = display,
                modifier = bodyModifier.padding(12.dp),
                selectable = selectable,
            )
        } else {
            Text(
                display,
                style = MaterialTheme.typography.bodyMedium,
                modifier = bodyModifier.padding(10.dp),
            )
        }
    }
}

/** 共用 AI 错误与无 Key 引导块 */
@Composable
internal fun AiStreamErrorBlock(
    error: String?,
    noKey: Boolean,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    inlineRetry: Boolean = false,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (error != null) {
            if (inlineRetry) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onRetry) { Text("重试") }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(onClick = onRetry) { Text("重试") }
                }
            }
        }
        if (noKey) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "还没有配置 AI，先去「AI 模型」页填好 API 地址和 Key。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = onOpenSettings) { Text("去填写 API Key") }
            }
        }
    }
}
