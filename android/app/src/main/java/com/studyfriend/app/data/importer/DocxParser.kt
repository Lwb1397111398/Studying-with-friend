package com.studyfriend.app.data.importer

import com.studyfriend.app.data.db.DbValues
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Word（.docx）零重型依赖解析器（第 3 期多格式导入）。
 * 纯 JDK ZipInputStream + DOM XML 实现：
 * - 读取 docProps/core.xml 获取标题/作者
 * - 解析 word/styles.xml 样式映射，识别 Heading1/2/3、中文「标题 1/2/3」与 outlineLvl 大纲级别
 * - 提取 word/document.xml 段落与表格，内联 word/footnotes.xml 脚注
 * - 无大纲标题时自动回退 BookParser 按中文章节正则切分
 */
object DocxParser {

    private const val MAX_ENTRY_BYTES = 24 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 64 * 1024 * 1024

    data class ParsedDocx(
        val title: String?,
        val author: String?,
        val chapters: List<ParsedChapter>,
    )

    private data class DocBlock(
        val text: String,
        val headingLevel: Int? = null,
    )

    fun parse(input: InputStream, fallbackTitle: String? = null): ParsedDocx =
        parse(input.readBytes(), fallbackTitle)

    fun parse(bytes: ByteArray, fallbackTitle: String? = null): ParsedDocx {
        val entries = unzipEntries(bytes)
        val docXml = entries["word/document.xml"]
            ?: throw IllegalArgumentException("未找到 Word 正文，请确认是有效的 .docx 文件（暂不支持旧版 .doc）")

        val (coreTitle, coreAuthor) = entries["docProps/core.xml"]?.let(::parseCoreProps) ?: (null to null)
        val styleLevels = entries["word/styles.xml"]?.let(::parseStyles).orEmpty()
        val footnotes = entries["word/footnotes.xml"]?.let(::parseFootnotes).orEmpty()

        val doc = parseXml(docXml)
        val body = findFirstLocal(doc.documentElement, "body")
            ?: throw IllegalArgumentException("Word 文档结构不完整")

        val blocks = mutableListOf<DocBlock>()
        var child = body.firstChild
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE) {
                val el = child as Element
                when (el.localOrNodeName()) {
                    "p" -> parseParagraph(el, styleLevels, footnotes)?.let { blocks += it }
                    "tbl" -> parseTable(el, footnotes, blocks)
                }
            }
            child = child.nextSibling
        }

        if (blocks.isEmpty()) {
            return ParsedDocx(coreTitle ?: fallbackTitle, coreAuthor, emptyList())
        }

        val chapters = buildChapters(blocks, coreTitle ?: fallbackTitle)
        return ParsedDocx(
            title = coreTitle ?: fallbackTitle,
            author = coreAuthor,
            chapters = chapters,
        )
    }

    private fun buildChapters(blocks: List<DocBlock>, fallbackTitle: String?): List<ParsedChapter> {
        val levels = blocks.mapNotNull { it.headingLevel }
        if (levels.isEmpty()) {
            val raw = blocks.joinToString("\n\n") { it.text }
            return BookParser.parse(raw)
        }

        val h1Count = levels.count { it == 1 }
        val h2Count = levels.count { it == 2 }
        var skipFirstH1 = -1
        val splitLevel = when {
            h1Count == 1 && h2Count >= 1 -> {
                val idx = blocks.indexOfFirst { it.headingLevel == 1 }
                if (idx in 0..2) skipFirstH1 = idx
                2
            }
            h1Count >= 1 -> 1
            h2Count >= 1 -> 2
            else -> levels.minOrNull() ?: 3
        }

        val out = mutableListOf<ParsedChapter>()
        var curTitle: String? = null
        val curParas = mutableListOf<ParsedPara>()
        fun flush() {
            if (curParas.isNotEmpty()) {
                out += ParsedChapter(title = curTitle ?: "开篇", paras = curParas.toList())
                curParas.clear()
            }
        }

        blocks.forEachIndexed { idx, b ->
            if (idx == skipFirstH1) return@forEachIndexed
            if (b.headingLevel != null && b.headingLevel <= splitLevel) {
                flush()
                curTitle = b.text
            } else {
                curParas += ParsedPara(text = b.text, role = DbValues.ROLE_BODY, pageNo = null)
            }
        }
        flush()

        if (out.isEmpty()) {
            val allParas = blocks.filterIndexed { i, _ -> i != skipFirstH1 }
                .map { ParsedPara(it.text, DbValues.ROLE_BODY, null) }
            if (allParas.isNotEmpty()) {
                out += ParsedChapter(title = fallbackTitle ?: "全文", paras = allParas, blindCut = true)
            }
        }
        return out
    }

    private fun parseCoreProps(xml: ByteArray): Pair<String?, String?> = try {
        val doc = parseXml(xml)
        val title = findFirstLocal(doc.documentElement, "title")?.textContent?.trim()?.takeIf { it.isNotEmpty() }
        val creator = findFirstLocal(doc.documentElement, "creator")?.textContent?.trim()?.takeIf { it.isNotEmpty() }
        title to creator
    } catch (_: Exception) {
        null to null
    }

    private fun parseStyles(xml: ByteArray): Map<String, Int> {
        val map = mutableMapOf<String, Int>()
        return try {
            val doc = parseXml(xml)
            val list = doc.getElementsByTagName("*")
            for (i in 0 until list.length) {
                val el = list.item(i) as? Element ?: continue
                if (el.localOrNodeName() != "style") continue
                if (el.attrLocal("type") != "paragraph") continue
                val styleId = el.attrLocal("styleId") ?: continue
                val name = findFirstLocal(el, "name")?.attrLocal("val").orEmpty()
                val pPr = findFirstLocal(el, "pPr")
                val outline = pPr?.let { findFirstLocal(it, "outlineLvl")?.attrLocal("val")?.toIntOrNull() }
                val level = headingLevelFrom(outline, name, styleId)
                if (level != null) map[styleId] = level
            }
            map
        } catch (_: Exception) {
            map
        }
    }

    private fun parseFootnotes(xml: ByteArray): Map<String, String> {
        val map = mutableMapOf<String, String>()
        try {
            val doc = parseXml(xml)
            val list = doc.getElementsByTagName("*")
            for (i in 0 until list.length) {
                val el = list.item(i) as? Element ?: continue
                if (el.localOrNodeName() != "footnote") continue
                val type = el.attrLocal("type")
                if (type == "separator" || type == "continuationSeparator") continue
                val id = el.attrLocal("id") ?: continue
                val parts = mutableListOf<String>()
                var child = el.firstChild
                while (child != null) {
                    if (child.nodeType == Node.ELEMENT_NODE && (child as Element).localOrNodeName() == "p") {
                        val t = extractRunText(child, emptyMap()).trim()
                        if (t.isNotEmpty()) parts += t
                    }
                    child = child.nextSibling
                }
                val joined = parts.joinToString(" ").trim()
                if (joined.isNotEmpty()) map[id] = joined
            }
        } catch (_: Exception) {
            // 脚注解析容错：不影响正文
        }
        return map
    }

    private fun parseParagraph(
        p: Element,
        styleLevels: Map<String, Int>,
        footnotes: Map<String, String>,
    ): DocBlock? {
        val pPr = findFirstLocal(p, "pPr")
        val styleId = pPr?.let { findFirstLocal(it, "pStyle")?.attrLocal("val") }
        val directOutline = pPr?.let { findFirstLocal(it, "outlineLvl")?.attrLocal("val")?.toIntOrNull() }
        val headingLevel = headingLevelFrom(directOutline, null, styleId, styleLevels)

        val inlineNotes = mutableListOf<String>()
        val rawText = extractRunText(p, footnotes, inlineNotes).trim()
        if (rawText.isEmpty()) return null
        val finalText = if (inlineNotes.isEmpty() || headingLevel != null) {
            rawText
        } else {
            rawText + "\n" + inlineNotes.joinToString("\n")
        }
        return DocBlock(text = finalText, headingLevel = headingLevel)
    }

    private fun parseTable(
        tbl: Element,
        footnotes: Map<String, String>,
        out: MutableList<DocBlock>,
    ) {
        var child = tbl.firstChild
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE && (child as Element).localOrNodeName() == "tr") {
                val rowCells = mutableListOf<String>()
                var cell = child.firstChild
                while (cell != null) {
                    if (cell.nodeType == Node.ELEMENT_NODE && (cell as Element).localOrNodeName() == "tc") {
                        val cellParts = mutableListOf<String>()
                        var pNode = cell.firstChild
                        while (pNode != null) {
                            if (pNode.nodeType == Node.ELEMENT_NODE && (pNode as Element).localOrNodeName() == "p") {
                                val t = extractRunText(pNode, footnotes).trim()
                                if (t.isNotEmpty()) cellParts += t
                            }
                            pNode = pNode.nextSibling
                        }
                        val joined = cellParts.joinToString(" ")
                        if (joined.isNotBlank()) rowCells += joined
                    }
                    cell = cell.nextSibling
                }
                if (rowCells.isNotEmpty()) out += DocBlock(rowCells.joinToString(" | "), null)
            }
            child = child.nextSibling
        }
    }

    private fun extractRunText(
        node: Node,
        footnotes: Map<String, String>,
        collectedFootnotes: MutableList<String>? = null,
    ): String {
        val sb = StringBuilder()
        fun walk(cur: Node) {
            if (cur.nodeType == Node.ELEMENT_NODE) {
                val el = cur as Element
                when (el.localOrNodeName()) {
                    // 忽略修订删除线文本与属性子树
                    "delText", "pPr", "rPr", "sectPr", "instrText" -> return
                    "t" -> {
                        sb.append(el.textContent)
                        return
                    }
                    "tab" -> {
                        sb.append(' ')
                        return
                    }
                    "br", "cr" -> {
                        sb.append('\n')
                        return
                    }
                    "footnoteReference" -> {
                        val id = el.attrLocal("id")
                        if (id != null) {
                            val note = footnotes[id]
                            if (note != null) {
                                sb.append("[注$id]")
                                collectedFootnotes?.add("〔注$id〕$note")
                            }
                        }
                        return
                    }
                }
            }
            var c = cur.firstChild
            while (c != null) {
                walk(c)
                c = c.nextSibling
            }
        }
        walk(node)
        return sb.toString()
    }

    private fun headingLevelFrom(
        outlineLvl: Int?,
        styleName: String?,
        styleId: String?,
        styleMap: Map<String, Int> = emptyMap(),
    ): Int? {
        if (outlineLvl != null && outlineLvl in 0..5) return outlineLvl + 1
        if (styleId != null) {
            styleMap[styleId]?.let { return it }
        }
        for (candidate in listOfNotNull(styleName, styleId)) {
            val lower = candidate.trim().lowercase()
            if (lower == "title" || lower == "标题" || lower == "主标题") return 1
            val m = Regex("""^(?:heading|标题)\s*([1-6])$""").matchEntire(lower)
            if (m != null) return m.groupValues[1].toInt()
        }
        return null
    }

    private fun unzipEntries(bytes: ByteArray): Map<String, ByteArray> {
        val wanted = setOf(
            "word/document.xml",
            "word/styles.xml",
            "word/footnotes.xml",
            "docProps/core.xml",
        )
        val out = mutableMapOf<String, ByteArray>()
        var total = 0L
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            val buf = ByteArray(8192)
            while (entry != null) {
                if (!entry.isDirectory && entry.name in wanted) {
                    val bos = ByteArrayOutputStream()
                    var entryBytes = 0L
                    while (true) {
                        val n = zis.read(buf)
                        if (n <= 0) break
                        entryBytes += n
                        total += n
                        if (entryBytes > MAX_ENTRY_BYTES || total > MAX_TOTAL_BYTES) {
                            throw IllegalArgumentException("Word 文档体积过大或结构异常")
                        }
                        bos.write(buf, 0, n)
                    }
                    out[entry.name] = bos.toByteArray()
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return out
    }

    private fun parseXml(bytes: ByteArray): Document {
        val dbf = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        return dbf.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
    }

    private fun Element.localOrNodeName(): String =
        localName ?: nodeName.substringAfter(':')

    private fun Element.attrLocal(name: String): String? {
        val attrs = attributes
        for (i in 0 until attrs.length) {
            val a = attrs.item(i)
            val ln = a.localName ?: a.nodeName.substringAfter(':')
            if (ln == name) return a.nodeValue
        }
        return null
    }

    private fun findFirstLocal(parent: Element, localName: String): Element? {
        val list = parent.childNodes
        for (i in 0 until list.length) {
            val n = list.item(i)
            if (n.nodeType == Node.ELEMENT_NODE && (n as Element).localOrNodeName() == localName) {
                return n
            }
        }
        return null
    }
}
