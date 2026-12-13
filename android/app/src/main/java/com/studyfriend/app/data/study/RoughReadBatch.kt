package com.studyfriend.app.data.study

import android.content.Context
import androidx.room.withTransaction
import com.studyfriend.app.data.LlmRole
import com.studyfriend.app.data.ResolvedLlm
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.AiBudgets
import com.studyfriend.app.data.ai.AiConcurrency
import com.studyfriend.app.data.ai.AiException
import com.studyfriend.app.data.ai.AiMessage
import com.studyfriend.app.data.ai.AiPausedException
import com.studyfriend.app.data.ai.ChatRequest
import com.studyfriend.app.data.ai.JsonSlicer
import com.studyfriend.app.data.ai.PromptLoader
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.StudyDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

/** 待合批粗读的一章（仅正文段；已计算采样字符量） */
internal data class RoughBatchChapter(
    val chapter: ChapterEntity,
    val paragraphs: List<ParagraphEntity>,
    val sampledChars: Int,
) {
    val idxs: Set<Int> get() = paragraphs.mapTo(HashSet()) { it.idx }
}

/** 批内单章粗读解析成果 */
internal data class ParsedRoughChapter(
    val plan: RoughReadPlan,
    val decisions: Map<Int, Decision>,
)

/** 全书粗读批执行总结果 */
data class BookRoughOutcome(
    val doneChapters: Int,
    val totalChapters: Int,
    val paused: Boolean = false,
    val interruptedChapterTitle: String? = null,
    val interruptedReason: String? = null,
    val skipNotes: List<String> = emptyList(),
)

/**
 * 粗读跨章切批纯函数：按章序贪心装批，**章数、段数、采样字符数**任一先触顶即切。
 * 单章超过段数/字符上限时独占一批（后续退回单章分块粗读）。
 */
internal fun batchRoughChapters(
    items: List<RoughBatchChapter>,
    maxChapters: Int,
    maxParas: Int = AiBudgets.ROUGH_BATCH_PARAS_MAX,
    maxChars: Int = AiBudgets.ROUGH_BATCH_CHARS_MAX,
): List<List<RoughBatchChapter>> {
    if (items.isEmpty()) return emptyList()
    val cap = maxChapters.coerceAtLeast(1)
    val out = ArrayList<List<RoughBatchChapter>>()
    var cur = ArrayList<RoughBatchChapter>()
    var paras = 0
    var chars = 0
    for (item in items) {
        val p = item.paragraphs.size
        val c = item.sampledChars
        if (cur.isNotEmpty() && (cur.size >= cap || paras + p > maxParas || chars + c > maxChars)) {
            out.add(cur)
            cur = ArrayList()
            paras = 0
            chars = 0
        }
        cur.add(item)
        paras += p
        chars += c
    }
    if (cur.isNotEmpty()) out.add(cur)
    return out
}

/**
 * 粗读跨章合批输出解析器：按 `<章节 id="N">…</章节>` 切块，每块剥壳解析 JSON 并跑
 * [PlanParser.parse]；部分成功即落库，缺失/损坏/缺标超 30% 的章节由调用侧单章补跑。
 */
internal object RoughReadBatchParser {

    private val json = Json { ignoreUnknownKeys = true }
    private val chapterOpen = Regex("""<\s*章节\s*id\s*=\s*["']?(\d+)["']?\s*>""")
    private val chapterClose = Regex("""</\s*章节\s*>""")

    fun parse(
        raw: String,
        allowedIdxsByChapter: Map<Int, Set<Int>>,
    ): Map<Int, ParsedRoughChapter> {
        val opens = chapterOpen.findAll(raw).toList()
        if (opens.isEmpty()) return emptyMap()
        val blocks = opens.mapIndexedNotNull { i, open ->
            val rawId = open.groupValues[1].toIntOrNull() ?: return@mapIndexedNotNull null
            val start = open.range.last + 1
            val nextStart = if (i + 1 < opens.size) opens[i + 1].range.first else raw.length
            val segment = raw.substring(start, nextStart)
            val closeMatch = chapterClose.find(segment)
            val inner = if (closeMatch != null) segment.substring(0, closeMatch.range.first) else segment
            rawId to inner
        }
        val allowedIds = allowedIdxsByChapter.keys
        val n = allowedIds.size
        val rawIds = blocks.map { it.first }.toSet()
        val shiftOneBased = n >= 2 &&
            allowedIds == (0 until n).toSet() &&
            0 !in rawIds &&
            n in rawIds &&
            rawIds.all { it in 1..n }

        val out = LinkedHashMap<Int, ParsedRoughChapter>()
        for ((rawId, inner) in blocks) {
            val id = if (shiftOneBased) rawId - 1 else rawId
            val allowedIdxs = allowedIdxsByChapter[id] ?: continue
            if (id in out) continue
            parseOne(inner, allowedIdxs)?.let { out[id] = it }
        }
        return out
    }

