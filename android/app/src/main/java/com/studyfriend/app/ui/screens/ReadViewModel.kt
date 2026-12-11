package com.studyfriend.app.ui.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.db.BookmarkEntity
import com.studyfriend.app.data.db.BookmarkWithChapter
import com.studyfriend.app.data.db.BookProgress
import com.studyfriend.app.data.db.ChapterAssetEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.ChapterWithAsset
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.FigureEntity
import com.studyfriend.app.data.db.ParaMemoEntity
import com.studyfriend.app.data.db.ParaMemoWithChapter
import com.studyfriend.app.data.db.ParaNoteEntity
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.study.ChapterAnalysisState
import com.studyfriend.app.data.study.NotePlanner
import com.studyfriend.app.data.study.NoteRunState
import com.studyfriend.app.data.study.ParaIdsCodec
import com.studyfriend.app.data.study.RoughRunState
import com.studyfriend.app.data.study.SummaryPlanner
import com.studyfriend.app.data.study.enumerateUnits
import com.studyfriend.app.data.tts.AndroidTtsEngine
import com.studyfriend.app.data.tts.EdgeTtsEngine
import com.studyfriend.app.data.tts.SherpaTtsEngine
import com.studyfriend.app.data.tts.TtsEngineMode
import com.studyfriend.app.data.tts.TtsPlayer
import com.studyfriend.app.data.tts.TtsState
import com.studyfriend.app.data.tts.sentenceToParaIndex
import com.studyfriend.app.data.tts.ttsSliceFrom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 右侧伴读面板 / 窄屏弹层内容模式（宽屏侧栏与窄屏 ModalBottomSheet 共享状态机） */
internal sealed interface ReadCompanionPane {
    data object None : ReadCompanionPane
    data class Toc(val memoTab: Int = 0) : ReadCompanionPane
    data class QuickQa(val target: QaTarget) : ReadCompanionPane
    data class ReNote(val note: ParaNoteEntity, val paragraphText: String) : ReadCompanionPane
}

