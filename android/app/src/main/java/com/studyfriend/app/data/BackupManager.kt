package com.studyfriend.app.data

import androidx.room.withTransaction
import com.studyfriend.app.data.db.AiUsageEntity
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.BookmarkEntity
import com.studyfriend.app.data.db.ChapterAssetEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.FigureEntity
import com.studyfriend.app.data.db.ParaMemoEntity
import com.studyfriend.app.data.db.ParaNoteEntity
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.QaHistoryEntity
import com.studyfriend.app.data.db.QuizAttemptEntity
import com.studyfriend.app.data.db.ReadingStatEntity
import com.studyfriend.app.data.db.RecallRecordEntity
import com.studyfriend.app.data.db.ReviewItemEntity
import com.studyfriend.app.data.db.ReviewLogEntity
import com.studyfriend.app.data.db.SettingEntity
import com.studyfriend.app.data.db.StudyDatabase
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.PushbackInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** 第 4 期流式 ZIP 备份选项 */
data class BackupOptions(
    val includeFigures: Boolean = true,
    val includeReviewLogs: Boolean = true,
)

/**
 * 学习数据备份/恢复（数据安全轮 v1 JSON + 第 4 期流式 ZIP v2）：
 * - v1 保留向后兼容导出与恢复（单 JSON）；
 * - v2 默认导出为流式 ZIP（`manifest.json` + 分批 `data/<table_name>.ndjson` + 可选 `figures/` 插图目录与 `review_log` 评分日志），
 *   大书库导出/恢复按 500 行分块流式读写，避免一次性拼出整库大字符串造成 OOM；
 * - `_enc` 后缀的本机加密键永远不进备份；恢复时保留本机已配置的 `_enc` 键，失败整体回滚不动原库。
 */
