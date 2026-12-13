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
import kotlinx.coroutines.flow.first

/** 单章三件套（一章到底）运行状态（同 AiTaskRunner 家族五态；Running 携带阶段与子进度） */
sealed interface ChapterAnalysisState {
    data object Idle : ChapterAnalysisState

    /** 排队等待中：前面有别的 AI 任务在跑 */
    data class Queued(val chapterId: Long) : ChapterAnalysisState

    /** phase=粗读/讲解/总结；skipped=粗读断点续跑跳过的已完成块数（0=非粗读阶段或非续跑） */
    data class Running(
        val chapterId: Long,
        val phase: String,
        val subDone: Int,
        val subTotal: Int,
        val skipped: Int = 0,
    ) : ChapterAnalysisState

    data class Succeeded(val chapterId: Long, val message: String) : ChapterAnalysisState
    data class Interrupted(val chapterId: Long, val message: String) : ChapterAnalysisState
    data class Failed(val chapterId: Long, val message: String, val keyIssue: Boolean = false) : ChapterAnalysisState
}

/** 单章三件套步骤结果：interruptedMessage 非空=中断；skipNotes=尽力而为跳过的步骤说明；paused=用户优雅暂停 */
internal class ChapterStepsOutcome(
    val interruptedMessage: String?,
    val skipNotes: List<String>,
    val paused: Boolean = false,
)

/**
 * 单章三件套：一个章内按顺序跑「粗读 → 讲解 → 总结」，每步完成即落库。这是
 * BookAnalysisRunner.runBook 逐章迭代体的共享实现——全书版消费中断消息决定整书
 * 是否中断，单章版（[ChapterAnalysisRunner]）直接把中断消息透给阅读页状态行。
 * 尽力而为语义：粗读/总结 PlannerException（无正文/无标注/解析失败等）吞掉记入
 * skipNotes 继续后续步骤（讲解空单元零调用、总结有缓存判定），MissingKeyException
 * 一律上抛由 AiTaskRunner 骨架映射 Failed(keyIssue)。
 */
