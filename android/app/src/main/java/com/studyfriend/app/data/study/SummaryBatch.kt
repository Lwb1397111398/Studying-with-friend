package com.studyfriend.app.data.study

import android.content.Context
import com.studyfriend.app.data.DiagLog
import com.studyfriend.app.data.LlmRole
import com.studyfriend.app.data.ResolvedLlm
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.AiBudgets
import com.studyfriend.app.data.ai.AiConcurrency
import com.studyfriend.app.data.ai.AiException
import com.studyfriend.app.data.ai.AiMessage
import com.studyfriend.app.data.ai.AiPausedException
import com.studyfriend.app.data.ai.ChatRequest
import com.studyfriend.app.data.ai.PromptLoader
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.StudyDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

/** 全书总结批执行总结果 */
data class BookSummaryOutcome(
    val doneChapters: Int,
    val totalChapters: Int,
    val paused: Boolean = false,
    val interruptedChapterTitle: String? = null,
    val interruptedReason: String? = null,
    val skipNotes: List<String> = emptyList(),
)

/**
 * 章末总结跨章切批纯函数：按章序贪心装批，同时受 **章数上限** 与 **总字符硬上限**
 *（默认 ≤ 95,000 字符 + 顶层 prev_chapters ≤ 100,000 字符，严控整包输入+输出 < 20 万 token）约束。
 * 单章超字符上限时独占一批（后续交单章 [SummaryPlanner] 处理）。
 */
internal fun batchSummaryChapters(
    items: List<SummaryPlanner.PreparedSummary>,
    maxChapters: Int,
    maxChars: Int = AiBudgets.SUMMARY_BATCH_CHARS_MAX - 5_000,
): List<List<SummaryPlanner.PreparedSummary>> {
    if (items.isEmpty()) return emptyList()
    val cap = maxChapters.coerceAtLeast(1)
    val out = ArrayList<List<SummaryPlanner.PreparedSummary>>()
    var cur = ArrayList<SummaryPlanner.PreparedSummary>()
    var chars = 0
    for (item in items) {
        val c = item.pack.json.length
        if (cur.isNotEmpty() && (cur.size >= cap || chars + c > maxChars)) {
            out.add(cur)
            cur = ArrayList()
            chars = 0
        }
        cur.add(item)
        chars += c
    }
    if (cur.isNotEmpty()) out.add(cur)
    return out
}

/**
 * 组装总结跨章批 user JSON：顶层携带一次 `prev_chapters`（本批首章之前的最多 12 章梗概），
 * `chapters[]` 保留各章原有的 `title / gist / terms / learner / paragraphs`，仅前置 `"id":N`。
 */
internal fun buildSummaryBatchUserJson(
    batch: List<SummaryPlanner.PreparedSummary>,
    prevChapters: List<Pair<String, String>>,
): String = buildString {
    append("{\"prev_chapters\":[")
    prevChapters.takeLast(12).forEachIndexed { idx, (chTitle, chGist) ->
        if (idx > 0) append(',')
        append("{\"title\":").append(jsonEsc(chTitle.take(40)))
            .append(",\"gist\":").append(jsonEsc(chGist.take(100))).append('}')
    }
    append("],\"chapters\":[")
    batch.forEachIndexed { i, item ->
        if (i > 0) append(',')
        val inner = item.pack.json.removePrefix("{")
        append("{\"id\":").append(i).append(',').append(inner)
    }
    append("]}")
}

/**
 * 总结跨章合批输出解析器：按 `<章节 id="N">…</章节>` 切块，每块复用 [TaggedBundleParser.parse]
 * 执行完整五标签 + 导图树 + 自测 JSON 校验。部分成功即落库，缺失/未通过校验的章节退回单章路径补跑。
 */
internal object SummaryBatchParser {

    private val chapterOpen = Regex("""<\s*章节\s*id\s*=\s*["']?(\d+)["']?\s*>""")
    private val chapterClose = Regex("""</\s*章节\s*>""")

    fun parse(raw: String, allowedIds: Set<Int>): Map<Int, SummaryBundle> =
        parseWithDiagnostics(raw, allowedIds).first

