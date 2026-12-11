package com.studyfriend.app.data.study

import android.content.Context
import com.studyfriend.app.data.LlmRole
import com.studyfriend.app.data.ResolvedLlm
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.AiConcurrency
import com.studyfriend.app.data.ai.AiException
import com.studyfriend.app.data.ai.AiMessage
import com.studyfriend.app.data.ai.AiBudgets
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
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
)

/**
 * 段落讲解批量流水线（计划 M4b §2.4；v2 输出改标签文本）：枚举 → 孤儿清理 → 缓存判定 →
 * 逐单元 chat 文本流（单元级重试、401/403/404 直断）→ 标签解析 → 先删后插（同 paraIds 唯一）→
 * 即时落库断点。单元级 N 路限流并发（N = 设置页「AI 最大并发」，1 = 全串联；单元互不依赖：
 * 独立落库、独立断点，串行是纯吞吐损失）；任一单元失败即停发新任务，在途单元跑完正常落库。
 * 并发数由 [AiConcurrency] 共享许可兜底：全书分析把同一个许可池传下来，章级并行与单元级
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
        val paragraphs = db.paragraphDao().byChapter(chapterId)
        // 讲解角色档案（2026-11-15 多模型轮）：未指派跟随主力档案；null = 档案没 Key / 没档案
        val llm = settings.resolveLlm(LlmRole.NOTE)
            ?: throw MissingKeyException("API Key 已失效或未保存，请先到设置页填写")
        // 并发闸：全书分析由外层传入共享池，单章路径按设置现建（默认 3，1 = 全串联）
        val aiGate = gate ?: AiConcurrency(settings.aiMaxConcurrency())
        // 讲解详略三档（总计划 §1 目标 7）：标准档即 prompt 原文，简略/深入在 system 末尾追加指令
        val detail = settings.detailLevel()
        // 批D学情：该章读者批注进讲解输入（按单元成员段匹配）；有批注才升学情版本——
        // 无批注书版本号不变，已有讲解零重讲
        val bookSubject = db.studyLoopDao().bookSubject(chapter.bookId) ?: DbValues.SUBJECT_LAW
        val memos = db.paraMemoDao().byChapterOnce(chapterId)
        // 档位、模型、学科与单单元批注各自参与缓存判定，避免单条批注雪崩整章缓存
        val noteModelActual = llm.model
        val systemPrompt = buildString {
            append(PromptLoader.load(context, PROMPT_NOTE, bookSubject))
            when (detail) {
                "简略" -> append(
                    "\n\n本次讲解详略：简略。friendly 只写 150~280 字，围绕最核心的一个点讲透，类比从简；check_questions 最多 1 条。",
                )
                "深入" -> append(
                    "\n\n本次讲解详略：深入。friendly 放宽到 600~900 字，多举生活化例子，主动联系读者可能读过的相关知识；key_points 可到 6 条。",
                )
            }
        }
        val units = enumerateUnits(paragraphs)

        // 孤儿清理在空单元早退之前：force 粗读全变 SKIP 时旧 note 行也会残留
        val unitParaIds = units.map { ParaIdsCodec.encode(it.members.map { m -> m.id }) }.toSet()
        for (note in db.paraNoteDao().byChapterOnce(chapterId)) {
            if (note.paraIds !in unitParaIds) db.paraNoteDao().deleteById(note.id)
        }
        if (units.isEmpty()) return@withContext NoteOutcome(0, 0, 0)

        // 开跑前快照：缓存命中判定与生成中插库互不影响（本流水线是唯一写者）
        val notesByParaIds = db.paraNoteDao().byChapterOnce(chapterId).associateBy { it.paraIds }

        // 单元级 N 路限流并发：共享游标的 worker 池，谁空闲谁领下一个单元。
        // 计数与中断点全走原子变量（多 lane 并发写）；失败 CAS 取最小序号做中断点，
        // 与串行语义对齐（"中断于第 N 条"），在途单元不受影响跑完落库
        val doneCount = AtomicInteger(0)
        val generatedCount = AtomicInteger(0)
        val interrupt = AtomicReference<UnitInterrupt?>(null)
        val nextIdx = AtomicInteger(0)
        coroutineScope {
            repeat(minOf(aiGate.max, units.size)) {
                launch {
                    while (interrupt.get() == null) {
                        val i = nextIdx.getAndIncrement()
                        if (i >= units.size) return@launch
                        coroutineContext.ensureActive()
                        val unit = units[i]
                        val paraIds = ParaIdsCodec.encode(unit.members.map { it.id })
                        val existing = notesByParaIds[paraIds]
                        val unitMemos = memos.filter { m -> unit.members.any { it.id == m.paraId } }
                        val unitNoteVer = unitMemoVersion(detail, bookSubject, unitMemos)
                        if (!force && existing != null &&
                            existing.promptVersion == unitNoteVer &&
                            existing.model == noteModelActual &&
                            existing.friendly.isNotBlank()
                        ) {
                            onProgress(doneCount.incrementAndGet(), units.size)
                            continue
                        }
                        try {
                            // 生成成功后才删旧插新：失败/中断时旧卡保留不丢（最终 QA P2-2）；
                            // 删+插包事务，多 lane 并发写库时防"删了旧的新没插进"
                            val note = runUnitWithRetry(unit, chapter, paragraphs, systemPrompt, llm, unitNoteVer, unitMemos, aiGate)
                            db.withTransaction {
                                db.paraNoteDao().deleteByParaIds(paraIds)
                                db.paraNoteDao().insert(note)
                            }
                            generatedCount.incrementAndGet()
                            onProgress(doneCount.incrementAndGet(), units.size)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            val info = UnitInterrupt(
                                i + 1,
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
        val stopped = interrupt.get()
        NoteOutcome(
            doneUnits = doneCount.get(),
            totalUnits = units.size,
            generated = generatedCount.get(),
            interruptedAtUnit = stopped?.atUnit,
            interruptedReason = stopped?.reason,
        )
    }

    // ---------- 单元执行 ----------

    private suspend fun runUnitWithRetry(
        unit: ExplainUnit,
        chapter: ChapterEntity,
        paragraphs: List<ParagraphEntity>,
        systemPrompt: String,
        llm: ResolvedLlm,
        noteVer: String,
        memos: List<ParaMemoEntity>,
        aiGate: AiConcurrency,
    ): ParaNoteEntity {
        var lastError: Exception? = null
        repeat(ATTEMPTS) { attempt ->
            try {
                // 只把「一次请求」放进许可：退避等待在许可外，失败不会占着名额
                return aiGate.withSlot {
                    runUnitOnce(unit, chapter, paragraphs, systemPrompt, llm, noteVer, memos)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AiException) {
                if (e.httpCode in UNRETRYABLE) throw e
                lastError = e
            } catch (e: PlannerException) {
                lastError = e
            } catch (e: Exception) {
                lastError = e
            }
            if (attempt < ATTEMPTS - 1) plannerBackoff(lastError, attempt)
        }
        throw lastError ?: PlannerException("本单元讲解失败")
    }

    private suspend fun runUnitOnce(
        unit: ExplainUnit,
        chapter: ChapterEntity,
        paragraphs: List<ParagraphEntity>,
        systemPrompt: String,
        llm: ResolvedLlm,
        noteVer: String,
        memos: List<ParaMemoEntity>,
    ): ParaNoteEntity {
        val anchor = unit.anchor
        val texts = unit.textsForPrompt()
        val prev = paragraphs.firstOrNull { it.idx == anchor.idx - 1 }
        val lastIdx = unit.members.maxOf { it.idx }
        val next = paragraphs.firstOrNull { it.idx == lastIdx + 1 }
        val why = unit.members.mapNotNull { it.why?.trim() }.filter { it.isNotEmpty() }.joinToString("；")
        // 批D学情：单元成员段命中的读者批注（≤10 条 × 60 字）——AI 讲「这一段」时知道
        // 读者在哪卡过、自己写过什么
        val unitMemos = memos.filter { m -> unit.members.any { it.id == m.paraId } }
            .take(MEMO_INPUT_MAX)
        val userJson = buildString {
            append("{\"gist\":").append(jsonEsc(chapter.gist.orEmpty()))
            append(",\"terms\":").append(jsonEsc(KeyTermsCodec.decode(chapter.keyTermsJson).joinToString("、") { it.term }))
            append(",\"why\":").append(jsonEsc(why))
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
            texts.forEachIndexed { i, t ->
                if (i > 0) append(',')
                append("{\"id\":").append(i).append(",\"text\":").append(jsonEsc(t)).append('}')
            }
            append("]}")
        }
        val plan = NoteTaggedParser.parse(
            chatTextFn(
                ChatRequest(
                    baseUrl = llm.baseUrl, apiKey = llm.apiKey,
                    // 讲解角色档案：讲解逐段调用用量最大，可单独指派便宜快速的档案；未指派跟随主力
                    model = llm.model,
                    temperature = 0.5,
                    // 推理型模型的思考 token 计入 max_tokens：讲解卡主体长，预算须给足
                    maxTokens = AiBudgets.OUTPUT_TOKENS_PLANNER,
                    source = "段落讲解",
                    reasoningEffort = llm.reasoningEffort.takeIf { it.isNotBlank() },
                    profileId = llm.profileId,
                    profileName = llm.profileName,
                    rpmLimit = llm.rpmLimit,
                    inputPricePerMillion = llm.inputPricePerMillion,
                    outputPricePerMillion = llm.outputPricePerMillion,
                    messages = listOf(
                        AiMessage("system", systemPrompt),
                        AiMessage("user", userJson),
                    ),
                ),
            ) { },
        ) ?: throw PlannerException("讲解输出缺少 <讲解> 标签")
        val n0 = NoteParser.normalize(plan, anchor.text)
        // P1-③ 引用溯源软校验：白名单外标记剔除——texts 是喂给模型的段落序列，
        // 模型可见编号 = 0..texts.size-1（textsForPrompt 截断后小于成员数），越界即幻觉出处
        val n = n0.copy(friendly = ParaRef.stripInvalid(n0.friendly) { it in 0 until texts.size })
        return ParaNoteEntity(
            chapterId = chapter.id,
            paraIds = ParaIdsCodec.encode(unit.members.map { it.id }),
            title = n.title.take(16),
            friendly = n.friendly,
            analogy = n.analogy.ifBlank { null },
            keyPointsJson = json.encodeToString(ListSerializer(String.serializer()), n.keyPoints),
            memoryHook = n.memoryHook.ifBlank { null },
            questionsJson = json.encodeToString(ListSerializer(CheckQuestion.serializer()), n.checkQuestions),
            model = llm.model, // 落库供缓存判定与展示（讲解档案的模型名）
            promptVersion = noteVer,
            createdAt = System.currentTimeMillis(),
        )
    }

    companion object {
        const val PROMPT_NOTE = "explain_note"
        const val NOTE_VERSION = "explain-note-v2"
        const val ATTEMPTS = 3

        /** 批D：单个讲解单元最多带的读者批注条数（学情进输入） */
        const val MEMO_INPUT_MAX = 10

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
         *  旧版硬编码 2 路已改为跟随设置，1 = 全串联 */

        val UNRETRYABLE = setOf(401, 403, 404)
    }

    /** 并发执行的中断记录：atUnit 取最小失败序号，reason 与之绑定同一次失败 */
    private data class UnitInterrupt(val atUnit: Int, val reason: String)
}
