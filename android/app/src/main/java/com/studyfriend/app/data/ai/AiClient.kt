package com.studyfriend.app.data.ai

import com.studyfriend.app.data.DiagLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.addJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.ConnectException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * 失败性质（2026-12-11 老板诉求「限流/额度耗尽别一直重试，赶紧停我好切渠道」）：
 * 决定这一次失败该「退避重试」还是「整批立即停」。
 */
enum class AiFailKind {
    /** 服务商侧限流（RPM/TPM/并发打满）：等窗口过去有恢复可能，可退避重试 */
    RATE_LIMIT,

    /** 账户额度耗尽 / 欠费 / 余额不足：重试只是重复撞墙，必须充值或换渠道 */
    QUOTA,

    /** 鉴权/权限/路径错：重试白打请求 */
    FATAL,

    /** 其它（超时、解析、未知）：按旧口径退避重试 */
    OTHER,
}

/** AI 调用失败，message 为可直接展示的中文；httpCode 非 2xx 时携带；kind 决定是否还值得重试 */
class AiException(
    message: String,
    val httpCode: Int? = null,
    val kind: AiFailKind = AiFailKind.OTHER,
) : Exception(message) {

    /** 是否值得退避重试：额度耗尽/鉴权类一律不重试（重试只烧时间与请求数，还会把日志刷成一片红） */
    val retryable: Boolean
        get() = kind != AiFailKind.QUOTA && kind != AiFailKind.FATAL && httpCode !in NO_RETRY_CODES

    companion object {
        /** 重试必败的状态码（402=余额不足，401/403=鉴权，404=路径） */
        val NO_RETRY_CODES = setOf(401, 402, 403, 404)
    }
}

/** images：data URI 形式（data:image/png;base64,…）的图片，供视觉模型；空 = 纯文本消息 */
data class AiMessage(val role: String, val content: String, val images: List<String> = emptyList())

data class ChatRequest(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val temperature: Double = 0.3,
    val maxTokens: Int? = null,
    val messages: List<AiMessage>,
    /** 读超时（ms）：视觉转写单页要 60 秒级，这类长任务调大；默认值见 [AiBudgets.READ_TIMEOUT_DEFAULT_MS] */
    val readTimeoutMs: Int = AiBudgets.READ_TIMEOUT_DEFAULT_MS,
    /** P0-② 降档梯子：true 时请求体带 response_format={"type":"json_object"}；仅 chatJson 链路消费，网关拒收自动降纯 prompt 档 */
    val jsonMode: Boolean = false,
    /** 来源标签（AI 运行日志显示用，不进请求体）：粗读/段落讲解/随手问…；空则日志回落显示模型名 */
    val source: String = "",
    /** 思考过程回调（2026-11-28 老板诉求「思考亮出来、思考完折叠」）：推理模型 &lt;think&gt; 段
     *  增量，仅盯屏弹层显示用；null=照旧静默滤除。不进返回值/落库/AI 运行日志（日志保持正文口径） */
    val onThink: ((String) -> Unit)? = null,
    /** 思考强度（2026-11-28；第 3 期新增 "none" 关闭）：null/空白 = 不传（服务商默认）；none/low/medium/high 请求体带
     *  reasoning_effort（OpenAI 兼容口径，中转站透传最广）。若端点 400 拒收则自动剥离重发。 */
    val reasoningEffort: String? = null,
    val includeUsage: Boolean = true,
    val profileId: String = "",
    val profileName: String = "",
    val rpmLimit: Int = 0,
    val inputPricePerMillion: Double = 0.0,
    val outputPricePerMillion: Double = 0.0,
    /** 内部重试前检查（如用户已点击优雅暂停）：返回 true 时抛 [AiPausedException]，不再发纠正重打 */
    val shouldAbortRetry: (() -> Boolean)? = null,
)

/**
 * OpenAI 兼容 /chat/completions 流式客户端（计划 M3 §3）。
 * OkHttp 单例共享连接池；onDelta 在 IO 线程回调，Compose mutableStateOf 写入线程安全。
 * 回调与返回值均已滤掉推理模型内联的 `<think>` 思考段（ThinkSuppressor，2026-11-21）。
 */
object AiClient {

    private val json = Json { ignoreUnknownKeys = true }

    private const val TAG_STREAM = "AiStream"

