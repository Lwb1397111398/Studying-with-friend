package com.studyfriend.app.data.sync

import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.ParagraphEntity
import java.security.MessageDigest

/**
 * 同步稳定键工具（纯函数）：
 * 保证同一本书在不同设备（即使本机 bookId/chapterId/paraId 不同或改过书名）也能精准对齐。
 */
object SyncBookKey {

    /** 墓碑默认保留天数（90 天） */
    const val TOMBSTONE_TTL_MS = 90L * 24L * 3600L * 1000L

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun md5Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    /**
     * 计算书籍确定性内容指纹（前 16 位 hex，全 ASCII 安全用于路径）：
     * 基于 sourceType 与排序后正文章（level=1）的序/首段前缀/总段数生成；
     * 空书兜底采用 title + author + createdAt。
     */
    fun computeBookSyncKey(
        book: BookEntity,
        chapters: List<ChapterEntity>,
        paragraphsByChapterId: Map<Long, List<ParagraphEntity>>,
    ): String {
        val level1 = chapters.filter { it.level == 1 }.sortedBy { it.idx }
        val sb = StringBuilder()
        sb.append(book.sourceType).append('|')
        if (level1.isEmpty()) {
            sb.append(book.title).append('|').append(book.author).append('|').append(book.createdAt)
        } else {
            val totalParas = level1.sumOf { paragraphsByChapterId[it.id]?.size ?: 0 }
            sb.append(level1.size).append('|').append(totalParas).append('|')
            level1.take(8).forEach { ch ->
                val paras = paragraphsByChapterId[ch.id].orEmpty().sortedBy { it.idx }
                val firstText = paras.firstOrNull { it.text.isNotBlank() }?.text.orEmpty()
                    .replace(Regex("\\s+"), "").take(64)
                sb.append(ch.idx).append(':').append(paras.size).append(':').append(firstText).append(';')
            }
        }
        return sha256Hex(sb.toString()).take(16)
    }

    fun bookmarkKey(chapterIdx: Int, paraIdx: Int): String = "$chapterIdx:$paraIdx"

    fun memoKey(
        chapterIdx: Int,
        paraIdx: Int,
        kind: String,
        createdAt: Long,
        quote: String,
    ): String {
        val qHash = sha256Hex(quote.take(64)).take(8)
        return "$chapterIdx:$paraIdx:$kind:$createdAt:$qHash"
    }

    fun reviewItemKey(chapterIdx: Int, itemType: String, title: String): String =
        "$chapterIdx|$itemType|$title"

    fun quizAttemptKey(chapterIdx: Int, source: String, qIndex: Int, createdAt: Long): String =
        "$chapterIdx|$source|$qIndex|$createdAt"

    fun qaKey(chapterIdx: Int, question: String, createdAt: Long): String =
        "$chapterIdx|${sha256Hex(question).take(10)}|$createdAt"

    fun recallKey(chapterIdx: Int, createdAt: Long, recallText: String): String =
        "$chapterIdx|$createdAt|${sha256Hex(recallText).take(10)}"
}
