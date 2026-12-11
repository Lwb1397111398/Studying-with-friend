package com.studyfriend.app.data.tts

import android.media.AudioManager
import com.studyfriend.app.data.DiagLog
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.StudyDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** 当前朗读内容来源：CHAPTER_BODY=阅读页正文听书（支持跳段与章尾连播下一章）；MEMORY_SUMMARY=总结包记忆思路 */
enum class TtsSourceKind {
    CHAPTER_BODY,
    MEMORY_SUMMARY,
}

/** 正文听书的一段轻量快照（跨章节/后台保持高亮与跳段，不绑定 Compose 视图作用域） */
data class TtsParaItem(
    val id: Long,
    val idx: Int,
    val text: String,
)

/** 当前应用级听书会话元数据 */
data class TtsSession(
    val sourceKind: TtsSourceKind,
    val bookId: Long,
    val bookTitle: String,
    val chapterId: Long,
    val chapterTitle: String,
    val paragraphs: List<TtsParaItem> = emptyList(),
    val currentParaIndex: Int = 0,
)

/** 前台媒体服务驱动抽象：真机通过 [TtsPlaybackService] 托管锁屏/蓝牙媒控 */
interface TtsPlaybackServiceDriver {
    fun sync(session: TtsSession?, state: TtsState)
    fun stop()
}

object NoOpTtsPlaybackServiceDriver : TtsPlaybackServiceDriver {
    override fun sync(session: TtsSession?, state: TtsState) = Unit
    override fun stop() = Unit
}

/** 切章连播时加载出的相邻章节正文 */
data class NextChapterPayload(
    val bookId: Long,
    val bookTitle: String,
    val chapterId: Long,
    val chapterTitle: String,
    val paragraphs: List<TtsParaItem>,
)

/** 相邻章节加载器：播完一章后查找下一非空正文章 */
interface ChapterSourceLoader {
    suspend fun loadAdjacentChapter(bookId: Long, currentChapterId: Long, step: Int): NextChapterPayload?
}

object NoOpChapterSourceLoader : ChapterSourceLoader {
    override suspend fun loadAdjacentChapter(bookId: Long, currentChapterId: Long, step: Int): NextChapterPayload? = null
}

/** Room 章节数据源：按章序 `idx` 查找相邻 `level=1` 且存在非空 `ROLE_BODY` 段落的章节（自动跳过纯目录/扉页空章） */
class RoomChapterSourceLoader(private val db: StudyDatabase) : ChapterSourceLoader {
    override suspend fun loadAdjacentChapter(
        bookId: Long,
        currentChapterId: Long,
        step: Int,
    ): NextChapterPayload? {
        if (step == 0 || bookId <= 0L) return null
        val bookTitle = db.bookDao().get(bookId)?.title.orEmpty()
        val chapters = db.chapterDao().byBook(bookId)
            .filter { it.level == 1 }
            .sortedBy { it.idx }
        val curPos = chapters.indexOfFirst { it.id == currentChapterId }
        if (curPos < 0) return null

        var i = curPos + step
        while (i in chapters.indices) {
            val ch = chapters[i]
            val paras = db.paragraphDao().byChapter(ch.id)
                .filter { it.role == DbValues.ROLE_BODY && it.text.isNotBlank() }
            if (paras.isNotEmpty()) {
                return NextChapterPayload(
                    bookId = bookId,
                    bookTitle = bookTitle,
                    chapterId = ch.id,
                    chapterTitle = ch.title,
                    paragraphs = paras.map { TtsParaItem(it.id, it.idx, it.text) },
                )
            }
            i += step
        }
        return null
    }
}

/**
 * 应用级听书协调器（第 4 期）：
 * 将原本绑定页面 ViewModel / Compose 的 [TtsPlayer] 上提至 [com.studyfriend.app.StudyApp]，
 * 统一协调：
 * 1. 退出阅读页 / 熄屏后继续播与前台 `mediaPlayback` 服务 + `MediaSession` 状态同步；
 * 2. 音频焦点争夺与恢复（来电/外部语音暂失暂停、焦点归还仅在焦点暂停态自动续播、永久失去归还焦点）；
 * 3. `ACTION_AUDIO_BECOMING_NOISY` 耳机/蓝牙断开即停；
 * 4. 本章自然播完后自动加载下一非空正文章连播，并通过 [autoChapterSwitch] 同步正在前台的阅读页。
 */
