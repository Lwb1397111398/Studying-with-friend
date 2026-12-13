package com.studyfriend.app.data.study

import com.studyfriend.app.data.db.ParagraphEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-12 请求合并批次化：批输出解析（[NoteBatchParser]）与切批（[batchBy] / [batchUnits]）纯函数。
 *
 * 解析的核心承诺是**部分成功即成功**：一批里靠后的单元被截断/漏写，不许毁掉前面已写好的内容。
 */
class NoteBatchParserTest {

    private fun noteTagged(friendly: String = "大白话", title: String = "标题"): String =
        "<标题>$title</标题>\n<讲解>$friendly</讲解>\n<要点>\n- 要点一\n</要点>\n"

    private fun unit(id: Int, friendly: String = "讲解$id"): String =
        "<单元 id=\"$id\">\n${noteTagged(friendly)}\n</单元>\n"

    // ---------- NoteBatchParser ----------

    @Test
    fun parse_fullBatch() {
        val raw = unit(0) + unit(1) + unit(2)
        val out = NoteBatchParser.parse(raw, setOf(0, 1, 2))
        assertEquals(3, out.size)
        assertEquals("讲解0", out[0]!!.friendly)
        assertEquals("讲解2", out[2]!!.friendly)
    }

    @Test
    fun parse_missingOneOnlyThatMissing() {
        val out = NoteBatchParser.parse(unit(0) + unit(2), setOf(0, 1, 2))
        assertEquals("缺的 1 不返回，交给调用侧补跑", setOf(0, 2), out.keys)
    }

    @Test
    fun parse_nothingParsableIsEmpty() {
        val out = NoteBatchParser.parse("抱歉，我无法完成这个请求。", setOf(0))
        assertTrue("一个单元都没有 = 空 map（调用侧据此重试/中断）", out.isEmpty())
    }

    @Test
    fun parse_truncatedLastUnitStillParsed() {
        // 截断场景：第 2 个单元的 </单元> 被 max_tokens 切掉，但 <讲解> 完整
        val raw = unit(0) + "<单元 id=\"1\">\n<标题>标题</标题>\n<讲解>被截断但在讲</讲解>\n"
        val out = NoteBatchParser.parse(raw, setOf(0, 1))
        assertEquals("截断兜底：未闭合的最后一个单元也要捞回来", setOf(0, 1), out.keys)
        assertEquals("被截断但在讲", out[1]!!.friendly)
    }

    @Test
    fun parse_truncatedBeforeFriendlyIsDroppedForBackfill() {
        // 截断发生在 <讲解> 之前：这个单元等于没写，必须留给补跑（不能拿空内容落库）
        val raw = unit(0) + "<单元 id=\"1\">\n<标题>只有标题\n"
        val out = NoteBatchParser.parse(raw, setOf(0, 1))
        assertEquals(setOf(0), out.keys)
    }

    @Test
    fun parse_outOfOrderIdsMappedByValue() {
        // 模型把顺序倒了也必须按 id 认单元，不能按出现顺序硬塞
        val out = NoteBatchParser.parse(unit(2) + unit(0), setOf(0, 2))
        assertEquals("讲解2", out[2]!!.friendly)
        assertEquals("讲解0", out[0]!!.friendly)
    }

    @Test
    fun parse_hallucinatedIdDropped() {
        val out = NoteBatchParser.parse(unit(0) + unit(9), setOf(0, 1))
        assertEquals("白名单外的编号当幻觉丢弃", setOf(0), out.keys)
    }

    @Test
    fun parse_duplicateBlockFirstWins() {
        val out = NoteBatchParser.parse(unit(0, "先到") + unit(0, "后到"), setOf(0))
        assertEquals("先到", out[0]!!.friendly)
    }

    @Test
    fun parse_unitWithoutFriendlySkipped() {
        // friendly 是讲解主体，缺失的单元按失败走补跑（与单单元 NoteTaggedParser 口径一致）
        val raw = "<单元 id=\"0\">\n<标题>只有标题</标题>\n</单元>\n" + unit(1)
        val out = NoteBatchParser.parse(raw, setOf(0, 1))
        assertEquals(setOf(1), out.keys)
    }

