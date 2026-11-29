package com.studyfriend.app.ui

import com.studyfriend.app.ui.screens.FingerTraceGate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 指读闸门：划线锁定拦截 / 点按放行 / 双指放行 / 粘性与复位（2026-11-29 组合版） */
class FingerTraceGateTest {

    private fun gate(slop: Float = 24f) = FingerTraceGate(slop)

    @Test
    fun tapBelowSlopNeverBlocks() {
        // 点按：位移始终低于阈值，全程放行（点按分区翻页照常）
        val g = gate()
        assertFalse(g.shouldBlock(0f))
        assertFalse(g.shouldBlock(10f))
        assertFalse(g.shouldBlock(24f)) // 恰好等于阈值不算划（严格大于才锁定）
        assertFalse(g.locked)
    }

    @Test
    fun holdStillNeverBlocks() {
        // 长按取词：按住不动（位移恒 0），全程放行，划词不受影响
        val g = gate()
        repeat(5) { assertFalse(g.shouldBlock(0f)) }
    }

    @Test
    fun traceCrossingSlopLocks() {
        // 划线：累计位移超阈值即锁定拦截，之后一直拦截
        val g = gate()
        assertFalse(g.shouldBlock(5f))   // 起步未超阈值，放行（不影响点按判定）
        assertTrue(g.shouldBlock(30f))   // 超过 24f，锁定
        assertTrue(g.shouldBlock(35f))
        assertTrue(g.locked)
    }

    @Test
    fun accumulatedTotalJudgesTraceNotLastDelta() {
        // 划到行尾停住抬起：末段位移为 0，但累计位移早已超阈值 → 判「划」不判「点」
        val g = gate()
        g.shouldBlock(6f)
        g.shouldBlock(8f)   // 累计逻辑由调用方累加，这里直接喂累计值
        assertTrue(g.shouldBlock(80f))
        assertTrue(g.shouldBlock(0f)) // 已锁定：即使停住仍拦截
    }

    @Test
    fun secondPointerBeforeLockPassesWholeGesture() {
        // 双指滚动：第二根手指在锁定前落下 → 本手势全程放行（粘性，中途抬一根不卡顿）
        val g = gate()
        g.noteSecondPointerDown()
        assertFalse(g.shouldBlock(3f))
        assertFalse(g.shouldBlock(100f)) // 双指拖远了也放行（交给 LazyColumn 滚动）
        assertFalse(g.locked)
    }

    @Test
    fun secondPointerAfterLockStaysBlocked() {
        // 单指划到一半补手指：已锁定仍拦截（双指滚动应以两指起手）
        val g = gate()
        assertTrue(g.shouldBlock(40f))
        g.noteSecondPointerDown()
        assertTrue(g.shouldBlock(50f))
        assertTrue(g.locked)
    }

    @Test
    fun resetClearsBothFlags() {
        val g = gate()
        g.noteSecondPointerDown()
        g.shouldBlock(40f)
        g.reset()
        assertFalse(g.multiTouch)
        assertFalse(g.locked)
        // 复位后重新按新手势判定
        assertFalse(g.shouldBlock(3f))
        assertTrue(g.shouldBlock(30f))
    }

    @Test
    fun secondPointerNoteIgnoredOnceLocked() {
        // 先划线锁定、后 noteSecondPointerDown：不得改判为双指
        val g = gate()
        assertTrue(g.shouldBlock(40f))
        g.noteSecondPointerDown()
        assertFalse(g.multiTouch) // note 被忽略，仍是拦截态
        assertTrue(g.shouldBlock(50f))
    }
}
