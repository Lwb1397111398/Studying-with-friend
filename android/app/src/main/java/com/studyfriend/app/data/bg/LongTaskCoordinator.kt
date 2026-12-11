package com.studyfriend.app.data.bg

import com.studyfriend.app.data.DiagLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 支持后台保活的长任务类型（统一接入 dataSync 前台服务） */
enum class LongTaskKind(val displayName: String) {
    BOOK_ANALYSIS("全书分析"),
    CHAPTER_ANALYSIS("一章到底"),
    OCR_IMPORT("扫描书本地识别"),
}

/** 正在后台保活的长任务展示快照 */
data class LongTaskSnapshot(
    val kind: LongTaskKind,
    val title: String,
    val detail: String,
    val progress: Int = -1,
    val max: Int = 0,
    val startedAtMs: Long = 0L,
    val extraActiveCount: Int = 0,
)

/** 长任务结束或超时暂停的结果通知数据 */
data class LongTaskCompletion(
    val kind: LongTaskKind,
    val title: String,
    val message: String,
    val isError: Boolean,
    val timestampMs: Long,
)

/** 前台服务驱动抽象：真机走 [AndroidLongTaskDriver]，单测/Robolectric 沙盒可注入轻量替身 */
interface ForegroundServiceDriver {
    fun startOrUpdate(snapshot: LongTaskSnapshot)
    fun postCompletion(completion: LongTaskCompletion)
    fun stopForeground()
}

/** 空驱动：Robolectric 无真实前台服务环境或无需通知时使用 */
object NoOpForegroundServiceDriver : ForegroundServiceDriver {
    override fun startOrUpdate(snapshot: LongTaskSnapshot) = Unit
    override fun postCompletion(completion: LongTaskCompletion) = Unit
    override fun stopForeground() = Unit
}

/**
 * 长任务后台保活协调器（第 4 期）：
 * 统一收拢全书一键分析、一章到底与本地扫描 OCR 三条长耗时链路，驱动单一 `dataSync` 前台服务：
 * - 多任务并存时合并维护，前一个完成或取消后自动接力展示剩余任务，全部结束才撤前台服务；
 * - 对进度刷新做节流（默认 400ms），防止高频逐页/逐块回调触发系统 NotificationManager 限流；
 * - 按 Android 14/15 `dataSync` 6 小时限制与主动 5.5 小时阈值做安全收口、断点提示与超时降级。
 */
