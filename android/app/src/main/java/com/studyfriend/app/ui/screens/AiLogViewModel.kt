package com.studyfriend.app.ui.screens

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.AiBudgets
import com.studyfriend.app.data.ai.AiConcurrency
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * AI 日志页的「请求节奏」调参（2026-12-12 由设置页迁入）。
 *
 * 为什么单独一个 VM 而不复用 SettingsViewModel：设置页 VM 的 init 顺带读 WebDAV 配置、
 * 刷新 TTS 模型状态、装载模型摘要——那些和「看日志、调节奏」无关。日志页是随时点开
 * 瞄一眼的一级页，不该背着设置页的全套 IO。
 *
 * 「最大并发」**改动即时生效**（2026-12-13 老板诉求）：正在跑的任务立刻按新上限走——
 * 调大马上多开，调小则等在途的请求跑完再减，不掐正在输出的请求。
 * 三个合批大小只影响**之后新启动**的任务：正在跑的任务按启动时排好的批计划走完
 * （批计划决定了断点续跑时怎么对缓存，中途改批会把已完成的对不上）。
 */
class AiLogViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = SettingsRepository((app as StudyApp).database, (app as StudyApp).secretStore)

    /** 可并发的批量任务在途请求上限，1 = 全串联 */
    var aiConcurrency by mutableStateOf(AiConcurrency.DEFAULT)
        private set

    /** 一次讲解请求打包几个单元，1 = 逐单元（旧行为） */
    var noteBatch by mutableStateOf(AiBudgets.NOTE_BATCH_DEFAULT)
        private set

    /** 全书分析时一次粗读合批几章，1 = 逐章（旧行为） */
    var roughBatch by mutableStateOf(AiBudgets.ROUGH_BATCH_DEFAULT)
        private set

    /** 全书分析时一次总结合批几章，1 = 逐章（旧行为） */
    var summaryBatch by mutableStateOf(AiBudgets.SUMMARY_BATCH_DEFAULT)
        private set

    init {
        reload()
    }

    /**
     * 重新从库里读请求节奏旋钮。每次进入「AI」页都调一次：备份恢复会整套换掉设置，
     * 而这个 VM 可能还活着（一级 tab 的 entry 会被保存），不刷新就会显示旧数字。
     */
    fun reload() {
        viewModelScope.launch {
            aiConcurrency = repo.aiMaxConcurrency()
            roughBatch = repo.aiRoughBatch()
            noteBatch = repo.aiNoteBatch()
            summaryBatch = repo.aiSummaryBatch()
        }
    }

    fun changeAiConcurrency(n: Int) {
        val clamped = n.coerceIn(AiConcurrency.MIN, AiConcurrency.MAX)
        if (clamped == aiConcurrency) return
        aiConcurrency = clamped
        // 先广播：正在跑的任务这一刻就按新上限走，不用等落库
        AiConcurrency.resizeAll(clamped)
        viewModelScope.launch {
            try {
                repo.saveAiMaxConcurrency(clamped)
                // 落库后补播一次：覆盖「广播之后、落库之前」刚起步、从库里读到旧值的任务
                AiConcurrency.resizeAll(clamped)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 存不进去就退回库里的真实值：界面显示的和正在跑的任务保持一致
                val real = runCatching { repo.aiMaxConcurrency() }.getOrDefault(clamped)
                aiConcurrency = real
                AiConcurrency.resizeAll(real)
            }
        }
    }

    fun changeRoughBatch(n: Int) = changeBatch(
        AiBudgets.ROUGH_BATCH_MIN, AiBudgets.ROUGH_BATCH_MAX, n,
        get = { roughBatch }, set = { roughBatch = it },
        read = { repo.aiRoughBatch() }, save = { repo.saveAiRoughBatch(it) },
    )

    fun changeNoteBatch(n: Int) = changeBatch(
        AiBudgets.NOTE_BATCH_MIN, AiBudgets.NOTE_BATCH_MAX, n,
        get = { noteBatch }, set = { noteBatch = it },
        read = { repo.aiNoteBatch() }, save = { repo.saveAiNoteBatch(it) },
    )

    fun changeSummaryBatch(n: Int) = changeBatch(
        AiBudgets.SUMMARY_BATCH_MIN, AiBudgets.SUMMARY_BATCH_MAX, n,
        get = { summaryBatch }, set = { summaryBatch = it },
        read = { repo.aiSummaryBatch() }, save = { repo.saveAiSummaryBatch(it) },
    )

    /** 合批大小三项共用：先改界面再落库；存不进去就回读库里的真实值，别留一个没存上的数 */
    private fun changeBatch(
        min: Int,
        max: Int,
        n: Int,
        get: () -> Int,
        set: (Int) -> Unit,
        read: suspend () -> Int,
        save: suspend (Int) -> Unit,
    ) {
        val clamped = n.coerceIn(min, max)
        if (clamped == get()) return
        set(clamped)
        viewModelScope.launch {
            try {
                save(clamped)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                set(runCatching { read() }.getOrDefault(clamped))
            }
        }
    }
}
