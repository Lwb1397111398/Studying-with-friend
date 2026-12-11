package com.studyfriend.app.data.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Markdown 解析单测 */
class MarkdownParserTest {

    @Test
    fun parse_extractsFrontmatterIgnoresCodeCommentsAndSplitsByHeadings() {
        val md = """
            ---
            title: "民法学讲义"
            author: 梁慧星
            ---

            # 民法总论

            全书导论段落，介绍民事法律关系核心。

            ## 第一章 民事权利能力

            自然人从出生时起到死亡时止，具有**民事权利能力**，详见[民法典](https://example.com)。

            ```kotlin
            # 这是代码块里的注释，不应该被切成章标题
            fun demo() {}
            ```

            - 要点一：平等原则
            - 要点二：自愿原则

            ## 第二章 民事行为能力

            | 年龄 | 能力类型 |
            | --- | --- |
            | 18周岁以上 | 完全民事行为能力人 |
        """.trimIndent()

        val parsed = MarkdownParser.parse(md, fallbackTitle = "默认名")
        assertEquals("民法学讲义", parsed.title)
        assertEquals("梁慧星", parsed.author)
        assertTrue(parsed.chapters.size >= 2)
        val joined = parsed.chapters.joinToString("\n") { it.title + ":" + it.paras.joinToString("\n") { p -> p.text } }
        assertTrue(joined.contains("民事权利能力"))
        assertFalse("代码块里 # 不应成为章节标题", parsed.chapters.any { it.title.contains("这是代码块") })
        assertTrue("链接应提取纯文本", joined.contains("民法典"))
        assertFalse(joined.contains("https://example.com"))
        assertTrue("表格行应保留可读文本", joined.contains("完全民事行为能力人"))
    }

    @Test
    fun parse_fallsBackToChineseChapterRegexWhenNoMarkdownHeadings() {
        val plainTextMd = """
            第一章 总则

            民事主体在民事活动中的法律地位一律平等。

            第二章 物权编概述

            物权是权利人依法对特定的物享有直接支配和排他的权利。
        """.trimIndent()

        val parsed = MarkdownParser.parse(plainTextMd, fallbackTitle = "物权讲义")
        assertEquals("物权讲义", parsed.title)
        assertEquals(2, parsed.chapters.size)
        assertEquals("第一章 总则", parsed.chapters[0].title)
        assertEquals("第二章 物权编概述", parsed.chapters[1].title)
    }
}
