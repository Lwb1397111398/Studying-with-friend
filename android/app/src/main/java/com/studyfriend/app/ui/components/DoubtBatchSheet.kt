package com.studyfriend.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.study.DoubtBatchAssistant
import com.studyfriend.app.data.study.MissingKeyException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * 存疑集中问 AI 弹窗（第 3 期学习闭环）：
 * 阅读抽屉（本书）与复习中心（跨书）共用。批量最多取 10 条未解决存疑发送给搭子流式解惑，
 * 解析后自动写回 para_memos.aiAnswer，支持逐条「已弄懂销账」或一键全部销账。
 */
@Composable
fun DoubtBatchDialog(
    items: List<DoubtBatchAssistant.DoubtItem>,
    onDismiss: () -> Unit,
    onResolved: (List<Long>) -> Unit = {},
) {
    val context = LocalContext.current
    val app = context.applicationContext as StudyApp
    val scope = rememberCoroutineScope()
    val batch = remember(items) { items.take(10) }

    var running by remember { mutableStateOf(false) }
    var streamText by remember { mutableStateOf("") }
    var thinkText by remember { mutableStateOf<String?>(null) }
    var thinkStartMs by remember { mutableLongStateOf(0L) }
    var thinkMs by remember { mutableLongStateOf(0L) }
    var error by remember { mutableStateOf<String?>(null) }
    val answers = remember { mutableStateMapOf<Long, String>() }
    val resolvedIds = remember { mutableStateMapOf<Long, Boolean>() }

    fun askAll() {
        if (batch.isEmpty() || running) return
        running = true
        streamText = ""
        thinkText = null
        thinkStartMs = System.currentTimeMillis()
        thinkMs = 0L
        error = null
        scope.launch {
            try {
                val parsed = DoubtBatchAssistant.askBatch(
                    settings = app.settingsRepo,
                    context = app,
                    items = batch,
                    onDelta = { d -> streamText += d },
                    onThink = { t ->
                        thinkText = (thinkText ?: "") + t
                        thinkMs = (System.currentTimeMillis() - thinkStartMs).coerceAtLeast(0L)
                    },
                )
                val loopDao = app.database.studyLoopDao()
                parsed.forEach { (id, ans) ->
                    answers[id] = ans
                    loopDao.saveDoubtAnswer(id, ans)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MissingKeyException) {
                error = e.message ?: "请先到设置页配置 AI 模型与 API Key"
            } catch (e: Exception) {
                error = e.message ?: "集中解答失败，请稍后重试"
            } finally {
                running = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!running) onDismiss() },
        title = { Text("存疑集中问 AI（${batch.size} 条）") },
        text = {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (running || !thinkText.isNullOrBlank() || (streamText.isNotBlank() && answers.isEmpty())) {
                    item(key = "batch_stream") {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            ThinkingFoldBlock(
                                thinking = thinkText,
                                thinkingDone = !running || streamText.isNotEmpty(),
                                thinkMs = thinkMs,
                                maxExpandedHeight = 140.dp,
                            )
                            if (running || (streamText.isNotBlank() && answers.isEmpty())) {
                                AiStreamingBubble(
                                    text = streamText.ifBlank { "搭子正在整理这 ${batch.size} 条存疑的解答…" },
                                    useMarkdown = false,
                                )
                            }
                        }
                    }
                }
                if (error != null) {
                    item(key = "batch_err") {
                        Text(
                            error ?: "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                items(batch, key = { it.id }) { item ->
                    val ans = answers[item.id]
                    val done = resolvedIds[item.id] == true
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                "${item.bookTitle} · ${item.chapterTitle}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (item.quote.isNotBlank()) {
                                Text(
                                    "「${item.quote}」",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (item.question.isNotBlank()) {
                                Text(
                                    "疑问：${item.question}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                            if (!ans.isNullOrBlank()) {
                                HorizontalDivider(Modifier.padding(vertical = 2.dp))
                                Text(ans, style = MaterialTheme.typography.bodySmall)
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    TextButton(
                                        onClick = {
                                            resolvedIds[item.id] = true
                                            scope.launch {
                                                app.database.studyLoopDao().resolveDoubt(
                                                    id = item.id,
                                                    resolved = true,
                                                    resolvedAt = System.currentTimeMillis(),
                                                    aiAnswer = ans,
                                                )
                                                onResolved(listOf(item.id))
                                            }
                                        },
                                        enabled = !done,
                                    ) {
                                        Icon(Icons.Filled.Check, contentDescription = null)
                                        Spacer(Modifier.height(0.dp))
                                        Text(if (done) "已销账" else "已弄懂销账")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (answers.isEmpty()) {
                Button(onClick = { askAll() }, enabled = !running && batch.isNotEmpty()) {
                    Text(if (running) "解答中…" else "一键集中解答")
                }
            } else {
                Button(
                    onClick = {
                        val toResolve = answers.keys.filter { resolvedIds[it] != true }
                        toResolve.forEach { resolvedIds[it] = true }
                        scope.launch {
                            val now = System.currentTimeMillis()
                            val loopDao = app.database.studyLoopDao()
                            toResolve.forEach { id ->
                                loopDao.resolveDoubt(id, true, now, answers[id])
                            }
                            onResolved(toResolve)
                            onDismiss()
                        }
                    },
                ) {
                    Text("全部已弄懂")
                }
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss, enabled = !running) {
                Text("关闭")
            }
        },
    )
}
