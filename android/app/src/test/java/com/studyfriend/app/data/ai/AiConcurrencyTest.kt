package com.studyfriend.app.data.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun withSlotFailsFastAfterBreakerTrips() = runBlocking {
        val gate = AiConcurrency(3)
        gate.breaker.report(AiException("额度耗尽", httpCode = 429, kind = AiFailKind.QUOTA))
        var ran = false
        val e = runCatching { gate.withSlot { ran = true } }.exceptionOrNull()
        assertTrue("熔断后应直接抛人话异常，实际 $e", e is AiException)
        assertEquals(AiFailKind.QUOTA, (e as AiException).kind)
        assertFalse("熔断后不该再发请求", ran)
    }

    @Test
    fun failureReportsTripTheSharedBreaker() = runBlocking {
        // 10 并发共用一道闸：任一 lane 报额度耗尽，整闸立刻停（这正是老板要的「一起停」）
        val gate = AiConcurrency(3)
        runCatching {
            gate.withSlot { throw AiException("额度耗尽", httpCode = 429, kind = AiFailKind.QUOTA) }
        }
        assertTrue(gate.breaker.isBlocked)
        val secondRan = AtomicInteger(0)
        runCatching { gate.withSlot { secondRan.incrementAndGet() } }
        assertEquals("第二个 lane 不该真发请求", 0, secondRan.get())
    }

    // ---------- 上限运行中可调（2026-12-13 老板诉求「改了立刻生效」） ----------
    //
    // 下面每个用例都用 [Held] 占位：请求拿到许可后停在原地，等测试手动放行，
    // 「第几路结束、结束后放不放行」完全由用例决定，不靠 sleep 碰运气。

    /** 等到条件成立（最多 5 秒）；等不到就判失败，不让用例无声挂死 */
    private suspend fun awaitUntil(what: String, cond: () -> Boolean) {
        val ok = withTimeoutOrNull(5_000) { while (!cond()) delay(2) }
        assertTrue("5 秒内等不到：$what", ok != null)
    }

    /** 记录一次运行里观察到的在途数 */
    private class Tracker {
        val inFlight = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val started = AtomicInteger(0)
    }

    /** 占位请求：进入许可即登记，然后挂起等 [finish]；[isIn] = 此刻是否持有许可 */
    private class Held(private val gate: AiConcurrency, private val t: Tracker) {
        private val release = CompletableDeferred<Unit>()
        private val entered = CompletableDeferred<Unit>()
        val isIn: Boolean get() = entered.isCompleted

        fun launchIn(scope: CoroutineScope): Job = scope.launch(Dispatchers.Unconfined) {
            gate.withSlot {
                val now = t.inFlight.incrementAndGet()
                t.peak.updateAndGet { m -> maxOf(m, now) }
                t.started.incrementAndGet()
                entered.complete(Unit)
                try {
                    release.await()
                } finally {
                    t.inFlight.decrementAndGet()
                }
            }
        }

        fun finish() {
            release.complete(Unit)
        }
    }

    @Test
    fun raisingLimitReleasesQueuedRequestsImmediately() = runBlocking {
        val gate = AiConcurrency(2)
        val t = Tracker()
        val held = List(5) { Held(gate, t) }
        held.forEach { it.launchIn(this) }
        assertEquals("上限 2：只放 2 路", 2, t.started.get())

        gate.resize(4)
        assertEquals("调到 4：排队的立刻再放 2 路", 4, t.started.get())
        assertEquals(4, t.inFlight.get())

        gate.resize(10)
        assertEquals("调到 10：最后 1 路也放出来", 5, t.started.get())
        assertEquals(5, t.peak.get())
        held.forEach { it.finish() }
    }

    @Test
    fun loweringLimitLetsInFlightFinishThenHoldsAtNewLimit() = runBlocking {
        // 老板的原话：5 路调到 4 路——其中 1 路结束后不补位（在途 4 已满），
        // 第 2 路结束后才开始下一个
        val gate = AiConcurrency(5)
        val t = Tracker()
        val held = List(7) { Held(gate, t) }
        held.forEach { it.launchIn(this) }
        assertEquals(5, t.started.get())

        gate.resize(4)
        assertEquals("调小不掐在途：5 路照常在跑", 5, t.inFlight.get())
        t.peak.set(0) // 从这里开始盯「缩容后在途是否超过新上限」

        held[0].finish()
        assertEquals("第 1 路结束：在途 4 路已满，不补位", 5, t.started.get())
        assertEquals(4, t.inFlight.get())

        held[1].finish()
        assertEquals("第 2 路结束：在途降到 3，放 1 路进来", 6, t.started.get())
        assertEquals(4, t.inFlight.get())

        held[2].finish()
        assertEquals("第 3 路结束：又一个 3 路空位，最后一个排队的放进来", 7, t.started.get())
        assertEquals(4, t.inFlight.get())

        held[3].finish()
        assertEquals("没人排队了：收尾一路少一路", 7, t.started.get())
        assertEquals(3, t.inFlight.get())
        held[4].finish()
        held[5].finish()
        assertEquals(1, t.inFlight.get())
        assertEquals("缩容后在途最多 4 路，再没回到 5", 4, t.peak.get())
        held[6].finish()
        assertEquals(0, gate.active)
    }

    @Test
    fun loweringThenRaisingReopensSlots() = runBlocking {
        val gate = AiConcurrency(3)
        val t = Tracker()
        val held = List(5) { Held(gate, t) }
        held.forEach { it.launchIn(this) }
        assertEquals(3, t.started.get())

        gate.resize(1)
        held[0].finish()
        held[1].finish()
        assertEquals("降到 1 路：在途 1 路时排队的不放", 3, t.started.get())

        gate.resize(3)
        assertEquals("调回 3：排队的立刻放 2 路", 5, t.started.get())
        assertEquals(3, t.inFlight.get())
        held.drop(2).forEach { it.finish() }
    }

    @Test
    fun resizeClampsOutOfRangeAndReportsCurrentLimit() {
        val gate = AiConcurrency(3)
        gate.resize(99)
        assertEquals(AiConcurrency.MAX, gate.max)
        assertEquals(AiConcurrency.MAX, gate.limit.value)
        gate.resize(0)
        assertEquals(AiConcurrency.MIN, gate.max)
        gate.resize(-5)
        assertEquals(AiConcurrency.MIN, gate.max)
    }

    @Test
    fun resizeAllBroadcastsToEveryLivePool() = runBlocking {
        val a = AiConcurrency(2)
        val b = AiConcurrency(3)
        // 返回值只断言下限：同一进程里别的用例留下的池没被回收时也会被一并改到
        assertTrue("两个池都从各自的值改成 5", AiConcurrency.resizeAll(5) >= 2)
        assertEquals(5, a.max)
        assertEquals(5, b.max)
        // 广播后行为真的跟着变：a 池原本只放 2 路，现在放 5 路
        val t = Tracker()
        val held = List(4) { Held(a, t) }
        held.forEach { it.launchIn(this) }
        assertEquals(4, t.started.get())
        held.forEach { it.finish() }

        assertTrue("至少改到了 a 这一个池", AiConcurrency.resizeAll(1) >= 1)
        assertEquals("广播是发给所有运行中的池的", 1, a.max)
        assertEquals(1, b.max)
    }

    @Test
    fun cancellingAQueuedRequestLeaksNoPermit() = runBlocking {
        val gate = AiConcurrency(1)
        val t = Tracker()
        val first = Held(gate, t)
        val queued = Held(gate, t)
        first.launchIn(this)
        val queuedJob = queued.launchIn(this)
        assertFalse("上限 1：第二个在排队", queued.isIn)

        queuedJob.cancel()
        first.finish()
        assertEquals("排队的被取消：许可没有漏给一个已死的协程", 1, t.started.get())

        val next = Held(gate, t)
        next.launchIn(this)
        assertTrue("新请求能立刻拿到许可", next.isIn)
        next.finish()
        assertEquals(0, gate.active)
    }

    @Test
    fun activeTotalCountsEveryPool() = runBlocking {
        val before = AiConcurrency.activeTotal.value
        val t = Tracker()
        val a = AiConcurrency(1)
        val b = AiConcurrency(1)
        val held = listOf(Held(a, t), Held(a, t), Held(b, t))
        held.take(2).forEach { it.launchIn(this) } // a 池 1 路在途 + 1 路排队
        held[2].launchIn(this)
        assertEquals("两个池各 1 路：合计 2", before + 2, AiConcurrency.activeTotal.value)
        held.forEach { it.finish() }
        assertEquals("全部收尾后归零", before, AiConcurrency.activeTotal.value)
    }

    @Test
    fun runWorkersAddsWorkersWhenLimitIsRaisedMidRun() = runBlocking {
        // 8 份活、起步上限 2：先只有 2 个工人在干；调到 4 自动补 2 个人去领没领的活
        val gate = AiConcurrency(2)
        val taken = AtomicInteger(0)
        val working = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
        val finished = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
        val peakWorkers = AtomicInteger(0)
        val releases = List(8) { CompletableDeferred<Unit>() }
        val done = withTimeoutOrNull(20_000) {
            coroutineScope {
                // 工人跑在真实调度器上（与线上一致），断言前等条件成立，不靠猜执行顺序
                launch(Dispatchers.Default) {
                    gate.runWorkers(8, remaining = { taken.get() < 8 }) {
                        while (true) {
                            val i = taken.getAndIncrement()
                            if (i >= 8) return@runWorkers
                            working += i
                            peakWorkers.updateAndGet { m -> maxOf(m, working.size) }
                            try {
                                releases[i].await()
                            } finally {
                                working -= i
                                finished += i
                            }
                        }
                    }
                }
                awaitUntil("起步 2 个工人") { working.size >= 2 }
                assertEquals("上限没调之前不会多领", 2, working.size)
                gate.resize(4)
                awaitUntil("上限调到 4：自动补 2 个工人去领活") { working.size >= 4 }
                gate.resize(10)
                awaitUntil("再调到 10") { working.size >= 8 }
                assertEquals("活只剩 8 份，不会超出活数", 8, taken.get())
                releases.forEach { it.complete(Unit) }
            }
            "finished"
        }
        assertEquals("全部工人退场后 runWorkers 必须返回，监听上限的协程不能拖住它", "finished", done)
        assertEquals("8 份活都被干完且各干一次", setOf(0, 1, 2, 3, 4, 5, 6, 7), finished.toSet())
        assertEquals("同时干活的工人峰值 = 曾达到的上限与活数取小", 8, peakWorkers.get())
    }

    @Test
    fun runWorkersReturnsEvenIfEveryWorkerExitsBeforeSuspending() = runBlocking {
        // 回归：工人可能在第一个挂起点之前就全部退场（例如起步时已是暂停态）。
        // 监听上限的协程必须看得见「已全部退场」并立刻收摊，否则整个任务永远卡住不返回
        val paused = AiPauseController().apply { requestPause() }
        val pausedGate = AiConcurrency(2, pause = paused)
        val ran = AtomicInteger(0)
        val done = withTimeoutOrNull(5_000) {
            pausedGate.runWorkers(50) {
                while (!pausedGate.isStopping) {
                    ran.incrementAndGet()
                    return@runWorkers
                }
            }
            "finished"
        }
        assertEquals("finished", done)
        assertEquals("已暂停：一份活都没领", 0, ran.get())

        // 活被同步领完也是同理：之后再把上限调大不会凭空补人
        val gate = AiConcurrency(2)
        val cursor = AtomicInteger(0)
        val taken = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
        val done2 = withTimeoutOrNull(5_000) {
            gate.runWorkers(3, remaining = { cursor.get() < 3 }) {
                while (true) {
                    val i = cursor.getAndIncrement()
                    if (i >= 3) return@runWorkers
                    taken += i
                }
            }
            gate.resize(6)
            "finished"
        }
        assertEquals("finished", done2)
        assertEquals("3 份活各被领一次，调大上限后没有凭空多领", setOf(0, 1, 2), taken)
    }

    @Test
    fun runWorkersWithNoTasksLaunchesNothing() = runBlocking {
        val gate = AiConcurrency(3)
        val ran = AtomicInteger(0)
        val done = withTimeoutOrNull(5_000) {
            gate.runWorkers(0) { ran.incrementAndGet() }
            "finished"
        }
        assertEquals("finished", done)
        assertEquals(0, ran.get())
    }
    @Test
    fun aRequestNeverWaitsForeverWhenASlotFreesUpMeanwhile() = runBlocking {
        // 回归（2026-12-13 把已有用例卡死的那个交错）：两个请求同时抢空位，输家正要重试时
        // 赢家已经把空位还了回来——池子状态绕一圈回到原样。等待条件若写成「状态变了再看」，
        // 输家就会以为没变化而永远等下去（其实空位已经有了）。这里让 8 个请求从同一起跑线
        // 同时抢 2 个空位、临界区短到立即归还，把这种交错放大几百遍
        val gate = AiConcurrency(2)
        val done = withTimeoutOrNull(30_000) {
            repeat(400) {
                val go = CompletableDeferred<Unit>()
                coroutineScope {
                    repeat(8) {
                        async(Dispatchers.Default) {
                            go.await()
                            gate.withSlot { Unit }
                        }
                    }
                    go.complete(Unit)
                }
            }
            "finished"
        }
        assertEquals("有请求在有空位的情况下永久等待（漏唤醒）", "finished", done)
        assertEquals(0, gate.active)
    }
}
