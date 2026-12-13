package com.studyfriend.app.data.study

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.AiConcurrency
import com.studyfriend.app.data.ai.AiPauseController
import com.studyfriend.app.data.ai.ChatRequest
import com.studyfriend.app.data.ai.FakeSecretStore
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.StudyDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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
 * 章末总结跨章合批单测：
 * 切批双上限（章数 + ≤10 万字符防爆上下文）、`<章节 id>` 五标签解析、多章合并落库+FSRS 种子、缺章补跑、暂停不补跑。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SummaryBatchTest {

    private fun db(): StudyDatabase = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        StudyDatabase::class.java,
    ).allowMainThreadQueries().build()

    private fun validSummaryBlock(title: String): String = buildString {
        append("<总结>\n${title}核心总结〔p0〕。\n</总结>\n")
        append("<导图>\n$title\n\t核心概念\n</导图>\n")
        append("<记忆思路>\n先抓主干。\n</记忆思路>\n")
        append("<串联>\n承前启后的一条线。\n</串联>\n")
        append("<自测>\n").append(
            QuizCodec.encode(listOf(QuizQuestion("RECALL", "${title}考什么？", "核心规则", "按导图记"))),
        ).append("\n</自测>")
    }

    @Test
    fun batchSummaryChapters_respectsCountAndCharsLimit() {
        fun prep(id: Long, jsonLen: Int) = SummaryPlanner.PreparedSummary(
            chapter = ChapterEntity(id = id, bookId = 1L, idx = id.toInt(), title = "章$id", readState = "NOT_READ", gist = "g", keyTermsJson = null),
            pack = SummaryUserPack("{" + "x".repeat(jsonLen) + "}", setOf(0)),
            hasLearner = false,
            bookSubject = DbValues.SUBJECT_LAW,
        )
        val batches = batchSummaryChapters(
            items = listOf(prep(1, 30_000), prep(2, 30_000), prep(3, 50_000), prep(4, 10_000)),
            maxChapters = 4,
            maxChars = 95_000,
        )
        assertEquals("第1+2=6万放一批，加第3=11万超9.5万切开，第3+4=6万放第二批", listOf(2, 2), batches.map { it.size })
    }

    @Test
    fun parser_fullPartialInvalidAndUnclosedTail() {
        val raw = buildString {
            append("<章节 id=\"0\">\n").append(validSummaryBlock("第一章")).append("\n</章节>\n")
            // id=1 缺少自测，整章无效
            append("<章节 id=\"1\">\n<总结>残包</总结>\n</章节>\n")
            // 幻觉 id=8 丢弃
            append("<章节 id=\"8\">\n").append(validSummaryBlock("幻觉")).append("\n</章节>\n")
            // id=2 末尾未闭合但五标签全
            append("<章节 id=\"2\">\n").append(validSummaryBlock("第三章"))
        }
        val parsed = SummaryBatchParser.parse(raw, setOf(0, 1, 2))
        assertEquals(setOf(0, 2), parsed.keys)
        assertTrue(parsed[0]!!.summaryMd.contains("第一章"))
        assertTrue(parsed[2]!!.summaryMd.contains("第三章"))
    }

    private suspend fun seedChapters(db: StudyDatabase, count: Int = 3): Pair<SettingsRepository, List<ChapterEntity>> {
        val settings = SettingsRepository(db, FakeSecretStore()).apply {
            seedMainProfile("https://api.test/v1", "test-model", 0.3, "sk-test")
            saveAiSummaryBatch(4)
            saveAiMaxConcurrency(1)
        }
        val bookId = db.bookDao().insert(
            BookEntity(
                title = "物权法", author = "作者", sourceType = "TXT", filePath = "/tmp/b.txt",
                status = "READY", totalChapters = count, overviewJson = null, createdAt = 1L, updatedAt = 1L,
            ),
        )
        val ids = db.chapterDao().insertAll(
            (0 until count).map { i ->
                ChapterEntity(bookId = bookId, idx = i, title = "第${i + 1}章", readState = "READING", gist = "第${i + 1}章梗概", keyTermsJson = null)
            },
        )
        for (cid in ids) {
            db.paragraphDao().insertAll(
                listOf(
                    ParagraphEntity(chapterId = cid, idx = 0, text = "核心条文正文", role = "BODY", aiAction = "EXPLAIN"),
                ),
            )
        }
        return settings to db.chapterDao().byBook(bookId)
    }

    @Test
    fun planner_batchesThreeChaptersAndPersistsAssetsAndSeeds() = runBlocking {
        val db = db()
        val (settings, chapters) = seedChapters(db, count = 3)
        var calls = 0
        var capturedUser = ""
        val planner = SummaryBatchPlanner(
            db = db,
            context = ApplicationProvider.getApplicationContext(),
            settings = settings,
            chatTextFn = object : ChatTextFn {
                override suspend fun invoke(req: ChatRequest, onDelta: (String) -> Unit): String {
                    calls++
                    capturedUser = req.messages.last().content
                    return (0..2).joinToString("\n") { i ->
                        "<章节 id=\"$i\">\n${validSummaryBlock("第${i + 1}章")}\n</章节>"
                    }
                }
            },
        )

        val out = planner.runBook(1L, chapters)
        assertNull(out.interruptedReason)
        assertFalse(out.paused)
        assertEquals(3, out.doneChapters)
        assertEquals("3 章合并 1 次请求完成总结", 1, calls)

        val userObj = Json.parseToJsonElement(capturedUser).jsonObject
        assertEquals(3, userObj["chapters"]!!.jsonArray.size)
        for (c in chapters) {
            val asset = db.chapterAssetDao().byChapter(c.id)
            assertNotNull(asset)
            assertTrue(SummaryPlanner.hasCurrentSummary(asset))
            assertNotNull(db.reviewItemDao().activeChapterItem(c.id))
        }
        db.close()
    }

    @Test
    fun planner_backfillsOnlyMissingChapter() = runBlocking {
        val db = db()
        val (settings, chapters) = seedChapters(db, count = 3)
        var batchCalls = 0
        var singleCalls = 0
        val planner = SummaryBatchPlanner(
            db = db,
            context = ApplicationProvider.getApplicationContext(),
            settings = settings,
            chatTextFn = object : ChatTextFn {
                override suspend fun invoke(req: ChatRequest, onDelta: (String) -> Unit): String {
                    return if (req.messages.first().content.contains("一次性发给你同一本书连续几章")) {
                        batchCalls++
                        "<章节 id=\"0\">\n${validSummaryBlock("第1章")}\n</章节>\n" +
                            "<章节 id=\"2\">\n${validSummaryBlock("第3章")}\n</章节>"
                    } else {
                        singleCalls++
                        validSummaryBlock("补跑第2章")
                    }
                }
            },
        )

        val out = planner.runBook(1L, chapters)
        assertEquals(1, batchCalls)
        assertEquals("缺的第 2 章走单章补跑", 1, singleCalls)
        assertEquals(3, out.doneChapters)
        assertTrue(db.chapterAssetDao().byChapter(chapters[1].id)!!.summaryMd.contains("补跑第2章"))
        db.close()
    }

    @Test
    fun planner_pauseKeepsParsedAndSkipsBackfill() = runBlocking {
        val db = db()
        val (settings, chapters) = seedChapters(db, count = 3)
        val pause = AiPauseController()
        val gate = AiConcurrency(1, pause = pause)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var singleCalls = 0

        val planner = SummaryBatchPlanner(
            db = db,
            context = ApplicationProvider.getApplicationContext(),
            settings = settings,
            chatTextFn = object : ChatTextFn {
                override suspend fun invoke(req: ChatRequest, onDelta: (String) -> Unit): String {
                    return if (req.messages.first().content.contains("一次性发给你同一本书连续几章")) {
                        entered.complete(Unit)
                        release.await()
                        "<章节 id=\"0\">\n${validSummaryBlock("第1章")}\n</章节>"
                    } else {
                        singleCalls++
                        validSummaryBlock("不应发生")
                    }
                }
            },
            gate = gate,
        )

        val deferred = async(Dispatchers.Default) { planner.runBook(1L, chapters) }
        entered.await()
        pause.requestPause()
        release.complete(Unit)
        val out = deferred.await()

        assertTrue(out.paused)
        assertEquals(1, out.doneChapters)
        assertEquals("暂停后不许补跑", 0, singleCalls)
        assertNotNull(db.chapterAssetDao().byChapter(chapters[0].id))
        assertNull(db.chapterAssetDao().byChapter(chapters[1].id))
        db.close()
    }

    @Test
    fun parser_screenshotRepro_missingQuizCloseTagsStillParsesAllChapters() {
        val raw = buildString {
            append("<章节 id=\"0\">\n")
            append(validSummaryBlock("第三章").removeSuffix("</自测>"))
            append("</章节>\n")
            append("<章节 id=\"1\">\n")
            append(validSummaryBlock("第四章").removeSuffix("</自测>"))
            append("</章节>")
        }
        val parsed = SummaryBatchParser.parse(raw, setOf(0, 1))
        assertEquals(setOf(0, 1), parsed.keys)
        assertTrue(parsed[0]!!.summaryMd.contains("第三章"))
        assertTrue(parsed[1]!!.summaryMd.contains("第四章"))
        assertEquals(1, parsed[0]!!.questions.size)
        assertEquals(1, parsed[1]!!.questions.size)
    }

    @Test
    fun parser_missingMiddleChapterCloseTagDoesNotBleed() {
        val raw = buildString {
            append("<章节 id=\"0\">\n").append(validSummaryBlock("第一章")).append("\n")
            append("<章节 id=\"1\">\n").append(validSummaryBlock("第二章")).append("\n</章节>")
        }
        val parsed = SummaryBatchParser.parse(raw, setOf(0, 1))
        assertEquals(setOf(0, 1), parsed.keys)
        assertTrue(parsed[0]!!.summaryMd.contains("第一章"))
        assertFalse(parsed[0]!!.summaryMd.contains("第二章"))
        assertTrue(parsed[1]!!.summaryMd.contains("第二章"))
    }

    @Test
    fun parser_oneBasedIdsRemapSafelyToZeroBased() {
        val raw = buildString {
            append("<章节 id=\"1\">\n").append(validSummaryBlock("第一章")).append("\n</章节>\n")
            append("<章节 id=\"2\">\n").append(validSummaryBlock("第二章")).append("\n</章节>")
        }
        val parsed = SummaryBatchParser.parse(raw, setOf(0, 1))
        assertEquals(setOf(0, 1), parsed.keys)
        assertTrue(parsed[0]!!.summaryMd.contains("第一章"))
        assertTrue(parsed[1]!!.summaryMd.contains("第二章"))
    }

    @Test
    fun planner_fallsBackToSingleChapterWhenBatchParseRemainsEmpty() = runBlocking {
        val db = db()
        val (settings, chapters) = seedChapters(db, count = 2)
        var batchCalls = 0
        var singleCalls = 0
        val planner = SummaryBatchPlanner(
            db = db,
            context = ApplicationProvider.getApplicationContext(),
            settings = settings,
            chatTextFn = object : ChatTextFn {
                override suspend fun invoke(req: ChatRequest, onDelta: (String) -> Unit): String {
                    return if (req.messages.first().content.contains("一次性发给你同一本书连续几章")) {
                        batchCalls++
                        "模型完全跑偏没按章节标签输出"
                    } else {
                        singleCalls++
                        validSummaryBlock("单章兜底第${singleCalls}章")
                    }
                }
            },
        )

        val out = planner.runBook(1L, chapters)
        assertNull(out.interruptedReason)
        assertFalse(out.paused)
        assertEquals("合批首打+纠偏重试共 2 次", 2, batchCalls)
        assertEquals("两轮皆空后逐章退回单章补跑", 2, singleCalls)
        assertEquals(2, out.doneChapters)
        for (c in chapters) {
            assertNotNull(db.chapterAssetDao().byChapter(c.id))
        }
        db.close()
    }

    @Test
    fun planner_pauseBeforeFallbackSkipsSingleChapterBackfill() = runBlocking {
        val db = db()
        val (settings, chapters) = seedChapters(db, count = 2)
        val pause = AiPauseController()
        val gate = AiConcurrency(1, pause = pause)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var batchCalls = 0
        var singleCalls = 0

        val planner = SummaryBatchPlanner(
            db = db,
            context = ApplicationProvider.getApplicationContext(),
            settings = settings,
            chatTextFn = object : ChatTextFn {
                override suspend fun invoke(req: ChatRequest, onDelta: (String) -> Unit): String {
                    return if (req.messages.first().content.contains("一次性发给你同一本书连续几章")) {
                        batchCalls++
                        if (batchCalls == 1) {
                            entered.complete(Unit)
                            release.await()
                        }
                        "格式彻底跑偏"
                    } else {
                        singleCalls++
                        validSummaryBlock("不应补跑")
                    }
                }
            },
            gate = gate,
        )

        val deferred = async(Dispatchers.Default) { planner.runBook(1L, chapters) }
        entered.await()
        pause.requestPause()
        release.complete(Unit)
        val out = deferred.await()

        assertTrue(out.paused)
        assertEquals(1, batchCalls)
        assertEquals("暂停后既不纠偏重打也不触发单章补跑", 0, singleCalls)
        assertNull(db.chapterAssetDao().byChapter(chapters[0].id))
        assertNull(db.chapterAssetDao().byChapter(chapters[1].id))
        db.close()
    }
}