class BackupManager(
    private val db: StudyDatabase,
    /** filesDir 根：用于导出/恢复 figures/{bookId}/ 插图目录；null=无文件操作（测试可省） */
    private val filesDir: File? = null,
) {

    private val dao get() = db.backupDao()

    /** v1 JSON 全量导出（保留兼容） */
    suspend fun exportTo(out: OutputStream): BackupSummary {
        val payload = db.withTransaction {
            BackupPayload(
                exportedAt = System.currentTimeMillis(),
                books = dao.allBooks().map { it.toBackup() },
                chapters = dao.allChapters().map { it.toBackup() },
                paragraphs = dao.allParagraphs().map { it.toBackup() },
                paraNotes = dao.allParaNotes().map { it.toBackup() },
                chapterAssets = dao.allChapterAssets().map { it.toBackup() },
                quizAttempts = dao.allQuizAttempts().map { it.toBackup() },
                reviewItems = dao.allReviewItems().map { it.toBackup() },
                bookmarks = dao.allBookmarks().map { it.toBackup() },
                qaHistory = dao.allQaHistory().map { it.toBackup() },
                paraMemos = dao.allParaMemos().map { it.toBackup() },
                readingStats = dao.allReadingStats().map { it.toBackup() },
                recallRecords = db.recallRecordDao().allOnce().map { it.toBackup() },
                aiUsageLogs = db.aiUsageDao().allOnce().map { it.toBackup() },
                settings = dao.allSettings()
                    .filterNot { it.key.endsWith(SETTING_ENC_SUFFIX) }
                    .map { it.toBackup() },
            )
        }
        val bytes = EXPORT_JSON.encodeToString(payload).encodeToByteArray()
        out.use { it.write(bytes) }
        return payload.summary()
    }

    /** 第 4 期流式 ZIP 导出（格式 v2）：500 行分批流式写 NDJSON，再流式追加插图与 manifest.json */
    suspend fun exportZipTo(out: OutputStream, options: BackupOptions = BackupOptions()): BackupSummary {
        val exportedAt = System.currentTimeMillis()
        var booksCount = 0
        var chaptersCount = 0
        var paragraphsCount = 0
        var paraNotesCount = 0
        var chapterAssetsCount = 0
        var quizAttemptsCount = 0
        var reviewItemsCount = 0
        var bookmarksCount = 0
        var qaHistoryCount = 0
        var paraMemosCount = 0
        var readingStatsCount = 0
        var recallRecordsCount = 0
        var aiUsageLogsCount = 0
        var reviewLogsCount = 0
        var figuresCount = 0
        var figureFilesCount = 0
        val figureRelPaths = LinkedHashSet<String>()

        ZipOutputStream(BufferedOutputStream(out, IO_BUFFER_SIZE)).use { zos ->
            val writer = BufferedWriter(OutputStreamWriter(zos, Charsets.UTF_8), IO_BUFFER_SIZE)
            db.withTransaction {
                val books = dao.allBooks().map { it.toBackup() }
                booksCount = writeNdjsonList(zos, writer, ENTRY_BOOKS, books)

                val chapters = dao.allChapters().map { it.toBackup() }
                chaptersCount = writeNdjsonList(zos, writer, ENTRY_CHAPTERS, chapters)

                paragraphsCount = writeNdjsonBatches(
                    zos = zos,
                    writer = writer,
                    entryName = ENTRY_PARAGRAPHS,
                    fetchBatch = { cursor -> dao.paragraphsBatch(cursor, BATCH_SIZE) },
                    nextCursor = { it.id },
                    encodeLine = { EXPORT_JSON.encodeToString(it.toBackup()) },
                )

                paraNotesCount = writeNdjsonBatches(
                    zos = zos,
                    writer = writer,
                    entryName = ENTRY_PARA_NOTES,
                    fetchBatch = { cursor -> dao.paraNotesBatch(cursor, BATCH_SIZE) },
                    nextCursor = { it.id },
                    encodeLine = { EXPORT_JSON.encodeToString(it.toBackup()) },
                )

                chapterAssetsCount = writeNdjsonBatches(
                    zos = zos,
                    writer = writer,
                    entryName = ENTRY_CHAPTER_ASSETS,
                    fetchBatch = { cursor -> dao.chapterAssetsBatch(cursor, BATCH_SIZE) },
                    nextCursor = { it.chapterId },
                    encodeLine = { EXPORT_JSON.encodeToString(it.toBackup()) },
                )

                quizAttemptsCount = writeNdjsonList(zos, writer, ENTRY_QUIZ_ATTEMPTS, dao.allQuizAttempts().map { it.toBackup() })
                reviewItemsCount = writeNdjsonList(zos, writer, ENTRY_REVIEW_ITEMS, dao.allReviewItems().map { it.toBackup() })
                bookmarksCount = writeNdjsonList(zos, writer, ENTRY_BOOKMARKS, dao.allBookmarks().map { it.toBackup() })
                qaHistoryCount = writeNdjsonList(zos, writer, ENTRY_QA_HISTORY, dao.allQaHistory().map { it.toBackup() })
                paraMemosCount = writeNdjsonList(zos, writer, ENTRY_PARA_MEMOS, dao.allParaMemos().map { it.toBackup() })
                readingStatsCount = writeNdjsonList(zos, writer, ENTRY_READING_STATS, dao.allReadingStats().map { it.toBackup() })
                recallRecordsCount = writeNdjsonList(zos, writer, ENTRY_RECALL_RECORDS, db.recallRecordDao().allOnce().map { it.toBackup() })
                aiUsageLogsCount = writeNdjsonList(zos, writer, ENTRY_AI_USAGE_LOGS, db.aiUsageDao().allOnce().map { it.toBackup() })

                val plainSettings = dao.allSettings()
                    .filterNot { it.key.endsWith(SETTING_ENC_SUFFIX) }
                    .map { it.toBackup() }
                writeNdjsonList(zos, writer, ENTRY_SETTINGS, plainSettings)

                if (options.includeReviewLogs) {
                    reviewLogsCount = writeNdjsonBatches(
                        zos = zos,
                        writer = writer,
                        entryName = ENTRY_REVIEW_LOGS,
                        fetchBatch = { cursor -> dao.reviewLogsBatch(cursor, BATCH_SIZE) },
                        nextCursor = { it.id },
                        encodeLine = { EXPORT_JSON.encodeToString(it.toBackup()) },
                    )
                }

                if (options.includeFigures) {
                    figuresCount = writeNdjsonBatches(
                        zos = zos,
                        writer = writer,
                        entryName = ENTRY_FIGURES,
                        fetchBatch = { cursor -> dao.figuresBatch(cursor, BATCH_SIZE) },
                        nextCursor = { it.id },
                        encodeLine = { entity ->
                            val rel = entity.file.replace('\\', '/')
                            if (isSafeFigureEntryPath(rel)) {
                                figureRelPaths.add(rel)
                            }
                            EXPORT_JSON.encodeToString(entity.toBackup())
                        },
                    )
                }
            }

            // 事务结束后再流式打包插图文件，避免长时间占住 DB 读写锁
            if (options.includeFigures && filesDir != null && figureRelPaths.isNotEmpty()) {
                val buf = ByteArray(IO_BUFFER_SIZE)
                for (rel in figureRelPaths) {
                    val src = File(filesDir, rel)
                    if (!src.isFile || !isInsideDir(filesDir, src)) continue
                    zos.putNextEntry(ZipEntry(rel))
                    src.inputStream().use { ins ->
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            zos.write(buf, 0, n)
                        }
                    }
                    zos.closeEntry()
                    figureFilesCount++
                }
            }

            val manifest = BackupZipManifest(
                format = FORMAT_NAME,
                version = FORMAT_VERSION_ZIP,
                exportedAt = exportedAt,
                includeFigures = options.includeFigures,
                includeReviewLogs = options.includeReviewLogs,
                books = booksCount,
                chapters = chaptersCount,
                paragraphs = paragraphsCount,
                paraNotes = paraNotesCount,
                chapterAssets = chapterAssetsCount,
                quizAttempts = quizAttemptsCount,
                reviewItems = reviewItemsCount,
                bookmarks = bookmarksCount,
                qaHistory = qaHistoryCount,
                paraMemos = paraMemosCount,
                readingStats = readingStatsCount,
                recallRecords = recallRecordsCount,
                aiUsageLogs = aiUsageLogsCount,
                reviewLogs = reviewLogsCount,
                figures = figuresCount,
                figureFiles = figureFilesCount,
            )
            zos.putNextEntry(ZipEntry(ENTRY_MANIFEST))
            writer.write(EXPORT_JSON.encodeToString(manifest))
            writer.flush()
            zos.closeEntry()
        }

        return BackupSummary(
            exportedAt = exportedAt,
            books = booksCount,
            chapters = chaptersCount,
            paragraphs = paragraphsCount,
            paraNotes = paraNotesCount,
            chapterAssets = chapterAssetsCount,
            quizAttempts = quizAttemptsCount,
            reviewItems = reviewItemsCount,
            bookmarks = bookmarksCount,
            qaHistory = qaHistoryCount,
            paraMemos = paraMemosCount,
            readingStats = readingStatsCount,
            recallRecords = recallRecordsCount,
            aiUsageLogs = aiUsageLogsCount,
            reviewLogs = reviewLogsCount,
            figures = figuresCount,
            figureFiles = figureFilesCount,
            formatVersion = FORMAT_VERSION_ZIP,
        )
    }

    /** 预览备份：按魔数自动识别 v1 JSON 与 v2 ZIP，只校验格式/版本/路径安全，**不动库** */
    fun peek(input: InputStream): BackupSummary {
        val (pb, isZip) = detectZipStream(input)
        return if (isZip) {
            peekZip(pb)
        } else {
            parseJsonPayload(pb.readBytes()).summary()
        }
    }

    /**
     * 整库替换恢复（自动识别 v1 JSON 与 v2 流式 ZIP）：
     * 全部校验成功后才在单事务内清空重插；任一步失败均回滚并保持原库/原文件不动。
     */
    suspend fun restoreFrom(input: InputStream): BackupSummary {
        val (pb, isZip) = detectZipStream(input)
        return if (isZip) {
            restoreFromZip(pb)
        } else {
            restoreFromJsonBytes(pb.readBytes())
        }
    }

    private suspend fun restoreFromJsonBytes(bytes: ByteArray): BackupSummary {
        val payload = parseJsonPayload(bytes)
        db.withTransaction {
            clearAllLearningTables()
            dao.insertBooks(payload.books.map { it.toEntity() })
            dao.insertChapters(payload.chapters.map { it.toEntity() })
            dao.insertParagraphs(payload.paragraphs.map { it.toEntity() })
            dao.insertParaNotes(payload.paraNotes.map { it.toEntity() })
            dao.insertChapterAssets(payload.chapterAssets.map { it.toEntity() })
            dao.insertQuizAttempts(payload.quizAttempts.map { it.toEntity() })
            dao.insertReviewItems(payload.reviewItems.map { it.toEntity() })
            dao.insertBookmarks(payload.bookmarks.map { it.toEntity() })
            dao.insertQaHistory(payload.qaHistory.map { it.toEntity() })
            dao.insertParaMemos(payload.paraMemos.map { it.toEntity() })
            dao.insertReadingStats(payload.readingStats.map { it.toEntity() })
            db.recallRecordDao().insertAll(payload.recallRecords.map { it.toEntity() })
            db.aiUsageDao().insertAll(payload.aiUsageLogs.map { it.toEntity() })
            dao.insertSettings(
                payload.settings
                    .filterNot { it.key.endsWith(SETTING_ENC_SUFFIX) }
                    .map { it.toEntity() },
            )
        }
        filesDir?.let { runCatching { File(it, "figures").deleteRecursively() } }
        return payload.summary()
    }

    private fun peekZip(input: InputStream): BackupSummary {
        var manifest: BackupZipManifest? = null
        try {
            ZipInputStream(BufferedInputStream(input, IO_BUFFER_SIZE)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val name = validateZipEntryPath(entry.name, entry.isDirectory)
                    if (!entry.isDirectory && name == ENTRY_MANIFEST) {
                        val raw = readCappedBytes(zis, MAX_MANIFEST_BYTES)
                        manifest = decodeAndValidateManifest(raw)
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        } catch (e: BackupException) {
            throw e
        } catch (e: Exception) {
            throw BackupException("备份压缩包无效（${e.message ?: e.javaClass.simpleName}）")
        }
        val m = manifest ?: throw BackupException("这不是有效的备份文件（压缩包缺少 manifest.json）")
        return m.toSummary()
    }

    private suspend fun restoreFromZip(input: InputStream): BackupSummary {
        val stagingBase = filesDir ?: File(System.getProperty("java.io.tmpdir") ?: ".")
        val stagingRoot = File(stagingBase, ".sf_backup_staging_${System.nanoTime()}")
        if (!stagingRoot.mkdirs() && !stagingRoot.isDirectory) {
            throw BackupException("无法创建恢复临时目录")
        }
        try {
            unpackZipToStaging(input, stagingRoot)
            val manifestFile = File(stagingRoot, ENTRY_MANIFEST)
            if (!manifestFile.isFile) {
                throw BackupException("这不是有效的备份文件（缺少 manifest.json）")
            }
            val manifest = decodeAndValidateManifest(manifestFile.readBytes())
            validateStagedNdjson(stagingRoot)

            db.withTransaction {
                clearAllLearningTables()
                forEachNdjsonChunk<BackupBook>(stagingRoot, ENTRY_BOOKS) { chunk ->
                    dao.insertBooks(chunk.map { it.toEntity() })
                }
                forEachNdjsonChunk<BackupChapter>(stagingRoot, ENTRY_CHAPTERS) { chunk ->
                    dao.insertChapters(chunk.map { it.toEntity() })
                }
                forEachNdjsonChunk<BackupParagraph>(stagingRoot, ENTRY_PARAGRAPHS) { chunk ->
                    dao.insertParagraphs(chunk.map { it.toEntity() })
                }
                forEachNdjsonChunk<BackupParaNote>(stagingRoot, ENTRY_PARA_NOTES) { chunk ->
                    dao.insertParaNotes(chunk.map { it.toEntity() })
                }
                forEachNdjsonChunk<BackupChapterAsset>(stagingRoot, ENTRY_CHAPTER_ASSETS) { chunk ->
                    dao.insertChapterAssets(chunk.map { it.toEntity() })
                }
                forEachNdjsonChunk<BackupQuizAttempt>(stagingRoot, ENTRY_QUIZ_ATTEMPTS) { chunk ->
                    dao.insertQuizAttempts(chunk.map { it.toEntity() })
                }
                forEachNdjsonChunk<BackupReviewItem>(stagingRoot, ENTRY_REVIEW_ITEMS) { chunk ->
                    dao.insertReviewItems(chunk.map { it.toEntity() })
                }
                if (manifest.includeReviewLogs) {
                    forEachNdjsonChunk<BackupReviewLog>(stagingRoot, ENTRY_REVIEW_LOGS) { chunk ->
                        dao.insertReviewLogs(chunk.map { it.toEntity() })
                    }
                }
                if (manifest.includeFigures) {
                    forEachNdjsonChunk<BackupFigure>(stagingRoot, ENTRY_FIGURES) { chunk ->
                        dao.insertFigures(chunk.map { it.toEntity() })
                    }
                }
                forEachNdjsonChunk<BackupBookmark>(stagingRoot, ENTRY_BOOKMARKS) { chunk ->
                    dao.insertBookmarks(chunk.map { it.toEntity() })
                }
                forEachNdjsonChunk<BackupQaHistory>(stagingRoot, ENTRY_QA_HISTORY) { chunk ->
                    dao.insertQaHistory(chunk.map { it.toEntity() })
                }
                forEachNdjsonChunk<BackupParaMemo>(stagingRoot, ENTRY_PARA_MEMOS) { chunk ->
                    dao.insertParaMemos(chunk.map { it.toEntity() })
                }
                forEachNdjsonChunk<BackupReadingStat>(stagingRoot, ENTRY_READING_STATS) { chunk ->
                    dao.insertReadingStats(chunk.map { it.toEntity() })
                }
                forEachNdjsonChunk<BackupRecallRecord>(stagingRoot, ENTRY_RECALL_RECORDS) { chunk ->
                    db.recallRecordDao().insertAll(chunk.map { it.toEntity() })
                }
                forEachNdjsonChunk<BackupAiUsageLog>(stagingRoot, ENTRY_AI_USAGE_LOGS) { chunk ->
                    db.aiUsageDao().insertAll(chunk.map { it.toEntity() })
                }
                forEachNdjsonChunk<BackupSetting>(stagingRoot, ENTRY_SETTINGS) { chunk ->
                    val safeSettings = chunk
                        .filterNot { it.key.endsWith(SETTING_ENC_SUFFIX) }
                        .map { it.toEntity() }
                    if (safeSettings.isNotEmpty()) dao.insertSettings(safeSettings)
                }
            }

            // 事务提交成功后再替换磁盘 figures 目录（先移走旧目录，新目录就位失败时尝试回滚）
            filesDir?.let { root ->
                val targetFigures = File(root, "figures")
                val oldFigures = File(root, ".sf_figures_old_${System.nanoTime()}")
                val movedOld = if (targetFigures.exists()) {
                    if (targetFigures.renameTo(oldFigures)) {
                        true
                    } else {
                        targetFigures.copyRecursively(oldFigures, overwrite = true)
                        targetFigures.deleteRecursively()
                        true
                    }
                } else {
                    false
                }
                try {
                    if (manifest.includeFigures) {
                        val stagedFigures = File(stagingRoot, "figures")
                        if (stagedFigures.isDirectory) {
                            moveOrCopyDir(stagedFigures, targetFigures)
                        }
                    }
                } catch (e: Exception) {
                    if (movedOld && oldFigures.exists()) {
                        runCatching { targetFigures.deleteRecursively() }
                        runCatching { moveOrCopyDir(oldFigures, targetFigures) }
                    }
                    throw e
                }
                if (movedOld) {
                    runCatching { oldFigures.deleteRecursively() }
                }
            }
            return manifest.toSummary()
        } catch (e: BackupException) {
            throw e
        } catch (e: Exception) {
            throw BackupException("恢复压缩包失败（${e.message ?: e.javaClass.simpleName}）")
        } finally {
            runCatching { stagingRoot.deleteRecursively() }
        }
    }

    private suspend fun clearAllLearningTables() {
        // 清空：子先父后（FK 即时约束）。settings 只删非 _enc 键，本机加密 Key 保持不动。
        dao.clearReviewLogs()
        dao.clearParagraphs()
        dao.clearParaNotes()
        dao.clearChapterAssets()
        dao.clearQuizAttempts()
        dao.clearReviewItems()
        dao.clearBookmarks()
        dao.clearQaHistory()
        dao.clearParaMemos()
        dao.clearReadingStats()
        dao.clearFigures()
        dao.clearVisionQueue()
        db.recallRecordDao().deleteAll()
        db.aiUsageDao().clearAll()
        db.searchFtsDao().deleteAll()
        dao.clearChapters()
        dao.clearBooks()
        dao.allSettings()
            .filterNot { it.key.endsWith(SETTING_ENC_SUFFIX) }
            .forEach { dao.deleteSetting(it.key) }
    }

    private fun unpackZipToStaging(input: InputStream, stagingRoot: File) {
        val buf = ByteArray(IO_BUFFER_SIZE)
        ZipInputStream(BufferedInputStream(input, IO_BUFFER_SIZE)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val safePath = validateZipEntryPath(entry.name, entry.isDirectory)
                if (!entry.isDirectory) {
                    val outFile = File(stagingRoot, safePath)
                    if (!isInsideDir(stagingRoot, outFile)) {
                        throw BackupException("备份文件包含越界路径：${entry.name.take(60)}")
                    }
                    outFile.parentFile?.mkdirs()
                    outFile.outputStream().use { os ->
                        while (true) {
                            val n = zis.read(buf)
                            if (n <= 0) break
                            os.write(buf, 0, n)
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun validateStagedNdjson(stagingRoot: File) {
        val bookIds = HashSet<Long>()
        val chapterIds = HashSet<Long>()
        val paraIds = HashSet<Long>()
        val assetChapterIds = HashSet<Long>()
        val reviewItemIds = HashSet<Long>()
        val recallIds = HashSet<Long>()
        val usageIds = HashSet<Long>()
        val settingKeys = HashSet<String>()

        forEachNdjsonLine<BackupBook>(stagingRoot, ENTRY_BOOKS) { b ->
            if (!bookIds.add(b.id)) throw BackupException("备份损坏：书主键重复")
        }
        forEachNdjsonLine<BackupChapter>(stagingRoot, ENTRY_CHAPTERS) { c ->
            if (!chapterIds.add(c.id)) throw BackupException("备份损坏：章主键重复")
            if (c.bookId !in bookIds) throw BackupException("备份损坏：章「${c.title}」引用了不存在的书")
        }
        forEachNdjsonLine<BackupParagraph>(stagingRoot, ENTRY_PARAGRAPHS) { p ->
            if (!paraIds.add(p.id)) throw BackupException("备份损坏：段落主键重复")
            if (p.chapterId !in chapterIds) throw BackupException("备份损坏：有段落引用了不存在的章")
        }
        forEachNdjsonLine<BackupParaNote>(stagingRoot, ENTRY_PARA_NOTES) { n ->
            if (n.chapterId !in chapterIds) throw BackupException("备份损坏：有讲解引用了不存在的章")
        }
        forEachNdjsonLine<BackupChapterAsset>(stagingRoot, ENTRY_CHAPTER_ASSETS) { a ->
            if (!assetChapterIds.add(a.chapterId)) throw BackupException("备份损坏：章末资产主键重复")
            if (a.chapterId !in chapterIds) throw BackupException("备份损坏：有章末资产引用了不存在的章")
        }
        forEachNdjsonLine<BackupQuizAttempt>(stagingRoot, ENTRY_QUIZ_ATTEMPTS) { q ->
            if (q.chapterId !in chapterIds) throw BackupException("备份损坏：有做题记录引用了不存在的章")
        }
        forEachNdjsonLine<BackupReviewItem>(stagingRoot, ENTRY_REVIEW_ITEMS) { r ->
            if (!reviewItemIds.add(r.id)) throw BackupException("备份损坏：复习排期主键重复")
            if (r.bookId !in bookIds || r.chapterId !in chapterIds) {
                throw BackupException("备份损坏：有复习排期引用了不存在的书或章")
            }
        }
        forEachNdjsonLine<BackupReviewLog>(stagingRoot, ENTRY_REVIEW_LOGS) { l ->
            if (l.itemId !in reviewItemIds) {
                throw BackupException("备份损坏：有复习评分日志引用了不存在的排期项")
            }
        }
        forEachNdjsonLine<BackupFigure>(stagingRoot, ENTRY_FIGURES) { f ->
            if (f.bookId !in bookIds || f.chapterId !in chapterIds) {
                throw BackupException("备份损坏：有示意图引用了不存在的书或章")
            }
            if (!isSafeFigureEntryPath(f.file)) {
                throw BackupException("备份损坏：示意图路径非法（${f.file.take(40)}）")
            }
        }
        forEachNdjsonLine<BackupBookmark>(stagingRoot, ENTRY_BOOKMARKS) { b ->
            if (b.bookId !in bookIds || b.chapterId !in chapterIds) {
                throw BackupException("备份损坏：有书签引用了不存在的书或章")
            }
        }
        forEachNdjsonLine<BackupQaHistory>(stagingRoot, ENTRY_QA_HISTORY) { q ->
            if (q.bookId !in bookIds) throw BackupException("备份损坏：有问答历史引用了不存在的书")
        }
        forEachNdjsonLine<BackupParaMemo>(stagingRoot, ENTRY_PARA_MEMOS) { m ->
            if (m.bookId !in bookIds || m.chapterId !in chapterIds) {
                throw BackupException("备份损坏：有批注引用了不存在的书或章")
            }
        }
        forEachNdjsonLine<BackupReadingStat>(stagingRoot, ENTRY_READING_STATS) { s ->
            if (s.bookId !in bookIds) throw BackupException("备份损坏：有阅读统计引用了不存在的书")
        }
        forEachNdjsonLine<BackupRecallRecord>(stagingRoot, ENTRY_RECALL_RECORDS) { r ->
            if (!recallIds.add(r.id)) throw BackupException("备份损坏：复述记录主键重复")
            if (r.bookId !in bookIds || r.chapterId !in chapterIds) {
                throw BackupException("备份损坏：有复述记录引用了不存在的书或章")
            }
        }
        forEachNdjsonLine<BackupAiUsageLog>(stagingRoot, ENTRY_AI_USAGE_LOGS) { u ->
            if (!usageIds.add(u.id)) throw BackupException("备份损坏：用量账本主键重复")
        }
        forEachNdjsonLine<BackupSetting>(stagingRoot, ENTRY_SETTINGS) { s ->
            if (!settingKeys.add(s.key)) throw BackupException("备份损坏：设置项主键重复")
        }
    }

    private inline fun <reified T> forEachNdjsonLine(
        stagingRoot: File,
        entryPath: String,
        action: (T) -> Unit,
    ) {
        val file = File(stagingRoot, entryPath)
        if (!file.isFile) return
        try {
            BufferedReader(InputStreamReader(file.inputStream(), Charsets.UTF_8)).use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    if (line.isBlank()) continue
                    action(IMPORT_JSON.decodeFromString<T>(line))
                }
            }
        } catch (e: BackupException) {
            throw e
        } catch (e: Exception) {
            throw BackupException("备份损坏：解析 $entryPath 失败（${e.message ?: e.javaClass.simpleName}）")
        }
    }

    private suspend inline fun <reified T> forEachNdjsonChunk(
        stagingRoot: File,
        entryPath: String,
        chunkSize: Int = BATCH_SIZE,
        consumeChunk: suspend (List<T>) -> Unit,
    ) {
        val file = File(stagingRoot, entryPath)
        if (!file.isFile) return
        val buf = ArrayList<T>(chunkSize)
        BufferedReader(InputStreamReader(file.inputStream(), Charsets.UTF_8)).use { br ->
            while (true) {
                val line = br.readLine() ?: break
                if (line.isBlank()) continue
                buf += IMPORT_JSON.decodeFromString<T>(line)
                if (buf.size >= chunkSize) {
                    consumeChunk(buf)
                    buf.clear()
                }
            }
        }
        if (buf.isNotEmpty()) consumeChunk(buf)
    }

    private inline fun <reified T> writeNdjsonList(
        zos: ZipOutputStream,
        writer: BufferedWriter,
        entryName: String,
        items: List<T>,
    ): Int {
        zos.putNextEntry(ZipEntry(entryName))
        for (item in items) {
            writer.write(EXPORT_JSON.encodeToString(item))
            writer.newLine()
        }
        writer.flush()
        zos.closeEntry()
        return items.size
    }

    private suspend fun <E> writeNdjsonBatches(
        zos: ZipOutputStream,
        writer: BufferedWriter,
        entryName: String,
        fetchBatch: suspend (afterCursor: Long) -> List<E>,
        nextCursor: (E) -> Long,
        encodeLine: (E) -> String,
    ): Int {
        zos.putNextEntry(ZipEntry(entryName))
        var cursor = Long.MIN_VALUE
        var count = 0
        while (true) {
            val batch = fetchBatch(cursor)
            if (batch.isEmpty()) break
            for (row in batch) {
                writer.write(encodeLine(row))
                writer.newLine()
                count++
            }
            cursor = nextCursor(batch.last())
            if (batch.size < BATCH_SIZE) break
        }
        writer.flush()
        zos.closeEntry()
        return count
    }

    private fun decodeAndValidateManifest(raw: ByteArray): BackupZipManifest {
        val m = try {
            IMPORT_JSON.decodeFromString<BackupZipManifest>(raw.decodeToString())
        } catch (e: Exception) {
            throw BackupException("这不是有效的备份文件（manifest.json 解析失败）")
        }
        if (m.format != FORMAT_NAME) {
            throw BackupException("文件格式不对：这不是读书搭子的备份文件")
        }
        if (m.version > FORMAT_VERSION_ZIP) {
            throw BackupException("备份来自更新版本的 App（格式 v${m.version}），请先升级 App 再恢复")
        }
        if (m.version < 1) {
            throw BackupException("备份文件版本号无效（v${m.version}）")
        }
        return m
    }

    private fun detectZipStream(input: InputStream): Pair<PushbackInputStream, Boolean> {
        val pb = PushbackInputStream(input, 4)
        val b0 = pb.read()
        if (b0 < 0) return pb to false
        val b1 = pb.read()
        if (b1 < 0) {
            pb.unread(b0)
            return pb to false
        }
        pb.unread(b1)
        pb.unread(b0)
        return pb to (b0 == ZIP_MAGIC_0 && b1 == ZIP_MAGIC_1)
    }

    private fun readCappedBytes(input: InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) throw BackupException("manifest.json 体积异常过大")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun validateZipEntryPath(rawName: String, isDir: Boolean): String {
        if (rawName.isBlank() || '\u0000' in rawName || '\\' in rawName || rawName.startsWith("/")) {
            throw BackupException("备份压缩包包含非法路径：${rawName.take(60)}")
        }
        val clean = if (isDir) rawName.trimEnd('/') else rawName
        val parts = clean.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) {
            throw BackupException("备份压缩包包含越界路径：${rawName.take(60)}")
        }
        if (isDir) {
            if (clean != "data" && clean != "figures" && !clean.startsWith("figures/")) {
                throw BackupException("备份压缩包包含非法目录：${rawName.take(60)}")
            }
            return clean
        }
        val allowed = clean == ENTRY_MANIFEST ||
            (clean.startsWith("data/") && clean.endsWith(".ndjson") && parts.size == 2) ||
            (clean.startsWith("figures/") && parts.size >= 2)
        if (!allowed) {
            throw BackupException("备份压缩包包含未授权文件：${rawName.take(60)}")
        }
        return clean
    }

    private fun isSafeFigureEntryPath(relPath: String): Boolean {
        if (relPath.isBlank() || '\u0000' in relPath || '\\' in relPath || relPath.startsWith("/")) return false
        val parts = relPath.split('/')
        return parts.size >= 2 && parts[0] == "figures" && parts.none { it.isEmpty() || it == "." || it == ".." }
    }

    private fun isInsideDir(parent: File, child: File): Boolean {
        val root = parent.canonicalPath.let { if (it.endsWith(File.separator)) it else it + File.separator }
        return child.canonicalPath.startsWith(root)
    }

    private fun moveOrCopyDir(src: File, dst: File) {
        dst.parentFile?.mkdirs()
        if (src.renameTo(dst)) return
        src.copyRecursively(dst, overwrite = true)
    }

    // ---- v1 JSON 解析与校验（纯函数，不动库） ----

    private fun parseJsonPayload(bytes: ByteArray): BackupPayload {
        val payload = try {
            IMPORT_JSON.decodeFromString<BackupPayload>(bytes.decodeToString())
        } catch (e: Exception) {
            throw BackupException("这不是有效的备份文件（内容解析失败）")
        }
        if (payload.format != FORMAT_NAME) {
            throw BackupException("文件格式不对：这不是读书搭子的备份文件")
        }
        if (payload.version > FORMAT_VERSION) {
            throw BackupException("备份来自更新版本的 App（格式 v${payload.version}），请先升级 App 再恢复")
        }
        if (payload.version < 1) {
            throw BackupException("备份文件版本号无效（v${payload.version}）")
        }
        validateRefs(payload)
        return payload
    }

    /** 引用完整性预检：给人话错误（比 FK 约束炸在事务里友好）；主键重复一并查出 */
    private fun validateRefs(p: BackupPayload) {
        checkUnique(p.books.map { it.id }, "书")
        checkUnique(p.chapters.map { it.id }, "章")
        checkUnique(p.paragraphs.map { it.id }, "段落")
        checkUnique(p.chapterAssets.map { it.chapterId }, "章末资产")
        checkUnique(p.settings.map { it.key }, "设置项")
        val bookIds = p.books.mapTo(HashSet()) { it.id }
        val chapterIds = p.chapters.mapTo(HashSet()) { it.id }
        p.chapters.forEach { c ->
            if (c.bookId !in bookIds) throw BackupException("备份损坏：章「${c.title}」引用了不存在的书")
        }
        p.paragraphs.forEach { x ->
            if (x.chapterId !in chapterIds) throw BackupException("备份损坏：有段落引用了不存在的章")
        }
        p.paraNotes.forEach { x ->
            if (x.chapterId !in chapterIds) throw BackupException("备份损坏：有讲解引用了不存在的章")
        }
        p.chapterAssets.forEach { x ->
            if (x.chapterId !in chapterIds) throw BackupException("备份损坏：有章末资产引用了不存在的章")
        }
        p.quizAttempts.forEach { x ->
            if (x.chapterId !in chapterIds) throw BackupException("备份损坏：有做题记录引用了不存在的章")
        }
        p.reviewItems.forEach { x ->
            if (x.bookId !in bookIds || x.chapterId !in chapterIds) {
                throw BackupException("备份损坏：有复习排期引用了不存在的书或章")
            }
        }
        p.bookmarks.forEach { x ->
            if (x.bookId !in bookIds || x.chapterId !in chapterIds) {
                throw BackupException("备份损坏：有书签引用了不存在的书或章")
            }
        }
        p.qaHistory.forEach { x ->
            if (x.bookId !in bookIds) throw BackupException("备份损坏：有问答历史引用了不存在的书")
        }
        p.paraMemos.forEach { x ->
            if (x.bookId !in bookIds || x.chapterId !in chapterIds) {
                throw BackupException("备份损坏：有批注引用了不存在的书或章")
            }
        }
        p.readingStats.forEach { x ->
            if (x.bookId !in bookIds) throw BackupException("备份损坏：有阅读统计引用了不存在的书")
        }
        checkUnique(p.recallRecords.map { it.id }, "复述记录")
        p.recallRecords.forEach { x ->
            if (x.bookId !in bookIds || x.chapterId !in chapterIds) {
                throw BackupException("备份损坏：有复述记录引用了不存在的书或章")
            }
        }
        checkUnique(p.aiUsageLogs.map { it.id }, "用量账本")
    }

    private fun <T> checkUnique(ids: List<T>, what: String) {
        if (ids.toSet().size != ids.size) throw BackupException("备份损坏：${what}主键重复")
    }

    companion object {
        const val FORMAT_NAME = "studyfriend-backup"
        const val FORMAT_VERSION = 1
        const val FORMAT_VERSION_ZIP = 2

        /** 加密键后缀（SettingsRepository 的 *_enc 键）：导出排除、恢复不碰 */
        const val SETTING_ENC_SUFFIX = "_enc"

        private const val BATCH_SIZE = 500
        private const val IO_BUFFER_SIZE = 16 * 1024
        private const val MAX_MANIFEST_BYTES = 1024 * 1024
        private const val ZIP_MAGIC_0 = 0x50 // 'P'
        private const val ZIP_MAGIC_1 = 0x4B // 'K'

        private const val ENTRY_MANIFEST = "manifest.json"
        private const val ENTRY_BOOKS = "data/books.ndjson"
        private const val ENTRY_CHAPTERS = "data/chapters.ndjson"
        private const val ENTRY_PARAGRAPHS = "data/paragraphs.ndjson"
        private const val ENTRY_PARA_NOTES = "data/para_notes.ndjson"
        private const val ENTRY_CHAPTER_ASSETS = "data/chapter_assets.ndjson"
        private const val ENTRY_QUIZ_ATTEMPTS = "data/quiz_attempts.ndjson"
        private const val ENTRY_REVIEW_ITEMS = "data/review_items.ndjson"
        private const val ENTRY_REVIEW_LOGS = "data/review_log.ndjson"
        private const val ENTRY_FIGURES = "data/figures.ndjson"
        private const val ENTRY_BOOKMARKS = "data/bookmarks.ndjson"
        private const val ENTRY_QA_HISTORY = "data/qa_history.ndjson"
        private const val ENTRY_PARA_MEMOS = "data/para_memos.ndjson"
        private const val ENTRY_READING_STATS = "data/reading_stats.ndjson"
        private const val ENTRY_RECALL_RECORDS = "data/recall_records.ndjson"
        private const val ENTRY_AI_USAGE_LOGS = "data/ai_usage_logs.ndjson"
        private const val ENTRY_SETTINGS = "data/settings.ndjson"

        /** 导出：默认值也要写进文件（format/version 才会出现） */
        private val EXPORT_JSON = Json { encodeDefaults = true }

        /** 导入：未来版本新增字段不炸旧逻辑（version 闸已挡更高版本） */
        private val IMPORT_JSON = Json { ignoreUnknownKeys = true }
    }
}

/** 备份/恢复相关的人话异常（UI 直接展示 message） */
class BackupException(message: String) : Exception(message)

/** 备份文件统计（预览确认框与完成提示共用） */
data class BackupSummary(
    val exportedAt: Long,
    val books: Int,
    val chapters: Int,
    val paragraphs: Int,
    val paraNotes: Int,
    val chapterAssets: Int,
    val quizAttempts: Int,
    val reviewItems: Int,
    val bookmarks: Int,
    val qaHistory: Int,
    val paraMemos: Int,
    val readingStats: Int,
    val recallRecords: Int = 0,
    val aiUsageLogs: Int = 0,
    val reviewLogs: Int = 0,
    val figures: Int = 0,
    val figureFiles: Int = 0,
    val formatVersion: Int = BackupManager.FORMAT_VERSION,
)

@Serializable
private data class BackupZipManifest(
    val format: String = BackupManager.FORMAT_NAME,
    val version: Int = BackupManager.FORMAT_VERSION_ZIP,
    val exportedAt: Long = 0L,
    val includeFigures: Boolean = true,
    val includeReviewLogs: Boolean = true,
    val books: Int = 0,
    val chapters: Int = 0,
    val paragraphs: Int = 0,
    val paraNotes: Int = 0,
    val chapterAssets: Int = 0,
    val quizAttempts: Int = 0,
    val reviewItems: Int = 0,
    val bookmarks: Int = 0,
    val qaHistory: Int = 0,
    val paraMemos: Int = 0,
    val readingStats: Int = 0,
    val recallRecords: Int = 0,
    val aiUsageLogs: Int = 0,
    val reviewLogs: Int = 0,
    val figures: Int = 0,
    val figureFiles: Int = 0,
) {
    fun toSummary() = BackupSummary(
        exportedAt = exportedAt,
        books = books,
        chapters = chapters,
        paragraphs = paragraphs,
        paraNotes = paraNotes,
        chapterAssets = chapterAssets,
        quizAttempts = quizAttempts,
        reviewItems = reviewItems,
        bookmarks = bookmarks,
        qaHistory = qaHistory,
        paraMemos = paraMemos,
        readingStats = readingStats,
        recallRecords = recallRecords,
        aiUsageLogs = aiUsageLogs,
        reviewLogs = reviewLogs,
        figures = figures,
        figureFiles = figureFiles,
        formatVersion = version,
    )
}

// ---- DTO（@Serializable，字段与 Entity 一一对应；格式独立于 Room schema 演化） ----

@Serializable
private data class BackupPayload(
    val format: String = BackupManager.FORMAT_NAME,
    val version: Int = BackupManager.FORMAT_VERSION,
    val exportedAt: Long = 0,
    val books: List<BackupBook> = emptyList(),
    val chapters: List<BackupChapter> = emptyList(),
    val paragraphs: List<BackupParagraph> = emptyList(),
    val paraNotes: List<BackupParaNote> = emptyList(),
    val chapterAssets: List<BackupChapterAsset> = emptyList(),
    val quizAttempts: List<BackupQuizAttempt> = emptyList(),
    val reviewItems: List<BackupReviewItem> = emptyList(),
    val bookmarks: List<BackupBookmark> = emptyList(),
    val qaHistory: List<BackupQaHistory> = emptyList(),
    val paraMemos: List<BackupParaMemo> = emptyList(),
    val readingStats: List<BackupReadingStat> = emptyList(),
    val recallRecords: List<BackupRecallRecord> = emptyList(),
    val aiUsageLogs: List<BackupAiUsageLog> = emptyList(),
    val settings: List<BackupSetting> = emptyList(),
)

private fun BackupPayload.summary() = BackupSummary(
    exportedAt = exportedAt,
    books = books.size,
    chapters = chapters.size,
    paragraphs = paragraphs.size,
    paraNotes = paraNotes.size,
    chapterAssets = chapterAssets.size,
    quizAttempts = quizAttempts.size,
    reviewItems = reviewItems.size,
    bookmarks = bookmarks.size,
    qaHistory = qaHistory.size,
    paraMemos = paraMemos.size,
    readingStats = readingStats.size,
    recallRecords = recallRecords.size,
    aiUsageLogs = aiUsageLogs.size,
)

@Serializable
private data class BackupBook(
    val id: Long,
    val title: String,
    val author: String,
    val sourceType: String,
    val filePath: String,
    val status: String,
    val totalChapters: Int,
    val overviewJson: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val lastReadChapterId: Long? = null,
    val lastReadAt: Long? = null,
    val subject: String = "LAW",
)

private fun BookEntity.toBackup() = BackupBook(
    id, title, author, sourceType, filePath, status, totalChapters, overviewJson,
    createdAt, updatedAt, lastReadChapterId, lastReadAt, subject,
)

private fun BackupBook.toEntity() = BookEntity(
    id, title, author, sourceType, filePath, status, totalChapters, overviewJson,
    createdAt, updatedAt, lastReadChapterId, lastReadAt, subject,
)

@Serializable
private data class BackupChapter(
    val id: Long,
    val bookId: Long,
    val idx: Int,
    val title: String,
    val readState: String,
    val gist: String? = null,
    val keyTermsJson: String? = null,
    val level: Int = 1,
    val parentOrder: Int? = null,
    val calibrated: Boolean = false,
    val lastReadParaIdx: Int? = null,
)

private fun ChapterEntity.toBackup() =
    BackupChapter(id, bookId, idx, title, readState, gist, keyTermsJson, level, parentOrder, calibrated, lastReadParaIdx)

private fun BackupChapter.toEntity() =
    ChapterEntity(id, bookId, idx, title, readState, gist, keyTermsJson, level, parentOrder, calibrated, lastReadParaIdx)

@Serializable
private data class BackupParagraph(
    val id: Long,
    val chapterId: Long,
    val idx: Int,
    val text: String,
    val role: String,
    val aiAction: String = "NONE",
    val groupId: Long? = null,
    val why: String? = null,
    val pageNo: Int? = null,
)

private fun ParagraphEntity.toBackup() =
    BackupParagraph(id, chapterId, idx, text, role, aiAction, groupId, why, pageNo)

private fun BackupParagraph.toEntity() =
    ParagraphEntity(id, chapterId, idx, text, role, aiAction, groupId, why, pageNo)

@Serializable
private data class BackupParaNote(
    val id: Long,
    val chapterId: Long,
    val paraIds: String,
    val title: String,
    val friendly: String,
    val analogy: String? = null,
    val keyPointsJson: String,
    val memoryHook: String? = null,
    val questionsJson: String? = null,
    val model: String,
    val promptVersion: String,
    val createdAt: Long,
)

private fun ParaNoteEntity.toBackup() =
    BackupParaNote(id, chapterId, paraIds, title, friendly, analogy, keyPointsJson, memoryHook, questionsJson, model, promptVersion, createdAt)

private fun BackupParaNote.toEntity() =
    ParaNoteEntity(id, chapterId, paraIds, title, friendly, analogy, keyPointsJson, memoryHook, questionsJson, model, promptVersion, createdAt)

@Serializable
private data class BackupChapterAsset(
    val chapterId: Long,
    val summaryMd: String,
    val mindmapTree: String,
    val mindmapJson: String? = null,
    val memoryMd: String,
    val chainMd: String,
    val quizJson: String,
    val model: String,
    val promptVersion: String,
    val createdAt: Long,
)

private fun ChapterAssetEntity.toBackup() =
    BackupChapterAsset(chapterId, summaryMd, mindmapTree, mindmapJson, memoryMd, chainMd, quizJson, model, promptVersion, createdAt)

private fun BackupChapterAsset.toEntity() =
    ChapterAssetEntity(chapterId, summaryMd, mindmapTree, mindmapJson, memoryMd, chainMd, quizJson, model, promptVersion, createdAt)

@Serializable
private data class BackupQuizAttempt(
    val id: Long,
    val chapterId: Long,
    val qIndex: Int,
    val answer: String,
    val verdict: String,
    val feedback: String? = null,
    val createdAt: Long,
    /** 旧版备份缺省回退 SUMMARY；保留 NOTE 讲解自问作答身份 */
    val source: String = "SUMMARY",
)

private fun QuizAttemptEntity.toBackup() =
    BackupQuizAttempt(id, chapterId, qIndex, answer, verdict, feedback, createdAt, source)

private fun BackupQuizAttempt.toEntity() =
    QuizAttemptEntity(id, chapterId, qIndex, answer, verdict, feedback, createdAt, source)

@Serializable
private data class BackupReviewItem(
    val id: Long,
    val bookId: Long,
    val chapterId: Long,
    val title: String,
    val intervalIdx: Int,
    val dueAt: Long,
    val done: Boolean = false,
    val itemType: String = "CHAPTER",
    val fsrsState: Int = 1,
    val fsrsStability: Double? = null,
    val fsrsDifficulty: Double? = null,
    val fsrsLastReviewAt: Long? = null,
    val refKey: String = "",
)

private fun ReviewItemEntity.toBackup() = BackupReviewItem(
    id, bookId, chapterId, title, intervalIdx, dueAt, done,
    itemType = itemType,
    fsrsState = fsrsState, fsrsStability = fsrsStability,
    fsrsDifficulty = fsrsDifficulty, fsrsLastReviewAt = fsrsLastReviewAt,
    refKey = refKey,
)

private fun BackupReviewItem.toEntity() = ReviewItemEntity(
    id, bookId, chapterId, title, intervalIdx, dueAt, done,
    itemType = itemType,
    fsrsState = fsrsState, fsrsStability = fsrsStability,
    fsrsDifficulty = fsrsDifficulty, fsrsLastReviewAt = fsrsLastReviewAt,
    refKey = refKey,
)

@Serializable
private data class BackupReviewLog(
    val id: Long,
    val itemId: Long,
    val rating: Int,
    val stateBefore: Int,
    val stabilityBefore: Double? = null,
    val difficultyBefore: Double? = null,
    val dueBefore: Long,
    val scheduledDays: Double,
    val dueAt: Long,
    val reviewedAt: Long,
)

private fun ReviewLogEntity.toBackup() = BackupReviewLog(
    id, itemId, rating, stateBefore, stabilityBefore, difficultyBefore,
    dueBefore, scheduledDays, dueAt, reviewedAt,
)

private fun BackupReviewLog.toEntity() = ReviewLogEntity(
    id, itemId, rating, stateBefore, stabilityBefore, difficultyBefore,
    dueBefore, scheduledDays, dueAt, reviewedAt,
)

@Serializable
private data class BackupFigure(
    val id: Long,
    val bookId: Long,
    val chapterId: Long,
    val pageNo: Int,
    val ordAfterPara: Int,
    val bboxY0: Float,
    val seqNo: Int,
    val file: String,
    val width: Int,
    val height: Int,
    val format: String,
    val md5: String,
    val createdAt: Long,
)

private fun FigureEntity.toBackup() = BackupFigure(
    id, bookId, chapterId, pageNo, ordAfterPara, bboxY0, seqNo, file, width, height, format, md5, createdAt,
)

private fun BackupFigure.toEntity() = FigureEntity(
    id, bookId, chapterId, pageNo, ordAfterPara, bboxY0, seqNo, file, width, height, format, md5, createdAt,
)

@Serializable
private data class BackupBookmark(
    val id: Long,
    val bookId: Long,
    val chapterId: Long,
    val paraIdx: Int,
    val preview: String,
    val createdAt: Long,
)

private fun BookmarkEntity.toBackup() = BackupBookmark(id, bookId, chapterId, paraIdx, preview, createdAt)

private fun BackupBookmark.toEntity() = BookmarkEntity(id, bookId, chapterId, paraIdx, preview, createdAt)

@Serializable
private data class BackupQaHistory(
    val id: Long,
    val bookId: Long,
    val chapterId: Long,
    val chapterTitle: String,
    val question: String,
    val answer: String,
    val createdAt: Long,
    val quote: String = "",
    val myGuess: String = "",
)

private fun QaHistoryEntity.toBackup() =
    BackupQaHistory(id, bookId, chapterId, chapterTitle, question, answer, createdAt, quote, myGuess)

private fun BackupQaHistory.toEntity() =
    QaHistoryEntity(id, bookId, chapterId, chapterTitle, question, answer, createdAt, quote, myGuess)

@Serializable
private data class BackupParaMemo(
    val id: Long,
    val bookId: Long,
    val chapterId: Long,
    val paraId: Long,
    val paraIdx: Int,
    val quote: String,
    val text: String,
    val createdAt: Long,
    val kind: String = ParaMemoEntity.KIND_NOTE,
    val resolved: Boolean = false,
    val resolvedAt: Long? = null,
    val aiAnswer: String? = null,
)

private fun ParaMemoEntity.toBackup() =
    BackupParaMemo(id, bookId, chapterId, paraId, paraIdx, quote, text, createdAt, kind, resolved, resolvedAt, aiAnswer)

private fun BackupParaMemo.toEntity() =
    ParaMemoEntity(id, bookId, chapterId, paraId, paraIdx, quote, text, createdAt, kind, resolved, resolvedAt, aiAnswer)

@Serializable
private data class BackupRecallRecord(
    val id: Long,
    val bookId: Long,
    val chapterId: Long,
    val recallText: String,
    val score: Int,
    val grade: String,
    val coveredJson: String = "[]",
    val missedJson: String = "[]",
    val feedback: String = "",
    val createdAt: Long,
)

private fun RecallRecordEntity.toBackup() = BackupRecallRecord(
    id, bookId, chapterId, recallText, score, grade, coveredJson, missedJson, feedback, createdAt,
)

private fun BackupRecallRecord.toEntity() = RecallRecordEntity(
    id, bookId, chapterId, recallText, score, grade, coveredJson, missedJson, feedback, createdAt,
)

@Serializable
private data class BackupAiUsageLog(
    val id: Long,
    val profileId: String,
    val profileName: String,
    val model: String,
    val source: String,
    val promptTokens: Int,
    val completionTokens: Int,
    val totalTokens: Int,
    val costCny: Double,
    val createdAt: Long,
)

private fun AiUsageEntity.toBackup() = BackupAiUsageLog(
    id, profileId, profileName, model, source, promptTokens, completionTokens, totalTokens, costCny, createdAt,
)

private fun BackupAiUsageLog.toEntity() = AiUsageEntity(
    id, profileId, profileName, model, source, promptTokens, completionTokens, totalTokens, costCny, createdAt,
)

@Serializable
private data class BackupReadingStat(
    val bookId: Long,
    val day: String,
    val minutes: Int,
)

private fun ReadingStatEntity.toBackup() = BackupReadingStat(bookId, day, minutes)

private fun BackupReadingStat.toEntity() = ReadingStatEntity(bookId, day, minutes)

@Serializable
private data class BackupSetting(
    val key: String,
    val value: String,
)

private fun SettingEntity.toBackup() = BackupSetting(key, value)

private fun BackupSetting.toEntity() = SettingEntity(key, value)
