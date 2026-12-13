package com.studyfriend.app.data.study

import com.studyfriend.app.data.ai.AiBudgets
import com.studyfriend.app.data.ai.JsonSlicer
import com.studyfriend.app.data.db.ChapterAssetEntity
import com.studyfriend.app.data.db.ParaMemoEntity
import com.studyfriend.app.data.db.ParaNoteEntity
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.QaHistoryEntity
import com.studyfriend.app.data.db.QuizAttemptEntity
import com.studyfriend.app.mindmap.TreeText
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 总结包五件套（计划 M5 §2.2）：五标签内容经校验后的载体 */
class SummaryBundle(
    val summaryMd: String,
    val mindmapTree: String,
    val memoryMd: String,
    val chainMd: String,
    val questions: List<QuizQuestion>,
)

/** 一道自测题（总计划 §4.3 任务 3：type 限 RECALL/TRUE_FALSE/CASE，考推演不考背诵） */
@Serializable
data class QuizQuestion(
    val type: String = "RECALL",
    val q: String = "",
    val a: String = "",
    val explain: String = "",
)

/** quizJson 列编解码：坏数据回退空列表，type 归一到白名单（计划 M5 §2.3） */
object QuizCodec {
    private val json = Json { ignoreUnknownKeys = true }
    private val ser = ListSerializer(QuizQuestion.serializer())
    private val TYPES = setOf("RECALL", "TRUE_FALSE", "CASE")

    fun encode(questions: List<QuizQuestion>): String = json.encodeToString(ser, questions)

    fun decode(raw: String?): List<QuizQuestion> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString(ser, raw) }.getOrDefault(emptyList())
            .map { it.copy(type = it.type.trim().uppercase().takeIf { t -> t in TYPES } ?: "RECALL") }
            .filter { it.q.isNotBlank() && it.a.isNotBlank() }
    }
}

/**
 * 五标签提取（计划 M5 §2.2）：非贪婪 DOT_ALL 逐标签提取、允许乱序；
 * 优先匹配成对闭合标签（闭合标签内为空白直接判无效），仅当闭合标签缺失时兜底截取到下一个已知标签或末尾；
 * 校验全过才返回（总结/记忆/串联非空 + 导图树可解析 + 自测 ≥1 题），任一不满足返回 null
 * ——整包成功才落库，不产残包。
 */
object TaggedBundleParser {

    private const val KNOWN_TAG_BOUNDARY = """</?\s*(?:总结|导图|记忆思路|串联|自测|章节)(?:\s|>)"""

    fun parse(raw: String): SummaryBundle? = parseWithReason(raw).first

    /** 带失败原因的五标签提取：供合批诊断日志与纠偏提示使用，不暴露书稿原文 */
    internal fun parseWithReason(raw: String): Pair<SummaryBundle?, String?> {
        val summaryMd = extractTag(raw, "总结") ?: return null to "缺<总结>"
        val mindmapTree = extractTag(raw, "导图") ?: return null to "缺<导图>"
        val memoryMd = extractTag(raw, "记忆思路") ?: return null to "缺<记忆思路>"
        val chainMd = extractTag(raw, "串联") ?: return null to "缺<串联>"
        val quizRaw = extractTag(raw, "自测") ?: return null to "缺<自测>"

        if (TreeText.parse(mindmapTree).isEmpty()) return null to "<导图>无法解析为树"
        val questions = decodeQuiz(quizRaw)
        if (questions.isEmpty()) return null to "<自测>JSON无有效题目"
        return SummaryBundle(summaryMd, mindmapTree, memoryMd, chainMd, questions.take(5)) to null
    }

