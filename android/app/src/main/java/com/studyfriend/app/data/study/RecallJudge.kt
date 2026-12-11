package com.studyfriend.app.data.study

import android.content.Context
import com.studyfriend.app.data.LlmRole
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.AiBudgets
import com.studyfriend.app.data.ai.AiClient
import com.studyfriend.app.data.ai.AiMessage
import com.studyfriend.app.data.ai.ChatRequest
import com.studyfriend.app.data.ai.PromptLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 合书复述判卷（提取轮）：读者合上书写三句复述（主张/支撑/存疑），搭子对照章末总结
// 判「说到了哪些主干、漏了哪些主干、一句建议」。单次调用走讲解模型，用户手动触发，
// 结果就地展示不落库（与 AI 判卷同口径）。结果类型复用 QuizJudgeResult（covered/missing/advice）。

object RecallJudge {
    const val PROMPT_RECALL = "recall_judge"

    /** 复述判卷对照基准的截断上限（总结 ≤600 字 + 输出冗余余量，防长 prompt 白烧 token） */
    private const val SUMMARY_TAKE = 1200

    /** 三句复述拼成一段（空句跳过；带标号让判卷模型分清哪句是主张/支撑/存疑） */
    fun buildRecall(claim: String, support: String, belief: String): String = buildString {
        claim.trim().takeIf { it.isNotEmpty() }?.let { append("【主张】").append(it).append('\n') }
        support.trim().takeIf { it.isNotEmpty() }?.let { append("【支撑】").append(it).append('\n') }
        belief.trim().takeIf { it.isNotEmpty() }?.let { append("【存疑】").append(it) }
    }.trim()

    /** user 消息 JSON 组装（summary=章末总结对照基准，recall=读者复述全文） */
    fun userJson(summary: String, recall: String): String = buildString {
        append("{\"summary\":").append(jsonEsc(summary.take(SUMMARY_TAKE)))
        append(",\"recall\":").append(jsonEsc(recall))
        append('}')
    }

    /** 单次复述判卷调用：讲解模型 temp 0.2；抛 MissingKeyException=无 Key */
    suspend fun judge(
        repo: SettingsRepository,
        context: Context,
        summary: String,
        recall: String,
    ): QuizJudgeResult = withContext(Dispatchers.IO) {
        val llm = repo.resolveLlm(LlmRole.NOTE)
            ?: throw MissingKeyException("API Key 已失效或未保存，请先到设置页填写")
        val systemPrompt = PromptLoader.load(context, PROMPT_RECALL)
        QuizJudge.normalize(
            AiClient.chatJson(
                ChatRequest(
                    baseUrl = llm.baseUrl,
                    apiKey = llm.apiKey,
                    model = llm.model,
                    temperature = 0.2,
                    maxTokens = AiBudgets.OUTPUT_TOKENS_JUDGE,
                    jsonMode = true,
                    source = "复述判卷",
                    reasoningEffort = llm.reasoningEffort.takeIf { it.isNotBlank() },
                    profileId = llm.profileId,
                    profileName = llm.profileName,
                    rpmLimit = llm.rpmLimit,
                    inputPricePerMillion = llm.inputPricePerMillion,
                    outputPricePerMillion = llm.outputPricePerMillion,
                    messages = listOf(
                        AiMessage("system", systemPrompt),
                        AiMessage("user", userJson(summary, recall)),
                    ),
                ),
                QuizJudgeResult.serializer(),
                onDelta = { },
                validate = { r ->
                    if (r.covered.isEmpty() && r.missing.isEmpty() && r.advice.isBlank()) {
                        "covered/missing/advice 全为空"
                    } else {
                        null
                    }
                },
            ),
        )
    }
}
