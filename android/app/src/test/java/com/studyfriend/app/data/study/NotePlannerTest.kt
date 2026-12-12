package com.studyfriend.app.data.study

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.AiException
import com.studyfriend.app.data.ai.AiFailKind
import com.studyfriend.app.data.ai.ChatRequest
import com.studyfriend.app.data.ai.FakeSecretStore
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.ParaNoteEntity
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.StudyDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** M4b §5-4：讲解批量流水线（10 例）。真 Room 内存库 + 假 ChatTextFn（v2 标签文本） */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotePlannerTest {

    private fun db(): StudyDatabase = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        StudyDatabase::class.java,
    ).allowMainThreadQueries().build()

    /** 讲解假 chat：按调用序返回标签文本（v2 格式）或抛错。
     *  计数与请求记录须线程安全——单元多路并发后多条 lane 会真正同时调用；
     *  onNote 用 suspend 类型：并发用例要在假实现里挂 delay 才能观察到真重叠 */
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

    /** 组装 v2 标签文本；传 null 省略可选标签 */
    private fun noteTagged(
        title: String = "讲",
        friendly: String = "大白话讲解",
        analogy: String? = "比方",
        points: List<String> = listOf("要点"),
        hook: String? = "钩子",
        questions: List<Pair<String, String>> = listOf("问" to "答"),
    ): String = buildString {
        append("<标题>").append(title).append("</标题>\n")
        append("<讲解>").append(friendly).append("</讲解>\n")
        analogy?.let { append("<类比>").append(it).append("</类比>\n") }
        if (points.isNotEmpty()) {
            append("<要点>\n")
            points.forEach { append("- ").append(it).append('\n') }
            append("</要点>\n")
        }
        hook?.let { append("<钩子>").append(it).append("</钩子>\n") }
        if (questions.isNotEmpty()) {
            append("<自测>\n")
            questions.forEach { (q, a) -> append("问: ").append(q).append("\n答: ").append(a).append('\n') }
            append("</自测>\n")
        }
    }

    private suspend fun settings(db: StudyDatabase): SettingsRepository =
        SettingsRepository(db, FakeSecretStore()).apply {
            seedMainProfile("https://api.test/v1", "test-model", 0.3, "sk-test")
        }

    /**
     * 本类**全体用例都固定 batch=1**（批次化之前的逐单元口径）：2026-12-12 请求合并
     * 把默认批大小改成 3 之后，这些断言（"2 单元 = 2 次调用"）语义仍是逐单元，必须显式锁住；
     * 批路径的用例在 [NotePlannerBatchTest]。
     */
    private fun planner(db: StudyDatabase, fn: ChatTextFn, batch: Int = 1) = NotePlanner(
        db = db,
        context = ApplicationProvider.getApplicationContext(),
        settings = runBlocking { settings(db).apply { saveAiNoteBatch(batch) } },
        chatTextFn = fn,
    )

    /** 建章（先补父书过 FK）+ 按描述插段落；返回 chapterId */
    private suspend fun seed(
        db: StudyDatabase,
        paras: List<Triple<Int, String, Long?>>, // (idx, aiAction, groupId)
        why: String? = null,
    ): Long {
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
            paras.map { (idx, action, gid) ->
                ParagraphEntity(
                    chapterId = chapterId, idx = idx, text = "正文$idx" + "甲".repeat(60),
                    role = "BODY", aiAction = action, groupId = gid, why = why,
                )
            },
        )
        return chapterId
    }

    private suspend fun noteRow(
        chapterId: Long,
        paraIds: String,
        version: String = "explain-note-v0",
        friendly: String = "旧讲解",
    ) = ParaNoteEntity(
        chapterId = chapterId, paraIds = paraIds, title = "旧题", friendly = friendly,
        analogy = null, keyPointsJson = "[]", memoryHook = null, questionsJson = null,
        model = "old-model", promptVersion = version, createdAt = 1L,
    )

    // ---------- 1. 批量生成 + 落库字段映射 ----------

    @Test
    fun detailBrief_appendedToSystemPrompt(): Unit = runBlocking {
        val database = db()
        settings(database).saveDetailLevel("简略")
        val fake = FakeChat()
        fake.onNote = { _, _ -> noteTagged() }
        val ch = seed(database, listOf(Triple(0, "EXPLAIN", null)))
        planner(database, fake).run(ch)
        assertTrue("简略指令应进 system 消息", fake.requests[0].messages[0].content.contains("简略"))
        database.close()
    }

    @Test
    fun batch_generatesAndPersists() = runBlocking {
        val db = db()
        val fake = FakeChat()
        fake.onNote = { _, _ -> noteTagged() }
        val ch = seed(db, listOf(Triple(0, "EXPLAIN", null), Triple(1, "GROUP", 1L), Triple(2, "GROUP", 1L)))

        val outcome = planner(db, fake).run(ch)

        assertEquals(2, outcome.totalUnits)
        assertEquals(2, outcome.generated)
        assertNull(outcome.interruptedAtUnit)
        assertEquals(2, fake.noteCalls)
        // user 消息必须是合法 JSON（锁定 jsonEsc 引号语义，防 "gist":正文 回归）
        Json.parseToJsonElement(fake.requests[0].messages.last { it.role == "user" }.content)
        val ids = db.paragraphDao().byChapter(ch).map { it.id }
        val notes = db.paraNoteDao().byChapterOnce(ch)
        assertEquals(2, notes.size)
        val single = notes.first { it.paraIds == "[${ids[0]}]" }
        assertEquals("讲", single.title)
        assertEquals("大白话讲解", single.friendly)
        assertEquals("比方", single.analogy)
        assertEquals("钩子", single.memoryHook)
        assertEquals(listOf("要点"), decodeStringList(single.keyPointsJson))
        assertEquals(listOf(CheckQuestion("问", "答")), decodeCheckQuestions(single.questionsJson))
        assertEquals(NotePlanner.NOTE_VERSION, single.promptVersion)
        assertEquals("test-model", single.model)
        assertTrue(notes.any { it.paraIds == "[${ids[1]},${ids[2]}]" })
        db.close()
    }

    // ---------- 1b. P1-③ 引用溯源：白名单外标记落库前剔除 ----------

    @Test
    fun batch_stripsOutlierParaRefs() = runBlocking {
        val db = db()
        val fake = FakeChat()
        // 单段单元白名单 = texts.size = 1（模型可见编号只有 p0）：p0 保留、p5 幻觉编号剔除
        fake.onNote = { _, _ -> noteTagged(friendly = "先看〔p0〕这段，〔p5〕是编出来的出处") }
        val ch = seed(db, listOf(Triple(0, "EXPLAIN", null)))

        planner(db, fake).run(ch)

        val friendly = db.paraNoteDao().byChapterOnce(ch).single().friendly
        assertTrue("合法标记原样保留（渲染端消费）", friendly.contains("〔p0〕"))
        assertFalse("越界标记剔除", friendly.contains("〔p5〕"))
        db.close()
    }

    // ---------- 2. 缓存命中跳过 ----------

    @Test
    fun batch_cacheHitSkipsAll() = runBlocking {
        val db = db()
        val fake1 = FakeChat().apply { onNote = { _, _ -> noteTagged() } }
        val ch = seed(db, listOf(Triple(0, "EXPLAIN", null), Triple(1, "EXPLAIN", null)))
        planner(db, fake1).run(ch)

        val fake2 = FakeChat()
        val outcome = planner(db, fake2).run(ch)

        assertEquals(0, fake2.noteCalls)
        assertEquals(2, outcome.doneUnits)
        assertEquals(0, outcome.generated)
        db.close()
    }

    // ---------- 3. promptVersion 过期 → 重生成 ----------

    @Test
    fun batch_expiredVersionRegenerates() = runBlocking {
        val db = db()
        val ch = seed(db, listOf(Triple(0, "EXPLAIN", null)))
        val pid = db.paragraphDao().byChapter(ch)[0].id
        db.paraNoteDao().insert(noteRow(ch, "[$pid]"))
        val fake = FakeChat().apply { onNote = { _, _ -> noteTagged() } }

        val outcome = planner(db, fake).run(ch)

        assertEquals(1, fake.noteCalls)
        val notes = db.paraNoteDao().byChapterOnce(ch)
        assertEquals(1, notes.size)
        assertEquals(NotePlanner.NOTE_VERSION, notes[0].promptVersion)
        assertEquals("大白话讲解", notes[0].friendly)
        db.close()
    }

    // ---------- 4. 同单元重复生成不堆积 ----------

    @Test
    fun batch_regenerateDoesNotAccumulate() = runBlocking {
        val db = db()
        val ch = seed(db, listOf(Triple(0, "EXPLAIN", null)))
        val pid = db.paragraphDao().byChapter(ch)[0].id
        db.paraNoteDao().insert(noteRow(ch, "[$pid]"))
        db.paraNoteDao().insert(noteRow(ch, "[$pid]", version = "explain-note-v0b"))
        val fake = FakeChat().apply { onNote = { _, _ -> noteTagged() } }

        planner(db, fake).run(ch)

        assertEquals(1, db.paraNoteDao().byChapterOnce(ch).size)
        db.close()
    }

    // ---------- 5. 中断保留已完成 + 重跑断点续跑 ----------

    @Test
    fun batch_interruptedKeepsDoneAndResumes() = runBlocking {
        val db = db()
        val fake = FakeChat()
        // 按单元身份失败：第 2 个单元是唯一带非空 context_prev（正文0…）的请求——
        // 段落数组里的 "id" 是单元内序号（每单元从 0 起）认不了单元；调用序号在
        // 2 路并发下也不确定，按序号键会 flaky
        fake.onNote = { _, req ->
            if (req.messages.last().content.contains("\"context_prev\":\"正文0")) throw AiException("超时") else noteTagged()
        }
        val ch = seed(db, listOf(Triple(0, "EXPLAIN", null), Triple(1, "EXPLAIN", null)))

        val outcome = planner(db, fake).run(ch)

        assertEquals(2, outcome.interruptedAtUnit)
        assertEquals(1, outcome.doneUnits)
        assertEquals("单元 1 成功 1 次 + 单元 2 重试 3 次", 4, fake.noteCalls)
        assertEquals(1, db.paraNoteDao().byChapterOnce(ch).size)

        val fake2 = FakeChat().apply { onNote = { _, _ -> noteTagged() } }
        val outcome2 = planner(db, fake2).run(ch)

        assertNull(outcome2.interruptedAtUnit)
        assertEquals("单元 1 缓存命中，仅单元 2 重跑", 1, fake2.noteCalls)
        assertEquals(2, db.paraNoteDao().byChapterOnce(ch).size)
        db.close()
    }

    // ---------- 6. 401 直断不重试 ----------

    @Test
    fun batch_401AbortsImmediately() = runBlocking {
        val db = db()
        val fake = FakeChat()
        fake.onNote = { _, _ -> throw AiException("无权限", 401) }
        val ch = seed(db, listOf(Triple(0, "EXPLAIN", null), Triple(1, "EXPLAIN", null)))

        val outcome = planner(db, fake).run(ch)

        assertEquals(1, outcome.interruptedAtUnit)
        // 401 每单元只打 1 次（不重试）；2 路并发下两单元各打一次才观察到中断、即停
        assertEquals(2, fake.noteCalls)
        db.close()
    }

    // ---------- 6b. 额度耗尽：一次即熔断整批（2026-12-11 老板诉求「别一直重试，赶紧停」） ----------

    @Test
    fun batch_quotaExhaustedTripsWholeBatchImmediately() = runBlocking {
        val db = db()
        val fake = FakeChat()
        fake.onNote = { _, _ ->
            throw AiException("账户额度已耗尽，请充值或切换渠道后重试", 429, AiFailKind.QUOTA)
        }
        val ch = seed(
            db,
            (0..5).map { Triple(it, "EXPLAIN", null as Long?) },
        )

        val outcome = planner(db, fake).run(ch)

        assertEquals(1, outcome.interruptedAtUnit)
        assertTrue(
            "中断原因要直接告诉老板怎么办，实际：${outcome.interruptedReason}",
            outcome.interruptedReason!!.contains("切换渠道"),
        )
        // 逐单元 ×3 重试是 18 次；熔断后最多撞满第一波在途（默认 3 并发）
        assertTrue("额度耗尽不该逐单元重试，实际打了 ${fake.noteCalls} 次", fake.noteCalls <= 3)
        db.close()
    }

    // ---------- 7. 无 Key 前置 ----------

    @Test
    fun batch_missingKeyThrows() = runBlocking {
        val db = db()
        val ch = seed(db, listOf(Triple(0, "EXPLAIN", null)))
        val fake = FakeChat()

        val e = runCatching {
            NotePlanner(db, ApplicationProvider.getApplicationContext(), SettingsRepository(db, FakeSecretStore()), fake).run(ch)
        }.exceptionOrNull()

        assertTrue(e is MissingKeyException)
        assertEquals(0, fake.noteCalls)
        db.close()
    }

    // ---------- 8. force 全部重生成 ----------

    @Test
    fun batch_forceRegeneratesAll() = runBlocking {
        val db = db()
        val fake1 = FakeChat().apply { onNote = { _, _ -> noteTagged() } }
        val ch = seed(db, listOf(Triple(0, "EXPLAIN", null), Triple(1, "EXPLAIN", null)))
        planner(db, fake1).run(ch)

        val fake2 = FakeChat().apply { onNote = { _, _ -> noteTagged() } }
        val outcome = planner(db, fake2).run(ch, force = true)

        assertEquals(2, fake2.noteCalls)
        assertEquals(2, outcome.generated)
        assertEquals("先删后插，不堆积", 2, db.paraNoteDao().byChapterOnce(ch).size)
        db.close()
    }

    // ---------- 9. 空单元直接成功 + 孤儿清理在早退前 ----------

    @Test
    fun batch_emptyUnitsSucceedsAndCleansOrphans() = runBlocking {
        val db = db()
        val ch = seed(db, listOf(Triple(0, "SKIP", null), Triple(1, "NONE", null)))
        db.paraNoteDao().insert(noteRow(ch, "[999]"))
        val fake = FakeChat()

        val outcome = planner(db, fake).run(ch)

        assertEquals(0, outcome.totalUnits)
        assertEquals(0, outcome.generated)
        assertEquals(0, fake.noteCalls)
        assertEquals("孤儿行被清理", 0, db.paraNoteDao().byChapterOnce(ch).size)
        db.close()
    }

    // ---------- 10. 孤儿清理不影响有效缓存 ----------

    @Test
    fun batch_orphanCleanupKeepsValid() = runBlocking {
        val db = db()
        val fake1 = FakeChat().apply { onNote = { _, _ -> noteTagged() } }
        val ch = seed(db, listOf(Triple(0, "EXPLAIN", null)))
        planner(db, fake1).run(ch)
        db.paraNoteDao().insert(noteRow(ch, "[888]"))
        val fake2 = FakeChat()

        planner(db, fake2).run(ch)

        assertEquals(0, fake2.noteCalls)
        val notes = db.paraNoteDao().byChapterOnce(ch)
        assertEquals(1, notes.size)
        assertTrue(notes[0].promptVersion == NotePlanner.NOTE_VERSION)
        db.close()
    }

    // ---------- 11. 切详略档后旧卡失效重生成（档位拼进版本号） ----------

    @Test
    fun batch_detailChangeInvalidatesCache() = runBlocking {
        val db = db()
        val fake1 = FakeChat().apply { onNote = { _, _ -> noteTagged() } }
        val ch = seed(db, listOf(Triple(0, "EXPLAIN", null)))
        planner(db, fake1).run(ch)

        settings(db).saveDetailLevel("深入")
        val fake2 = FakeChat().apply { onNote = { _, _ -> noteTagged() } }
        val outcome = planner(db, fake2).run(ch)

        assertEquals("切档后旧卡失效，重新生成", 1, fake2.noteCalls)
        assertEquals(1, outcome.generated)
        val notes = db.paraNoteDao().byChapterOnce(ch)
        assertEquals(NotePlanner.noteVersion("深入"), notes[0].promptVersion)
        db.close()
    }

    // ---------- 12. 换讲解模型后旧卡失效重生成（缓存判定比较 model） ----------

    @Test
    fun batch_modelChangeInvalidatesCache() = runBlocking {
        val db = db()
        val fake1 = FakeChat().apply { onNote = { _, _ -> noteTagged() } }
        val ch = seed(db, listOf(Triple(0, "EXPLAIN", null)))
        planner(db, fake1).run(ch)

        // 换讲解档案（2026-11-15 多模型轮）：另立档案指派给讲解角色
        val repo = settings(db)
        repo.saveProfile(
            com.studyfriend.app.data.LlmProfile("note-prof", "讲解", "https://api.test/v1", "other-model"),
            "sk-test",
        )
        repo.saveAssign(repo.loadLlm().assign.copy(note = "note-prof"))
        val fake2 = FakeChat().apply { onNote = { _, _ -> noteTagged() } }
        val outcome = planner(db, fake2).run(ch)

        assertEquals("换模型后旧卡失效，重新生成", 1, fake2.noteCalls)
        val notes = db.paraNoteDao().byChapterOnce(ch)
        assertEquals("other-model", notes[0].model)
        db.close()
    }

    @Test
    fun groupUnit_contextNextUsesParagraphAfterGroupEnd() = runBlocking {        val db = db()
        val ch = seed(
            db,
            listOf(
                Triple(0, "SKIP", null),
                Triple(1, "GROUP", 1L),
                Triple(2, "GROUP", 1L),
                Triple(3, "SKIP", null),
            ),
        )
        val fake = FakeChat().apply { onNote = { _, _ -> noteTagged() } }

        planner(db, fake).run(ch)

        val userMsg = fake.requests.single().messages.last { it.role == "user" }.content
        assertTrue("GROUP 单元 context_next 应取组末后一段正文3，实际：$userMsg", userMsg.contains("\"context_next\":\"正文3"))
        assertFalse("GROUP 单元 context_next 不得错取组内第二段正文2", userMsg.contains("\"context_next\":\"正文2"))
        db.close()
    }

    // ---------- 13. 并发数跟设置走（2026-12-11 老板「最大并发可调」）----------

    @Test
    fun concurrencyFollowsSetting() = runBlocking {
        val db = db()
        val fake = FakeChat()
        val inFlight = java.util.concurrent.atomic.AtomicInteger(0)
        val peak = java.util.concurrent.atomic.AtomicInteger(0)
        fake.onNote = { _, _ ->
            val now = inFlight.incrementAndGet()
            peak.updateAndGet { m -> maxOf(m, now) }
            try {
                kotlinx.coroutines.delay(120) // 挂一下让多路真叠在一起：串行实现下峰值只可能是 1
                noteTagged()
            } finally {
                inFlight.decrementAndGet()
            }
        }
        settings(db).saveAiMaxConcurrency(4)
        val ch = seed(db, (0 until 4).map { Triple(it, "EXPLAIN", null) })

        val outcome = planner(db, fake).run(ch)

        assertEquals(4, outcome.generated)
        assertEquals("4 个单元 × 最大并发 4 → 峰值应 4 路同时在途", 4, peak.get())

        // 调回 1：全串联（旧行为），峰值在途只能是 1
        settings(db).saveAiMaxConcurrency(1)
        peak.set(0)
        val serial = planner(db, fake).run(ch, force = true)
        assertEquals(4, serial.generated)
        assertEquals("最大并发 1 = 全串联", 1, peak.get())
        db.close()
    }
}