    private fun extractTag(raw: String, name: String): String? {
        val closed = Regex("""<\s*$name\s*>\s*(.*?)\s*</\s*$name\s*>""", RegexOption.DOT_MATCHES_ALL)
            .find(raw)
        if (closed != null) {
            return closed.groupValues[1].trim().takeIf { it.isNotEmpty() }
        }
        val open = Regex("""<\s*$name\s*>\s*(.*?)(?=\s*(?:$KNOWN_TAG_BOUNDARY|\z))""", RegexOption.DOT_MATCHES_ALL)
            .find(raw)
        return open?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun decodeQuiz(quizRaw: String): List<QuizQuestion> {
        val direct = QuizCodec.decode(stripFence(quizRaw))
        if (direct.isNotEmpty()) return direct
        val arrIdx = quizRaw.indexOf('[')
        if (arrIdx >= 0) {
            val slicedArr = runCatching { JsonSlicer.slice(quizRaw.substring(arrIdx)) }.getOrNull()
            if (slicedArr != null) {
                val fromArr = QuizCodec.decode(slicedArr)
                if (fromArr.isNotEmpty()) return fromArr
            }
        }
        val slicedAny = runCatching { JsonSlicer.slice(quizRaw) }.getOrNull() ?: return emptyList()
        return QuizCodec.decode(slicedAny)
    }

    /** 剥 AI 可能包在自测 JSON 外的 markdown 围栏（```json ... ```，含单行无换行/语言名大写变体） */
    private fun stripFence(raw: String): String {
        var s = raw.trim()
        if (s.startsWith("```")) {
            val body = s.substring(3)
            s = if (body.startsWith("json", ignoreCase = true)) body.substring(4).trim() else body.trim()
        }
        if (s.endsWith("```")) s = s.removeSuffix("```").trim()
        return s
    }
}

// ---------- 输入组装（计划 M5 §2.1：只喂讲解要点而非全文 + 总量预算硬顶） ----------

/** user 消息总字数预算（评审 P1-1，后随十万级上下文放宽）：超预算按档降级重建 */
private val INPUT_BUDGET = AiBudgets.INPUT_CHARS_MAX

/** >400 段为支持边界（终档地板）：前 400 段保留 text/note，其余只留 id+act */
private const val TIER4_LIMIT = 400

/** 档 0-3 规格：Triple(讲解段 text 长度, SKIP 段 text 长度或 null=不带, note friendly 长度或 0=只留 title) */
private val TIERS = listOf(
    Triple(2000, 300, 400),
    Triple(1000, null, 200),
    Triple(400, null, 80),
    Triple(120, null, 0),
)

/** user 消息 + 引用白名单（P1-③）：allowedParaIdx = 进 prompt 的段落 idx 集合（含只带线索的 skip/limited 段——模型看得到这些 id） */
data class SummaryUserPack(val json: String, val allowedParaIdx: Set<Int>)

/**
 * 组装总结包 user JSON。noteByAnchorIdx 以讲解卡锚段 idx 为键（调用方经
 * enumerateUnits + ParaIdsCodec 归位），保证 note 只挂在锚段条目上。
 * 确定性降级：档 0 起逐档重建，≤预算即用；档 4 为终档（评审 P2-3）。
 * learner（批D学情）：null = 不加字段（零变化）；非空 = JSON 顶层加 "learner" 字段
 * （拼好的学情文本，在预算判断前拼入——学情 ≤ 数百字，不参与降级档计算）。
 */
fun buildSummaryUserJson(
    title: String,
    gist: String?,
    terms: List<String>,
    paragraphs: List<ParagraphEntity>,
    noteByAnchorIdx: Map<Int, ParaNoteEntity>,
    learner: String? = null,
    prevChapters: List<Pair<String, String>> = emptyList(),
): SummaryUserPack {
    repeat(TIERS.size) { tier ->
        val s = buildUserJson(title, gist, terms, paragraphs, noteByAnchorIdx, tier, learner, prevChapters)
        if (s.json.length <= INPUT_BUDGET) return s
    }
    return buildUserJson(title, gist, terms, paragraphs, noteByAnchorIdx, TIERS.size, learner, prevChapters)
}

/**
 * 批D学情拼装：错题（题干+作答）/随手问/读者批注 → 一段可读文本；三类全空返回 null。
 * 来源条数已由调用方各自封顶（SummaryPlanner.LEARNER_*_MAX），此处只做截断。
 */
fun buildLearnerContext(
    wrong: List<QuizAttemptEntity>,
    qas: List<QaHistoryEntity>,
    memos: List<ParaMemoEntity>,
): String? {
    val parts = mutableListOf<String>()
    if (wrong.isNotEmpty()) {
        parts.add(
            "做错的题：" + wrong.joinToString("；") { w ->
                "「${w.answer.take(40)}」（判：${
                    when (w.verdict) {
                        "WRONG" -> "答错"
                        "PARTIAL" -> "部分对"
                        else -> w.verdict
                    }
    }）"
            },
        )
    }
    if (qas.isNotEmpty()) {
        parts.add("问过的问题：" + qas.joinToString("；") { it.question.take(50) })
    }
    if (memos.isNotEmpty()) {
        parts.add("读者批注：" + memos.joinToString("；") { it.text.take(60) })
    }
    return parts.joinToString("\n").ifEmpty { null }
}

