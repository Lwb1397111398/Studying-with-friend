package com.studyfriend.app.data.importer

import com.studyfriend.app.data.db.DbValues

/**
 * Markdown（.md / .markdown）解析器（第 3 期多格式导入）。
 * - 解析 YAML frontmatter 的 title / author
 * - 忽略围栏代码块内的 `#` 注释，保留代码块正文
 * - 智能识别 H1 作全书标题、H2 作章（或 H1≥2 时按 H1 拆章，无标题时回退 BookParser 正则）
 * - 清洗 Markdown 粗体/斜体/链接语法，保留列表、引用、表格可读文本
 */
object MarkdownParser {

    data class ParsedMarkdown(
        val title: String?,
        val author: String?,
        val chapters: List<ParsedChapter>,
    )

    private data class MdBlock(
        val text: String,
        val headingLevel: Int? = null, // 1..6 when ATX/Setext heading
    )

    private val RE_ATX = Regex("""^\s{0,3}(#{1,6})\s+(.+?)\s*#*\s*$""")
    private val RE_SETEXT_H1 = Regex("""^\s*={3,}\s*$""")
    private val RE_SETEXT_H2 = Regex("""^\s*-{3,}\s*$""")
    private val RE_FENCE = Regex("""^\s{0,3}(```+|~~~+)(.*)$""")
    private val RE_LIST_PREFIX = Regex("""^\s{0,3}(?:[-*+]|\d+[.)])\s+(?:\[[ xX]\]\s+)?""")
    private val RE_TABLE_SEP = Regex("""^\s*\|?\s*:?-{2,}:?\s*(?:\|\s*:?-{2,}:?\s*)+\|?\s*$""")
    private val RE_IMAGE = Regex("""!\[([^\]]*)]\([^)]+\)""")
    private val RE_LINK = Regex("""\[([^\]]+)]\([^)]+\)""")
    private val RE_INLINE_CODE = Regex("""`([^`]+)`""")
    private val RE_BOLD = Regex("""(\*\*|__)(.+?)\1""")
    private val RE_ITALIC = Regex("""(?<!\w)([*_])(?=\S)(.+?)(?<=\S)\1(?!\w)""")

