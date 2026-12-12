package com.studyfriend.app.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.sync.WebDavConfig
import com.studyfriend.app.data.tts.TtsModelManager
import com.studyfriend.app.ui.components.SectionCard

/**
 * 设置页（瘦身版）：模型类配置收进「模型」页，这里只剩模型入口卡片（显示当前
 * 生效状态）、讲解详略、应用更新。原来平铺的快速填入/视觉三组已删除。
 */
@Composable
fun SettingsScreen(
    vm: SettingsViewModel,
    updateVm: UpdateViewModel,
    onOpenModels: () -> Unit,
    onOpenAiLog: () -> Unit,
) {
    // 从模型页改完返回时刷新入口摘要
    LaunchedEffect(Unit) { vm.refreshSummary() }

    Box(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = 720.dp)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("设置", style = MaterialTheme.typography.headlineSmall)

            SecretResetNoticeBanner()

            // —— 模型入口：AI 档案与各任务指派都在「模型」页配置 ——
            SectionCard {
                Text("AI 模型", style = MaterialTheme.typography.labelLarge)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenModels)
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        // 实景体验轮：未填 Key 时不显示默认模型名（新装机「主力：gpt-4o-mini（未配置
                        // API Key）」是噪音——模型名还没意义，直接给动作引导）
                        Text(
                            if (vm.keyReady) "主力：${vm.mainModel}" else "主力：未配置 API Key，点进去填好就能用",
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (vm.keyReady) MaterialTheme.colorScheme.onSurface
                            else MaterialTheme.colorScheme.error,
                        )
                        Text(
                            "讲解：${vm.noteSummary} · 视觉转写：${vm.visionSummary}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "点进去管理模型档案、按任务指派",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "进入模型页")
                }
            }

            // —— AI 运行日志入口（2026-11-28）：实时看 AI 有没有在干活、流式输出与速度 ——
            SectionCard {
                val aiLogs by com.studyfriend.app.data.ai.AiLogBus.snapshots.collectAsState()
                val running = aiLogs.count {
                    it.state == com.studyfriend.app.data.ai.AiLogState.QUEUED ||
                        it.state == com.studyfriend.app.data.ai.AiLogState.STREAMING
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenAiLog)
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (running > 0) "AI 运行日志（进行中 $running 项）" else "AI 运行日志",
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (running > 0) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            if (running > 0) "正在干活，点开实时看流式输出与速度"
                            else "点开看每次 AI 调用的流式输出、首字速度与耗时",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "进入 AI 运行日志")
                }
            }

            // 外观主题三态（功能补齐轮）：即选即存，改完全 App 即时生效
            SectionCard {
                Text("外观", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        SettingsRepository.THEME_SYSTEM to "跟随系统",
                        SettingsRepository.THEME_LIGHT to "浅色",
                        SettingsRepository.THEME_DARK to "深色",
                    ).forEach { (mode, label) ->
                        FilterChip(
                            selected = vm.themeMode == mode,
                            onClick = { vm.chooseThemeMode(mode) },
                            label = { Text(label) },
                        )
                    }
                }
            }

            // 朗读：语速 + 引擎 + 离线模型管理（同一件事的三面，收进一张卡）
            SectionCard {
                Text("朗读", style = MaterialTheme.typography.labelLarge)
                // 朗读语速（功能补齐轮正文听书）：阅读页「朗读」与本机朗读共用；带 vm.ttsRate key 避免异步读库完成后仍卡在 1.0
                var rateDragging by remember(vm.ttsRate) { mutableStateOf(vm.ttsRate) }
                Slider(
                    value = rateDragging,
                    onValueChange = { rateDragging = (it * 10).toInt() / 10f },
                    onValueChangeFinished = { vm.chooseTtsRate(rateDragging) },
                    valueRange = SettingsRepository.TTS_RATE_MIN..SettingsRepository.TTS_RATE_MAX,
                )
                Text(
                    "${rateDragging} 倍速（0.5 ~ 2.0）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // 朗读引擎（TTS 三模式）：Edge 在线（默认，无需系统引擎/无需下载模型）/
                // 手机自带 / 本地离线模型（sherpa kokoro，模型在下方下载管理）。
                // 「听的思维」同机实测：系统引擎要先声明 queries 才绑得上（旧报错的根因）
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        SettingsRepository.TTS_ENGINE_EDGE to "Edge 在线",
                        SettingsRepository.TTS_ENGINE_SYSTEM to "手机自带",
                        SettingsRepository.TTS_ENGINE_LOCAL to "离线模型",
                    ).forEach { (mode, label) ->
                        FilterChip(
                            selected = vm.ttsEngine == mode,
                            onClick = { vm.chooseTtsEngine(mode) },
                            label = { Text(label) },
                        )
                    }
                }
                // Edge 音色行（选「Edge 在线」时出现）：晓晓=Edge 浏览器中文默认声，云希=男声
                if (vm.ttsEngine == SettingsRepository.TTS_ENGINE_EDGE) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            SettingsRepository.EDGE_VOICE_XIAOXIAO to "晓晓（女）",
                            SettingsRepository.EDGE_VOICE_YUNXI to "云希（男）",
                        ).forEach { (v, label) ->
                            FilterChip(
                                selected = vm.ttsEdgeVoice == v,
                                onClick = { vm.chooseTtsEdgeVoice(v) },
                                label = { Text(label) },
                            )
                        }
                    }
                    Text(
                        "Edge 在线朗读走微软服务器在线合成，需要网络；不依赖手机自带的朗读引擎",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TtsModelSection(vm)
            }

            // 复习到期提醒（功能补齐轮）：每日本地通知；Android 13+ 打开时请求通知权限
            SectionCard {
                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission(),
                ) { }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("复习到期提醒", style = MaterialTheme.typography.labelLarge)
                        Text(
                            "有章目复习到期时每天提醒一次，点击通知直达 App",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = vm.reviewReminder,
                        onCheckedChange = { enabled ->
                            if (enabled && android.os.Build.VERSION.SDK_INT >= 33) {
                                permissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                            }
                            vm.chooseReviewReminder(enabled)
                        },
                    )
                }
            }

            // 讲解详略三档（总计划 §1 目标 7）：即选即存
            SectionCard {
                Text("讲解详略", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingsRepository.DETAIL_LEVELS.forEach { level ->
                        FilterChip(
                            selected = vm.detailLevel == level,
                            onClick = { vm.chooseDetailLevel(level) },
                            label = { Text(level) },
                        )
                    }
                }
            }

            // AI 最大并发（2026-12-11 老板诉求）：能并发的地方（全书分析按章并行、章内讲解
            // 单元/粗读块并行）按这个数跑；只能串行的（章内粗读→讲解→总结、收尾全书总览）
            // 一律照旧一个个来。1 = 全串联
            SectionCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("AI 最大并发", style = MaterialTheme.typography.labelLarge)
                        Text(
                            "全书一键分析、一章到底、单章讲解里同时跑几路 AI 请求。能并发的" +
                                "（章与章、讲解单元、粗读块）按这个数来，只能串行的（一章内" +
                                "粗读→讲解→总结、收尾全书总览）仍一步步来。调高更快，但更" +
                                "容易撞服务商限流——偶发限流会自动退避重试（不算失败）；要是" +
                                "整条渠道连撞限流或额度耗尽，会立刻停掉整批任务并提示换渠道，" +
                                "不会一直空转。1 = 全部排队一个个跑。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(
                            onClick = { vm.changeAiConcurrency(vm.aiConcurrency - 1) },
                            enabled = vm.aiConcurrency > com.studyfriend.app.data.ai.AiConcurrency.MIN,
                            modifier = Modifier.size(36.dp),
                            contentPadding = PaddingValues(0.dp),
                        ) { Text("−") }
                        Text(
                            "${vm.aiConcurrency} 路",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                        OutlinedButton(
                            onClick = { vm.changeAiConcurrency(vm.aiConcurrency + 1) },
                            enabled = vm.aiConcurrency < com.studyfriend.app.data.ai.AiConcurrency.MAX,
                            modifier = Modifier.size(36.dp),
                            contentPadding = PaddingValues(0.dp),
                        ) { Text("+") }
                    }
                }
            }

            // 讲解批大小（2026-12-12 请求合并批次化）：一次请求打包几个讲解单元
            SectionCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("讲解批大小", style = MaterialTheme.typography.labelLarge)
                        Text(
                            "生成段落讲解时，一次 AI 请求打包几段一起写。调大能少发请求、" +
                                "更不容易撞服务商限流，但一次要写的内容变长，靠后的段落可能" +
                                "不如单独写时细致。1 = 一段一段写（最稳，请求最多）。" +
                                "改完只影响之后新生成的讲解，已有讲解卡不变。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(
                            onClick = { vm.changeNoteBatch(vm.noteBatch - 1) },
                            enabled = vm.noteBatch > com.studyfriend.app.data.ai.AiBudgets.NOTE_BATCH_MIN,
                            modifier = Modifier.size(36.dp),
                            contentPadding = PaddingValues(0.dp),
                        ) { Text("−") }
                        Text(
                            if (vm.noteBatch <= 1) "逐段" else "${vm.noteBatch} 段/批",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                        OutlinedButton(
                            onClick = { vm.changeNoteBatch(vm.noteBatch + 1) },
                            enabled = vm.noteBatch < com.studyfriend.app.data.ai.AiBudgets.NOTE_BATCH_MAX,
                            modifier = Modifier.size(36.dp),
                            contentPadding = PaddingValues(0.dp),
                        ) { Text("+") }
                    }
                }
            }

            // 每日阅读目标（P1-⑤）：复习统计卡的进度环与热力图色阶都以此为基准
            SectionCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("每日阅读目标", style = MaterialTheme.typography.labelLarge)
                        Text(
                            "复习页统计卡会显示今日进度环，达成当天热力图格子会点亮",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(
                            onClick = { vm.changeDailyGoal(vm.dailyGoal - 5) },
                            modifier = Modifier.size(36.dp),
                            contentPadding = PaddingValues(0.dp),
                        ) { Text("−") }
                        Text(
                            "${vm.dailyGoal} 分钟",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                        OutlinedButton(
                            onClick = { vm.changeDailyGoal(vm.dailyGoal + 5) },
                            modifier = Modifier.size(36.dp),
                            contentPadding = PaddingValues(0.dp),
                        ) { Text("+") }
                    }
                }
            }

            // —— 应用更新（M7）：手机上直接升级，不用连电脑传 APK ——
            SectionCard {
                Text("应用更新", style = MaterialTheme.typography.labelLarge)
                Text(
                    "当前版本 v${updateVm.currentVersion}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("自动检查更新", style = MaterialTheme.typography.labelLarge)
                        Text(
                            "每天最多联网检查一次，发现新版本弹窗提醒",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = updateVm.autoCheck, onCheckedChange = { updateVm.changeAutoCheck(it) })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { updateVm.checkNow() },
                        enabled = !updateVm.checking && !updateVm.downloading,
                    ) { Text(if (updateVm.checking) "检查中…" else "检查更新") }
                }
                if (updateVm.checking || updateVm.downloading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                updateVm.status?.let {
                    Text(
                        it,
                        color = if (updateVm.statusError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            WebDavSection(vm)
            BackupSection(vm)
        }
    }
    WebDavConfigDialog(vm)
}

/** 云同步（WebDAV，第 2 期）：手机与平板双向增量同步进度、书签、批注、FSRS 与插图 */
@Composable
private fun WebDavSection(vm: SettingsViewModel) {
    val cfg = vm.webDavConfig
    val lastSyncText = remember(cfg.lastSyncAt, cfg.lastSummary) {
        if (cfg.lastSyncAt <= 0L) {
            null
        } else {
            val timeStr = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date(cfg.lastSyncAt))
            if (cfg.lastSummary.isBlank()) "上次同步：$timeStr" else "上次同步 $timeStr · ${cfg.lastSummary}"
        }
    }
    SectionCard {
        Text("云同步（WebDAV）", style = MaterialTheme.typography.labelLarge)
        Text(
            if (cfg.isConfigured) {
                "已连接：${cfg.username} · 目录 /${cfg.remoteDir}"
            } else {
                "通过坚果云等 WebDAV 服务在手机与平板间同步书架、阅读进度、批注、复习排期与插图（密码仅本机加密存储，不进导出文件）。"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        lastSyncText?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { vm.openWebDavDialog() },
                enabled = !vm.syncBusy,
            ) { Text("配置") }
            Button(
                onClick = { vm.syncWebDavNow() },
                enabled = cfg.isConfigured && !vm.syncBusy,
            ) { Text(if (vm.syncBusy) "同步中…" else "立即同步") }
        }
        if (vm.syncBusy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            vm.syncProgressText?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        vm.syncMessage?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (vm.syncIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun WebDavConfigDialog(vm: SettingsViewModel) {
    if (!vm.showWebDavDialog) return
    val cfg = vm.webDavConfig
    var url by remember(vm.showWebDavDialog) { mutableStateOf(cfg.serverUrl) }
    var username by remember(vm.showWebDavDialog) { mutableStateOf(cfg.username) }
    var password by remember(vm.showWebDavDialog) { mutableStateOf("") }
    var remoteDir by remember(vm.showWebDavDialog) {
        mutableStateOf(cfg.remoteDir.ifBlank { WebDavConfig.DEFAULT_REMOTE_DIR })
    }
    var syncFigures by remember(vm.showWebDavDialog) { mutableStateOf(cfg.syncFigures) }
    val fieldShape = RoundedCornerShape(12.dp)

    AlertDialog(
        onDismissRequest = { vm.closeWebDavDialog() },
        title = {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("WebDAV 配置", style = MaterialTheme.typography.titleLarge)
                IconButton(
                    onClick = { vm.closeWebDavDialog() },
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(Icons.Filled.Close, contentDescription = "关闭", modifier = Modifier.size(18.dp))
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FilterChip(
                    selected = url.trim().equals(WebDavConfig.JIANGUOYUN_URL, ignoreCase = true),
                    onClick = {
                        url = WebDavConfig.JIANGUOYUN_URL
                        if (remoteDir.isBlank()) remoteDir = WebDavConfig.DEFAULT_REMOTE_DIR
                    },
                    label = { Text("填入坚果云地址") },
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("服务器地址") },
                    placeholder = { Text(WebDavConfig.JIANGUOYUN_URL) },
                    singleLine = true,
                    shape = fieldShape,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("账号（邮箱）") },
                    singleLine = true,
                    shape = fieldShape,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("应用密码") },
                    placeholder = {
                        Text(if (cfg.hasPassword) "已保存密码，留空保持不变" else "坚果云请填安全设置生成的应用密码")
                    },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    shape = fieldShape,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = remoteDir,
                    onValueChange = { remoteDir = it },
                    label = { Text("云端目录名") },
                    singleLine = true,
                    shape = fieldShape,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("同步插图文件", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "关闭则只同步文字、批注与进度",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = syncFigures, onCheckedChange = { syncFigures = it })
                }
                if (vm.webDavTesting) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                vm.webDavTestResult?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (vm.webDavTestError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = { vm.testWebDavConnection(url, username, password, remoteDir) },
                    enabled = !vm.webDavTesting && url.isNotBlank() && username.isNotBlank() &&
                        (password.isNotBlank() || cfg.hasPassword),
                ) { Text("测试连接") }
                Button(
                    onClick = { vm.saveWebDavConfig(url, username, password, remoteDir, syncFigures) },
                    enabled = url.isNotBlank() && username.isNotBlank() && (password.isNotBlank() || cfg.hasPassword),
                ) { Text("保存") }
            }
        },
        dismissButton = {
            TextButton(onClick = { vm.closeWebDavDialog() }) { Text("取消") }
        },
    )
}

/** 跨机/重装后检测到本地失效加密键时的统一提示卡（设置页与模型页共用） */
@Composable
internal fun SecretResetNoticeBanner() {
    val app = LocalContext.current.applicationContext as? StudyApp ?: return
    val secretResetNotice by app.secretResetNotice.collectAsState()
    if (secretResetNotice.isNullOrBlank()) return
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.errorContainer,
        shape = RoundedCornerShape(12.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = secretResetNotice.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { app.dismissSecretResetNotice() }) {
                Text("知道了")
            }
        }
    }
}

