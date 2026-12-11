package com.studyfriend.app.data.study

import com.studyfriend.app.data.db.StudyDatabase

/**
 * 跨书「同词对照」聚合（第 3 期学习闭环）：
 * 从全库已粗读/已总结章节的 keyTermsJson 中查找同一术语在不同书籍/章节里的白话释义，
 * 帮助对比民商法/社科/跨学科同一概念在不同教材语境中的微妙差别。
 */
object TermComparison {

    data class Match(
        val bookId: Long,
        val bookTitle: String,
        val bookAuthor: String,
        val bookSubject: String,
        val chapterId: Long,
        val chapterTitle: String,
        val chapterIdx: Int,
        val term: String,
        val plain: String,
        val exactMatch: Boolean,
    )

    suspend fun compareAcrossBooks(db: StudyDatabase, rawQuery: String): List<Match> {
        val q = rawQuery.trim()
        if (q.isEmpty()) return emptyList()
        val rows = db.studyLoopDao().searchTermsCrossBook(q)
        val normalizedQ = normalizeKey(q)
        val matches = mutableListOf<Match>()
        val seen = HashSet<String>()

        for (row in rows) {
            val decoded = KeyTermsCodec.decode(row.keyTermsJson)
            for (tp in decoded) {
                val termLower = tp.term.lowercase()
                val qLower = q.lowercase()
                val exact = normalizeKey(tp.term) == normalizedQ || termLower == qLower
                val partial = exact || termLower.contains(qLower) || qLower.contains(termLower)
                if (!partial) continue
                val dedupeKey = "${row.bookId}:${row.chapterId}:${tp.term}"
                if (seen.add(dedupeKey)) {
                    matches += Match(
                        bookId = row.bookId,
                        bookTitle = row.bookTitle,
                        bookAuthor = row.bookAuthor,
                        bookSubject = row.bookSubject,
                        chapterId = row.chapterId,
                        chapterTitle = row.chapterTitle,
                        chapterIdx = row.chapterIdx,
                        term = tp.term,
                        plain = tp.plain,
                        exactMatch = exact,
                    )
                }
            }
        }
        return matches.sortedWith(
            compareByDescending<Match> { it.exactMatch }
                .thenBy { it.bookId }
                .thenBy { it.chapterIdx },
        )
    }

    private fun normalizeKey(s: String): String = s.replace(Regex("\\s+"), "").lowercase()
}
