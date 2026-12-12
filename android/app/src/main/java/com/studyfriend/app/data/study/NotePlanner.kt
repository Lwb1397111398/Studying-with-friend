package com.studyfriend.app.data.study

import android.content.Context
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
import com.studyfriend.app.data.db.ParaMemoEntity
import com.studyfriend.app.data.db.ParaNoteEntity
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.StudyDatabase
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

/** 讲解批量结果（与 RoughReadOutcome 同构；无归并维度，generated=本次新生成条数） */
class NoteOutcome(
    val doneUnits: Int,
    val totalUnits: Int,
    val generated: Int,
    val interruptedAtUnit: Int? = null,
    val interruptedReason: String? = null,
    val paused: Boolean = false,
)

/**
 * 段落讲解批量流水线（计划 M4b §2.4；v2 输出改标签文本）：枚举 → 孤儿清理 → 缓存判定 →
 * 分批 chat 文本流（单元级重试、401/403/404 直断）→ 标签解析 → 先删后插（同 paraIds 唯一）→
 * 即时落库断点。
 *
 * 批次化（2026-12-12 请求合并，`docs/plans/2026-12-12-请求合并批次化`）：一次请求打包
 * 1~8 个讲解单元（设置页「讲解批大小」，默认 3），一个请求里模型按 `<单元 id="N">` 逐单元
 * 输出六标签；解析出来几个就落几个，缺的单元退回单单元路径补跑。批大小 1 时与批次化之前
 * 逐字节相同（老 prompt、老解析）。
 *
 * 批次级 N 路限流并发（N = 设置页「AI 最大并发」，1 = 全串联；批次互不依赖：独立落库、
 * 独立断点，串行是纯吞吐损失）；任一单元失败即停发新批次，在途批次跑完正常落库。
 * 并发数由 [AiConcurrency] 共享许可兜底：全书分析把同一个许可池传下来，章级并行与批次级
 * 并行合计不超上限。全部 IO 在 Dispatchers.IO。
 */
