package com.studyfriend.app.data.study

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.ChatRequest
import com.studyfriend.app.data.ai.FakeSecretStore
import com.studyfriend.app.data.ai.PromptLoader
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.ParaMemoEntity
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.StudyDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 第 3 期提示词纠偏与多学科路由测试 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PromptAndPlannerCalibrationTest {

    private val dbExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun ctx(): Context = ApplicationProvider.getApplicationContext()

    private fun db(): StudyDatabase = Room.inMemoryDatabaseBuilder(ctx(), StudyDatabase::class.java)
        .setQueryExecutor(dbExecutor)
        .setTransactionExecutor(dbExecutor)
        .allowMainThreadQueries()
        .build()

    @Test
    fun promptAssets_explainContradictionFixed_andSubjectRoutingWorks() {
        val c = ctx()
        val lawNote = PromptLoader.load(c, "explain_note", DbValues.SUBJECT_LAW)
        assertFalse("explain_note.txt 不得再包含自相矛盾的'不要重复解释它们'", lawNote.contains("不要重复解释它们"))
        assertTrue(lawNote.contains("terms 表里已有的也不例外"))

        val humNote = PromptLoader.load(c, "explain_note", DbValues.SUBJECT_HUMANITIES)
        val stemNote = PromptLoader.load(c, "explain_note", DbValues.SUBJECT_STEM)
        assertNotEquals(lawNote, humNote)
        assertNotEquals(lawNote, stemNote)
        assertTrue(humNote.contains("社科"))
        assertTrue(stemNote.contains("理工"))

        // 未分学科变体的 prompt（如 quiz_judge）应平滑回退默认文本不抛异常
        val quizStem = PromptLoader.load(c, "quiz_judge", DbValues.SUBJECT_STEM)
        assertTrue(quizStem.contains("JSON"))

        val sumLaw = PromptLoader.load(c, "summary_pack", DbValues.SUBJECT_LAW)
        assertTrue(sumLaw.contains("prev_chapters"))
    }

    @Test
    fun notePlanner_memoChangeOnlyInvalidatesTargetUnit_notWholeChapter() = runBlocking {
        val d = db()
        try {
            val settings = SettingsRepository(d, FakeSecretStore())
            settings.seedMainProfile("https://api.example.com/v1", "m-test", 0.3, "sk-test")
            // 本用例验证"批注只失效目标单元"，断言按逐单元口径（2 单元 = 2 次调用）：
            // 2026-12-12 批次化默认 3 后必须显式锁 1，批路径另有 NotePlannerBatchTest
            settings.saveAiNoteBatch(1)

            val bId = d.bookDao().insert(
                BookEntity(
                    title = "线性代数", author = "作者", sourceType = "TXT", filePath = "",
                    status = "READY", totalChapters = 1, overviewJson = null,
                    createdAt = 100L, updatedAt = 100L, subject = DbValues.SUBJECT_STEM,
                ),
            )
            val chId = d.chapterDao().insertAll(
                listOf(ChapterEntity(bookId = bId, idx = 0, title = "向量空间", readState = "NOT_READ", gist = "基底", keyTermsJson = null)),
            )[0]
            val pIds = d.paragraphDao().insertAll(
                listOf(
                    ParagraphEntity(chapterId = chId, idx = 0, text = "线性无关的定义。", role = DbValues.ROLE_BODY, aiAction = DbValues.ACT_EXPLAIN),
                    ParagraphEntity(chapterId = chId, idx = 1, text = "基的维数定理。", role = DbValues.ROLE_BODY, aiAction = DbValues.ACT_EXPLAIN),
                ),
            )

            val callCount = java.util.concurrent.atomic.AtomicInteger(0)
            val seenSystems = java.util.Collections.synchronizedList(mutableListOf<String>())
            val planner = NotePlanner(
                db = d,
                context = ctx(),
                settings = settings,
                chatTextFn = object : ChatTextFn {
                    override suspend fun invoke(req: ChatRequest, onDelta: (String) -> Unit): String {
                        val n = callCount.incrementAndGet()
                        seenSystems += req.messages.first().content
                        return """
                        <标题>〔第${n}段〕测试</标题>
                        <讲解>讲解正文第 $n 次生成。</讲解>
                        <要点>- 要点</要点>
                        """.trimIndent()
                    }
                },
            )

            // 首次生成两段均生成
            val out1 = planner.run(chId)
            assertEquals(2, callCount.get())
            assertEquals(2, out1.generated)
            assertTrue("应路由 STEM 提示词", synchronized(seenSystems) { seenSystems.all { it.contains("理工") } })

            // 只在第二段加一条批注 -> 再跑非强制生成，只应重算第二段，第一段命中缓存跳过！
            callCount.set(0)
            d.paraMemoDao().insert(
                ParaMemoEntity(
                    bookId = bId, chapterId = chId, paraId = pIds[1], paraIdx = 1,
                    quote = "维数定理", text = "不懂为何唯一", createdAt = 500L, kind = ParaMemoEntity.KIND_DOUBT,
                ),
            )
            val out2 = planner.run(chId)
            assertEquals("只应重算含批注的第 2 单元，不得雪崩第 1 单元", 1, callCount.get())
            assertEquals(1, out2.generated)
        } finally {
            d.close()
        }
    }

    @Test
    fun summaryPlanner_feedsPrevChaptersGistAndRoutesSubjectPrompt() = runBlocking {
        val d = db()
        try {
            val settings = SettingsRepository(d, FakeSecretStore())
            settings.seedMainProfile("https://api.example.com/v1", "m-test", 0.3, "sk-test")

            val bId = d.bookDao().insert(
                BookEntity(
                    title = "经济学原理", author = "作者", sourceType = "TXT", filePath = "",
                    status = "READY", totalChapters = 2, overviewJson = null,
                    createdAt = 100L, updatedAt = 100L, subject = DbValues.SUBJECT_HUMANITIES,
                ),
            )
            val chIds = d.chapterDao().insertAll(
                listOf(
                    ChapterEntity(bookId = bId, idx = 0, title = "第一章 稀缺性", readState = "DONE", gist = "资源有限需要权衡", keyTermsJson = null, level = 1),
                    ChapterEntity(bookId = bId, idx = 1, title = "第二章 供需法则", readState = "NOT_READ", gist = "价格由供需决定", keyTermsJson = null, level = 1),
                ),
            )
            d.paragraphDao().insertAll(
                listOf(ParagraphEntity(chapterId = chIds[1], idx = 0, text = "需求曲线向右下方倾斜。", role = DbValues.ROLE_BODY, aiAction = DbValues.ACT_EXPLAIN)),
            )

            var capturedSystem = ""
            var capturedUser = ""
            val planner = SummaryPlanner(
                db = d,
                context = ctx(),
                settings = settings,
                chatTextFn = object : ChatTextFn {
                    override suspend fun invoke(req: ChatRequest, onDelta: (String) -> Unit): String {
                        capturedSystem = req.messages[0].content
                        capturedUser = req.messages[1].content
                        return """
                        <总结>本章讲供需平衡〔p0〕。</总结>
                        <导图>第二章 供需法则
                        	需求定理
                        	供给曲线</导图>
                        <记忆思路>价高少买、价高多卖。</记忆思路>
                        <串联>从稀缺引出选择，再落地价格机制。</串联>
                        <自测>[{"type":"RECALL","q":"需求与价格方向如何？","a":"反向","explain":"价格越高需求量越小"}]</自测>
                        """.trimIndent()
                    }
                },
            )

            planner.run(chIds[1])
            assertTrue("应加载社科提示词", capturedSystem.contains("社科"))
            assertTrue("应注入前序第一章梗概", capturedUser.contains("prev_chapters"))
            assertTrue(capturedUser.contains("第一章 稀缺性"))
            assertTrue(capturedUser.contains("资源有限需要权衡"))
        } finally {
            d.close()
        }
    }
}
