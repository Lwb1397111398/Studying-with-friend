package com.studyfriend.app.data.study

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 合书复述判卷（提取轮）：三句拼接、对照基准截断、user JSON 形状 */
class RecallJudgeTest {

    // ---- buildRecall：空句跳过 + 标号 ----

    @Test
    fun buildRecall_allThreeLines() {
        val r = RecallJudge.buildRecall("主张占有保护不以有权占有为限", "靠占有之诉与债权关系两条路支撑", "存疑：占有辅助人算不算")
        assertEquals("【主张】主张占有保护不以有权占有为限\n【支撑】靠占有之诉与债权关系两条路支撑\n【存疑】存疑：占有辅助人算不算", r)
    }

    @Test
    fun buildRecall_blankLinesSkipped() {
        assertEquals("【主张】只写了主张", RecallJudge.buildRecall(" 只写了主张 ", "  ", ""))
    }

    @Test
    fun buildRecall_allBlankYieldsEmpty() {
        assertEquals("", RecallJudge.buildRecall("", "  ", ""))
    }

    // ---- userJson：形状与对照基准截断 ----

    @Test
    fun userJson_shape() {
        val json = RecallJudge.userJson("总结文本", "复述文本")
        assertTrue(json.contains("\"summary\":\"总结文本\""))
        assertTrue(json.contains("\"recall\":\"复述文本\""))
        assertTrue(json.trimEnd().endsWith("}"))
    }

    @Test
    fun userJson_summaryTruncated() {
        val json = RecallJudge.userJson("s".repeat(2000), "复述")
        assertTrue(json.contains("s".repeat(1200)))
        assertFalse(json.contains("s".repeat(1201)))
    }

    @Test
    fun userJson_jsonEscapesQuotes() {
        val json = RecallJudge.userJson("他说\"占有\"", "复述\"含引号\"")
        // 引号被转义，JSON 字符串语义不被破坏
        assertTrue(json.contains("\\\""))
    }
}
