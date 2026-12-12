package com.studyfriend.app.data.study

import android.content.Context
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.AiConcurrency
import com.studyfriend.app.data.ai.AiGate
import com.studyfriend.app.data.ai.AiPauseController
import com.studyfriend.app.data.ai.AiPausedException
import com.studyfriend.app.data.bg.LongTaskCoordinator
import com.studyfriend.app.data.bg.LongTaskKind
import com.studyfriend.app.data.db.StudyDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 全书一键分析运行状态（同 AiTaskRunner 家族五态；Running 携带阶段、章/单元进度及多书队列进度） */
sealed interface BookAnalysisState {
    data object Idle : BookAnalysisState

    /** 排队等待中：前面有别的 AI 任务在跑 */
    data class Queued(val bookId: Long) : BookAnalysisState

    /**
     * 四阶段流水线运行态：
     * - phase = 粗读 / 讲解 / 总结 / 总览
     * - 粗读·总结按章计数（doneChapters / totalChapters）
     * - 讲解按全书单元计数（subDone / subTotal）
     * - 多书自动读书队列时 queueTotal > 1
     */
    data class Running(
        val bookId: Long,
        val doneChapters: Int,
        val totalChapters: Int,
        val chapterTitle: String,
        val phase: String,
        val subDone: Int,
        val subTotal: Int,
        val activeChapters: Int = 1,
        val queueIndex: Int = 1,
        val queueTotal: Int = 1,
        val bookTitle: String = "",
    ) : BookAnalysisState

    data class Succeeded(val bookId: Long, val message: String) : BookAnalysisState
    data class Interrupted(val bookId: Long, val message: String, val paused: Boolean = false) : BookAnalysisState
    data class Failed(val bookId: Long, val message: String, val keyIssue: Boolean = false) : BookAnalysisState
}

/**
 * 一键分析全书 & 多书自动读书队列：
 * 四阶段全书流水线，面向「按次计费」最大限度合并跨章请求而不降低单章质量：
 * 1. **全书粗读**：[RoughReadBatchPlanner] 将多章合批粗读（默认 4 章/批），批大小 1 或大章自动走原 [RoughReadPlanner]；
 * 2. **全书讲解**：[NotePlanner.runBook] 将全书未命中单元跨章拼批（默认 5 单元/批），消除单章末尾残批浪费；
 * 3. **全书总结**：[SummaryBatchPlanner] 将连续多章合写总结（默认 4 章/批，≤10 万字），自动携带前序梗概串联；
 * 4. **全书总览**：[OverviewPlanner] 综合各章资产生成总览、导图与主线（best-effort）。
 *
 * 所有阶段共用同一个 [AiConcurrency]（共享并发闸 + 渠道熔断 + 优雅暂停控制器 [AiPauseController]）：
 * 任一阶段暂停后，在途 SSE 流完整接收落库，已完成的章/单元/总结均走既有缓存跳过，随时可一键续跑。
 */
