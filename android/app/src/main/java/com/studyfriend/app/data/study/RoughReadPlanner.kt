package com.studyfriend.app.data.study

import android.content.Context
import com.studyfriend.app.data.LlmRole
import com.studyfriend.app.data.ResolvedLlm
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.AiBudgets
import com.studyfriend.app.data.ai.AiClient
import com.studyfriend.app.data.ai.AiConcurrency
import com.studyfriend.app.data.ai.AiException
import com.studyfriend.app.data.ai.AiMessage
import com.studyfriend.app.data.ai.AiPausedException
import com.studyfriend.app.data.ai.ChatRequest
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
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

/** M4a 注入点：生产引用 AiClient.chatJson，测试传假实现（计划 M4a §4 可测性决策）。
 *  泛型方法不能用 fun interface（Kotlin 禁止），故为普通接口，用 invoke 运算符约定保持调用简洁。 */
interface ChatJsonFn {
    suspend operator fun <T> invoke(
        req: ChatRequest,
        deserializer: DeserializationStrategy<T>,
        onDelta: (String) -> Unit,
    ): T
}

/** 生产适配器：Runner 默认走真实 AiClient；测试注入假实现 */
object AiClientChatJsonFn : ChatJsonFn {
    override suspend fun <T> invoke(
        req: ChatRequest,
        deserializer: DeserializationStrategy<T>,
        onDelta: (String) -> Unit,
    ): T = AiClient.chatJson(req, deserializer, onDelta = onDelta)
}

/** user JSON 字符串字面量转义（粗读/讲解/总结共用）：**含首尾引号**——调用点直接 append 值；
 *  注意 M4b 质检 P2-3 合并时曾误用无引号版本，产生 `"text":正文` 非法 JSON，M5 输入测试抓出后统一 */
internal fun jsonEsc(s: String): String = buildString {
    append('"')
    for (c in s) {
        when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
    }
    append('"')
}

/** 一次粗读的结果（中断是状态不是异常；取消走 CancellationException 向上抛） */
data class RoughReadOutcome(
    val interruptedAtBlock: Int?, // null = 全部块完成；否则 = 失败块的 1-based 序号
    val interruptedReason: String?, // 中断原因（可直接展示的中文）
    val doneBlocks: Int,
    val totalBlocks: Int,
    val mergeDegraded: Boolean, // 归并失败，写了降级值
    val mergeKeptOld: Boolean,  // 归并失败且非 force 且旧 gist 非空，保留旧值
    val unitCount: Int,         // 全章讲解单元数（explain 段 + group 组），>10 UI 提示
    val paused: Boolean = false,
)

/** 章级 key_terms 的 JSON 编解码（keyTermsJson 列，形如 [{"term","plain"}]） */
object KeyTermsCodec {
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    data class TermPlain(val term: String, val plain: String)

    private val serializer = ListSerializer(TermPlain.serializer())

    fun encode(terms: List<TermPlain>): String = json.encodeToString(serializer, terms)

    fun decode(raw: String?): List<TermPlain> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString(serializer, raw) }.getOrDefault(emptyList())
    }
}

/**
 * 粗读流水线（计划 M4a §2）：分块 → 逐块 chatJson（块级重试、401/403/404 直断）→
 * PlanParser 容错 → 块完成即落库（断点）→ 归并（失败降级，但非 force 且旧值存在绝不覆盖）。
 *
 * 块级 N 路并发（N = 设置页「AI 最大并发」，1 = 全串联）：块之间段落集合互不重叠、各自
 * 独立落库，串行是纯吞吐损失。任一块失败即停发新块、在途块跑完正常落库，中断点取最小
 * 失败块序号（与串行口径一致）。归并必须等全部块完成，所以永远是最后一步。
 * 全部 IO 在 Dispatchers.IO。
 */