/** 备份与恢复（第 4 期流式 ZIP v2 + 兼容旧版 JSON）：SAF 选位置导出 / 校验后整库替换 */
@Composable
private fun BackupSection(vm: SettingsViewModel) {
    // SAF 存新文件（导出）：系统文件选择器落到用户选的位置
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri -> uri?.let(vm::exportBackup) }
    // SAF 选已有文件（恢复）：先只解析校验，确认框点了才动库
    val restoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let(vm::previewRestore) }
    // 诊断日志导出（数据安全轮）：最近 7 天日志合并成一个 txt
    val diagLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri -> uri?.let(vm::exportDiag) }

    SectionCard {
        Text("备份与恢复", style = MaterialTheme.typography.labelLarge)
        Text(
            "导出全部学习数据为流式 ZIP 压缩包（支持兼容恢复旧版 JSON），换机/重装后可整库恢复；" +
                "API Key 与同步密码不包含在备份里。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("包含 PDF 插图文件", style = MaterialTheme.typography.bodySmall)
            Switch(
                checked = vm.backupIncludeFigures,
                onCheckedChange = vm::toggleBackupIncludeFigures,
                enabled = !vm.backupBusy,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("包含复习评分日志", style = MaterialTheme.typography.bodySmall)
            Switch(
                checked = vm.backupIncludeReviewLogs,
                onCheckedChange = vm::toggleBackupIncludeReviewLogs,
                enabled = !vm.backupBusy,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                enabled = !vm.backupBusy,
                onClick = { exportLauncher.launch(backupFileName()) },
            ) { Text("导出备份") }
            OutlinedButton(
                enabled = !vm.backupBusy,
                onClick = { restoreLauncher.launch(arrayOf("*/*")) },
            ) { Text("从备份恢复") }
        }
        vm.backupMessage?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (vm.backupIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
        }
    }

    // 诊断日志（数据安全轮）：崩溃与 AI 任务失败原因按天滚动记 7 天，这里合并导出
    SectionCard {
        Text("诊断", style = MaterialTheme.typography.labelLarge)
        Text(
            "App 崩溃与 AI 任务失败的原因会自动记录（保留最近 7 天）。遇到问题时导出发给 AI 排障。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(onClick = { diagLauncher.launch(diagFileName()) }) { Text("导出诊断日志") }
    }

    // 恢复确认：明示覆盖语义（整库替换，无法撤销）
    vm.pendingRestore?.let { pending ->
        val s = pending.summary
        AlertDialog(
            onDismissRequest = { vm.cancelRestore() },
            title = { Text("恢复这个备份？") },
            text = {
                val fmtLabel = if (s.formatVersion >= 2) "ZIP v${s.formatVersion}" else "JSON v${s.formatVersion}"
                val extras = buildList {
                    if (s.figureFiles > 0) add("插图 ${s.figureFiles} 张")
                    if (s.reviewLogs > 0) add("复习日志 ${s.reviewLogs} 条")
                }.joinToString("、")
                val extraPart = if (extras.isEmpty()) "" else "、$extras"
                Text(
                    "备份内容（$fmtLabel）：${s.books} 本书、${s.chapters} 章、${s.paragraphs} 段正文、" +
                        "讲解 ${s.paraNotes} 条、批注 ${s.paraMemos} 条$extraPart。\n\n" +
                        "当前全部学习数据（书、讲解、批注、做题与复习记录）将被覆盖，此操作无法撤销。",
                )
            },
            confirmButton = {
                Button(
                    onClick = { vm.confirmRestore() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text("覆盖并恢复")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { vm.cancelRestore() }) { Text("取消") }
            },
        )
    }
}

/** 导出文件默认名：studyfriend-backup-20261211-1530.zip */
private fun backupFileName(): String {
    val stamp = java.time.LocalDateTime.now()
        .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))
    return "studyfriend-backup-$stamp.zip"
}

