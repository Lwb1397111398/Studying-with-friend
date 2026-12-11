package com.studyfriend.app.data.ai

import kotlinx.coroutines.sync.Semaphore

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
 */
class AiConcurrency(val max: Int) {

    private val permits = Semaphore(max.coerceIn(MIN, MAX))

    /** 在许可内执行一次 AI 调用；拿到许可前挂起排队，取消安全（不会漏还许可） */
    suspend fun <T> withSlot(block: suspend () -> T): T {
        permits.acquire()
        try {
            return block()
        } finally {
            permits.release()
        }
    }

    companion object {
        /** 1 = 全串联（等价于旧行为）；上限 10：再多服务商侧基本必撞限流，收益趋零 */
        const val MIN = 1
        const val MAX = 10

        /** 默认 3 路：比旧版讲解固定 2 路略快，又不至于让免费额度一分钟内打爆 */
        const val DEFAULT = 3
    }
}
