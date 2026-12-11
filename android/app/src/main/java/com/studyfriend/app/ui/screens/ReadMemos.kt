package com.studyfriend.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.studyfriend.app.data.db.ParaMemoEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 学习闭环轮：段落批注的「记一笔」草稿弹窗与段内批注列表弹窗（用户自己的读书笔记）

/** 「记一笔」：预览划词选中的原文，输入笔记内容保存（空内容不保存）；
 *  「存疑」开关（实景体验轮第七波）：勾上后只存引用不写感想，进抽屉「存疑」Tab
 *  （待弄懂清单）攒着课后集中问 AI——存疑保存允许感想留空 */
@Composable
internal fun MemoDraftDialog(
    quote: String,
    onSave: (text: String, doubt: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf("") }
    var doubt by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (doubt) "记存疑" else "记一笔") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "「$quote」",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = if (doubt) { { Text("具体疑问（可选）") } } else null,
                    placeholder = {
                        Text(if (doubt) "写下哪里没看懂，稍后集中问 AI…" else "写下你的想法…")
                    },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("存疑（待弄懂清单）", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "先攒起来，之后集中问搭子",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = doubt, onCheckedChange = { doubt = it })
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(text.trim(), doubt) },
                enabled = doubt || text.isNotBlank(),
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/** 段内批注列表：该段全部笔记（原文引用+内容+时间），可逐条删除 */
@Composable
internal fun ParaMemosDialog(
    memos: List<ParaMemoEntity>,
    onDelete: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("我的批注（${memos.size}）") },
        text = {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(memos, key = { it.id }) { m ->
                    Column {
                        if (m.quote.isNotBlank()) {
                            Text(
                                "「${m.quote}」",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        val bodyText = when {
                            m.kind == ParaMemoEntity.KIND_DOUBT && m.text.isNotBlank() ->
                                (if (m.resolved) "[存疑·已弄懂] " else "[存疑] ") + m.text
                            m.kind == ParaMemoEntity.KIND_DOUBT ->
                                if (m.resolved) "[存疑·已弄懂]" else "[存疑·待解答]"
                            else -> m.text
                        }
                        if (bodyText.isNotBlank()) {
                            Text(bodyText, style = MaterialTheme.typography.bodyMedium)
                        }
                        if (!m.aiAnswer.isNullOrBlank()) {
                            Text(
                                "AI 解答：${m.aiAnswer}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                fmt.format(Date(m.createdAt)),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(onClick = { onDelete(m.id) }) { Text("删除") }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}
