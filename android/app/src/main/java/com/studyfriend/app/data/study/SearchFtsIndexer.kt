package com.studyfriend.app.data.study

import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.FtsTokenizer
import com.studyfriend.app.data.db.ParaMemoEntity
import com.studyfriend.app.data.db.SearchFtsEntity
import com.studyfriend.app.data.db.SearchFtsHit
import com.studyfriend.app.data.db.StudyDatabase

/**
 * 全要素跨书检索 FTS4 索引构建与查询器（第 3 期）：
 * 覆盖正文段落 / AI 讲解 / 读者批注与存疑 / 章末总结与记忆串联 / 术语解释 / 随手问历史 / 自测题库。
 */
object SearchFtsIndexer {

    const val ELEM_PARA = "PARA"
    const val ELEM_NOTE = "NOTE"
    const val ELEM_MEMO = "MEMO"
    const val ELEM_DOUBT = "DOUBT"
    const val ELEM_SUMMARY = "SUMMARY"
    const val ELEM_TERM = "TERM"
    const val ELEM_QA = "QA"
    const val ELEM_QUESTION = "QUESTION"

    fun labelOf(elemType: String): String = when (elemType) {
        ELEM_PARA -> "原文"
        ELEM_NOTE -> "讲解"
        ELEM_MEMO -> "批注"
        ELEM_DOUBT -> "存疑"
        ELEM_SUMMARY -> "总结"
        ELEM_TERM -> "术语"
        ELEM_QA -> "问答"
        ELEM_QUESTION -> "题目"
        else -> "内容"
    }

    suspend fun ensureAllIndexed(db: StudyDatabase) {
        val books = db.backupDao().allBooks().filter { it.status == DbValues.BOOK_READY }
        if (books.isEmpty()) return
        val indexed = db.searchFtsDao().indexedBookIds().toSet()
        for (book in books) {
            if (book.id !in indexed) {
                rebuildBook(db, book.id)
            }
        }
    }

