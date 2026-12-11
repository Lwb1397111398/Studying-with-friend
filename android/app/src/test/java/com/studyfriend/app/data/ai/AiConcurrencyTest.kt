package com.studyfriend.app.data.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * AI 调用并发闸（2026-12-11「最大并发可调」）：锁定「在途不超上限」「1 = 全串联」
 * 「越界值收敛到 1..10」三件事——全书分析把同一个闸传给章级与单元级两层并发，
 * 上限失效就是请求成倍打爆额度。
 */
class AiConcurrencyTest {

    /** 跑 [tasks] 个任务，返回观察到的最大同时在途数 */
    private fun peakOf(gate: AiConcurrency, tasks: Int, holdMs: Long = 40): Int = runBlocking {
        val inFlight = AtomicInteger(0)
        val peak = AtomicInteger(0)
        (1..tasks).map {
            async(Dispatchers.Default) {
                gate.withSlot {
                    val now = inFlight.incrementAndGet()
                    peak.updateAndGet { m -> maxOf(m, now) }
                    try {
                        delay(holdMs)
                    } finally {
                        inFlight.decrementAndGet()
                    }
                }
            }
        }.awaitAll()
        peak.get()
    }

    @Test
    fun inFlightNeverExceedsLimit() {
        // 12 个任务 / 上限 3：峰值必须是 3（不是 1，也不能是 4+）
        assertEquals(3, peakOf(AiConcurrency(3), tasks = 12))
    }

    @Test
    fun singleSlotIsSerial() {
        assertEquals("上限 1 = 全串联", 1, peakOf(AiConcurrency(1), tasks = 5))
    }

    @Test
    fun outOfRangeValuesAreClamped() {
        // 0 及负数收敛到 1（否则 Semaphore 初始化直接抛）
        assertEquals(1, peakOf(AiConcurrency(0), tasks = 4))
        // 超过上限收敛到 MAX：20 个任务也不会真开 20 路
        val peak = peakOf(AiConcurrency(99), tasks = 20)
        assertTrue("越界值应收敛到 ${AiConcurrency.MAX}，实际峰值 $peak", peak <= AiConcurrency.MAX)
    }
}
