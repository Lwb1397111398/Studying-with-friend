package com.studyfriend.app.data.ai

import com.studyfriend.app.data.DiagLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 渠道熔断（2026-12-11 老板诉求：**「限流/额度耗尽时不会自动停，反而一直重试；十并发
 * 一定要留着（快），但停下来得很智能，我要赶紧切另一个渠道」**）。
 *
 * 此前的问题：每个讲解单元/粗读块各自 `repeat(3)` 重试，10 并发 × 3 次 = 同一面墙撞
 * 30 次，日志刷成一片「失败」；更糟的是各 lane 互相不知道对方也撞墙了，谁也停不下来。
 *
 * 本类只做一件事：**把「渠道不可用」变成整个运行共享的状态**，任何一次 429/额度报错都
 * 记在这里，一旦判定「不是偶发」，整批立刻停发新请求、在途/退避中的请求也直接退出。
 *
 * 判定口径（分两种，处置完全不同）：
 * - 额度耗尽 / 欠费 / 余额不足 → **一次即熔断**。重试 100 次也只会回同一个 429，纯烧时间。
 * - 限流 → **连续 [TRIP_AFTER_RATE_LIMITS] 次 429 且期间没有任何成功**才熔断。这样
 *   服务商只是把并发压得比较紧（部分请求照样成功）时不会误停；一旦全线 429 就立刻停。
 *
 * 生命周期：**运行级**——由 [AiConcurrency] 持有，全书分析把同一个池传给章级与单元级，
 * 因此一章撞墙等于整本书停。老板切渠道后重跑是新的一次运行、新的熔断器，已生成内容
 * 走缓存零重烧（各 Planner 的断点续跑），所以「停」的代价很低。
 */
class AiChannelBreaker {

    /** 熔断原因（人类可读，直接进 UI/日志）与性质 */
    data class Blocked(val kind: AiFailKind, val message: String)

    private val blocked = AtomicReference<Blocked?>(null)

    /** 连续限流计数：任何一次成功即归零（偶发 429 不该拖垮整批） */
    private val rateLimitStreak = AtomicInteger(0)

    /** 熔断唤醒信号：退避中的协程靠它提前醒来，不必傻等满 30/60/120 秒 */
    private val tripSignal = CompletableDeferred<String>()

    /** 当前熔断状态；null=正常 */
    val blockedNow: Blocked? get() = blocked.get()

    val isBlocked: Boolean get() = blocked.get() != null

    /** 一次请求成功：渠道仍可用，连续限流计数归零 */
    fun onSuccess() {
        if (blocked.get() == null) rateLimitStreak.set(0)
    }

    /**
     * 上报一次失败。返回 true = 此刻渠道已被判死（本次失败触发或此前已触发）。
     * 非 429 / 非额度类错误不参与熔断判定——那是个别请求的问题，该重试还是重试。
     */
    fun report(e: AiException): Boolean {
        if (blocked.get() != null) return true
        when (e.kind) {
            AiFailKind.QUOTA -> trip(Blocked(AiFailKind.QUOTA, QUOTA_MESSAGE))
            AiFailKind.RATE_LIMIT -> {
                val streak = rateLimitStreak.incrementAndGet()
                if (streak >= TRIP_AFTER_RATE_LIMITS) {
                    trip(Blocked(AiFailKind.RATE_LIMIT, rateLimitMessage(streak)))
                }
            }
            AiFailKind.FATAL, AiFailKind.OTHER -> Unit
        }
        return blocked.get() != null
    }

    /**
     * 退避等待：最多等 [ms]，但被熔断立即唤醒。
     * 返回 true = 等待期间（或此前）已熔断，调用方应停止重试并上抛。
     */
    suspend fun awaitTrip(ms: Long): Boolean =
        blocked.get() != null || withTimeoutOrNull(ms) { tripSignal.await() } != null

    /** 已熔断则抛人话异常（上层 catch 后按中断处理，不会再次重试：kind 决定不可重试） */
    fun throwIfBlocked() {
        blocked.get()?.let { b ->
            throw AiException(b.message, httpCode = if (b.kind == AiFailKind.RATE_LIMIT) 429 else 402, kind = b.kind)
        }
    }

    private fun trip(b: Blocked) {
        if (!blocked.compareAndSet(null, b)) return
        tripSignal.complete(b.message)
        DiagLog.w(TAG, "渠道熔断：${b.message}")
        // 日志页留一条醒目记录：老板看图时一眼能看出「是它自己停的，不是我没点到」
        AiLogBus.notice(b.message)
    }

    companion object {
        private const val TAG = "AiBreaker"

        /** 连续多少次「无任何成功」的 429 才判渠道不可用（10 并发下第一波通常就够触发） */
        const val TRIP_AFTER_RATE_LIMITS = 5

        const val QUOTA_MESSAGE = "账户额度已耗尽（或余额不足），本批任务已停止——请充值或切换渠道后重试"

        fun rateLimitMessage(streak: Int) =
            "渠道持续限流（连续 $streak 次 429 未成功），本批任务已停止——请切换渠道或稍后重试"
    }
}