/** 诊断日志导出默认名：studyfriend-diag-20261025-1530.txt */
private fun diagFileName(): String {
    val stamp = java.time.LocalDateTime.now()
        .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))
    return "studyfriend-diag-$stamp.txt"
}

/** 离线朗读模型下载管理区（TTS 双模式之「离线模型」）：状态/进度/下载/删除。
 *  下载是 App 级任务（TtsModelManager 自持 scope），离开设置页继续、回页看进度。 */
@Composable
private fun TtsModelSection(vm: SettingsViewModel) {
    val dl by TtsModelManager.state.collectAsState()
    var confirmDelete by remember { mutableStateOf(false) }
    // 非下载中状态变化后刷新就绪状态（下载完成/删除/失败都走这里）
    LaunchedEffect(dl) {
        if (dl !is TtsModelManager.DownloadState.Running) vm.refreshTtsModel()
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        when (val s = dl) {
            is TtsModelManager.DownloadState.Running -> {
                val pct = if (s.total > 0) (s.done * 100 / s.total).toInt() else 0
                Text(
                    "正在下载离线朗读模型：${mb(s.done)} / ${mb(s.total)} MB（$pct%，中断后可续传）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LinearProgressIndicator(
                    progress = { if (s.total > 0) (s.done.toFloat() / s.total).coerceIn(0f, 1f) else 0f },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            is TtsModelManager.DownloadState.Failed -> {
                Text(
                    "下载失败：${s.message}（已下内容保留，点下载从断点继续）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                OutlinedButton(onClick = { vm.startModelDownload() }) { Text("继续下载") }
            }

            else -> {
                if (vm.ttsModelReady) {
                    Text(
                        "离线朗读模型已就绪（${mb(vm.ttsModelBytes)} MB）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(onClick = { confirmDelete = true }) { Text("删除模型") }
                } else {
                    Text(
                        "离线朗读模型未下载（全套约 215MB，国内镜像直连，支持断点续传）" +
                            if (vm.ttsModelBytes > 0) "，已下 ${mb(vm.ttsModelBytes)} MB" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(onClick = { vm.startModelDownload() }) { Text("下载模型") }
                }
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("删除离线朗读模型？") },
            text = { Text("会释放约 ${mb(vm.ttsModelBytes)} MB 空间；下次想用需要重新下载（支持断点续传）。朗读引擎可随时切回「手机自带」。") },
            confirmButton = {
                Button(onClick = {
                    confirmDelete = false
                    vm.deleteTtsModel()
                }) { Text("删除") }
            },
            dismissButton = {
                OutlinedButton(onClick = { confirmDelete = false }) { Text("取消") }
            },
        )
    }
}

private fun mb(bytes: Long): String = "%.1f".format(bytes / 1048576.0)
