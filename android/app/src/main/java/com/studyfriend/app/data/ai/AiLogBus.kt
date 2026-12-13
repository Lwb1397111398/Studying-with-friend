package com.studyfriend.app.data.ai

import com.studyfriend.app.data.DiagLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 一条 AI 调用日志的生命阶段 */
enum class AiLogState {
    /** 已记任务、请求尚未发出（begin 与 streaming 之间的瞬态；全局 RPM 限流已移除） */
    QUEUED,
    /** 请求已发出；出字后实时追加 */
    STREAMING,
    /** 正常完成 */
    DONE,
    /** 失败（error 为可直接展示的人话原因） */
    ERROR,
    /** 被取消（用户停止/新任务替换） */
    CANCELLED,
}

/** 已到终态（完成 / 失败 / 取消）：不会再更新，可以被条数上限裁掉、被「清空」清掉 */
val AiLogState.isFinished: Boolean
    get() = this == AiLogState.DONE || this == AiLogState.ERROR || this == AiLogState.CANCELLED

/** 一次 AI 网络请求的实时日志。chatJson 降档重试会落多条——真实反映实际打了几次请求。 */
data class AiLogSession(
    val id: Long,
    /** 来源标签：粗读/段落讲解/随手问…（ChatRequest.source，缺省回落模型名） */
    val source: String,
    val model: String,
    val state: AiLogState,
    /** begin 时刻（含排队） */
    val startMs: Long,
    /** 领到名额、开始连接的时刻；null=还在排队 */
    val connectMs: Long? = null,
    /** 首字到达时刻；null=还没出字 */
    val firstDeltaMs: Long? = null,
    /** 进入终态的时刻；null=未结束 */
    val endMs: Long? = null,
    /** 正文累计字符数（全量口径，不受文本截尾影响） */
    val chars: Int = 0,
    /** 实时正文（尾部截断，展示用） */
    val text: String = "",
    /** 思考过程（2026-11-28 老板诉求「日志里也想看思考」）：推理模型 &lt;think&gt; 段
     *  累积文本，尾部截断展示用；正文/落库口径不受影响 */
    val thinking: String = "",
    /** 第一段思考到达时刻；null=本次调用无思考（非推理模型） */
    val thinkFirstMs: Long? = null,
    val error: String? = null,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = 0,
    val costCny: Double = 0.0,
    /** 系统提示条（非一次请求）：渠道熔断/整批主动停止等结论性事件，UI 特殊渲染 */
    val isNotice: Boolean = false,
)

data class TokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = 0,
    val costCny: Double = 0.0,
)

/**
 * AI 运行日志中枢（2026-11-28）：老板诉求「以前完全不知道 AI 有没有运转、速度如何」——
 * 埋点收口在 AiClient.chat（所有 AI 请求的唯一入口），这里只做内存态记录与快照发布：
 * begin（建记录）→ streaming（连接/出字）→ finish（完成/失败）或 cancel（取消）。
 *
 * UI 从 [snapshots] collectAsState 实时刷新；设置页入口卡用同一份数据显示进行中数量。
 * 完成时顺手写一行 DiagLog（导出诊断日志能带每次调用的耗时与字数，排障有据）。
 *
 * 设计取舍：纯内存不落库（实时看板用途，进程死了日志也没意义）；text 只留尾部
 * [TEXT_TAIL_MAX] 字符防长输出撑爆重组与内存；条数上限 [SESSIONS_MAX] 裁最旧。
 * 全部写操作走锁；delta 高频但对象小（≤50 条小快照），实测够用不为过早优化加复杂度。
 */
object AiLogBus {

    private val lock = Any()
    private val sessions = ArrayList<AiLogSession>()
    private val _snapshots = MutableStateFlow<List<AiLogSession>>(emptyList())

    /** 持久化钩子（StudyApp 注册写入 ai_usage_logs，纯单元测试未注册时静默跳过） */
    @Volatile
    var usagePersister: ((profileId: String, profileName: String, model: String, source: String, usage: TokenUsage, createdAt: Long) -> Unit)? = null

