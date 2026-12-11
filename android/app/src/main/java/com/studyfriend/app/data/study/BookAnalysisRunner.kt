package com.studyfriend.app.data.study

import android.content.Context
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.AiConcurrency
import com.studyfriend.app.data.ai.AiGate
import com.studyfriend.app.data.bg.LongTaskCoordinator
import com.studyfriend.app.data.bg.LongTaskKind
import com.studyfriend.app.data.db.StudyDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** 全书一键分析运行状态（同 AiTaskRunner 家族五态；Running 携带当前章/阶段/子进度） */
sealed interface BookAnalysisState {
    data object Idle : BookAnalysisState

    /** 排队等待中：前面有别的 AI 任务在跑 */
    data class Queued(val bookId: Long) : BookAnalysisState

    /**
     * doneChapters 从 0 计（当前章还没跑完）；phase=粗读/讲解/总结；subDone/subTotal=块/单元进度；
     * activeChapters=当前在途章数（并行 >1 时 UI 不展示单章明细，改展示并行概览）。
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
    ) : BookAnalysisState

    data class Succeeded(val bookId: Long, val message: String) : BookAnalysisState
    data class Interrupted(val bookId: Long, val message: String) : BookAnalysisState
    data class Failed(val bookId: Long, val message: String, val keyIssue: Boolean = false) : BookAnalysisState
}

/**
 * 一键分析全书（阅读体验轮 2026-11-21）：按 [BookAnalysisScope] 挑出正文章，逐章
 * 「粗读 → 讲解 → 总结」推进，收尾生成全书总览——每步完成即落库。中断/停止后
 * 重新一键分析，已分析章走空转保护与讲解/总结缓存零调用跳过，天然断点续跑（老板
 * 诉求「自动一次弄完全书」2026-11-28：总结与总览并入）。经 AiGate 与粗读/讲解/
 * 总结/总览互斥。复用各 Planner（不经过各 Runner 的单章状态机，避免状态打架）。
 *
 * 并发（2026-12-11 老板诉求「能并发的按最大并发来」）：章与章互不依赖（各章的粗读→
 * 讲解→总结自成闭环，只有收尾的全书总览要等全部章），所以章级并行 + 章内单元级并行，
 * 两层**共用同一个 [AiConcurrency] 许可池**——在途 AI 请求总量 = 设置页「AI 最大并发」，
 * 不会因两层各自限流放大成 N×N。章内顺序（粗读→讲解→总结）与全书总览的串行位置不变；
 * 把并发调到 1 即退回旧的全串联行为。任一章中断即停发新章、在途章跑完落库，
 * 结果行报最小失败章（与串行口径一致）。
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
) : AiTaskRunner<BookAnalysisState>(gate, scope) {

    override val gateLabel = "全书分析"

    @Volatile
    private var activeBookTitle: String = ""

    private val _state = MutableStateFlow<BookAnalysisState>(BookAnalysisState.Idle)
    val state: StateFlow<BookAnalysisState> = _state.asStateFlow()
    override fun setState(state: BookAnalysisState) {
        _state.value = state
    }
    override fun idleState(): BookAnalysisState = BookAnalysisState.Idle
    override fun queuedState(id: Long): BookAnalysisState = BookAnalysisState.Queued(id)
    override fun failureState(id: Long, message: String, keyIssue: Boolean) =
        BookAnalysisState.Failed(id, message, keyIssue)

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

    /** 启动全书分析（force=false：已分析章零调用跳过，重跑即续跑不烧钱） */
    fun start(bookId: Long) = launchTask(bookId, "全书分析启动失败") { runBook(bookId) }

    /** 结果行「知道了」清掉（排队/运行中不动——状态是 UI 的唯一进度源） */
    fun clearResult() {
        when (_state.value) {
            is BookAnalysisState.Succeeded, is BookAnalysisState.Interrupted, is BookAnalysisState.Failed ->
                setState(idleState())
            else -> {}
        }
    }

