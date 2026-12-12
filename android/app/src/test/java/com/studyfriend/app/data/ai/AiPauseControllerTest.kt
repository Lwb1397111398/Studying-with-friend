package com.studyfriend.app.data.ai

import com.studyfriend.app.data.study.plannerBackoff
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 优雅暂停控制器单测：
 * - 已进入在途槽位的请求照常跑完并更新 inFlightCount；
 * - 暂停后任何新请求在排队前/获锁前立即抛 AiPausedException 且绝不触发渠道熔断；
 * - 退避等待期间触发暂停立刻唤醒退出；clearPause 后恢复正常发请求。
 */
class AiPauseControllerTest {

    @Test
    fun pause_letsInFlightFinishAndBlocksNewSlotsWithoutTrippingBreaker() = runBlocking {
        val pause = AiPauseController()
        val gate = AiConcurrency(max = 2, pause = pause)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        val inFlight = async(Dispatchers.Default) {
            gate.withSlot {
                entered.complete(Unit)
                release.await()
                "流式收尾完成"
            }
        }
        entered.await()
        assertEquals(1, pause.inFlightCount.value)

        // 点击暂停：立即置位，但不打断已进入槽位的请求
        pause.requestPause()
        assertTrue(pause.isPaused)
        assertTrue(gate.isStopping)

        // 新请求必须被立即挡掉，且不进入执行体、不触发渠道熔断
        var secondExecuted = false
        val newErr = runCatching {
            gate.withSlot {
                secondExecuted = true
                "不应执行"
            }
        }.exceptionOrNull()
        assertTrue("新请求应抛 AiPausedException，实际 $newErr", newErr is AiPausedException)
        assertFalse(secondExecuted)
        assertFalse("优雅暂停绝不能误触发渠道熔断", gate.breaker.isBlocked)

        // 放行在途请求：照常成功返回、inFlightCount 归零
        release.complete(Unit)
        assertEquals("流式收尾完成", inFlight.await())
        assertEquals(0, pause.inFlightCount.value)

        // 解除暂停后恢复放行
        pause.clearPause()
        assertFalse(pause.isPaused)
        val resumed = gate.withSlot { "继续后新请求" }
        assertEquals("继续后新请求", resumed)
    }

    @Test
    fun pause_wakesBackoffImmediatelyAndThrowsAiPaused() = runBlocking {
        val pause = AiPauseController()
        val breaker = AiChannelBreaker()

        supervisorScope {
            val waiting = async(Dispatchers.Default) {
                plannerBackoff(
                    lastError = AiException("限流", httpCode = 429, kind = AiFailKind.RATE_LIMIT),
                    attempt = 1, // 60 秒档位
                    breaker = breaker,
                    pause = pause,
                )
            }
            // 等协程进入挂起再点暂停
            kotlinx.coroutines.delay(50)
            val t0 = System.currentTimeMillis()
            pause.requestPause()
            val err = runCatching { waiting.await() }.exceptionOrNull()
            val elapsed = System.currentTimeMillis() - t0

            assertTrue(err is AiPausedException)
            assertTrue("暂停应立即唤醒 60s 退避等待（实际 ${elapsed}ms）", elapsed < 2_000)
            assertFalse(breaker.isBlocked)
        }
    }
}