    fun parse(markdown: String, fallbackTitle: String? = null): ParsedMarkdown {
        val raw = markdown.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val lines = raw.split('\n')

        var idx = 0
        var fmTitle: String? = null
        var fmAuthor: String? = null
        if (lines.firstOrNull()?.trim() == "---") {
            val end = (1 until minOf(lines.size, 60)).firstOrNull {
                val t = lines[it].trim()
                t == "---" || t == "..."
            }
            if (end != null) {
                for (i in 1 until end) {
                    val line = lines[i]
                    val colon = line.indexOf(':')
                    if (colon <= 0) continue
                    val key = line.substring(0, colon).trim().lowercase()
                    val v = line.substring(colon + 1).trim().trim('"', '\'')
                    if (v.isEmpty()) continue
                    when (key) {
                        "title" -> fmTitle = v
                        "author", "creator" -> fmAuthor = v
                    }
                }
                idx = end + 1
            }
        }

        val blocks = mutableListOf<MdBlock>()
        val paraBuf = mutableListOf<String>()
        fun flushPara() {
            if (paraBuf.isEmpty()) return
            val merged = mergeMarkdownLines(paraBuf)
            paraBuf.clear()
            if (merged.isNotBlank()) blocks += MdBlock(merged, null)
        }

        var inFence = false
        var fenceMarker = ""
        val fenceBuf = mutableListOf<String>()

        while (idx < lines.size) {
            val line = lines[idx]
            val trimmed = line.trim()

            if (inFence) {
                if (trimmed.startsWith(fenceMarker)) {
                    val code = fenceBuf.joinToString("\n").trimEnd()
                    fenceBuf.clear()
                    inFence = false
                    if (code.isNotBlank()) blocks += MdBlock(code, null)
                } else {
                    fenceBuf += line
                }
                idx++
                continue
            }

            val fenceMatch = RE_FENCE.matchEntire(line)
            if (fenceMatch != null) {
                flushPara()
                inFence = true
                fenceMarker = fenceMatch.groupValues[1].take(3)
                fenceBuf.clear()
                idx++
                continue
            }

            val atx = RE_ATX.matchEntire(line)
            if (atx != null) {
                flushPara()
                val level = atx.groupValues[1].length
                val title = cleanInline(atx.groupValues[2])
                if (title.isNotBlank()) blocks += MdBlock(title, level)
                idx++
                continue
            }

            // Setext heading: single preceding text line + === or ---
            if (paraBuf.size == 1 && (RE_SETEXT_H1.matches(line) || RE_SETEXT_H2.matches(line))) {
                val heading = cleanInline(paraBuf.removeAt(0))
                val level = if (RE_SETEXT_H1.matches(line)) 1 else 2
                if (heading.isNotBlank()) blocks += MdBlock(heading, level)
                idx++
                continue
            }

            if (trimmed.isEmpty() || trimmed == "---" || trimmed == "***" || trimmed == "___") {
                flushPara()
                idx++
                continue
            }

            // 表格分隔行跳过；表格内容行单独成段行以免粘连
            if (RE_TABLE_SEP.matches(trimmed)) {
                idx++
                continue
            }
            if (trimmed.startsWith("|") && trimmed.endsWith("|") && trimmed.count { it == '|' } >= 2) {
                flushPara()
                val cells = trimmed.trim('|').split('|').map { cleanInline(it.trim()) }.filter { it.isNotEmpty() }
                if (cells.isNotEmpty()) blocks += MdBlock(cells.joinToString(" | "), null)
                idx++
                continue
            }

            // 列表项各自独立成段，避免多条 bullet 粘连成一大段
            if (RE_LIST_PREFIX.containsMatchIn(line)) {
                flushPara()
                paraBuf += line
                // 续行（缩进非空且非新列表/标题）归并给当前列表项
                while (idx + 1 < lines.size) {
                    val next = lines[idx + 1]
                    val nt = next.trim()
                    if (nt.isEmpty() || RE_ATX.matches(next) || RE_FENCE.matches(next) || RE_LIST_PREFIX.containsMatchIn(next)) break
                    if (!next.startsWith("  ") && !next.startsWith("\t")) break
                    paraBuf += nt
                    idx++
                }
                flushPara()
                idx++
                continue
            }

            paraBuf += line
            idx++
        }
        if (inFence && fenceBuf.isNotEmpty()) {
            val code = fenceBuf.joinToString("\n").trimEnd()
            if (code.isNotBlank()) blocks += MdBlock(code, null)
        }
        flushPara()

        if (blocks.isEmpty()) {
            return ParsedMarkdown(
                title = fmTitle ?: fallbackTitle,
                author = fmAuthor,
                chapters = emptyList(),
            )
        }

        val headings = blocks.mapNotNull { it.headingLevel }
        if (headings.isEmpty()) {
            // 纯文本形态的 .md：交给 BookParser 识别中文章节号
            val plain = blocks.joinToString("\n\n") { it.text }
            val chapters = BookParser.parse(plain)
            return ParsedMarkdown(
                title = fmTitle ?: fallbackTitle,
                author = fmAuthor,
                chapters = chapters,
            )
        }

        val h1Count = headings.count { it == 1 }
        val h2Count = headings.count { it == 2 }
        val h3Count = headings.count { it == 3 }

        var inferredTitle: String? = fmTitle
        var skipFirstH1Idx = -1
        val splitLevel = when {
            h1Count == 1 && h2Count >= 1 -> {
                val firstH1 = blocks.indexOfFirst { it.headingLevel == 1 }
                if (firstH1 in 0..2) {
                    if (inferredTitle.isNullOrBlank()) inferredTitle = blocks[firstH1].text
                    skipFirstH1Idx = firstH1
                }
                2
            }
            h1Count >= 1 -> 1
            h2Count >= 1 -> 2
            else -> headings.minOrNull() ?: 3
        }

        val chapters = mutableListOf<ParsedChapter>()
        var curTitle: String? = null
        val curParas = mutableListOf<ParsedPara>()
        fun flushChapter() {
            if (curParas.isNotEmpty()) {
                chapters += ParsedChapter(
                    title = curTitle ?: "开篇",
                    paras = curParas.toList(),
                )
                curParas.clear()
            } else if (curTitle != null && splitLevel <= h3Count + h2Count + h1Count) {
                // 空标题后面立刻跟下一级标题的情况暂留标题名等待内容；仅文档末尾孤章才舍弃空块
            }
        }

        blocks.forEachIndexed { i, b ->
            if (i == skipFirstH1Idx) return@forEachIndexed
            if (b.headingLevel != null && b.headingLevel <= splitLevel) {
                flushChapter()
                curTitle = b.text
            } else {
                curParas += ParsedPara(text = b.text, role = DbValues.ROLE_BODY, pageNo = null)
            }
        }
        flushChapter()

        // 若所有正文都被标题带过或仅有空章，保底单章
        if (chapters.isEmpty()) {
            val allParas = blocks.filterIndexed { i, _ -> i != skipFirstH1Idx }
                .map { ParsedPara(it.text, DbValues.ROLE_BODY, null) }
            if (allParas.isNotEmpty()) {
                chapters += ParsedChapter(title = inferredTitle ?: fallbackTitle ?: "全文", paras = allParas, blindCut = true)
            }
        }

        return ParsedMarkdown(
            title = inferredTitle ?: fallbackTitle,
            author = fmAuthor,
            chapters = chapters,
        )
    }

    private fun mergeMarkdownLines(rawLines: List<String>): String {
        val cleaned = rawLines.map { line ->
            val noQuote = line.trimStart().removePrefix(">").trimStart()
            val listMatch = RE_LIST_PREFIX.find(noQuote)
            val body = if (listMatch != null) "• " + noQuote.substring(listMatch.range.last + 1) else noQuote
            cleanInline(body)
        }.filter { it.isNotBlank() }
        return BookParser.softMerge(cleaned)
    }

    internal fun cleanInline(raw: String): String {
        var s = raw
        s = RE_IMAGE.replace(s) { m ->
            val alt = m.groupValues[1].trim()
            if (alt.isNotEmpty()) "[图：$alt]" else ""
        }
        s = RE_LINK.replace(s) { it.groupValues[1] }
        s = RE_INLINE_CODE.replace(s) { it.groupValues[1] }
        s = RE_BOLD.replace(s) { it.groupValues[2] }
        s = RE_ITALIC.replace(s) { it.groupValues[2] }
        return s.replace(Regex("""\\([\\`*_{}\[\]()#+\-.!>])"""), "$1").trim()
    }
}
