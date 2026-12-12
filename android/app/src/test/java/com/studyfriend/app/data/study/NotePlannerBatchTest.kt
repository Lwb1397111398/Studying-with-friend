package com.studyfriend.app.data.study

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.AiException
import com.studyfriend.app.data.ai.ChatRequest
import com.studyfriend.app.data.ai.FakeSecretStore
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.ParaNoteEntity
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.StudyDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 2026-12-12 请求合并批次化：讲解批路径（计划案 `docs/plans/2026-12-12-请求合并批次化`）。
 *
 * 逐单元老口径的 12 例仍在 [NotePlannerTest]（那里显式锁 batch=1）；本类专测"一次发多个"：
 * 请求数下降、部分成功即落库、缺单元只补跑不重发整批、缓存夹心不影响切批。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotePlannerBatchTest {

    private fun db(): StudyDatabase = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        StudyDatabase::class.java,
    ).allowMainThreadQueries().build()

    /** 批说明文件的特征串：用来区分"批调用"与"单单元补跑" */
    private val batchMarker = "本次一次性发给你多个讲解单元"

    private class FakeChat : ChatTextFn {
        var onNote: suspend (callIndex: Int, req: ChatRequest) -> String = { _, _ ->
            throw AiException("意外的讲解调用")
        }
        private val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val noteCalls: Int get() = calls.get()
        val requests = java.util.concurrent.CopyOnWriteArrayList<ChatRequest>()

        override suspend fun invoke(req: ChatRequest, onDelta: (String) -> Unit): String {
            requests += req
            return onNote(calls.incrementAndGet(), req)
        }
    }

    private fun isBatchReq(req: ChatRequest): Boolean =
        req.messages.first().content.contains(batchMarker)

    private fun noteTagged(friendly: String): String =
        "<标题>标题</标题>\n<讲解>$friendly</讲解>\n<要点>\n- 要点一\n</要点>\n"

    private fun unitBlock(id: Int, friendly: String): String =
        "<单元 id=\"$id\">\n${noteTagged(friendly)}\n</单元>\n"

    private suspend fun settings(db: StudyDatabase, batch: Int = 3): SettingsRepository =
        SettingsRepository(db, FakeSecretStore()).apply {
            seedMainProfile("https://api.test/v1", "test-model", 0.3, "sk-test")
            saveAiNoteBatch(batch)
            saveAiMaxConcurrency(1) // 全串联：批测试要断言调用顺序，不能靠并发抢
        }

    private fun planner(db: StudyDatabase, fn: ChatTextFn, batch: Int = 3) = NotePlanner(
        db = db,
        context = ApplicationProvider.getApplicationContext(),
        settings = runBlocking { settings(db, batch) },
        chatTextFn = fn,
    )

    private suspend fun seed(db: StudyDatabase, actions: List<Pair<Int, Long?>>): Long {
        if (db.bookDao().get(1L) == null) db.bookDao().insert(
            BookEntity(
                title = "测试书", author = "佚名", sourceType = "TXT", filePath = "/tmp/t.txt",
                status = "READY", totalChapters = 0, overviewJson = null, createdAt = 1L, updatedAt = 1L,
            ),
        )
        val chapterId = db.chapterDao().insertAll(
            listOf(ChapterEntity(bookId = 1L, idx = 1, title = "第1章", readState = "NOT_READ", gist = null, keyTermsJson = null)),
        )[0]
        db.paragraphDao().insertAll(
            actions.map { (idx, gid) ->
                ParagraphEntity(
                    chapterId = chapterId, idx = idx, text = "正文$idx" + "甲".repeat(60),
                    role = "BODY", aiAction = if (gid == null) "EXPLAIN" else "GROUP", groupId = gid, why = null,
                )
            },
        )
        return chapterId
    }

    // ---------- 1. 一次请求写多张卡 ----------

    @Test
    fun threeUnitsOneBatchCallPersistsThreeRows() = runBlocking {
        val db = db()
        val fake = FakeChat()
        fake.onNote = { _, _ -> unitBlock(0, "一") + unitBlock(1, "二") + unitBlock(2, "三") }
        val ch = seed(db, listOf<Pair<Int, Long?>>(0 to null, 1 to null, 2 to null))

        val outcome = planner(db, fake).run(ch)

        assertEquals("3 个单元一批发完", 1, fake.noteCalls)
        assertTrue("批调用要带批说明", isBatchReq(fake.requests[0]))
        assertEquals(3, outcome.generated)
        assertEquals(3, outcome.doneUnits)
        assertNull(outcome.interruptedAtUnit)
        val notes = db.paraNoteDao().byChapterOnce(ch).sortedBy { it.paraIds }
        assertEquals(3, notes.size)
        assertEquals(setOf("一", "二", "三"), notes.map { it.friendly }.toSet())
        assertEquals(NotePlanner.NOTE_VERSION, notes[0].promptVersion)
        assertEquals("test-model", notes[0].model)
        db.close()
    }

    @Test
    fun batchUserJsonIsLegalAndCarriesUnitsArray() = runBlocking {
        val db = db()
        val fake = FakeChat()
        fake.onNote = { _, _ -> unitBlock(0, "一") + unitBlock(1, "二") + unitBlock(2, "三") }
        val ch = seed(db, listOf<Pair<Int, Long?>>(0 to null, 1 to null, 2 to null))

        planner(db, fake).run(ch)

        val user = fake.requests.single().messages.last { it.role == "user" }.content
        val obj = Json.parseToJsonElement(user).jsonObject
        assertEquals("gist/terms 提到批级只发一次", setOf("gist", "terms", "units"), obj.keys)
        val units = obj["units"]!!.jsonArray
        assertEquals(3, units.size)
        assertEquals("0", units[0].jsonObject["id"]!!.jsonPrimitive.content)
        // 每单元的段落编号从 0 起（与单单元口径一致，〔pN〕只在单元内有效）
        val paras = units[2].jsonObject["paragraphs"]!!.jsonArray
        assertEquals(1, paras.size)
        assertEquals("0", paras[0].jsonObject["id"]!!.jsonPrimitive.content)
        db.close()
    }

    @Test
    fun batchSizeOneNeverSendsBatchPrompt() = runBlocking {
        val db = db()
        val fake = FakeChat()
        fake.onNote = { _, _ -> noteTagged("单独讲") }
        val ch = seed(db, listOf<Pair<Int, Long?>>(0 to null, 1 to null))

        val outcome = planner(db, fake, batch = 1).run(ch)

        assertEquals("批大小 1 = 逐单元（与批次化之前一致）", 2, fake.noteCalls)
        assertFalse("批大小 1 不许带批说明", fake.requests.any { isBatchReq(it) })
        assertEquals(2, outcome.generated)
        db.close()
    }

    // ---------- 2. 部分成功即落库 + 缺的只补跑 ----------

    @Test
    fun partialBatchBackfillsOnlyMissingUnit() = runBlocking {
        val db = db()
        val fake = FakeChat()
        fake.onNote = { _, req ->
            if (isBatchReq(req)) unitBlock(0, "批内第一") // 第 2 个单元漏写
            else noteTagged("补跑第二")
        }
        val ch = seed(db, listOf<Pair<Int, Long?>>(0 to null, 1 to null))

        val outcome = planner(db, fake).run(ch)

        assertEquals("1 次批调用 + 1 次单单元补跑", 2, fake.noteCalls)
        assertEquals("补跑要用单单元 prompt", 1, fake.requests.count { !isBatchReq(it) })
        assertEquals(2, outcome.generated)
        assertNull(outcome.interruptedAtUnit)
        val notes = db.paraNoteDao().byChapterOnce(ch)
        assertEquals(2, notes.size)
        assertEquals(setOf("批内第一", "补跑第二"), notes.map { it.friendly }.toSet())
        db.close()
    }

    @Test
    fun truncatedLastUnitRescuedWithoutExtraCall() = runBlocking {
        val db = db()
        val fake = FakeChat()
        // 批输出被截断：第 3 个单元没有闭合标签（模型写到一半被 max_tokens 切断），
        // 但 <讲解> 已写完 → 截断兜底把它捞回来，一次补跑都不该多花
        fake.onNote = { _, _ ->
            unitBlock(0, "一") + unitBlock(1, "二") + "<单元 id=\"2\">\n<标题>三</标题>\n<讲解>三之截断</讲解>\n"
        }
        val ch = seed(db, listOf<Pair<Int, Long?>>(0 to null, 1 to null, 2 to null))

        val outcome = planner(db, fake).run(ch)

        assertEquals("截断兜底救回，零补跑", 1, fake.noteCalls)
        assertEquals(3, outcome.generated)
        val notes = db.paraNoteDao().byChapterOnce(ch)
        assertEquals(3, notes.size)
        assertTrue(notes.any { it.friendly == "三之截断" })
        db.close()
    }

    @Test
    fun truncatedBeforeFriendlyIsBackfilled() = runBlocking {
        val db = db()
        val fake = FakeChat()
        // 截断发生在 <讲解> 之前：这个单元等于没写出来，必须补跑（不能拿空主体落库）
        fake.onNote = { _, req ->
            if (isBatchReq(req)) {
                unitBlock(0, "一") + unitBlock(1, "二") + "<单元 id=\"2\">\n<标题>只有标题\n"
            } else {
                noteTagged("三之补跑")
            }
        }
        val ch = seed(db, listOf<Pair<Int, Long?>>(0 to null, 1 to null, 2 to null))

        val outcome = planner(db, fake).run(ch)

        assertEquals("1 批 + 1 次补跑", 2, fake.noteCalls)
        assertEquals(3, outcome.generated)
        assertEquals(1, fake.requests.count { !isBatchReq(it) })
        val notes = db.paraNoteDao().byChapterOnce(ch)
        assertEquals(3, notes.size)
        assertTrue(notes.any { it.friendly == "三之补跑" })
        db.close()
    }

    // ---------- 3. 缓存夹心：命中的不占批位、不进请求 ----------

    @Test
    fun cachedUnitsExcludedFromBatch() = runBlocking {
        val db = db()
        val ch = seed(db, listOf<Pair<Int, Long?>>(0 to null, 1 to null, 2 to null, 3 to null))
        val ids = db.paragraphDao().byChapter(ch).sortedBy { it.idx }.map { it.id }
        // 单元 0、2 先有当前版本的有效卡（命中缓存），只剩 1、3 需要生成
        for (i in listOf(0, 2)) {
            db.paraNoteDao().insert(
                ParaNoteEntity(
                    chapterId = ch, paraIds = "[${ids[i]}]", title = "旧", friendly = "旧的${i}",
                    analogy = null, keyPointsJson = "[]", memoryHook = null, questionsJson = null,
                    model = "test-model", promptVersion = NotePlanner.NOTE_VERSION, createdAt = 1L,
                ),
            )
        }
        val fake = FakeChat()
        fake.onNote = { _, _ -> unitBlock(0, "新的1") + unitBlock(1, "新的3") }

        val outcome = planner(db, fake).run(ch)

        assertEquals("2 个命中缓存 → 只剩 1 批", 1, fake.noteCalls)
        assertEquals(2, outcome.generated)
        assertEquals(4, outcome.doneUnits)
        val user = fake.requests.single().messages.last { it.role == "user" }.content
        assertEquals("批里只装未命中的 2 个单元", 2, Json.parseToJsonElement(user).jsonObject["units"]!!.jsonArray.size)
        assertEquals(4, db.paraNoteDao().byChapterOnce(ch).size)
        assertTrue(db.paraNoteDao().byChapterOnce(ch).any { it.friendly == "旧的0" })
        db.close()
    }

    // ---------- 4. 中断点指向真正失败的那一条 ----------

    @Test
    fun backfillFailurePointsAtItsOwnOrdinal() = runBlocking {
        val db = db()
        val fake = FakeChat()
        fake.onNote = { _, req ->
            if (isBatchReq(req)) unitBlock(0, "批内成功")
            else throw AiException("补跑失败")
        }
        val ch = seed(db, listOf<Pair<Int, Long?>>(0 to null, 1 to null))

        val outcome = planner(db, fake).run(ch)

        assertEquals("中断点应是补跑失败的第 2 个单元", 2, outcome.interruptedAtUnit)
        assertEquals("批内已成功的照常落库", 1, db.paraNoteDao().byChapterOnce(ch).size)
        db.close()
    }

    @Test
    fun wholeBatchUnparsableRetriesThenAborts() = runBlocking {
        val db = db()
        val fake = FakeChat()
        fake.onNote = { _, _ -> "抱歉，我不能一次性讲这么多段。" }
        val ch = seed(db, listOf<Pair<Int, Long?>>(0 to null, 1 to null, 2 to null))

        val outcome = planner(db, fake).run(ch)

        assertEquals("整批都解析不出来 → 按 ATTEMPTS 重试", NotePlanner.ATTEMPTS, fake.noteCalls)
        assertEquals("批级失败退回批首单元序号", 1, outcome.interruptedAtUnit)
        assertEquals(0, db.paraNoteDao().byChapterOnce(ch).size)
        db.close()
    }

    @Test
    fun batchPreservesParaRefWhitelistPerUnit() = runBlocking {
        val db = db()
        val fake = FakeChat()
        // 单元 0 是单段（白名单只有 p0）；单元 1 是 GROUP 两段（白名单 p0..p1）
        fake.onNote = { _, _ ->
            unitBlock(0, "先看〔p0〕，〔p3〕是幻觉") + unitBlock(1, "这两段〔p1〕连着看")
        }
        val ch = seed(db, listOf<Pair<Int, Long?>>(0 to null, 1 to 1L, 2 to 1L))

        planner(db, fake).run(ch)

        val notes = db.paraNoteDao().byChapterOnce(ch).sortedBy { it.paraIds }
        val single = notes.first { it.paraIds.startsWith("[") && !it.paraIds.contains(",") }
        assertTrue(single.friendly.contains("〔p0〕"))
        assertFalse("越界引用按单元白名单剔除", single.friendly.contains("〔p3〕"))
        val grouped = notes.first { it.paraIds.contains(",") }
        assertTrue(grouped.friendly.contains("〔p1〕"))
        db.close()
    }
}
