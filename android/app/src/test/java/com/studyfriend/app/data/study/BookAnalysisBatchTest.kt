package com.studyfriend.app.data.study

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.AiPauseController
import com.studyfriend.app.data.ai.ChatRequest
import com.studyfriend.app.data.ai.FakeSecretStore
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.StudyDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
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
 * 默认四阶段跨章合批全书分析 + 自动读书队列 + 优雅暂停断点续跑 端到端测试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BookAnalysisBatchTest {

    private fun db(): StudyDatabase = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        StudyDatabase::class.java,
    ).allowMainThreadQueries().build()

    private class BatchFakeText : ChatTextFn {
        var roughCalls = 0
        var noteCalls = 0
        var summaryCalls = 0
        var overviewCalls = 0
        val noteUserPayloads = mutableListOf<String>()
        var onRoughEnter: (suspend () -> Unit)? = null

        override suspend fun invoke(req: ChatRequest, onDelta: (String) -> Unit): String {
            return when (req.source) {
                "粗读" -> {
                    roughCalls++
                    onRoughEnter?.invoke()
                    val chapters = Json.parseToJsonElement(req.messages.last().content)
                        .jsonObject["chapters"]!!.jsonArray
                    chapters.indices.joinToString("\n") { i ->
                        """<章节 id="$i">{"gist":"第${i + 1}章梗概","key_terms":[{"term":"术语$i","plain":"解释"}],"paragraphs":[{"id":0,"action":"explain","why":"重要"},{"id":1,"action":"explain","why":"重点"}]}</章节>"""
                    }
                }
                "段落讲解" -> {
                    noteCalls++
                    val user = req.messages.last().content
                    noteUserPayloads += user
                    val sys = req.messages.first().content
                    if (!sys.contains("本次一次性发给你多个讲解单元")) {
                        "<标题>讲解</标题><讲解>单卡讲解〔p0〕</讲解><要点>- 要点</要点>"
                    } else {
                        val root = Json.parseToJsonElement(user).jsonObject
                        val count = root["chapters"]?.jsonArray?.sumOf {
                            it.jsonObject["units"]!!.jsonArray.size
                        } ?: root["units"]!!.jsonArray.size
                        (0 until count).joinToString("\n") { i ->
                            "<单元 id=\"$i\"><标题>讲解$i</标题><讲解>跨章讲解〔p0〕</讲解><要点>- 要点</要点></单元>"
                        }
                    }
                }
                "章末总结" -> {
                    summaryCalls++
                    val chapters = Json.parseToJsonElement(req.messages.last().content)
                        .jsonObject["chapters"]!!.jsonArray
                    chapters.indices.joinToString("\n") { i ->
                        "<章节 id=\"$i\">\n<总结>第${i + 1}章总结</总结>\n<导图>章$i\n\t节</导图>\n<记忆思路>记忆</记忆思路>\n<串联>串联</串联>\n<自测>" +
                            QuizCodec.encode(listOf(QuizQuestion("RECALL", "问", "答", "析"))) +
                            "</自测>\n</章节>"
                    }
                }
                "全书总览" -> {
                    overviewCalls++
                    "<总览>全书总览</总览><导图>书\n\t章</导图><主线>主线</主线>"
                }
                else -> throw IllegalStateException("意外 source: ${req.source}")
            }
        }
    }

    private suspend fun seedBook(db: StudyDatabase, title: String, bodyCount: Int = 3): Long {
        val bookId = db.bookDao().insert(
            BookEntity(
                title = title, author = "作者", sourceType = "TXT", filePath = "/tmp/$title.txt",
                status = "READY", totalChapters = bodyCount, overviewJson = null, createdAt = 1L, updatedAt = 1L,
            ),
        )
        val chIds = db.chapterDao().insertAll(
            (0 until bodyCount).map { i ->
                ChapterEntity(bookId = bookId, idx = i, title = "第${i + 1}章", readState = "NOT_READ", gist = null, keyTermsJson = null)
            },
        )
        for (cid in chIds) {
            db.paragraphDao().insertAll(
                (0..1).map { p ->
                    ParagraphEntity(chapterId = cid, idx = p, text = "${title}章${cid}段${p}" + "甲".repeat(30), role = "BODY")
                },
            )
        }
        return bookId
    }

    @Test
    fun defaultBatches_packCrossChapterRoughNoteSummaryAndOverview() = runBlocking {
        val db = db()
        val settings = SettingsRepository(db, FakeSecretStore()).apply {
            seedMainProfile("https://api.test/v1", "test-model", 0.3, "sk-test")
            saveAiMaxConcurrency(1)
        }
        val bookId = seedBook(db, "债法总论", bodyCount = 3)
        val fakeText = BatchFakeText()
        val fakeJson = object : ChatJsonFn {
            override suspend fun <T> invoke(req: ChatRequest, deserializer: DeserializationStrategy<T>, onDelta: (String) -> Unit): T =
                throw IllegalStateException("3 章应全部合批")
        }
        val runner = BookAnalysisRunner(
            db, ApplicationProvider.getApplicationContext(), settings,
            fakeJson, fakeText, CoroutineScope(Dispatchers.Default),
        )

        runner.start(bookId)
        val done = withTimeout(30_000) {
            runner.state.first { it is BookAnalysisState.Succeeded }
        } as BookAnalysisState.Succeeded

        assertTrue(done.message.contains("3 章"))
        // 3 章 × 2 单元，默认配置：粗读4/批=1次、讲解5/批(6单元跨章拼成5+1)=2次、总结4/批=1次、总览=1次 → 共 5 次！
        assertEquals(1, fakeText.roughCalls)
        assertEquals(2, fakeText.noteCalls)
        assertEquals(1, fakeText.summaryCalls)
        assertEquals(1, fakeText.overviewCalls)

        // 第一批讲解应跨多章打包为 {"chapters":[...]} 共 5 个单元
        val batch0 = Json.parseToJsonElement(fakeText.noteUserPayloads[0]).jsonObject
        assertTrue("跨章拼批应包含 chapters 分组", batch0.containsKey("chapters"))
        assertEquals(3, batch0["chapters"]!!.jsonArray.size)
        assertEquals(5, batch0["chapters"]!!.jsonArray.sumOf { it.jsonObject["units"]!!.jsonArray.size })

        // 所有数据（6 张讲解卡、3 份总结、全书总览）正确落回各自章节与书籍
        val chapters = db.chapterDao().byBook(bookId)
        for (c in chapters) {
            assertEquals(2, db.paraNoteDao().byChapterOnce(c.id).size)
            assertNotNull(db.chapterAssetDao().byChapter(c.id))
        }
        assertNotNull(OverviewCodec.decode(db.bookDao().get(bookId)!!.overviewJson))
        db.close()
    }

    @Test
    fun startQueue_processesMultipleBooksAndSkipsAnalyzedBook() = runBlocking {
        val db = db()
        val settings = SettingsRepository(db, FakeSecretStore()).apply {
            seedMainProfile("https://api.test/v1", "test-model", 0.3, "sk-test")
            saveAiMaxConcurrency(1)
        }
        val b1 = seedBook(db, "民法第一本", bodyCount = 2)
        val b2 = seedBook(db, "民法第二本", bodyCount = 2)
        val b3 = seedBook(db, "民法已分析完", bodyCount = 2)
        val noJson = object : ChatJsonFn {
            override suspend fun <T> invoke(req: ChatRequest, deserializer: DeserializationStrategy<T>, onDelta: (String) -> Unit): T =
                throw IllegalStateException("不应走单章 json")
        }
        // 预先跑完 b3，确保其四层资产全齐
        BookAnalysisRunner(
            db, ApplicationProvider.getApplicationContext(), settings,
            noJson, BatchFakeText(), CoroutineScope(Dispatchers.Default),
        ).also { pre ->
            pre.start(b3)
            withTimeout(30_000) { pre.state.first { it is BookAnalysisState.Succeeded } }
        }

        val fakeText = BatchFakeText()
        val runner = BookAnalysisRunner(
            db, ApplicationProvider.getApplicationContext(), settings,
            noJson, fakeText, CoroutineScope(Dispatchers.Default),
        )

        runner.startQueue(listOf(b1, b2, b3))
        val done = withTimeout(30_000) {
            runner.state.first { it is BookAnalysisState.Succeeded }
        } as BookAnalysisState.Succeeded

        assertTrue(done.message.contains("共完成 3 本书"))
        assertEquals(2, fakeText.roughCalls)
        assertEquals(2, fakeText.noteCalls)
        assertEquals(2, fakeText.summaryCalls)
        assertEquals(2, fakeText.overviewCalls)
        assertNotNull(OverviewCodec.decode(db.bookDao().get(b3)!!.overviewJson))
        assertNotNull(OverviewCodec.decode(db.bookDao().get(b1)!!.overviewJson))
        assertNotNull(OverviewCodec.decode(db.bookDao().get(b2)!!.overviewJson))
        db.close()
    }

    @Test
    fun gracefulPause_drainsInFlightAndResumesFromCheckpoint() = runBlocking {
        val db = db()
        val settings = SettingsRepository(db, FakeSecretStore()).apply {
            seedMainProfile("https://api.test/v1", "test-model", 0.3, "sk-test")
            saveAiMaxConcurrency(1)
        }
        val bookId = seedBook(db, "刑法总论", bodyCount = 2)
        val pause = AiPauseController()
        val roughEntered = CompletableDeferred<Unit>()
        val roughRelease = CompletableDeferred<Unit>()
        val fakeText = BatchFakeText().apply {
            onRoughEnter = {
                roughEntered.complete(Unit)
                roughRelease.await()
            }
        }
        val runner = BookAnalysisRunner(
            db, ApplicationProvider.getApplicationContext(), settings,
            object : ChatJsonFn {
                override suspend fun <T> invoke(req: ChatRequest, deserializer: DeserializationStrategy<T>, onDelta: (String) -> Unit): T =
                    throw IllegalStateException("不应走单章 json")
            },
            fakeText,
            CoroutineScope(Dispatchers.Default),
            pauseController = pause,
        )

        runner.start(bookId)
        roughEntered.await()
        // 粗读正在流式传输时点暂停：不得打断粗读，必须让粗读完成并落库，但讲解/总结/总览不许发
        pause.requestPause()
        roughRelease.complete(Unit)

        val pausedState = withTimeout(30_000) {
            runner.state.first { it is BookAnalysisState.Interrupted }
        } as BookAnalysisState.Interrupted
        assertTrue(pausedState.paused)
        assertEquals(1, fakeText.roughCalls)
        assertEquals("暂停后讲解/总结/总览均不得发新请求", 0, fakeText.noteCalls + fakeText.summaryCalls + fakeText.overviewCalls)
        assertTrue("在途粗读成果必须落库", db.chapterDao().byBook(bookId).all { it.gist != null })
        assertNotNull("应已登记可续跑任务", pause.resumableTask.value)

        // 点击继续：粗读 0 重复调用，直接补完后续 3 阶段！
        fakeText.onRoughEnter = null
        assertTrue(runner.resumeLast())
        withTimeout(30_000) {
            runner.state.first { it is BookAnalysisState.Succeeded }
        }
        assertEquals("粗读已落库，继续后不得重打", 1, fakeText.roughCalls)
        assertEquals(1, fakeText.noteCalls)
        assertEquals(1, fakeText.summaryCalls)
        assertEquals(1, fakeText.overviewCalls)
        db.close()
    }
}