class BookAnalysisRunner(
    private val db: StudyDatabase,
    private val context: Context,
    private val settings: SettingsRepository,
    private val chatJsonFn: ChatJsonFn,
    private val chatTextFn: ChatTextFn,
    scope: CoroutineScope,
    gate: AiGate = AiGate(),
    private val longTaskCoordinator: LongTaskCoordinator? = null,
    pauseController: AiPauseController? = null,
) : AiTaskRunner<BookAnalysisState>(gate, scope, pauseController) {

    override val gateLabel = "全书分析"

    @Volatile
    private var activeBookTitle: String = ""

    @Volatile
    private var pendingResumeQueue: List<Long> = emptyList()

    private val _state = MutableStateFlow<BookAnalysisState>(BookAnalysisState.Idle)
    val state: StateFlow<BookAnalysisState> = _state.asStateFlow()
    override fun setState(state: BookAnalysisState) {
        _state.value = state
    }
    override fun idleState(): BookAnalysisState = BookAnalysisState.Idle
    override fun queuedState(id: Long): BookAnalysisState = BookAnalysisState.Queued(id)
    override fun failureState(id: Long, message: String, keyIssue: Boolean) =
        BookAnalysisState.Failed(id, message, keyIssue)
    override fun pausedState(id: Long, message: String) =
        BookAnalysisState.Interrupted(id, message, paused = true)

    override fun onTaskPaused(id: Long, message: String) {
        registerQueueResumable()
        longTaskCoordinator?.complete(
            kind = LongTaskKind.BOOK_ANALYSIS,
            title = "《${activeBookTitle.ifBlank { "书籍" }}》全书分析已暂停",
            message = message,
            isError = false,
            notifyCompletion = true,
        )
    }

    override fun onTaskCancelled(id: Long) {
        longTaskCoordinator?.complete(
            kind = LongTaskKind.BOOK_ANALYSIS,
            title = "《${activeBookTitle.ifBlank { "书籍" }}》全书分析已停止",
            message = "已完成部分已保存，随时可继续",
            isError = false,
            notifyCompletion = false,
        )
    }

    override fun onTaskFailed(id: Long, message: String) {
        longTaskCoordinator?.complete(
            kind = LongTaskKind.BOOK_ANALYSIS,
            title = "《${activeBookTitle.ifBlank { "书籍" }}》全书分析失败",
            message = message,
            isError = true,
            notifyCompletion = true,
        )
    }

    /** 启动单本全书分析（force=false：已分析章零调用跳过，重跑即续跑不烧钱） */
    fun start(bookId: Long) = startQueue(listOf(bookId))

    /** 启动多书自动读书队列：按传入顺序逐本执行四阶段全书分析 */
    fun startQueue(bookIds: List<Long>) {
        val clean = bookIds.distinct()
        if (clean.isEmpty()) return
        pendingResumeQueue = clean
        launchTask(clean.first(), "全书分析启动失败") { runQueue(clean) }
    }

    /** 从上次暂停/中断的队列断点一键续跑（无断点返回 false） */
    fun resumeLast(): Boolean {
        val queue = pendingResumeQueue
        if (queue.isEmpty()) return false
        startQueue(queue)
        return true
    }

    /** 结果行「知道了」清掉（排队/运行中不动——状态是 UI 的唯一进度源） */
    fun clearResult() {
        when (_state.value) {
            is BookAnalysisState.Succeeded, is BookAnalysisState.Interrupted, is BookAnalysisState.Failed ->
                setState(idleState())
            else -> {}
        }
    }

    private fun registerQueueResumable() {
        val queue = pendingResumeQueue
        if (queue.isEmpty()) return
        val label = if (queue.size > 1) {
            "自动读书（剩 ${queue.size} 本）"
        } else {
            "全书分析《${activeBookTitle.ifBlank { "书籍" }}》"
        }
        pauseController?.registerResumable(label) { resumeLast() }
    }

    private sealed class SingleBookResult {
        class Done(val message: String, val doneChapters: Int) : SingleBookResult()
        class Stopped(val message: String, val paused: Boolean) : SingleBookResult()
    }

    private suspend fun runQueue(bookIds: List<Long>): BookAnalysisState {
        val aiGate = AiConcurrency(settings.aiMaxConcurrency(), pause = pauseController)
        val totalBooks = bookIds.size
        var totalDoneChapters = 0
        var lastMessage = ""
        val firstBookId = bookIds.first()

        for ((qi, bookId) in bookIds.withIndex()) {
            currentCoroutineContext().ensureActive()
            pendingResumeQueue = bookIds.drop(qi)
            val bookTitle = db.bookDao().get(bookId)?.title.orEmpty().ifBlank { "书籍" }
            activeBookTitle = bookTitle

            if (aiGate.pause?.isPaused == true) {
                val msg = if (totalBooks > 1) {
                    "已暂停：已完成 $qi/$totalBooks 本，待续《$bookTitle》及后续书籍"
                } else {
                    AiPausedException.PAUSED_MESSAGE
                }
                registerQueueResumable()
                longTaskCoordinator?.complete(
                    LongTaskKind.BOOK_ANALYSIS,
                    "《$bookTitle》分析已暂停",
                    msg,
                    isError = false,
                    notifyCompletion = true,
                )
                return BookAnalysisState.Interrupted(bookId, msg, paused = true)
            }

            when (val res = runSingleBook(bookId, bookTitle, aiGate, qi + 1, totalBooks)) {
                is SingleBookResult.Done -> {
                    totalDoneChapters += res.doneChapters
                    lastMessage = res.message
                }
                is SingleBookResult.Stopped -> {
                    val msg = if (totalBooks > 1) {
                        "队列第 ${qi + 1}/$totalBooks 本《$bookTitle》${res.message}"
                    } else {
                        res.message
                    }
                    if (res.paused) {
                        registerQueueResumable()
                        longTaskCoordinator?.complete(
                            LongTaskKind.BOOK_ANALYSIS,
                            "《$bookTitle》分析已暂停",
                            msg,
                            isError = false,
                            notifyCompletion = true,
                        )
                    } else {
                        longTaskCoordinator?.complete(
                            LongTaskKind.BOOK_ANALYSIS,
                            "《$bookTitle》全书分析已中断",
                            msg,
                            isError = true,
                            notifyCompletion = true,
                        )
                    }
                    return BookAnalysisState.Interrupted(bookId, msg, paused = res.paused)
                }
            }
        }

        pendingResumeQueue = emptyList()
        val finalMsg = if (totalBooks == 1) {
            lastMessage
        } else {
            "自动读书完成：共完成 $totalBooks 本书（合计 $totalDoneChapters 章）"
        }
        longTaskCoordinator?.complete(
            LongTaskKind.BOOK_ANALYSIS,
            if (totalBooks == 1) "《${activeBookTitle.ifBlank { "书籍" }}》全书分析完成" else "自动读书全部完成",
            finalMsg,
            isError = false,
            notifyCompletion = true,
        )
        return BookAnalysisState.Succeeded(firstBookId, finalMsg)
    }

    private suspend fun runSingleBook(
        bookId: Long,
        bookTitle: String,
        aiGate: AiConcurrency,
        queueIndex: Int,
        queueTotal: Int,
    ): SingleBookResult {
        currentCoroutineContext().ensureActive()
        val chapters = db.chapterDao().byBook(bookId).filter { it.level == 1 }.sortedBy { it.idx }
        if (chapters.isEmpty()) {
            return SingleBookResult.Done("这本书还没有章节", 0)
        }
        val charsById = db.paragraphDao().charsByBook(bookId).associate { it.chapterId to (it.chars ?: 0) }
        val plan = BookAnalysisScope.plan(
            chapters.map { it.title },
            chapters.map { charsById[it.id] ?: 0 },
        )
        if (plan.targets.isEmpty()) {
            return SingleBookResult.Done("没有识别出正文章节（全部是开篇/目录/后置件），无需分析", 0)
        }

        val targetChapters = plan.targets.map { chapters[it] }
        val totalTargets = targetChapters.size
        val queuePrefix = if (queueTotal > 1) "[$queueIndex/$queueTotal 《$bookTitle》] " else ""
        val notifTitle = if (queueTotal > 1) "自动读书 $queueIndex/$queueTotal · 《$bookTitle》" else "全书分析 · 《$bookTitle》"

        fun reportPhase(phase: String, done: Int, total: Int, chapterTitle: String) {
            val doneCh = if (phase == "讲解") 0 else done.coerceIn(0, totalTargets)
            val totalCh = totalTargets
            val activeN = if (aiGate.max > 1 && phase != "总览") minOf(aiGate.max, total.coerceAtLeast(1)) else 1
            setState(
                BookAnalysisState.Running(
                    bookId = bookId,
                    doneChapters = doneCh,
                    totalChapters = totalCh,
                    chapterTitle = chapterTitle,
                    phase = phase,
                    subDone = done,
                    subTotal = total,
                    activeChapters = activeN,
                    queueIndex = queueIndex,
                    queueTotal = queueTotal,
                    bookTitle = bookTitle,
                ),
            )
            val detail = when (phase) {
                "总览" -> "${queuePrefix}正在生成全书总览…"
                "讲解" -> "${queuePrefix}讲解 $done/$total 处（$chapterTitle）"
                else -> "${queuePrefix}$phase $done/$total 章（$chapterTitle）"
            }
            longTaskCoordinator?.registerOrUpdate(
                kind = LongTaskKind.BOOK_ANALYSIS,
                title = notifTitle,
                detail = detail,
                progress = if (phase == "总览") totalTargets else doneCh,
                max = totalTargets,
                onCancel = { stop() },
            )
        }

        // ---- Phase 1: 跨章合批粗读 ----
        reportPhase("粗读", 0, totalTargets, targetChapters.first().title)
        val roughOutcome = RoughReadBatchPlanner(db, context, settings, chatJsonFn, chatTextFn, aiGate)
            .runBook(bookId, targetChapters) { d, t, title ->
                reportPhase("粗读", d, t, title)
            }
        if (roughOutcome.paused) {
            return SingleBookResult.Stopped(
                "已暂停（粗读已完成 ${roughOutcome.doneChapters}/$totalTargets 章，随时可继续）",
                paused = true,
            )
        }
        if (roughOutcome.interruptedReason != null) {
            return SingleBookResult.Stopped(
                "分析到「${roughOutcome.interruptedChapterTitle ?: ""}」${roughOutcome.interruptedReason}",
                paused = false,
            )
        }

        // ---- Phase 2: 跨章拼批段落讲解 ----
        reportPhase("讲解", 0, 0, targetChapters.first().title)
        val noteOutcome = try {
            NotePlanner(db, context, settings, chatTextFn, aiGate)
                .runBook(bookId, targetChapters) { d, t, title ->
                    reportPhase("讲解", d, t, title)
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: MissingKeyException) {
            throw e
        } catch (e: AiPausedException) {
            return SingleBookResult.Stopped(e.message ?: AiPausedException.PAUSED_MESSAGE, paused = true)
        } catch (e: Exception) {
            return SingleBookResult.Stopped(
                "讲解时出错：${e.message ?: "未知错误"}。已完成部分已保存",
                paused = false,
            )
        }
        if (noteOutcome.paused) {
            return SingleBookResult.Stopped(
                "已暂停（讲解已完成 ${noteOutcome.doneUnits}/${noteOutcome.totalUnits} 条，随时可继续）",
                paused = true,
            )
        }
        if (noteOutcome.interruptedAtUnit != null) {
            return SingleBookResult.Stopped(
                "讲解中断（第 ${noteOutcome.interruptedAtUnit} 条）：${noteOutcome.interruptedReason ?: "未知错误"}。已完成部分已保存，重新运行会自动续跑",
                paused = false,
            )
        }

        // ---- Phase 3: 跨章合批章末总结 ----
        reportPhase("总结", 0, totalTargets, targetChapters.first().title)
        val summaryOutcome = SummaryBatchPlanner(db, context, settings, chatTextFn, aiGate)
            .runBook(bookId, targetChapters) { d, t, title ->
                reportPhase("总结", d, t, title)
            }
        if (summaryOutcome.paused) {
            return SingleBookResult.Stopped(
                "已暂停（总结已完成 ${summaryOutcome.doneChapters}/$totalTargets 章，随时可继续）",
                paused = true,
            )
        }
        if (summaryOutcome.interruptedReason != null) {
            return SingleBookResult.Stopped(
                "分析到「${summaryOutcome.interruptedChapterTitle ?: ""}」${summaryOutcome.interruptedReason}",
                paused = false,
            )
        }

        // ---- Phase 4: 全书总览（收尾 best-effort） ----
        val overviewAlreadyLatest = db.bookDao().get(bookId)?.overviewJson
            ?.let { OverviewCodec.decode(it)?.promptVersion == OverviewCodec.VERSION } == true
        val overviewNote = if (overviewAlreadyLatest) {
            "全书总览已是最新"
        } else if (aiGate.pause?.isPaused == true) {
            return SingleBookResult.Stopped(
                "已暂停（全书各章已完成，待生成全书总览，随时可继续）",
                paused = true,
            )
        } else {
            reportPhase("总览", totalTargets, totalTargets, "全书总览")
            try {
                OverviewPlanner(db, context, settings, chatTextFn, aiGate).run(bookId)
                "全书总览已生成"
            } catch (e: CancellationException) {
                throw e
            } catch (e: MissingKeyException) {
                throw e
            } catch (e: AiPausedException) {
                return SingleBookResult.Stopped(
                    "已暂停（全书各章已完成，待生成全书总览，随时可继续）",
                    paused = true,
                )
            } catch (e: PlannerException) {
                "全书总览未生成（${e.message ?: "内容不足"}），其余成果不受影响"
            } catch (e: Exception) {
                "全书总览未生成（${e.message ?: "未知错误"}），可在全书总览页单独重试"
            }
        }
        return SingleBookResult.Done(
            "全书分析完成：$totalTargets 章（跳过 ${plan.skippedCount} 章开篇/目录/后置件）；$overviewNote",
            totalTargets,
        )
    }
}
