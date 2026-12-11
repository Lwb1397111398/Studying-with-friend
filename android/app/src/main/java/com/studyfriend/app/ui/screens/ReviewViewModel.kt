package com.studyfriend.app.ui.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.BookRepository
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.DueItem
import com.studyfriend.app.data.db.QuizAttemptEntity
import com.studyfriend.app.data.db.ReviewItemEntity
import com.studyfriend.app.data.db.computeStreak
import com.studyfriend.app.data.study.CheckQuestion
import com.studyfriend.app.data.study.DedupedTerm
import com.studyfriend.app.data.study.Fsrs
import com.studyfriend.app.data.study.KeyTermsCodec
import com.studyfriend.app.data.study.QuizCodec
import com.studyfriend.app.data.study.QuizQuestion
import com.studyfriend.app.data.study.TermBookGroup
import com.studyfriend.app.data.study.TermChapter
import com.studyfriend.app.data.study.buildTermGroups
import com.studyfriend.app.data.study.dedupeBookTerms
import com.studyfriend.app.data.study.decodeCheckQuestions
import com.studyfriend.app.data.study.latestWrongAttempts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 复习中心 ViewModel（第 2 期架构解耦）：
 * 收拢今日复习列表、FSRS 排序/撤销、错题本按书分组与重测、术语卡盒去重与入队状态，
 * 确保 `ReviewScreen` 聚焦窄屏单滚与宽屏双栏展示。
 */
