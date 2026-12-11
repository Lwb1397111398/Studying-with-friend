package com.studyfriend.app.data.export

import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.ParaMemoEntity
import com.studyfriend.app.data.db.ParaNoteEntity
import com.studyfriend.app.data.db.StudyDatabase
import com.studyfriend.app.data.study.OverviewCodec
import com.studyfriend.app.data.study.ParaIdsCodec
import com.studyfriend.app.data.study.QuizCodec
import com.studyfriend.app.data.study.latestWrongAttempts
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 读书笔记导出（实景体验轮第六波，模板字段设计借鉴 readest「Export notes」思路）：
 * 把一本书的 AI 讲解与我的批注按「章 → 讲解 → 批注」拼成 Markdown 文件，经系统
 * 分享面板发微信/存网盘/进 Obsidian——法学生的「AI 陪读产出」离开 App 也能用的唯一出口。
 * 纯本地拼接零 AI 调用；纯字符串模板不引第三方库。
 */
internal object NotesExporter {

    /** 结果：生成与否 + 文件路径 + 统计文案（书架长按菜单 Toast/分享用） */
    data class Result(val hasContent: Boolean, val file: File?, val summary: String)

    /**
     * 生成全书 Markdown。无任何讲解与批注时返回 hasContent=false（不生成空文件）。
     * 文件落在 cacheDir/exports/（FileProvider 已开放该路径，随系统清理）。
     */
    suspend fun build(db: StudyDatabase, book: BookEntity, cacheDir: File): Result {
        val chapters = db.chapterDao().byBook(book.id).filter { it.level == 1 }.sortedBy { it.idx }
        var noteCount = 0
        var memoCount = 0
        var summaryCount = 0
        var mindmapCount = 0
        var recallCount = 0
        var wrongCount = 0
        var hasOverview = false
        val sb = StringBuilder()

        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        sb.append("# 《").append(book.title).append("》读书笔记\n\n")
        sb.append("> 导出时间 ").append(fmt.format(Date())).append(" · 生成自「读书搭子」\n\n")

        val overview = OverviewCodec.decode(book.overviewJson)
        if (overview != null && (overview.overviewMd.isNotBlank() || overview.treeText.isNotBlank() || overview.mainlineMd.isNotBlank())) {
            hasOverview = true
            sb.append("## 全书总览\n\n")
            if (overview.overviewMd.isNotBlank()) sb.append(overview.overviewMd.trim()).append("\n\n")
            if (overview.treeText.isNotBlank()) {
                sb.append("### 全书导图\n\n```\n").append(overview.treeText.trim()).append("\n```\n\n")
            }
            if (overview.mainlineMd.isNotBlank()) {
                sb.append("### 全书主线\n\n").append(overview.mainlineMd.trim()).append("\n\n")
            }
        }

        val allWrongByChapter = latestWrongAttempts(
            db.quizAttemptDao().wrongLatest().filter { it.bookId == book.id },
        ).groupBy { it.chapterId }

        for (ch in chapters) {
            val notes = db.paraNoteDao().byChapterOnce(ch.id)
            val memos = db.paraMemoDao().byChapterOnce(ch.id)
            val asset = db.chapterAssetDao().byChapter(ch.id)
            val recalls = db.recallRecordDao().byChapterOnce(ch.id)
            val wrongAttempts = allWrongByChapter[ch.id].orEmpty()
            val hasAssetContent = asset != null && (
                asset.summaryMd.isNotBlank() || asset.mindmapTree.isNotBlank() ||
                    asset.memoryMd.isNotBlank() || asset.chainMd.isNotBlank()
                )
            if (notes.isEmpty() && memos.isEmpty() && !hasAssetContent && recalls.isEmpty() && wrongAttempts.isEmpty()) continue

            // 章序号 1-based：导出是给人和笔记软件看的（App 内部 idx 0-based，章目录页
            // 显示原值；这里按阅读惯例从 1 起，顺序与章序一致）
            sb.append("## ").append(ch.idx + 1).append(". ").append(ch.title).append("\n\n")

            if (asset != null && hasAssetContent) {
                if (asset.summaryMd.isNotBlank()) {
                    summaryCount++
                    sb.append("### 章末总结\n\n").append(asset.summaryMd.trim()).append("\n\n")
                }
                if (asset.mindmapTree.isNotBlank()) {
                    mindmapCount++
                    sb.append("### 思维导图\n\n```\n").append(asset.mindmapTree.trim()).append("\n```\n\n")
                }
                if (asset.memoryMd.isNotBlank()) {
                    sb.append("### 记忆思路\n\n").append(asset.memoryMd.trim()).append("\n\n")
                }
                if (asset.chainMd.isNotBlank()) {
                    sb.append("### 串联主线\n\n").append(asset.chainMd.trim()).append("\n\n")
                }
            }

            // 段 id → 原文（paraIds 存的是 ParagraphEntity.id 全局主键，非章内 idx）
            val paraTextById: Map<Long, String> = if (notes.isNotEmpty()) {
                val paras = db.paragraphDao().byChapter(ch.id)
                paras.associate { it.id to it.text }
            } else {
                emptyMap()
            }

            if (notes.isNotEmpty()) {
                sb.append("### 讲解\n\n")
                for (n in notes) {
                    noteCount++
                    sb.append("**").append(n.title).append("**\n\n")
                    if (!n.memoryHook.isNullOrBlank()) {
                        sb.append("> 记忆锚点：").append(n.memoryHook).append("\n\n")
                    }
                    val members = ParaIdsCodec.decode(n.paraIds)
                    val quote = members.mapNotNull { paraTextById[it] }
                        .joinToString(" ") { it.trim() }
                        .take(160)
                    if (quote.isNotBlank()) {
                        sb.append("> 原文：").append(quote).append(if (paraTextById.isNotEmpty() && quote.length >= 160) "…" else "").append("\n\n")
                    }
                    sb.append(n.friendly.trim()).append("\n\n")
                    if (!n.analogy.isNullOrBlank()) {
                        sb.append("*类比：").append(n.analogy.trim()).append("*\n\n")
                    }
                }
            }

            if (memos.isNotEmpty()) {
                sb.append("### 我的批注\n\n")
                for (m in memos) {
                    memoCount++
                    val t = fmt.format(Date(m.createdAt))
                    if (m.quote.isNotBlank()) {
                        sb.append("> ").append(m.quote.replace("\n", "\n> ")).append("\n\n")
                    }
                    val prefix = if (m.kind == ParaMemoEntity.KIND_DOUBT) {
                        if (m.resolved) "[存疑·已弄懂] " else "[存疑·待解答] "
                    } else ""
                    sb.append(prefix).append(m.text.trim()).append("  \n").append("*(").append(t).append(")*\n\n")
                    if (!m.aiAnswer.isNullOrBlank()) {
                        sb.append("> AI 解答：").append(m.aiAnswer.trim().replace("\n", "\n> ")).append("\n\n")
                    }
                }
            }

            if (recalls.isNotEmpty()) {
                sb.append("### 合书复述\n\n")
                for (rec in recalls) {
                    recallCount++
                    val gradeLabel = when (rec.grade) {
                        DbValues.RECALL_GOOD -> "掌握较好"
                        DbValues.RECALL_PARTIAL -> "部分命中"
                        else -> "需再回顾"
                    }
                    sb.append("- **${rec.score} 分（$gradeLabel）** *(${fmt.format(Date(rec.createdAt))})*\n")
                    sb.append("  复述：").append(rec.recallText.replace('\n', ' ')).append("\n")
                    if (rec.feedback.isNotBlank()) {
                        sb.append("  建议：").append(rec.feedback).append("\n")
                    }
                    val missed = parseStringArray(rec.missedJson)
                    if (missed.isNotEmpty()) {
                        sb.append("  漏点：").append(missed.joinToString("；")).append("\n")
                    }
                    sb.append("\n")
                }
            }

            if (wrongAttempts.isNotEmpty()) {
                val questions = asset?.let { QuizCodec.decode(it.quizJson) }.orEmpty()
                sb.append("### 错题本\n\n")
                for (w in wrongAttempts) {
                    wrongCount++
                    val qObj = questions.getOrNull(w.qIndex)
                    val qText = qObj?.q ?: "第 ${w.qIndex + 1} 题"
                    sb.append("- **").append(qText).append("**\n")
                    if (w.answer.isNotBlank()) sb.append("  我的作答：").append(w.answer).append("\n")
                    if (qObj != null && qObj.a.isNotBlank()) sb.append("  参考答案：").append(qObj.a).append("\n")
                    if (!w.feedback.isNullOrBlank()) sb.append("  解析：").append(w.feedback).append("\n")
                    sb.append("\n")
                }
            }
        }

        if (!hasOverview && noteCount == 0 && memoCount == 0 && summaryCount == 0 && mindmapCount == 0 && recallCount == 0 && wrongCount == 0) {
            return Result(false, null, "这本书还没有讲解或批注")
        }
        val body = sb.toString().trim() + "\n"
        val dir = File(cacheDir, "exports").apply { mkdirs() }
        val file = File(dir, "读书笔记_${sanitize(book.title)}.md")
        file.writeText(body)
        val summary = buildString {
            append("讲解 $noteCount 条 · 批注 $memoCount 条")
            if (summaryCount > 0) append(" · 总结 $summaryCount 章")
            if (mindmapCount > 0) append(" · 导图 $mindmapCount 幅")
            if (recallCount > 0) append(" · 复述 $recallCount 次")
            if (wrongCount > 0) append(" · 错题 $wrongCount 道")
            if (hasOverview) append(" · 含全书总览")
        }
        return Result(true, file, summary)
    }

    private fun parseStringArray(raw: String): List<String> = try {
        Json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
            el.jsonPrimitive.content.takeIf { it.isNotBlank() }
        }
    } catch (_: Exception) {
        emptyList()
    }

    /** Windows/Android 文件名非法字符清洗（书名直接来自用户输入/导入，兜底防崩溃） */
    internal fun sanitize(title: String): String =
        title.replace(Regex("""[\\/:*?"<>|]"""), "_").take(60).ifBlank { "书" }
}
