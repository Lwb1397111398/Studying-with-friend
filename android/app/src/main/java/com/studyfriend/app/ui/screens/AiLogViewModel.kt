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
 * 两个旋钮都只影响**之后新发起**的请求：已经在跑的批次照旧按启动时的节奏走。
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
        viewModelScope.launch { aiConcurrency = repo.aiMaxConcurrency() }
        viewModelScope.launch { roughBatch = repo.aiRoughBatch() }
        viewModelScope.launch { noteBatch = repo.aiNoteBatch() }
        viewModelScope.launch { summaryBatch = repo.aiSummaryBatch() }
    }

    fun changeAiConcurrency(n: Int) {
        val clamped = n.coerceIn(AiConcurrency.MIN, AiConcurrency.MAX)
        if (clamped == aiConcurrency) return
        aiConcurrency = clamped
        viewModelScope.launch {
            try {
                repo.saveAiMaxConcurrency(clamped)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 保存失败静默：重进页面回读真实值，不打断看日志
            }
        }
    }

    fun changeRoughBatch(n: Int) {
        val clamped = n.coerceIn(AiBudgets.ROUGH_BATCH_MIN, AiBudgets.ROUGH_BATCH_MAX)
        if (clamped == roughBatch) return
        roughBatch = clamped
        viewModelScope.launch {
            try {
                repo.saveAiRoughBatch(clamped)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 同上
            }
        }
    }

    fun changeNoteBatch(n: Int) {
        val clamped = n.coerceIn(AiBudgets.NOTE_BATCH_MIN, AiBudgets.NOTE_BATCH_MAX)
        if (clamped == noteBatch) return
        noteBatch = clamped
        viewModelScope.launch {
            try {
                repo.saveAiNoteBatch(clamped)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 同上
            }
        }
    }

    fun changeSummaryBatch(n: Int) {
        val clamped = n.coerceIn(AiBudgets.SUMMARY_BATCH_MIN, AiBudgets.SUMMARY_BATCH_MAX)
        if (clamped == summaryBatch) return
        summaryBatch = clamped
        viewModelScope.launch {
            try {
                repo.saveAiSummaryBatch(clamped)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 同上
            }
        }
    }
}