    /** 按档案 ID 独立限流的滑动窗口 RPM 控制器（单测可替换） */
    internal var rateLimiter = ProfileRateLimiter()

    /** 进程内只警告一次「流没收到 [DONE]」：多数中转都不发，逐次记录会把诊断日志刷成噪音 */
    @Volatile
    private var warnedNoDone = false

    /**
     * 共享 HTTP 客户端（2026-11-28 首字提速）：旧实现 HttpURLConnection 每次调用后
     * disconnect()，连接从不复用——「一键分析」逐章连环调用时每章都重付 DNS+TCP+TLS
     * 握手（首字平白多零点几秒到一秒）。OkHttp 单例默认连接池 5 空闲连接/5 分钟
     * keep-alive，同端点连续调用复用已握手的连接，首字不再多付握手成本。
     * readTimeout 各请求不同（chat 默认 90s / 视觉 180s / 模型列表 30s）→ 用
     * [OkHttpClient.newBuilder] per-call 覆盖：newBuilder 共享同一连接池，不会分池。
     */
    private val http = OkHttpClient.Builder()
        .connectTimeout(AiBudgets.CONNECT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        .build()

    /**
     * 全局限速：**已移除**（2026-12-11 老板拍板「这个限度直接删去」）。
     * 旧实现是滑动窗口每分钟 15 次（AiRateLimiter），批量链路满了自动排队。删掉之后
     * 请求节奏完全由设置页「AI 最大并发」决定（同时在途上限），撞 429 时靠各 Planner
     * 的块级/单元级退避重试兜底——要不要慢一点由服务商自己回话，不再由本机预设。
     */

    /** 中转站用户常粘贴全路径或尾斜杠：trim → 去尾 / → 不是 completions 结尾就拼上 */
    fun normalizeChatUrl(raw: String): String =
        raw.trim().trimEnd('/').let {
            if (it.endsWith("/chat/completions")) it else "$it/chat/completions"
        }

    /** 模型列表地址：trim → 去尾 / → 不是 /models 结尾就拼上（粘贴了全路径也兼容） */
    fun normalizeModelsUrl(raw: String): String =
        raw.trim().trimEnd('/').let {
            if (it.endsWith("/models")) it else "$it/models"
        }

    /**
     * 拉取服务商模型列表（OpenAI 兼容 GET /models，Bearer 鉴权），供「查找模型」选择。
     * 宽松解析：data[].id 为主，兜底 model/name 字段；根级裸数组也认；解析不动给空列表。
     * 失败抛 AiException（人话文案），调用方提示后仍可手填模型名。
     */
    suspend fun listModels(baseUrl: String, apiKey: String): List<String> =
        withContext(Dispatchers.IO) {
            val url = normalizeModelsUrl(baseUrl).toHttpUrlOrNull()
                ?: throw AiException("API 地址格式不正确，请检查")
            val call = http.newBuilder()
                .readTimeout(AiBudgets.READ_TIMEOUT_MODEL_LIST_MS.toLong(), TimeUnit.MILLISECONDS)
                .build()
                .newCall(
                    Request.Builder().url(url)
                        .header("Authorization", "Bearer $apiKey")
                        .header("Accept", "application/json")
                        .get()
                        .build(),
                )
            try {
                call.execute().use { resp ->
                    val code = resp.code
                    if (code !in 200..299) {
                        throw httpFailure(code, errorHead(resp))
                    }
                    val text = resp.body?.string() ?: ""
                    parseModelIds(text).distinct().sorted()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AiException) {
                throw e
            } catch (e: IOException) {
                throw AiException(friendlyIo(e))
            } catch (e: Exception) {
                throw AiException("拉取模型列表失败：${e.message ?: "未知错误"}")
            }
        }

    /** 模型 id 提取：任何形状不符都给空列表，不让单条脏数据毁掉整次拉取 */
    private fun parseModelIds(text: String): List<String> = try {
        val el = json.parseToJsonElement(text)
        val arr: JsonArray = when {
            el is JsonArray -> el
            el is JsonObject && el["data"] is JsonArray -> el["data"] as JsonArray
            else -> JsonArray(emptyList())
        }
        arr.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            // 只认字符串值：数字 id 是脏数据，放进去没法发给 /chat/completions
            listOf("id", "model", "name").firstNotNullOfOrNull { key ->
                (o[key] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
            }
        }
    } catch (e: Exception) {
        emptyList()
    }

    /** 温度解析：兼容中文逗号小数；非法/越界回退默认 0.3 */
    fun parseTemperature(raw: String, fallback: Double = 0.3): Double =
        raw.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in 0.0..1.0 } ?: fallback

    suspend fun chat(req: ChatRequest, onDelta: (String) -> Unit = {}): String {
        val logId = AiLogBus.begin(req.source, req.model)
        val url = normalizeChatUrl(req.baseUrl).toHttpUrlOrNull()
        if (url == null) {
            AiLogBus.finish(logId, error = "API 地址格式不正确，请检查设置")
            throw AiException("API 地址格式不正确，请检查设置")
        }
        try {
            if (req.rpmLimit > 0) {
                val limiterKey = req.profileId.ifBlank { "${req.baseUrl}|${req.model}" }
                rateLimiter.acquire(limiterKey, req.rpmLimit)
            }
            AiLogBus.streaming(logId)
            return withContext(Dispatchers.IO) {
                val job = coroutineContext[Job]
                var curReq = req
                var strippedReasoning = false
                var strippedStreamOpts = false
                var resultText = ""
                var doneLoop = false
                while (!doneLoop) {
                    val call = http.newBuilder()
                        .readTimeout(curReq.readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                        .build()
                        .newCall(
                            Request.Builder().url(url)
                                .header("Authorization", "Bearer ${curReq.apiKey}")
                                .header("Accept", "text/event-stream")
                                .post(bodyOf(curReq).toRequestBody("application/json".toMediaType()))
                                .build(),
                        )
                    val watcher = launch {
                        try {
                            awaitCancellation()
                        } finally {
                            call.cancel()
                        }
                    }
                    try {
                        call.execute().use { r ->
                            coroutineContext.ensureActive()
                            if (r.code == 400) {
                                val bodyStr = errorHead(r)
                                val lower = bodyStr.lowercase()
                                val rejectedJsonMode = curReq.jsonMode &&
                                    (lower.contains("response_format") || lower.contains("json_object") || lower.contains("json_schema"))
                                if (!rejectedJsonMode) {
                                    val downgrade = choose400Downgrade(curReq, lower, strippedReasoning, strippedStreamOpts)
                                    if (downgrade != null) {
                                        strippedReasoning = downgrade.strippedReasoning
                                        strippedStreamOpts = downgrade.strippedStreamOpts
                                        curReq = downgrade.nextReq
                                        DiagLog.w(
                                            TAG_STREAM,
                                            "HTTP 400 自动剥离参数重发：effort=${curReq.reasoningEffort}, usage=${curReq.includeUsage}",
                                        )
                                        return@use
                                    }
                                }
                                throw httpFailure(400, bodyStr)
                            }
                            if (r.code !in 200..299) {
                                throw httpFailure(r.code, errorHead(r))
                            }

                            val think = ThinkSuppressor { t ->
                                AiLogBus.think(logId, t)
                                curReq.onThink?.invoke(t)
                            }
                            val full = StringBuilder()
                            var sawAnyData = false
                            var sawDone = false
                            var lastUsage: SseUsage? = null
                            r.body?.charStream()?.buffered()?.useLines { lines ->
                                for (line in lines) {
                                    coroutineContext.ensureActive()
                                    if (!line.startsWith("data:")) continue
                                    sawAnyData = true
                                    val data = line.removePrefix("data:").trim()
                                    if (data == "[DONE]") {
                                        sawDone = true
                                        break
                                    }
                                    val chunk = extractSseChunk(data)
                                    if (chunk.reasoning.isNotEmpty()) {
                                        AiLogBus.think(logId, chunk.reasoning)
                                        curReq.onThink?.invoke(chunk.reasoning)
                                    }
                                    if (chunk.content.isNotEmpty()) {
                                        val visible = think.feed(chunk.content)
                                        if (visible.isNotEmpty()) {
                                            full.append(visible)
                                            onDelta(visible)
                                            AiLogBus.delta(logId, visible)
                                        }
                                    }
                                    if (chunk.usage != null) {
                                        lastUsage = chunk.usage
                                    }
                                }
                            }
                            if (!sawAnyData) {
                                throw AiException("AI 连接中断：服务端没有返回任何内容（断流或网关异常），请重试")
                            }
                            if (!sawDone && !warnedNoDone) {
                                warnedNoDone = true
                                DiagLog.w(TAG_STREAM, "SSE 流未收到 [DONE] 就结束（中转兼容模式，按正常结束处理）")
                            }
                            val tail = think.finish()
                            if (tail.isNotEmpty()) {
                                full.append(tail)
                                onDelta(tail)
                                AiLogBus.delta(logId, tail)
                            }
                            lastUsage?.let { u ->
                                val cost =
                                    (u.promptTokens * curReq.inputPricePerMillion +
                                        u.completionTokens * curReq.outputPricePerMillion) / 1_000_000.0
                                val recorded = TokenUsage(
                                    promptTokens = u.promptTokens,
                                    completionTokens = u.completionTokens,
                                    totalTokens = u.totalTokens,
                                    costCny = cost,
                                )
                                AiLogBus.recordUsage(logId, recorded)
                                AiLogBus.usagePersister?.invoke(
                                    curReq.profileId,
                                    curReq.profileName.ifBlank { curReq.model },
                                    curReq.model,
                                    curReq.source.ifBlank { curReq.model },
                                    recorded,
                                    System.currentTimeMillis(),
                                )
                            }
                            resultText = full.toString()
                            doneLoop = true
                        }
                    } finally {
                        watcher.cancel()
                    }
                }
                AiLogBus.finish(logId)
                resultText
            }
        } catch (e: CancellationException) {
            AiLogBus.cancel(logId)
            throw e
        } catch (e: AiException) {
            AiLogBus.finish(logId, error = e.message)
            throw e
        } catch (e: IOException) {
            if (coroutineContext[Job]?.isCancelled == true) {
                AiLogBus.cancel(logId)
                throw CancellationException("cancelled")
            }
            val msg = friendlyIo(e)
            AiLogBus.finish(logId, error = msg)
            throw AiException(msg)
        } catch (e: Exception) {
            if (coroutineContext[Job]?.isCancelled == true) {
                AiLogBus.cancel(logId)
                throw CancellationException("cancelled")
            }
            val msg = "请求失败：${e.message ?: "未知错误"}"
            AiLogBus.finish(logId, error = msg)
            throw AiException(msg)
        }
    }

    /**
     * 要求 AI 返回 JSON：chat → 剥壳 → 反序列化；失败自动重试 1 次
     * （附加提示"只输出 JSON"），再失败抛含原始输出片段的异常（计划 M3 §4）。
     *
     * P0-② 降档梯子（借鉴 bilingual_book_maker structured.py 范式，MIT）：
     * - req.jsonMode=true 先走 JSON mode（response_format）；网关以 400/422 拒收或解析/校验不过
     *   → 降纯 prompt 档（被拒档位本轮内不重打，不重复付费），已有输出作为 assistant 上下文带入；
     * - validate 钩子非空时对解析结果做结构校验（如判卷结果全空），失败带纠正语重试一次；
     * - jsonMode=false 的调用方行为与旧版完全一致（零回归面）。
     */
    suspend fun <T> chatJson(
        req: ChatRequest,
        deserializer: DeserializationStrategy<T>,
        validate: ((T) -> String?)? = null,
        onDelta: (String) -> Unit = {},
    ): T {
        if (req.jsonMode) {
            val first = try {
                chat(req, onDelta)
            } catch (e: AiException) {
                // 仅格式类拒收降档（response_format 未实现）；鉴权/限流/路径错原样抛，交上层退避
                if (e.httpCode == 400 || e.httpCode == 422) null else throw e
            }
            if (first != null) {
                val parsed = parseJson(first, deserializer)
                val err = parsed?.let { validate?.invoke(it) }
                if (parsed != null && err == null) return parsed
                if (req.shouldAbortRetry?.invoke() == true) throw AiPausedException()
                return chatJsonFallback(req, deserializer, onDelta, validate, seed = first, corrective = err)
            }
            if (req.shouldAbortRetry?.invoke() == true) throw AiPausedException()
            return chatJsonFallback(req, deserializer, onDelta, validate, seed = null, corrective = null)
        }
        return chatJsonFallback(req, deserializer, onDelta, validate, seed = null, corrective = null)
    }

    /** 解析 + 剥壳一次；失败返回 null（取消除外）。chatJson 梯子各档共用 */
    private fun <T> parseJson(raw: String, deserializer: DeserializationStrategy<T>): T? = try {
        json.decodeFromString(deserializer, JsonSlicer.slice(raw))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** 纯 prompt 档（原 chatJson 主体）：首打（可带降档种子与纠正语）→ 失败纠正重试 1 次 → 抛人话异常 */
    private suspend fun <T> chatJsonFallback(
        req: ChatRequest,
        deserializer: DeserializationStrategy<T>,
        onDelta: (String) -> Unit,
        validate: ((T) -> String?)?,
        seed: String?,
        corrective: String?,
    ): T {
        val hasSeed = !seed.isNullOrBlank()
        val seedUserPrompt = when {
            corrective != null -> "上一轮输出的问题：$corrective。请修正后重新输出完整 JSON。"
            hasSeed -> RETRY_HINT
            else -> null
        }
        val plainReq = req.copy(
            jsonMode = false,
            messages = req.messages +
                // 降档种子：JSON mode 档已产出内容时作为 assistant 上下文带入，
                // 并务必成对追加 user 纠正提示，确保消息列表末尾永远是 role="user"
                (if (hasSeed) listOf(AiMessage("assistant", seed!!.take(2000))) else emptyList()) +
                (if (seedUserPrompt != null) listOf(AiMessage("user", seedUserPrompt)) else emptyList()),
        )
        val first = chat(plainReq, onDelta)
        val parsed = parseJson(first, deserializer)
        val err = parsed?.let { validate?.invoke(it) }
        if (parsed != null && err == null) return parsed
        if (req.shouldAbortRetry?.invoke() == true) throw AiPausedException()
        // 立刻重打常撞限流窗口；稍等片刻再要 JSON（推理模型输出长，也给网关喘息）
        delay(1_500)
        if (req.shouldAbortRetry?.invoke() == true) throw AiPausedException()
        // 正文为空 = 思考吃满了输出预算（finish=length）：原样重打只会再收到一次空串，
        // 必须翻倍预算并换提示（"不是合法 JSON"对空正文场景语义不准）。
        // maxTokens=null 的请求无从翻倍、沿用服务端默认预算（当前所有 chatJson 调用方都显式传值）
        val blankContent = first.isBlank()
        val hint = when {
            blankContent -> BLANK_CONTENT_HINT
            parsed != null -> "你上一轮的 JSON 结构不合格（$err）。请重新输出完整 JSON，不要任何其他文字。"
            else -> RETRY_HINT
        }
        val retryReq = plainReq.copy(
            maxTokens = if (blankContent) plainReq.maxTokens?.let { it * 2 } else plainReq.maxTokens,
            messages = plainReq.messages +
                (if (!blankContent) listOf(AiMessage("assistant", first.take(2000))) else emptyList()) +
                AiMessage("user", hint),
        )
        val second = chat(retryReq, onDelta)
        val parsed2 = parseJson(second, deserializer)
        val err2 = parsed2?.let { validate?.invoke(it) }
        if (parsed2 != null && err2 == null) return parsed2
        throw AiException(
            when {
                parsed2 != null -> "AI 输出的 JSON 结构不合格（$err2），原始输出片段：${second.take(120)}"
                else -> "AI 输出的 JSON 无法解析，原始输出片段：${second.take(120)}"
            },
        )
    }

    private const val RETRY_HINT = "你上一次的输出不是合法 JSON。请只输出 JSON，不要任何其他文字、解释或代码围栏。"

    private const val BLANK_CONTENT_HINT = "上一次回复没有任何正文内容（可能是思考耗尽了输出预算），请直接输出最终结果本身。"

    private fun bodyOf(req: ChatRequest): String = buildJsonObject {
        put("model", req.model)
        put("stream", true)
        put("temperature", req.temperature)
        req.maxTokens?.let { put("max_tokens", it) }
        req.reasoningEffort?.trim()?.takeIf { it.isNotEmpty() }?.let {
            // 思考强度（OpenAI 兼容口径）：空白值不发，保持与服务商默认完全一致的旧行为
            put("reasoning_effort", it)
        }
        if (req.includeUsage) {
            put("stream_options", buildJsonObject { put("include_usage", true) })
        }
        if (req.jsonMode) {
            // P0-② 降档梯子第 1 档：JSON mode（OpenAI 兼容 response_format）
            put("response_format", buildJsonObject { put("type", "json_object") })
        }
        putJsonArray("messages") {
            req.messages.forEach { m ->
                addJsonObject {
                    put("role", m.role)
                    if (m.images.isEmpty()) {
                        put("content", m.content)
                    } else {
                        // OpenAI 兼容视觉格式：content 为 parts 数组（文本段 + image_url 段）
                        putJsonArray("content") {
                            addJsonObject {
                                put("type", "text")
                                put("text", m.content)
                            }
                            m.images.forEach { uri ->
                                addJsonObject {
                                    put("type", "image_url")
                                    putJsonObject("image_url") { put("url", uri) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }.toString()

    private data class SseUsage(
        val promptTokens: Int,
        val completionTokens: Int,
        val totalTokens: Int,
    )

    private data class SseChunk(
        val content: String = "",
        val reasoning: String = "",
        val usage: SseUsage? = null,
    )

    private data class DowngradeStep(
        val nextReq: ChatRequest,
        val strippedReasoning: Boolean,
        val strippedStreamOpts: Boolean,
    )

    private fun choose400Downgrade(
        req: ChatRequest,
        lowerError: String,
        strippedReasoning: Boolean,
        strippedStreamOpts: Boolean,
    ): DowngradeStep? {
        val canStripReasoning = !strippedReasoning && !req.reasoningEffort.isNullOrBlank()
        val canStripStreamOpts = !strippedStreamOpts && req.includeUsage
        val mentionsReasoning = lowerError.contains("reasoning") || lowerError.contains("effort")
        val mentionsStreamOpts = lowerError.contains("stream_options") || lowerError.contains("include_usage")
        return when {
            canStripReasoning && mentionsReasoning -> DowngradeStep(
                nextReq = req.copy(reasoningEffort = null),
                strippedReasoning = true,
                strippedStreamOpts = strippedStreamOpts,
            )
            canStripStreamOpts && mentionsStreamOpts -> DowngradeStep(
                nextReq = req.copy(includeUsage = false),
                strippedReasoning = strippedReasoning,
                strippedStreamOpts = true,
            )
            canStripReasoning -> DowngradeStep(
                nextReq = req.copy(reasoningEffort = null),
                strippedReasoning = true,
                strippedStreamOpts = strippedStreamOpts,
            )
            canStripStreamOpts && !req.jsonMode -> DowngradeStep(
                nextReq = req.copy(includeUsage = false),
                strippedReasoning = strippedReasoning,
                strippedStreamOpts = true,
            )
            else -> null
        }
    }

    /** 宽松提取 SSE chunk 的正文增量、外置思考字段（reasoning_content / reasoning）及 usage 统计 */
    private fun extractSseChunk(data: String): SseChunk = try {
        val obj = json.parseToJsonElement(data).jsonObject
        val choice0 = (obj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
        val delta = choice0?.get("delta") as? JsonObject
        val content = primitiveStr(delta?.get("content"))
        val reasoning = primitiveStr(delta?.get("reasoning_content"))
            .ifEmpty { primitiveStr(delta?.get("reasoning")) }
        val usageObj = obj["usage"] as? JsonObject
        val usage = if (usageObj != null) {
            val pt = (usageObj["prompt_tokens"] as? JsonPrimitive)?.intOrNull
                ?: (usageObj["input_tokens"] as? JsonPrimitive)?.intOrNull ?: 0
            val ct = (usageObj["completion_tokens"] as? JsonPrimitive)?.intOrNull
                ?: (usageObj["output_tokens"] as? JsonPrimitive)?.intOrNull ?: 0
            val tt = (usageObj["total_tokens"] as? JsonPrimitive)?.intOrNull ?: (pt + ct)
            if (pt > 0 || ct > 0 || tt > 0) SseUsage(pt, ct, tt) else null
        } else null
        SseChunk(content = content, reasoning = reasoning, usage = usage)
    } catch (e: Exception) {
        SseChunk()
    }

    private fun primitiveStr(el: kotlinx.serialization.json.JsonElement?): String =
        when (el) {
            is JsonPrimitive -> if (el.isString || el.content != "null") el.content else ""
            else -> ""
        }

    /**
     * HTTP 非 2xx 统一出口（2026-12-11）：先判性质再给人话文案。
     * 额度耗尽与限流都会返回 429，但处置完全不同——额度耗尽重试只会一直撞，
     * 限流退避窗口后可能恢复。分类结果同时决定 [AiException.retryable] 与熔断策略。
     */
    private fun httpFailure(code: Int, body: String): AiException {
        val kind = classifyFailure(code, body)
        return AiException(friendlyHttp(code, body, kind), httpCode = code, kind = kind)
    }

    private fun friendlyHttp(code: Int, body: String, kind: AiFailKind): String = when (code) {
        401 -> "API Key 无效或无权限"
        402 -> "账户余额不足或额度已耗尽，请充值或切换渠道后重试"
        403 -> if (kind == AiFailKind.QUOTA) "账户额度已耗尽或欠费，请充值或切换渠道后重试" else "API Key 无效或无权限"
        404 -> "接口路径不存在，检查 API 地址"
        429 -> if (kind == AiFailKind.QUOTA) "账户额度已耗尽，请充值或切换渠道后重试" else "请求太频繁或额度用尽"
        else -> "请求失败（HTTP $code）${if (body.isNotBlank()) "：$body" else ""}"
    }

    /**
     * 失败分类（单测锚点，2026-12-11）：429 既可能是限流也可能是额度耗尽，靠响应体区分。
     * 余额/欠费类强信号一律按额度耗尽（不可恢复）；笼统提到 quota 但明确带 rate/too many
     * 的仍按限流（可退避）。
     */
    internal fun classifyFailure(code: Int, body: String): AiFailKind {
        if (code == 402) return AiFailKind.QUOTA
        if (code == 401 || code == 404) return AiFailKind.FATAL
        val b = body.lowercase()
        val quota = looksLikeQuota(b)
        return when {
            code == 403 -> if (quota) AiFailKind.QUOTA else AiFailKind.FATAL
            code == 429 -> if (quota) AiFailKind.QUOTA else AiFailKind.RATE_LIMIT
            else -> AiFailKind.OTHER
        }
    }

    /** 额度/余额耗尽的响应体特征（中英双语；只认强信号，避免把「请求数配额」误判成欠费） */
    private val QUOTA_MARKERS = listOf(
        "insufficient_quota", "insufficient quota", "exceeded your current quota",
        "insufficient_balance", "insufficient balance", "insufficient credit", "credit balance",
        "billing", "payment required", "payment_required", "out of credits", "no credit",
        "余额", "欠费", "额度不足", "额度已用尽", "额度用尽", "超出额度", "充值",
    )

    private fun looksLikeQuota(lowerBody: String): Boolean {
        if (QUOTA_MARKERS.any { lowerBody.contains(it) }) return true
        // 只说 quota、且没有限流特征 → 按额度耗尽处理（Google 系 "You exceeded your current quota"）
        return lowerBody.contains("quota") &&
            !lowerBody.contains("rate limit") &&
            !lowerBody.contains("too many") &&
            !lowerBody.contains("rpm") &&
            !lowerBody.contains("tpm")
    }

    /**
     * 连接层错误人话化（实景体验轮 2026-11-21）：此前直接把 Java 异常原文亮给用户
     * （实测「网络异常： failed to connect to vsllm.com/2a03:2880:… after 15000ms」）。
     * 按异常类型给可操作的人话建议，技术细节截短附后供反馈排查。
     */
    internal fun friendlyIo(e: IOException): String {
        val detail = (e.message ?: "").take(120)
        val msg = e.message ?: ""
        val hint = when (e) {
            is UnknownHostException -> "域名解析失败——检查 API 地址拼写，或当前网络访问不了该域名"
            is ConnectException -> "连不上服务器——检查网络，或该地址需要代理才能访问"
            is SocketTimeoutException ->
                if (msg.contains("connect", ignoreCase = true)) "连接超时——网络不通、服务器无响应，或该地址需要代理"
                else "服务器响应超时——稍后重试，或换更快的模型"
            is SSLException -> "HTTPS 握手失败——检查 API 地址是否正确、端口是否被拦截"
            else -> "网络连接失败——检查网络后重试"
        }
        return if (detail.isBlank()) hint else "$hint（详情：$detail）"
    }

    /** 只读错误响应前 300 字节（低内存友好），body 缺失返回空串 */
    private fun errorHead(resp: Response): String = try {
        resp.peekBody(300L).string()
    } catch (e: IOException) {
        ""
    }
}