class RoughReadPlanner(
    private val db: StudyDatabase,
    private val context: Context,
    private val settings: SettingsRepository,
    private val chatJsonFn: ChatJsonFn,
    /** 共享并发闸：null = 本次运行单独按设置建一个（单章粗读/一章到底路径） */
    private val gate: AiConcurrency? = null,
) {

    suspend fun run(
        chapterId: Long,
        force: Boolean = false,
        mergeOnly: Boolean = false,
        onProgress: suspend (done: Int, total: Int, skipped: Int) -> Unit = { _, _, _ -> },
    ): RoughReadOutcome = withContext(Dispatchers.IO) {
        val chapter = db.chapterDao().byIdOnce(chapterId)
            ?: throw PlannerException("章节不存在")
        // OPT-C C4：TOC 段不进粗读全链路（分块/标注/归并/计数都不含目录条目）
        // OPT-E：脚注段同样跳过（页面引注不属于章节正文）
        // KIT：图描述行跳过（〔图：…〕是给读者翻图的提示，不是正文）
        val paragraphs = db.paragraphDao().byChapter(chapterId).filter {
            it.role != DbValues.ROLE_TOC && it.role != DbValues.ROLE_FOOTNOTE &&
                it.role != DbValues.ROLE_FIGURE
        }
        if (paragraphs.isEmpty()) throw PlannerException("本章是目录或无正文内容，无需粗读")

        // 双角色（2026-11-15 多模型轮）：逐块批注=讲解角色档案（高频）；章级归并=主力档案（质量）
        val mainLlm = settings.resolveLlm(LlmRole.MAIN)
            ?: throw MissingKeyException("API Key 已失效或未保存，请先到设置页填写")
        val noteLlm = settings.resolveLlm(LlmRole.NOTE) ?: mainLlm
        // 并发闸：全书分析由外层传入共享池；单章路径按设置现建（默认 3，1 = 全串联）
        val aiGate = gate ?: AiConcurrency(settings.aiMaxConcurrency())
        val bookSubject = db.studyLoopDao().bookSubject(chapter.bookId) ?: DbValues.SUBJECT_LAW
        val systemPrompt = PromptLoader.load(context, PROMPT_ROUGH, bookSubject)
        val blocks = RoughReadChunks.split(paragraphs)
        val chapterChars = paragraphs.sumOf { it.text.length }.coerceAtLeast(1)

        // 空转保护（计划 §2.5）：全块已标且已有 gist 且非 force → 直接返回，零 API 调用
        if (!force && !mergeOnly && chapter.gist != null &&
            paragraphs.all { it.aiAction != AiAction.NONE.name }
        ) {
            return@withContext RoughReadOutcome(
                interruptedAtBlock = null,
                interruptedReason = null,
                doneBlocks = blocks.size,
                totalBlocks = blocks.size,
                mergeDegraded = false,
                mergeKeptOld = false,
                unitCount = countUnits(paragraphs),
            )
        }

        val blockGists = arrayOfNulls<String>(blocks.size)
        val blockTerms = Array(blocks.size) { emptyList<KeyTermsCodec.TermPlain>() }
        // 计数与中断点走原子变量：块级多 lane 并发写（与 NotePlanner 的单元池同构）
        val doneCount = AtomicInteger(0)
        val skippedCount = AtomicInteger(0) // 续跑跳过的已完成块数（断点续跑证据，UI 显示「续跑」用）
        val interrupt = AtomicReference<BlockInterrupt?>(null)
        val pausedByUser = java.util.concurrent.atomic.AtomicBoolean(false)
        val nextIdx = AtomicInteger(0)
        // 子协程里抛出的 CancellationException 不会自己冒泡（coroutineScope 视之为该子协程的
        // 自身取消）——手工接住再转抛，保持「取消一路传到 Runner」的旧语义
        val cancelRef = AtomicReference<CancellationException?>(null)
        // 进度回调串行化：多 lane 同时上报时回调进到 UI 的顺序稳定、收集端不用自己加锁
        val progressLock = Mutex()

        var markedReading = false
        if (!mergeOnly) {
            if (chapter.readState != "DONE") {
                db.chapterDao().updateReadState(chapterId, "READING")
                markedReading = true
            }
            // 共享游标 worker 池：谁空谁领下一块，块数少于并发数时不会空转
            try {
                coroutineScope {
                    repeat(minOf(aiGate.max, blocks.size)) {
                        launch {
                            // 熔断/暂停后不再领新块：整批立刻停，在途块跑完正常落库
                            while (interrupt.get() == null && !aiGate.isStopping) {
                                val bi = nextIdx.getAndIncrement()
                                if (bi >= blocks.size) return@launch
                                coroutineContext.ensureActive()
                                val block = blocks[bi]
                                // 断点续跑：全块已标注且非 force → 零调用跳过
                                if (!force && block.paragraphs.all { it.aiAction != AiAction.NONE.name }) {
                                    skippedCount.incrementAndGet()
                                    val doneNow = doneCount.incrementAndGet()
                                    progressLock.withLock { onProgress(doneNow, blocks.size, skippedCount.get()) }
                                    continue
                                }
                                try {
                                    val outcome = runBlockWithRetry(
                                        block, bi, systemPrompt, blocks.size, chapterChars, noteLlm, aiGate,
                                    )
                                    coroutineContext.ensureActive() // 重试间隙取消：立即退出，已完成块保留
                                    applyDecisions(db, block.paragraphs, outcome.decisions)
                                    blockGists[bi] = outcome.plan.gist.take(200)
                                    blockTerms[bi] = outcome.plan.keyTerms.take(10)
                                        .map { KeyTermsCodec.TermPlain(it.term.take(30), it.plain.take(60)) }
                                    val doneNow = doneCount.incrementAndGet()
                                    progressLock.withLock { onProgress(doneNow, blocks.size, skippedCount.get()) }
                                } catch (e: CancellationException) {
                                    cancelRef.compareAndSet(null, e)
                                    throw e
                                } catch (e: AiPausedException) {
                                    pausedByUser.set(true)
                                    return@launch
                                } catch (e: Exception) {
                                    // 中断点取最小失败块序号（多 lane 并发下与串行「中断于第 N 块」对齐）；
                                    // 设上之后其他 lane 不再领新块，在途块跑完正常落库
                                    val info = BlockInterrupt(
                                        bi + 1,
                                        e.message ?: (e::class.simpleName ?: "未知错误"),
                                    )
                                    interrupt.updateAndGet { cur ->
                                        if (cur == null || info.atBlock < cur.atBlock) info else cur
                                    }
                                }
                            }
                        }
                    }
                }
                // 子协程吞下的取消在这里补抛（真取消时上面 coroutineScope 已抛，到不了这行）
                cancelRef.get()?.let { throw it }
            } catch (e: CancellationException) {
                // 取消且零成果：回滚「在读」，不留卡死态（实景轮 2026-11-21；有成果保留进度语义）
                rollbackReadingIfNoProgress(chapter, doneCount.get(), markedReading)
                throw e
            }
            if (aiGate.pause?.isPaused == true && doneCount.get() < blocks.size) {
                pausedByUser.set(true)
            }
            // 中断/暂停且零成果（0 块完成、无 gist）：回滚「在读」→ 未读
            if ((interrupt.get() != null || pausedByUser.get()) && markedReading && doneCount.get() == 0 && chapter.gist == null) {
                db.chapterDao().updateReadState(chapterId, DbValues.READ_NOT)
            }
        } else {
            doneCount.set(blocks.size)
            onProgress(doneCount.get(), blocks.size, skippedCount.get())
        }
        val done = doneCount.get()
        val interruptedAt = interrupt.get()?.atBlock
        val interruptedReason = interrupt.get()?.reason
        val paused = pausedByUser.get() || (aiGate.pause?.isPaused == true && done < blocks.size)

        var degraded = false
        var keptOld = false
        if (interruptedAt == null && !paused) {
            if (blocks.size == 1 && blockGists[0] != null) {
                // 单块章且块已跑（计划 §2.4）：直接用该块 gist/key_terms，不发归并调用
                saveOverview(chapter, blockGists[0]!!, blockTerms[0])
            } else if (aiGate.pause?.isPaused == true) {
                pausedByUser.set(true)
            } else {
                // 多块归并；或单块 mergeOnly（blockGists 空，走库标注重建要点后归并）
                val merge = mergeOverview(chapter, blocks, blockGists, blockTerms, mainLlm, keepOldIfFail = !force, aiGate = aiGate, bookSubject = bookSubject)
                if (merge.paused) {
                    pausedByUser.set(true)
                } else {
                    degraded = merge.degraded
                    keptOld = merge.keptOld
                }
            }
        }

        RoughReadOutcome(
            interruptedAtBlock = interruptedAt,
            interruptedReason = interruptedReason,
            doneBlocks = done,
            totalBlocks = blocks.size,
            mergeDegraded = degraded,
            mergeKeptOld = keptOld,
            unitCount = countUnits(
                db.paragraphDao().byChapter(chapterId).filter {
                    it.role != DbValues.ROLE_TOC && it.role != DbValues.ROLE_FOOTNOTE &&
                        it.role != DbValues.ROLE_FIGURE
                },
            ),
            paused = pausedByUser.get(),
        )
    }

    /** 全部块已完成但 gist 为空（上次归并前中断）或完成态重试：只跑归并，不受空转保护限制 */
    suspend fun runMergeOnly(chapterId: Long): RoughReadOutcome = run(chapterId, force = false, mergeOnly = true)

    /** 取消且零成果时回滚「在读」→ 未读（防章永远卡在读中断态；有部分成果/原为完成态时不回滚） */
    private suspend fun rollbackReadingIfNoProgress(
        chapter: com.studyfriend.app.data.db.ChapterEntity,
        doneBlocks: Int,
        markedReading: Boolean,
    ) {
        if (markedReading && doneBlocks == 0 && chapter.gist == null) {
            db.chapterDao().updateReadState(chapter.id, DbValues.READ_NOT)
        }
    }

    // ---------- 块执行 ----------

    private class BlockOutcome(val plan: RoughReadPlan, val decisions: Map<Int, Decision>)

    /** 并发执行的中断记录：atBlock 取最小失败块序号（1-based），reason 与之绑定同一次失败 */
    private data class BlockInterrupt(val atBlock: Int, val reason: String)

    private suspend fun runBlockWithRetry(
        block: RoughReadBlock,
        blockIndex: Int,
        systemPrompt: String,
        blockTotal: Int,
        chapterChars: Int,
        noteLlm: ResolvedLlm,
        aiGate: AiConcurrency,
    ): BlockOutcome {
        var lastError: Exception? = null
        repeat(ATTEMPTS) { attempt ->
            try {
                // 只把「一次请求」放进许可：退避等待在许可外，失败不会占着名额
                return aiGate.withSlot {
                    runBlockOnce(block, blockIndex, systemPrompt, blockTotal, chapterChars, noteLlm, aiGate)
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
            if (attempt < ATTEMPTS - 1) plannerBackoff(lastError, attempt, aiGate.breaker, aiGate.pause) // 末次失败不再等
        }
        throw lastError ?: PlannerException("本块执行失败")
    }

    private suspend fun runBlockOnce(
        block: RoughReadBlock,
        blockIndex: Int,
        systemPrompt: String,
        blockTotal: Int,
        chapterChars: Int,
        noteLlm: ResolvedLlm,
        aiGate: AiConcurrency,
    ): BlockOutcome {
        val budget = PlanParser.unitBudget(block.chars, chapterChars, blockTotal)
        val filled = systemPrompt
            .replace("{block_pos}", (blockIndex + 1).toString())
            .replace("{block_total}", blockTotal.toString())
            .replace("{unit_budget}", budget.toString())
        val req = ChatRequest(
            baseUrl = noteLlm.baseUrl,
            apiKey = noteLlm.apiKey,
            // 逐块批注同属讲解类高频任务，跟讲解角色档案走；章级合并（mergeOverview）仍用主力
            model = noteLlm.model,
            source = "粗读",
            temperature = 0.2,
            reasoningEffort = noteLlm.reasoningEffort.takeIf { it.isNotBlank() },
            profileId = noteLlm.profileId,
            profileName = noteLlm.profileName,
            rpmLimit = noteLlm.rpmLimit,
            inputPricePerMillion = noteLlm.inputPricePerMillion,
            outputPricePerMillion = noteLlm.outputPricePerMillion,
            shouldAbortRetry = { aiGate.isStopping },
            // 推理型模型的思考 token 计入 max_tokens：预算不足会被思考吃光、正文截断
            maxTokens = (block.paragraphs.size * AiBudgets.ROUGH_READ_PER_PARA_TOKENS + AiBudgets.ROUGH_READ_BASE_TOKENS)
                .coerceIn(AiBudgets.OUTPUT_TOKENS_ROUGH_MIN, AiBudgets.OUTPUT_TOKENS_ROUGH_MAX),
            messages = listOf(
                AiMessage("system", filled),
                AiMessage("user", paragraphsJson(block)),
            ),
        )
        val plan = chatJsonFn(req, RoughReadPlan.serializer()) { }
        val decisions = PlanParser.parse(plan, block.idxs)
        return BlockOutcome(plan, decisions)
    }

    private fun paragraphsJson(block: RoughReadBlock): String = buildString {
        append("{\"paragraphs\":[")
        block.paragraphs.forEachIndexed { i, p ->
            if (i > 0) append(",")
            append("{\"id\":").append(p.idx)
            append(",\"text\":").append(jsonEsc(sampleForClassify(p.text)))
            append("}")
        }
        append("]}")
    }

    // ---------- 归并 ----------

    private class MergeResult(val degraded: Boolean, val keptOld: Boolean, val paused: Boolean = false)

    private suspend fun mergeOverview(
        chapter: ChapterEntity,
        blocks: List<RoughReadBlock>,
        blockGists: Array<String?>,
        blockTerms: Array<List<KeyTermsCodec.TermPlain>>,
        mainLlm: ResolvedLlm,
        keepOldIfFail: Boolean,
        aiGate: AiConcurrency,
        bookSubject: String = DbValues.SUBJECT_LAW,
    ): MergeResult {
        val contributions = blocks.mapIndexed { bi, block ->
            val gist = blockGists[bi]
            if (gist != null) {
                "{\"gist\":${jsonEsc(gist)},\"terms\":${jsonEsc(blockTerms[bi].joinToString("；") { it.term })}}"
            } else {
                // 断点跳过块/mergeOnly：从库标注重建要点（非 skip 段的 why + 文本节选）
                val marked = block.paragraphs.filter { it.aiAction != "NONE" && it.aiAction != "SKIP" }
                val brief = marked.joinToString("；") { p ->
                    val why = p.why?.let { "（$it）" } ?: ""
                    "${p.text.take(60)}$why"
                }.ifBlank { block.paragraphs.firstOrNull()?.text?.take(60) ?: "" }
                "{\"gist\":${jsonEsc(brief)},\"terms\":\"\"}"
            }
        }

        var lastError: Exception? = null
        for (attempt in 0 until ATTEMPTS) {
            try {
                // 归并也走同一道许可：全书并行时它同样是在途请求之一
                val merged = aiGate.withSlot {
                    chatJsonFn(
                        ChatRequest(
                            baseUrl = mainLlm.baseUrl, apiKey = mainLlm.apiKey, model = mainLlm.model,
                            source = "粗读归并",
                            temperature = 0.2,
                            reasoningEffort = mainLlm.reasoningEffort.takeIf { it.isNotBlank() },
                            profileId = mainLlm.profileId,
                            profileName = mainLlm.profileName,
                            rpmLimit = mainLlm.rpmLimit,
                            inputPricePerMillion = mainLlm.inputPricePerMillion,
                            outputPricePerMillion = mainLlm.outputPricePerMillion,
                            shouldAbortRetry = { aiGate.isStopping },
                            // 原值 800 会被推理模型的思考 token 吃光导致正文截断
                            maxTokens = AiBudgets.OUTPUT_TOKENS_ROUGH_MIN,
                            messages = listOf(
                                AiMessage("user", PromptLoader.load(context, PROMPT_MERGE, bookSubject) + contributions.joinToString("\n")),
                            ),
                        ),
                        MergedOverview.serializer(),
                    ) { }
                }
                saveOverview(chapter, merged.gist.take(200), merged.keyTerms.take(10).map {
                    KeyTermsCodec.TermPlain(it.term.take(30), it.plain.take(60))
                })
                return MergeResult(degraded = false, keptOld = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: AiPausedException) {
                return MergeResult(degraded = false, keptOld = false, paused = true)
            } catch (e: AiException) {
                lastError = e
                if (!e.retryable) break // 鉴权/额度耗尽：重试必败，直接进降级分支
            } catch (e: Exception) {
                lastError = e
            }
            // 归并失败不影响块成果，所以熔断时不等退避档位，直接进降级分支（旧 gist 保留）；若暂停则直接退出保留断点
            if (attempt < ATTEMPTS - 1) {
                try {
                    plannerBackoff(lastError, attempt, aiGate.breaker, aiGate.pause)
                } catch (e: AiPausedException) {
                    return MergeResult(degraded = false, keptOld = false, paused = true)
                } catch (e: AiException) {
                    if (!e.retryable || aiGate.breaker.isBlocked) break
                }
            }
        }

        // 归并失败：非 force 且旧 gist 非空 → 保留旧值；否则（force 重标注 / 首次）写降级新值
        val firstGist = blockGists.filterNotNull().firstOrNull()
        val degradedTerms = blockTerms.flatMap { it }.distinctBy { it.term }.take(10)
        return if (keepOldIfFail && chapter.gist != null) {
            MergeResult(degraded = false, keptOld = true)
        } else if (firstGist != null) {
            saveOverview(chapter, firstGist, degradedTerms)
            MergeResult(degraded = true, keptOld = false)
        } else {
            MergeResult(degraded = false, keptOld = true) // 无可写内容，维持空 gist
        }
    }

    private suspend fun saveOverview(chapter: ChapterEntity, gist: String, terms: List<KeyTermsCodec.TermPlain>) {
        db.chapterDao().updateAiGist(chapter.id, gist, KeyTermsCodec.encode(terms))
    }

    private fun countUnits(paragraphs: List<ParagraphEntity>): Int {
        // 以库里的最新标注为准（blocks 里的段落实体是运行前的引用，不含本次落库结果）
        val groupStarts = HashSet<Long>()
        var explains = 0
        for (p in paragraphs) {
            when (p.aiAction) {
                "EXPLAIN" -> explains++
                "GROUP" -> p.groupId?.let { groupStarts.add(it) }
            }
        }
        return explains + groupStarts.size
    }

    companion object {
        const val PROMPT_ROUGH = "rough_read"
        const val PROMPT_MERGE = "rough_read_merge"
        // ATTEMPTS=3 × chatJson 内部 JSON 解析失败重试 1 次 = 最坏 6 请求/块（额度放大上限，计划 §7）
        const val ATTEMPTS = 3 // 首次 + 2 次重试
        // 旧口径（401/403/404）已由 AiException.retryable 统一收口：额度耗尽一并不重试

        // 批D：分类用段落采样——长段取头 150 + 尾 50。教材核心结论常在段落中后部，
        // 单取前 200 字会把长段误判 skip，讲解覆盖从源头受损；≤200 字全发不失真
        const val SAMPLE_HEAD = 150
        const val SAMPLE_TAIL = 50

        internal fun sampleForClassify(text: String): String {
            if (text.length <= SAMPLE_HEAD + SAMPLE_TAIL) return text
            return text.take(SAMPLE_HEAD) + "…" + text.takeLast(SAMPLE_TAIL)
        }

        /** 块结果落库：标注段写 aiAction/groupId/why；容忍阈值内缺标段显式记 SKIP，防重跑命中不了断点缓存 */
        internal suspend fun applyDecisions(
            db: StudyDatabase,
            paragraphs: List<ParagraphEntity>,
            decisions: Map<Int, Decision>,
        ) {
            for (p in paragraphs) {
                val d = decisions[p.idx]
                if (d == null) {
                    db.paragraphDao().updateAiAction(p.id, AiAction.SKIP.name, null, null)
                } else {
                    val groupId = if (d.action == AiAction.GROUP) d.groupStart?.toLong() else null
                    db.paragraphDao().updateAiAction(p.id, d.action.name, groupId, d.why)
                }
            }
        }
    }
}
