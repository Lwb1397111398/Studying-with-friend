package com.studyfriend.app.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.importer.TextLoader
import com.studyfriend.app.ui.components.SectionCard

private val encodingChoices = listOf(
    TextLoader.AUTO,
    "UTF-8",
    "GBK",
    "GB18030",
    "UTF-16LE",
    "UTF-16BE",
)

@Composable
fun ImportScreen(vm: ImportViewModel, onNext: () -> Unit) {
    // VM 属性直接由 mutableStateOf 支持，Composable 内读取即可订阅
    val busy = vm.busy
    val error = vm.error
    val parseNote = vm.parseNote
    val chapters = vm.chapters
    val bookTitle = vm.bookTitle
    val author = vm.author
    val encoding = vm.encoding
    val isPdf = vm.isPdf
    val phase = vm.phase
    val progress = vm.progress

    var showPaste by remember { mutableStateOf(false) }
    var encMenuOpen by remember { mutableStateOf(false) }

    val pickFile = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) vm.loadFile(uri)
    }
    val requestNotifyPermission = com.studyfriend.app.ui.components.rememberNotificationPermissionRequester()

    // 批B：导入页可见性上报——OCR 期间用户可离开（识别在应用级 VM 继续跑），
    // VM 据此在「识别完成且人不在」时发召回通知。屏幕常亮职责上移 AppNav
    // （离开导入页后识别仍在跑，常亮须跟到哪都有效）
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> vm.uiVisible = false
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> vm.uiVisible = true
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    // 单列居中，平板上不无限拉宽（计划 §4：最大 720dp）
    Box(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = 720.dp)
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("导入书籍", style = MaterialTheme.typography.headlineSmall)

            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())

            // 书房分区卡改造（DESIGN.md 组件词汇）：与设置页/模型页同一语言
            SectionCard {
                Text("书籍信息", style = MaterialTheme.typography.labelLarge)
                Text(
                    "书名会显示在书架上；作者可留空",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = bookTitle,
                    onValueChange = { vm.bookTitle = it },
                    label = { Text("书名") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = author,
                    onValueChange = { vm.author = it },
                    label = { Text("作者（可选）") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Text(
                    "学科提示词模板（决定 AI 搭子讲解风格）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        DbValues.SUBJECT_LAW to "法学教材",
                        DbValues.SUBJECT_HUMANITIES to "通用社科",
                        DbValues.SUBJECT_STEM to "理工技术",
                    ).forEach { (code, label) ->
                        FilterChip(
                            selected = vm.bookSubject == code,
                            onClick = { vm.bookSubject = code },
                            label = { Text(label) },
                        )
                    }
                }
            }

            SectionCard {
                Text("选择内容", style = MaterialTheme.typography.labelLarge)
                Text(
                    "支持 TXT、Markdown(.md)、Word(.docx)、PDF（扫描版走视觉转写）和 Kit 图包；也可直接粘贴文字",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(onClick = {
                        requestNotifyPermission()
                        pickFile.launch(
                            arrayOf(
                                "text/*",
                                "text/markdown",
                                "application/pdf",
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                                "application/zip",
                                "application/x-zip-compressed",
                                "application/octet-stream",
                            ),
                        )
                    }) {
                        Text("选择文件")
                    }
                    OutlinedButton(onClick = { showPaste = true }) { Text("粘贴文本") }
                }

                if (!isPdf) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("TXT 编码：", style = MaterialTheme.typography.bodyMedium)
                        // busy 期间禁用：否则选中新编码后 loadFile 被守卫拦截，下拉与实际解码编码不一致
                        OutlinedButton(onClick = { encMenuOpen = true }, enabled = !busy) { Text(encoding) }
                        Text(
                            "乱码时换",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        DropdownMenu(expanded = encMenuOpen, onDismissRequest = { encMenuOpen = false }) {
                            encodingChoices.forEach { choice ->
                                DropdownMenuItem(
                                    text = { Text(choice) },
                                    onClick = {
                                        encMenuOpen = false
                                        vm.onEncodingChanged(choice)
                                    },
                                )
                            }
                        }
                    }
                }
            }

            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            parseNote?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.tertiary)
            }

            if (chapters.isNotEmpty()) {
                SectionCard {
                    Text("识别完成", style = MaterialTheme.typography.labelLarge)
                    Text(
                        "识别到 ${chapters.size} 章，共 ${chapters.sumOf { it.paras.size }} 段",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Button(onClick = onNext, modifier = Modifier.fillMaxWidth()) {
                        Text("下一步：确认目录")
                    }
                }
            }

            // 守卫用 phase/progress 而非 busy：落库阶段（busy=true 但两态皆空）不可中断事务，
            // 沿用顶部不定进度条、不渲染取消按钮；仅提取段（含复制段）取消即时可达检查点
            if (phase != null || progress != null) {
                val p = progress
                Column {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (p != null) {
                            LinearProgressIndicator(
                                progress = { p.first.toFloat() / p.second },
                                modifier = Modifier.weight(1f),
                            )
                            Text("提取 PDF ${p.first}/${p.second} 页", style = MaterialTheme.typography.bodySmall)
                        } else {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text(phase ?: "", style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = { vm.cancelImport() }) { Text("取消") }
                    }
                    // 批B & 第4期：已接入 dataSync 前台服务保活，切后台或锁屏仍可继续并在通知栏展示进度与停止
                    if (phase?.contains("本地文字识别") == true || phase?.contains("识别书的开头结构") == true) {
                        Text(
                            "识别要几十分钟：已开启后台保活，可切出或锁屏等待，完成后会通知你（也可在通知栏点停止）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                }
            }

            // 空态引导（书房语言）：页脚一句话告诉新手导入之后会发生什么
            if (chapters.isEmpty() && phase == null && progress == null) {
                Text(
                    "导入后搭子会自动分章；读完一章做粗读标注，讲解与章末总结就能生成",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }

            Spacer(Modifier.height(24.dp))
        }
    }

    if (showPaste) {
        PasteDialog(
            onDismiss = { showPaste = false },
            onConfirm = { text ->
                showPaste = false
                vm.loadPasted(text)
            },
        )
    }
}

@Composable
private fun PasteDialog(onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("粘贴文本") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text("把要读的内容粘贴到这里") },
                minLines = 6,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { if (text.isNotBlank()) onConfirm(text) },
                enabled = text.isNotBlank(),
            ) { Text("导入") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