    /** 不可变快照：index 0 = 最新。日志页与设置页入口卡共用 */
    val snapshots: StateFlow<List<AiLogSession>> = _snapshots.asStateFlow()

    private var nextId = 1L

    /** 记一条新调用（QUEUED 瞬态）；返回 id 供后续 delta/finish */
    fun begin(source: String, model: String): Long = synchronized(lock) {
        val id = nextId++
        sessions.add(
            0,
            AiLogSession(
                id = id, source = source.ifBlank { model }, model = model,
                state = AiLogState.QUEUED, startMs = System.currentTimeMillis(),
            ),
        )
        trimLocked()
        publishLocked()
        id
    }

    /** 请求已发出、开始连接 */
    fun streaming(id: Long) = update(id) {
        it.copy(state = AiLogState.STREAMING, connectMs = System.currentTimeMillis())
    }

    /** 流式增量到达：首次记首字时刻；正文累计与截尾 */
    fun delta(id: Long, text: String) = update(id) {
        val merged = it.text + text
        it.copy(
            state = AiLogState.STREAMING,
            firstDeltaMs = it.firstDeltaMs ?: System.currentTimeMillis(),
            chars = it.chars + text.length,
            text = tail(merged),
        )
    }

    /** 思考段增量（收口在 AiClient.chat：所有 AI 调用的思考都进日志，与 UI 是否亮思考无关） */
    fun think(id: Long, text: String) = update(id) {
        it.copy(
            state = AiLogState.STREAMING,
            thinking = tail(it.thinking + text),
            thinkFirstMs = it.thinkFirstMs ?: System.currentTimeMillis(),
        )
    }

    /** 记录本轮调用的 Token 消耗与估算人民币成本 */
    fun recordUsage(id: Long, usage: TokenUsage) = update(id) {
        it.copy(
            promptTokens = usage.promptTokens,
            completionTokens = usage.completionTokens,
            totalTokens = usage.totalTokens,
            costCny = usage.costCny,
        )
    }

    /**
     * 系统提示条（2026-12-11）：不是一次 AI 请求，而是「本批任务被主动停了」这类
     * 结论性事件（如渠道熔断）。插在日志流最上方，老板打开日志一眼能看到「是系统
     * 自己及时停了」，而不是对着一片红色失败猜发生了什么。
     */
    fun notice(message: String) = synchronized(lock) {
        val now = System.currentTimeMillis()
        val id = nextId++
        sessions.add(
            0,
            AiLogSession(
                id = id,
                source = "已自动停止",
                model = "",
                state = AiLogState.ERROR,
                startMs = now,
                endMs = now,
                error = message,
                isNotice = true,
            ),
        )
        trimLocked()
        publishLocked()
    }

    /** 终态：error=null 完成；否则失败。终态幂等（重复 finish/cancel 不改账） */
    fun finish(id: Long, error: String? = null) = update(id) {
        if (it.state == AiLogState.DONE || it.state == AiLogState.ERROR) return@update it
        val end = System.currentTimeMillis()
        val s = it.copy(state = if (error == null) AiLogState.DONE else AiLogState.ERROR, endMs = end, error = error)
        // 顺手写诊断日志：导出给 AI 排障时每次调用耗时/字数可查（DiagLog 未 install 静默丢弃）
        if (error == null) {
            DiagLog.i(TAG, diagLine(s))
        } else {
            DiagLog.e(TAG, diagLine(s) + " 失败：$error")
        }
        s
    }

    /** 取消（用户停止/替换/队列中被打断） */
    fun cancel(id: Long) = update(id) {
        if (it.state == AiLogState.DONE || it.state == AiLogState.ERROR) return@update it
        it.copy(state = AiLogState.CANCELLED, endMs = System.currentTimeMillis())
    }

    /** 清空全部记录（单测隔离用；日志页按钮走 [clearFinished]） */
    fun clear() = synchronized(lock) {
        sessions.clear()
        publishLocked()
    }