    suspend fun rebuildBook(db: StudyDatabase, bookId: Long) {
        val book = db.bookDao().get(bookId) ?: return
        val chapters = db.chapterDao().byBook(bookId).sortedBy { it.idx }
        val chapterById = chapters.associateBy { it.id }
        val entries = mutableListOf<SearchFtsEntity>()

        for (ch in chapters) {
            val paras = db.paragraphDao().byChapter(ch.id)
            val paraIdxById = paras.associate { it.id to it.idx }

            // 1. 段落正文
            for (p in paras) {
                if (p.role == DbValues.ROLE_TOC || p.text.isBlank()) continue
                entries += SearchFtsEntity(
                    bookId = book.id,
                    chapterId = ch.id,
                    paraIdx = p.idx,
                    elemType = ELEM_PARA,
                    targetId = p.id,
                    bookTitle = book.title,
                    title = ch.title,
                    snippet = p.text.replace('\n', ' ').trim().take(120),
                    tokens = FtsTokenizer.tokenizeJoined(ch.title, p.text),
                )
            }

            // 2. 术语解释
            for (tp in KeyTermsCodec.decode(ch.keyTermsJson)) {
                entries += SearchFtsEntity(
                    bookId = book.id,
                    chapterId = ch.id,
                    paraIdx = 0,
                    elemType = ELEM_TERM,
                    targetId = ch.id,
                    bookTitle = book.title,
                    title = "${ch.title} · 术语「${tp.term}」",
                    snippet = "${tp.term}：${tp.plain}".take(120),
                    tokens = FtsTokenizer.tokenizeJoined(tp.term, tp.plain),
                )
            }

            // 3. AI 讲解卡
            val notes = db.paraNoteDao().byChapterOnce(ch.id)
            for (n in notes) {
                val anchorId = ParaIdsCodec.decode(n.paraIds).firstOrNull()
                val pIdx = anchorId?.let { paraIdxById[it] } ?: 0
                val bodyPreview = n.friendly.replace('\n', ' ').trim().take(120)
                entries += SearchFtsEntity(
                    bookId = book.id,
                    chapterId = ch.id,
                    paraIdx = pIdx,
                    elemType = ELEM_NOTE,
                    targetId = n.id,
                    bookTitle = book.title,
                    title = n.title.ifBlank { ch.title },
                    snippet = bodyPreview,
                    tokens = FtsTokenizer.tokenizeJoined(n.title, n.friendly, n.analogy, n.memoryHook, n.keyPointsJson),
                )
            }

            // 4. 章末总结 & 自测题
            val asset = db.chapterAssetDao().byChapter(ch.id)
            if (asset != null) {
                if (asset.summaryMd.isNotBlank() || asset.memoryMd.isNotBlank() || asset.chainMd.isNotBlank()) {
                    entries += SearchFtsEntity(
                        bookId = book.id,
                        chapterId = ch.id,
                        paraIdx = 0,
                        elemType = ELEM_SUMMARY,
                        targetId = ch.id,
                        bookTitle = book.title,
                        title = "${ch.title} · 章末总结",
                        snippet = asset.summaryMd.replace('\n', ' ').trim().take(120),
                        tokens = FtsTokenizer.tokenizeJoined(ch.title, asset.summaryMd, asset.memoryMd, asset.chainMd),
                    )
                }
                QuizCodec.decode(asset.quizJson).forEachIndexed { qIdx, q ->
                    entries += SearchFtsEntity(
                        bookId = book.id,
                        chapterId = ch.id,
                        paraIdx = qIdx,
                        elemType = ELEM_QUESTION,
                        targetId = ch.id,
                        bookTitle = book.title,
                        title = "${ch.title} · 自测第${qIdx + 1}题",
                        snippet = "${q.q} | ${q.a}".replace('\n', ' ').take(120),
                        tokens = FtsTokenizer.tokenizeJoined(q.q, q.a, q.explain),
                    )
                }
            }
        }

        // 5. 读者批注与存疑
        for (m in db.studyLoopDao().memosByBookOnce(book.id)) {
            val chTitle = chapterById[m.chapterId]?.title.orEmpty()
            val isDoubt = m.kind == ParaMemoEntity.KIND_DOUBT
            val preview = buildString {
                if (m.quote.isNotBlank()) append("「").append(m.quote.take(40)).append("」 ")
                if (m.text.isNotBlank()) append(m.text)
                if (!m.aiAnswer.isNullOrBlank()) append(" → ").append(m.aiAnswer)
            }.trim().take(120)
            entries += SearchFtsEntity(
                bookId = book.id,
                chapterId = m.chapterId,
                paraIdx = m.paraIdx,
                elemType = if (isDoubt) ELEM_DOUBT else ELEM_MEMO,
                targetId = m.id,
                bookTitle = book.title,
                title = "$chTitle · ${if (isDoubt) "存疑" else "批注"}",
                snippet = preview.ifBlank { m.quote.take(120) },
                tokens = FtsTokenizer.tokenizeJoined(m.quote, m.text, m.aiAnswer),
            )
        }

        // 6. 随手问历史
        for (q in db.studyLoopDao().qaByBookOnce(book.id)) {
            entries += SearchFtsEntity(
                bookId = book.id,
                chapterId = q.chapterId,
                paraIdx = 0,
                elemType = ELEM_QA,
                targetId = q.id,
                bookTitle = book.title,
                title = "${q.chapterTitle} · 随手问",
                snippet = "${q.question} → ${q.answer}".replace('\n', ' ').take(120),
                tokens = FtsTokenizer.tokenizeJoined(q.quote, q.myGuess, q.question, q.answer),
            )
        }

        db.searchFtsDao().deleteByBook(book.id)
        if (entries.isNotEmpty()) {
            // 分批写入避免单次 SQL bind 参数过多
            entries.chunked(250).forEach { chunk ->
                db.searchFtsDao().insertAll(chunk)
            }
        }
    }

    suspend fun search(
        db: StudyDatabase,
        rawQuery: String,
        bookId: Long? = null,
        ensureIndexed: Boolean = true,
        limit: Int = 80,
    ): List<SearchFtsHit> {
        val match = FtsTokenizer.buildMatchQuery(rawQuery) ?: return emptyList()
        if (ensureIndexed) ensureAllIndexed(db)
        return if (bookId != null && bookId > 0L) {
            db.searchFtsDao().searchByBook(bookId, match, limit)
        } else {
            db.searchFtsDao().searchAll(match, limit)
        }
    }
}
