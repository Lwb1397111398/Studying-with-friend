package com.studyfriend.app.data.study

import android.content.Context
import android.util.Log
import com.studyfriend.app.data.LlmRole
import com.studyfriend.app.data.ResolvedLlm
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.AiBudgets
import com.studyfriend.app.data.ai.AiClient
import com.studyfriend.app.data.ai.AiConcurrency
import com.studyfriend.app.data.ai.AiMessage
import com.studyfriend.app.data.ai.AiPausedException
import com.studyfriend.app.data.ai.ChatRequest
import com.studyfriend.app.data.ai.PromptLoader
import com.studyfriend.app.data.db.ChapterAssetEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.ParaNoteEntity
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.ReviewItemEntity
import com.studyfriend.app.data.db.StudyDatabase
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** M5 注入点：生产引用 AiClient.chat（纯文本流式），测试传假实现（同 ChatJsonFn 模式） */
interface ChatTextFn {
    suspend operator fun invoke(req: ChatRequest, onDelta: (String) -> Unit): String
}

object AiClientChatTextFn : ChatTextFn {
    override suspend fun invoke(req: ChatRequest, onDelta: (String) -> Unit): String =
        AiClient.chat(req, onDelta)
}

/** 一次总结包生成的结果（retried=解析失败重试一次后成功） */
class SummaryOutcome(
    val questionCount: Int,
    val retried: Boolean,
)

/**
 * 章末总结包流水线（计划 M5 §2.4）：前置检查 → note 归位锚段 → chat 流式（temp 0.4 / 6000）
 * → 五标签解析（失败纠正重试 1 次，两次失败存 raw 快照后抛）→ 单事务落库（清旧作答 + upsert
 * 资产 + 排期种子，失败/取消整体回滚，旧资产绝不覆盖）→ 排期首期 1 天，IGNORE 防重。
 * 单调用原子任务：取消即无落库（chat 阶段零写库，写库阶段在事务内回滚）。
 */
