package com.studyfriend.app.data.study

import com.studyfriend.app.data.db.BookChapterAnalysisRow
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.DbValues

/** 书架单本书的 AI 分析完成度徽标 */
enum class BookAnalysisBadge {
    /** 导入中或无有效正文章节 */
    NONE,
    /** 尚未开始任何分析 */
    UNANALYZED,
    /** 已完成部分章（或全章已总结但缺全书总览） */
    PARTIAL,
    /** 全部目标正文章已分析且（<2 章或已有最新全书总览） */
    ANALYZED,
}

/** 书架单本书的分析进度汇总（只读计算，与 [BookAnalysisScope] 同源） */
data class BookAnalysisSummary(
    val bookId: Long,
    val targetChapters: Int,
    val summarizedChapters: Int,
    val roughChapters: Int,
    val hasOverview: Boolean,
    val badge: BookAnalysisBadge,
) {
    val needsAnalysis: Boolean
        get() = badge == BookAnalysisBadge.UNANALYZED || badge == BookAnalysisBadge.PARTIAL
}

/**
 * 纯函数：根据书架列表与全库 level=1 章节投影计算每本书的分析状态。
 * 严格沿用 [BookAnalysisScope.plan] 排除开篇、目录、后置件及 <50 字残章，
 * 与一键分析真正要跑的目标章节完全对齐。
 */
fun computeShelfAnalysisStatus(
    books: List<BookEntity>,
    rows: List<BookChapterAnalysisRow>,
): Map<Long, BookAnalysisSummary> {
    if (books.isEmpty()) return emptyMap()
    val rowsByBook = rows.groupBy { it.bookId }
    val out = LinkedHashMap<Long, BookAnalysisSummary>(books.size)
    for (book in books) {
        if (book.status != DbValues.BOOK_READY) {
            out[book.id] = BookAnalysisSummary(book.id, 0, 0, 0, false, BookAnalysisBadge.NONE)
            continue
        }
        val chRows = rowsByBook[book.id].orEmpty().sortedBy { it.idx }
        if (chRows.isEmpty()) {
            out[book.id] = BookAnalysisSummary(book.id, 0, 0, 0, false, BookAnalysisBadge.NONE)
            continue
        }
        val plan = BookAnalysisScope.plan(
            chRows.map { it.title },
            chRows.map { it.chars },
        )
        if (plan.targets.isEmpty()) {
            out[book.id] = BookAnalysisSummary(book.id, 0, 0, 0, false, BookAnalysisBadge.NONE)
            continue
        }
        val targets = plan.targets.map { chRows[it] }
        val summarized = targets.count {
            SummaryPlanner.isCurrentSummary(it.assetPromptVersion) && it.assetSummaryPresent
        }
        val rough = targets.count { it.hasGist }
        val hasOverview = OverviewCodec.decode(book.overviewJson)?.promptVersion == OverviewCodec.VERSION
        val badge = when {
            summarized == targets.size && (targets.size < 2 || hasOverview) -> BookAnalysisBadge.ANALYZED
            summarized == 0 && rough == 0 -> BookAnalysisBadge.UNANALYZED
            else -> BookAnalysisBadge.PARTIAL
        }
        out[book.id] = BookAnalysisSummary(
            bookId = book.id,
            targetChapters = targets.size,
            summarizedChapters = summarized,
            roughChapters = rough,
            hasOverview = hasOverview,
            badge = badge,
        )
    }
    return out
}
