package com.studyfriend.app

import android.app.Application
import android.os.Build
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.AiGate
import com.studyfriend.app.data.ai.AiPauseController
import com.studyfriend.app.data.ai.ResilientSecretStore
import com.studyfriend.app.data.ai.SecretStore
import com.studyfriend.app.data.bg.AndroidLongTaskDriver
import com.studyfriend.app.data.bg.LongTaskCoordinator
import com.studyfriend.app.data.bg.NoOpForegroundServiceDriver
import com.studyfriend.app.data.db.StudyDatabase
import com.studyfriend.app.data.study.AiClientChatJsonFn
import com.studyfriend.app.data.study.AiClientChatTextFn
import com.studyfriend.app.data.study.BookAnalysisRunner
import com.studyfriend.app.data.study.ChapterAnalysisRunner
import com.studyfriend.app.data.study.NoteRunner
import com.studyfriend.app.data.study.OverviewRunner
import com.studyfriend.app.data.study.RoughReadRunner
import com.studyfriend.app.data.study.SummaryRunner
import com.studyfriend.app.data.tts.AndroidAudioFocusManager
import com.studyfriend.app.data.tts.AndroidNoisyMonitor
import com.studyfriend.app.data.tts.AndroidTtsEngine
import com.studyfriend.app.data.tts.AndroidTtsPlaybackServiceDriver
import com.studyfriend.app.data.tts.EdgeTtsEngine
import com.studyfriend.app.data.tts.NoOpAudioFocusController
import com.studyfriend.app.data.tts.NoOpNoisyMonitor
import com.studyfriend.app.data.tts.NoOpTtsPlaybackServiceDriver
import com.studyfriend.app.data.tts.RoomChapterSourceLoader
import com.studyfriend.app.data.tts.SherpaTtsEngine
import com.studyfriend.app.data.tts.TtsEngineMode
import com.studyfriend.app.data.tts.TtsPlaybackController
import com.studyfriend.app.data.tts.TtsPlayer
import com.studyfriend.app.data.vision.VisionScheduler
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

class StudyApp : Application() {
    @Volatile
    private var dbInitialized = false

    @Volatile
    private var longTaskInitialized = false

    @Volatile
    private var ttsInitialized = false

    private val isRobolectricEnv: Boolean
        get() = Build.FINGERPRINT.equals("robolectric", ignoreCase = true)

    val database: StudyDatabase by lazy {
        dbInitialized = true
        StudyDatabase.build(this)
    }