internal class ReviewViewModel(
    private val app: StudyApp,
) : ViewModel() {

    private val repo = BookRepository(app.database, app.filesDir)
    private val db = app.database
    private val settings = app.settingsRepo

    /** 进页固化的当前时间点（跨天停留不自动翻转到期列表，保持 M6 决策 #11 口径） */
    val now: Long = System.currentTimeMillis()

    var tab by mutableIntStateOf(0)
        private set
    var session by mutableStateOf<ReviewSession?>(null)
        private set
    var wrongSession by mutableStateOf<WrongSession?>(null)
        private set

    var stats by mutableStateOf<ReadingSummary?>(null)
        private set
    var goalMinutes by mutableIntStateOf(DEFAULT_GOAL_MINUTES)
        private set
    var canUndo by mutableStateOf(false)
        private set
    var sortMode by mutableStateOf("risk")
        private set

    var dueList by mutableStateOf<List<DueItem>>(emptyList())
        private set
    var sortedDue by mutableStateOf<List<DueItem>>(emptyList())
        private set
    var contBookChapter by mutableStateOf<Pair<BookEntity, ChapterEntity>?>(null)
        private set

    var wrongRows by mutableStateOf<List<WrongRow>?>(null)
        private set
    var wrongExpandedKey by mutableStateOf<String?>(null)
        private set

    var termsData by mutableStateOf<TermsData?>(null)
        private set
    var expandedTermChapter by mutableStateOf<String?>(null)
        private set

    init {
        refreshStats()
        viewModelScope.launch {
            sortMode = settings.readReviewSortMode()
            recomputeSortedDue()
        }
        viewModelScope.launch {
            repo.dueListWithBookFlow(now).collect { list ->
                dueList = list
                recomputeSortedDue()
                refreshContinueBookIfEmpty()
            }
        }
    }

    fun selectTab(newTab: Int) {
        tab = newTab
        when (newTab) {
            0 -> refreshContinueBookIfEmpty()
            1 -> loadWrongBook()
            2 -> loadTerms()
        }
    }

    fun updateSortMode(mode: String) {
        sortMode = mode
        recomputeSortedDue()
        app.appScope.launch { settings.saveReviewSortMode(mode) }
    }

    fun startDueSession(due: DueItem) {
        app.appScope.launch {
            val built = buildSession(repo, due)
            withContext(Dispatchers.Main) { session = built }
        }
    }

    fun completeDueSession(adv: Fsrs.FsrsAdvance) {
        val current = session ?: return
        session = null
        // 落库挂 appScope：自评完成瞬间切 Tab/退页也不丢推进（P0-①：卡状态+复习日志同事务）
        app.appScope.launch {
            repo.markReviewResult(current.due.item.id, adv)
            withContext(Dispatchers.Main) { refreshStats() }
        }
    }

    fun cancelDueSession() {
        session = null
    }

    fun undoLastReview(onUndone: () -> Unit) {
        app.appScope.launch {
            val ok = repo.undoLastReview()
            withContext(Dispatchers.Main) {
                if (ok) {
                    refreshStats()
                    onUndone()
                }
            }
        }
    }

    fun toggleWrongExpand(rowKey: String) {
        wrongExpandedKey = if (wrongExpandedKey == rowKey) null else rowKey
    }

    fun startWrongRetest(rows: List<WrongRow>) {
        if (rows.isEmpty()) return
        wrongSession = WrongSession(rows.first().bookTitle, rows)
    }

    fun submitWrongAnswer(row: WrongRow, answer: String, verdict: String) {
        app.appScope.launch {
            repo.addAttempt(
                QuizAttemptEntity(
                    chapterId = row.chapterId,
                    qIndex = row.qIndex,
                    answer = answer,
                    verdict = verdict,
                    feedback = row.explain.takeIf { it.isNotBlank() },
                    createdAt = System.currentTimeMillis(),
                    source = row.source,
                ),
            )
        }
    }

    fun finishWrongRetest() {
        wrongSession = null
        loadWrongBook()
    }

    fun toggleTermChapter(chKey: String) {
        expandedTermChapter = if (expandedTermChapter == chKey) null else chKey
    }

    fun scheduleBookTerms(
        group: TermBookGroup,
        deduped: List<DedupedTerm>,
        onScheduled: (Int) -> Unit,
    ) {
        val tNow = System.currentTimeMillis()
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                repo.scheduleReviews(
                    deduped.map { d ->
                        ReviewItemEntity(
                            bookId = group.bookId,
                            chapterId = d.chapterId,
                            title = d.term,
                            intervalIdx = 0,
                            dueAt = tNow,
                            itemType = DbValues.ITEM_TERM,
                        )
                    },
                )
            }
            onScheduled(deduped.size)
        }
    }

    fun refreshStats() {
        viewModelScope.launch {
            val today = java.time.LocalDate.now()
            val todayStr = today.toString()
            val byDay = withContext(Dispatchers.IO) { db.readingStatDao().minutesByDay() }
            val goal = withContext(Dispatchers.IO) { settings.readDailyGoalMinutes() }
            val undoAvailable = withContext(Dispatchers.IO) { db.reviewLogDao().latest() != null }
            stats = ReadingSummary(
                todayMinutes = byDay.firstOrNull { it.day == todayStr }?.minutes ?: 0,
                streakDays = computeStreak(byDay.map { it.day }.toSet(), today),
                totalMinutes = byDay.sumOf { it.minutes },
                byDay = byDay,
            )
            goalMinutes = goal
            canUndo = undoAvailable
        }
    }

    private fun recomputeSortedDue() {
        val visible = dueList.distinctBy {
            if (it.item.itemType == DbValues.ITEM_TERM) "term_${it.item.id}" else it.item.bookId to it.item.chapterId
        }
        sortedDue = when (sortMode) {
            "due" -> visible.sortedBy { it.item.dueAt }
            "random" -> visible.shuffled(java.util.Random(now))
            else -> {
                val risk = visible.associate { it.item.id to Fsrs.retrievability(it.item, now) }
                visible.sortedWith(compareBy({ risk[it.item.id] ?: 0.0 }, { it.item.dueAt }))
            }
        }
    }

    private fun refreshContinueBookIfEmpty() {
        if (sortedDue.isNotEmpty()) {
            contBookChapter = null
            return
        }
        viewModelScope.launch {
            val pair = withContext(Dispatchers.IO) {
                val book = repo.shelfFlow().first().firstOrNull {
                    it.status == DbValues.BOOK_READY && it.lastReadAt != null && it.lastReadChapterId != null
                }
                book?.let { b -> repo.chapter(b.lastReadChapterId!!)?.let { ch -> b to ch } }
            }
            contBookChapter = pair
        }
    }

    private fun loadWrongBook() {
        viewModelScope.launch {
            wrongRows = withContext(Dispatchers.IO) { loadWrongRows(repo) }
        }
    }

    private fun loadTerms() {
        viewModelScope.launch {
            termsData = withContext(Dispatchers.IO) {
                val rows = repo.chaptersWithTerms()
                val groups = buildTermGroups(rows)
                val dedupedByBook = rows.groupBy { it.bookId }.mapValues { (_, bookRows) ->
                    dedupeBookTerms(
                        bookRows.map { TermChapter(it.chapterTitle, KeyTermsCodec.decode(it.keyTermsJson), it.chapterId) },
                        bookRows.map { it.chapterId },
                    )
                }
                TermsData(groups, dedupedByBook)
            }
        }
    }

    companion object {
        fun factory(app: StudyApp): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    ReviewViewModel(app) as T
            }

        private suspend fun buildSession(repo: BookRepository, due: DueItem): ReviewSession {
            if (due.item.itemType == DbValues.ITEM_TERM) {
                val plain = repo.chapter(due.item.chapterId)?.keyTermsJson
                    ?.let { KeyTermsCodec.decode(it).firstOrNull { t -> t.term == due.item.title }?.plain }
                return ReviewSession(
                    due,
                    listOf(QuizQuestion(q = due.item.title, a = plain ?: "（该术语的解释已随章重读更新）")),
                )
            }
            val asset = repo.asset(due.item.chapterId)
            return ReviewSession(due, QuizCodec.decode(asset?.quizJson))
        }

        private suspend fun loadWrongRows(repo: BookRepository): List<WrongRow> {
            val wrong = latestWrongAttempts(repo.wrongLatest())
            if (wrong.isEmpty()) return emptyList()
            val assetCache = HashMap<Long, List<QuizQuestion>>()
            val noteQCache = HashMap<Long, List<CheckQuestion>>()
            return wrong.map { w ->
                if (w.source == "NOTE") {
                    val qs = noteQCache.getOrPut(w.chapterId) { repoNotesOnce(repo, w.chapterId) }
                    val q = qs.getOrNull(w.qIndex - DbValues.NOTE_Q_BASE)
                    WrongRow(
                        bookId = w.bookId,
                        bookTitle = w.bookTitle,
                        chapterTitle = w.chapterTitle,
                        chapterId = w.chapterId,
                        qIndex = w.qIndex,
                        source = w.source,
                        question = q?.q?.takeIf { it.isNotBlank() } ?: "讲解自问（原讲解已更新）",
                        correctAnswer = q?.a ?: "",
                        explain = "",
                        myAnswer = w.answer,
                        feedback = w.feedback,
                        missing = q == null,
                    )
                } else {
                    val qs = assetCache.getOrPut(w.chapterId) {
                        QuizCodec.decode(repo.asset(w.chapterId)?.quizJson)
                    }
                    val q = qs.getOrNull(w.qIndex)
                    WrongRow(
                        bookId = w.bookId,
                        bookTitle = w.bookTitle,
                        chapterTitle = w.chapterTitle,
                        chapterId = w.chapterId,
                        qIndex = w.qIndex,
                        source = w.source,
                        question = q?.q?.takeIf { it.isNotBlank() } ?: "第 ${w.qIndex + 1} 题",
                        correctAnswer = q?.a ?: "",
                        explain = q?.explain ?: "",
                        myAnswer = w.answer,
                        feedback = w.feedback,
                        missing = q == null,
                    )
                }
            }
        }

        private suspend fun repoNotesOnce(repo: BookRepository, chapterId: Long): List<CheckQuestion> =
            repo.notesOnce(chapterId).flatMap { decodeCheckQuestions(it.questionsJson) }
    }
}
