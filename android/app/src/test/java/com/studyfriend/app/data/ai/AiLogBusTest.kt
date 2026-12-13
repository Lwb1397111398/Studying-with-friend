package com.studyfriend.app.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** AI 运行日志中枢（2026-11-28）：状态流转、统计口径、截尾与上限 */
class AiLogBusTest {

    @Before
    fun reset() = AiLogBus.clear()

    @Test
    fun lifecycle_queuedStreamingDone() {
        val id = AiLogBus.begin("粗读", "test-model")
        assertEquals(AiLogState.QUEUED, AiLogBus.snapshots.value[0].state)
        AiLogBus.streaming(id)
        assertEquals(AiLogState.STREAMING, AiLogBus.snapshots.value[0].state)
        AiLogBus.delta(id, "你")
        AiLogBus.delta(id, "好")
        AiLogBus.finish(id)

        val s = AiLogBus.snapshots.value[0]
        assertEquals(AiLogState.DONE, s.state)
        assertEquals(2, s.chars)
        assertEquals("你好", s.text)
        assertEquals("粗读", s.source)
        assertNotNull(s.connectMs)
        assertNotNull(s.firstDeltaMs)
        assertNotNull(s.endMs)
        assertNull(s.error)
    }

    @Test
    fun cancel_marksCancelledWithPartialChars() {
        val id = AiLogBus.begin("随手问", "m")
        AiLogBus.delta(id, "半截")
        AiLogBus.cancel(id)
        val s = AiLogBus.snapshots.value[0]
        assertEquals(AiLogState.CANCELLED, s.state)
        assertEquals(2, s.chars)
        assertNotNull(s.endMs)
    }

    @Test
    fun finishWithError_recordsHumanMessage() {
        val id = AiLogBus.begin("章末总结", "m")
        AiLogBus.finish(id, error = "请求太频繁或额度用尽")
        val s = AiLogBus.snapshots.value[0]
        assertEquals(AiLogState.ERROR, s.state)
        assertEquals("请求太频繁或额度用尽", s.error)
    }

    @Test
    fun finishIsIdempotent_lateErrorCannotOverwriteDone() {
        val id = AiLogBus.begin("段落讲解", "m")
        AiLogBus.finish(id)
        AiLogBus.finish(id, error = "迟到的错误")
        val s = AiLogBus.snapshots.value[0]
        assertEquals(AiLogState.DONE, s.state)
        assertNull(s.error)
    }

    @Test
    fun blankSource_fallsBackToModelName() {
        AiLogBus.begin("", "gpt-x")
        assertEquals("gpt-x", AiLogBus.snapshots.value[0].source)
    }

    @Test
    fun textTail_keepsSixThousandCharsIntactWithoutTruncation() {
        val id = AiLogBus.begin("章末总结", "m")
        val content = "文".repeat(6_000)
        AiLogBus.delta(id, content)
        val s = AiLogBus.snapshots.value[0]
        assertEquals(6_000, s.chars)
        assertEquals(6_000, s.text.length)
        assertTrue(!s.text.startsWith("…"))
    }

    @Test
    fun textTail_truncatesKeepingTailWithEllipsis() {
        val id = AiLogBus.begin("粗读", "m")
        val long = "字".repeat(AiLogBus.TEXT_TAIL_MAX + 500)
        AiLogBus.delta(id, long)
        val s = AiLogBus.snapshots.value[0]
        // 字符统计是全量口径，不受截尾影响
        assertEquals(AiLogBus.TEXT_TAIL_MAX + 500, s.chars)
        assertEquals(AiLogBus.TEXT_TAIL_MAX + 1, s.text.length)
        assertTrue(s.text.startsWith("…"))
    }

    @Test
    fun sessionsCap_keepsNewestFifty() {
        repeat(AiLogBus.SESSIONS_MAX + 5) {
            AiLogBus.finish(AiLogBus.begin("任务$it", "m"))
        }
        val all = AiLogBus.snapshots.value
        assertEquals(AiLogBus.SESSIONS_MAX, all.size)
        // index 0 = 最新；最旧的 5 条（任务0~4）被裁掉
        assertEquals("任务${AiLogBus.SESSIONS_MAX + 4}", all[0].source)
        assertEquals("任务5", all.last().source)
    }