    /**
     * 清掉已经结束的记录，正在跑的留着（日志页「清空」按钮）。
     * 运行中按一下，在途请求的卡片不会消失——否则请求还在跑、页面上却找不到它了。
     */
    fun clearFinished() = synchronized(lock) {
        sessions.removeAll { it.state.isFinished }
        publishLocked()
    }

    private fun update(id: Long, fn: (AiLogSession) -> AiLogSession) = synchronized(lock) {
        val idx = sessions.indexOfFirst { it.id == id }
        if (idx >= 0) {
            sessions[idx] = fn(sessions[idx])
            // 刚结束的请求让列表回到上限内（在途期间为了不丢卡片可能暂时超限）
            trimLocked()
            publishLocked()
        }
    }

    /**
     * 上限裁最旧（列表头=最新，从尾部裁）。**还没结束的请求不裁**（2026-12-13）：
     * 它们之后还要继续更新，裁掉后卡片消失但请求照跑，页头「正在干活」的计数也对不上。
     * 同时在途的请求比上限还多时列表会暂时超限，等它们各自结束再由 [update] 裁回来。
     */
    private fun trimLocked() {
        var i = sessions.size - 1
        while (sessions.size > SESSIONS_MAX && i >= 0) {
            if (sessions[i].state.isFinished) sessions.removeAt(i)
            i--
        }
    }

    private fun publishLocked() {
        _snapshots.value = sessions.toList()
    }

    /** 尾部截断：超长只留最后 TEXT_TAIL_MAX 字符，前缀「…」标意截断 */
    private fun tail(text: String): String =
        if (text.length <= TEXT_TAIL_MAX) text else "…" + text.substring(text.length - TEXT_TAIL_MAX)

    /** DiagLog 一行摘要：排队/思考/首字/出字耗时与速度（首字时刻缺失时给「无输出」） */
    private fun diagLine(s: AiLogSession): String {
        val queueSec = s.connectMs?.let { (it - s.startMs) / 1000.0 }
        val first = s.firstDeltaMs
        return buildString {
            append("[${s.source}]")
            if (queueSec != null && queueSec >= 0.05) append(" 排队${fmtSec(queueSec)}")
            // 思考时长=思考首段→正文首字（思考吃满预算无正文时→结束时刻）
            s.thinkFirstMs?.let { thinkStart ->
                append(" 思考${fmtSec(((first ?: s.endMs ?: System.currentTimeMillis()) - thinkStart) / 1000.0)}")
            }
            if (first != null) {
                append(" 首字${fmtSec((first - (s.connectMs ?: s.startMs)) / 1000.0)}")
                val span = (s.endMs ?: System.currentTimeMillis()) - first
                if (span > 0) append(" ${s.chars}字/${fmtSec(span / 1000.0)}（${fmtSpeed(s.chars, span)}）")
                else append(" ${s.chars}字")
            } else {
                append(" 无输出")
            }
            if (s.totalTokens > 0) {
                append(" · ${s.totalTokens}tok")
            }
        }
    }

    // ---- 展示格式化（日志页与 DiagLog 共用口径；公开供单测锁定） ----

    fun fmtSec(sec: Double): String =
        if (sec >= 60) "${(sec / 60).toInt()}分${(sec % 60).toInt().toString().padStart(2, '0')}秒"
        else "%.1f秒".format(sec)

    fun fmtSpeed(chars: Int, spanMs: Long): String {
        if (spanMs <= 0) return "—"
        return "%.0f字/秒".format(chars * 1000.0 / spanMs)
    }

    private const val TAG = "AiCall"

    /** 单条正文文本保留上限（尾部）：放宽至 24,000 字以完整装下多章合批输出，同时防极端长输出撑爆重组 */
    const val TEXT_TAIL_MAX = 24_000

    /** 保留条数上限：约等于一次「一键分析全书」的调用面，再早的没回看价值 */
    const val SESSIONS_MAX = 50
}