class NotePlanner(
    private val db: StudyDatabase,
    private val context: Context,
    private val settings: SettingsRepository,
    private val chatTextFn: ChatTextFn,
    /** 共享并发闸：null = 本次运行单独按设置建一个（单章讲解/一章到底路径） */
    private val gate: AiConcurrency? = null,
) {

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun run(
        chapterId: Long,
        force: Boolean = false,
        onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
    ): NoteOutcome = withContext(Dispatchers.IO) {
        val chapter = db.chapterDao().byIdOnce(chapterId)
            ?: throw PlannerException("章节不存在")
        // 讲解角色档案（2026-11-15 多模型轮）：未指派跟随主力档案；null = 档案没 Key / 没档案
        val llm = settings.resolveLlm(LlmRole.NOTE)
            ?: throw MissingKeyException("API Key 已失效或未保存，请先到设置页填写")
        val aiGate = gate ?: AiConcurrency(settings.aiMaxConcurrency())
        val detail = settings.detailLevel()
        val bookSubject = db.studyLoopDao().bookSubject(chapter.bookId) ?: DbValues.SUBJECT_LAW
        val batchSize = settings.aiNoteBatch()
            .coerceIn(AiBudgets.NOTE_BATCH_MIN, AiBudgets.NOTE_BATCH_MAX)
        val systemPrompt = PromptLoader.load(context, PROMPT_NOTE, bookSubject) + detailSuffix(detail)
        val batchPrompt = if (batchSize > 1) {
            systemPrompt + "\n\n" + PromptLoader.load(context, PROMPT_NOTE_BATCH)
        } else {
            systemPrompt
        }

        val (totalUnits, cachedDone, pending) = collectPendingForChapter(
            chapter, detail, bookSubject, llm.model, force, startOrdinal = 1,
        )
        if (totalUnits == 0) return@withContext NoteOutcome(0, 0, 0)
        if (cachedDone > 0) onProgress(cachedDone, totalUnits)
        if (pending.isEmpty()) return@withContext NoteOutcome(totalUnits, totalUnits, 0)

        runPendingPool(
            pending = pending,
            totalUnits = totalUnits,
            initialDone = cachedDone,
            systemPrompt = systemPrompt,
            batchPrompt = batchPrompt,
            llm = llm,
            detail = detail,
            batchSize = batchSize,
            aiGate = aiGate,
        ) { d, t, _ -> onProgress(d, t) }
    }

    /**
     * 全书跨章拼批讲解：把多章尚未命中缓存的讲解单元拉平按序切批，
     * 消除单章末尾只剩 1~2 个单元时的批次浪费；每张卡仍独立带所属章上下文并落回所属章。
     */
    suspend fun runBook(
        bookId: Long,
        chapters: List<ChapterEntity>,
        force: Boolean = false,
        onProgress: suspend (done: Int, total: Int, currentTitle: String) -> Unit = { _, _, _ -> },
    ): NoteOutcome = withContext(Dispatchers.IO) {
        if (chapters.isEmpty()) return@withContext NoteOutcome(0, 0, 0)
        val llm = settings.resolveLlm(LlmRole.NOTE)
            ?: throw MissingKeyException("API Key 已失效或未保存，请先到设置页填写")
        val aiGate = gate ?: AiConcurrency(settings.aiMaxConcurrency())
        val detail = settings.detailLevel()
        val bookSubject = db.studyLoopDao().bookSubject(bookId) ?: DbValues.SUBJECT_LAW
        val batchSize = settings.aiNoteBatch()
            .coerceIn(AiBudgets.NOTE_BATCH_MIN, AiBudgets.NOTE_BATCH_MAX)
        val systemPrompt = PromptLoader.load(context, PROMPT_NOTE, bookSubject) + detailSuffix(detail)
        val batchPrompt = if (batchSize > 1) {
            systemPrompt + "\n\n" + PromptLoader.load(context, PROMPT_NOTE_BATCH)
        } else {
            systemPrompt
        }

        var totalUnits = 0
        var cachedDone = 0
        val allPending = ArrayList<PendingWork>()
        for (ch in chapters) {
            val (chTotal, chCached, chPending) = collectPendingForChapter(
                ch, detail, bookSubject, llm.model, force, startOrdinal = totalUnits + 1,
            )
            totalUnits += chTotal
            cachedDone += chCached
            allPending.addAll(chPending)
        }
        if (totalUnits == 0) return@withContext NoteOutcome(0, 0, 0)
        if (cachedDone > 0) {
            onProgress(cachedDone, totalUnits, allPending.firstOrNull()?.chapter?.title ?: chapters.first().title)
        }
        if (allPending.isEmpty()) return@withContext NoteOutcome(totalUnits, totalUnits, 0)

        runPendingPool(
            pending = allPending,
            totalUnits = totalUnits,
            initialDone = cachedDone,
            systemPrompt = systemPrompt,
            batchPrompt = batchPrompt,
            llm = llm,
            detail = detail,
            batchSize = batchSize,
            aiGate = aiGate,
            onProgress = onProgress,
        )
    }

    private suspend fun collectPendingForChapter(
        chapter: ChapterEntity,
        detail: String,
        bookSubject: String,
        modelName: String,
        force: Boolean,
        startOrdinal: Int,
    ): Triple<Int, Int, List<PendingWork>> {
        val paragraphs = db.paragraphDao().byChapter(chapter.id)
        val memos = db.paraMemoDao().byChapterOnce(chapter.id)
        val units = enumerateUnits(paragraphs)

        // 孤儿清理在空单元早退之前：force 粗读全变 SKIP 时旧 note 行也会残留
        val unitParaIds = units.map { ParaIdsCodec.encode(it.members.map { m -> m.id }) }.toSet()
        for (note in db.paraNoteDao().byChapterOnce(chapter.id)) {
            if (note.paraIds !in unitParaIds) db.paraNoteDao().deleteById(note.id)
        }
        if (units.isEmpty()) return Triple(0, 0, emptyList())

        val notesByParaIds = db.paraNoteDao().byChapterOnce(chapter.id).associateBy { it.paraIds }
        val pending = ArrayList<PendingWork>(units.size)
        var cached = 0
        for ((i, unit) in units.withIndex()) {
            val paraIds = ParaIdsCodec.encode(unit.members.map { it.id })
            val existing = notesByParaIds[paraIds]
            val unitMemos = memos.filter { m -> unit.members.any { it.id == m.paraId } }
            val unitNoteVer = unitMemoVersion(detail, bookSubject, unitMemos)
            if (!force && existing != null &&
                existing.promptVersion == unitNoteVer &&
                existing.model == modelName &&
                existing.friendly.isNotBlank()
            ) {
                cached++
                continue
            }
            val pu = PendingUnit(unit, paraIds, unitMemos, unitNoteVer, i + 1)
            pending.add(PendingWork(chapter, paragraphs, pu, startOrdinal + i))
        }
        return Triple(units.size, cached, pending)
    }

    private suspend fun runPendingPool(
        pending: List<PendingWork>,
        totalUnits: Int,
        initialDone: Int,
        systemPrompt: String,
        batchPrompt: String,
        llm: ResolvedLlm,
        detail: String,
        batchSize: Int,
        aiGate: AiConcurrency,
        onProgress: suspend (done: Int, total: Int, currentTitle: String) -> Unit,
    ): NoteOutcome {
        val doneCount = AtomicInteger(initialDone)
        val generatedCount = AtomicInteger(0)
        val interrupt = AtomicReference<UnitInterrupt?>(null)
        val pausedByUser = AtomicBoolean(false)
        val cancelRef = AtomicReference<CancellationException?>(null)
        val progressLock = Mutex()
        val batches = batchBy(pending, batchSize) { w -> w.unit.texts.sumOf { it.length } }
        val nextBatch = AtomicInteger(0)

        coroutineScope {
            repeat(minOf(aiGate.max, batches.size)) {
                launch {
                    // 熔断/暂停后不再领新批：在途批次正常接收并落库
                    while (interrupt.get() == null && !aiGate.isStopping) {
                        val bi = nextBatch.getAndIncrement()
                        if (bi >= batches.size) return@launch
                        coroutineContext.ensureActive()
                        val batch = batches[bi]
                        try {
                            if (batch.size == 1) {
                                val w = batch[0]
                                val plan = runUnitWithRetry(
                                    w.unit, w.chapter, w.paragraphs, systemPrompt, llm, detail, aiGate,
                                )
                                saveNote(w.unit, plan, w.chapter.id, llm.model)
                                generatedCount.incrementAndGet()
                                val doneNow = doneCount.incrementAndGet()
                                progressLock.withLock { onProgress(doneNow, totalUnits, w.chapter.title) }
                            } else {
                                val pausedMidBatch = runBatch(
                                    batch, systemPrompt, batchPrompt, llm, detail, aiGate,
                                ) { w, plan ->
                                    saveNote(w.unit, plan, w.chapter.id, llm.model)
                                    generatedCount.incrementAndGet()
                                    val doneNow = doneCount.incrementAndGet()
                                    progressLock.withLock { onProgress(doneNow, totalUnits, w.chapter.title) }
                                }
                                if (pausedMidBatch) {
                                    pausedByUser.set(true)
                                    return@launch
                                }
                            }
                        } catch (e: CancellationException) {
                            cancelRef.compareAndSet(null, e)
                            throw e
                        } catch (e: AiPausedException) {
                            pausedByUser.set(true)
                            return@launch
                        } catch (e: Exception) {
                            val at = (e as? NoteUnitException)?.ordinal ?: batch.first().globalOrdinal
                            val info = UnitInterrupt(
                                at,
                                e.message ?: (e::class.simpleName ?: "未知错误"),
                            )
                            interrupt.updateAndGet { cur ->
                                if (cur == null || info.atUnit < cur.atUnit) info else cur
                            }
                        }
                    }
                }
            }
        }
        cancelRef.get()?.let { throw it }
        val stopped = interrupt.get()
        val paused = (pausedByUser.get() || (aiGate.pause?.isPaused == true && doneCount.get() < totalUnits)) &&
            stopped == null
        return NoteOutcome(
            doneUnits = doneCount.get(),
            totalUnits = totalUnits,
            generated = generatedCount.get(),
            interruptedAtUnit = stopped?.atUnit,
            interruptedReason = stopped?.reason,
            paused = paused,
        )
    }

    // ---------- 单元与批次 ----------

    private class PendingWork(
        val chapter: ChapterEntity,
        val paragraphs: List<ParagraphEntity>,
        val unit: PendingUnit,
        val globalOrdinal: Int,
    )

    /** 一个待生成的讲解单元（缓存未命中）；ordinal = 章内 1-based 序号，只用于中断文案 */
    private class PendingUnit(
        val unit: ExplainUnit,
        val paraIds: String,
        val memos: List<ParaMemoEntity>,
        val noteVer: String,
        val ordinal: Int,
    ) {
        /** 进 prompt 的段落文本（每段 10000、合计 40000 封顶），批路径与单路径共用一份 */
        val texts: List<String> = unit.textsForPrompt()
    }

    /** 批量路径里"具体某个单元"失败的信号：让中断点指向真正失败的那一条，而不是批首单元 */
    private class NoteUnitException(
        val ordinal: Int,
        message: String,
        cause: Throwable? = null,
    ) : Exception(message, cause)

    /** 单单元落库：先删后插包事务（同 paraIds 唯一化，重生成不累积行；失败时旧卡保留） */
    private suspend fun saveNote(
        p: PendingUnit,
        plan: NotePlan,
        chapterId: Long,
        model: String,
    ) {
        val n0 = NoteParser.normalize(plan, p.unit.anchor.text)
        // P1-③ 引用溯源软校验：白名单外标记剔除——texts 是喂给模型的段落序列，
        // 模型可见编号 = 0..texts.size-1（textsForPrompt 截断后小于成员数），越界即幻觉出处
        val n = n0.copy(friendly = ParaRef.stripInvalid(n0.friendly) { it in 0 until p.texts.size })
        val note = ParaNoteEntity(
            chapterId = chapterId,
            paraIds = p.paraIds,
            title = n.title.take(16),
            friendly = n.friendly,
            analogy = n.analogy.ifBlank { null },
            keyPointsJson = json.encodeToString(ListSerializer(String.serializer()), n.keyPoints),
            memoryHook = n.memoryHook.ifBlank { null },
            questionsJson = json.encodeToString(ListSerializer(CheckQuestion.serializer()), n.checkQuestions),
            model = model, // 落库供缓存判定与展示（讲解档案的模型名）
            promptVersion = p.noteVer,
            createdAt = System.currentTimeMillis(),
        )
        db.withTransaction {
            db.paraNoteDao().deleteByParaIds(p.paraIds)
            db.paraNoteDao().insert(note)
        }
    }

    /**
     * 一批多个单元：一次请求 → 按 `<单元 id>` 切块解析（[NoteBatchParser]）→ 解析出来的
     * 逐单元落库（部分成功即保留）→ 若未暂停/熔断，缺的单元退回单单元路径补跑。
     * 返回 true = 因用户暂停提前收尾（已解析单元已落库，缺的单元留待继续）。
     */
    private suspend fun runBatch(
        batch: List<PendingWork>,
        systemPrompt: String,
        batchPrompt: String,
        llm: ResolvedLlm,
        detail: String,
        aiGate: AiConcurrency,
        onUnit: suspend (PendingWork, NotePlan) -> Unit,
    ): Boolean {
        val parsed = runBatchWithRetry(batch, batchPrompt, llm, detail, aiGate)
        val written = HashSet<Int>()
        for ((idx, plan) in parsed) {
            coroutineContext.ensureActive()
            val w = batch[idx]
            try {
                onUnit(w, plan)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw NoteUnitException(w.globalOrdinal, e.message ?: "第 ${w.globalOrdinal} 处讲解写入失败", e)
            }
            written.add(idx)
        }
        // 缺的单元补跑：仅在未暂停且未熔断时触发；每单元最多 1 轮
        for (i in batch.indices) {
            if (i in written) continue
            if (aiGate.isStopping) {
                if (aiGate.pause?.isPaused == true) return true
                throw AiException(aiGate.breaker.blockedNow?.message ?: "渠道已停止", httpCode = 429)
            }
            coroutineContext.ensureActive()
            val w = batch[i]
            val plan = try {
                runUnitWithRetry(w.unit, w.chapter, w.paragraphs, systemPrompt, llm, detail, aiGate)
            } catch (e: CancellationException) {
                throw e
            } catch (e: AiPausedException) {
                return true
            } catch (e: Exception) {
                throw NoteUnitException(
                    w.globalOrdinal,
                    e.message ?: "第 ${w.globalOrdinal} 处讲解补跑失败",
                    e,
                )
            }
            try {
                onUnit(w, plan)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw NoteUnitException(w.globalOrdinal, e.message ?: "第 ${w.globalOrdinal} 处讲解写入失败", e)
            }
        }
        return false
    }

    /** 批调用重试：整批一个单元都没解析出来才算失败（部分成功不重试，缺的走补跑） */
    private suspend fun runBatchWithRetry(
        batch: List<PendingWork>,
        batchPrompt: String,
        llm: ResolvedLlm,
        detail: String,
        aiGate: AiConcurrency,
    ): Map<Int, NotePlan> {
        var lastError: Exception? = null
        repeat(ATTEMPTS) { attempt ->
            try {
                // 只把「一次请求」放进许可：退避等待在许可外，失败不会占着名额
                return aiGate.withSlot {
                    runBatchOnce(batch, batchPrompt, llm, detail, aiGate)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AiPausedException) {
                throw e
            } catch (e: AiException) {
                // 401/402/403/404 与额度耗尽：重试必撞同一面墙，直接中断（kind 由 AiClient 判定）
                if (!e.retryable) throw e
                lastError = e
            } catch (e: PlannerException) {
                lastError = e
            } catch (e: Exception) {
                lastError = e
            }
            // 退避可被熔断/暂停提前唤醒：别让 10 个 lane 各等满 30/60/120 秒再撞
            if (attempt < ATTEMPTS - 1) plannerBackoff(lastError, attempt, aiGate.breaker, aiGate.pause)
        }
        throw lastError ?: PlannerException("本批讲解失败")
    }

    private suspend fun runBatchOnce(
        batch: List<PendingWork>,
        batchPrompt: String,
        llm: ResolvedLlm,
        detail: String,
        aiGate: AiConcurrency,
    ): Map<Int, NotePlan> {
        val userJson = buildBatchUserJson(batch)
        val raw = chatTextFn(
            ChatRequest(
                baseUrl = llm.baseUrl, apiKey = llm.apiKey,
                // 讲解角色档案：讲解逐段调用用量最大，可单独指派便宜快速的档案；未指派跟随主力
                model = llm.model,
                temperature = 0.5,
                // 推理型模型的思考 token 计入 max_tokens：批越大输出越长，预算按批给
                maxTokens = AiBudgets.noteBatchTokens(batch.size, detail),
                source = "段落讲解",
                reasoningEffort = llm.reasoningEffort.takeIf { it.isNotBlank() },
                profileId = llm.profileId,
                profileName = llm.profileName,
                rpmLimit = llm.rpmLimit,
                inputPricePerMillion = llm.inputPricePerMillion,
                outputPricePerMillion = llm.outputPricePerMillion,
                shouldAbortRetry = { aiGate.isStopping },
                messages = listOf(
                    AiMessage("system", batchPrompt),
                    AiMessage("user", userJson),
                ),
            ),
        ) { }
        val parsed = NoteBatchParser.parse(raw, batch.indices.toSet())
        if (parsed.isEmpty()) throw PlannerException("本批讲解输出没有任何可解析的单元")
        return parsed
    }

    /**
     * 单章批与跨章批共用 user JSON 构造：
     * - 全批同章：沿用 `{"gist":..., "terms":..., "units":[...]}`（与旧行为逐字兼容）；
     * - 跨多章：按所属章分组为 `{"chapters":[{"title":..., "gist":..., "terms":..., "units":[...]}]}`，
     *   批内 unit.id 仍按 0..batch.size-1 连续编号，[NoteBatchParser] 零改动直接解析。
     */
    private fun buildBatchUserJson(batch: List<PendingWork>): String {
        val distinctChapters = batch.map { it.chapter.id }.distinct()
        if (distinctChapters.size <= 1) {
            val chapter = batch.first().chapter
            return buildString {
                append("{\"gist\":").append(jsonEsc(chapter.gist.orEmpty()))
                append(",\"terms\":").append(
                    jsonEsc(KeyTermsCodec.decode(chapter.keyTermsJson).joinToString("、") { it.term }),
                )
                append(",\"units\":[")
                batch.forEachIndexed { i, w ->
                    if (i > 0) append(',')
                    append("{\"id\":").append(i).append(',')
                    append(unitFields(w.unit, w.paragraphs))
                    append('}')
                }
                append("]}")
            }
        }
        // 按章连续归组（保持批内全局单元顺序）
        val groups = ArrayList<Pair<ChapterEntity, MutableList<Pair<Int, PendingWork>>>>()
        for ((globalIdx, w) in batch.withIndex()) {
            val last = groups.lastOrNull()
            if (last != null && last.first.id == w.chapter.id) {
                last.second.add(globalIdx to w)
            } else {
                groups.add(w.chapter to mutableListOf(globalIdx to w))
            }
        }
        return buildString {
            append("{\"chapters\":[")
            groups.forEachIndexed { gi, (chapter, items) ->
                if (gi > 0) append(',')
                append("{\"title\":").append(jsonEsc(chapter.title))
                append(",\"gist\":").append(jsonEsc(chapter.gist.orEmpty()))
                append(",\"terms\":").append(
                    jsonEsc(KeyTermsCodec.decode(chapter.keyTermsJson).joinToString("、") { it.term }),
                )
                append(",\"units\":[")
                items.forEachIndexed { ui, (id, w) ->
                    if (ui > 0) append(',')
                    append("{\"id\":").append(id).append(',')
                    append(unitFields(w.unit, w.paragraphs))
                    append('}')
                }
                append("]}")
            }
            append("]}")
        }
    }

    /** 单单元 prompt 的字段段（不含外层大括号）：单单元路径与批路径共用同一套字段 */
    private fun unitFields(p: PendingUnit, paragraphs: List<ParagraphEntity>): String {
        val unit = p.unit
        val anchor = unit.anchor
        val prev = paragraphs.firstOrNull { it.idx == anchor.idx - 1 }
        val lastIdx = unit.members.maxOf { it.idx }
        val next = paragraphs.firstOrNull { it.idx == lastIdx + 1 }
        val why = unit.members.mapNotNull { it.why?.trim() }.filter { it.isNotEmpty() }.joinToString("；")
        // 批D学情：单元成员段命中的读者批注（≤10 条 × 60 字）——AI 讲「这一段」时知道
        // 读者在哪卡过、自己写过什么
        val unitMemos = p.memos.take(MEMO_INPUT_MAX)
        return buildString {
            append("\"why\":").append(jsonEsc(why))
            if (unitMemos.isNotEmpty()) {
                append(",\"memos\":[")
                unitMemos.forEachIndexed { i, m ->
                    if (i > 0) append(',')
                    append(jsonEsc(m.text.take(60)))
                }
                append("]")
            }
            // prev/next 只给局部衔接线索：讲解单元按顺序铺满全章，相邻单元正文本身就含
            // 这段（边界段最多被发 3 遍），800 字版整章约 1/3 输入是重复 token，压到 200 字
            append(",\"context_prev\":").append(jsonEsc(prev?.text?.take(200) ?: ""))
            append(",\"context_next\":").append(jsonEsc(next?.text?.take(200) ?: ""))
            append(",\"paragraphs\":[")
            p.texts.forEachIndexed { i, t ->
                if (i > 0) append(',')
                append("{\"id\":").append(i).append(",\"text\":").append(jsonEsc(t)).append('}')
            }
            append(']')
        }
    }

    private suspend fun runUnitWithRetry(
        p: PendingUnit,
        chapter: ChapterEntity,
        paragraphs: List<ParagraphEntity>,
        systemPrompt: String,
        llm: ResolvedLlm,
        detail: String,
        aiGate: AiConcurrency,
    ): NotePlan {
        var lastError: Exception? = null
        repeat(ATTEMPTS) { attempt ->
            try {
                // 只把「一次请求」放进许可：退避等待在许可外，失败不会占着名额
                return aiGate.withSlot {
                    runUnitOnce(p, chapter, paragraphs, systemPrompt, llm, detail, aiGate)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AiPausedException) {
                throw e
            } catch (e: AiException) {
                // 401/402/403/404 与额度耗尽：重试必撞同一面墙，直接中断（kind 由 AiClient 判定）
                if (!e.retryable) throw e
                lastError = e
            } catch (e: PlannerException) {
                lastError = e
            } catch (e: Exception) {
                lastError = e
            }
            // 退避可被熔断/暂停提前唤醒：别让 10 个 lane 各等满 30/60/120 秒再撞
            if (attempt < ATTEMPTS - 1) plannerBackoff(lastError, attempt, aiGate.breaker, aiGate.pause)
        }
        throw lastError ?: PlannerException("本单元讲解失败")
    }

    private suspend fun runUnitOnce(
        p: PendingUnit,
        chapter: ChapterEntity,
        paragraphs: List<ParagraphEntity>,
        systemPrompt: String,
        llm: ResolvedLlm,
        detail: String,
        aiGate: AiConcurrency,
    ): NotePlan {
        val userJson = buildString {
            append("{\"gist\":").append(jsonEsc(chapter.gist.orEmpty()))
            append(",\"terms\":").append(
                jsonEsc(KeyTermsCodec.decode(chapter.keyTermsJson).joinToString("、") { it.term }),
            )
            append(',').append(unitFields(p, paragraphs))
            append('}')
        }
        return NoteTaggedParser.parse(
            chatTextFn(
                ChatRequest(
                    baseUrl = llm.baseUrl, apiKey = llm.apiKey,
                    // 讲解角色档案：讲解逐段调用用量最大，可单独指派便宜快速的档案；未指派跟随主力
                    model = llm.model,
                    temperature = 0.5,
                    // 推理型模型的思考 token 计入 max_tokens：讲解卡主体长，预算须给足
                    maxTokens = AiBudgets.noteBatchTokens(1, detail),
                    source = "段落讲解",
                    reasoningEffort = llm.reasoningEffort.takeIf { it.isNotBlank() },
                    profileId = llm.profileId,
                    profileName = llm.profileName,
                    rpmLimit = llm.rpmLimit,
                    inputPricePerMillion = llm.inputPricePerMillion,
                    outputPricePerMillion = llm.outputPricePerMillion,
                    shouldAbortRetry = { aiGate.isStopping },
                    messages = listOf(
                        AiMessage("system", systemPrompt),
                        AiMessage("user", userJson),
                    ),
                ),
            ) { },
        ) ?: throw PlannerException("讲解输出缺少 <讲解> 标签")
    }

    companion object {
        const val PROMPT_NOTE = "explain_note"
        /** 批次化的输出包装说明（叠加在学科化 explain_note 之后；无学科变体，回退本文件） */
        const val PROMPT_NOTE_BATCH = "explain_note_batch"
        const val NOTE_VERSION = "explain-note-v2"
        const val ATTEMPTS = 3

        /** 批D：单个讲解单元最多带的读者批注条数（学情进输入） */
        const val MEMO_INPUT_MAX = 10

        /** 详略三档的 prompt 追加指令（标准档即原文，为空） */
        fun detailSuffix(detailLevel: String): String = when (detailLevel) {
            "简略" -> "\n\n本次讲解详略：简略。friendly 只写 150~280 字，围绕最核心的一个点讲透，类比从简；check_questions 最多 1 条。"
            "深入" -> "\n\n本次讲解详略：深入。friendly 放宽到 600~900 字，多举生活化例子，主动联系读者可能读过的相关知识；key_points 可到 6 条。"
            else -> ""
        }

        /** 档位与学科拼进版本号：法学默认保持 NOTE_VERSION，其他学科与单元级批注哈希局部隔离，不雪崩整章缓存 */
        fun noteVersion(
            detailLevel: String,
            hasLearnerContext: Boolean = false,
            subject: String = DbValues.SUBJECT_LAW,
            memoHash: String = "",
        ): String {
            val subSuffix = if (subject == DbValues.SUBJECT_LAW) "" else "-${subject.lowercase()}"
            val base = (if (detailLevel == "标准") NOTE_VERSION else "$NOTE_VERSION-$detailLevel") + subSuffix
            return when {
                memoHash.isNotBlank() -> "$base-s1-$memoHash"
                hasLearnerContext -> "$base-s1"
                else -> base
            }
        }

        internal fun unitMemoVersion(
            detailLevel: String,
            subject: String,
            unitMemos: List<ParaMemoEntity>,
        ): String {
            if (unitMemos.isEmpty()) return noteVersion(detailLevel, hasLearnerContext = false, subject = subject)
            val digest = unitMemos.sortedBy { it.id }
                .joinToString("|") { "${it.id}:${it.kind}:${it.text}" }
            val md = java.security.MessageDigest.getInstance("SHA-256")
                .digest(digest.toByteArray(Charsets.UTF_8))
            val tag = md.take(4).joinToString("") { "%02x".format(it) }
            return noteVersion(detailLevel, hasLearnerContext = true, subject = subject, memoHash = tag)
        }

        /** 是否当前版本的讲解卡（含档位后缀变体）——渲染/统计/总结输入侧过滤统一走这里 */
        fun isCurrentNote(version: String): Boolean =
            version == NOTE_VERSION || version.startsWith("$NOTE_VERSION-")

        /** 单元并发数上限见 [AiConcurrency.MAX]（设置页「AI 最大并发」）：
         *  旧版硬编码 2 路已改为跟随设置，1 = 全串联。批次化后 lane 单位是批，口径不变 */

        /** 旧口径（401/403/404）已由 [AiException.retryable] 统一收口：
         *  额度耗尽（402/429-quota）也一并不重试，逐单元/逐块直断 */
    }

    /** 并发执行的中断记录：atUnit 取最小失败序号，reason 与之绑定同一次失败 */
    private data class UnitInterrupt(val atUnit: Int, val reason: String)
}
