package com.studyfriend.app.data.study

import com.studyfriend.app.data.ai.AiChannelBreaker
import com.studyfriend.app.data.ai.AiException
import com.studyfriend.app.data.ai.AiFailKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 体验增量轮：429 退避按重试次数递增 30→60→120s 封顶；其余错误固定 2s */
class PlannerBackoffTest {

    @Test
    fun backoff429IncreasesByAttempt() {
        assertEquals(30_000L, backoffDelayMs(AiException("Too Many Requests", httpCode = 429), 0))
        assertEquals(60_000L, backoffDelayMs(AiException("Too Many Requests", httpCode = 429), 1))
        assertEquals(120_000L, backoffDelayMs(AiException("Too Many Requests", httpCode = 429), 2))
        // 超出档位数封顶 120s（防 attempt 越界）
        assertEquals(120_000L, backoffDelayMs(AiException("Too Many Requests", httpCode = 429), 5))
        // 负数防御：压回首档
        assertEquals(30_000L, backoffDelayMs(AiException("Too Many Requests", httpCode = 429), -3))
    }

    @Test
    fun otherErrorsStayFlat() {
        // 非 429（含网络异常/5xx/解析失败）维持 2s 小歇，不随 attempt 递增
        assertEquals(2_000L, backoffDelayMs(AiException("Key 无效", httpCode = 401), 0))
        assertEquals(2_000L, backoffDelayMs(IllegalStateException("解析失败"), 3))
        assertEquals(2_000L, backoffDelayMs(null, 1))
    }

    @Test
    fun backoffAbortsImmediatelyWhenBreakerTripped() = runBlocking {
        // 2026-12-11：10 个 lane 各等 30/60/120 秒是「一直重试」的观感来源。
        // 熔断后等待必须立刻结束并抛出，让整批马上停。
        val breaker = AiChannelBreaker()
        breaker.report(AiException("额度耗尽", 429, AiFailKind.QUOTA))
        val started = System.currentTimeMillis()
        val e = runCatching { plannerBackoff(AiException("限流", 429), 2, breaker) }.exceptionOrNull()
        val elapsed = System.currentTimeMillis() - started

        assertTrue("应抛熔断异常，实际 $e", e is AiException)
        assertEquals(AiFailKind.QUOTA, (e as AiException).kind)
        assertTrue("120s 档位不该真等，实际 ${elapsed}ms", elapsed < 1_000)
    }

    @Test
    fun backoffKeepsRetryingWhenBreakerHealthy() = runBlocking {
        // 渠道正常时退避语义不变（这里用非 429 的 2s 档位，仍按原样等待）
        val breaker = AiChannelBreaker()
        val outcome = runCatching { plannerBackoff(AiException("超时"), 0, breaker) }.exceptionOrNull()
        assertNull("没熔断就该正常放过、继续重试", outcome)
    }
}