    fun parseWithDiagnostics(raw: String, allowedIds: Set<Int>): Pair<Map<Int, SummaryBundle>, String> {
        val opens = chapterOpen.findAll(raw).toList()
        if (opens.isEmpty()) {
            return emptyMap<Int, SummaryBundle>() to "未找到任何 <章节 id> 标签（输出 ${raw.length} 字）"
        }
        val blocks = opens.mapIndexedNotNull { i, open ->
            val rawId = open.groupValues[1].toIntOrNull() ?: return@mapIndexedNotNull null
            val start = open.range.last + 1
            val nextStart = if (i + 1 < opens.size) opens[i + 1].range.first else raw.length
            val segment = raw.substring(start, nextStart)
            val closeMatch = chapterClose.find(segment)
            val inner = if (closeMatch != null) segment.substring(0, closeMatch.range.first) else segment
            rawId to inner
        }
        val n = allowedIds.size
        val rawIds = blocks.map { it.first }.toSet()
        val shiftOneBased = n >= 2 &&
            allowedIds == (0 until n).toSet() &&
            0 !in rawIds &&
            n in rawIds &&
            rawIds.all { it in 1..n }

        val out = LinkedHashMap<Int, SummaryBundle>()
        val reasons = ArrayList<String>()
        for ((rawId, inner) in blocks) {
            val id = if (shiftOneBased) rawId - 1 else rawId
            if (id !in allowedIds) {
                reasons += "id=$rawId(越界)"
                continue
            }
            if (id in out) continue
            val (bundle, reason) = TaggedBundleParser.parseWithReason(inner)
            if (bundle != null) {
                out[id] = bundle
            } else {
                reasons += "id=$id(${reason ?: "无效"})"
            }
        }
        val diag = "共 ${blocks.size} 个章节块，id=${rawIds.sorted()}" +
            if (reasons.isNotEmpty()) "，失败原因=${reasons.joinToString("; ")}" else ""
        return out to diag
    }
}

/**
 * 全书章末总结跨章合批规划器：
 * - 多章连贯总结不仅大幅减少请求次数，还可利用同批前章上下文形成跨章联动；
 * - 每章输出仍然用自己的 [SummaryPlanner.persistSummary]（含独立的 `ParaRef` 白名单与 FSRS 种子），
 *   `SUMMARY_VERSION` 不变，已有总结零重烧；
 * - 响应 [AiConcurrency.isStopping]（熔断/暂停）：在途批接收完成立刻保存，绝不发补跑或下一批。
 */
