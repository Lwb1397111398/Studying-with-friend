package com.studyfriend.app.data.ai

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** ProfileRateLimiter 单测（第 3 期）：不限速零等待、按档案隔离窗口、越限精确排队休眠 */
class ProfileRateLimiterTest {

    @Test
    fun rpmZero_doesNotDelay() = runBlocking {
        val sleeps = mutableListOf<Long>()
        val limiter = ProfileRateLimiter(nowMs = { 1000L }, sleeper = { sleeps += it })
        repeat(10) { limiter.acquire("p1", rpmLimit = 0) }
        assertTrue(sleeps.isEmpty())
    }

    @Test
    fun exceedingRpm_sleepsRemainingWindowThenAdvances() = runBlocking {
        var now = 10_000L
        val sleeps = mutableListOf<Long>()
        val limiter = ProfileRateLimiter(
            nowMs = { now },
            sleeper = { ms ->
                sleeps += ms
                now += ms
            },
            windowMs = 60_000L,
        )
        limiter.acquire("p1", rpmLimit = 2)
        now += 1_000L // 11_000
        limiter.acquire("p1", rpmLimit = 2)
        assertTrue("前 2 次在 2 RPM 内不应等待", sleeps.isEmpty())

        // 第 3 次在 11_000 到达，最早占位在 10_000 -> 应睡到 70_000（差 59_000 ms）
        limiter.acquire("p1", rpmLimit = 2)
        assertEquals(listOf(59_000L), sleeps)
    }

    @Test
    fun differentProfiles_haveIndependentWindows() = runBlocking {
        val sleeps = mutableListOf<Long>()
        val limiter = ProfileRateLimiter(nowMs = { 5_000L }, sleeper = { sleeps += it })
        limiter.acquire("p1", rpmLimit = 1)
        limiter.acquire("p2", rpmLimit = 1)
        assertTrue("不同档案互不挤占额度", sleeps.isEmpty())
    }

    @Test
    fun concurrentCallers_reserveSequentialWindows() = runBlocking {
        var now = 0L
        val sleeps = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val limiter = ProfileRateLimiter(
            nowMs = { now },
            sleeper = { ms -> sleeps += ms },
            windowMs = 60_000L,
        )
        val jobs = (1..3).map {
            async { limiter.acquire("p1", rpmLimit = 1) }
        }
        jobs.forEach { it.await() }
        // 第1个立即放行，第2个排到60s，第3个排到120s
        assertEquals(listOf(60_000L, 120_000L), sleeps.sorted())
    }
}
