package com.studyfriend.app.data.study

import com.studyfriend.app.data.db.BookChapterAnalysisRow
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.DbValues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 书架分析完成度判定纯函数单测 */
class BookAnalysisStatusTest {

    private fun book(id: Long, status: String = DbValues.BOOK_READY, overview: String? = null) = BookEntity(
        id = id, title = "书$id", author = "作者", sourceType = "TXT", filePath = "",
        status = status, totalChapters = 2, overviewJson = overview, createdAt = 1L, updatedAt = 1L,
    )

    private fun row(
        bookId: Long,
        chId: Long,
        idx: Int,
        title: String,
        hasGist: Boolean = false,
        assetVer: String? = null,
        summaryPresent: Boolean = false,
        chars: Int = 500,
    ) = BookChapterAnalysisRow(
        bookId = bookId, chapterId = chId, idx = idx, title = title,
        hasGist = hasGist, assetPromptVersion = assetVer, assetSummaryPresent = summaryPresent, chars = chars,
    )

    @Test
    fun classifiesUnanalyzedPartialAnalyzedAndNoneCorrectly() {
        val validOverview = OverviewCodec.encode(
            OverviewPayload("总览", "树", "主线", OverviewCodec.VERSION, "m", 1L),
        )
        val books = listOf(
            book(1L), // 2 正文章全未动
            book(2L), // 第1章已总结、第2章未动
            book(3L), // 2 正文章全总结，但缺总览 -> 仍为 PARTIAL
            book(4L, overview = validOverview), // 2 正文章全总结 + 有总览 -> ANALYZED
            book(5L), // 仅 1 正文章，已总结无总览（门控 <2 章不出总览）-> ANALYZED
            book(6L, status = "IMPORTING"), // 导入中 -> NONE
            book(7L), // 只有目录和参考文献 -> NONE
        )
        val rows = listOf(
            row(1L, 10, 0, "目录", chars = 200),
            row(1L, 11, 1, "第一章 总论"),
            row(1L, 12, 2, "第二章 物权"),

            row(2L, 21, 0, "第一章", hasGist = true, assetVer = SummaryPlanner.SUMMARY_VERSION, summaryPresent = true),
            row(2L, 22, 1, "第二章"),

            row(3L, 31, 0, "第一章", hasGist = true, assetVer = SummaryPlanner.SUMMARY_VERSION, summaryPresent = true),
            row(3L, 32, 1, "第二章", hasGist = true, assetVer = SummaryPlanner.SUMMARY_VERSION, summaryPresent = true),

            row(4L, 41, 0, "第一章", hasGist = true, assetVer = SummaryPlanner.SUMMARY_VERSION, summaryPresent = true),
            row(4L, 42, 1, "第二章", hasGist = true, assetVer = SummaryPlanner.SUMMARY_VERSION, summaryPresent = true),

            row(5L, 51, 0, "第一章", hasGist = true, assetVer = SummaryPlanner.SUMMARY_VERSION, summaryPresent = true),

            row(6L, 61, 0, "第一章"),

            row(7L, 71, 0, "目录"),
            row(7L, 72, 1, "参考文献"),
        )

        val status = computeShelfAnalysisStatus(books, rows)
        assertEquals(BookAnalysisBadge.UNANALYZED, status[1L]!!.badge)
        assertEquals(2, status[1L]!!.targetChapters)
        assertTrue(status[1L]!!.needsAnalysis)

        assertEquals(BookAnalysisBadge.PARTIAL, status[2L]!!.badge)
        assertEquals(1, status[2L]!!.summarizedChapters)
        assertTrue(status[2L]!!.needsAnalysis)

        assertEquals(BookAnalysisBadge.PARTIAL, status[3L]!!.badge)
        assertEquals(BookAnalysisBadge.ANALYZED, status[4L]!!.badge)
        assertFalse(status[4L]!!.needsAnalysis)

        assertEquals(BookAnalysisBadge.ANALYZED, status[5L]!!.badge)
        assertEquals(BookAnalysisBadge.NONE, status[6L]!!.badge)
        assertEquals(BookAnalysisBadge.NONE, status[7L]!!.badge)
    }
}