class SummaryPlanner(
    private val db: StudyDatabase,
    private val context: Context,
    private val settings: SettingsRepository,
    private val chatTextFn: ChatTextFn,
    /** 共享并发闸：null = 本次运行单独按设置建一个（单章总结路径）；全书并行时它与粗读/讲解共用 */
    private val gate: AiConcurrency? = null,
) {

    internal data class PreparedSummary(
        val chapter: ChapterEntity,
        val pack: SummaryUserPack,
        val hasLearner: Boolean,
        val bookSubject: String,
    )

    suspend fun run(
        chapterId: Long,
        onDelta: (String) -> Unit = {},
    ): SummaryOutcome = withContext(Dispatchers.IO) {
        val prepared = prepareChapter(chapterId, includePrevChapters = true)
        // 主力角色档案（2026-11-15 多模型轮）：总结出题质量要求高，固定走主力
        val llm = settings.resolveLlm(LlmRole.MAIN)
            ?: throw MissingKeyException("API Key 已失效或未保存，请先到设置页填写")
        // 并发闸：全书分析由外层传入共享池，单章路径按设置现建——总结也是「在途请求」之一
        val aiGate = gate ?: AiConcurrency(settings.aiMaxConcurrency())
        val systemPrompt = PromptLoader.load(context, PROMPT_SUMMARY, prepared.bookSubject)

        var retried = false
        var lastRaw: String? = null
        var bundle: SummaryBundle? = null
        for (attempt in 1..PARSE_ATTEMPTS) {
            coroutineContext.ensureActive()
            aiGate.pause?.throwIfPaused()
            val userJson = prepared.pack.json +
                if (attempt > 1) "\n\n上次输出不符合五标签格式，请严格按标签格式重新输出全部五段" else ""
            // 累计 partial 直通 UI（重试时归零重算），Streaming 视图据此增量渲染；
            // 按 STREAM_FLUSH_MS 节流发射，成功/失败态紧随其后无需尾部补刷
            val raw = StringBuilder()
            var lastFlush = 0L
            // 许可只包住这一次请求（含解析失败重试的单次调用），落库与解析不占名额
            val got = aiGate.withSlot {
                chatTextFn(summaryRequest(llm, systemPrompt, userJson, aiGate)) { delta ->
                    raw.append(delta)
                    val now = System.currentTimeMillis()
                    if (now - lastFlush >= STREAM_FLUSH_MS) {
                        lastFlush = now
                        onDelta(raw.toString())
                    }
                }
            }
            bundle = TaggedBundleParser.parse(got)
            if (bundle != null) {
                retried = attempt > 1
                break
            }
            lastRaw = got
        }
        val result = bundle ?: run {
            Log.w(TAG, "总结包解析失败 raw 快照: ${lastRaw?.take(2000)}")
            throw PlannerException("总结包解析失败，请重试")
        }

        val outcome = SummaryOutcome(result.questions.size, retried)
        persistSummary(prepared, result, llm.model)
        outcome
    }

    internal suspend fun prepareChapter(
        chapterId: Long,
        includePrevChapters: Boolean = true,
    ): PreparedSummary = withContext(Dispatchers.IO) {
        val chapter = db.chapterDao().byIdOnce(chapterId) ?: throw PlannerException("章节不存在")
        // OPT-C C4：TOC 段不进总结包（章节要点/讲解卡/题目都不含目录条目）
        // OPT-E：脚注段同样跳过（页面引注不属于章节正文）
        // KIT：图描述行跳过（〔图：…〕是给读者翻图的提示，不是正文）
        val paragraphs = db.paragraphDao().byChapter(chapterId).filter {
            it.role != DbValues.ROLE_TOC && it.role != DbValues.ROLE_FOOTNOTE &&
                it.role != DbValues.ROLE_FIGURE
        }
        if (paragraphs.isEmpty()) {
            throw PlannerException("本章是目录或无正文内容，无需总结")
        }
        if (paragraphs.none { it.aiAction != "NONE" }) {
            throw PlannerException("本章还没有粗读标注，请先完成粗读")
        }
        val bookSubject = db.studyLoopDao().bookSubject(chapter.bookId) ?: DbValues.SUBJECT_LAW

        // 讲解卡按锚段归位：note 只挂锚段条目（M5 §2.1）
        val notes = db.paraNoteDao().byChapterOnce(chapterId)
            .filter { NotePlanner.isCurrentNote(it.promptVersion) && it.friendly.isNotBlank() }
        val noteByAnchorIdx = HashMap<Int, ParaNoteEntity>()
        for (unit in enumerateUnits(paragraphs)) {
            val paraIds = ParaIdsCodec.encode(unit.members.map { it.id })
            notes.firstOrNull { it.paraIds == paraIds }?.let { noteByAnchorIdx[unit.anchor.idx] = it }
        }
        val terms = KeyTermsCodec.decode(chapter.keyTermsJson).map { it.term }

        // 批D学情：错题（最新 5，含作答）+ 随手问（最新 5）+ 读者批注（最新 5）
        val wrong = db.quizAttemptDao().wrongLatestByChapter(chapterId, LEARNER_WRONG_MAX)
        val qas = db.qaHistoryDao().latestByChapter(chapterId, LEARNER_QA_MAX)
        val memos = db.paraMemoDao().byChapterOnce(chapterId).takeLast(LEARNER_MEMO_MAX)
        val learner = buildLearnerContext(wrong, qas, memos)
        val prevChapters = if (includePrevChapters) {
            db.studyLoopDao().prevChapterGists(chapter.bookId, chapter.idx)
                .takeLast(12).map { it.title to it.gist }
        } else {
            emptyList()
        }
        val pack = buildSummaryUserJson(
            chapter.title, chapter.gist, terms, paragraphs, noteByAnchorIdx, learner, prevChapters,
        )
        PreparedSummary(chapter, pack, learner != null, bookSubject)
    }

    internal suspend fun persistSummary(
        prepared: PreparedSummary,
        result: SummaryBundle,
        model: String,
    ) {
        val chapter = prepared.chapter
        val chapterId = chapter.id
        val allow = prepared.pack.allowedParaIdx
        // 落库三连写包单事务：清旧作答、upsert 资产、排期种子要么全成要么全无
        db.withTransaction {
            // 重生成仅清空本章自测题作答（题目身份随总结包失效）；保留讲解自问（source=NOTE）作答
            if (db.chapterAssetDao().byChapter(chapterId) != null) {
                db.quizAttemptDao().deleteSummaryForChapter(chapterId)
            }
            db.chapterAssetDao().upsert(
                ChapterAssetEntity(
                    chapterId = chapterId,
                    summaryMd = ParaRef.stripInvalid(result.summaryMd) { it in allow },
                    mindmapTree = result.mindmapTree,
                    mindmapJson = null, // 渲染时由 TAB 树现转，库存原始可人读文本
                    memoryMd = ParaRef.stripInvalid(result.memoryMd) { it in allow },
                    chainMd = ParaRef.stripInvalid(result.chainMd) { it in allow },
                    quizJson = QuizCodec.encode(result.questions),
                    model = model,
                    promptVersion = summaryVersion(prepared.hasLearner, prepared.bookSubject),
                    createdAt = System.currentTimeMillis(),
                ),
            )
            // 排期种子：已有活跃章节复习卡时仅同步章名，保留 FSRS 记忆参数、复习日志与术语卡不被误杀；
            // 仅首次生成总结包时插入 1 天首期新种子
            val existing = db.reviewItemDao().activeChapterItem(chapterId)
            if (existing != null) {
                if (existing.title != chapter.title) {
                    db.reviewItemDao().updateTitle(existing.id, chapter.title)
                }
            } else {
                db.reviewItemDao().insertAll(
                    listOf(
                        ReviewItemEntity(
                            bookId = chapter.bookId, chapterId = chapterId, title = chapter.title,
                            intervalIdx = 0, dueAt = System.currentTimeMillis() + FIRST_DUE_MS,
                        ),
                    ),
                )
            }
        }
    }

    private fun summaryRequest(
        llm: ResolvedLlm,
        systemPrompt: String,
        userJson: String,
        aiGate: AiConcurrency,
    ) = ChatRequest(
        baseUrl = llm.baseUrl, apiKey = llm.apiKey, model = llm.model,
        source = "章末总结",
        temperature = 0.4,
        reasoningEffort = llm.reasoningEffort.takeIf { it.isNotBlank() },
        profileId = llm.profileId,
        profileName = llm.profileName,
        rpmLimit = llm.rpmLimit,
        inputPricePerMillion = llm.inputPricePerMillion,
        outputPricePerMillion = llm.outputPricePerMillion,
        shouldAbortRetry = { aiGate.isStopping },
        // 推理型模型的思考 token 计入 max_tokens：五件套输出长，预算须给足
        maxTokens = AiBudgets.OUTPUT_TOKENS_PLANNER,
        messages = listOf(AiMessage("system", systemPrompt), AiMessage("user", userJson)),
    )

    companion object {
        const val PROMPT_SUMMARY = "summary_pack"
        const val SUMMARY_VERSION = "summary-pack-v1"
        const val PARSE_ATTEMPTS = 2
        const val FIRST_DUE_MS = 24 * 60 * 60 * 1000L

        /** 批D：学情进输入的条数上限（错题/问答/批注各自独立封顶） */
        const val LEARNER_WRONG_MAX = 5
        const val LEARNER_QA_MAX = 5
        const val LEARNER_MEMO_MAX = 5
        private const val TAG = "SummaryPlanner"

        /** 批D学情：该章有错题/批注/问答记录时版本带 -s1 后缀（学情进输入），无学情书版本不变零重生成 */
        fun summaryVersion(
            hasLearnerContext: Boolean,
            subject: String = DbValues.SUBJECT_LAW,
        ): String {
            val base = if (subject == DbValues.SUBJECT_LAW) SUMMARY_VERSION else "$SUMMARY_VERSION-${subject.lowercase()}"
            return if (hasLearnerContext) "$base-s1" else base
        }

        /** 是否当前版本的总结资产（含学情后缀变体）——总览/门控/展示侧过滤统一走这里 */
        fun isCurrentSummary(version: String?): Boolean =
            version != null &&
                (version == SUMMARY_VERSION || version.startsWith("$SUMMARY_VERSION-"))

        /** 本章是否已有当前版本的可用总结（三条件判定，一章到底/全书分析的跳过判定同源） */
        fun hasCurrentSummary(asset: com.studyfriend.app.data.db.ChapterAssetEntity?): Boolean =
            asset != null && isCurrentSummary(asset.promptVersion) && asset.summaryMd.isNotBlank()
    }
}
