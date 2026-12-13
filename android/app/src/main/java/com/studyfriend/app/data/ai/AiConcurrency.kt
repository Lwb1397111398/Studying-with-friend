package com.studyfriend.app.data.ai

import com.studyfriend.app.data.DiagLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * AI 调用并发闸（2026-12-11 老板诉求「最大并发可以调」）：一个共享许可池，
 * 谁拿到许可谁发请求，在途 AI 调用最多 [max] 个。
 *
 * 为什么不是每个 Planner 各自限流：全书分析是「章级并行 × 章内单元级并行」两层结构，
 * 两层各限 N 会变成 N×N 在途。所以全书/一章到底在开跑时只建**一个**实例，往下传给
 * 粗读/讲解/总结三个 Planner 共用——不论哪一层发起调用，总量都不超 N。
 *
 * 语义边界（哪些能并发、哪些只能串行，都在调用侧决定）：
 * - 可并发：讲解单元（互不依赖，各自独立落库/独立断点）、粗读块（段落集合互不重叠）、
 *   章与章（各章的粗读→讲解→总结自成闭环，只有收尾的全书总览依赖所有章）。
 * - 只能串行：一章内「粗读 → 讲解 → 总结」（讲解要用粗读标注、总结要用讲解卡）、
 *   全书总览（要用全部章的产物）。这些顺序不因并发数改变。
 *
 * 许可只在「一次 AI 请求」期间持有：重试退避（plannerBackoff）在许可外等，
 * 一次失败不会把别处的许可一起拖住。
 *
 * **上限可运行中调整（2026-12-13 老板诉求「改了立刻生效」）**：[resize] 改的是许可池
 * 的容量而不是换一个池——
 * - 调大：排队等许可的请求立刻多放行几路；工人池（[launchWorkers]）同步补人去领还没
 *   领的活；
 * - 调小：**不掐在途**。在途请求照常跑完落库，期间不放新请求进来，等在途数降回
 *   「上限 − 1」以下才恢复补位（5 → 4：第 1 路结束时在途 4 路已满、不放；第 2 路结束
 *   时在途 3 路、放 1 路，此后稳定 4 路）。
 * 设置页改值经 [resizeAll] 广播给本进程内所有还活着的池；新建的池按库里的最新值起步。
 *
 * 熔断（2026-12-11）：同一个池也是同一个 [breaker] 的作用范围——高并发下只要判定
 * 渠道限流/额度耗尽，整批任务（不分章、不分单元）立刻停发。熔断器在这里而不是在
 * 各 Planner 里，正是为了让「十章并行」共用同一份判定。
 */