class LongTaskCoordinator(
    private val driver: ForegroundServiceDriver,
    private val clock: () -> Long = System::currentTimeMillis,
    private val notifyThrottleMs: Long = DEFAULT_NOTIFY_THROTTLE_MS,
    private val maxSessionMs: Long = MAX_FOREGROUND_SESSION_MS,
) {

    private data class ActiveTask(
        val snapshot: LongTaskSnapshot,
        val onCancel: () -> Unit,
    )

    private val lock = Any()
    private val activeTasks = LinkedHashMap<LongTaskKind, ActiveTask>()
    private var sessionStartMs: Long = 0L
    private var lastNotifyMs: Long = 0L
    private var lastNotifiedKind: LongTaskKind? = null
    private var lastNotifiedTitle: String? = null
    private var lastNotifiedCount: Int = 0

    private val _activeSnapshot = MutableStateFlow<LongTaskSnapshot?>(null)
    val activeSnapshot: StateFlow<LongTaskSnapshot?> = _activeSnapshot.asStateFlow()

    private val _lastCompletion = MutableStateFlow<LongTaskCompletion?>(null)
    val lastCompletion: StateFlow<LongTaskCompletion?> = _lastCompletion.asStateFlow()

    private val _timedOut = MutableStateFlow(false)
    val timedOut: StateFlow<Boolean> = _timedOut.asStateFlow()

    fun activeKinds(): Set<LongTaskKind> = synchronized(lock) { activeTasks.keys.toSet() }

    /**
     * 注册或刷新一个长任务的保活状态与进度。
     * 若当前前台会话累计已达 [maxSessionMs]（默认 5.5 小时），会主动触发超时安全降级并取消任务，
     * 避免撞上 Android 15 `dataSync` 6 小时硬杀阈值抛出 `ForegroundServiceDidNotStopInTimeException`。
     */
    fun registerOrUpdate(
        kind: LongTaskKind,
        title: String,
        detail: String,
        progress: Int = -1,
        max: Int = 0,
        onCancel: () -> Unit,
    ) {
        val now = clock()
        var mergedToNotify: LongTaskSnapshot? = null
        var hitDurationLimit = false

        synchronized(lock) {
            if (activeTasks.isEmpty()) {
                sessionStartMs = now
                lastNotifyMs = 0L
                _timedOut.value = false
            } else if (now - sessionStartMs >= maxSessionMs) {
                hitDurationLimit = true
            }

            if (!hitDurationLimit) {
                val existingStart = activeTasks[kind]?.snapshot?.startedAtMs ?: now
                activeTasks[kind] = ActiveTask(
                    snapshot = LongTaskSnapshot(
                        kind = kind,
                        title = title,
                        detail = detail,
                        progress = progress,
                        max = max,
                        startedAtMs = existingStart,
                    ),
                    onCancel = onCancel,
                )
                val merged = buildMergedLocked()
                _activeSnapshot.value = merged
                val shouldPush = lastNotifyMs == 0L ||
                    merged.kind != lastNotifiedKind ||
                    merged.title != lastNotifiedTitle ||
                    activeTasks.size != lastNotifiedCount ||
                    (max > 0 && progress >= max) ||
                    (now - lastNotifyMs >= notifyThrottleMs)
                if (shouldPush) {
                    lastNotifyMs = now
                    lastNotifiedKind = merged.kind
                    lastNotifiedTitle = merged.title
                    lastNotifiedCount = activeTasks.size
                    mergedToNotify = merged
                }
            }
        }

        if (hitDurationLimit) {
            onServiceTimeout(fgsType = -1, reason = "已达后台保活安全时长上限（5.5 小时）")
            return
        }
        mergedToNotify?.let { driver.startOrUpdate(it) }
    }

    /** 任务结束收口：移除对应任务；若仍有其他长任务则接力刷新通知，否则撤除前台服务 */
    fun complete(
        kind: LongTaskKind,
        title: String,
        message: String,
        isError: Boolean = false,
        notifyCompletion: Boolean = true,
    ) {
        val now = clock()
        var nextMerged: LongTaskSnapshot? = null
        var stopAll = false
        var completionToPost: LongTaskCompletion? = null

        synchronized(lock) {
            val removed = activeTasks.remove(kind)
            if (notifyCompletion) {
                val completion = LongTaskCompletion(
                    kind = kind,
                    title = title,
                    message = message,
                    isError = isError,
                    timestampMs = now,
                )
                _lastCompletion.value = completion
                completionToPost = completion
            }
            if (activeTasks.isEmpty()) {
                resetSessionLocked()
                stopAll = removed != null || _activeSnapshot.value != null
                _activeSnapshot.value = null
            } else {
                val merged = buildMergedLocked()
                _activeSnapshot.value = merged
                lastNotifyMs = now
                lastNotifiedKind = merged.kind
                lastNotifiedTitle = merged.title
                lastNotifiedCount = activeTasks.size
                nextMerged = merged
            }
        }

        if (stopAll) {
            driver.stopForeground()
        } else if (nextMerged != null) {
            driver.startOrUpdate(nextMerged!!)
        }
        completionToPost?.let { driver.postCompletion(it) }
    }

    /** 用户点击通知栏「停止」或应用退出时主动取消；[kind] 为 null 表示取消全部活跃长任务 */
    fun cancel(kind: LongTaskKind?) {
        val callbacks = mutableListOf<() -> Unit>()
        var nextMerged: LongTaskSnapshot? = null
        var stopAll = false

        synchronized(lock) {
            if (kind == null) {
                if (activeTasks.isEmpty()) return
                activeTasks.values.forEach { callbacks += it.onCancel }
                activeTasks.clear()
                resetSessionLocked()
                _activeSnapshot.value = null
                stopAll = true
            } else {
                val removed = activeTasks.remove(kind) ?: return
                callbacks += removed.onCancel
                if (activeTasks.isEmpty()) {
                    resetSessionLocked()
                    _activeSnapshot.value = null
                    stopAll = true
                } else {
                    val merged = buildMergedLocked()
                    _activeSnapshot.value = merged
                    lastNotifyMs = clock()
                    lastNotifiedKind = merged.kind
                    lastNotifiedTitle = merged.title
                    lastNotifiedCount = activeTasks.size
                    nextMerged = merged
                }
            }
        }

        if (stopAll) {
            driver.stopForeground()
        } else if (nextMerged != null) {
            driver.startOrUpdate(nextMerged!!)
        }
        callbacks.forEach { cb -> runCatching { cb() } }
    }

    /**
     * 系统 `Service.onTimeout` 或主动时长守卫触发的超时安全降级（幂等）：
     * 立即清空活跃表、发出断点保存提醒并停止前台服务，随后通知所有运行中任务优雅中止。
     */
    fun onServiceTimeout(
        fgsType: Int,
        reason: String = "系统 dataSync 后台保活已达时长上限",
    ) {
        val callbacks = mutableListOf<() -> Unit>()
        val kinds = mutableListOf<LongTaskKind>()
        var completion: LongTaskCompletion? = null

        synchronized(lock) {
            if (activeTasks.isEmpty()) {
                resetSessionLocked()
                _activeSnapshot.value = null
                // 即使状态已空也确保系统前台通知被撤掉
                completion = null
            } else {
                val primaryKind = activeTasks.keys.first()
                activeTasks.forEach { (k, v) ->
                    kinds += k
                    callbacks += v.onCancel
                }
                activeTasks.clear()
                resetSessionLocked()
                _activeSnapshot.value = null
                _timedOut.value = true
                val c = LongTaskCompletion(
                    kind = primaryKind,
                    title = "后台任务已安全暂停",
                    message = "$reason，已完成进度均已保存，重新打开 App 点击继续即可断点续跑",
                    isError = true,
                    timestampMs = clock(),
                )
                _lastCompletion.value = c
                completion = c
            }
        }

        val c = completion
        if (c == null) {
            driver.stopForeground()
            return
        }
        DiagLog.w("LongTaskFgs", "dataSync 超时降级 fgsType=$fgsType tasks=$kinds：$reason")
        driver.postCompletion(c)
        driver.stopForeground()
        callbacks.forEach { cb -> runCatching { cb() } }
    }

    private fun buildMergedLocked(): LongTaskSnapshot {
        val primary = activeTasks.values.first().snapshot
        return primary.copy(extraActiveCount = (activeTasks.size - 1).coerceAtLeast(0))
    }

    private fun resetSessionLocked() {
        sessionStartMs = 0L
        lastNotifyMs = 0L
        lastNotifiedKind = null
        lastNotifiedTitle = null
        lastNotifiedCount = 0
    }

    companion object {
        /** 默认通知刷新节流窗口，避免逐页高频刷通知被系统丢弃 */
        const val DEFAULT_NOTIFY_THROTTLE_MS = 400L

        /** 主动降级时限：5.5 小时，留出余量早于 Android 15 dataSync 6 小时强杀上限 */
        const val MAX_FOREGROUND_SESSION_MS = 5 * 60 * 60 * 1000L + 30 * 60 * 1000L
    }
}
