package com.studyfriend.app.data.study

import com.studyfriend.app.data.ai.AiChannelBreaker
import com.studyfriend.app.data.ai.AiException
import com.studyfriend.app.data.ai.AiPauseController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 429（限流）退避档位（体验增量轮）：按重试次数递增 30→60→120s 封顶——
 *  固定 30s 对 rpm/tpm 很紧的 token 套餐端点不够，连续撞墙说明窗口没过，加倍等 */
internal val BACKOFF_429_STEPS_MS = longArrayOf(30_000L, 60_000L, 120_000L)

/** 退避时长纯函数（单测锚点）：429 按档位 30→60→120s 递增封顶，其余错误 2s */
internal fun backoffDelayMs(lastError: Exception?, attempt: Int): Long =
    if (lastError is AiException && lastError.httpCode == 429) {
        BACKOFF_429_STEPS_MS[attempt.coerceIn(0, BACKOFF_429_STEPS_MS.lastIndex)]
    } else {
        2_000L
    }

/**
 * 重试前退避。[attempt]=当前是第几次重试前的等待（0 起）。
 *
 * 传了 [breaker] 或 [pause] 时退避是「可被熔断/暂停提前唤醒」的：高并发下整批都在等
 * 30/60/120 秒，只要渠道熔断或用户点击暂停，等待中的 lane 立刻醒来退出，不傻等到点
 * 再发请求。醒来后依次检查暂停与熔断并抛对应异常。
 */
internal suspend fun plannerBackoff(
    lastError: Exception?,
    attempt: Int = 0,
    breaker: AiChannelBreaker? = null,
    pause: AiPauseController? = null,
) {
    pause?.throwIfPaused()
    breaker?.throwIfBlocked()
    val ms = backoffDelayMs(lastError, attempt)
    if (breaker == null && pause == null) {
        delay(ms)
        return
    }
    coroutineScope {
        val wake = CompletableDeferred<Unit>()
        val watchers = buildList {
            if (breaker != null) {
                add(
                    launch {
                        breaker.awaitTrip(ms)
                        wake.complete(Unit)
                    },
                )
            }
            if (pause != null) {
                add(
                    launch {
                        pause.awaitPause(ms)
                        wake.complete(Unit)
                    },
                )
            }
        }
        try {
            withTimeoutOrNull(ms) { wake.await() }
        } finally {
            watchers.forEach { it.cancel() }
        }
    }
    pause?.throwIfPaused()
    breaker?.throwIfBlocked()
}

/** 流式 partial 的发射间隔：攒增量至多每 100ms 发一次状态。
 *  逐 delta 全量 toString 是 O(n²) 拷贝且每个 delta 触发一次下游重组，长输出越到后面越卡 */
internal const val STREAM_FLUSH_MS = 100L
