package com.studyfriend.app.data

import com.studyfriend.app.data.study.QuickQa
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 随手问消息组装：首轮带全上下文、追问只发问题、历史裁最近 10 轮、字段截断 */
class QuickQaMessagesTest {

    private fun ctx(selection: String = "善意取得") = QuickQa.Ctx(
        chapterTitle = "第三章 物权变动",
        gist = "本章讲物权变动的规则",
        selection = selection,
        paragraph = "无处分权人将不动产转让给受让人，符合善意取得要件的，受让人取得所有权。",
        prev = "上一段讲交付。",
        next = "下一段讲遗失物。",
    )

    @Test
    fun firstAsk_carriesFullContext() {
        val msgs = QuickQa.messages("SYS", ctx(), emptyList(), "这个词什么意思？")
        assertEquals(2, msgs.size)
        assertEquals("system", msgs[0].role)
        assertEquals("SYS", msgs[0].content)
        assertEquals("user", msgs[1].role)
        // 上下文字段齐全
        assertTrue(msgs[1].content.contains("\"chapter\""))
        assertTrue(msgs[1].content.contains("善意取得"))
        assertTrue(msgs[1].content.contains("这个词什么意思？"))
    }

    @Test
    fun followUp_onlyQuestionAfterHistory() {
        val history = listOf(QuickQa.Turn("第一问", "第一答"))
        val msgs = QuickQa.messages("SYS", ctx(), history, "再讲讲？")
        assertEquals(4, msgs.size) // system + 首轮(带上下文) + assistant + 追问
        assertEquals("第一问", extractQuestion(msgs[1].content))
        assertEquals("assistant", msgs[2].role)
        assertEquals("第一答", msgs[2].content)
        assertEquals("再讲讲？", msgs[3].content)
        // 追问消息不再重复上下文 JSON
        assertFalse(msgs[3].content.contains("\"chapter\""))
    }

    @Test
    fun historyTrimmedToLast10() {
        val history = (1..15).map { QuickQa.Turn("q$it", "a$it") }
        val msgs = QuickQa.messages("SYS", ctx(), history, "追问")
        // system + (首轮上下文+answer)*10 + 追问 = 22
        assertEquals(22, msgs.size)
        assertTrue(msgs[1].content.contains("q6"))   // 第 6 轮是保留的最旧一轮
        assertFalse(msgs[1].content.contains("q5"))  // 第 5 轮被裁掉
        assertEquals("追问", msgs.last().content)
    }

    @Test
    fun longFieldsTruncated() {
        val big = QuickQa.Ctx(
            chapterTitle = "章",
            gist = "g".repeat(1000),
            selection = "s".repeat(1000),
            paragraph = "p".repeat(2000),
            prev = "a".repeat(1000),
            next = "b".repeat(1000),
        )
        val msg = QuickQa.userMessage(big, "问")
        assertTrue(msg.length < 4000) // 300+500+800+400+400 上限 + 字段骨架
        assertTrue(msg.contains("\"question\":\"问\""))
    }

    // ---- 提取轮「先猜再看」：my_guess 字段驱动 quick_qa 校对模式 ----

    @Test
    fun guessMode_carriesMyGuessField() {
        val msgs = QuickQa.messages("SYS", ctx(), emptyList(), QuickQa.ASK_GUESS_CHECK, myGuess = "大概是善意取得吧")
        assertEquals(2, msgs.size)
        assertTrue(msgs[1].content.contains("\"my_guess\":\"大概是善意取得吧\""))
        assertTrue(msgs[1].content.contains(QuickQa.ASK_GUESS_CHECK))
    }

    @Test
    fun guessMode_blankGuessOmitsField() {
        // 空白猜测不发 my_guess 字段（不会误触校对模式）
        val msgs = QuickQa.messages("SYS", ctx(), emptyList(), "问", myGuess = "   ")
        assertFalse(msgs[1].content.contains("my_guess"))
    }

    @Test
    fun guessMode_followUpDropsField() {
        // 校对完成后的追问轮不带 my_guess：回到普通问答，不重复校对
        val history = listOf(QuickQa.Turn(QuickQa.ASK_GUESS_CHECK, "猜得基本对"))
        val msgs = QuickQa.messages("SYS", ctx(), history, "那适用边界是什么？", myGuess = null)
        assertEquals(4, msgs.size)
        assertFalse(msgs[1].content.contains("my_guess"))
        assertEquals("那适用边界是什么？", msgs[3].content)
    }

    @Test
    fun guessMode_longGuessTruncated() {
        val msgs = QuickQa.messages("SYS", ctx(), emptyList(), QuickQa.ASK_GUESS_CHECK, myGuess = "猜".repeat(600))
        assertTrue(msgs[1].content.contains("\"my_guess\":\"" + "猜".repeat(500)))
        assertFalse(msgs[1].content.contains("猜".repeat(501)))
    }

    @Test
    fun followUp_preservesMyGuessWhenPresentInTurn() {
        val history = listOf(QuickQa.Turn(QuickQa.ASK_GUESS_CHECK, "猜得对", myGuess = "善意取得要求受让人善意且无重大过失"))
        val msgs = QuickQa.messages("SYS", ctx(), history, "追问细节")
        assertTrue("首轮 Turn 含 myGuess 时应带入", msgs[1].content.contains("\"my_guess\":\"善意取得要求受让人善意且无重大过失\""))
        val history2 = listOf(
            QuickQa.Turn("先问别的", "答1"),
            QuickQa.Turn(QuickQa.ASK_GUESS_CHECK, "猜对大半", myGuess = "猜是交付即转移"),
        )
        val msgs2 = QuickQa.messages("SYS", ctx(), history2, "第三问")
        assertTrue(msgs2[3].content.contains("猜是交付即转移"))
    }

    @Test
    fun longParagraph_centeredCropPreservesTailSelection_andCarriesBookAndNote() {
        val longPara = "前".repeat(1200) + "【核心关键条文】" + "后".repeat(400)
        val richCtx = QuickQa.Ctx(
            chapterTitle = "物权法",
            gist = "大意",
            selection = "【核心关键条文】",
            paragraph = longPara,
            prev = null,
            next = null,
            bookTitle = "民法物权",
            author = "王泽鉴",
            existingNote = "这里讲所有权变动的公示原则",
        )
        val json = QuickQa.userMessage(richCtx, "为何？")
        assertTrue(json.contains("\"book\":\"民法物权\""))
        assertTrue(json.contains("\"author\":\"王泽鉴\""))
        assertTrue(json.contains("\"existing_note\":\"这里讲所有权变动的公示原则\""))
        assertTrue("居中裁剪后必须保留 1200 字以后的选中词句", json.contains("【核心关键条文】"))
    }

    /** 从首轮带上下文的 user JSON 里取出 question 字段值 */
    private fun extractQuestion(content: String): String {
        val key = "\"question\":\""
        val start = content.indexOf(key) + key.length
        return content.substring(start, content.indexOf('"', start))
    }
}
