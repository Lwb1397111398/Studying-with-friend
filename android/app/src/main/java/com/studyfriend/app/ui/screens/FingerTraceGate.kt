package com.studyfriend.app.ui.screens

/**
 * 指读模式手势闸门（2026-11-29 组合版，纯逻辑可单测）。
 *
 * 判定一段触摸手势该「拦截」还是「放行」：
 * - 拦截 = 消费事件（屏幕纹丝不动，手指沿行划线随便划）；
 * - 放行 = 不消费（点按落进既有翻页分区、双指划动交给 LazyColumn 滚动）。
 *
 * 规则（均粘性到本手势结束，reset 后才清）：
 * - 单指累计位移超过阈值 → 锁定拦截：划线中后段即使停在行尾抬起也绝不误翻页；
 * - 第二根手指在锁定前落下 → 判为双指手势全程放行（双指滚动中途抬一根不卡顿）；
 * - 第二根手指在锁定后才落下 → 仍拦截（单指划到一半补手指不改判，双指滚动应以两指起手）；
 * - 位移始终低于阈值（=点按/长按不动）→ 全程放行，点按翻页与划词照常。
 *
 * 阈值生产侧传 `viewConfiguration.touchSlop * 3`（约 24~30dp：划线起步必超，
 * 点按必不超；与系统 touchSlop 同源，随设备密度自适应）。
 */
internal class FingerTraceGate(private val slopPx: Float) {
    /** 本手势已锁定拦截（单指位移超阈值后置 true，粘性到 reset） */
    var locked: Boolean = false
        private set

    /** 本手势已判为双指（放行，粘性到 reset） */
    var multiTouch: Boolean = false
        private set

    /** 每段手势开始时调用（全部指针抬起后） */
    fun reset() {
        locked = false
        multiTouch = false
    }

    /** 检测到本手势出现第二根按下的手指时调用（锁定后调用不生效） */
    fun noteSecondPointerDown() {
        if (!locked) multiTouch = true
    }

    /**
     * 喂入「主指针自按下起的累计位移(px)」，返回 true=本手势应拦截（消费事件）。
     * 位移用累计值而非单帧增量：划到行尾停住抬起时总位移早已超阈值，判「划」不判「点」。
     */
    fun shouldBlock(totalMovePx: Float): Boolean {
        if (multiTouch) return false
        if (!locked && totalMovePx > slopPx) locked = true
        return locked
    }
}
