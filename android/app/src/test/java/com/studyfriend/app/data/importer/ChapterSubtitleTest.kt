package com.studyfriend.app.data.importer

import com.studyfriend.app.data.db.DbValues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 章题破折号副标题归位（2026-11-29 老板装机实录《民法思维-王泽鉴2022》第五章）：
 * 「第五章 民法请求权基础体系」+ 独立块「——案例研习」→ 章题合并、副标题段删除。
 * 误伤防线同样锁定：非破折号首段、台词行（带句读）、只剩一段的章、非 BODY 段。
 */
class ChapterSubtitleTest {

    @Test
    fun subtitleTail_acceptsShortDashLine() {
        assertEquals("——案例研习", ChapterSubtitle.subtitleTail("——案例研习"))
        assertEquals("——案例研习", ChapterSubtitle.subtitleTail("  ——案例研习  "))
        // 半角连字符与横杠（OCR 变体）
        assertEquals("-案例研习", ChapterSubtitle.subtitleTail("-案例研习"))
        assertEquals("──案例研习", ChapterSubtitle.subtitleTail("──案例研习"))
    }

    @Test
    fun subtitleTail_rejectsProseAndNonDash() {
        // 不带破折号
        assertNull(ChapterSubtitle.subtitleTail("案例研习"))
        // 台词行/正文行：含句读标点
        assertNull(ChapterSubtitle.subtitleTail("——他说：这一条不能用。"))
        assertNull(ChapterSubtitle.subtitleTail("——这一点，值得注意"))
        // 以句末标点收尾
        assertNull(ChapterSubtitle.subtitleTail("——案例研习。"))
        // 空串 / 只有破折号 / 超长
        assertNull(ChapterSubtitle.subtitleTail(null))
        assertNull(ChapterSubtitle.subtitleTail(""))
        assertNull(ChapterSubtitle.subtitleTail("——"))
        assertNull(ChapterSubtitle.subtitleTail("——" + "案例研习的思考方法与论证结构演示说明文字".repeat(2)))
    }

    @Test
    fun mergedTitle_joinsWhenRulesPass() {
        assertEquals(
            "第五章 民法请求权基础体系——案例研习",
            ChapterSubtitle.mergedTitle("第五章 民法请求权基础体系", "——案例研习", 2),
        )
    }

    @Test
    fun mergedTitle_guards() {
        // 只剩一段：不并（否则并完就成空章）
        assertNull(ChapterSubtitle.mergedTitle("第五章 民法请求权基础体系", "——案例研习", 1))
        // 幂等：章题已以副标题收尾
        assertNull(
            ChapterSubtitle.mergedTitle(
                "第五章 民法请求权基础体系——案例研习",
                "——案例研习",
                3,
            ),
        )
        // 空章题
        assertNull(ChapterSubtitle.mergedTitle("", "——案例研习", 3))
        // 正文段不是副标题形态
        assertNull(ChapterSubtitle.mergedTitle("第五章 民法请求权基础体系", "法律思维的核心在法之适用。", 3))
        // 非编号章题不并：正文里「——以上乃本书梗概」这类短行（无句读、破折号起头）
        // 会被误并成「开篇——以上乃本书梗概」，靠编号章题判据挡掉
        assertNull(ChapterSubtitle.mergedTitle("开篇", "——以上乃本书梗概", 3))
        assertNull(ChapterSubtitle.mergedTitle("主要参考书目", "——按作者姓氏笔画排列", 3))
    }

    @Test
    fun apply_mergesAndDropsParagraph() {
        val chapters = listOf(
            ParsedChapter(
                "第五章 民法请求权基础体系",
                listOf(
                    ParsedPara("——案例研习", DbValues.ROLE_BODY),
                    ParsedPara("第一节 体系构成", DbValues.ROLE_BODY),
                    ParsedPara("法律思维的核心在法之适用。", DbValues.ROLE_BODY),
                ),
            ),
            ParsedChapter(
                "第一章 法律思维",
                listOf(
                    ParsedPara("第一节 法律人的能力", DbValues.ROLE_BODY),
                    ParsedPara("法律人须具备处理案例的能力。", DbValues.ROLE_BODY),
                ),
            ),
        )
        val out = ChapterSubtitle.apply(chapters)
        assertEquals("第五章 民法请求权基础体系——案例研习", out[0].title)
        assertEquals(2, out[0].paras.size)
        assertEquals("第一节 体系构成", out[0].paras.first().text)
        // 未命中的章原样
        assertEquals("第一章 法律思维", out[1].title)
        assertEquals(2, out[1].paras.size)
    }

    @Test
    fun apply_skipsNonBodyFirstParagraph() {
        // 章后紧跟图题/脚注（次级角色）时不并——常见于章首页插图说明
        val chapters = listOf(
            ParsedChapter(
                "第五章 民法请求权基础体系",
                listOf(
                    ParsedPara("——案例研习", DbValues.ROLE_FIGURE),
                    ParsedPara("第一节 体系构成", DbValues.ROLE_BODY),
                ),
            ),
        )
        val out = ChapterSubtitle.apply(chapters)
        assertEquals("第五章 民法请求权基础体系", out[0].title)
        assertEquals(2, out[0].paras.size)
    }
}