/**
 * 阅读页 ViewModel（第 2 期架构解耦）：
 * 收拢 Room 流订阅、设置读取/保存、正文听书状态机、伴读面板/弹层切换与读写库编排，
 * 将 `ReadScreen.kt` 瘦身为纯粹的 UI、手势与视口定位视图。
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ReadViewModel(
    private val app: StudyApp,
    val chapterId: Long,
) : ViewModel() {

    private val db = app.database
    private val settings = app.settingsRepo

    // ---- 核心章节与内容流 ----
    val chapter: StateFlow<ChapterEntity?> = db.chapterDao().byIdFlow(chapterId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val paragraphs: StateFlow<List<ParagraphEntity>> = db.paragraphDao().byChapterFlow(chapterId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val figures: StateFlow<List<FigureEntity>> = db.figureDao().byChapterFlow(chapterId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val notes: StateFlow<List<ParaNoteEntity>> = db.paraNoteDao().byChapterFlow(chapterId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val chapterAsset: StateFlow<ChapterAssetEntity?> = db.chapterAssetDao().byChapterFlow(chapterId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val memos: StateFlow<List<ParaMemoEntity>> = db.paraMemoDao().byChapterFlow(chapterId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // ---- 依赖 bookId 的派生流 ----
    private val bookIdFlow = chapter.map { it?.bookId }.distinctUntilChanged()

    val tocChapters: StateFlow<List<ChapterWithAsset>> = bookIdFlow
        .flatMapLatest { bid -> if (bid == null) flowOf(emptyList()) else db.chapterDao().byBookFlow(bid) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val bookmarks: StateFlow<List<BookmarkWithChapter>> = bookIdFlow
        .flatMapLatest { bid -> if (bid == null) flowOf(emptyList()) else db.bookmarkDao().byBookWithChapterFlow(bid) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val bookMemos: StateFlow<List<ParaMemoWithChapter>> = bookIdFlow
        .flatMapLatest { bid -> if (bid == null) flowOf(emptyList()) else db.paraMemoDao().byBookWithChapterFlow(bid) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val bookProgress: StateFlow<BookProgress?> = bookIdFlow
        .flatMapLatest { bid -> if (bid == null) flowOf(null) else db.bookDao().getProgressFlow(bid) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    var siblings by mutableStateOf<List<ChapterEntity>>(emptyList())
        private set
    var bookTitle by mutableStateOf("")
        private set
    var bookAuthor by mutableStateOf("")
        private set
    var bookSubject by mutableStateOf(com.studyfriend.app.data.db.DbValues.SUBJECT_LAW)
        private set
    var visionDonePages by mutableStateOf<Set<Int>>(emptySet())
        private set

    // ---- 全局 AI Runner 状态（统一收集后落主线程状态，避开后台线程写入快照风险） ----
    var runState by mutableStateOf<RoughRunState>(RoughRunState.Idle)
        private set
    var noteState by mutableStateOf<NoteRunState>(NoteRunState.Idle)
        private set
    var gateLabel by mutableStateOf<String?>(null)
        private set
    var chapterAnalysisState by mutableStateOf<ChapterAnalysisState>(ChapterAnalysisState.Idle)
        private set

    // ---- 阅读设置流与内存即时预览态 ----
    val pageMode: StateFlow<Boolean> = settings.readPageModeFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    val readThemeId: StateFlow<String> = settings.readThemeFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsRepository.KEY_READ_THEME_DEFAULT)
    val volumeKey: StateFlow<Boolean> = settings.readVolumeKeyFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    val fingerTrace: StateFlow<Boolean> = settings.readFingerTraceFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    val readFontFamilyId: StateFlow<String> = settings.readFontFamilyFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsRepository.READ_FONT_DEFAULT)
    val readBrightnessSaved: StateFlow<Float> = settings.readBrightnessFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), -1f)

    var readFontSize by mutableIntStateOf(SettingsRepository.DEFAULT_READ_FONT_SIZE)
        private set
    var readLineHeight by mutableFloatStateOf(SettingsRepository.DEFAULT_READ_LINE_HEIGHT)
        private set
    var readBrightness by mutableFloatStateOf(-1f)
        private set
    var showFontSheet by mutableStateOf(false)
        private set
    var gistExpanded by mutableStateOf(false)
        private set

    // ---- 伴读面板 / 弹层与批注预览交互态 ----
    var companionPane by mutableStateOf<ReadCompanionPane>(ReadCompanionPane.None)
        private set
    var selection by mutableStateOf<TextSelection?>(null)
        private set
    var selectionDragging by mutableStateOf(false)
        private set
    var memoDraft by mutableStateOf<TextSelection?>(null)
        private set
    var memoDetailParaId by mutableStateOf<Long?>(null)
        private set
    var previewFigure by mutableStateOf<FigureEntity?>(null)
        private set
    var showDoubtBatch by mutableStateOf(false)
        private set

    // ---- 正文听书 TTS 控制 ----
    private val ttsEngine = AndroidTtsEngine(app)
    private val sherpaEngine = SherpaTtsEngine(app)
    private val edgeEngine = EdgeTtsEngine(app)
    val ttsPlayer = TtsPlayer(ttsEngine, viewModelScope, sherpaEngine, edgeEngine)

    var ttsState by mutableStateOf<TtsState>(TtsState.Idle)
        private set
    var ttsNotice by mutableStateOf<String?>(null)
        private set
    var ttsParaId by mutableStateOf<Long?>(null)
        private set
    var ttsParaCounts by mutableStateOf(listOf<Int>())
        private set
    var ttsParaIds by mutableStateOf(listOf<Long>())
        private set

    private var lastMarkedBookId: Long? = null

    init {
        viewModelScope.launch {
            readFontSize = settings.readFontSize()
            readLineHeight = settings.readLineHeight()
            readBrightness = settings.readBrightness()

            val rate = settings.ttsRate()
            ttsEngine.rate = rate
            sherpaEngine.rate = rate
            edgeEngine.rate = rate
            edgeEngine.voice = settings.ttsEdgeVoice()
            ttsPlayer.mode = when (settings.ttsEngineMode()) {
                SettingsRepository.TTS_ENGINE_LOCAL -> TtsEngineMode.LOCAL
                SettingsRepository.TTS_ENGINE_EDGE -> TtsEngineMode.EDGE
                else -> TtsEngineMode.SYSTEM
            }
        }
        viewModelScope.launch {
            bookIdFlow.collect { bid ->
                if (bid == null) {
                    siblings = emptyList()
                    bookTitle = ""
                    bookAuthor = ""
                    bookSubject = com.studyfriend.app.data.db.DbValues.SUBJECT_LAW
                    visionDonePages = emptySet()
                } else {
                    if (lastMarkedBookId != bid) {
                        lastMarkedBookId = bid
                        app.appScope.launch { db.bookDao().markReading(bid, chapterId, System.currentTimeMillis()) }
                    }
                    siblings = withContext(Dispatchers.IO) {
                        db.chapterDao().byBook(bid).filter { it.level == 1 }
                    }
                    val b = withContext(Dispatchers.IO) { db.bookDao().get(bid) }
                    bookTitle = b?.title.orEmpty()
                    bookAuthor = b?.author.orEmpty()
                    bookSubject = b?.subject ?: com.studyfriend.app.data.db.DbValues.SUBJECT_LAW
                    visionDonePages = withContext(Dispatchers.IO) { db.visionQueueDao().donePageNosByBook(bid).toSet() }
                }
            }
        }
        // viewModelScope 默认走 Dispatchers.Main.immediate：收集后赋值全部在主线程执行
        viewModelScope.launch { app.roughReadRunner.state.collect { runState = it } }
        viewModelScope.launch { app.noteRunner.state.collect { noteState = it } }
        viewModelScope.launch { app.aiGate.label.collect { gateLabel = it } }
        viewModelScope.launch { app.chapterAnalysisRunner.state.collect { chapterAnalysisState = it } }
        viewModelScope.launch { ttsPlayer.state.collect { ttsState = it } }
        viewModelScope.launch { ttsPlayer.notice.collect { ttsNotice = it } }
    }

    // ---- 衍生状态辅助 ----
    fun hasCurrentSummary(asset: ChapterAssetEntity?): Boolean = SummaryPlanner.hasCurrentSummary(asset)

    fun isNoteValidCount(units: List<com.studyfriend.app.data.study.ExplainUnit>, noteList: List<ParaNoteEntity>): Int {
        val unitParaIds = units.map { ParaIdsCodec.encode(it.members.map { m -> m.id }) }.toSet()
        return noteList.count {
            it.paraIds in unitParaIds && NotePlanner.isCurrentNote(it.promptVersion) && it.friendly.isNotBlank()
        }
    }

    // ---- 字体 / 亮度 / 阅读模式控制 ----
    fun updateFontAndLineHeight(size: Int, lineHeight: Float) {
        readFontSize = size
        readLineHeight = lineHeight
    }

    fun updateBrightnessPreview(v: Float) {
        readBrightness = v
    }

    fun syncBrightnessFromSaved(saved: Float) {
        if (!showFontSheet) readBrightness = saved
    }

    fun openFontSheet() {
        showFontSheet = true
    }

    fun closeFontSheetAndSave() {
        showFontSheet = false
        val fs = readFontSize
        val lh = readLineHeight
        val br = readBrightness
        viewModelScope.launch {
            settings.saveReadFontSize(fs)
            settings.saveReadLineHeight(lh)
            if (br >= 0f) settings.saveReadBrightness(br)
        }
    }

    fun savePageMode(on: Boolean) {
        viewModelScope.launch { settings.saveReadPageMode(on) }
    }

    fun saveFingerTrace(on: Boolean) {
        viewModelScope.launch { settings.saveReadFingerTrace(on) }
    }

    fun saveVolumeKey(on: Boolean) {
        viewModelScope.launch { settings.saveReadVolumeKey(on) }
    }

    fun saveTheme(id: String) {
        viewModelScope.launch { settings.saveReadTheme(id) }
    }

    fun saveFontFamily(id: String) {
        viewModelScope.launch { settings.saveReadFontFamily(id) }
    }

    fun toggleGistExpanded() {
        gistExpanded = !gistExpanded
    }

    // ---- 伴读面板 / 弹层控制 ----
    fun openToc(memoTab: Int = 0) {
        companionPane = ReadCompanionPane.Toc(memoTab)
    }

    fun toggleToc() {
        companionPane = if (companionPane is ReadCompanionPane.Toc) {
            ReadCompanionPane.None
        } else {
            ReadCompanionPane.Toc()
        }
    }

    fun setTocTab(tab: Int) {
        val cur = companionPane
        if (cur is ReadCompanionPane.Toc) {
            companionPane = cur.copy(memoTab = tab)
        }
    }

    fun openQuickQa(target: QaTarget) {
        companionPane = ReadCompanionPane.QuickQa(target)
        selection = null
    }

    fun openReNote(note: ParaNoteEntity, paragraphText: String) {
        companionPane = ReadCompanionPane.ReNote(note, paragraphText)
    }

    fun closeCompanion() {
        companionPane = ReadCompanionPane.None
    }

    // ---- 划词 / 批注 / 插图预览控制 ----
    fun updateSelection(sel: TextSelection?) {
        selection = sel
    }

    fun updateSelectionDragging(dragging: Boolean) {
        selectionDragging = dragging
    }

    fun openMemoDraft(sel: TextSelection) {
        memoDraft = sel
        selection = null
    }

    fun dismissMemoDraft() {
        memoDraft = null
    }

    fun openMemoDetail(paraId: Long) {
        memoDetailParaId = paraId
    }

    fun dismissMemoDetail() {
        memoDetailParaId = null
    }

    fun openPreviewFigure(figure: FigureEntity) {
        previewFigure = figure
    }

    fun dismissPreviewFigure() {
        previewFigure = null
    }

    // ---- 持久化学习动作（走 appScope，页面退出不取消） ----
    fun flushReadingMinutes(bookId: Long, elapsedMs: Long) {
        val (minutes, carryMs) = readingFlushMath(app.readingPendingMs, elapsedMs)
        app.readingPendingMs = carryMs
        if (minutes > 0) {
            app.appScope.launch {
                db.readingStatDao().addMinutes(bookId, java.time.LocalDate.now().toString(), minutes)
            }
        }
    }

    fun resetLastReadParaIfFresh() {
        app.appScope.launch { db.chapterDao().updateLastReadPara(chapterId, 0) }
    }

    fun saveLastReadPara(paraIdx: Int) {
        app.appScope.launch { db.chapterDao().updateLastReadPara(chapterId, paraIdx) }
    }

    fun markChapterDone() {
        app.appScope.launch { db.chapterDao().updateReadState(chapterId, DbValues.READ_DONE) }
    }

    fun addBookmark(bookId: Long, para: ParagraphEntity) {
        app.appScope.launch {
            db.bookmarkDao().insert(
                BookmarkEntity(
                    bookId = bookId,
                    chapterId = chapterId,
                    paraIdx = para.idx,
                    preview = para.text.take(40),
                    createdAt = System.currentTimeMillis(),
                ),
            )
        }
    }

    fun deleteBookmark(id: Long) {
        app.appScope.launch { db.bookmarkDao().delete(id) }
    }

    suspend fun resolveBookmarkParaId(targetChapterId: Long, paraIdx: Int): Long =
        withContext(Dispatchers.IO) {
            db.paragraphDao().byChapterAndIdx(targetChapterId, paraIdx)?.id ?: -1L
        }

    fun saveMemo(bookId: Long, paraId: Long, paraIdx: Int, quote: String, text: String, doubt: Boolean) {
        if (!doubt && text.isBlank()) return
        app.appScope.launch {
            db.paraMemoDao().insert(
                ParaMemoEntity(
                    bookId = bookId,
                    chapterId = chapterId,
                    paraId = paraId,
                    paraIdx = paraIdx,
                    quote = quote.take(100),
                    text = text,
                    createdAt = System.currentTimeMillis(),
                    kind = if (doubt) ParaMemoEntity.KIND_DOUBT else ParaMemoEntity.KIND_NOTE,
                ),
            )
        }
    }

    fun openDoubtBatch() {
        showDoubtBatch = true
    }

    fun dismissDoubtBatch() {
        showDoubtBatch = false
    }

    fun resolveDoubt(id: Long, resolved: Boolean) {
        app.appScope.launch {
            db.studyLoopDao().resolveDoubt(
                id = id,
                resolved = resolved,
                resolvedAt = if (resolved) System.currentTimeMillis() else null,
                aiAnswer = null,
            )
        }
    }

    fun deleteMemo(id: Long) {
        app.appScope.launch { db.paraMemoDao().delete(id) }
    }

    // ---- AI 任务控制 ----
    fun startRoughRead(force: Boolean) = app.roughReadRunner.start(chapterId, force)
    fun mergeRoughRead() = app.roughReadRunner.mergeOnly(chapterId)
    fun stopRoughRead() = app.roughReadRunner.stop()
    fun startNote(force: Boolean) = app.noteRunner.start(chapterId, force)
    fun stopNote() = app.noteRunner.stop()
    fun startChapterAnalysis() = app.chapterAnalysisRunner.start(chapterId)
    fun stopChapterAnalysis() = app.chapterAnalysisRunner.stop()
    fun clearChapterAnalysis() = app.chapterAnalysisRunner.clearResult()

    // ---- TTS 正文听书控制 ----
    fun startTtsFrom(ttsParagraphs: List<ParagraphEntity>, startIdx: Int) {
        if (ttsParagraphs.isEmpty()) return
        ttsPlayer.stop()
        ttsParaId = null
        val slice = ttsSliceFrom(ttsParagraphs.map { it.text }, ttsParagraphs.map { it.id }, startIdx)
        ttsParaCounts = slice.paraCounts
        ttsParaIds = slice.paraIds
        ttsPlayer.toggle(slice.text)
    }

    fun toggleTts(ttsParagraphs: List<ParagraphEntity>) {
        when (ttsState) {
            is TtsState.Speaking, is TtsState.Preparing -> stopTts()
            is TtsState.Paused -> ttsPlayer.resume()
            else -> startTtsFrom(ttsParagraphs, 0)
        }
    }

    fun jumpTts(ttsParagraphs: List<ParagraphEntity>, delta: Int) {
        val cur = ttsParaId ?: return
        val global = ttsParagraphs.indexOfFirst { it.id == cur }
        if (global < 0) return
        startTtsFrom(ttsParagraphs, (global + delta).coerceIn(0, ttsParagraphs.size - 1))
    }

    fun pauseOrResumeTts() {
        when (ttsState) {
            is TtsState.Speaking, is TtsState.Preparing -> ttsPlayer.pause()
            is TtsState.Paused -> ttsPlayer.resume()
            else -> Unit
        }
    }

    fun stopTts() {
        ttsPlayer.stop()
        ttsParaId = null
    }

    fun resolveSpeakingParaId(sentenceIdx: Int): Long? {
        val paraPos = sentenceToParaIndex(ttsParaCounts, sentenceIdx)
        val pid = ttsParaIds.getOrNull(paraPos) ?: return null
        ttsParaId = pid
        return pid
    }

    override fun onCleared() {
        ttsPlayer.shutdown()
        super.onCleared()
    }

    companion object {
        fun factory(app: StudyApp, chapterId: Long): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    ReadViewModel(app, chapterId) as T
            }
    }
}
