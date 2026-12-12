package com.studyfriend.app.data.bg

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.ChatRequest
import com.studyfriend.app.data.ai.FakeSecretStore
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.StudyDatabase
import com.studyfriend.app.data.study.BookAnalysisRunner
import com.studyfriend.app.data.study.BookAnalysisState
import com.studyfriend.app.data.study.ChapterAnalysisRunner
import com.studyfriend.app.data.study.ChapterAnalysisState
import com.studyfriend.app.data.study.ChatJsonFn
import com.studyfriend.app.data.study.ChatTextFn
import com.studyfriend.app.data.study.KeyTerm
import com.studyfriend.app.data.study.PlanEntry
import com.studyfriend.app.data.study.QuizCodec
import com.studyfriend.app.data.study.QuizQuestion
import com.studyfriend.app.data.study.RoughReadPlan
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.DeserializationStrategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 第 4 期长任务后台保活状态机单测：
 * 节流刷新 / 多任务接力 / 单任务与全部取消 / 完成提醒 / 5.5 小时与系统 onServiceTimeout 降级 /
 * 与 BookAnalysisRunner、ChapterAnalysisRunner 联调收口。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LongTaskCoordinatorTest {

    private class RecordingDriver : ForegroundServiceDriver {
        val updates = mutableListOf<LongTaskSnapshot>()
        val completions = mutableListOf<LongTaskCompletion>()
        var stopCount = 0

        override fun startOrUpdate(snapshot: LongTaskSnapshot) {
            updates += snapshot
        }

        override fun postCompletion(completion: LongTaskCompletion) {
            completions += completion
        }

        override fun stopForeground() {
            stopCount++
        }
    }

    @Test
    fun registerAndThrottle_limitsBurstUpdatesButForwardsStageChangesAndEnd() {
        var now = 1_000L
        val driver = RecordingDriver()
        val coord = LongTaskCoordinator(driver, clock = { now }, notifyThrottleMs = 500L)

        coord.registerOrUpdate(LongTaskKind.OCR_IMPORT, "扫描书识别", "第 1/10 页", 1, 10) {}
        assertEquals(1, driver.updates.size)

        // 200ms 内高频刷页被节流合并
        now += 200L
        coord.registerOrUpdate(LongTaskKind.OCR_IMPORT, "扫描书识别", "第 2/10 页", 2, 10) {}
        assertEquals(1, driver.updates.size)
        assertEquals("第 2/10 页", coord.activeSnapshot.value?.detail)

        // 超过节流窗立刻刷新
        now += 400L
        coord.registerOrUpdate(LongTaskKind.OCR_IMPORT, "扫描书识别", "第 5/10 页", 5, 10) {}
        assertEquals(2, driver.updates.size)

        // 满进度立刻刷新不受节流拦
        now += 50L
        coord.registerOrUpdate(LongTaskKind.OCR_IMPORT, "扫描书识别", "第 10/10 页", 10, 10) {}
        assertEquals(3, driver.updates.size)

        coord.complete(LongTaskKind.OCR_IMPORT, "识别完成", "共 10 页", isError = false, notifyCompletion = true)
        assertNull(coord.activeSnapshot.value)
        assertEquals(1, driver.stopCount)
        assertEquals(1, driver.completions.size)
        assertFalse(driver.completions[0].isError)
    }

    @Test
    fun concurrentTasks_handOffForegroundAndCancelIndependently() {
        var now = 10_000L
        val driver = RecordingDriver()
        val coord = LongTaskCoordinator(driver, clock = { now }, notifyThrottleMs = 0L)
        var ocrCancelled = 0
        var bookCancelled = 0

        coord.registerOrUpdate(LongTaskKind.OCR_IMPORT, "OCR", "第 3/10 页", 3, 10) { ocrCancelled++ }
        coord.registerOrUpdate(LongTaskKind.BOOK_ANALYSIS, "全书分析", "第 1/5 章", 1, 5) { bookCancelled++ }

        assertEquals(setOf(LongTaskKind.OCR_IMPORT, LongTaskKind.BOOK_ANALYSIS), coord.activeKinds())
        assertEquals(1, driver.updates.last().extraActiveCount)
        assertEquals(0, driver.stopCount)

        // 完成其中一个：不撤前台服务，通知栏接力展示剩余任务
        coord.complete(LongTaskKind.OCR_IMPORT, "OCR 完成", "已就绪", notifyCompletion = true)
        assertEquals(0, driver.stopCount)
        assertEquals(LongTaskKind.BOOK_ANALYSIS, coord.activeSnapshot.value?.kind)
        assertEquals(0, coord.activeSnapshot.value?.extraActiveCount)

        // 取消剩余任务：触发 onCancel 并撤除前台服务
        coord.cancel(LongTaskKind.BOOK_ANALYSIS)
        assertEquals(1, bookCancelled)
        assertEquals(0, ocrCancelled)
        assertEquals(1, driver.stopCount)
        assertTrue(coord.activeKinds().isEmpty())
    }

    @Test
    fun onServiceTimeout_cancelsAllTasksIdempotentlyAndPostsPauseNotice() {
        var now = 20_000L
        val driver = RecordingDriver()
        val coord = LongTaskCoordinator(driver, clock = { now }, notifyThrottleMs = 0L)
        var cancelA = 0
        var cancelB = 0

        coord.registerOrUpdate(LongTaskKind.OCR_IMPORT, "OCR", "第 20 页", 20, 100) { cancelA++ }
        coord.registerOrUpdate(LongTaskKind.CHAPTER_ANALYSIS, "一章到底", "讲解", 1, 3) { cancelB++ }

        coord.onServiceTimeout(fgsType = 1, reason = "已达系统 dataSync 时限")
        assertTrue(coord.timedOut.value)
        assertEquals(1, cancelA)
        assertEquals(1, cancelB)
        assertEquals(1, driver.stopCount)
        assertEquals(1, driver.completions.size)
        assertTrue(driver.completions[0].isError)
        assertTrue(driver.completions[0].message.contains("断点续跑"))
        assertNull(coord.activeSnapshot.value)

        // 重复回调幂等：不再重复取消或发通知
        coord.onServiceTimeout(fgsType = 1)
        assertEquals(1, cancelA)
        assertEquals(1, driver.completions.size)
    }

    @Test
    fun proactiveMaxDurationGuard_triggersSafeTimeoutBeforeAndroidSixHourHardKill() {
        var now = 1_000_000L
        val driver = RecordingDriver()
        val coord = LongTaskCoordinator(
            driver,
            clock = { now },
            notifyThrottleMs = 0L,
            maxSessionMs = 1_000L,
        )
        var cancelled = 0

        coord.registerOrUpdate(LongTaskKind.BOOK_ANALYSIS, "全书分析", "第 1 章", 0, 10) { cancelled++ }
        assertEquals(0, cancelled)

        now += 1_000L
        coord.registerOrUpdate(LongTaskKind.BOOK_ANALYSIS, "全书分析", "第 2 章", 1, 10) { cancelled++ }

        assertTrue(coord.timedOut.value)
        assertEquals(1, cancelled)
        assertEquals(1, driver.completions.size)
        assertTrue(driver.completions[0].message.contains("5.5 小时"))
    }

    @Test
    fun bookAndChapterAnalysisRunners_wireCoordinatorLifecycleAndTimeoutCancel() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            StudyDatabase::class.java,
        ).allowMainThreadQueries().build()
        try {
            val settings = SettingsRepository(db, FakeSecretStore()).apply {
                seedMainProfile("https://api.test/v1", "m1", 0.3, "sk-test")
                // 2026-12-12 批次化：本用例按逐单元口径断言（N 单元 = N 次讲解调用），显式锁 1；
                // 批路径自身由 NotePlannerBatchTest 覆盖
                saveAiNoteBatch(1)
            }
            val bookId = db.bookDao().insert(
                BookEntity(
                    title = "合同法讲义", author = "作者", sourceType = "TXT", filePath = "/tmp/a.txt",
                    status = "READY", totalChapters = 1, overviewJson = null, createdAt = 1L, updatedAt = 1L,
                ),
            )
            val chId = db.chapterDao().insertAll(
                listOf(ChapterEntity(bookId = bookId, idx = 0, title = "第一章 导论", readState = "NOT_READ", gist = null, keyTermsJson = null)),
            ).first()
            db.paragraphDao().insertAll(
                listOf(
                    ParagraphEntity(chapterId = chId, idx = 0, text = "合同法讲义第一章正文第一段内容，阐释私法自治与法律行为基本要件。", role = "BODY"),
                    ParagraphEntity(chapterId = chId, idx = 1, text = "正文第二段具体说明要约与承诺的构成要件以及意思表示生效的时间界定。", role = "BODY"),
                ),
            )

            val json = object : ChatJsonFn {
                @Suppress("UNCHECKED_CAST")
                override suspend fun <T> invoke(
                    req: ChatRequest,
                    deserializer: DeserializationStrategy<T>,
                    onDelta: (String) -> Unit,
                ): T = RoughReadPlan(
                    gist = "梗概",
                    keyTerms = listOf(KeyTerm("要约", "缔约意思表示")),
                    paragraphs = listOf(PlanEntry(0, "explain"), PlanEntry(1, "explain")),
                ) as T
            }
            val text = object : ChatTextFn {
                override suspend fun invoke(req: ChatRequest, onDelta: (String) -> Unit): String = when (req.source) {
                    "段落讲解" -> "<标题>讲解</标题><讲解>解析〔p0〕</讲解><要点>- 重点</要点>"
                    "章末总结" -> "<总结>总结</总结><导图>章\n\t节</导图><记忆思路>记忆</记忆思路><串联>串联</串联><自测>" +
                        QuizCodec.encode(listOf(QuizQuestion("RECALL", "问", "答", "析"))) + "</自测>"
                    "全书总览" -> "<总览>总览</总览><导图>书\n\t章</导图><主线>主线</主线>"
                    else -> ""
                }
            }

            val driver = RecordingDriver()
            val coord = LongTaskCoordinator(driver, notifyThrottleMs = 0L)
            val bookRunner = BookAnalysisRunner(
                db, ApplicationProvider.getApplicationContext(), settings,
                json, text, CoroutineScope(Dispatchers.Default), longTaskCoordinator = coord,
            )
            bookRunner.start(bookId)
            val done = withTimeout(15_000) { bookRunner.state.first { it is BookAnalysisState.Succeeded } }
            assertNotNull(done)
            assertTrue(coord.activeKinds().isEmpty())
            assertTrue(driver.stopCount >= 1)
            assertTrue(driver.completions.any { it.kind == LongTaskKind.BOOK_ANALYSIS && !it.isError })

            // 再验证 ChapterAnalysisRunner
            val chRunner = ChapterAnalysisRunner(
                db, ApplicationProvider.getApplicationContext(), settings,
                json, text, CoroutineScope(Dispatchers.Default), longTaskCoordinator = coord,
            )
            chRunner.start(chId)
            val chDone = withTimeout(15_000) { chRunner.state.first { it is ChapterAnalysisState.Succeeded } }
            assertNotNull(chDone)
            assertTrue(coord.activeKinds().isEmpty())
            assertTrue(driver.completions.any { it.kind == LongTaskKind.CHAPTER_ANALYSIS && !it.isError })
        } finally {
            db.close()
        }
    }
}
