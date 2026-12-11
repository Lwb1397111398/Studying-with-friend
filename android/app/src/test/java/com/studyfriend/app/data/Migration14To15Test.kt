package com.studyfriend.app.data

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.studyfriend.app.data.db.AiUsageEntity
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.FtsTokenizer
import com.studyfriend.app.data.db.MIGRATIONS
import com.studyfriend.app.data.db.MIGRATION_14_15
import com.studyfriend.app.data.db.RecallRecordEntity
import com.studyfriend.app.data.db.SearchFtsEntity
import com.studyfriend.app.data.db.StudyDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** v14 -> v15 迁移与全要素 FTS4 检索测试（含全链路 v1 -> v15） */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Migration14To15Test {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        StudyDatabase::class.java.canonicalName,
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun migrate14To15_preservesExistingDataAndBackfillsDefaults() {
        val dbName = "migration-test-1415.db"
        helper.createDatabase(dbName, 14).use { v14 ->
            v14.execSQL(
                "INSERT INTO books (id, title, author, sourceType, filePath, status, totalChapters, createdAt, updatedAt) " +
                    "VALUES (1, '民法物权', '王泽鉴', 'TXT', '', 'READY', 1, 1000, 1000)",
            )
            v14.execSQL(
                "INSERT INTO chapters (id, bookId, idx, title, readState, level, parentOrder, calibrated, lastReadParaIdx) " +
                    "VALUES (10, 1, 0, '第一章 所有权', 'READING', 1, 0, 1, 2)",
            )
            v14.execSQL(
                "INSERT INTO review_items (id, bookId, chapterId, title, intervalIdx, dueAt, done, itemType, fsrsState) " +
                    "VALUES (20, 1, 10, '第一章 所有权', 3, 2000, 0, 'CHAPTER', 2)",
            )
            v14.execSQL(
                "INSERT INTO qa_history (id, bookId, chapterId, chapterTitle, question, answer, createdAt) " +
                    "VALUES (30, 1, 10, '第一章 所有权', '何为占有改定？', '观念交付方式之一。', 3000)",
            )
            v14.execSQL(
                "INSERT INTO para_memos (id, bookId, chapterId, paraId, paraIdx, quote, text, createdAt, kind) " +
                    "VALUES (40, 1, 10, 100, 0, '善意取得之构成', '先记下不懂之处', 4000, 'doubt')",
            )
        }

        helper.runMigrationsAndValidate(dbName, 15, true, MIGRATION_14_15).use { v15 ->
            v15.query("SELECT subject FROM books WHERE id = 1").use { cur ->
                assertTrue(cur.moveToFirst())
                assertEquals(DbValues.SUBJECT_LAW, cur.getString(0))
            }
            v15.query("SELECT refKey FROM review_items WHERE id = 20").use { cur ->
                assertTrue(cur.moveToFirst())
                assertEquals("", cur.getString(0))
            }
            v15.query("SELECT quote, myGuess FROM qa_history WHERE id = 30").use { cur ->
                assertTrue(cur.moveToFirst())
                assertEquals("", cur.getString(0))
                assertEquals("", cur.getString(1))
            }
            v15.query("SELECT resolved, resolvedAt, aiAnswer FROM para_memos WHERE id = 40").use { cur ->
                assertTrue(cur.moveToFirst())
                assertEquals(0, cur.getInt(0))
                assertTrue(cur.isNull(1))
                assertTrue(cur.isNull(2))
            }
            // 验证新表可写可读
            v15.execSQL(
                "INSERT INTO recall_records (bookId, chapterId, recallText, score, grade, coveredJson, missedJson, feedback, createdAt) " +
                    "VALUES (1, 10, '复述要点', 80, 'GOOD', '[\"要点1\"]', '[]', '不错', 5000)",
            )
            v15.execSQL(
                "INSERT INTO ai_usage_logs (profileId, profileName, model, source, promptTokens, completionTokens, totalTokens, costCny, createdAt) " +
                    "VALUES ('p1', '主力', 'deepseek-chat', '随手问', 100, 50, 150, 0.001, 5100)",
            )
            v15.execSQL(
                "INSERT INTO search_fts (bookId, chapterId, paraIdx, elemType, targetId, bookTitle, title, snippet, tokens) " +
                    "VALUES (1, 10, 0, 'PARA', 100, '民法物权', '第一章 所有权', '善意取得之构成', '善 意 取 得 之 构 成')",
            )
            v15.query("SELECT COUNT(*) FROM recall_records").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
            }
            v15.query("SELECT COUNT(*) FROM ai_usage_logs").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
            }
            v15.query("SELECT bookTitle FROM search_fts WHERE search_fts MATCH '\"善 意 取 得\"'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("民法物权", c.getString(0))
            }
        }
    }

    @Test
    fun migrate1To15_fullChainValidates() {
        val dbName = "migration-test-1-to-15.db"
        helper.createDatabase(dbName, 1).close()
        helper.runMigrationsAndValidate(dbName, 15, true, *MIGRATIONS).close()
    }

    @Test
    fun fts4Search_matchesChineseStatuteAndAsciiTokens_andRecallUsageDaosWork() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            StudyDatabase::class.java,
        ).allowMainThreadQueries().build()
        try {
            val b1 = db.bookDao().insert(
                BookEntity(
                    title = "民法物权", author = "王泽鉴", sourceType = "TXT", filePath = "",
                    status = "READY", totalChapters = 1, overviewJson = null,
                    createdAt = 1000L, updatedAt = 1000L, subject = DbValues.SUBJECT_LAW,
                ),
            )
            val c1 = db.chapterDao().insertAll(
                listOf(ChapterEntity(bookId = b1, idx = 0, title = "善意取得", readState = "NOT_READ", gist = null, keyTermsJson = null)),
            )[0]

            db.searchFtsDao().insertAll(
                listOf(
                    SearchFtsEntity(
                        bookId = b1, chapterId = c1, paraIdx = 3, elemType = "PARA", targetId = 11L,
                        bookTitle = "民法物权", title = "善意取得",
                        snippet = "依据民法典第311条，无权处分人将不动产转让给受让人……",
                        tokens = FtsTokenizer.tokenizeJoined("善意取得 民法典第311条 无权处分 FSRS 算法"),
                    ),
                    SearchFtsEntity(
                        bookId = b1, chapterId = c1, paraIdx = 0, elemType = "DOUBT", targetId = 22L,
                        bookTitle = "民法物权", title = "存疑：占有辅助人",
                        snippet = "占有辅助人与占有改定如何区分",
                        tokens = FtsTokenizer.tokenizeJoined("存疑 占有辅助人 占有改定"),
                    ),
                ),
            )

            val q1 = FtsTokenizer.buildMatchQuery("善意取得")!!
            assertEquals(1, db.searchFtsDao().searchAll(q1).size)
            val qStatute = FtsTokenizer.buildMatchQuery("第311条")!!
            assertEquals(3, db.searchFtsDao().searchAll(qStatute).single().paraIdx)
            val qMulti = FtsTokenizer.buildMatchQuery("无权处分 第311条")!!
            assertEquals(1, db.searchFtsDao().searchAll(qMulti).size)
            val qAscii = FtsTokenizer.buildMatchQuery("fsr")!!
            assertEquals(1, db.searchFtsDao().searchAll(qAscii).size)
            val qNone = FtsTokenizer.buildMatchQuery("不存在的关键词")!!
            assertTrue(db.searchFtsDao().searchAll(qNone).isEmpty())

            db.recallRecordDao().insert(
                RecallRecordEntity(
                    bookId = b1, chapterId = c1, recallText = "无权处分且受让人善意",
                    score = 88, grade = DbValues.RECALL_GOOD,
                    coveredJson = "[\"无权处分\"]", missedJson = "[\"合理价格\"]",
                    feedback = "主线清晰", createdAt = 2000L,
                ),
            )
            assertEquals(88, db.recallRecordDao().latestByChapter(c1)?.score)
            assertEquals(88.0, db.recallRecordDao().avgScoreAll() ?: 0.0, 0.01)

            db.aiUsageDao().insert(
                AiUsageEntity(
                    profileId = "p1", profileName = "主力", model = "m1", source = "随手问",
                    promptTokens = 1200, completionTokens = 300, totalTokens = 1500,
                    costCny = 0.0045, createdAt = 3000L,
                ),
            )
            val sum = db.aiUsageDao().summaryOnce()
            assertEquals(1, sum.calls)
            assertEquals(1500L, sum.totalTokens)
            assertEquals(0.0045, sum.totalCostCny, 1e-6)
            assertNull(FtsTokenizer.buildMatchQuery("   "))
        } finally {
            db.close()
        }
    }
}