internal suspend fun runChapterSteps(
    rough: RoughReadPlanner,
    note: NotePlanner,
    summary: SummaryPlanner,
    db: StudyDatabase,
    chapterId: Long,
    onProgress: (phase: String, subDone: Int, subTotal: Int, skipped: Int) -> Unit,
): ChapterStepsOutcome {
    currentCoroutineContext().ensureActive()
    val skips = mutableListOf<String>()
    // 粗读：断点续跑（已标块零 API 跳过）经 onProgress 第四参上报
    onProgress("粗读", 0, 0, 0)
    try {
        val outcome = rough.run(chapterId) { d, t, skipped -> onProgress("粗读", d, t, skipped) }
        if (outcome.paused) {
            return ChapterStepsOutcome(
                "已暂停（粗读已完成 ${outcome.doneBlocks}/${outcome.totalBlocks} 块，已保存，随时可继续）",
                skips,
                paused = true,
            )
        }
        if (outcome.interruptedAtBlock != null) {
            return ChapterStepsOutcome(
                "粗读中断：${outcome.interruptedReason ?: "未知原因"}。已完成部分已保存，重新运行会自动续跑",
                skips,
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: AiPausedException) {
        return ChapterStepsOutcome(e.message ?: AiPausedException.PAUSED_MESSAGE, skips, paused = true)
    } catch (e: MissingKeyException) {
        throw e // launchTask 统一映射 Failed(keyIssue=true)，UI 引导去「AI 模型」页填 Key
    } catch (e: PlannerException) {
        skips.add("粗读未完成（${e.message ?: "本章无正文内容"}）")
    } catch (e: Exception) {
        return ChapterStepsOutcome("粗读时出错：${e.message ?: "未知错误"}。已完成部分已保存", skips)
    }
    // 讲解：无讲解单元（全 SKIP/全 NONE）时 NotePlanner 直接成功零调用
    onProgress("讲解", 0, 0, 0)
    try {
        val noteOutcome = note.run(chapterId) { d, t -> onProgress("讲解", d, t, 0) }
        if (noteOutcome.paused) {
            return ChapterStepsOutcome(
                "已暂停（讲解已完成 ${noteOutcome.doneUnits}/${noteOutcome.totalUnits} 条，已保存，随时可继续）",
                skips,
                paused = true,
            )
        }
        if (noteOutcome.interruptedAtUnit != null) {
            return ChapterStepsOutcome(
                "讲解中断：${noteOutcome.interruptedReason ?: "未知原因"}。已完成部分已保存，重新运行会自动续跑",
                skips,
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: AiPausedException) {
        return ChapterStepsOutcome(e.message ?: AiPausedException.PAUSED_MESSAGE, skips, paused = true)
    } catch (e: MissingKeyException) {
        throw e
    } catch (e: Exception) {
        return ChapterStepsOutcome("讲解时出错：${e.message ?: "未知错误"}。已完成部分已保存", skips)
    }
    // 总结：已有当前版本总结的章零调用跳过（续跑/重跑不重烧）；内容性问题跳过不中断
    onProgress("总结", 0, 0, 0)
    val asset = db.chapterAssetDao().byChapter(chapterId)
    if (!SummaryPlanner.hasCurrentSummary(asset)) {
        try {
            summary.run(chapterId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: AiPausedException) {
            return ChapterStepsOutcome(e.message ?: AiPausedException.PAUSED_MESSAGE, skips, paused = true)
        } catch (e: MissingKeyException) {
            throw e
        } catch (e: PlannerException) {
            skips.add("总结未生成（${e.message ?: "内容不足"}）")
        } catch (e: Exception) {
            return ChapterStepsOutcome("总结时出错：${e.message ?: "未知错误"}。已完成部分已保存", skips)
        }
    }
    return ChapterStepsOutcome(null, skips)
}

/**
 * 一章到底（2026-11-29 老板诉求「粗读讲解总结合一个按钮，一次就解决」）：当前章
 * 「粗读→讲解→总结」自动串行，复用 [runChapterSteps] 与各 Planner 缓存——已完成的
 * 步骤零 API 跳过，中断后续跑不重烧。经 AiGate 与粗读/讲解/总结/总览/全书分析互斥。
 */
class ChapterAnalysisRunner(
    private val db: StudyDatabase,
    private val context: Context,
    private val settings: SettingsRepository,
    private val chatJsonFn: ChatJsonFn,
    private val chatTextFn: ChatTextFn,
    scope: CoroutineScope,
    gate: AiGate = AiGate(),
    private val longTaskCoordinator: LongTaskCoordinator? = null,
    pauseController: AiPauseController? = null,
) : AiTaskRunner<ChapterAnalysisState>(gate, scope, pauseController) {

    override val gateLabel = "一章到底"

    @Volatile
    private var activeChapterTitle: String = ""

    private val _state = MutableStateFlow<ChapterAnalysisState>(ChapterAnalysisState.Idle)
    val state: StateFlow<ChapterAnalysisState> = _state.asStateFlow()
    override fun setState(state: ChapterAnalysisState) {
        _state.value = state
    }
    override fun idleState(): ChapterAnalysisState = ChapterAnalysisState.Idle
    override fun queuedState(id: Long): ChapterAnalysisState = ChapterAnalysisState.Queued(id)
    override fun failureState(id: Long, message: String, keyIssue: Boolean) =
        ChapterAnalysisState.Failed(id, message, keyIssue)
    override fun pausedState(id: Long, message: String) = ChapterAnalysisState.Interrupted(id, message)

    override fun onTaskPaused(id: Long, message: String) {
        pauseController?.registerResumable("一章到底") { start(id) }
        longTaskCoordinator?.complete(
            kind = LongTaskKind.CHAPTER_ANALYSIS,
            title = "「${activeChapterTitle.ifBlank { "本章" }}」一章到底已暂停",
            message = message,
            isError = false,
            notifyCompletion = true,
        )
    }

    override fun onTaskCancelled(id: Long) {
        longTaskCoordinator?.complete(
            kind = LongTaskKind.CHAPTER_ANALYSIS,
            title = "「${activeChapterTitle.ifBlank { "本章" }}」一章到底已停止",
            message = "已完成部分已保存，随时可继续",
            isError = false,
            notifyCompletion = false,
        )
    }

    override fun onTaskFailed(id: Long, message: String) {
        longTaskCoordinator?.complete(
            kind = LongTaskKind.CHAPTER_ANALYSIS,
            title = "「${activeChapterTitle.ifBlank { "本章" }}」一章到底失败",
            message = message,
            isError = true,
            notifyCompletion = true,
        )
    }

    /** 启动本章三件套（已完成步骤零调用跳过，重跑即续跑不烧钱） */
    fun start(chapterId: Long) = launchTask(chapterId, "一章到底启动失败") { runChapter(chapterId) }

    /** 结果行「知道了」清掉（排队/运行中不动——状态是 UI 的唯一进度源） */
    fun clearResult() {
        when (_state.value) {
            is ChapterAnalysisState.Succeeded, is ChapterAnalysisState.Interrupted, is ChapterAnalysisState.Failed ->
                setState(idleState())
            else -> {}
        }
    }

    private suspend fun runChapter(chapterId: Long): ChapterAnalysisState {
        currentCoroutineContext().ensureActive()
        val chapter = try {
            db.chapterDao().byIdFlow(chapterId).first()
        } catch (e: CancellationException) {
            throw e
        } ?: return ChapterAnalysisState.Succeeded(chapterId, "找不到这一章")
        activeChapterTitle = chapter.title
        longTaskCoordinator?.registerOrUpdate(
            kind = LongTaskKind.CHAPTER_ANALYSIS,
            title = "一章到底 · ${chapter.title}",
            detail = "准备执行粗读 → 讲解 → 总结…",
            progress = 0,
            max = 3,
            onCancel = { stop() },
        )
        // 单章也有可并发的地方（章内讲解单元、粗读块）：按设置页「AI 最大并发」建同一个许可池
        val aiGate = AiConcurrency(settings.aiMaxConcurrency(), pause = pauseController)
        val outcome = runChapterSteps(
            RoughReadPlanner(db, context, settings, chatJsonFn, aiGate),
            NotePlanner(db, context, settings, chatTextFn, aiGate),
            SummaryPlanner(db, context, settings, chatTextFn, aiGate),
            db,
            chapterId,
        ) { phase, d, t, skipped ->
            setState(ChapterAnalysisState.Running(chapterId, phase, d, t, skipped))
            val step = when (phase) {
                "粗读" -> 0
                "讲解" -> 1
                else -> 2
            }
            val detail = if (t > 0) "$phase：$d/$t" else "${phase}中…"
            longTaskCoordinator?.registerOrUpdate(
                kind = LongTaskKind.CHAPTER_ANALYSIS,
                title = "一章到底 · ${chapter.title}",
                detail = detail,
                progress = step,
                max = 3,
                onCancel = { stop() },
            )
        }
        if (outcome.paused) {
            val msg = outcome.interruptedMessage ?: AiPausedException.PAUSED_MESSAGE
            pauseController?.registerResumable("一章到底") { start(chapterId) }
            longTaskCoordinator?.complete(
                LongTaskKind.CHAPTER_ANALYSIS,
                "「${chapter.title}」一章到底已暂停",
                msg,
                isError = false,
                notifyCompletion = true,
            )
            return ChapterAnalysisState.Interrupted(chapterId, msg)
        }
        if (outcome.interruptedMessage != null) {
            longTaskCoordinator?.complete(
                LongTaskKind.CHAPTER_ANALYSIS,
                "「${chapter.title}」一章到底已中断",
                outcome.interruptedMessage,
                isError = true,
                notifyCompletion = true,
            )
            return ChapterAnalysisState.Interrupted(chapterId, outcome.interruptedMessage)
        }
        val message = if (outcome.skipNotes.isEmpty()) {
            "本章粗读、讲解、总结已全部完成"
        } else {
            "本章已尽力完成（${outcome.skipNotes.joinToString("；")}）"
        }
        longTaskCoordinator?.complete(
            LongTaskKind.CHAPTER_ANALYSIS,
            "「${chapter.title}」一章到底完成",
            message,
            isError = false,
            notifyCompletion = true,
        )
        return ChapterAnalysisState.Succeeded(chapterId, message)
    }
}