    @Test
    fun parse_unquotedIdAccepted() {
        val raw = "<单元 id=0>\n${noteTagged()}</单元>"
        assertEquals(setOf(0), NoteBatchParser.parse(raw, setOf(0)).keys)
    }

    @Test
    fun parse_missingMiddleUnitCloseTagAndOneBasedIdsAccepted() {
        val rawMissingClose = "<单元 id=\"0\">\n${noteTagged("讲解0")}\n<单元 id=\"1\">\n${noteTagged("讲解1")}\n</单元>"
        val out1 = NoteBatchParser.parse(rawMissingClose, setOf(0, 1))
        assertEquals(setOf(0, 1), out1.keys)
        assertEquals("讲解0", out1[0]!!.friendly)
        assertEquals("讲解1", out1[1]!!.friendly)

        val rawOneBased = unit(1, "首卡") + unit(2, "次卡")
        val out2 = NoteBatchParser.parse(rawOneBased, setOf(0, 1))
        assertEquals(setOf(0, 1), out2.keys)
        assertEquals("首卡", out2[0]!!.friendly)
        assertEquals("次卡", out2[1]!!.friendly)
    }

    // ---------- batchBy / batchUnits / promptChars ----------

    private fun para(idx: Int, textLen: Int = 20): ParagraphEntity = ParagraphEntity(
        id = idx + 100L, chapterId = 1L, idx = idx, text = "段$idx" + "字".repeat(textLen),
        role = "BODY", aiAction = "EXPLAIN", groupId = null,
    )

    private fun units(sizes: List<Int>): List<ExplainUnit> =
        sizes.mapIndexed { i, len -> ExplainUnit(para(i, len), listOf(para(i, len))) }

    @Test
    fun batchBy_splitsBySize() {
        val items = (0 until 7).toList()
        val batches = batchBy(items, 3) { 0 }
        assertEquals(listOf(3, 3, 1), batches.map { it.size })
        assertEquals("顺序不变", 0, batches[0][0])
    }

    @Test
    fun batchBy_splitsByCharsBeforeSize() {
        // 每项 40 字、上限 100：装满 2 项就该切（3 项会到 120）
        val batches = batchBy((0 until 5).toList(), 8, maxChars = 100) { 40 }
        assertEquals(listOf(2, 2, 1), batches.map { it.size })
    }

    @Test
    fun batchBy_singleOversizeItemGetsOwnBatch() {
        // 单单元超字符上限必须独占一批：拆开就断了讲解的完整性；后面两个小单元仍能合批
        val batches = batchBy(listOf(1000, 10, 10), 8, maxChars = 100) { it }
        assertEquals(2, batches.size)
        assertEquals(listOf(1000), batches[0])
        assertEquals(listOf(10, 10), batches[1])
    }

    @Test
    fun batchUnits_sizeOneKeepsLegacyGranularity() {
        val batches = batchUnits(units(listOf(20, 20, 20)), 1)
        assertEquals("批大小 1 = 逐单元（批次化之前的粒度）", listOf(1, 1, 1), batches.map { it.size })
    }

    @Test
    fun batchUnits_defaultCharCapApplied() {
        // 每单元正文 30000 字（< 单段 10000 上限 × 段数？单段 30000 → 截到 10000）
        val big = units(List(4) { 30_000 })
        assertEquals("单段截 10000，4 单元 = 40000 字，超 60000 前不切批", 10000, big[0].promptChars())
        val batches = batchUnits(big, 8)
        assertEquals("8 个上限到了吗？4 个单元 × 10000 字 = 40000 < 60000，应只切 1 批", 1, batches.size)
    }

    @Test
    fun promptChars_matchesTextsForPromptLength() {
        val u = ExplainUnit(
            para(0, 500),
            listOf(para(0, 500), para(1, 500)),
        )
        assertEquals(
            "估算口径必须与真正进 prompt 的文本长度一致",
            u.textsForPrompt().sumOf { it.length },
            u.promptChars(),
        )
    }

    @Test
    fun emptyInputsYieldNothing() {
        assertTrue(batchUnits(emptyList(), 3).isEmpty())
        assertTrue(batchBy(emptyList<Int>(), 3) { 0 }.isEmpty())
        assertNull(NoteBatchParser.parse("", setOf(0))[0])
    }
}
