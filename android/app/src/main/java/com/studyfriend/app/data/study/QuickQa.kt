package com.studyfriend.app.data.study

import com.studyfriend.app.data.ai.AiMessage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 随手问（阅读页长按选字 → 底部问答卡）上下文与消息组装（纯函数，便于单测）。
 * 不走 AiGate 全局互斥：单次轻量请求，与粗读/讲解批处理管道不抢锁；弹层内
 * 一次只发一个请求（UI 层防重入）。模型走讲解模型（noteModel，空则主力）。
 */
object QuickQa {

    /** 一轮已完成的问答 */
    data class Turn(
        val question: String,
        val answer: String,
        val myGuess: String? = null,
    )

    /**
     * 选中文字及其所在章/段上下文（截断在这里统一做，UI 层传原始文本）。
     * bookId/chapterId（v7）：随手问历史落库定位用，不进 user 消息；-1=未知（测试/旧调用方默认）。
     */
    data class Ctx(
        val chapterTitle: String,
        val gist: String?,
        /** 用户选中并发问的文字（词/句/段粒度） */
        val selection: String,
        /** 选中文字所在的段落全文 */
        val paragraph: String,
        val prev: String?,
        val next: String?,
        val bookId: Long = -1L,
        val chapterId: Long = -1L,
        val bookTitle: String = "",
        val author: String = "",
        val existingNote: String? = null,
        val subject: String = com.studyfriend.app.data.db.DbValues.SUBJECT_LAW,
    )

    /** 浮条「问这是什么意思」的默认问题（词/句粒度共用，selection 字段即答案指向） */
    const val ASK_MEANING = "选中的内容是什么意思？"

    /** 浮条「问整段」：selection 换成整段文本后用这个问题 */
    const val ASK_PARA = "这一段是什么意思？"

    /** 「先猜再看」校对请求的固定问题（猜测文本走 my_guess 字段，问题本身只是触发语） */
    const val ASK_GUESS_CHECK = "请校对我的猜测"

    private val json = Json

    /** user 消息 JSON：字段与 assets/prompts/quick_qa*.txt 一一对应；围绕选区居中裁长段并带书名/已有讲解 */
    fun userMessage(ctx: Ctx, question: String, myGuess: String? = null): String = buildJsonObject {
        ctx.bookTitle.trim().takeIf { it.isNotEmpty() }?.let { put("book", it.take(80)) }
        ctx.author.trim().takeIf { it.isNotEmpty() }?.let { put("author", it.take(40)) }
        put("chapter", ctx.chapterTitle)
        put("gist", ctx.gist.orEmpty().take(300))
        ctx.existingNote?.trim()?.takeIf { it.isNotEmpty() }?.let { put("existing_note", it.take(400)) }
        put("selection", ctx.selection.take(500))
        put("paragraph", centerCrop(ctx.paragraph, ctx.selection, 800))
        put("prev", ctx.prev.orEmpty().take(400))
        put("next", ctx.next.orEmpty().take(400))
        put("question", question)
        myGuess?.trim()?.takeIf { it.isNotEmpty() }?.let { put("my_guess", it.take(500)) }
    }.toString()

    /** 围绕选中文字居中截取长段，避免只截前 800 字时把段落后半段的选中句截掉 */
    internal fun centerCrop(paragraph: String, selection: String, maxLen: Int = 800): String {
        if (paragraph.length <= maxLen) return paragraph
        val needle = selection.trim()
        val hit = if (needle.isNotEmpty()) paragraph.indexOf(needle) else -1
        if (hit < 0) return paragraph.take(maxLen)
        val center = hit + needle.length / 2
        val start = (center - maxLen / 2).coerceIn(0, paragraph.length - maxLen)
        return paragraph.substring(start, start + maxLen)
    }

    /**
     * 完整消息列表：system + 首轮带全上下文 + 历史轮（保留 myGuess 防追问失忆）+ 本轮问题。
     */
    fun messages(
        systemPrompt: String,
        ctx: Ctx,
        history: List<Turn>,
        question: String,
        myGuess: String? = null,
    ): List<AiMessage> {
        val msgs = mutableListOf(AiMessage("system", systemPrompt))
        val recent = history.takeLast(10)
        if (recent.isEmpty()) {
            msgs += AiMessage("user", userMessage(ctx, question, myGuess))
            return msgs
        }
        recent.forEachIndexed { i, turn ->
            msgs += if (i == 0) {
                AiMessage("user", userMessage(ctx, turn.question, turn.myGuess))
            } else {
                val follow = if (!turn.myGuess.isNullOrBlank()) {
                    "【我的猜测】${turn.myGuess.take(500)}\n${turn.question}"
                } else {
                    turn.question
                }
                AiMessage("user", follow)
            }
            msgs += AiMessage("assistant", turn.answer)
        }
        val currentMsg = if (!myGuess.isNullOrBlank()) {
            "【我的猜测】${myGuess.take(500)}\n$question"
        } else {
            question
        }
        msgs += AiMessage("user", currentMsg)
        return msgs
    }
}
