package com.studyfriend.app.data.ai

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 渠道熔断（2026-12-11 老板诉求「限流/额度耗尽别一直重试，赶紧停我好切渠道」）：
 * 锁定三件事——①额度耗尽一次即停 ②限流要连续且期间无成功才停（偶发 429 不误伤）
 * ③退避中的 lane 被熔断提前唤醒（不是傻等 30/60/120 秒再撞一次）。
 */
class AiChannelBreakerTest {

    @Before
    fun reset() = AiLogBus.clear()

    private fun rateLimit() = AiException("请求太频繁", httpCode = 429, kind = AiFailKind.RATE_LIMIT)

    private fun quota() = AiException("额度耗尽", httpCode = 429, kind = AiFailKind.QUOTA)

    @Test
    fun quotaTripsOnFirstFailure() {
        val b = AiChannelBreaker()
        assertTrue("额度耗尽一次即熔断", b.report(quota()))
        assertTrue(b.isBlocked)
        assertEquals(AiFailKind.QUOTA, b.blockedNow?.kind)
        assertTrue("文案要告诉老板怎么恢复", b.blockedNow!!.message.contains("切换渠道"))
        // 日志页只留一条系统提示条（不是每单元一条失败）
        assertEquals(1, AiLogBus.snapshots.value.count { it.isNotice })
    }

    @Test
    fun rateLimitTripsOnlyAfterConsecutiveFailures() {
        val b = AiChannelBreaker()
        repeat(AiChannelBreaker.TRIP_AFTER_RATE_LIMITS - 1) {
            assertFalse("第 ${it + 1} 次 429 还没到阈值，不该停", b.report(rateLimit()))
        }
        assertTrue("连续第 ${AiChannelBreaker.TRIP_AFTER_RATE_LIMITS} 次 429 判定渠道不可用", b.report(rateLimit()))
        assertEquals(AiFailKind.RATE_LIMIT, b.blockedNow?.kind)
    }

    @Test
    fun anySuccessResetsRateLimitStreak() {
        val b = AiChannelBreaker()
        // 部分请求照样成功 = 服务商只是压着并发，不该整批停
        repeat(AiChannelBreaker.TRIP_AFTER_RATE_LIMITS - 1) { b.report(rateLimit()) }
        b.onSuccess()
        repeat(AiChannelBreaker.TRIP_AFTER_RATE_LIMITS - 1) {
            assertFalse("有成功即清零，不该熔断", b.report(rateLimit()))
        }
        assertFalse(b.isBlocked)
    }

    @Test
    fun nonRateLimitErrorsDoNotTrip() {
        val b = AiChannelBreaker()
        repeat(20) { b.report(AiException("服务器响应超时", httpCode = null)) }
        repeat(5) { b.report(AiException("Key 无效", httpCode = 401, kind = AiFailKind.FATAL)) }
        assertFalse("超时/鉴权属于个别请求问题，不该触发渠道熔断", b.isBlocked)
    }

    @Test
    fun backoffWakesUpEarlyWhenTripped() = runBlocking {
        val b = AiChannelBreaker()
        val started = System.currentTimeMillis()
        val tripper = launch {
            delay(150)
            b.report(quota())
        }
        // 若没被唤醒，这里会傻等 30 秒
        val woke = b.awaitTrip(30_000)
        tripper.join()
        val elapsed = System.currentTimeMillis() - started
        assertTrue("退避等待应被熔断唤醒", woke)
        assertTrue("应在 1 秒内醒来，实际 ${elapsed}ms", elapsed < 1_000)

        val e = runCatching { b.throwIfBlocked() }.exceptionOrNull()
        assertTrue(e is AiException)
        e as AiException
        assertEquals(AiFailKind.QUOTA, e.kind)
        assertFalse("额度耗尽不可重试", e.retryable)
    }

    @Test
    fun awaitTripTimesOutWhenNothingTrips() = runBlocking {
        val b = AiChannelBreaker()
        val woke = b.awaitTrip(80)
        assertFalse("没熔断就按时返回，继续正常重试", woke)
        assertFalse(b.isBlocked)
    }

    @Test
    fun retryableFlagMatchesKind() {
        assertTrue(AiException("超时").retryable)
        assertTrue(AiException("限流", 429, AiFailKind.RATE_LIMIT).retryable)
        assertFalse(AiException("额度", 429, AiFailKind.QUOTA).retryable)
        assertFalse(AiException("余额", 402).retryable)
        assertFalse(AiException("权限", 403).retryable)
        assertFalse(AiException("无 Key", 401).retryable)
    }
}
