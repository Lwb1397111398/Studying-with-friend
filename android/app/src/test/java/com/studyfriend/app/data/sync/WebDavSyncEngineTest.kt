package com.studyfriend.app.data.sync

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.studyfriend.app.data.BackupManager
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.data.ai.FakeSecretStore
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.BookmarkEntity
import com.studyfriend.app.data.db.ChapterAssetEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.FigureEntity
import com.studyfriend.app.data.db.ParaMemoEntity
import com.studyfriend.app.data.db.ParaNoteEntity
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.QuizAttemptEntity
import com.studyfriend.app.data.db.ReadingStatEntity
import com.studyfriend.app.data.db.ReviewItemEntity
import com.studyfriend.app.data.db.StudyDatabase
import com.studyfriend.app.data.study.Fsrs
import com.studyfriend.app.data.study.ParaIdsCodec
import com.studyfriend.app.data.study.ReviewVerdict
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WebDavSyncEngineTest {

    private class FakeWebDavTransport : WebDavTransport {
        val dirs = linkedSetOf<String>()
        val files = linkedMapOf<String, ByteArray>()
        var putCount = 0
        var getCount = 0
        var figurePutCount = 0
        var figureGetCount = 0

        fun resetCounters() {
            putCount = 0
            getCount = 0
            figurePutCount = 0
            figureGetCount = 0
        }

        override suspend fun testConnection() = Unit

        override suspend fun ensureDir(relPath: String) {
            dirs += relPath.trim('/')
        }

        override suspend fun getBytes(relPath: String): ByteArray? {
            getCount++
            if (relPath.startsWith("figures/")) figureGetCount++
            return files[relPath]?.copyOf()
        }

        override suspend fun putBytes(relPath: String, bytes: ByteArray, contentType: String) {
            val parent = relPath.substringBeforeLast('/', "")
            assertTrue("上传前应先建目录：$parent（文件 $relPath）", parent.isEmpty() || parent in dirs)
            putCount++
            if (relPath.startsWith("figures/")) figurePutCount++
            files[relPath] = bytes.copyOf()
        }

        override suspend fun exists(relPath: String): Boolean = relPath in files

        override suspend fun delete(relPath: String) {
            files.remove(relPath)
        }
    }

    private lateinit var tempDir: File
    private lateinit var dirA: File
    private lateinit var dirB: File
    private lateinit var dbA: StudyDatabase
    private lateinit var dbB: StudyDatabase
    private lateinit var transport: FakeWebDavTransport
    private var clockMs = 1_700_000_000_000L

    private fun nextNow(): Long {
        clockMs += 1_000L
        return clockMs
    }

    private fun newInMemDb(): StudyDatabase = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        StudyDatabase::class.java,
    ).allowMainThreadQueries().build()

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("webdav_sync_test").toFile()
        dirA = File(tempDir, "deviceA").apply { mkdirs() }
        dirB = File(tempDir, "deviceB").apply { mkdirs() }
        dbA = newInMemDb()
        dbB = newInMemDb()
        transport = FakeWebDavTransport()
    }

    @After
    fun tearDown() {
        dbA.close()
        dbB.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun fullSyncDeviceAToB_remapsIdsPreservesFsrsAndTransfersFigures() = runBlocking {
        // 造 A 设备完整书库（包含自增 ID 占位干扰行以验证重映射不靠相等 ID）
        val dummyId = dbA.bookDao().insert(
            BookEntity(
                title = "占位书", author = "", sourceType = "TXT", filePath = "",
                status = DbValues.BOOK_IMPORTED, totalChapters = 0, overviewJson = null,
                createdAt = 1L, updatedAt = 1L,
            ),
        )
        assertTrue(dummyId > 0)

        val bookIdA = dbA.bookDao().insert(
            BookEntity(
                title = "合同法原理", author = "王教授", sourceType = "PDF", filePath = "/tmp/c.pdf",
                status = DbValues.BOOK_READY, totalChapters = 1, overviewJson = null,
                createdAt = 100L, updatedAt = 200L,
            ),
        )
        val chIdA = dbA.chapterDao().insertAll(
            listOf(
                ChapterEntity(
                    bookId = bookIdA, idx = 0, title = "第一章 合同成立",
                    readState = DbValues.READ_READING, gist = "要点概览",
                    keyTermsJson = "[{\"term\":\"要约\",\"plain\":\"订立合同的意思表示\"}]",
                    lastReadParaIdx = 1,
                ),
            ),
        )[0]
        dbA.bookDao().markReading(bookIdA, chIdA, 300L)

        // 先插 2 条占位段再插正经段落，刻意拉大 A/B 两机 paraId 偏移
        val pIdsA = dbA.paragraphDao().insertAll(
            listOf(
                ParagraphEntity(chapterId = chIdA, idx = 0, text = "要约是希望和他人订立合同的意思表示。", role = DbValues.ROLE_BODY, aiAction = DbValues.ACT_GROUP, why = "组讲"),
                ParagraphEntity(chapterId = chIdA, idx = 1, text = "承诺是受要约人同意要约的意思表示。", role = DbValues.ROLE_BODY, aiAction = DbValues.ACT_GROUP),
            ),
        )
        dbA.paragraphDao().updateAiAction(pIdsA[0], DbValues.ACT_GROUP, pIdsA[0], "组讲")
        dbA.paragraphDao().updateAiAction(pIdsA[1], DbValues.ACT_GROUP, pIdsA[0], null)

        dbA.paraNoteDao().insert(
            ParaNoteEntity(
                chapterId = chIdA,
                paraIds = ParaIdsCodec.encode(listOf(pIdsA[0], pIdsA[1])),
                title = "要约与承诺", friendly = "通俗大白话", analogy = "表白与答应",
                keyPointsJson = "[\"要约\",\"承诺\"]", memoryHook = "一发一收",
                questionsJson = null, model = "m", promptVersion = "v1", createdAt = 400L,
            ),
        )
        dbA.chapterAssetDao().upsert(
            ChapterAssetEntity(
                chapterId = chIdA, summaryMd = "# 总结", mindmapTree = "根\n\t支",
                mindmapJson = null, memoryMd = "记忆", chainMd = "串联", quizJson = "[]",
                model = "m", promptVersion = "v1", createdAt = 410L,
            ),
        )
        dbA.bookmarkDao().insert(BookmarkEntity(bookId = bookIdA, chapterId = chIdA, paraIdx = 1, preview = "承诺是受要约人", createdAt = 420L))
        dbA.paraMemoDao().insert(ParaMemoEntity(bookId = bookIdA, chapterId = chIdA, paraId = pIdsA[1], paraIdx = 1, quote = "承诺", text = "重点区分", createdAt = 430L, kind = ParaMemoEntity.KIND_NOTE))
        dbA.paraMemoDao().insert(ParaMemoEntity(bookId = bookIdA, chapterId = chIdA, paraId = pIdsA[0], paraIdx = 0, quote = "要约邀请", text = "", createdAt = 440L, kind = ParaMemoEntity.KIND_DOUBT))
        dbA.reviewItemDao().insertAll(
            listOf(
                ReviewItemEntity(
                    bookId = bookIdA, chapterId = chIdA, title = "第一章 合同成立",
                    intervalIdx = 5, dueAt = 999_000L, done = false,
                    fsrsState = DbValues.FSRS_STATE_REVIEW, fsrsStability = 4.2, fsrsDifficulty = 5.0, fsrsLastReviewAt = 450L,
                ),
            ),
        )
        dbA.readingStatDao().upsert(ReadingStatEntity(bookIdA, "2026-12-11", 20))

        // 写一张真 MD5 插图文件
        val imgBytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val imgMd5 = SyncBookKey.md5Hex(imgBytes)
        File(dirA, "figures/$bookIdA").apply { mkdirs() }
        File(dirA, "figures/$bookIdA/p1_f1.png").writeBytes(imgBytes)
        dbA.figureDao().insertAll(
            listOf(
                FigureEntity(
                    bookId = bookIdA, chapterId = chIdA, pageNo = 1, ordAfterPara = 0,
                    bboxY0 = 100f, seqNo = 1, file = "figures/$bookIdA/p1_f1.png",
                    width = 200, height = 100, format = "png", md5 = imgMd5, createdAt = 460L,
                ),
            ),
        )

        val engineA = WebDavSyncEngine(dbA, dirA, transport, syncFigures = true, nowProvider = ::nextNow)
        val reportA = engineA.sync()
        assertEquals(1, reportA.uploadedBooks)
        assertEquals(1, reportA.uploadedFigures)
        assertTrue(reportA.warnings.isEmpty())

        // 设备 B 全空首次同步下载
        val engineB = WebDavSyncEngine(dbB, dirB, transport, syncFigures = true, nowProvider = ::nextNow)
        val reportB = engineB.sync()
        assertEquals(1, reportB.downloadedBooks)
        assertEquals(1, reportB.downloadedFigures)

        // 验证 B 端数据完整落库且 ID 已精准重映射
        val booksB = dbB.backupDao().allBooks()
        assertEquals(1, booksB.size)
        val bookB = booksB.single()
        assertEquals("合同法原理", bookB.title)
        val chB = dbB.chapterDao().byBook(bookB.id).single()
        assertEquals(chB.id, bookB.lastReadChapterId)
        assertEquals(1, chB.lastReadParaIdx)

        val parasB = dbB.paragraphDao().byChapter(chB.id)
        assertEquals(2, parasB.size)
        assertEquals(parasB[0].id, parasB[0].groupId)
        assertEquals(parasB[0].id, parasB[1].groupId)

        val noteB = dbB.paraNoteDao().byChapterOnce(chB.id).single()
        assertEquals(listOf(parasB[0].id, parasB[1].id), ParaIdsCodec.decode(noteB.paraIds))

        val memosB = dbB.backupDao().allParaMemos()
        assertEquals(2, memosB.size)
        val noteMemoB = memosB.first { it.kind == ParaMemoEntity.KIND_NOTE }
        assertEquals(parasB[1].id, noteMemoB.paraId)

        val reviewB = dbB.backupDao().allReviewItems().single()
        assertEquals(4.2, reviewB.fsrsStability ?: 0.0, 1e-6)
        assertEquals(20, dbB.readingStatDao().minutesOnDay("2026-12-11"))

        val figB = dbB.figureDao().byBookOnce(bookB.id).single()
        val figFileB = File(dirB, figB.file)
        assertTrue(figFileB.exists())
        assertArrayEquals(imgBytes, figFileB.readBytes())
    }

    @Test
    fun concurrentEditsBetweenAAndB_mergeWithoutLossAndSubsequentSyncIsNoop() = runBlocking {
        // 先让 A 同步一本书到 B
        val bookA = dbA.bookDao().insert(
            BookEntity(
                title = "并发测试书", author = "作者", sourceType = "TXT", filePath = "",
                status = DbValues.BOOK_READY, totalChapters = 1, overviewJson = null,
                createdAt = 100L, updatedAt = 200L,
            ),
        )
        val chA = dbA.chapterDao().insertAll(
            listOf(ChapterEntity(bookId = bookA, idx = 0, title = "第一章", readState = DbValues.READ_NOT, gist = null, keyTermsJson = null)),
        )[0]
        val parasA = dbA.paragraphDao().insertAll(
            listOf(
                ParagraphEntity(chapterId = chA, idx = 0, text = "第一段内容", role = DbValues.ROLE_BODY),
                ParagraphEntity(chapterId = chA, idx = 1, text = "第二段内容", role = DbValues.ROLE_BODY),
            ),
        )
        dbA.reviewItemDao().insertAll(
            listOf(ReviewItemEntity(bookId = bookA, chapterId = chA, title = "第一章", intervalIdx = 0, dueAt = 1000L)),
        )

        val engineA = WebDavSyncEngine(dbA, dirA, transport, nowProvider = ::nextNow)
        val engineB = WebDavSyncEngine(dbB, dirB, transport, nowProvider = ::nextNow)
        engineA.sync()
        engineB.sync()

        val bookB = dbB.backupDao().allBooks().single()
        val chB = dbB.chapterDao().byBook(bookB.id).single()
        val parasB = dbB.paragraphDao().byChapter(chB.id)
        val itemB = dbB.backupDao().allReviewItems().single()

        // 并发改动：A 新增书签 + 读 20 分钟；B 推进阅读状态 + 新增批注 + 复习 FSRS + 读 15 分钟
        dbA.bookmarkDao().insert(BookmarkEntity(bookId = bookA, chapterId = chA, paraIdx = 0, preview = "第一段", createdAt = 500L))
        dbA.readingStatDao().addMinutes(bookA, "2026-12-11", 20)

        dbB.chapterDao().updateReadState(chB.id, DbValues.READ_DONE)
        dbB.chapterDao().updateLastReadPara(chB.id, 1)
        dbB.paraMemoDao().insert(ParaMemoEntity(bookId = bookB.id, chapterId = chB.id, paraId = parasB[1].id, paraIdx = 1, quote = "第二段", text = "B的批注", createdAt = 600L))
        val adv = Fsrs.review(itemB, ReviewVerdict.REMEMBER, nextNow())
        dbB.reviewItemDao().markResult(
            itemB.id, adv.intervalDays, adv.dueAt, false,
            adv.state, adv.stability, adv.difficulty, adv.lastReviewAt,
        )
        dbB.readingStatDao().addMinutes(bookB.id, "2026-12-11", 15)

        // 先 A 后 B，再 A 同步收口
        engineA.sync()
        engineB.sync()
        engineA.sync()

        // 验证两端都拥有书签 + B 的批注 + DONE 状态 + 35 分钟总时长 + FSRS 推进
        assertEquals(1, dbA.backupDao().allBookmarks().size)
        assertEquals(1, dbB.backupDao().allBookmarks().size)
        assertEquals("B的批注", dbA.backupDao().allParaMemos().single().text)
        assertEquals(DbValues.READ_DONE, dbA.chapterDao().byIdOnce(chA)!!.readState)
        assertEquals(1, dbA.chapterDao().byIdOnce(chA)!!.lastReadParaIdx)
        assertEquals(35, dbA.readingStatDao().minutesOnDay("2026-12-11"))
        assertEquals(35, dbB.readingStatDao().minutesOnDay("2026-12-11"))
        assertNotNull(dbA.backupDao().allReviewItems().single().fsrsLastReviewAt)

        // 幂等性验证：紧接着再次同步应只拉 manifest.json，0 PUT 0 书籍文件 GET
        transport.resetCounters()
        val rIdem = engineB.sync()
        assertEquals(0, rIdem.uploadedBooks)
        assertEquals(0, rIdem.downloadedBooks)
        assertEquals(0, transport.putCount)
        // 仅 1 次 GET manifest.json
        assertEquals(1, transport.getCount)
    }

    @Test
    fun deletionsPropagateAcrossDevicesViaTombstones() = runBlocking {
        val bookA = dbA.bookDao().insert(
            BookEntity(
                title = "删书测试", author = "", sourceType = "TXT", filePath = "",
                status = DbValues.BOOK_READY, totalChapters = 1, overviewJson = null,
                createdAt = 100L, updatedAt = 200L,
            ),
        )
        val chA = dbA.chapterDao().insertAll(
            listOf(ChapterEntity(bookId = bookA, idx = 0, title = "章1", readState = DbValues.READ_NOT, gist = null, keyTermsJson = null)),
        )[0]
        dbA.paragraphDao().insertAll(listOf(ParagraphEntity(chapterId = chA, idx = 0, text = "段落内容", role = DbValues.ROLE_BODY)))
        val bmIdA = dbA.bookmarkDao().insert(BookmarkEntity(bookId = bookA, chapterId = chA, paraIdx = 0, preview = "段落", createdAt = 250L))

        val engineA = WebDavSyncEngine(dbA, dirA, transport, nowProvider = ::nextNow)
        val engineB = WebDavSyncEngine(dbB, dirB, transport, nowProvider = ::nextNow)
        engineA.sync()
        engineB.sync()
        assertEquals(1, dbB.backupDao().allBookmarks().size)

        // A 删除书签并同步 -> B 同步后书签消失
        dbA.bookmarkDao().delete(bmIdA)
        engineA.sync()
        engineB.sync()
        assertTrue(dbB.backupDao().allBookmarks().isEmpty())

        // A 删除整本书并同步 -> B 同步后书本也被删除
        dbA.bookDao().delete(dbA.bookDao().get(bookA)!!)
        engineA.sync()
        val repB = engineB.sync()
        assertEquals(1, repB.deletedLocalBooks)
        assertTrue(dbB.backupDao().allBooks().isEmpty())
    }

    @Test
    fun webDavPasswordIsEncryptedAndExcludedFromBackup() = runBlocking {
        val store = FakeSecretStore()
        val repo = SettingsRepository(dbA, store)
        repo.saveWebDavConfig(
            serverUrl = WebDavConfig.JIANGUOYUN_URL,
            username = "test@example.com",
            passwordPlain = "app-secret-123",
            remoteDir = "StudyFriend",
            syncFigures = true,
        )

        val cfg = repo.loadWebDavConfig()
        assertTrue(cfg.isConfigured)
        assertEquals("app-secret-123", repo.decryptWebDavPasswordOrNull())
        val rawEnc = dbA.settingDao().get(SettingsRepository.KEY_WEBDAV_PASS_ENC)?.value
        assertNotNull(rawEnc)
        assertFalse("密码不得明文落库", rawEnc!!.contains("app-secret-123"))

        // BackupManager 导出不包含 _enc 键；恢复其他备份后本机 WebDAV 密码仍完好保留
        val bm = BackupManager(dbA, dirA)
        val exported = ByteArrayOutputStream().use { out ->
            runBlocking { bm.exportTo(out) }
            out.toString(Charsets.UTF_8.name())
        }
        assertFalse(exported.contains("webdav_password_enc"))
        assertFalse(exported.contains("app-secret-123"))

        // 用空设置备份恢复后再查：加密密码依然健在
        val emptyBackup = ByteArrayOutputStream().use { out ->
            runBlocking { BackupManager(dbB, dirB).exportTo(out) }
            out.toByteArray()
        }
        bm.restoreFrom(ByteArrayInputStream(emptyBackup))
        assertEquals("app-secret-123", repo.decryptWebDavPasswordOrNull())
    }

    @Test
    fun syncV15Fields_subjectDoubtResolveQaAndRecallsRoundtripAndMerge() = runBlocking {
        val bookA = dbA.bookDao().insert(
            BookEntity(
                title = "物理导论", author = "费曼", sourceType = DbValues.SRC_MD, filePath = "",
                status = DbValues.BOOK_READY, totalChapters = 1, overviewJson = null,
                createdAt = 100L, updatedAt = 200L, subject = DbValues.SUBJECT_STEM,
            ),
        )
        val chA = dbA.chapterDao().insertAll(
            listOf(ChapterEntity(bookId = bookA, idx = 0, title = "量子力学基础", readState = DbValues.READ_NOT, gist = null, keyTermsJson = null)),
        )[0]
        val parasA = dbA.paragraphDao().insertAll(
            listOf(ParagraphEntity(chapterId = chA, idx = 0, text = "波函数描述概率幅。", role = DbValues.ROLE_BODY)),
        )
        val doubtAId = dbA.paraMemoDao().insert(
            ParaMemoEntity(
                bookId = bookA, chapterId = chA, paraId = parasA[0], paraIdx = 0,
                quote = "概率幅", text = "与概率密度的差别", createdAt = 300L, kind = ParaMemoEntity.KIND_DOUBT,
            ),
        )
        dbA.qaHistoryDao().insert(
            com.studyfriend.app.data.db.QaHistoryEntity(
                bookId = bookA, chapterId = chA, chapterTitle = "量子力学基础",
                question = "能直接相加吗", answer = "概率幅可直接叠加", createdAt = 400L,
                quote = "波函数描述概率幅", myGuess = "猜是平方相加",
            ),
        )
        dbA.recallRecordDao().insert(
            com.studyfriend.app.data.db.RecallRecordEntity(
                bookId = bookA, chapterId = chA, recallText = "复数幅度的模平方是概率",
                score = 90, grade = DbValues.RECALL_GOOD, createdAt = 500L,
            ),
        )

        val engineA = WebDavSyncEngine(dbA, dirA, transport, nowProvider = ::nextNow)
        val engineB = WebDavSyncEngine(dbB, dirB, transport, nowProvider = ::nextNow)
        engineA.sync()
        engineB.sync()

        val bookB = dbB.backupDao().allBooks().single()
        assertEquals(DbValues.SUBJECT_STEM, bookB.subject)
        val qaB = dbB.backupDao().allQaHistory().single()
        assertEquals("波函数描述概率幅", qaB.quote)
        assertEquals("猜是平方相加", qaB.myGuess)
        assertEquals(90, dbB.recallRecordDao().allOnce().single().score)

        // B 销账该存疑并保存 AI 解答 + 新增复述记录，同步后 A 应同步更新
        val doubtB = dbB.backupDao().allParaMemos().single()
        dbB.studyLoopDao().resolveDoubt(doubtB.id, true, 900L, "概率幅为复数可直接叠加")
        val chB = dbB.chapterDao().byBook(bookB.id).single()
        dbB.recallRecordDao().insert(
            com.studyfriend.app.data.db.RecallRecordEntity(
                bookId = bookB.id, chapterId = chB.id, recallText = "第二次复述",
                score = 85, grade = DbValues.RECALL_GOOD, createdAt = 950L,
            ),
        )

        engineB.sync()
        engineA.sync()

        val updatedDoubtA = dbA.studyLoopDao().memoById(doubtAId)!!
        assertTrue(updatedDoubtA.resolved)
        assertEquals(900L, updatedDoubtA.resolvedAt)
        assertEquals("概率幅为复数可直接叠加", updatedDoubtA.aiAnswer)
        assertEquals(2, dbA.recallRecordDao().allOnce().size)
    }
}
