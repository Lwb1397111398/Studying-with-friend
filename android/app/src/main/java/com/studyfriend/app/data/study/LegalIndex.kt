package com.studyfriend.app.data.study

import com.studyfriend.app.data.db.StudyDatabase

/**
 * 法律教材/判例索引器（第 3 期学习闭环）：
 * 从全书段落中自动提取：
 * 1) 法条引用（如《民法典》第311条、第577条第一款等，未署名条文自动承接就近《法律名》）；
 * 2) 司法判例与指导性案例（案号如 `(2021)最高法民终123号`、指导案例第N号、《张三诉李四案》等）。
 */
object LegalIndex {

    enum class Kind(val label: String) {
        STATUTE("法条"),
        CASE("案例"),
    }

    data class CitationHit(
        val bookId: Long,
        val chapterId: Long,
        val chapterTitle: String,
        val paraId: Long,
        val paraIdx: Int,
        val snippet: String,
    )

    data class Entry(
        val citation: String,
        val kind: Kind,
        val hits: List<CitationHit>,
    )

    private val RE_STATUTE_BOOK = Regex("""《([\u4e00-\u9fa5A-Za-z0-9·]{2,32}?(?:法|典|条例|规则|规定|解释|通则|办法|细则))》""")
    private val RE_ARTICLE = Regex(
        """(?:《([\u4e00-\u9fa5A-Za-z0-9·]{2,32})》)?(第[零一二三四五六七八九十百千万0-9]{1,8}条(?:之[零一二三四五六七八九十0-9]{1,3})?(?:第[零一二三四五六七八九十0-9]{1,3}款)?)""",
    )
    private val RE_CASE_NUMBER = Regex(
        """[（(]\d{4}[）)][\u4e00-\u9fa5A-Za-z0-9]{1,10}(?:民|刑|行|执|知|赔|破|认|立|财)?[终初再提申监核认]?第?\d{1,7}号""",
    )
    private val RE_GUIDING_CASE = Regex(
        """(?:最高人民法院)?指导性?案例第?[零一二三四五六七八九十百0-9]{1,4}号""",
    )
    private val RE_PARTY_CASE = Regex(
        """《?[\u4e00-\u9fa5·]{2,14}(?:诉|与)[\u4e00-\u9fa5·]{2,18}案》?""",
    )

    suspend fun extractForBook(db: StudyDatabase, bookId: Long): List<Entry> {
        val bookTitle = db.bookDao().get(bookId)?.title.orEmpty()
        val chapters = db.chapterDao().byBook(bookId).sortedBy { it.idx }
        val inputs = ArrayList<Pair<String, List<ParagraphRow>>>(chapters.size)
        for (ch in chapters) {
            val paras = db.paragraphDao().byChapter(ch.id)
                .filter { it.role != com.studyfriend.app.data.db.DbValues.ROLE_TOC }
                .map { ParagraphRow(bookId, ch.id, ch.title, it.id, it.idx, it.text) }
            if (paras.isNotEmpty()) inputs += ch.title to paras
        }
        return extractFromRows(bookTitle, inputs)
    }

    data class ParagraphRow(
        val bookId: Long,
        val chapterId: Long,
        val chapterTitle: String,
        val paraId: Long,
        val paraIdx: Int,
        val text: String,
    )

    internal fun extractFromRows(
        bookTitle: String,
        chapters: List<Pair<String, List<ParagraphRow>>>,
    ): List<Entry> {
        val grouped = linkedMapOf<Pair<Kind, String>, MutableList<CitationHit>>()
        val defaultLaw = RE_STATUTE_BOOK.find(bookTitle)?.groupValues?.get(1)
        var lastStatuteBook: String? = defaultLaw

        for ((_, paras) in chapters) {
            for (p in paras) {
                val text = p.text
                if (text.isBlank()) continue
                // 更新最近提到的法典名，用于识别紧邻段落中裸写的「第311条」
                RE_STATUTE_BOOK.findAll(text).forEach { m ->
                    lastStatuteBook = m.groupValues[1]
                }

                val seenInPara = HashSet<Pair<Kind, String>>()
                val hitObj = CitationHit(
                    bookId = p.bookId,
                    chapterId = p.chapterId,
                    chapterTitle = p.chapterTitle,
                    paraId = p.paraId,
                    paraIdx = p.paraIdx,
                    snippet = p.text.replace('\n', ' ').trim().take(120),
                )

                for (m in RE_ARTICLE.findAll(text)) {
                    val explicitLaw = m.groupValues[1].takeIf { it.isNotBlank() }
                    val lawName = explicitLaw ?: lastStatuteBook
                    val articlePart = normalizeDigits(m.groupValues[2])
                    val keyText = if (!lawName.isNullOrBlank()) "《$lawName》$articlePart" else articlePart
                    val key = Kind.STATUTE to keyText
                    if (seenInPara.add(key)) {
                        grouped.getOrPut(key) { mutableListOf() } += hitObj
                    }
                }

                for (re in listOf(RE_CASE_NUMBER, RE_GUIDING_CASE, RE_PARTY_CASE)) {
                    for (m in re.findAll(text)) {
                        val citation = m.value.trim()
                        val key = Kind.CASE to citation
                        if (seenInPara.add(key)) {
                            grouped.getOrPut(key) { mutableListOf() } += hitObj
                        }
                    }
                }
            }
        }

        return grouped.entries
            .map { (k, hits) -> Entry(citation = k.second, kind = k.first, hits = hits) }
            .sortedWith(
                compareBy<Entry> { it.kind.ordinal }
                    .thenByDescending { it.hits.size }
                    .thenBy { it.citation },
            )
    }

    private fun normalizeDigits(s: String): String =
        s.replace("（", "(").replace("）", ")")
}
