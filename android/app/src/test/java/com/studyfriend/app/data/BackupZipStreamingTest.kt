package com.studyfriend.app.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.FigureEntity
import com.studyfriend.app.data.db.ParaNoteEntity
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.ReviewItemEntity
import com.studyfriend.app.data.db.ReviewLogEntity
import com.studyfriend.app.data.db.SettingEntity
import com.studyfriend.app.data.db.StudyDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** 第 4 期流式 ZIP v2 备份/恢复与跨机安全单元测试 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupZipStreamingTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private val dbExecutor = Executors.newSingleThreadExecutor()

    private fun db(): StudyDatabase = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        StudyDatabase::class.java,
    )
        .setQueryExecutor(dbExecutor)
        .setTransactionExecutor(dbExecutor)
        .allowMainThreadQueries()
        .build()

    private fun book(title: String = "刑法总论") = BookEntity(
        title = title,
        author = "作者",
        sourceType = "PDF",
        filePath = "/tmp/a.pdf",
        status = "READY",
        totalChapters = 1,
        overviewJson = null,
        createdAt = 1_000L,
        updatedAt = 2_000L,
    )

    private fun chapter(bookId: Long, idx: Int = 0, title: String = "第一章") = ChapterEntity(
        bookId = bookId,
        idx = idx,
        title = title,
        readState = "READING",
        gist = "梗概",
        keyTermsJson = null,
    )

    private fun paragraph(chapterId: Long, idx: Int, text: String) = ParagraphEntity(
        chapterId = chapterId,
        idx = idx,
        text = text,
        role = "BODY",
        aiAction = "EXPLAIN",
        pageNo = 1,
    )

    private suspend fun seedBookWithFigureAndLog(
        db: StudyDatabase,
        filesDir: File,
        imageBytes: ByteArray = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 4),
    ): Long {
        val bookId = db.bookDao().insert(book())
        val chId = db.chapterDao().insertAll(listOf(chapter(bookId)))[0]
        val paraIds = db.paragraphDao().insertAll(listOf(paragraph(chId, 0, "第一段正文内容")))
        db.paraNoteDao().insert(
            ParaNoteEntity(
                chapterId = chId,
                paraIds = "[${paraIds[0]}]",
                title = "构成要件",
                friendly = "通俗说明",
                analogy = null,
                keyPointsJson = "[]",
                memoryHook = null,
                questionsJson = "[]",
                model = "gpt-test",
                promptVersion = "v1",
                createdAt = 100L,
            ),
        )
        db.reviewItemDao().insertAll(
            listOf(ReviewItemEntity(bookId = bookId, chapterId = chId, title = "第一章", intervalIdx = 1, dueAt = 500L)),
        )
        val itemId = db.backupDao().allReviewItems().single().id
        db.backupDao().insertReviewLogs(
            listOf(
                ReviewLogEntity(
                    itemId = itemId,
                    rating = 3,
                    stateBefore = 1,
                    stabilityBefore = 2.5,
                    difficultyBefore = 4.5,
                    dueBefore = 200L,
                    scheduledDays = 3.0,
                    dueAt = 500L,
                    reviewedAt = 250L,
                ),
            ),
        )
        val relPath = "figures/$bookId/p1_f1.jpg"
        db.figureDao().insertAll(
            listOf(
                FigureEntity(
                    bookId = bookId,
                    chapterId = chId,
                    pageNo = 1,
                    ordAfterPara = 0,
                    bboxY0 = 20f,
                    seqNo = 1,
                    file = relPath,
                    width = 320,
                    height = 240,
                    format = "jpg",
                    md5 = "md5-fig1",
                    createdAt = 300L,
                ),
            ),
        )
        val figFile = File(filesDir, relPath)
        figFile.parentFile?.mkdirs()
        figFile.writeBytes(imageBytes)
        return bookId
    }

    private fun readZipEntries(zipBytes: ByteArray): Map<String, ByteArray> {
        val map = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    map[entry.name] = zis.readBytes()
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return map
    }

    @Test
    fun zipV2_roundTrip_withFiguresAndReviewLogs_restoresDbAndFiles() = runBlocking {
        val dbA = db()
        val dbB = db()
        val dirA = tempFolder.newFolder("filesA")
        val dirB = tempFolder.newFolder("filesB")
        val imgBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0x33, 0x44)
        try {
            val bookId = seedBookWithFigureAndLog(dbA, dirA, imgBytes)
            val bytes = ByteArrayOutputStream().use { out ->
                val summary = BackupManager(dbA, dirA).exportZipTo(
                    out,
                    BackupOptions(includeFigures = true, includeReviewLogs = true),
                )
                assertEquals(BackupManager.FORMAT_VERSION_ZIP, summary.formatVersion)
                assertEquals(1, summary.reviewLogs)
                assertEquals(1, summary.figures)
                assertEquals(1, summary.figureFiles)
                out.toByteArray()
            }

            val mgrB = BackupManager(dbB, dirB)
            val peeked = mgrB.peek(ByteArrayInputStream(bytes))
            assertEquals(BackupManager.FORMAT_VERSION_ZIP, peeked.formatVersion)
            assertEquals(1, peeked.books)
            assertEquals(1, peeked.reviewLogs)
            assertEquals(1, peeked.figureFiles)

            val restoredSummary = mgrB.restoreFrom(ByteArrayInputStream(bytes))
            assertEquals(1, restoredSummary.books)
            assertEquals(1, restoredSummary.reviewLogs)
            assertEquals(1, restoredSummary.figureFiles)

            assertEquals("刑法总论", dbB.backupDao().allBooks().single().title)
            assertEquals(1, dbB.backupDao().allReviewLogs().size)
            assertEquals(3, dbB.backupDao().allReviewLogs().single().rating)
            val fig = dbB.backupDao().allFigures().single()
            assertEquals("figures/$bookId/p1_f1.jpg", fig.file)
            assertArrayEquals(imgBytes, File(dirB, fig.file).readBytes())
        } finally {
            dbA.close()
            dbB.close()
        }
    }

    @Test
    fun zipV2_optionsOff_excludesFiguresAndReviewLogs() = runBlocking {
        val dbA = db()
        val dbB = db()
        val dirA = tempFolder.newFolder("optA")
        val dirB = tempFolder.newFolder("optB")
        try {
            seedBookWithFigureAndLog(dbA, dirA)
            val bytes = ByteArrayOutputStream().use { out ->
                BackupManager(dbA, dirA).exportZipTo(
                    out,
                    BackupOptions(includeFigures = false, includeReviewLogs = false),
                )
                out.toByteArray()
            }
            val entryNames = readZipEntries(bytes).keys
            assertFalse("不应包含 figures.ndjson", "data/figures.ndjson" in entryNames)
            assertFalse("不应包含 review_log.ndjson", "data/review_log.ndjson" in entryNames)
            assertTrue("不应包含 figures/ 二进制文件", entryNames.none { it.startsWith("figures/") })

            // 目标目录已有旧插图时，恢复不含 figures 的备份应清掉残留目录
            val stale = File(dirB, "figures/99/old.png")
            stale.parentFile?.mkdirs()
            stale.writeBytes(byteArrayOf(1, 2, 3))

            val summary = BackupManager(dbB, dirB).restoreFrom(ByteArrayInputStream(bytes))
            assertEquals(0, summary.reviewLogs)
            assertEquals(0, summary.figures)
            assertTrue(dbB.backupDao().allReviewLogs().isEmpty())
            assertTrue(dbB.backupDao().allFigures().isEmpty())
            assertFalse(File(dirB, "figures").exists())
        } finally {
            dbA.close()
            dbB.close()
        }
    }

    @Test
    fun zipV2_encSettings_excludedOnExport_andPreservedLocallyOnRestore() = runBlocking {
        val dbA = db()
        val dbB = db()
        try {
            dbA.settingDao().upsert(SettingEntity(SettingsRepository.KEY_THEME, "dark"))
            dbA.settingDao().upsert(SettingEntity(SettingsRepository.KEY_ENC, "k1:secretA"))
            dbA.settingDao().upsert(SettingEntity("webdav_password_enc", "s1:secretWebDav"))

            val bytes = ByteArrayOutputStream().use { out ->
                BackupManager(dbA).exportZipTo(out)
                out.toByteArray()
            }
            val settingsNdjson = readZipEntries(bytes)["data/settings.ndjson"]?.decodeToString().orEmpty()
            assertTrue(settingsNdjson.contains("dark"))
            assertFalse("导出包不得包含 _enc 键", settingsNdjson.contains("_enc"))

            dbB.settingDao().upsert(SettingEntity(SettingsRepository.KEY_THEME, "light"))
            dbB.settingDao().upsert(SettingEntity(SettingsRepository.KEY_ENC, "k1:localB"))
            dbB.settingDao().upsert(SettingEntity(SettingsRepository.KEY_GITHUB_TOKEN_ENC, "k1:ghLocal"))

            BackupManager(dbB).restoreFrom(ByteArrayInputStream(bytes))
            assertEquals("dark", dbB.settingDao().get(SettingsRepository.KEY_THEME)?.value)
            assertEquals("k1:localB", dbB.settingDao().get(SettingsRepository.KEY_ENC)?.value)
            assertEquals("k1:ghLocal", dbB.settingDao().get(SettingsRepository.KEY_GITHUB_TOKEN_ENC)?.value)
        } finally {
            dbA.close()
            dbB.close()
        }
    }

    @Test
    fun zipV2_zipSlipAndUnauthorizedEntry_rejectedWithoutModifyingDb() = runBlocking {
        val db = db()
        val dir = tempFolder.newFolder("safeDir")
        try {
            db.bookDao().insert(book("原有好书"))
            val keepFig = File(dir, "figures/99/keep.jpg")
            keepFig.parentFile?.mkdirs()
            keepFig.writeBytes(byteArrayOf(7, 8, 9))

            val validManifest = """{"format":"studyfriend-backup","version":2,"exportedAt":1}"""
            val maliciousNames = listOf("../evil.txt", "evil/run.sh")
            for (badEntry in maliciousNames) {
                val zipBytes = ByteArrayOutputStream().use { baos ->
                    ZipOutputStream(baos).use { zos ->
                        zos.putNextEntry(ZipEntry("manifest.json"))
                        zos.write(validManifest.toByteArray())
                        zos.closeEntry()
                        zos.putNextEntry(ZipEntry(badEntry))
                        zos.write("bad".toByteArray())
                        zos.closeEntry()
                    }
                    baos.toByteArray()
                }
                val mgr = BackupManager(db, dir)
                try {
                    mgr.peek(ByteArrayInputStream(zipBytes))
                    fail("peek 必须拒绝非法条目: $badEntry")
                } catch (_: BackupException) {
                }
                try {
                    mgr.restoreFrom(ByteArrayInputStream(zipBytes))
                    fail("restoreFrom 必须拒绝非法条目: $badEntry")
                } catch (_: BackupException) {
                }
            }
            assertEquals("原有好书", db.backupDao().allBooks().single().title)
            assertTrue(keepFig.isFile)
        } finally {
            db.close()
        }
    }

    @Test
    fun zipV2_brokenForeignKey_rejectedAtomically() = runBlocking {
        val db = db()
        try {
            db.bookDao().insert(book("本地保护书"))
            val zipBytes = ByteArrayOutputStream().use { baos ->
                ZipOutputStream(baos).use { zos ->
                    zos.putNextEntry(ZipEntry("manifest.json"))
                    zos.write("""{"format":"studyfriend-backup","version":2,"exportedAt":1}""".toByteArray())
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("data/books.ndjson"))
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("data/chapters.ndjson"))
                    zos.write(("""{"id":10,"bookId":999,"idx":0,"title":"孤儿章","readState":"NOT_READ"}""" + "\n").toByteArray())
                    zos.closeEntry()
                }
                baos.toByteArray()
            }
            try {
                BackupManager(db).restoreFrom(ByteArrayInputStream(zipBytes))
                fail("断引用备份必须被拒绝")
            } catch (_: BackupException) {
            }
            assertEquals("本地保护书", db.backupDao().allBooks().single().title)
        } finally {
            db.close()
        }
    }

    @Test
    fun v1Json_backwardCompatible_peekAndRestore() = runBlocking {
        val dbA = db()
        val dbB = db()
        try {
            val bookId = dbA.bookDao().insert(book("旧版JSON书"))
            dbA.chapterDao().insertAll(listOf(chapter(bookId, 0, "序章")))
            val jsonBytes = ByteArrayOutputStream().use { out ->
                val exp = BackupManager(dbA).exportTo(out)
                assertEquals(BackupManager.FORMAT_VERSION, exp.formatVersion)
                out.toByteArray()
            }
            val mgrB = BackupManager(dbB)
            val peeked = mgrB.peek(ByteArrayInputStream(jsonBytes))
            assertEquals(BackupManager.FORMAT_VERSION, peeked.formatVersion)
            assertEquals(1, peeked.books)

            val restored = mgrB.restoreFrom(ByteArrayInputStream(jsonBytes))
            assertEquals(BackupManager.FORMAT_VERSION, restored.formatVersion)
            assertEquals("旧版JSON书", dbB.backupDao().allBooks().single().title)
        } finally {
            dbA.close()
            dbB.close()
        }
    }

    @Test
    fun zipV2_largeDataset_streamingBatchesOver1200Paragraphs() = runBlocking {
        val dbA = db()
        val dbB = db()
        try {
            val bookId = dbA.bookDao().insert(book("大书库测试"))
            val chId = dbA.chapterDao().insertAll(listOf(chapter(bookId, 0)))[0]
            val paras = (0 until 1250).map { i -> paragraph(chId, i, "段落-$i") }
            dbA.paragraphDao().insertAll(paras)

            val zipBytes = ByteArrayOutputStream().use { out ->
                val exp = BackupManager(dbA).exportZipTo(out)
                assertEquals(1250, exp.paragraphs)
                out.toByteArray()
            }
            val restored = BackupManager(dbB).restoreFrom(ByteArrayInputStream(zipBytes))
            assertEquals(1250, restored.paragraphs)

            val restoredParas = dbB.backupDao().allParagraphs()
            assertEquals(1250, restoredParas.size)
            assertEquals("段落-0", restoredParas.first().text)
            assertEquals("段落-600", restoredParas[600].text)
            assertEquals("段落-1249", restoredParas.last().text)
            assertNotNull(dbB.backupDao().allBooks().singleOrNull())
        } finally {
            dbA.close()
            dbB.close()
        }
    }
}