internal class SummaryBatchPlanner(
    private val db: StudyDatabase,
    private val context: Context,
    private val settings: SettingsRepository,
    private val chatTextFn: ChatTextFn,
    private val gate: AiConcurrency? = null,
) {

    private class BatchFormatEmptyException(message: String) : Exception(message)

    private data class ChapterInterrupt(val order: Int, val title: String, val reason: String)

    private sealed class WorkTask {
        abstract val order: Int
        abstract val firstTitle: String

        class Single(override val order: Int, val prepared: SummaryPlanner.PreparedSummary) : WorkTask() {
            override val firstTitle: String get() = prepared.chapter.title
        }

        class Batch(override val order: Int, val items: List<SummaryPlanner.PreparedSummary>) : WorkTask() {
            override val firstTitle: String get() = items.first().chapter.title
        }
    }

    suspend fun runBook(
        bookId: Long,
        chapters: List<ChapterEntity>,
        onProgress: suspend (done: Int, total: Int, currentTitle: String) -> Unit = { _, _, _ -> },
    ): BookSummaryOutcome = withContext(Dispatchers.IO) {
        if (chapters.isEmpty()) return@withContext BookSummaryOutcome(0, 0)

        val llm = settings.resolveLlm(LlmRole.MAIN)
            ?: throw MissingKeyException("API Key 已失效或未保存，请先到设置页填写")
        val aiGate = gate ?: AiConcurrency(settings.aiMaxConcurrency())
        val summaryBatchSize = settings.aiSummaryBatch()
            .coerceIn(AiBudgets.SUMMARY_BATCH_MIN, AiBudgets.SUMMARY_BATCH_MAX)
        val bookSubject = db.studyLoopDao().bookSubject(bookId) ?: DbValues.SUBJECT_LAW
        val batchPrompt = PromptLoader.load(context, SummaryPlanner.PROMPT_SUMMARY, bookSubject) +
            "\n\n" + PromptLoader.load(context, PROMPT_SUMMARY_BATCH)

        val singlePlanner = SummaryPlanner(db, context, settings, chatTextFn, aiGate)
        val doneCount = AtomicInteger(0)
        val skipNotes = java.util.Collections.synchronizedList(mutableListOf<String>())
        val preparedList = ArrayList<Pair<Int, SummaryPlanner.PreparedSummary>>()

        for ((idx, ch) in chapters.withIndex()) {
            val asset = db.chapterAssetDao().byChapter(ch.id)
            if (SummaryPlanner.hasCurrentSummary(asset)) {
                onProgress(doneCount.incrementAndGet(), chapters.size, ch.title)
                continue
            }
            try {
                val prep = singlePlanner.prepareChapter(ch.id, includePrevChapters = false)
                preparedList += idx to prep
            } catch (e: PlannerException) {
                skipNotes.add("《${ch.title}》总结未生成（${e.message ?: "内容不足"}）")
                onProgress(doneCount.incrementAndGet(), chapters.size, ch.title)
            }
        }

        if (preparedList.isEmpty()) {
            return@withContext BookSummaryOutcome(doneCount.get(), chapters.size, skipNotes = skipNotes.toList())
        }

        val orderByChapterId = preparedList.associate { (order, prep) -> prep.chapter.id to order }
        val grouped = batchSummaryChapters(preparedList.map { it.second }, summaryBatchSize)
        val tasks = grouped.map { group ->
            val order = group.minOf { orderByChapterId.getValue(it.chapter.id) }
            if (group.size == 1) WorkTask.Single(order, group[0])
            else WorkTask.Batch(order, group)
        }.sortedBy { it.order }

        val interrupt = AtomicReference<ChapterInterrupt?>(null)
        val pausedByUser = AtomicBoolean(false)
        val nextTask = AtomicInteger(0)
        val cancelRef = AtomicReference<CancellationException?>(null)
        val progressLock = Mutex()

        coroutineScope {
            repeat(minOf(aiGate.max, tasks.size)) {
                launch {
                    while (interrupt.get() == null && !aiGate.isStopping) {
                        val ti = nextTask.getAndIncrement()
                        if (ti >= tasks.size) return@launch
                        coroutineContext.ensureActive()
                        when (val task = tasks[ti]) {
                            is WorkTask.Single -> {
                                val ch = task.prepared.chapter
                                try {
                                    singlePlanner.run(ch.id)
                                    val done = doneCount.incrementAndGet()
                                    progressLock.withLock { onProgress(done, chapters.size, ch.title) }
                                } catch (e: CancellationException) {
                                    cancelRef.compareAndSet(null, e)
                                    throw e
                                } catch (e: AiPausedException) {
                                    pausedByUser.set(true)
                                    return@launch
                                } catch (e: MissingKeyException) {
                                    throw e
                                } catch (e: PlannerException) {
                                    skipNotes.add("《${ch.title}》总结未生成（${e.message ?: "内容不足"}）")
                                    val done = doneCount.incrementAndGet()
                                    progressLock.withLock { onProgress(done, chapters.size, ch.title) }
                                } catch (e: Exception) {
                                    val info = ChapterInterrupt(
                                        task.order,
                                        ch.title,
                                        "总结时出错：${e.message ?: "未知错误"}。已完成部分已保存",
                                    )
                                    interrupt.updateAndGet { cur ->
                                        if (cur == null || info.order < cur.order) info else cur
                                    }
                                }
                            }

                            is WorkTask.Batch -> {
                                try {
                                    val prevChapters = db.studyLoopDao()
                                        .prevChapterGists(bookId, task.items.first().chapter.idx)
                                        .takeLast(12).map { it.title to it.gist }
                                    val parsed = try {
                                        runBatchWithRetry(
                                            task.items, prevChapters, batchPrompt, llm, aiGate,
                                        )
                                    } catch (e: BatchFormatEmptyException) {
                                        DiagLog.w(TAG, "总结合批两轮均未解析出章节，退回逐章总结（${e.message}）")
                                        emptyMap()
                                    }
                                    val savedIds = HashSet<Long>()
                                    for ((bi, prep) in task.items.withIndex()) {
                                        val bundle = parsed[bi] ?: continue
                                        singlePlanner.persistSummary(prep, bundle, llm.model)
                                        savedIds += prep.chapter.id
                                        val done = doneCount.incrementAndGet()
                                        progressLock.withLock { onProgress(done, chapters.size, prep.chapter.title) }
                                    }
                                    // 批内缺失章：仅在未暂停且未熔断时回退单章路径补跑
                                    for ((bi, prep) in task.items.withIndex()) {
                                        if (prep.chapter.id in savedIds) continue
                                        if (aiGate.isStopping) {
                                            if (aiGate.pause?.isPaused == true) pausedByUser.set(true)
                                            break
                                        }
                                        if (interrupt.get() != null) break
                                        coroutineContext.ensureActive()
                                        try {
                                            singlePlanner.run(prep.chapter.id)
                                            val done = doneCount.incrementAndGet()
                                            progressLock.withLock { onProgress(done, chapters.size, prep.chapter.title) }
                                        } catch (e: CancellationException) {
                                            cancelRef.compareAndSet(null, e)
                                            throw e
                                        } catch (e: AiPausedException) {
                                            pausedByUser.set(true)
                                            return@launch
                                        } catch (e: MissingKeyException) {
                                            throw e
                                        } catch (e: PlannerException) {
                                            skipNotes.add("《${prep.chapter.title}》总结未生成（${e.message ?: "内容不足"}）")
                                            val done = doneCount.incrementAndGet()
                                            progressLock.withLock { onProgress(done, chapters.size, prep.chapter.title) }
                                        } catch (e: Exception) {
                                            val info = ChapterInterrupt(
                                                orderByChapterId[prep.chapter.id] ?: (task.order + bi),
                                                prep.chapter.title,
                                                "总结时出错：${e.message ?: "未知错误"}。已完成部分已保存",
                                            )
                                            interrupt.updateAndGet { cur ->
                                                if (cur == null || info.order < cur.order) info else cur
                                            }
                                            break
                                        }
                                    }
                                } catch (e: CancellationException) {
                                    cancelRef.compareAndSet(null, e)
                                    throw e
                                } catch (e: AiPausedException) {
                                    pausedByUser.set(true)
                                    return@launch
                                } catch (e: MissingKeyException) {
                                    throw e
                                } catch (e: Exception) {
                                    val info = ChapterInterrupt(
                                        task.order,
                                        task.firstTitle,
                                        "总结合批时出错：${e.message ?: "未知错误"}。已完成部分已保存",
                                    )
                                    interrupt.updateAndGet { cur ->
                                        if (cur == null || info.order < cur.order) info else cur
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        cancelRef.get()?.let { throw it }

        val paused = pausedByUser.get() || (aiGate.pause?.isPaused == true && doneCount.get() < chapters.size)
        val stopped = interrupt.get()
        BookSummaryOutcome(
            doneChapters = doneCount.get(),
            totalChapters = chapters.size,
            paused = paused && stopped == null,
            interruptedChapterTitle = stopped?.title,
            interruptedReason = stopped?.reason,
            skipNotes = skipNotes.toList(),
        )
    }

    private suspend fun runBatchWithRetry(
        batch: List<SummaryPlanner.PreparedSummary>,
        prevChapters: List<Pair<String, String>>,
        batchPrompt: String,
        llm: ResolvedLlm,
        aiGate: AiConcurrency,
    ): Map<Int, SummaryBundle> {
        val baseUserJson = buildSummaryBatchUserJson(batch, prevChapters)
        val allowedIds = batch.indices.toSet()
        var lastError: Exception? = null
        var lastDiag: String? = null
        var formatHint = false
        var attempt = 0
        // 网络/429 类失败按 ATTEMPTS 退避重试；0 章解析出时额外允许 1 次带纠偏语重试
        while (attempt < NETWORK_ATTEMPTS) {
            coroutineContext.ensureActive()
            aiGate.pause?.throwIfPaused()
            val userJson = if (formatHint) {
                "$baseUserJson\n\n上次输出存在格式问题（${lastDiag ?: "未能解析出章节"}）。请严格按 <章节 id=\"N\">…</章节> 与五标签格式逐章输出全部内容，且每章的 <自测> 等五个子标签都必须写出完整闭合标签（如 </自测>），不可省略"
            } else {
                baseUserJson
            }
            try {
                val raw = aiGate.withSlot {
                    chatTextFn(
                        ChatRequest(
                            baseUrl = llm.baseUrl,
                            apiKey = llm.apiKey,
                            model = llm.model,
                            source = "章末总结",
                            temperature = 0.4,
                            reasoningEffort = llm.reasoningEffort.takeIf { it.isNotBlank() },
                            profileId = llm.profileId,
                            profileName = llm.profileName,
                            rpmLimit = llm.rpmLimit,
                            inputPricePerMillion = llm.inputPricePerMillion,
                            outputPricePerMillion = llm.outputPricePerMillion,
                            shouldAbortRetry = { aiGate.isStopping },
                            maxTokens = AiBudgets.summaryBatchTokens(batch.size),
                            messages = listOf(
                                AiMessage("system", batchPrompt),
                                AiMessage("user", userJson),
                            ),
                        ),
                    ) { }
                }
                val (parsed, diag) = SummaryBatchParser.parseWithDiagnostics(raw, allowedIds)
                if (parsed.isNotEmpty()) return parsed
                DiagLog.w(TAG, "总结合批第 ${attempt + 1} 次解析 0 章：$diag")
                lastDiag = diag
                lastError = BatchFormatEmptyException("总结合批输出没有任何可解析的章节（$diag）")
                if (!formatHint) {
                    formatHint = true
                    attempt++
                    continue
                }
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: AiPausedException) {
                throw e
            } catch (e: AiException) {
                if (!e.retryable) throw e
                lastError = e
            } catch (e: Exception) {
                lastError = e
            }
            if (attempt < NETWORK_ATTEMPTS - 1) {
                plannerBackoff(lastError, attempt, aiGate.breaker, aiGate.pause)
            }
            attempt++
        }
        throw lastError ?: PlannerException("总结合批失败")
    }

    companion object {
        const val PROMPT_SUMMARY_BATCH = "summary_pack_batch"
        private const val NETWORK_ATTEMPTS = 3
        private const val TAG = "SummaryBatch"
    }
}