    /** 全局未捕获协程异常处理：记诊断日志，避免后台协程异常外泄带崩应用或污染单测线程 */
    private val appExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        com.studyfriend.app.data.DiagLog.e("AppScope", "后台协程未捕获异常", throwable)
    }

    /** 应用级协程作用域：页面退出也不取消的写库/UI 外任务（标记读完等） */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + appExceptionHandler)

    /** 全局 AI 互斥：粗读与讲解共用一把锁，任何时刻只跑一个 AI 任务（M4b §2.5） */
    val aiGate: AiGate = AiGate()

    /** 全局 AI 优雅暂停控制器：在途流式照常接收落库，不再发新请求 */
    val aiPauseController: AiPauseController = AiPauseController()

    /**
     * 阅读计时零头结转（批A：碎片会话不再丢失）：不足 1 分钟的余数挂在 app 级，
     * 下次阅读合计入账——频繁切 App 的 40~50 秒碎片会话也能攒成整分钟。
     * 跨书切换时余数可能记到后一本书头上，误差 ≤1 分钟，总量守恒。
     */
    @Volatile var readingPendingMs: Long = 0L

    /**
     * 音量键翻页 hook（实景体验轮第六波，借鉴 legado）：阅读页在前台且开关打开时注册，
     * MainActivity.dispatchKeyEvent 命中音量键转交这里——返回 true 表示已消费（拦住系统
     * 音量弹条）。参数 +1=下一页 / -1=上一页。非阅读页恒为 null，音量键走系统默认。
     */
    @Volatile var volumeKeyTurnHook: ((dir: Int) -> Boolean)? = null

    /** 应用级密钥仓单例（OPT-A）：keystore 优先、软件密钥兜底；设置页与双 Runner 共享 */
    val secretStore: SecretStore by lazy { ResilientSecretStore(applicationContext) }

    /** 设置仓库（无状态、读时解密）：双 Runner 与视觉后台 Worker 共享一份（质检 P2-5） */
    val settingsRepo: SettingsRepository by lazy { SettingsRepository(database, secretStore) }

    /** 启动密钥审计发现跨机/重装后不可解密条目时的提示；用户点“知道了”后清空 */
    private val _secretResetNotice = MutableStateFlow<String?>(null)
    val secretResetNotice: StateFlow<String?> = _secretResetNotice.asStateFlow()

    fun dismissSecretResetNotice() {
        _secretResetNotice.value = null
    }

    /** 全局唯一粗读任务管理：返回书架/换页不中断，start 前自动替换旧任务 */
    val roughReadRunner: RoughReadRunner by lazy {
        RoughReadRunner(
            db = database,
            context = applicationContext,
            settings = settingsRepo,
            chatJsonFn = AiClientChatJsonFn,
            scope = appScope,
            gate = aiGate,
            pauseController = aiPauseController,
        )
    }

    /** 全局唯一讲解队列：与粗读经 aiGate 互斥（M4b §2.7） */
    val noteRunner: NoteRunner by lazy {
        NoteRunner(
            db = database,
            context = applicationContext,
            settings = settingsRepo,
            chatTextFn = AiClientChatTextFn,
            scope = appScope,
            gate = aiGate,
            pauseController = aiPauseController,
        )
    }

    /** 全局唯一总结包任务：与前两者经 aiGate 互斥（M5 §2.5） */
    val summaryRunner: SummaryRunner by lazy {
        SummaryRunner(
            db = database,
            context = applicationContext,
            settings = settingsRepo,
            scope = appScope,
            gate = aiGate,
            pauseController = aiPauseController,
        )
    }

    /** 全局唯一全书总览任务：与前三者经 aiGate 互斥（M6 §2.6） */
    val overviewRunner: OverviewRunner by lazy {
        OverviewRunner(
            db = database,
            context = applicationContext,
            settings = settingsRepo,
            scope = appScope,
            gate = aiGate,
            pauseController = aiPauseController,
        )
    }

    /** 统一后台长任务保活协调器（第 4 期）：全书分析 / 一章到底 / OCR 导入共用单一 dataSync 前台服务 */
    val longTaskCoordinator: LongTaskCoordinator by lazy {
        longTaskInitialized = true
        LongTaskCoordinator(
            driver = if (isRobolectricEnv) NoOpForegroundServiceDriver else AndroidLongTaskDriver(applicationContext),
        )
    }

    /** 全局唯一一键分析任务（阅读体验轮）：逐章「粗读→讲解」自动推进，经 aiGate 互斥 */
    val bookAnalysisRunner: BookAnalysisRunner by lazy {
        BookAnalysisRunner(
            db = database,
            context = applicationContext,
            settings = settingsRepo,
            chatJsonFn = AiClientChatJsonFn,
            chatTextFn = AiClientChatTextFn,
            scope = appScope,
            gate = aiGate,
            longTaskCoordinator = longTaskCoordinator,
            pauseController = aiPauseController,
        )
    }

    /** 全局唯一「一章到底」任务（2026-11-29）：单章「粗读→讲解→总结」串行，经 aiGate 互斥 */
    val chapterAnalysisRunner: ChapterAnalysisRunner by lazy {
        ChapterAnalysisRunner(
            db = database,
            context = applicationContext,
            settings = settingsRepo,
            chatJsonFn = AiClientChatJsonFn,
            chatTextFn = AiClientChatTextFn,
            scope = appScope,
            gate = aiGate,
            longTaskCoordinator = longTaskCoordinator,
            pauseController = aiPauseController,
        )
    }

    private val androidTtsEngine: AndroidTtsEngine by lazy { AndroidTtsEngine(applicationContext) }
    private val sherpaTtsEngine: SherpaTtsEngine by lazy { SherpaTtsEngine(applicationContext) }
    private val edgeTtsEngine: EdgeTtsEngine by lazy { EdgeTtsEngine(applicationContext) }

    /** 应用级听书协调器（第 4 期）：离开阅读页/锁屏继续朗读，接管 MediaSession/音频焦点/蓝牙断开 */
    val ttsController: TtsPlaybackController by lazy {
        ttsInitialized = true
        val player = TtsPlayer(androidTtsEngine, appScope, sherpaTtsEngine, edgeTtsEngine)
        val sandbox = isRobolectricEnv
        TtsPlaybackController(
            player = player,
            scope = appScope,
            audioFocus = if (sandbox) NoOpAudioFocusController else AndroidAudioFocusManager(applicationContext),
            noisyMonitor = if (sandbox) NoOpNoisyMonitor else AndroidNoisyMonitor(applicationContext),
            serviceDriver = if (sandbox) NoOpTtsPlaybackServiceDriver else AndroidTtsPlaybackServiceDriver(applicationContext),
            chapterLoader = RoomChapterSourceLoader(database),
        )
    }

    /** 将设置库中的朗读引擎、语速与 Edge 音色同步到应用级听书控制器 */
    suspend fun refreshTtsConfig() {
        val rate = settingsRepo.ttsRate()
        val modeStr = settingsRepo.ttsEngineMode()
        val voice = settingsRepo.ttsEdgeVoice()
        androidTtsEngine.rate = rate
        sherpaTtsEngine.rate = rate
        edgeTtsEngine.rate = rate
        edgeTtsEngine.voice = voice
        ttsController.updateConfig(
            when (modeStr) {
                SettingsRepository.TTS_ENGINE_LOCAL -> TtsEngineMode.LOCAL
                SettingsRepository.TTS_ENGINE_EDGE -> TtsEngineMode.EDGE
                else -> TtsEngineMode.SYSTEM
            },
        )
    }

    override fun onCreate() {
        super.onCreate()
        com.studyfriend.app.data.ai.AiLogBus.usagePersister = { profileId, profileName, model, source, usage, createdAt ->
            appScope.launch(Dispatchers.IO) {
                runCatching {
                    database.aiUsageDao().insert(
                        com.studyfriend.app.data.db.AiUsageEntity(
                            profileId = profileId,
                            profileName = profileName,
                            model = model,
                            source = source,
                            promptTokens = usage.promptTokens,
                            completionTokens = usage.completionTokens,
                            totalTokens = usage.totalTokens,
                            costCny = usage.costCny,
                            createdAt = createdAt,
                        ),
                    )
                }
            }
        }
        val isRobolectric = Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
        if (isRobolectric) {
            // Robolectric 测试沙盒每用例重建 Application，仅初始化日志目录，避免反复堆叠全局异常处理器链
            com.studyfriend.app.data.DiagLog.installDir(File(filesDir, "logs"))
            return
        }
        // 诊断日志（数据安全轮）：崩溃捕获 + AI 任务失败原因，filesDir/logs/ 滚动 7 天；
        // 设置页「导出诊断日志」可把最近几天合并发给 AI 排障。须在任何 Runner 启动前挂好
        com.studyfriend.app.data.DiagLog.install(this)
        // 启动密钥审计：跨机恢复或重装导致 KeyStore 密钥重置时，仅清理永久不可解密条目并引导重填
        appScope.launch(Dispatchers.IO) {
            runCatching { settingsRepo.auditUnreadableSecrets() }
                .onSuccess { cleaned ->
                    if (cleaned > 0) {
                        _secretResetNotice.value = "检测到本机加密密钥已重置（常见于换机或重装恢复），" +
                            "已自动清理 $cleaned 项失效密钥配置，请重新填写 API Key 或同步密码。"
                    }
                }
                .onFailure { com.studyfriend.app.data.DiagLog.e("Secret", "启动密钥审计失败", it) }
        }
        // 视觉后台队列断点续跑（OPT-F）：进程死亡/设备重启后，把仍有 PENDING 页的书
        // 重新挂上 WorkManager（KEEP 不打断在跑的任务；WorkManager 自身持久化是主保障）
        appScope.launch {
            runCatching { VisionScheduler.restorePending(database, this@StudyApp) }
                .onFailure { com.studyfriend.app.data.DiagLog.e("VisionScheduler", "启动恢复视觉队列失败", it) }
        }
        // 复习到期提醒（功能补齐轮）：按设置注册/取消每日查询任务（默认开；关 = 取消注册）。
        // runCatching：WorkManager 未初始化的环境静默跳过，不拦启动
        appScope.launch {
            runCatching {
                if (settingsRepo.reviewReminderEnabled()) {
                    com.studyfriend.app.data.study.ReviewReminderWorker.schedule(this@StudyApp)
                } else {
                    com.studyfriend.app.data.study.ReviewReminderWorker.cancel(this@StudyApp)
                }
            }
        }
    }

    override fun onTerminate() {
        if (ttsInitialized) {
            runCatching { ttsController.shutdown() }
        }
        if (longTaskInitialized) {
            runCatching { longTaskCoordinator.cancel(null) }
        }
        appScope.cancel()
        if (dbInitialized) {
            runCatching { database.close() }
        }
        super.onTerminate()
    }
}
