package com.studyfriend.app.data.ai

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * 按模型档案（profileId）独立限流的滑动窗口 RPM 控制器（60s 窗口）。
 * - `rpmLimit <= 0` 表示不限速，零等待直接放行。
 * - 使用 FIFO 预占槽位 + 锁外挂起：多并发协程撞限流时有序排队，不忙等、不惊群。
 */
class ProfileRateLimiter(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
    private val windowMs: Long = 60_000L,
) {
    private class Bucket {
        val mutex = Mutex()
        val timestamps = ArrayDeque<Long>()
    }

    private val buckets = ConcurrentHashMap<String, Bucket>()

    suspend fun acquire(profileKey: String, rpmLimit: Int) {
        if (rpmLimit <= 0 || profileKey.isBlank()) return
        val bucket = buckets.getOrPut(profileKey) { Bucket() }
        val waitMs = bucket.mutex.withLock {
            val now = nowMs()
            while (bucket.timestamps.isNotEmpty() && bucket.timestamps.first() <= now - windowMs) {
                bucket.timestamps.removeFirst()
            }
            if (bucket.timestamps.size < rpmLimit) {
                bucket.timestamps.addLast(now)
                0L
            } else {
                val oldest = bucket.timestamps.removeFirst()
                val slotAt = (oldest + windowMs).coerceAtLeast(now)
                bucket.timestamps.addLast(slotAt)
                (slotAt - now).coerceAtLeast(1L)
            }
        }
        if (waitMs > 0L) sleeper(waitMs)
    }

    fun reset() {
        buckets.clear()
    }
}