    private fun parseOne(inner: String, allowedIdxs: Set<Int>): ParsedRoughChapter? {
        val sliced = runCatching { JsonSlicer.slice(inner) }.getOrNull() ?: return null
        val plan = runCatching { json.decodeFromString(RoughReadPlan.serializer(), sliced) }.getOrNull()
            ?: return null
        val decisions = runCatching { PlanParser.parse(plan, allowedIdxs) }.getOrNull() ?: return null
        return ParsedRoughChapter(plan, decisions)
    }
}

/**
 * 全书粗读跨章合批规划器：
 * - 多章中等长度正文合为一次文本请求（`<章节 id="N">` 逐章输出原 JSON 规格）；
 * - 若批大小为 1、章过大（>150 段或 >30K 字）或章已有部分断点标注，自动回退既有单章 [RoughReadPlanner]；
 * - 部分成功即原子落库（readState + 段落 aiAction + 章 gist），仅对缺章走单章补跑；
 * - 响应 [AiConcurrency.isStopping]（熔断或优雅暂停）：不发新批、不补跑、保住在途成果。
 */
internal class RoughReadBatchPlanner(
    private val db: StudyDatabase,
    private val context: Context,
    private val settings: SettingsRepository,
    private val chatJsonFn: ChatJsonFn,
    private val chatTextFn: ChatTextFn,
    private val gate: AiConcurrency? = null,
) {

    private data class ChapterInterrupt(val order: Int, val title: String, val reason: String)

    private sealed class WorkTask {
        abstract val order: Int
        abstract val firstTitle: String

        class Single(override val order: Int, val chapter: ChapterEntity) : WorkTask() {
            override val firstTitle: String get() = chapter.title
        }

        class Batch(override val order: Int, val items: List<RoughBatchChapter>) : WorkTask() {
            override val firstTitle: String get() = items.first().chapter.title
        }
    }

    suspend fun runBook(
        bookId: Long,
        chapters: List<ChapterEntity>,
        onProgress: suspend (done: Int, total: Int, currentTitle: String) -> Unit = { _, _, _ -> },
    ): BookRoughOutcome = withContext(Dispatchers.IO) {
        if (chapters.isEmpty()) return@withContext BookRoughOutcome(0, 0)

        // 与单章 RoughReadPlanner 一致：无 Key 零调用失败
        val mainLlm = settings.resolveLlm(LlmRole.MAIN)
            ?: throw MissingKeyException("API Key 已失效或未保存，请先到设置页填写")
        val noteLlm = settings.resolveLlm(LlmRole.NOTE) ?: mainLlm
        val aiGate = gate ?: AiConcurrency(settings.aiMaxConcurrency())
        val roughBatchSize = settings.aiRoughBatch()
            .coerceIn(AiBudgets.ROUGH_BATCH_MIN, AiBudgets.ROUGH_BATCH_MAX)
        val bookSubject = db.studyLoopDao().bookSubject(bookId) ?: DbValues.SUBJECT_LAW
        val batchPrompt = buildBatchSystemPrompt(bookSubject)

        val doneCount = AtomicInteger(0)
        val skipNotes = java.util.Collections.synchronizedList(mutableListOf<String>())
        val singleTasks = ArrayList<WorkTask.Single>()
        val batchCandidates = ArrayList<Pair<Int, RoughBatchChapter>>()

        for ((idx, ch) in chapters.withIndex()) {
            val paras = db.paragraphDao().byChapter(ch.id).filter {
                it.role != DbValues.ROLE_TOC && it.role != DbValues.ROLE_FOOTNOTE &&
                    it.role != DbValues.ROLE_FIGURE
            }
            if (paras.isEmpty()) {
                skipNotes.add("《${ch.title}》粗读跳过（无正文内容）")
                onProgress(doneCount.incrementAndGet(), chapters.size, ch.title)
                continue
            }
            if (ch.gist != null && paras.all { it.aiAction != AiAction.NONE.name }) {
                onProgress(doneCount.incrementAndGet(), chapters.size, ch.title)
                continue
            }
            val hasPartialMark = paras.any { it.aiAction != AiAction.NONE.name }
            // 单章段落数超单块上限、已有部分断点、或批大小=1：走原单章 RoughReadPlanner（100% 兼容）
            if (roughBatchSize <= 1 || paras.size > RoughReadChunks.MAX_BLOCK_PARAS || hasPartialMark) {
                singleTasks += WorkTask.Single(idx, ch)
            } else {
                val sampledChars = paras.sumOf { RoughReadPlanner.sampleForClassify(it.text).length }
                batchCandidates += idx to RoughBatchChapter(ch, paras, sampledChars)
            }
        }

        val tasks = ArrayList<WorkTask>()
        tasks.addAll(singleTasks)
        val grouped = batchRoughChapters(batchCandidates.map { it.second }, roughBatchSize)
        val orderByChapterId = batchCandidates.associate { (order, item) -> item.chapter.id to order }
        for (group in grouped) {
            val order = group.minOf { orderByChapterId.getValue(it.chapter.id) }
            if (group.size == 1 && RoughReadChunks.split(group[0].paragraphs).size == 1) {
                // 单章单块归回原单章 JSON 路径，节省包裹提示词并完全兼容旧口径
                tasks += WorkTask.Single(order, group[0].chapter)
            } else {
                tasks += WorkTask.Batch(order, group)
            }
        }
        tasks.sortBy { it.order }

        if (tasks.isEmpty()) {
            return@withContext BookRoughOutcome(doneCount.get(), chapters.size, skipNotes = skipNotes.toList())
        }

        val singlePlanner = RoughReadPlanner(db, context, settings, chatJsonFn, aiGate)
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
                                try {
                                    val outcome = singlePlanner.run(task.chapter.id)
                                    if (outcome.paused) {
                                        pausedByUser.set(true)
                                        return@launch
                                    }
                                    if (outcome.interruptedAtBlock != null) {
                                        val info = ChapterInterrupt(
                                            task.order,
                                            task.chapter.title,
                                            "粗读中断：${outcome.interruptedReason ?: "未知原因"}。已完成部分已保存，重新运行会自动续跑",
                                        )
                                        interrupt.updateAndGet { cur ->
                                            if (cur == null || info.order < cur.order) info else cur
                                        }
                                    } else {
                                        val done = doneCount.incrementAndGet()
                                        progressLock.withLock { onProgress(done, chapters.size, task.chapter.title) }
                                    }
                                } catch (e: CancellationException) {
                                    cancelRef.compareAndSet(null, e)
                                    throw e
                                } catch (e: AiPausedException) {
                                    pausedByUser.set(true)
                                    return@launch
                                } catch (e: MissingKeyException) {
                                    throw e
                                } catch (e: PlannerException) {
                                    skipNotes.add("《${task.chapter.title}》粗读未完成（${e.message ?: "内容不足"}）")
                                    val done = doneCount.incrementAndGet()
                                    progressLock.withLock { onProgress(done, chapters.size, task.chapter.title) }
                                } catch (e: Exception) {
                                    val info = ChapterInterrupt(
                                        task.order,
                                        task.chapter.title,
                                        "粗读时出错：${e.message ?: "未知错误"}。已完成部分已保存",
                                    )
                                    interrupt.updateAndGet { cur ->
                                        if (cur == null || info.order < cur.order) info else cur
                                    }
                                }
                            }

                            is WorkTask.Batch -> {
                                try {
                                    val parsed = runBatchWithRetry(task.items, batchPrompt, noteLlm, aiGate)
                                    val savedIds = HashSet<Long>()
                                    for ((bi, item) in task.items.withIndex()) {
                                        val chapterResult = parsed[bi] ?: continue
                                        persistBatchChapter(item, chapterResult)
                                        savedIds += item.chapter.id
                                        val done = doneCount.incrementAndGet()
                                        progressLock.withLock { onProgress(done, chapters.size, item.chapter.title) }
                                    }
                                    // 批内缺失章：仅在未暂停且未熔断时单章补跑
                                    for ((bi, item) in task.items.withIndex()) {
                                        if (item.chapter.id in savedIds) continue
                                        if (aiGate.isStopping) {
                                            if (aiGate.pause?.isPaused == true) pausedByUser.set(true)
                                            break
                                        }
                                        if (interrupt.get() != null) break
                                        coroutineContext.ensureActive()
                                        val back = singlePlanner.run(item.chapter.id)
                                        if (back.paused) {
                                            pausedByUser.set(true)
                                            return@launch
                                        }
                                        if (back.interruptedAtBlock != null) {
                                            val info = ChapterInterrupt(
                                                orderByChapterId[item.chapter.id] ?: (task.order + bi),
                                                item.chapter.title,
                                                "粗读中断：${back.interruptedReason ?: "未知原因"}。已完成部分已保存，重新运行会自动续跑",
                                            )
                                            interrupt.updateAndGet { cur ->
                                                if (cur == null || info.order < cur.order) info else cur
                                            }
                                            break
                                        } else {
                                            val done = doneCount.incrementAndGet()
                                            progressLock.withLock { onProgress(done, chapters.size, item.chapter.title) }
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
                                        "粗读合批时出错：${e.message ?: "未知错误"}。已完成部分已保存",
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
        BookRoughOutcome(
            doneChapters = doneCount.get(),
            totalChapters = chapters.size,
            paused = paused && stopped == null,
            interruptedChapterTitle = stopped?.title,
            interruptedReason = stopped?.reason,
            skipNotes = skipNotes.toList(),
        )
    }

    private fun buildBatchSystemPrompt(bookSubject: String): String {
        val base = PromptLoader.load(context, RoughReadPlanner.PROMPT_ROUGH, bookSubject)
            .replace("{block_pos}", "1")
            .replace("{block_total}", "1")
            .replace("{unit_budget}", "见输入中每章各自的 unit_budget")
            .replace("{chapter_title}", "多章合批（见输入）")
        return base + "\n\n" + PromptLoader.load(context, PROMPT_ROUGH_BATCH)
    }

    private suspend fun runBatchWithRetry(
        items: List<RoughBatchChapter>,
        systemPrompt: String,
        llm: ResolvedLlm,
        aiGate: AiConcurrency,
    ): Map<Int, ParsedRoughChapter> {
        var lastError: Exception? = null
        repeat(RoughReadPlanner.ATTEMPTS) { attempt ->
            try {
                return aiGate.withSlot {
                    runBatchOnce(items, systemPrompt, llm, aiGate)
                }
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
            if (attempt < RoughReadPlanner.ATTEMPTS - 1) {
                plannerBackoff(lastError, attempt, aiGate.breaker, aiGate.pause)
            }
        }
        throw lastError ?: PlannerException("粗读合批执行失败")
    }

    private suspend fun runBatchOnce(
        items: List<RoughBatchChapter>,
        systemPrompt: String,
        llm: ResolvedLlm,
        aiGate: AiConcurrency,
    ): Map<Int, ParsedRoughChapter> {
        val totalParas = items.sumOf { it.paragraphs.size }
        val userJson = buildBatchUserJson(items)
        val req = ChatRequest(
            baseUrl = llm.baseUrl,
            apiKey = llm.apiKey,
            model = llm.model,
            source = "粗读",
            temperature = 0.2,
            reasoningEffort = llm.reasoningEffort.takeIf { it.isNotBlank() },
            profileId = llm.profileId,
            profileName = llm.profileName,
            rpmLimit = llm.rpmLimit,
            inputPricePerMillion = llm.inputPricePerMillion,
            outputPricePerMillion = llm.outputPricePerMillion,
            shouldAbortRetry = { aiGate.isStopping },
            maxTokens = AiBudgets.roughBatchTokens(totalParas, items.size),
            messages = listOf(
                AiMessage("system", systemPrompt),
                AiMessage("user", userJson),
            ),
        )
        val raw = chatTextFn(req) { }
        val allowedIdxsByChapter = items.indices.associateWith { items[it].idxs }
        val parsed = RoughReadBatchParser.parse(raw, allowedIdxsByChapter)
        if (parsed.isEmpty()) throw PlannerException("粗读合批输出没有任何可解析的章节")
        return parsed
    }

    private fun buildBatchUserJson(items: List<RoughBatchChapter>): String = buildString {
        append("{\"chapters\":[")
        items.forEachIndexed { ci, item ->
            if (ci > 0) append(',')
            val chChars = item.paragraphs.sumOf { it.text.length }.coerceAtLeast(1)
            val budget = PlanParser.unitBudget(chChars, chChars, 1)
            append("{\"id\":").append(ci)
            append(",\"title\":").append(jsonEsc(item.chapter.title))
            append(",\"unit_budget\":").append(budget)
            append(",\"paragraphs\":[")
            item.paragraphs.forEachIndexed { pi, p ->
                if (pi > 0) append(',')
                append("{\"id\":").append(p.idx)
                append(",\"text\":").append(jsonEsc(RoughReadPlanner.sampleForClassify(p.text)))
                append('}')
            }
            append("]}")
        }
        append("]}")
    }

    private suspend fun persistBatchChapter(
        item: RoughBatchChapter,
        parsed: ParsedRoughChapter,
    ) {
        val gist = parsed.plan.gist.take(200)
        val terms = parsed.plan.keyTerms.take(10)
            .map { KeyTermsCodec.TermPlain(it.term.take(30), it.plain.take(60)) }
        db.withTransaction {
            if (item.chapter.readState != "DONE") {
                db.chapterDao().updateReadState(item.chapter.id, "READING")
            }
            RoughReadPlanner.applyDecisions(db, item.paragraphs, parsed.decisions)
            db.chapterDao().updateAiGist(item.chapter.id, gist, KeyTermsCodec.encode(terms))
        }
    }

    companion object {
        const val PROMPT_ROUGH_BATCH = "rough_read_batch"
    }
}
