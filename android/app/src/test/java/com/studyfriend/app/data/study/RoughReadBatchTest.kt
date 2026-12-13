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
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.StudyDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 粗读跨章合批单测：
 * 切批上限（章数/段数/字符数）、`<章节 id>` 解析与部分兜底、多章合一请求落库、缺章单路径补跑、暂停不补跑。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoughReadBatchTest {

    private fun db(): StudyDatabase = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        StudyDatabase::class.java,
    ).allowMainThreadQueries().build()

    private fun makeChapter(id: Long, idx: Int, title: String) = ChapterEntity(
        id = id, bookId = 1L, idx = idx, title = title, readState = "NOT_READ", gist = null, keyTermsJson = null,
    )

    private fun makeParas(chapterId: Long, count: Int) = (0 until count).map {
        ParagraphEntity(chapterId = chapterId, idx = it, text = "段落$it", role = "BODY")
    }

    // ---------- 1. 纯函数切批与解析 ----------

    @Test
    fun batchRoughChapters_respectsCountParasAndCharsLimits() {
        val items = listOf(
            RoughBatchChapter(makeChapter(1, 0, "第1章"), makeParas(1, 70), sampledChars = 5_000),
            RoughBatchChapter(makeChapter(2, 1, "第2章"), makeParas(2, 70), sampledChars = 5_000),
            // 第 3 章加上前两章会到 210 > 180 段，必须切开
            RoughBatchChapter(makeChapter(3, 2, "第3章"), makeParas(3, 70), sampledChars = 5_000),
            // 第 4 章字符会超 20_000 自定义上限，再切
            RoughBatchChapter(makeChapter(4, 3, "第4章"), makeParas(4, 10), sampledChars = 16_000),
        )
        val batches = batchRoughChapters(items, maxChapters = 4, maxParas = 180, maxChars = 20_000)
        assertEquals(listOf(2, 1, 1), batches.map { it.size })
    }

    @Test
    fun batchRoughChapters_oversizeChapterGetsOwnBatch() {
        val items = listOf(
            RoughBatchChapter(makeChapter(1, 0, "大章"), makeParas(1, 300), sampledChars = 60_000),
            RoughBatchChapter(makeChapter(2, 1, "小章1"), makeParas(2, 10), sampledChars = 1_000),
            RoughBatchChapter(makeChapter(3, 2, "小章2"), makeParas(3, 10), sampledChars = 1_000),
        )
        val batches = batchRoughChapters(items, maxChapters = 4)
        assertEquals(listOf(1, 2), batches.map { it.size })
    }

    @Test
    fun parser_fullPartialUnclosedAndInvalidIsolation() {
        val valid0 = """{"gist":"第0章大意","key_terms":[],"paragraphs":[{"id":0,"action":"explain","why":"重要"},{"id":1,"action":"skip"}]}"""
        val broken1 = """{"gist":"缺标太多","key_terms":[],"paragraphs":[]}"""
        val valid2 = """{"gist":"第2章大意","key_terms":[{"term":"物权","plain":"对物的权利"}],"paragraphs":[{"id":0,"action":"skip"}]}"""
        val raw = buildString {
            append("<章节 id=\"0\">\n").append(valid0).append("\n</章节>\n")
            append("<章节 id=\"1\">\n").append(broken1).append("\n</章节>\n")
            append("<章节 id=\"99\">\n").append(valid0).append("\n</章节>\n")
            // 末尾未闭合但 JSON 完整
            append("<章节 id=\"2\">\n").append(valid2)
        }
        val parsed = RoughReadBatchParser.parse(
            raw,
            allowedIdxsByChapter = mapOf(0 to setOf(0, 1), 1 to setOf(0, 1), 2 to setOf(0)),
        )
        assertEquals("1 号缺标 100% 应跳过，99 号幻觉丢弃，0/2 号成功捞回", setOf(0, 2), parsed.keys)
        assertEquals("第0章大意", parsed[0]!!.plan.gist)
        assertEquals("第2章大意", parsed[2]!!.plan.gist)
    }

    @Test
    fun parser_missingMiddleCloseTagAndOneBasedIdsAccepted() {
        val valid0 = """{"gist":"第0章","key_terms":[],"paragraphs":[{"id":0,"action":"explain","why":"要"}]}"""
        val valid1 = """{"gist":"第1章","key_terms":[],"paragraphs":[{"id":0,"action":"skip"}]}"""
        val rawMissingClose = "<章节 id=\"0\">\n$valid0\n<章节 id=\"1\">\n$valid1\n</章节>"
        val out1 = RoughReadBatchParser.parse(
            rawMissingClose,
            allowedIdxsByChapter = mapOf(0 to setOf(0), 1 to setOf(0)),
        )
        assertEquals(setOf(0, 1), out1.keys)
        assertEquals("第0章", out1[0]!!.plan.gist)
        assertEquals("第1章", out1[1]!!.plan.gist)

        val rawOneBased = "<章节 id=\"1\">\n$valid0\n</章节>\n<章节 id=\"2\">\n$valid1\n</章节>"
        val out2 = RoughReadBatchParser.parse(
            rawOneBased,
            allowedIdxsByChapter = mapOf(0 to setOf(0), 1 to setOf(0)),
        )
        assertEquals(setOf(0, 1), out2.keys)
        assertEquals("第0章", out2[0]!!.plan.gist)
        assertEquals("第1章", out2[1]!!.plan.gist)
    }

    // ---------- 2. 端到端合批执行 + 缺章补跑 + 暂停 ----------

    private suspend fun seedBook(db: StudyDatabase, count: Int = 3): Pair<SettingsRepository, List<ChapterEntity>> {
        val settings = SettingsRepository(db, FakeSecretStore()).apply {
            seedMainProfile("https://api.test/v1", "test-model", 0.3, "sk-test")
            saveAiRoughBatch(4)
            saveAiMaxConcurrency(1)
        }
        val bookId = db.bookDao().insert(
            BookEntity(
                title = "民法总则", author = "作者", sourceType = "TXT", filePath = "/tmp/a.txt",
                status = "READY", totalChapters = count, overviewJson = null, createdAt = 1L, updatedAt = 1L,
            ),
        )
        val ids = db.chapterDao().insertAll(
            (0 until count).map { i ->
                ChapterEntity(bookId = bookId, idx = i, title = "第${i + 1}章", readState = "NOT_READ", gist = null, keyTermsJson = null)
            },
        )
        for (cid in ids) {
            db.paragraphDao().insertAll(
                (0..1).map { p ->
                    ParagraphEntity(chapterId = cid, idx = p, text = "第${cid}章正文第${p}段内容。" + "甲".repeat(30), role = "BODY")
                },
            )
        }
        return settings to db.chapterDao().byBook(bookId)
    }

    private fun chapterPlanJson(gist: String) =
        """{"gist":"$gist","key_terms":[{"term":"条款","plain":"解释"}],"paragraphs":[{"id":0,"action":"explain","why":"重点"},{"id":1,"action":"skip"}]}"""

    @Test
    fun planner_batchesThreeChaptersInOneRequestAndPersistsAll() = runBlocking {
        val db = db()
        val (settings, chapters) = seedBook(db, count = 3)
        var jsonCalls = 0
        var textCalls = 0
        var capturedUser = ""
        val planner = RoughReadBatchPlanner(
            db = db,
            context = ApplicationProvider.getApplicationContext(),
            settings = settings,
            chatJsonFn = object : ChatJsonFn {
                override suspend fun <T> invoke(
                    req: ChatRequest,
                    deserializer: DeserializationStrategy<T>,
                    onDelta: (String) -> Unit,
                ): T {
                    jsonCalls++
                    throw IllegalStateException("不应走单章 json")
                }
            },
            chatTextFn = object : ChatTextFn {
                override suspend fun invoke(req: ChatRequest, onDelta: (String) -> Unit): String {
                    textCalls++
                    capturedUser = req.messages.last().content
                    return (0..2).joinToString("\n") { i ->
                        "<章节 id=\"$i\">\n${chapterPlanJson("第${i + 1}章大意")}\n</章节>"
                    }
                }
            },
        )

        val out = planner.runBook(1L, chapters)
        assertNull(out.interruptedReason)
        assertFalse(out.paused)
        assertEquals(3, out.doneChapters)
        assertEquals("3 章应合并成 1 次合批请求", 1, textCalls)
        assertEquals(0, jsonCalls)
        assertEquals(3, Json.parseToJsonElement(capturedUser).jsonObject["chapters"]!!.jsonArray.size)

        val savedChapters = db.chapterDao().byBook(1L)
        assertTrue(savedChapters.all { it.gist != null && it.gist!!.endsWith("章大意") })
        for (c in savedChapters) {
            val paras = db.paragraphDao().byChapter(c.id)
            assertEquals("EXPLAIN", paras[0].aiAction)
            assertEquals("SKIP", paras[1].aiAction)
        }
        db.close()
    }

    @Test
    fun planner_backfillsOnlyMissingChapter() = runBlocking {
        val db = db()
        val (settings, chapters) = seedBook(db, count = 3)
        var jsonCalls = 0
        var textCalls = 0
        val planner = RoughReadBatchPlanner(
            db = db,
            context = ApplicationProvider.getApplicationContext(),
            settings = settings,
            chatJsonFn = object : ChatJsonFn {
                @Suppress("UNCHECKED_CAST")
                override suspend fun <T> invoke(
                    req: ChatRequest,
                    deserializer: DeserializationStrategy<T>,
                    onDelta: (String) -> Unit,
                ): T {
                    jsonCalls++
                    return RoughReadPlan(
                        gist = "补跑梗概",
                        paragraphs = listOf(PlanEntry(0, "explain"), PlanEntry(1, "skip")),
                    ) as T
                }
            },
            chatTextFn = object : ChatTextFn {
                override suspend fun invoke(req: ChatRequest, onDelta: (String) -> Unit): String {
                    textCalls++
                    // 故意漏掉第 2 章（id=1）
                    return "<章节 id=\"0\">\n${chapterPlanJson("一")}\n</章节>\n" +
                        "<章节 id=\"2\">\n${chapterPlanJson("三")}\n</章节>"
                }
            },
        )

        val out = planner.runBook(1L, chapters)
        assertEquals(1, textCalls)
        assertEquals("只对缺失的 1 章单路径补跑", 1, jsonCalls)
        assertEquals(3, out.doneChapters)
        assertEquals("补跑梗概", db.chapterDao().byIdOnce(chapters[1].id)!!.gist)
        db.close()
    }

    @Test
    fun planner_pauseKeepsParsedChaptersAndSkipsBackfill() = runBlocking {
        val db = db()
        val (settings, chapters) = seedBook(db, count = 3)
        val pause = AiPauseController()
        val gate = AiConcurrency(1, pause = pause)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var jsonCalls = 0

        val planner = RoughReadBatchPlanner(
            db = db,
            context = ApplicationProvider.getApplicationContext(),
            settings = settings,
            chatJsonFn = object : ChatJsonFn {
                override suspend fun <T> invoke(
                    req: ChatRequest,
                    deserializer: DeserializationStrategy<T>,
                    onDelta: (String) -> Unit,
                ): T {
                    jsonCalls++
                    throw IllegalStateException("暂停后不得补跑")
                }
            },
            chatTextFn = object : ChatTextFn {
                override suspend fun invoke(req: ChatRequest, onDelta: (String) -> Unit): String {
                    entered.complete(Unit)
                    release.await()
                    // 仅返回第 0 章，模拟流式中断/漏章
                    return "<章节 id=\"0\">\n${chapterPlanJson("第1章已保存")}\n</章节>"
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
        assertEquals("暂停状态下绝不允许补跑缺失章节", 0, jsonCalls)
        assertEquals("第1章已保存", db.chapterDao().byIdOnce(chapters[0].id)!!.gist)
        assertNull(db.chapterDao().byIdOnce(chapters[1].id)!!.gist)
        db.close()
    }
}
