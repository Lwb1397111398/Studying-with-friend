package com.studyfriend.app.data.study

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.studyfriend.app.data.BookRepository
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.FakeSecretStore
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.ChapterAssetEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.ParaMemoEntity
import com.studyfriend.app.data.db.ParaNoteEntity
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.QaHistoryEntity
import com.studyfriend.app.data.db.ReviewItemEntity
import com.studyfriend.app.data.db.StudyDatabase
import com.studyfriend.app.data.export.NotesExporter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** 第 3 期学习闭环端到端集成测试 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LearningLoopIntegrationTest {

    private fun ctx(): Context = ApplicationProvider.getApplicationContext()

    private fun db(): StudyDatabase = Room.inMemoryDatabaseBuilder(ctx(), StudyDatabase::class.java)
        .allowMainThreadQueries()
        .build()

    @Test
    fun doubtBatchAndResolveFlow_persistsConcreteQuestionAiAnswerAndClearsUnresolved() = runBlocking {
        val d = db()
        try {
            val settings = SettingsRepository(d, FakeSecretStore())
            settings.seedMainProfile("https://api.example.com/v1", "m-test", 0.3, "sk-test")

            val bId = d.bookDao().insert(
                BookEntity(
                    title = "民法总则", author = "王泽鉴", sourceType = "TXT", filePath = "",
                    status = DbValues.BOOK_READY, totalChapters = 1, overviewJson = null,
                    createdAt = 100L, updatedAt = 100L, subject = DbValues.SUBJECT_LAW,
                ),
            )
            val chId = d.chapterDao().insertAll(
                listOf(ChapterEntity(bookId = bId, idx = 0, title = "第一章 法律行为", readState = "READ", gist = null, keyTermsJson = null)),
            )[0]
            val pId = d.paragraphDao().insertAll(
                listOf(ParagraphEntity(chapterId = chId, idx = 0, text = "善意取得需要无权处分与合理对价。", role = DbValues.ROLE_BODY, aiAction = DbValues.ACT_EXPLAIN)),
            )[0]

            val m1 = d.paraMemoDao().insert(
                ParaMemoEntity(
                    bookId = bId, chapterId = chId, paraId = pId, paraIdx = 0,
                    quote = "无权处分", text = "为什么善意取得不适用于盗赃物？",
                    createdAt = 1000L, kind = ParaMemoEntity.KIND_DOUBT,
                ),
            )
            val m2 = d.paraMemoDao().insert(
                ParaMemoEntity(
                    bookId = bId, chapterId = chId, paraId = pId, paraIdx = 0,
                    quote = "合理对价", text = "低价转让一定不构成本条吗？",
                    createdAt = 1100L, kind = ParaMemoEntity.KIND_DOUBT,
                ),
            )

            val answers = DoubtBatchAssistant.askBatch(
                settings = settings,
                context = ctx(),
                items = d.studyLoopDao().unresolvedDoubtsByBookOnce(bId).map {
                    DoubtBatchAssistant.DoubtItem(it.id, "民法总则", "第一章 法律行为", it.quote, it.text)
                },
                chatTextFn = { _, _ ->
                    """
                    <解答 id="$m1">盗赃物原则上适用回复请求权保护原所有权人，不直接发生善意取得。</解答>
                    <解答 id="$m2">需结合市场行情判断是否明显不合理低价。</解答>
                    """.trimIndent()
                },
            )
            assertEquals(2, answers.size)

            val loopDao = d.studyLoopDao()
            answers.forEach { (id, ans) -> loopDao.saveDoubtAnswer(id, ans) }
            loopDao.resolveDoubt(m1, true, 2000L, answers[m1])

            val unresolved = loopDao.unresolvedDoubtsByBookOnce(bId)
            assertEquals(listOf(m2), unresolved.map { it.id })
            val resolvedMemo = loopDao.memoById(m1)!!
            assertTrue(resolvedMemo.resolved)
            assertTrue(resolvedMemo.aiAnswer!!.contains("盗赃物"))
            assertEquals(2, loopDao.allDoubtsWithBookOnce().size)
        } finally {
            d.close()
        }
    }

    @Test
    fun recallAndWrongFsrsBidirectionalSync_closesLoopAcrossTables() = runBlocking {
        val d = db()
        try {
            val repo = BookRepository(d, null)
            val now = 1_700_000_000_000L
            val bId = d.bookDao().insert(
                BookEntity(
                    title = "刑法学", author = "张明楷", sourceType = "TXT", filePath = "",
                    status = DbValues.BOOK_READY, totalChapters = 1, overviewJson = null,
                    createdAt = now, updatedAt = now,
                ),
            )
            val chId = d.chapterDao().insertAll(
                listOf(ChapterEntity(bookId = bId, idx = 0, title = "正当防卫", readState = "READ", gist = "防卫过当", keyTermsJson = null)),
            )[0]
            d.reviewItemDao().insertAll(
                listOf(ReviewItemEntity(bookId = bId, chapterId = chId, title = "正当防卫", intervalIdx = 0, dueAt = now)),
            )

            // 1. 合书复述：2 个答到 + 0 个漏点 -> score=100, RECALL_GOOD -> 推进章节 FSRS
            val rec = repo.saveRecallResultAndSyncFsrs(
                bookId = bId,
                chapterId = chId,
                recallText = "主张：正当防卫不负刑责；支撑：紧迫不法侵害。",
                result = QuizJudgeResult(covered = listOf("紧迫侵害", "不负刑责"), missing = emptyList(), advice = "结构完整"),
                nowMs = now,
            )
            assertEquals(100, rec.score)
            assertEquals(DbValues.RECALL_GOOD, rec.grade)
            assertEquals(1, d.recallRecordDao().countAll())
            val chapAfterRecall = d.reviewItemDao().activeChapterItem(chId)!!
            assertTrue("合书复述后章节复习应顺延至未来", chapAfterRecall.dueAt > now)

            // 2. 自测答错 -> 同时进入 quiz_attempts 与 ITEM_WRONG 到期复习
            repo.recordQuizOutcomeAndSyncFsrs(
                bookId = bId, chapterId = chId, chapterTitle = "正当防卫",
                qIndex = 0, questionText = "防卫过当如何承担责任？",
                answer = "全额免责", verdict = "WRONG", feedback = "应减轻或免除",
                nowMs = now,
            )
            val wrongItem = d.studyLoopDao().reviewItemByChapterRef(chId, "q:0")
            assertNotNull(wrongItem)
            assertFalse(wrongItem!!.done)
            assertEquals(DbValues.ITEM_WRONG, wrongItem.itemType)
            assertEquals(1, d.quizAttemptDao().wrongLatest().count { it.verdict == "WRONG" })

            // 3. 在今日复习完成该 ITEM_WRONG (REMEMBER) -> ITEM_WRONG 销账 + 错题本清零
            val adv = Fsrs.review(wrongItem, ReviewVerdict.REMEMBER, now + 10_000L)
            repo.completeWrongReviewItemAndSyncAttempt(wrongItem, adv, ReviewVerdict.REMEMBER, nowMs = now + 10_000L)
            assertTrue(d.studyLoopDao().reviewItemByChapterRef(chId, "q:0")!!.done)
            assertTrue(latestWrongAttempts(d.quizAttemptDao().wrongLatest()).isEmpty())

            // 4. 再次答错，然后在错题本内直接重测答对 -> 双向反向同步 ITEM_WRONG.done=true
            repo.recordQuizOutcomeAndSyncFsrs(
                bookId = bId, chapterId = chId, chapterTitle = "正当防卫",
                qIndex = 1, questionText = "特殊防卫的适用条件？",
                answer = "任意犯罪", verdict = "PARTIAL", nowMs = now + 20_000L,
            )
            assertFalse(d.studyLoopDao().reviewItemByChapterRef(chId, "q:1")!!.done)
            repo.recordQuizOutcomeAndSyncFsrs(
                bookId = bId, chapterId = chId, chapterTitle = "正当防卫",
                qIndex = 1, questionText = "特殊防卫的适用条件？",
                answer = "行凶杀人等严重危及人身安全的暴力犯罪", verdict = "CORRECT", nowMs = now + 30_000L,
            )
            assertTrue(d.studyLoopDao().reviewItemByChapterRef(chId, "q:1")!!.done)
        } finally {
            d.close()
        }
    }

    @Test
    fun legalIndexFtsSearchTermComparisonAndFullNotesExport_allWorkTogether() = runBlocking {
        val d = db()
        val exportRoot = File(ctx().cacheDir, "loop_export_test").apply { mkdirs() }
        try {
            val b1 = d.bookDao().insert(
                BookEntity(
                    title = "物权法精义", author = "崔建远", sourceType = "TXT", filePath = "",
                    status = DbValues.BOOK_READY, totalChapters = 1,
                    overviewJson = OverviewCodec.encode(
                        OverviewPayload("全书聚焦物权变动公示公信", "物权法\n\t善意取得", "公示到公信", OverviewCodec.VERSION, "m", 10L),
                    ),
                    createdAt = 10L, updatedAt = 10L, subject = DbValues.SUBJECT_LAW,
                ),
            )
            val b2 = d.bookDao().insert(
                BookEntity(
                    title = "合同法原理", author = "韩世远", sourceType = "TXT", filePath = "",
                    status = DbValues.BOOK_READY, totalChapters = 1, overviewJson = null,
                    createdAt = 20L, updatedAt = 20L, subject = DbValues.SUBJECT_HUMANITIES,
                ),
            )
            val c1 = d.chapterDao().insertAll(
                listOf(
                    ChapterEntity(
                        bookId = b1, idx = 0, title = "所有权取得", readState = "READ",
                        gist = "善意取得规则",
                        keyTermsJson = """[{"term":"善意取得","plain":"买受人善意支付对价取得所有权"}]""",
                    ),
                ),
            )[0]
            val c2 = d.chapterDao().insertAll(
                listOf(
                    ChapterEntity(
                        bookId = b2, idx = 0, title = "无权处分合同", readState = "READ",
                        gist = "无权处分效力",
                        keyTermsJson = """[{"term":"善意取得","plain":"侧重物权变动与合同效力的区分"},{"term":"善意取得制度","plain":"扩展讨论"}]""",
                    ),
                ),
            )[0]

            val p1Ids = d.paragraphDao().insertAll(
                listOf(
                    ParagraphEntity(chapterId = c1, idx = 0, text = "依据《民法典》第311条，无处分权人转让不动产或者动产的。", role = DbValues.ROLE_BODY, aiAction = DbValues.ACT_EXPLAIN),
                    ParagraphEntity(chapterId = c1, idx = 1, text = "如(2021)最高法民终123号及《张三诉李四案》，第577条亦涉违约责任。", role = DbValues.ROLE_BODY, aiAction = DbValues.ACT_EXPLAIN),
                ),
            )
            d.paraNoteDao().insert(
                ParaNoteEntity(
                    chapterId = c1, paraIds = "[${p1Ids[0]}]", title = "善意取得核心",
                    friendly = "无权处分但受让人善意且已登记交付即可取得物权。", analogy = "好比二手书市",
                    keyPointsJson = "[]", memoryHook = null, questionsJson = "[]",
                    model = "m", promptVersion = "v2", createdAt = 100L,
                ),
            )
            d.paraMemoDao().insert(
                ParaMemoEntity(
                    bookId = b1, chapterId = c1, paraId = p1Ids[0], paraIdx = 0,
                    quote = "第311条", text = "这里善意判断以何时为准？", createdAt = 110L,
                    kind = ParaMemoEntity.KIND_DOUBT, resolved = true, resolvedAt = 120L, aiAnswer = "以交付或登记时为准。",
                ),
            )
            d.chapterAssetDao().upsert(
                ChapterAssetEntity(
                    chapterId = c1, summaryMd = "围绕物权善意取得展开。",
                    mindmapTree = "所有权\n\t善意取得", mindmapJson = "{}", memoryMd = "三要件口诀",
                    chainMd = "无权处分→善意→公示", quizJson = """[{"type":"RECALL","q":"善意取得三要件？","a":"善意、合理价格、交付/登记","explain":"民法典311"}]""",
                    model = "m", promptVersion = "v1", createdAt = 130L,
                ),
            )
            d.qaHistoryDao().insert(
                QaHistoryEntity(
                    bookId = b1, chapterId = c1, chapterTitle = "所有权取得",
                    question = "动产和不动产公示一致吗", answer = "动产看交付，不动产看登记。", createdAt = 140L,
                    quote = "第311条", myGuess = "应该看登记和交付",
                ),
            )

            // 1. 法条/案例索引（含条文跨段继承《民法典》）
            val legal = LegalIndex.extractForBook(d, b1)
            assertTrue(legal.any { it.citation.contains("民法典") && it.citation.contains("311") })
            assertTrue(legal.any { it.citation.contains("577") && it.citation.contains("民法典") })
            assertTrue(legal.any { it.kind == LegalIndex.Kind.CASE && it.citation.contains("最高法民终123号") })

            // 2. 全要素 FTS 搜索（命中批注/问答/正文）
            val hits = SearchFtsIndexer.search(d, "交付", bookId = null, ensureIndexed = true)
            assertTrue(hits.any { it.elemType == SearchFtsIndexer.ELEM_NOTE })
            assertTrue(hits.any { it.elemType == SearchFtsIndexer.ELEM_DOUBT })
            assertTrue(hits.any { it.elemType == SearchFtsIndexer.ELEM_QA })

            // 3. 跨书同词对照
            val compared = TermComparison.compareAcrossBooks(d, "善意取得")
            assertEquals(3, compared.size)
            assertTrue(compared[0].exactMatch)
            assertEquals(2, compared.map { it.bookId }.distinct().size)

            // 4. 完整笔记导出
            val book1 = d.bookDao().get(b1)!!
            val exported = NotesExporter.build(d, book1, exportRoot)
            assertTrue(exported.hasContent)
            val md = exported.file!!.readText()
            assertTrue(md.contains("## 全书总览"))
            assertTrue(md.contains("### 章末总结"))
            assertTrue(md.contains("### 思维导图"))
            assertTrue(md.contains("[存疑·已弄懂]"))
            assertTrue(md.contains("AI 解答：以交付或登记时为准"))
        } finally {
            exportRoot.deleteRecursively()
            d.close()
        }
    }
}
