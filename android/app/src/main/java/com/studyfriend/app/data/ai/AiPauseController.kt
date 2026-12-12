package com.studyfriend.app.data.ai

import com.studyfriend.app.data.DiagLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * 优雅暂停异常：用户点击「暂停新请求」后，未发出的新批次/新阶段/补跑/重试/退避在入口处抛出。
 *
 * 刻意**不继承** [AiException]（绝不触发渠道熔断），也**不继承** CancellationException
 * （绝不打断同作用域内已经在流式接收的兄弟协程）。
 */
class AiPausedException(message: String = PAUSED_MESSAGE) : Exception(message) {
    companion object {
        const val PAUSED_MESSAGE = "已暂停：在途请求已全部接收并保存，随时可继续"
    }
}

/** 暂停完成后可在 AI 页一键续跑的任务句柄 */
data class ResumableAiTask(
    val label: String,
    val resume: () -> Unit,
)

/**
 * 全局 AI 优雅暂停控制器：
 * - 点击「暂停新请求」后立即置位 [paused]，阻止所有新的 API 调用、重试、补跑与队列翻书；
 * - **不取消**已经在途的 HTTP/SSE 流，等待它们正常接收、解析并安全落库；
 * - 通过 [inFlightCount] 向 UI 实时汇报还有几路在途，全部收尾后呈「已暂停」并提供一键续跑。
 */
class AiPauseController {

    private val _paused = MutableStateFlow(false)
    val paused: StateFlow<Boolean> = _paused.asStateFlow()
    val isPaused: Boolean get() = _paused.value

    private val inFlightAtomic = AtomicInteger(0)
    private val _inFlightCount = MutableStateFlow(0)
    val inFlightCount: StateFlow<Int> = _inFlightCount.asStateFlow()

    private val _resumableTask = MutableStateFlow<ResumableAiTask?>(null)
    val resumableTask: StateFlow<ResumableAiTask?> = _resumableTask.asStateFlow()

    private val signalLock = Any()
    private var pauseSignal = CompletableDeferred<Unit>()

    /** 请求优雅暂停：立刻拦住后续新请求，同时唤醒所有正在退避等待的协程 */
    fun requestPause() {
        val signalToComplete: CompletableDeferred<Unit>?
        val changed: Boolean
        synchronized(signalLock) {
            changed = !_paused.value
            if (changed) {
                _paused.value = true
                signalToComplete = pauseSignal
            } else {
                signalToComplete = null
            }
        }
        signalToComplete?.complete(Unit)
        if (changed) {
            DiagLog.i(TAG, "用户请求暂停新请求（当前在途 ${inFlightAtomic.get()} 路继续收尾）")
            AiLogBus.notice("已请求暂停：正在等待当前在途输出完成并保存，不再发起新调用")
        }
    }

    /** 解除暂停状态（用户点击继续、启动新任务或手动关闭暂停条时调用） */
    fun clearPause(clearResumable: Boolean = true) {
        synchronized(signalLock) {
            _paused.value = false
            if (pauseSignal.isCompleted) {
                pauseSignal = CompletableDeferred()
            }
            if (clearResumable) {
                _resumableTask.value = null
            }
        }
    }

    /** 登记一个在暂停状态下可一键续跑的任务；仅在当前处于暂停态时生效 */
    fun registerResumable(label: String, resume: () -> Unit) {
        if (_paused.value) {
            _resumableTask.value = ResumableAiTask(label = label, resume = resume)
        }
    }

    fun clearResumable() {
        _resumableTask.value = null
    }

    fun enterInFlight() {
        _inFlightCount.value = inFlightAtomic.incrementAndGet()
    }

    fun exitInFlight() {
        val next = inFlightAtomic.decrementAndGet().coerceAtLeast(0)
        if (next == 0) inFlightAtomic.set(0)
        _inFlightCount.value = next
    }

    fun throwIfPaused() {
        if (_paused.value) throw AiPausedException()
    }

    /**
     * 在退避睡眠期间监听暂停信号，最多等待 [ms]；返回 true = 已触发暂停。
     */
    suspend fun awaitPause(ms: Long): Boolean {
        if (_paused.value) return true
        val sig = synchronized(signalLock) { pauseSignal }
        return _paused.value || withTimeoutOrNull(ms) { sig.await() } != null
    }

    companion object {
        private const val TAG = "AiPause"
    }
}