private fun buildUserJson(
    title: String,
    gist: String?,
    terms: List<String>,
    paragraphs: List<ParagraphEntity>,
    noteByAnchorIdx: Map<Int, ParaNoteEntity>,
    tier: Int,
    learner: String? = null,
    prevChapters: List<Pair<String, String>> = emptyList(),
): SummaryUserPack {
    val spec = TIERS.getOrElse(tier) { Triple(80, null, 0) }
    var kept = 0
    val entries = ArrayList<String>(paragraphs.size)
    val allowed = HashSet<Int>()
    for (p in paragraphs) {
        val act = when (p.aiAction) {
            "EXPLAIN" -> "explain"
            "GROUP" -> "group"
            "SKIP" -> "skip"
            else -> continue // NONE 段不进总结输入
        }
        allowed.add(p.idx)
        val withinLimit = kept < TIER4_LIMIT
        if (withinLimit) kept++
        val limited = tier >= TIERS.size && !withinLimit

        val sb = StringBuilder()
        sb.append("{\"id\":").append(p.idx).append(",\"act\":\"").append(act).append('"')
        if (!limited) {
            val text = when {
                act == "skip" -> spec.second?.let { p.text.take(it) }
                else -> p.text.take(spec.first)
            }
            text?.let { sb.append(",\"text\":").append(jsonEsc(it)) }
            p.why?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { sb.append(",\"why\":").append(jsonEsc(it.take(40))) }
            noteByAnchorIdx[p.idx]?.let { n ->
                sb.append(",\"note\":{\"t\":").append(jsonEsc(n.title))
                if (spec.third > 0) sb.append(",\"f\":").append(jsonEsc(n.friendly.take(spec.third)))
                sb.append('}')
            }
        }
        sb.append('}')
        entries.add(sb.toString())
    }
    val json = buildString {
        append("{\"title\":").append(jsonEsc(title))
        append(",\"gist\":").append(jsonEsc(gist.orEmpty()))
        append(",\"terms\":").append(jsonEsc(terms.joinToString("、")))
        if (prevChapters.isNotEmpty() && tier < TIERS.size) {
            val prevSlice = if (tier <= 1) prevChapters.takeLast(12) else prevChapters.takeLast(4)
            append(",\"prev_chapters\":[")
            prevSlice.forEachIndexed { idx, (chTitle, chGist) ->
                if (idx > 0) append(',')
                append("{\"title\":").append(jsonEsc(chTitle.take(40)))
                    .append(",\"gist\":").append(jsonEsc(chGist.take(100))).append('}')
            }
            append(']')
        }
        learner?.let { append(",\"learner\":").append(jsonEsc(it)) }
        append(",\"paragraphs\":[").append(entries.joinToString(",")).append("]}")
    }
    return SummaryUserPack(json, allowed)
}

/**
 * 总结包导出 Markdown（计划 M5 §3.6）：标题行 + 生成日期 + 五件套
 * （导图以代码块包裹的 TAB 树输出，人可读可改；自测题附答案与解析）。
 */
fun buildExportMd(
    bookTitle: String,
    chapterTitle: String,
    asset: ChapterAssetEntity,
    questions: List<QuizQuestion>,
    generatedAt: String,
): String = buildString {
    append("# ").append(chapterTitle).append(" · 总结包\n\n")
    append("> 书：《").append(bookTitle).append("》 ｜ 生成：").append(generatedAt)
    append(" ｜ 模型：").append(asset.model).append("\n\n")

    append("## 总结\n\n").append(asset.summaryMd.trim()).append("\n\n")
    append("## 思维导图\n\n```text\n").append(asset.mindmapTree.trim()).append("\n```\n\n")
    append("## 记忆思路\n\n").append(asset.memoryMd.trim()).append("\n\n")
    append("## 串联\n\n").append(asset.chainMd.trim()).append("\n\n")

    append("## 自测题\n\n")
    if (questions.isEmpty()) {
        append("（本包无自测题）\n")
    } else {
        questions.forEachIndexed { i, q ->
            append(i + 1).append(". [").append(typeLabelOf(q.type)).append("] ").append(q.q).append("\n")
            append("   答案：").append(q.a).append("\n")
            if (q.explain.isNotBlank()) append("   解析：").append(q.explain).append("\n")
        }
    }
}

private fun typeLabelOf(type: String) = when (type) {
    "TRUE_FALSE" -> "判断"
    "CASE" -> "案例"
    else -> "回想"
}