class AiConcurrency(
    max: Int,
    val breaker: AiChannelBreaker = AiChannelBreaker(),
    val pause: AiPauseController? = null,
) {

    /** 许可池快照：limit = 在途上限，active = 此刻持有许可的请求数（调小后可短暂大于 limit） */
    private data class Pool(val limit: Int, val active: Int)

    private val pool = MutableStateFlow(Pool(max.coerceIn(MIN, MAX), 0))

    private val _limit = MutableStateFlow(max.coerceIn(MIN, MAX))

    /** 当前在途上限；运行中被设置页改动时会变化，工人池靠它决定要不要补人 */
    val limit: StateFlow<Int> = _limit.asStateFlow()

    /** 此刻的在途上限（[limit] 的快照，调用点按老写法读整数） */
    val max: Int get() = _limit.value

    /** 此刻持有许可、正在途的请求数 */
    val active: Int get() = pool.value.active

    init {
        LIVE_POOLS += WeakReference(this)
    }

    /** 熔断或用户暂停均表示应立刻停止领新任务/补跑 */
    val isStopping: Boolean
        get() = breaker.isBlocked || pause?.isPaused == true

    /**
     * 在许可内执行一次 AI 调用；拿到许可前挂起排队，取消安全（不会漏还许可）。
     * - 已暂停 / 已熔断：连队都不排，直接抛（不取消已经在途的兄弟协程）
     * - 排队期间被暂停 / 熔断：拿到许可后立刻放出，不白打这一次请求
     * - 失败上报给共享熔断器：[AiPausedException] 不走 AiException 分支，不误触发熔断
     */
    suspend fun <T> withSlot(block: suspend () -> T): T {
        pause?.throwIfPaused()
        breaker.throwIfBlocked()
        acquire()
        try {
            pause?.throwIfPaused()
            breaker.throwIfBlocked()
            pause?.enterInFlight()
            try {
                val result = block()
                breaker.onSuccess()
                return result
            } finally {
                pause?.exitInFlight()
            }
        } catch (e: AiException) {
            breaker.report(e)
            throw e
        } finally {
            release()
        }
    }

    /**
     * 调整在途上限（收敛到 [MIN]..[MAX]），对已经在途的请求没有任何影响。
     * 先改许可池（放行排队者）再发布新上限（工人池据此补人）。
     */
    fun resize(newLimit: Int) {
        val clamped = newLimit.coerceIn(MIN, MAX)
        if (_limit.value == clamped) return
        pool.update { it.copy(limit = clamped) }
        _limit.value = clamped
    }

    /**
     * 领一个许可：池里还有空位就直接占，否则挂起等到**有空位**（有人还许可 / 上限被调大）
     * 再抢一次。等待期间不持有任何东西，被取消也不会漏还许可。
     *
     * 等待条件必须是「有空位」，不能是「状态变了」：两个请求同时抢空位时，输家正要重试，
     * 赢家可能已经把空位还了回来——池子状态绕一圈回到原样。按「状态变了」等，输家会
     * 以为没变化而永远等下去（2026-12-13 实测把讲解任务整个卡死，见
     * `aRequestNeverWaitsForeverWhenASlotFreesUpMeanwhile`）。
     */
    private suspend fun acquire() {
        while (true) {
            val s = pool.value
            if (s.active < s.limit && pool.compareAndSet(s, s.copy(active = s.active + 1))) {
                ACTIVE_TOTAL.value = TOTAL_IN_FLIGHT.incrementAndGet()
                return
            }
            pool.first { it.active < it.limit }
        }
    }

    private fun release() {
        pool.update { it.copy(active = (it.active - 1).coerceAtLeast(0)) }
        ACTIVE_TOTAL.value = TOTAL_IN_FLIGHT.decrementAndGet().coerceAtLeast(0)
    }

    /**
     * 弹性工人池：起 `min(上限, 活的总数)` 个工人共享一个游标（[worker] 里自己领活、
     * 自己判断熔断/暂停/中断后退出）。**上限在运行中被调大、且还有活没领完时自动补人**，
     * 调到多少补到多少——否则许可池再宽，原来那几个工人也只能跑出起步时的路数。
     *
     * 调小不裁人：多出来的工人会在 [withSlot] 门口排队，在途数自然被许可池压到新上限。
     *
     * 本函数挂起到所有工人退场为止（内部自带 [kotlinx.coroutines.coroutineScope]，
     * 任一工人抛出未接住的异常时整体取消并上抛，与调用方原先自己写 coroutineScope 一致）。
     * 全部工人退场后监听上限的协程自行结束，不会拖住本函数返回。
     *
     * @param taskCount 活的总数（决定最多起几个工人）
     * @param remaining 还有没有没领的活（返回 false 时不再补人）
     * @param worker 一个工人的循环体；`return@runWorkers` 即该工人退场
     */
    suspend fun runWorkers(
        taskCount: Int,
        remaining: () -> Boolean = { true },
        worker: suspend CoroutineScope.() -> Unit,
    ) {
        if (taskCount <= 0) return
        coroutineScope {
            val live = AtomicInteger(0)
            val allExited = MutableStateFlow(false)
            fun spawn() {
                live.incrementAndGet()
                launch {
                    try {
                        worker()
                    } finally {
                        if (live.decrementAndGet() == 0) allExited.value = true
                    }
                }
            }
            fun desired() = minOf(max, taskCount)
            repeat(desired()) { spawn() }
            // 不丢首帧：工人可能在第一个挂起点之前就全部退场（例如起步时已暂停），
            // 那时 allExited 已经是 true，靠首帧才能让监听协程立刻收摊、不拖住本函数
            launch {
                combine(limit, allExited) { _, exited -> exited }
                    .takeWhile { !it }
                    .collect {
                        val need = desired() - live.get()
                        if (need > 0 && remaining()) repeat(need) { spawn() }
                    }
            }
        }
    }

    companion object {
        private const val TAG = "AiConc"

        /** 1 = 全串联（等价于旧行为）；上限 10：再多服务商侧基本必撞限流，收益趋零 */
        const val MIN = 1
        const val MAX = 10

        /** 默认 3 路：比旧版讲解固定 2 路略快，又不至于让免费额度一分钟内打爆 */
        const val DEFAULT = 3

        private val TOTAL_IN_FLIGHT = AtomicInteger(0)
        private val ACTIVE_TOTAL = MutableStateFlow(0)

        /**
         * 本进程内**所有**池合计、此刻正持有许可的请求数。给 AI 页用：并发调小后
         * 在途数会短暂高于新上限，这个数能让老板看到「还有几路在收尾、什么时候降下来」。
         */
        val activeTotal: StateFlow<Int> = ACTIVE_TOTAL.asStateFlow()

        /** 本进程内还活着的池（弱引用：任务跑完池被丢弃后随 GC 自然出表，不需要谁记得注销） */
        private val LIVE_POOLS = CopyOnWriteArrayList<WeakReference<AiConcurrency>>()

        /**
         * 把新上限广播给本进程内所有还活着的池。设置页每次改「最大并发」都调一次；
         * 返回实际被改到的池数（顺手清掉已被回收的表项）。
         */
        fun resizeAll(newLimit: Int): Int {
            val clamped = newLimit.coerceIn(MIN, MAX)
            var changed = 0
            var alive = 0
            val dead = mutableListOf<WeakReference<AiConcurrency>>()
            for (ref in LIVE_POOLS) {
                val gate = ref.get()
                if (gate == null) {
                    dead += ref
                    continue
                }
                alive++
                if (gate.max != clamped) {
                    gate.resize(clamped)
                    changed++
                }
            }
            if (dead.isNotEmpty()) LIVE_POOLS.removeAll(dead)
            if (changed > 0) {
                DiagLog.i(TAG, "AI 最大并发调整为 $clamped 路：$changed 个运行中的任务池已即时生效（存活池 $alive 个）")
            }
            return changed
        }
    }
}