    private suspend fun runBook(bookId: Long): BookAnalysisState {
        currentCoroutineContext().ensureActive()
        val bookTitle = db.bookDao().get(bookId)?.title.orEmpty().ifBlank { "书籍" }
        activeBookTitle = bookTitle
        val chapters = db.chapterDao().byBook(bookId).filter { it.level == 1 }.sortedBy { it.idx }
        if (chapters.isEmpty()) {
            val msg = "这本书还没有章节"
            longTaskCoordinator?.complete(
                LongTaskKind.BOOK_ANALYSIS, "《$bookTitle》全书分析完成", msg, isError = false, notifyCompletion = true,
            )
            return BookAnalysisState.Succeeded(bookId, msg)
        }
        // 残章跳过（实景轮 2026-11-21）：按每章字数把 1 段几字的扉页残章剔出分析清单，
        // 粗读对这种章发分类请求纯烧 API 且产出无意义（0 段章 RoughReadPlanner 已兜）
        val charsById = db.paragraphDao().charsByBook(bookId).associate { it.chapterId to (it.chars ?: 0) }
        val plan = BookAnalysisScope.plan(
            chapters.map { it.title },
            chapters.map { charsById[it.id] ?: 0 },
        )
        if (plan.targets.isEmpty()) {
            val msg = "没有识别出正文章节（全部是开篇/目录/后置件），无需分析"
            longTaskCoordinator?.complete(
                LongTaskKind.BOOK_ANALYSIS, "《$bookTitle》全书分析完成", msg, isError = false, notifyCompletion = true,
            )
            return BookAnalysisState.Succeeded(bookId, msg)
        }
        longTaskCoordinator?.registerOrUpdate(
            kind = LongTaskKind.BOOK_ANALYSIS,
            title = "全书分析 · 《$bookTitle》",
            detail = "准备分析 ${plan.targetCount} 章…",
            progress = 0,
            max = plan.targetCount,
            onCancel = { stop() },
        )
        // 并发闸：章级并行与章内单元级并行共用一个许可池 —— 在途请求总量恒 ≤ 设置值
        val aiGate = AiConcurrency(settings.aiMaxConcurrency())
        val lanes = minOf(aiGate.max, plan.targets.size)
        val roughPlanner = RoughReadPlanner(db, context, settings, chatJsonFn, aiGate)
        val notePlanner = NotePlanner(db, context, settings, chatTextFn, aiGate)
        val summaryPlanner = SummaryPlanner(db, context, settings, chatTextFn, aiGate)

        val doneChapters = AtomicInteger(0)
        val activeChapters = AtomicInteger(0)
        val interrupt = AtomicReference<ChapterInterrupt?>(null)
        val nextIdx = AtomicInteger(0)
        // 子协程抛的 CancellationException 不会自己冒泡（coroutineScope 视之为该子协程自身取消）：
        // 接住再转抛，保证停止后不会往下走到总览/成功终态
        val cancelRef = AtomicReference<CancellationException?>(null)
        // 共享游标 worker 池：谁空闲谁领下一章；章数少于并发数时不空转
        coroutineScope {
            repeat(lanes) {
                launch {
                    while (interrupt.get() == null) {
                        val ti = nextIdx.getAndIncrement()
                        if (ti >= plan.targets.size) return@launch
                        currentCoroutineContext().ensureActive()
                        val chapter = chapters[plan.targets[ti]]
                        activeChapters.incrementAndGet()
                        try {
                            // 逐章三件套走共享实现（ChapterAnalysisRunner 同源，2026-11-29 一章到底）：
                            // 粗读/总结 PlannerException 已在共享函数内吞掉记 skipNotes（空讲解单元零调用、
                            // 总结缓存判定），中断消息透出即整书中断
                            val outcome = runChapterSteps(
                                roughPlanner, notePlanner, summaryPlanner, db, chapter.id,
                            ) { phase, d, t, _ ->
                                val doneNow = doneChapters.get()
                                val activeNow = activeChapters.get()
                                setState(
                                    BookAnalysisState.Running(
                                        bookId, doneNow, plan.targetCount, chapter.title,
                                        phase, d, t, activeNow,
                                    ),
                                )
                                val detail = if (activeNow > 1) {
                                    "并行分析 $activeNow 章 · 已完成 $doneNow/${plan.targetCount} 章"
                                } else if (t > 0) {
                                    "${chapter.title} · $phase $d/$t"
                                } else {
                                    "${chapter.title} · $phase"
                                }
                                longTaskCoordinator?.registerOrUpdate(
                                    kind = LongTaskKind.BOOK_ANALYSIS,
                                    title = "全书分析 · 《$bookTitle》",
                                    detail = detail,
                                    progress = doneNow,
                                    max = plan.targetCount,
                                    onCancel = { stop() },
                                )
                            }
                            if (outcome.interruptedMessage != null) {
                                // 中断点取最小失败章（并行下不按完成先后报），其余章不再领新任务
                                val info = ChapterInterrupt(ti + 1, chapter.title, outcome.interruptedMessage)
                                interrupt.updateAndGet { cur -> if (cur == null || info.index < cur.index) info else cur }
                            } else {
                                val doneNow = doneChapters.incrementAndGet()
                                longTaskCoordinator?.registerOrUpdate(
                                    kind = LongTaskKind.BOOK_ANALYSIS,
                                    title = "全书分析 · 《$bookTitle》",
                                    detail = "已完成 $doneNow/${plan.targetCount} 章",
                                    progress = doneNow,
                                    max = plan.targetCount,
                                    onCancel = { stop() },
                                )
                            }
                        } catch (e: CancellationException) {
                            cancelRef.compareAndSet(null, e)
                            throw e
                        } finally {
                            activeChapters.decrementAndGet()
                        }
                    }
                }
            }
        }
        // 子协程吞下的取消在这里补抛（真取消时上面 coroutineScope 已抛，到不了这行）
        cancelRef.get()?.let { throw it }
        val stopped = interrupt.get()
        if (stopped != null) {
            val msg = "分析到「${stopped.title}」${stopped.message}"
            longTaskCoordinator?.complete(
                LongTaskKind.BOOK_ANALYSIS, "《$bookTitle》全书分析已中断", msg, isError = true, notifyCompletion = true,
            )
            return BookAnalysisState.Interrupted(bookId, msg)
        }
        // 收尾：全书总览（最后一步，best-effort）——已是当前版本零调用跳过；失败不推翻
        // 整书成果，人话写进结果行（总览页也可随时单独重新生成）
        setState(
            BookAnalysisState.Running(bookId, plan.targetCount, plan.targetCount, "全书总览", "总览", 0, 0),
        )
        longTaskCoordinator?.registerOrUpdate(
            kind = LongTaskKind.BOOK_ANALYSIS,
            title = "全书分析 · 《$bookTitle》",
            detail = "正在生成全书总览…",
            progress = plan.targetCount,
            max = plan.targetCount,
            onCancel = { stop() },
        )
        val overviewNote = if (db.bookDao().get(bookId)?.overviewJson
                ?.let { OverviewCodec.decode(it)?.promptVersion == OverviewCodec.VERSION } == true
        ) {
            "全书总览已是最新"
        } else {
            try {
                OverviewPlanner(db, context, settings, chatTextFn).run(bookId)
                "全书总览已生成"
            } catch (e: CancellationException) {
                throw e
            } catch (e: MissingKeyException) {
                throw e // launchTask 统一映射 Failed(keyIssue=true)，UI 引导去设置
            } catch (e: PlannerException) {
                "全书总览未生成（${e.message ?: "内容不足"}），其余成果不受影响"
            } catch (e: Exception) {
                "全书总览未生成（${e.message ?: "未知错误"}），可在全书总览页单独重试"
            }
        }
        val msg = "全书分析完成：${doneChapters.get()} 章（跳过 ${plan.skippedCount} 章开篇/目录/后置件）；$overviewNote"
        longTaskCoordinator?.complete(
            LongTaskKind.BOOK_ANALYSIS, "《$bookTitle》全书分析完成", msg, isError = false, notifyCompletion = true,
        )
        return BookAnalysisState.Succeeded(bookId, msg)
    }

    /** 并行执行的章中断记录：index 取最小失败章序（1-based），reason 与之绑定同一次失败 */
    private data class ChapterInterrupt(val index: Int, val title: String, val message: String)
}