    @Test
    fun sessionsCap_neverDropsARequestThatIsStillRunning() {
        // 一个跑得特别久的请求（比如多章合批）比后面几十个都发起得早：按老规矩它会被当成
        // 「最旧」裁掉，卡片消失但请求照跑。现在在途的不裁——腾位置改裁一条早就结束的
        val slow = AiLogBus.begin("合批总结", "m")
        repeat(AiLogBus.SESSIONS_MAX + 5) { AiLogBus.finish(AiLogBus.begin("任务$it", "m")) }
        val all = AiLogBus.snapshots.value
        assertEquals("条数仍守住上限", AiLogBus.SESSIONS_MAX, all.size)
        assertEquals("在途的那条留了下来", "合批总结", all.last().source)
        assertEquals(AiLogState.QUEUED, all.last().state)
        // 对照上一例：没有在途时最旧的一条是「任务5」，这里多让出一个位置给在途的
        assertEquals("任务6", all[all.lastIndex - 1].source)

        AiLogBus.streaming(slow)
        AiLogBus.delta(slow, "还在出字")
        assertEquals("被裁掉的话这里就更新不到了", "还在出字", AiLogBus.snapshots.value.last().text)

        AiLogBus.finish(slow)
        assertEquals("它结束后就是普通的旧记录，之后腾位置时轮得到它", AiLogState.DONE, AiLogBus.snapshots.value.last().state)
    }

    @Test
    fun sessionsCap_goesOverTheLimitOnlyWhileTooManyRequestsAreStillRunning() {
        // 在途的比上限还多：谁都不裁，列表暂时超限；等它们陆续结束再裁回上限内
        val running = (1..AiLogBus.SESSIONS_MAX + 3).map { AiLogBus.begin("在途$it", "m") }
        assertEquals(AiLogBus.SESSIONS_MAX + 3, AiLogBus.snapshots.value.size)

        for (id in running) AiLogBus.finish(id)
        assertEquals(AiLogBus.SESSIONS_MAX, AiLogBus.snapshots.value.size)
        assertEquals("在途4", AiLogBus.snapshots.value.last().source)
    }

    @Test
    fun clearFinished_keepsRequestsStillRunning() {
        val done = AiLogBus.begin("已完成", "m")
        val failed = AiLogBus.begin("已失败", "m")
        val running = AiLogBus.begin("在跑", "m")
        AiLogBus.finish(done)
        AiLogBus.finish(failed, error = "限流")
        AiLogBus.streaming(running)

        AiLogBus.clearFinished()
        val left = AiLogBus.snapshots.value
        assertEquals(listOf("在跑"), left.map { it.source })
        AiLogBus.delta(running, "继续")
        assertEquals("继续", AiLogBus.snapshots.value.single().text)
    }

    @Test
    fun unknownId_isIgnoredSilently() {
        AiLogBus.delta(999L, "x")
        AiLogBus.finish(999L)
        AiLogBus.cancel(999L)
        assertTrue(AiLogBus.snapshots.value.isEmpty())
    }

    // ---- think 埋点（2026-11-28 老板诉求「日志里也想看思考」） ----

    @Test
    fun think_accumulates_textAndCharsStayBodyOnly() {
        val id = AiLogBus.begin("随手问", "m")
        AiLogBus.think(id, "思考一")
        AiLogBus.think(id, "思考二")
        AiLogBus.delta(id, "正文")
        AiLogBus.finish(id)

        val s = AiLogBus.snapshots.value[0]
        assertEquals(AiLogState.DONE, s.state)
        // 思考独立累积，正文口径（text/chars）不混思考
        assertEquals("思考一思考二", s.thinking)
        assertEquals("正文", s.text)
        assertEquals(2, s.chars)
        assertNotNull(s.thinkFirstMs)
        assertNotNull(s.firstDeltaMs)
        // 正文首字晚于思考首段（同毫秒也满足 <=；上面已断言非空，!! 安全）
        assertTrue(s.thinkFirstMs!! <= s.firstDeltaMs!!)
    }

    @Test
    fun think_truncatesTailLikeBody() {
        val id = AiLogBus.begin("随手问", "m")
        AiLogBus.think(id, "想".repeat(AiLogBus.TEXT_TAIL_MAX + 500))
        val s = AiLogBus.snapshots.value[0]
        assertEquals(AiLogBus.TEXT_TAIL_MAX + 1, s.thinking.length)
        assertTrue(s.thinking.startsWith("…"))
        assertNotNull(s.thinkFirstMs)
    }

    @Test
    fun noThink_thinkFieldsStayNull() {
        val id = AiLogBus.begin("粗读", "m")
        AiLogBus.delta(id, "直接出正文")
        AiLogBus.finish(id)
        val s = AiLogBus.snapshots.value[0]
        assertEquals("", s.thinking)
        assertNull(s.thinkFirstMs)
    }

    @Test
    fun fmtSpeed_negativeOrZeroSpan_emDash() {
        assertEquals("—", AiLogBus.fmtSpeed(100, 0))
        assertEquals("—", AiLogBus.fmtSpeed(100, -1))
    }

    @Test
    fun fmtSpeed_positiveSpan_wordsPerSecond() {
        assertEquals("50字/秒", AiLogBus.fmtSpeed(100, 2000))
    }
}