class TtsPlaybackController(
    val player: TtsPlayer,
    private val scope: CoroutineScope,
    private val audioFocus: AudioFocusController = NoOpAudioFocusController,
    private val noisyMonitor: NoisyMonitor = NoOpNoisyMonitor,
    private val serviceDriver: TtsPlaybackServiceDriver = NoOpTtsPlaybackServiceDriver,
    private val chapterLoader: ChapterSourceLoader = NoOpChapterSourceLoader,
) {
    private val _state = MutableStateFlow<TtsState>(TtsState.Idle)
    val state: StateFlow<TtsState> = _state.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    private val _session = MutableStateFlow<TtsSession?>(null)
    val session: StateFlow<TtsSession?> = _session.asStateFlow()

    private val _activeParaId = MutableStateFlow<Long?>(null)
    val activeParaId: StateFlow<Long?> = _activeParaId.asStateFlow()

    /** 章尾自动连播切到下一章时发射新 chapterId，ReadScreen 据此平滑跳转（若仍在阅读页） */
    private val _autoChapterSwitch = MutableSharedFlow<Long>(extraBufferCapacity = 4)
    val autoChapterSwitch: SharedFlow<Long> = _autoChapterSwitch.asSharedFlow()

    @Volatile
    private var pausedByFocusLoss: Boolean = false

    @Volatile
    private var sliceStartIdx: Int = 0

    @Volatile
    private var sliceParaCounts: List<Int> = emptyList()

    @Volatile
    private var sliceParaIds: List<Long> = emptyList()

    @Volatile
    private var skipJob: Job? = null

    private val isAdvancingChapter = AtomicBoolean(false)

    init {
        player.onTrackCompleted = { onNaturalTrackCompleted() }
        scope.launch {
            player.state.collect { playerState ->
                when (playerState) {
                    is TtsState.Preparing -> {
                        _state.value = playerState
                        serviceDriver.sync(_session.value, playerState)
                    }
                    is TtsState.Speaking -> {
                        _state.value = playerState
                        updateParaProgress(playerState.sentenceIdx)
                        serviceDriver.sync(_session.value, playerState)
                    }
                    is TtsState.Paused -> {
                        _state.value = playerState
                        serviceDriver.sync(_session.value, playerState)
                    }
                    is TtsState.Error -> {
                        pausedByFocusLoss = false
                        noisyMonitor.unregister()
                        audioFocus.abandonFocus()
                        serviceDriver.stop()
                        _activeParaId.value = null
                        _state.value = playerState
                    }
                    is TtsState.Idle -> {
                        // 自然播完交由 onTrackCompleted 决定续播下一章还是停服；手动 stop 由 stop() 统一清理
                        if (!isAdvancingChapter.get() && _session.value == null) {
                            _state.value = TtsState.Idle
                        }
                    }
                }
            }
        }
        scope.launch {
            player.notice.collect { n ->
                if (n != null) {
                    _notice.value = n
                }
            }
        }
    }

    /** 应用引擎参数（在下次 start/play 前生效） */
    fun updateConfig(mode: TtsEngineMode) {
        player.mode = mode
    }

    /** 从指定章节段落下标开始正文听书 */
    fun playChapterFrom(
        bookId: Long,
        bookTitle: String,
        chapterId: Long,
        chapterTitle: String,
        paragraphs: List<TtsParaItem>,
        startIdx: Int = 0,
    ) {
        if (paragraphs.isEmpty()) return
        val from = startIdx.coerceIn(0, paragraphs.size - 1)
        val slice = ttsSliceFrom(paragraphs.map { it.text }, paragraphs.map { it.id }, from)
        if (slice.text.isBlank()) return
        if (!acquireAudioEnvironment()) return

        skipJob?.cancel()
        isAdvancingChapter.set(false)
        pausedByFocusLoss = false
        _notice.value = null

        val newSession = TtsSession(
            sourceKind = TtsSourceKind.CHAPTER_BODY,
            bookId = bookId,
            bookTitle = bookTitle,
            chapterId = chapterId,
            chapterTitle = chapterTitle,
            paragraphs = paragraphs,
            currentParaIndex = from,
        )
        sliceStartIdx = from
        sliceParaCounts = slice.paraCounts
        sliceParaIds = slice.paraIds
        _session.value = newSession
        _activeParaId.value = paragraphs[from].id
        _state.value = TtsState.Preparing
        serviceDriver.sync(newSession, TtsState.Preparing)
        player.play(slice.text)
    }

    /** 朗读章末总结记忆思路（与正文听书互斥：开播新内容会替换当前会话） */
    fun playMemory(
        bookId: Long,
        bookTitle: String,
        chapterId: Long,
        chapterTitle: String,
        memoryText: String,
    ) {
        if (memoryText.isBlank()) return
        if (!acquireAudioEnvironment()) return

        skipJob?.cancel()
        isAdvancingChapter.set(false)
        pausedByFocusLoss = false
        _notice.value = null

        val newSession = TtsSession(
            sourceKind = TtsSourceKind.MEMORY_SUMMARY,
            bookId = bookId,
            bookTitle = bookTitle,
            chapterId = chapterId,
            chapterTitle = "$chapterTitle · 记忆思路",
        )
        sliceStartIdx = 0
        sliceParaCounts = emptyList()
        sliceParaIds = emptyList()
        _session.value = newSession
        _activeParaId.value = null
        _state.value = TtsState.Preparing
        serviceDriver.sync(newSession, TtsState.Preparing)
        player.play(memoryText)
    }

    /** 暂停（用户主动或媒体按钮调用；清除焦点暂失自动恢复标记，避免误自启动） */
    fun pause() {
        pausedByFocusLoss = false
        pauseInternal(fromFocusLoss = false)
    }

    /** 继续播放（重新申请音频焦点并注册外放断开监听） */
    fun resume() {
        if (_state.value !is TtsState.Paused) return
        if (!acquireAudioEnvironment()) return
        pausedByFocusLoss = false
        _notice.value = null
        serviceDriver.sync(_session.value, TtsState.Preparing)
        player.resume()
    }

    /** 暂停/恢复切换（悬浮条、锁屏、蓝牙播放键共用） */
    fun togglePlayPause() {
        when (_state.value) {
            is TtsState.Speaking, is TtsState.Preparing -> pause()
            is TtsState.Paused -> resume()
            else -> Unit
        }
    }

    /** 段级跳转（delta=-1 上一段 / +1 下一段；越出当前章边界则尝试切到相邻章） */
    fun jumpParagraph(delta: Int) {
        val s = _session.value ?: return
        if (s.sourceKind != TtsSourceKind.CHAPTER_BODY || s.paragraphs.isEmpty()) return
        val cur = s.currentParaIndex.coerceIn(0, s.paragraphs.size - 1)
        val target = cur + delta
        when {
            target < 0 -> skipChapter(step = -1)
            target >= s.paragraphs.size -> skipChapter(step = 1)
            else -> playChapterFrom(
                bookId = s.bookId,
                bookTitle = s.bookTitle,
                chapterId = s.chapterId,
                chapterTitle = s.chapterTitle,
                paragraphs = s.paragraphs,
                startIdx = target,
            )
        }
    }

    /** 切章（step=+1 下一非空章 / -1 上一非空章） */
    fun skipChapter(step: Int) {
        val s = _session.value ?: return
        if (s.sourceKind != TtsSourceKind.CHAPTER_BODY || step == 0) return
        launchChapterSwitch(s, step, notifyUiSwitch = true)
    }

    /** 完全停止朗读并释放音频焦点、外放监听与前台服务 */
    fun stop() {
        skipJob?.cancel()
        skipJob = null
        isAdvancingChapter.set(false)
        pausedByFocusLoss = false
        clearSessionAndDrivers(noticeMsg = null)
        player.stop()
        _state.value = TtsState.Idle
    }

    /** 应用退出销毁 */
    fun shutdown() {
        stop()
        player.shutdown()
    }

    /** 测试与系统焦点回调共用入口：处理焦点变化状态机 */
    internal fun handleAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                val st = _state.value
                if (st is TtsState.Speaking || st is TtsState.Preparing) {
                    pausedByFocusLoss = true
                    pauseInternal(fromFocusLoss = true)
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (pausedByFocusLoss && _state.value is TtsState.Paused) {
                    pausedByFocusLoss = false
                    noisyMonitor.register(::handleBecomingNoisy)
                    player.resume()
                } else {
                    pausedByFocusLoss = false
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                pausedByFocusLoss = false
                val st = _state.value
                if (st is TtsState.Speaking || st is TtsState.Preparing) {
                    pauseInternal(fromFocusLoss = true)
                }
                noisyMonitor.unregister()
                audioFocus.abandonFocus()
            }
        }
    }

    /** 测试与系统广播共用入口：耳机/蓝牙断开即刻暂停，防止突然外放 */
    internal fun handleBecomingNoisy() {
        pausedByFocusLoss = false
        val st = _state.value
        if (st is TtsState.Speaking || st is TtsState.Preparing) {
            pauseInternal(fromFocusLoss = true)
            _notice.value = "耳机或蓝牙已断开，已暂停朗读"
        }
        noisyMonitor.unregister()
    }

    private fun pauseInternal(fromFocusLoss: Boolean) {
        noisyMonitor.unregister()
        if (!fromFocusLoss) {
            // 用户手动暂停：保留会话供续播，焦点交还避免久占
            audioFocus.abandonFocus()
        }
        player.pause()
        serviceDriver.sync(_session.value, _state.value)
    }

    private fun onNaturalTrackCompleted() {
        val s = _session.value
        if (s == null || s.sourceKind != TtsSourceKind.CHAPTER_BODY) {
            clearSessionAndDrivers(noticeMsg = null)
            _state.value = TtsState.Idle
            return
        }
        launchChapterSwitch(s, step = +1, notifyUiSwitch = true)
    }

    private fun launchChapterSwitch(
        current: TtsSession,
        step: Int,
        notifyUiSwitch: Boolean,
    ) {
        skipJob?.cancel()
        isAdvancingChapter.set(true)
        _state.value = TtsState.Preparing
        serviceDriver.sync(current, TtsState.Preparing)
        skipJob = scope.launch {
            try {
                val next = chapterLoader.loadAdjacentChapter(current.bookId, current.chapterId, step)
                if (next == null || next.paragraphs.isEmpty()) {
                    DiagLog.i("Tts", "无相邻可播章节 step=$step，停止连播")
                    clearSessionAndDrivers(noticeMsg = null)
                    _state.value = TtsState.Idle
                    return@launch
                }
                if (!acquireAudioEnvironment()) {
                    clearSessionAndDrivers(noticeMsg = "无法获取音频焦点，已停止连播")
                    _state.value = TtsState.Idle
                    return@launch
                }
                val slice = ttsSliceFrom(next.paragraphs.map { it.text }, next.paragraphs.map { it.id }, 0)
                if (slice.text.isBlank()) {
                    clearSessionAndDrivers(noticeMsg = null)
                    _state.value = TtsState.Idle
                    return@launch
                }
                val nextSession = TtsSession(
                    sourceKind = TtsSourceKind.CHAPTER_BODY,
                    bookId = next.bookId,
                    bookTitle = next.bookTitle,
                    chapterId = next.chapterId,
                    chapterTitle = next.chapterTitle,
                    paragraphs = next.paragraphs,
                    currentParaIndex = 0,
                )
                pausedByFocusLoss = false
                sliceStartIdx = 0
                sliceParaCounts = slice.paraCounts
                sliceParaIds = slice.paraIds
                _activeParaId.value = next.paragraphs.first().id
                if (notifyUiSwitch) {
                    _autoChapterSwitch.tryEmit(next.chapterId)
                }
                _session.value = nextSession
                serviceDriver.sync(nextSession, TtsState.Preparing)
                player.play(slice.text)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                DiagLog.e("Tts", "切章连播异常 step=$step", t)
                clearSessionAndDrivers(noticeMsg = null)
                _state.value = TtsState.Error("自动连播下一章失败：${t.message ?: t.javaClass.simpleName}")
            } finally {
                isAdvancingChapter.set(false)
            }
        }
    }

    private fun acquireAudioEnvironment(): Boolean {
        val granted = audioFocus.requestFocus(::handleAudioFocusChange)
        if (!granted) {
            _notice.value = "无法获取音频焦点，请先暂停其他播放中的音频"
            return false
        }
        noisyMonitor.register(::handleBecomingNoisy)
        return true
    }

    private fun clearSessionAndDrivers(noticeMsg: String?) {
        _session.value = null
        _activeParaId.value = null
        sliceStartIdx = 0
        sliceParaCounts = emptyList()
        sliceParaIds = emptyList()
        noisyMonitor.unregister()
        audioFocus.abandonFocus()
        serviceDriver.stop()
        _notice.value = noticeMsg
    }

    private fun updateParaProgress(sentenceIdx: Int) {
        val s = _session.value ?: return
        if (s.sourceKind != TtsSourceKind.CHAPTER_BODY || sliceParaIds.isEmpty()) return
        val localPos = sentenceToParaIndex(sliceParaCounts, sentenceIdx)
        val pid = sliceParaIds.getOrNull(localPos) ?: return
        _activeParaId.value = pid
        val globalIdx = (sliceStartIdx + localPos).coerceIn(0, (s.paragraphs.size - 1).coerceAtLeast(0))
        if (s.currentParaIndex != globalIdx) {
            _session.value = s.copy(currentParaIndex = globalIdx)
        }
    }
}
