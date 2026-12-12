package com.studyfriend.app.data.study

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.AiException
import com.studyfriend.app.data.ai.ChatRequest
import com.studyfriend.app.data.ai.FakeSecretStore
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.StudyDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 一章到底（2026-11-29 老板诉求「粗读讲解总合一个按钮」）：真 Room 内存库 + 双假 chat，
 * 锁定——单章「粗读→讲解→总结」串行落库、全部完成后重跑零调用、粗读中断结构化透出、
 * 无 Key keyIssue、空章尽力而为 Succeeded。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChapterAnalysisRunnerTest {

    private fun db(): StudyDatabase = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        StudyDatabase::class.java,
    ).allowMainThreadQueries().build()

    /** 粗读假 chat：块调用返回全 explain 计划；归并/其他目标视为意外 */
    private class FakeJson : ChatJsonFn {
        var blockCalls = 0
        var mergeCalls = 0
        /** 非空=下次块调用抛此异常（401 直断不重试用） */
        var failWith: AiException? = null

        @Suppress("UNCHECKED_CAST")
        override suspend fun <T> invoke(
            req: ChatRequest,
            deserializer: DeserializationStrategy<T>,
            onDelta: (String) -> Unit,
        ): T = when (deserializer) {
            RoughReadPlan.serializer() -> {
                blockCalls++
                failWith?.let { throw it }
                fullPlan() as T
            }
            else -> throw IllegalStateException("未预期的反序列化目标：$deserializer")
        }

        private fun fullPlan() = RoughReadPlan(
            gist = "章梗概",
            keyTerms = listOf(KeyTerm("要点", "通俗解释")),
            paragraphs = listOf(
                PlanEntry(id = 0, action = "explain"),
                PlanEntry(id = 1, action = "explain"),
            ),
        )
    }

    /** 讲解/总结假 chat：按 ChatRequest.source 分流。计数用原子——单元 2 路并发会真同时调用 */
    private class FakeText : ChatTextFn {
        private val notes = java.util.concurrent.atomic.AtomicInteger(0)
        private val summaries = java.util.concurrent.atomic.AtomicInteger(0)
        val noteCalls: Int get() = notes.get()
        val summaryCalls: Int get() = summaries.get()

        override suspend fun invoke(req: ChatRequest, onDelta: (String) -> Unit): String = when (req.source) {
            "段落讲解" -> {
                notes.incrementAndGet()
                val one = buildString {
                    append("<标题>讲解</标题>\n")
                    append("<讲解>大白话讲解〔p0〕</讲解>\n")
                    append("<要点>\n- 要点一\n</要点>\n")
                }
                // 批次化（2026-12-12）：system 带批说明时按输入 units 数量回同样多个 <单元>
                if (!req.messages.first().content.contains("本次一次性发给你多个讲解单元")) {
                    one
                } else {
                    val n = Json.parseToJsonElement(req.messages.last().content)
                        .jsonObject["units"]!!.jsonArray.size
                    buildString {
                        for (i in 0 until n) append("<单元 id=\"$i\">\n").append(one).append("</单元>\n")
                    }
                }
            }
            "章末总结" -> {
                summaries.incrementAndGet()
                buildString {
                    append("<总结>\n本章讲了两个要点。\n</总结>\n")
                    append("<导图>\n本章\n\t要点一\n\t要点二</导图>\n")
                    append("<记忆思路>\n先记要点一，再记要点二。\n</记忆思路>\n")
                    append("<串联>\n两个要点从概念推出规则。\n</串联>\n")
                    append("<自测>\n").append(
                        QuizCodec.encode(listOf(QuizQuestion("RECALL", "本章讲什么？", "两个要点", "按导图记"))),
                    ).append("\n</自测>")
                }
            }
            else -> throw IllegalStateException("未预期的 source：${req.source}")
        }
    }

    private suspend fun settingsWithKey(db: StudyDatabase, batch: Int = 1): SettingsRepository =
        SettingsRepository(db, FakeSecretStore()).apply {
            seedMainProfile("https://api.test/v1", "test-model", 0.3, "sk-test")
            // 2026-12-12 批次化：本类用例默认按逐单元口径断言（N 单元 = N 次讲解调用），显式锁 1；
            // 批路径的默认设置端到端由 runChapter_defaultBatchSizePacksUnits 覆盖
            saveAiNoteBatch(batch)
        }

    /** 建书 + 单正文章；withBody=false 时章无段落（空章尽力而为例） */
    private suspend fun seedBook(db: StudyDatabase, withBody: Boolean = true): Pair<Long, Long> {
        val bookId = db.bookDao().insert(
            BookEntity(
                title = "测试书", author = "佚名", sourceType = "TXT", filePath = "/tmp/t.txt",
                status = "READY", totalChapters = 0, overviewJson = null, createdAt = 1L, updatedAt = 1L,
            ),
        )
        val ids = db.chapterDao().insertAll(
            listOf(
                ChapterEntity(bookId = bookId, idx = 0, title = "第一章 总论", readState = "NOT_READ", gist = null, keyTermsJson = null),
            ),
        )
        if (withBody) {
            db.paragraphDao().insertAll(
                (0..1).map { p -> ParagraphEntity(chapterId = ids[0], idx = p, text = "正文$p " + "甲".repeat(30), role = "BODY") },
            )
        }
        return bookId to ids[0]
    }

    private fun runner(db: StudyDatabase, json: FakeJson, text: FakeText, settings: SettingsRepository) =
        ChapterAnalysisRunner(
            db = db,
            context = ApplicationProvider.getApplicationContext(),
            settings = settings,
            chatJsonFn = json,
            chatTextFn = text,
            scope = CoroutineScope(Dispatchers.Default),
        )

    // ---------- 1. 主路径：三件套串行落库，阶段进度覆盖粗读/讲解/总结 ----------

    @Test
    fun runChapter_runsAllThreeStepsAndPersists() = runBlocking {
        val db = db()
        val json = FakeJson()
        val text = FakeText()
        val r = runner(db, json, text, settingsWithKey(db))
        val (_, chapterId) = seedBook(db)
        val phases = mutableListOf<String>()
        val collector = launch {
            r.state.collect { if (it is ChapterAnalysisState.Running) phases.add(it.phase) }
        }
        r.start(chapterId)
        val done = withTimeout(30_000) {
            r.state.first { it is ChapterAnalysisState.Succeeded }
        } as ChapterAnalysisState.Succeeded
        collector.cancel()
        // 单块直用无归并；2 个讲解单元各 1 次；总结 1 次
        assertEquals(1, json.blockCalls)
        assertEquals(0, json.mergeCalls)
        assertEquals(2, text.noteCalls)
        assertEquals(1, text.summaryCalls)
        assertTrue("阶段序列缺三件套之一：$phases", phases.containsAll(listOf("粗读", "讲解", "总结")))
        assertTrue(done.message.contains("已全部完成"))
        // 三件产物落库
        val chapter = db.chapterDao().byBook(1L).first()
        assertEquals("章梗概", chapter.gist)
        assertEquals(2, db.paraNoteDao().byChapterOnce(chapterId).size)
        val asset = db.chapterAssetDao().byChapter(chapterId)
        assertNotNull(asset)
        assertTrue(SummaryPlanner.hasCurrentSummary(asset))
    }

    // ---------- 1b. 默认批大小（2026-12-12 请求合并）：2 个单元一次发完 ----------

    @Test
    fun runChapter_defaultBatchSizePacksUnitsIntoOneRequest() = runBlocking {
        val db = db()
        val json = FakeJson()
        val text = FakeText()
        // 不动批大小（设置页默认 3）：验证真机默认配置下端到端可用，且讲解只发 1 次
        val r = runner(db, json, text, settingsWithKey(db, batch = com.studyfriend.app.data.ai.AiBudgets.NOTE_BATCH_DEFAULT))
        val (_, chapterId) = seedBook(db)

        r.start(chapterId)
        val done = withTimeout(30_000) {
            r.state.first { it is ChapterAnalysisState.Succeeded }
        } as ChapterAnalysisState.Succeeded

        assertTrue("默认批大小下三件套仍要全部完成：${done.message}", done.message.contains("已全部完成"))
        assertEquals("2 个讲解单元默认批 3 → 一次请求", 1, text.noteCalls)
        assertEquals(1, text.summaryCalls)
        assertEquals(2, db.paraNoteDao().byChapterOnce(chapterId).size)
    }

    // ---------- 2. 全部完成后再点：缓存全命中零调用 ----------

    @Test
    fun runChapter_repeatAfterComplete_zeroCalls(): Unit = runBlocking {
        val db = db()
        val json = FakeJson()
        val text = FakeText()
        val r = runner(db, json, text, settingsWithKey(db))
        val (_, chapterId) = seedBook(db)
        r.start(chapterId)
        withTimeout(30_000) { r.state.first { it is ChapterAnalysisState.Succeeded } }
        val blockBefore = json.blockCalls
        val textBefore = text.noteCalls + text.summaryCalls
        // 重跑：先等状态离开 Succeeded（排队/运行态），再等新 Succeeded
        r.start(chapterId)
        withTimeout(30_000) { r.state.first { it !is ChapterAnalysisState.Succeeded } }
        val done = withTimeout(30_000) {
            r.state.first { it is ChapterAnalysisState.Succeeded }
        } as ChapterAnalysisState.Succeeded
        assertEquals(blockBefore, json.blockCalls)
        assertEquals(textBefore, text.noteCalls + text.summaryCalls)
        assertTrue(done.message.contains("已全部完成"))
    }

    // ---------- 3. 粗读中断：结构化 Interrupted（keyIssue 与普通错误分流由骨架保证） ----------

    @Test
    fun runChapter_roughInterrupted_reportsInterrupted(): Unit = runBlocking {
        val db = db()
        val json = FakeJson()
        val text = FakeText()
        val r = runner(db, json, text, settingsWithKey(db))
        val (_, chapterId) = seedBook(db)
        json.failWith = AiException("API Key 无效或无权限", httpCode = 401)
        r.start(chapterId)
        val stopped = withTimeout(30_000) {
            r.state.first { it is ChapterAnalysisState.Interrupted }
        } as ChapterAnalysisState.Interrupted
        assertTrue(stopped.message.contains("粗读中断"))
        assertEquals(stopped.chapterId, chapterId)
        // 讲解/总结不应被触发
        assertEquals(0, text.noteCalls)
        assertEquals(0, text.summaryCalls)
    }

    // ---------- 4. 无 Key：结构化失败（keyIssue=true 引导去设置） ----------

    @Test
    fun runChapter_missingKey_failsWithKeyIssue() = runBlocking {
        val db = db()
        val json = FakeJson()
        val text = FakeText()
        // 未 seed 档案 → resolveLlm 返回 null → MissingKeyException
        val r = runner(db, json, text, SettingsRepository(db, FakeSecretStore()))
        val (_, chapterId) = seedBook(db)
        r.start(chapterId)
        val failed = withTimeout(30_000) {
            r.state.first { it is ChapterAnalysisState.Failed }
        } as ChapterAnalysisState.Failed
        assertTrue(failed.keyIssue)
        assertEquals(0, json.blockCalls)
    }

    // ---------- 5. 空章尽力而为：粗读/总结 PlannerException 吞掉记说明，终态 Succeeded ----------

    @Test
    fun runChapter_emptyChapter_bestEffortSucceeds() = runBlocking {
        val db = db()
        val json = FakeJson()
        val text = FakeText()
        val r = runner(db, json, text, settingsWithKey(db))
        val (_, chapterId) = seedBook(db, withBody = false)
        r.start(chapterId)
        val done = withTimeout(30_000) {
            r.state.first { it is ChapterAnalysisState.Succeeded }
        } as ChapterAnalysisState.Succeeded
        // 粗读对 0 段章抛 PlannerException、总结对无标注章抛「请先完成粗读」——都被吞进说明
        assertTrue(done.message.contains("已尽力完成"))
        assertTrue(done.message.contains("粗读未完成"))
        assertEquals(0, json.blockCalls)
        assertEquals(0, text.noteCalls)
        assertEquals(0, text.summaryCalls)
    }
}
