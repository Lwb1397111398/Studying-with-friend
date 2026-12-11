package com.studyfriend.app.data.study

import android.content.Context
import com.studyfriend.app.data.LlmRole
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.AiClient
import com.studyfriend.app.data.ai.AiMessage
import com.studyfriend.app.data.ai.ChatRequest
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.addJsonObject

/**
 * 存疑集中问 AI（第 3 期学习闭环）：
 * 将本章节/整本书/跨书累计的未解决存疑（最多 10 条一组）结构化打包发给 AI，
 * 输出带 `<解答 id="...">...</解答>` 标记的流式回复，解析每条解答并回写数据库。
 */
object DoubtBatchAssistant {

    data class DoubtItem(
        val id: Long,
        val bookTitle: String,
        val chapterTitle: String,
        val quote: String,
        val question: String,
    )

    private const val SYSTEM_PROMPT = """你是中文专业教材陪读搭子。读者把阅读时攒下的多个「存疑」点集中发给你解答。
请逐条直接解惑（每条 80~250 字，讲清核心概念、前后区分或易混点，不寒暄、不重复抄原句）。
严格按下面的 XML 格式为每条存疑输出解答，id 必须与输入一致：

<解答 id="输入条目的数字id">
解答正文（清晰大白话）
</解答>"""

    fun buildUserJson(items: List<DoubtItem>): String = buildJsonArray {
        items.take(10).forEach { d ->
            addJsonObject {
                put("id", d.id)
                if (d.bookTitle.isNotBlank()) put("book", d.bookTitle.take(50))
                if (d.chapterTitle.isNotBlank()) put("chapter", d.chapterTitle.take(60))
                put("quote", d.quote.take(300))
                put("question", d.question.ifBlank { "读者标记此处没看懂，请通俗解释这句话的含义与关键点。" }.take(300))
            }
        }
    }.toString()

    fun parseAnswers(raw: String): Map<Long, String> {
        val out = linkedMapOf<Long, String>()
        val re = Regex("""<解答\s+id=["']?(\d+)["']?\s*>([\s\S]*?)</解答>""")
        for (m in re.findAll(raw)) {
            val id = m.groupValues[1].toLongOrNull() ?: continue
            val ans = m.groupValues[2].trim()
            if (ans.isNotEmpty()) out[id] = ans
        }
        return out
    }

    suspend fun askBatch(
        settings: SettingsRepository,
        @Suppress("UNUSED_PARAMETER") context: Context,
        items: List<DoubtItem>,
        onDelta: (String) -> Unit = {},
        onThink: ((String) -> Unit)? = null,
        chatTextFn: suspend (ChatRequest, (String) -> Unit) -> String = AiClient::chat,
    ): Map<Long, String> {
        if (items.isEmpty()) return emptyMap()
        val llm = settings.resolveLlm(LlmRole.NOTE)
            ?: throw MissingKeyException("请先在「设置 → 模型」里配置 API Key")
        val batch = items.take(10)
        val req = ChatRequest(
            baseUrl = llm.baseUrl,
            apiKey = llm.apiKey,
            model = llm.model,
            temperature = 0.4,
            maxTokens = 4000,
            source = "存疑集中答疑",
            reasoningEffort = llm.reasoningEffort.takeIf { it.isNotBlank() },
            profileId = llm.profileId,
            profileName = llm.profileName,
            rpmLimit = llm.rpmLimit,
            inputPricePerMillion = llm.inputPricePerMillion,
            outputPricePerMillion = llm.outputPricePerMillion,
            onThink = onThink,
            messages = listOf(
                AiMessage("system", SYSTEM_PROMPT),
                AiMessage("user", buildUserJson(batch)),
            ),
        )
        val raw = chatTextFn(req, onDelta)
        val parsed = parseAnswers(raw)
        if (parsed.isNotEmpty()) return parsed
        // 若模型只答了单条未带标签，回落整段给唯一一条
        if (batch.size == 1 && raw.isNotBlank()) {
            return mapOf(batch[0].id to raw.trim())
        }
        return emptyMap()
    }
}
