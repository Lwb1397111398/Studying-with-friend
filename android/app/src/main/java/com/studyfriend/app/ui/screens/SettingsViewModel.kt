package com.studyfriend.app.ui.screens

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.BackupException
import com.studyfriend.app.data.BackupManager
import com.studyfriend.app.data.BackupOptions
import com.studyfriend.app.data.BackupSummary
import com.studyfriend.app.data.DiagLog
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.sync.OkHttpWebDavClient
import com.studyfriend.app.data.sync.WebDavConfig
import com.studyfriend.app.data.sync.WebDavException
import com.studyfriend.app.data.sync.WebDavSyncEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置页（瘦身版）：模型类配置全部移入「模型」页（ModelsScreen），这里只剩
 * 讲解详略档位 + 应用更新（UpdateViewModel）+ 模型页入口的状态摘要
 * + 备份与恢复（数据安全轮）。
 */
class SettingsViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = SettingsRepository((app as StudyApp).database, (app as StudyApp).secretStore)

    /** 讲解详略三档：即选即存 */
    var detailLevel by mutableStateOf("标准")
        private set

    /** 外观主题三态（功能补齐轮）：即选即存，MainActivity watch 键即时生效 */
    var themeMode by mutableStateOf(SettingsRepository.THEME_SYSTEM)
        private set

    /** 朗读语速（功能补齐轮正文听书）：0.5~2.0 倍，即拖即存（松手才落库由 UI 控制） */
    var ttsRate by mutableStateOf(SettingsRepository.DEFAULT_TTS_RATE)
        private set

    /** 复习到期提醒（功能补齐轮）：开关即点即存 + 同步注册/取消每日任务 */
    var reviewReminder by mutableStateOf(true)
        private set

    /** 每日阅读目标分钟（P1-⑤）：进度环/热力图色阶基准；步进调节即点即存 */
    var dailyGoal by mutableStateOf(SettingsRepository.DEFAULT_READ_GOAL)
        private set

    /** AI 最大并发（2026-12-11）：可并发的批量任务在途请求上限，1 = 全串联；步进即点即存 */
    var aiConcurrency by mutableStateOf(com.studyfriend.app.data.ai.AiConcurrency.DEFAULT)
        private set

    fun changeAiConcurrency(n: Int) {
        val clamped = n.coerceIn(
            com.studyfriend.app.data.ai.AiConcurrency.MIN,
            com.studyfriend.app.data.ai.AiConcurrency.MAX,
        )
        if (clamped == aiConcurrency) return
        aiConcurrency = clamped
        viewModelScope.launch {
            try {
                repo.saveAiMaxConcurrency(clamped)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 保存失败静默，重进回读真实值
            }
        }
    }

    /** 讲解批大小（2026-12-12 请求合并）：一次请求打包几个讲解单元，1 = 逐单元旧行为 */
    var noteBatch by mutableStateOf(com.studyfriend.app.data.ai.AiBudgets.NOTE_BATCH_DEFAULT)
        private set

    fun changeNoteBatch(n: Int) {
        val clamped = n.coerceIn(
            com.studyfriend.app.data.ai.AiBudgets.NOTE_BATCH_MIN,
            com.studyfriend.app.data.ai.AiBudgets.NOTE_BATCH_MAX,
        )
        if (clamped == noteBatch) return
        noteBatch = clamped
        viewModelScope.launch {
            try {
                repo.saveAiNoteBatch(clamped)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 保存失败静默，重进回读真实值
            }
        }
    }

    fun changeDailyGoal(min: Int) {
        val clamped = min.coerceIn(SettingsRepository.READ_GOAL_MIN, SettingsRepository.READ_GOAL_MAX)
        if (clamped == dailyGoal) return
        dailyGoal = clamped
        viewModelScope.launch { repo.saveDailyGoalMinutes(clamped) }
    }

    // —— 备份与恢复（数据安全轮）——
    private val backupManager: BackupManager by lazy {
        val app = getApplication<StudyApp>()
        BackupManager(app.database, app.filesDir)
    }

    /** 备份进行中（导出/恢复共用，按钮防重入） */
    var backupBusy by mutableStateOf(false)
        private set

    /** 最近一次备份操作的结果提示；null=无提示 */
    var backupMessage by mutableStateOf<String?>(null)
        private set
    var backupIsError by mutableStateOf(false)
        private set

    /** 待确认的恢复（预览成功后非空，确认框展示；confirmRestore 执行整库替换） */
    var pendingRestore by mutableStateOf<PendingRestore?>(null)
        private set

    /** 流式 ZIP 备份选项（第 4 期） */
    var backupIncludeFigures by mutableStateOf(true)
        private set
    var backupIncludeReviewLogs by mutableStateOf(true)
        private set

    fun toggleBackupIncludeFigures(enabled: Boolean) {
        backupIncludeFigures = enabled
    }

    fun toggleBackupIncludeReviewLogs(enabled: Boolean) {
        backupIncludeReviewLogs = enabled
    }

    /** 导出备份到 SAF 选定的位置（默认流式 ZIP v2） */
    fun exportBackup(uri: Uri) {
        if (backupBusy) return
        backupBusy = true
        backupMessage = null
        val options = BackupOptions(
            includeFigures = backupIncludeFigures,
            includeReviewLogs = backupIncludeReviewLogs,
        )
        viewModelScope.launch {
            try {
                val app = getApplication<StudyApp>()
                val summary = withContext(Dispatchers.IO) {
                    app.contentResolver.openOutputStream(uri)?.use { backupManager.exportZipTo(it, options) }
                }
                if (summary == null) {
                    backupIsError = true
                    backupMessage = "导出失败：无法写入所选位置"
                } else {
                    backupIsError = false
                    val extras = buildList {
                        if (summary.figureFiles > 0) add("插图 ${summary.figureFiles} 张")
                        if (summary.reviewLogs > 0) add("复习日志 ${summary.reviewLogs} 条")
                    }.joinToString("、")
                    val suffix = if (extras.isEmpty()) "" else "、$extras"
                    backupMessage = "已导出 ZIP 备份：${summary.books} 本书、${summary.chapters} 章、" +
                        "${summary.paragraphs} 段正文（讲解 ${summary.paraNotes} 条、批注 ${summary.paraMemos} 条$suffix）"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                backupIsError = true
                backupMessage = "导出失败：${e.message ?: e.javaClass.simpleName}"
            } finally {
                backupBusy = false
            }
        }
    }

    /** 恢复第一步：选文件后只解析校验（不动库），成功弹确认框 */
    fun previewRestore(uri: Uri) {
        backupMessage = null
        viewModelScope.launch {
            try {
                val app = getApplication<StudyApp>()
                val summary = withContext(Dispatchers.IO) {
                    app.contentResolver.openInputStream(uri)?.use { backupManager.peek(it) }
                }
                if (summary == null) {
                    backupIsError = true
                    backupMessage = "恢复失败：无法读取所选文件"
                } else {
                    pendingRestore = PendingRestore(uri, summary)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackupException) {
                backupIsError = true
                backupMessage = e.message ?: "备份文件无效"
            } catch (e: Exception) {
                backupIsError = true
                backupMessage = "读取备份失败：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    /** 恢复第二步：确认框点「覆盖并恢复」后执行整库替换 */
    fun confirmRestore() {
        val pending = pendingRestore ?: return
        if (backupBusy) return
        backupBusy = true
        pendingRestore = null
        backupMessage = null
        viewModelScope.launch {
            try {
                val app = getApplication<StudyApp>()
                val summary = withContext(Dispatchers.IO) {
                    app.contentResolver.openInputStream(pending.uri)?.use { backupManager.restoreFrom(it) }
                }
                if (summary == null) {
                    backupIsError = true
                    backupMessage = "恢复失败：无法读取所选文件"
                } else {
                    backupIsError = false
                    val extras = buildList {
                        if (summary.figureFiles > 0) add("插图 ${summary.figureFiles} 张")
                        if (summary.reviewLogs > 0) add("复习日志 ${summary.reviewLogs} 条")
                    }.joinToString("、")
                    val extraText = if (extras.isEmpty()) "" else "（含$extras）"
                    backupMessage = "已恢复 ${summary.books} 本书、${summary.chapters} 章、" +
                        "${summary.paragraphs} 段正文$extraText；AI Key 未受影响，如模型配置有变请到模型页核对"
                    // 恢复换掉了整套学习数据，回读设置页自身状态防止显示残留旧值
                    themeMode = repo.themeMode()
                    ttsRate = repo.ttsRate()
                    detailLevel = repo.detailLevel()
                    reviewReminder = repo.reviewReminderEnabled()
                    ttsEngine = repo.ttsEngineMode()
                    ttsEdgeVoice = repo.ttsEdgeVoice()
                    aiConcurrency = repo.aiMaxConcurrency()
                    noteBatch = repo.aiNoteBatch()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackupException) {
                backupIsError = true
                backupMessage = "恢复失败：${e.message}（当前数据未被改动）"
            } catch (e: Exception) {
                backupIsError = true
                backupMessage = "恢复失败：${e.message ?: e.javaClass.simpleName}（当前数据未被改动）"
            } finally {
                backupBusy = false
            }
        }
    }

    /** 取消恢复（确认框 dismiss） */
    fun cancelRestore() {
        pendingRestore = null
    }

    /** 待确认恢复：所选文件 + 预览统计 */
    data class PendingRestore(val uri: Uri, val summary: BackupSummary)

    // —— WebDAV 云同步（第 2 期：坚果云等双端增量同步）——

    var webDavConfig by mutableStateOf(WebDavConfig())
        private set
    var showWebDavDialog by mutableStateOf(false)
        private set
    var webDavTesting by mutableStateOf(false)
        private set
    var webDavTestResult by mutableStateOf<String?>(null)
        private set
    var webDavTestError by mutableStateOf(false)
        private set
    var syncBusy by mutableStateOf(false)
        private set
    var syncProgressText by mutableStateOf<String?>(null)
        private set
    var syncMessage by mutableStateOf<String?>(null)
        private set
    var syncIsError by mutableStateOf(false)
        private set

    fun openWebDavDialog() {
        webDavTestResult = null
        webDavTestError = false
        showWebDavDialog = true
    }

    fun closeWebDavDialog() {
        showWebDavDialog = false
    }

    fun testWebDavConnection(
        serverUrl: String,
        username: String,
        passwordInput: String,
        remoteDir: String,
    ) {
        if (webDavTesting) return
        webDavTesting = true
        webDavTestResult = null
        webDavTestError = false
        viewModelScope.launch {
            try {
                val url = serverUrl.trim()
                val user = username.trim()
                val pass = passwordInput.ifBlank { repo.decryptWebDavPasswordOrNull().orEmpty() }
                if (url.isBlank() || user.isBlank() || pass.isBlank()) {
                    webDavTestError = true
                    webDavTestResult = "请先填好服务器地址、账号和密码"
                    return@launch
                }
                val client = OkHttpWebDavClient(url, user, pass, remoteDir)
                client.testConnection()
                webDavTestError = false
                webDavTestResult = "连接成功！"
            } catch (e: CancellationException) {
                throw e
            } catch (e: WebDavException) {
                webDavTestError = true
                webDavTestResult = e.message ?: "连接失败"
            } catch (e: Exception) {
                webDavTestError = true
                webDavTestResult = "连接失败：${e.message ?: e.javaClass.simpleName}"
            } finally {
                webDavTesting = false
            }
        }
    }

    fun saveWebDavConfig(
        serverUrl: String,
        username: String,
        passwordInput: String,
        remoteDir: String,
        syncFigures: Boolean,
    ) {
        viewModelScope.launch {
            repo.saveWebDavConfig(
                serverUrl = serverUrl,
                username = username,
                passwordPlain = passwordInput.takeIf { it.isNotBlank() },
                remoteDir = remoteDir,
                syncFigures = syncFigures,
            )
            webDavConfig = repo.loadWebDavConfig()
            showWebDavDialog = false
            syncMessage = "WebDAV 配置已保存"
            syncIsError = false
        }
    }

    fun syncWebDavNow() {
        if (syncBusy) return
        syncBusy = true
        syncProgressText = "正在连接 WebDAV…"
        syncMessage = null
        syncIsError = false
        viewModelScope.launch {
            try {
                val cfg = repo.loadWebDavConfig()
                if (!cfg.isConfigured) {
                    syncIsError = true
                    syncMessage = "请先配置 WebDAV 地址、账号和应用密码"
                    return@launch
                }
                val pass = repo.decryptWebDavPasswordOrNull()
                if (pass.isNullOrBlank()) {
                    syncIsError = true
                    syncMessage = "WebDAV 密码未能解密或尚未填写，请点「配置」重填密码"
                    return@launch
                }
                val app = getApplication<StudyApp>()
                val client = OkHttpWebDavClient(cfg.serverUrl, cfg.username, pass, cfg.remoteDir)
                val engine = WebDavSyncEngine(
                    db = app.database,
                    filesDir = app.filesDir,
                    transport = client,
                    syncFigures = cfg.syncFigures,
                )
                val report = engine.sync { p ->
                    syncProgressText = if (p.detail.isBlank()) p.stage else "${p.stage}：${p.detail}"
                }
                val summary = report.toSummaryText()
                repo.saveWebDavLastSync(report.syncedAt, summary)
                webDavConfig = repo.loadWebDavConfig()
                syncIsError = false
                syncMessage = "同步完成：$summary"
                refreshAfterSync()
            } catch (e: CancellationException) {
                throw e
            } catch (e: WebDavException) {
                DiagLog.e("WebDavSync", "同步失败", e)
                syncIsError = true
                syncMessage = e.message ?: "同步失败"
            } catch (e: Exception) {
                DiagLog.e("WebDavSync", "同步异常", e)
                syncIsError = true
                syncMessage = "同步失败：${e.message ?: e.javaClass.simpleName}"
            } finally {
                syncBusy = false
                syncProgressText = null
            }
        }
    }

    private suspend fun refreshAfterSync() {
        themeMode = repo.themeMode()
        ttsRate = repo.ttsRate()
        detailLevel = repo.detailLevel()
        reviewReminder = repo.reviewReminderEnabled()
        ttsEngine = repo.ttsEngineMode()
        ttsEdgeVoice = repo.ttsEdgeVoice()
        dailyGoal = repo.readDailyGoalMinutes()
        aiConcurrency = repo.aiMaxConcurrency()
        noteBatch = repo.aiNoteBatch()
        refreshSummary()
    }

    // —— 诊断日志导出（数据安全轮）——

    /** 导出诊断日志到 SAF 选定位置（最近 7 天合并为一个 txt，发给 AI 排障用） */
    fun exportDiag(uri: Uri) {
        viewModelScope.launch {
            try {
                val app = getApplication<StudyApp>()
                val text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.studyfriend.app.data.DiagLog.export()
                }
                if (text.isBlank()) {
                    backupIsError = true
                    backupMessage = "还没有诊断日志可导出（正常使用中未发生崩溃或 AI 任务失败）"
                } else {
                    app.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
                    backupIsError = false
                    backupMessage = "诊断日志已导出，可把文件发给 AI 帮你排障"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                backupIsError = true
                backupMessage = "导出诊断日志失败：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    /** 朗读引擎（TTS 三模式）：即点即存，下次朗读生效 */
    var ttsEngine by mutableStateOf(SettingsRepository.TTS_ENGINE_EDGE)
        private set

    /** Edge 在线朗读音色（选「Edge 在线」引擎时设置页展示音色行） */
    var ttsEdgeVoice by mutableStateOf(SettingsRepository.EDGE_VOICE_XIAOXIAO)
        private set

    /** 离线朗读模型就绪与已下字节（设置页下载管理区展示用，refreshTtsModel 刷新） */
    var ttsModelReady by mutableStateOf(false)
        private set
    var ttsModelBytes by mutableStateOf(0L)
        private set

    /** 模型入口摘要：主力模型名与 Key/讲解/视觉的生效状态，进设置页时刷新 */
    var mainModel by mutableStateOf("")
        private set
    var keyReady by mutableStateOf(false)
        private set
    var noteSummary by mutableStateOf("跟随主力")
        private set
    var visionSummary by mutableStateOf("关")
        private set

    init {
        refreshSummary()
        viewModelScope.launch { detailLevel = repo.detailLevel() }
        viewModelScope.launch { themeMode = repo.themeMode() }
        viewModelScope.launch { ttsRate = repo.ttsRate() }
        viewModelScope.launch { reviewReminder = repo.reviewReminderEnabled() }
        viewModelScope.launch { dailyGoal = repo.readDailyGoalMinutes() }
        viewModelScope.launch { aiConcurrency = repo.aiMaxConcurrency() }
        viewModelScope.launch { noteBatch = repo.aiNoteBatch() }
        viewModelScope.launch { ttsEngine = repo.ttsEngineMode() }
        viewModelScope.launch { ttsEdgeVoice = repo.ttsEdgeVoice() }
        viewModelScope.launch { webDavConfig = repo.loadWebDavConfig() }
        refreshTtsModel()
        // 下载结束（成功/失败/中断）后刷新就绪状态与已下字节
        viewModelScope.launch {
            com.studyfriend.app.data.tts.TtsModelManager.state.collect {
                if (it !is com.studyfriend.app.data.tts.TtsModelManager.DownloadState.Running) refreshTtsModel()
            }
        }
    }

    /** 从模型页改完配置返回设置页时刷新摘要（2026-11-15 起读档案体系） */
    fun refreshSummary() {
        viewModelScope.launch {
            try {
                val s = repo.loadLlm()
                val main = s.profiles.firstOrNull { it.id == s.assign.main } ?: s.profiles.firstOrNull()
                mainModel = main?.model.orEmpty()
                keyReady = main != null && main.id in s.keyIds
                noteSummary = s.assign.note.takeIf { it.isNotBlank() }
                    ?.let { id -> s.profiles.firstOrNull { it.id == id }?.name } ?: "跟随主力"
                val visionProfile = s.assign.vision.takeIf { it.isNotBlank() }
                    ?.let { id -> s.profiles.firstOrNull { it.id == id }?.name } ?: "跟随主力"
                visionSummary = if (repo.load().visionEnabled) visionProfile else "已关闭"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 摘要只是展示，读失败静默保留旧值（正常路径 loadLlm 不会抛）
            }
        }
    }

    /** 讲解详略三档（总计划 §1 目标 7）：即点即存，独立于保存按钮 */
    fun chooseDetailLevel(level: String) {
        if (level !in SettingsRepository.DETAIL_LEVELS || level == detailLevel) return
        detailLevel = level
        viewModelScope.launch {
            try {
                repo.saveDetailLevel(level)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 档位保存失败不阻塞界面；下拉重进会回读库里的真实值
            }
        }
    }

    /** 外观主题三态：即点即存 */
    fun chooseThemeMode(mode: String) {
        if (mode !in SettingsRepository.THEME_MODES || mode == themeMode) return
        themeMode = mode
        viewModelScope.launch {
            try {
                repo.saveThemeMode(mode)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 同讲解详略：保存失败静默，重进回读真实值
            }
        }
    }

    /** 朗读语速：拖动结束落库（UI 侧 onChange 更新内存态、onValueChangeFinished 调本方法） */
    fun chooseTtsRate(rate: Float) {
        val clamped = rate.coerceIn(SettingsRepository.TTS_RATE_MIN, SettingsRepository.TTS_RATE_MAX)
        ttsRate = clamped
        viewModelScope.launch {
            try {
                repo.saveTtsRate(clamped)
                getApplication<StudyApp>().refreshTtsConfig()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 保存失败静默，重进回读真实值
            }
        }
    }

    /** 朗读引擎：即点即存（Edge 在线 / 手机自带 / 离线模型），下次朗读生效 */
    fun chooseTtsEngine(mode: String) {
        // 2026-11-28 修：白名单漏了 edge——点「Edge 在线」chip 被卫语句弹掉（装机实录
        // 「Edge 无法点击」根因），三选补全
        if (mode != SettingsRepository.TTS_ENGINE_SYSTEM &&
            mode != SettingsRepository.TTS_ENGINE_LOCAL &&
            mode != SettingsRepository.TTS_ENGINE_EDGE
        ) return
        ttsEngine = mode
        viewModelScope.launch {
            try {
                repo.saveTtsEngineMode(mode)
                getApplication<StudyApp>().refreshTtsConfig()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 保存失败静默，重进回读真实值
            }
        }
    }

    /** Edge 在线朗读音色：即点即存，下一句朗读生效 */
    fun chooseTtsEdgeVoice(voice: String) {
        if (voice != SettingsRepository.EDGE_VOICE_XIAOXIAO && voice != SettingsRepository.EDGE_VOICE_YUNXI) return
        ttsEdgeVoice = voice
        viewModelScope.launch {
            try {
                repo.saveTtsEdgeVoice(voice)
                getApplication<StudyApp>().refreshTtsConfig()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 保存失败静默，重进回读真实值
            }
        }
    }

    /** 刷新离线朗读模型的就绪状态与已下字节 */
    fun refreshTtsModel() {
        val app = getApplication<StudyApp>()
        ttsModelReady = com.studyfriend.app.data.tts.TtsModelManager.isTtsReady(app)
        ttsModelBytes = com.studyfriend.app.data.tts.TtsModelManager.downloadedBytes(app)
    }

    /** 开始下载离线朗读模型（App 级任务，离开设置页继续；重复点幂等） */
    fun startModelDownload() {
        com.studyfriend.app.data.tts.TtsModelManager.startDownload(getApplication<StudyApp>())
    }

    /** 删除离线朗读模型（可再生数据，UI 二次确认后调用） */
    fun deleteTtsModel() {
        com.studyfriend.app.data.tts.TtsModelManager.deleteTtsModel(getApplication<StudyApp>())
        refreshTtsModel()
    }

    /** 复习到期提醒：开关即点即存 + 同步注册/取消每日查询任务 */
    fun chooseReviewReminder(enabled: Boolean) {
        if (enabled == reviewReminder) return
        reviewReminder = enabled
        val app = getApplication<StudyApp>()
        viewModelScope.launch {
            try {
                repo.saveReviewReminderEnabled(enabled)
                // runCatching：WorkManager 未初始化的环境（测试沙盒）静默跳过
                runCatching {
                    if (enabled) {
                        com.studyfriend.app.data.study.ReviewReminderWorker.schedule(app)
                    } else {
                        com.studyfriend.app.data.study.ReviewReminderWorker.cancel(app)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 保存失败静默，重进回读真实值
            }
        }
    }
}
