package com.studyfriend.app.data.sync

import androidx.room.withTransaction
import com.studyfriend.app.data.BookRepository
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.BookmarkEntity
import com.studyfriend.app.data.db.ChapterAssetEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.FigureEntity
import com.studyfriend.app.data.db.ParaMemoEntity
import com.studyfriend.app.data.db.ParaNoteEntity
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.QaHistoryEntity
import com.studyfriend.app.data.db.RecallRecordEntity
import com.studyfriend.app.data.db.QuizAttemptEntity
import com.studyfriend.app.data.db.ReadingStatEntity
import com.studyfriend.app.data.db.ReviewItemEntity
import com.studyfriend.app.data.db.StudyDatabase
import com.studyfriend.app.data.study.ParaIdsCodec
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * WebDAV 双端增量同步引擎（第 2 期）：
 * 1. 基于 `filesDir/sync/local_state.json` 零侵入追踪设备 ID、已同步书清单与删除墓碑；
 * 2. 依托内容指纹（syncKey）与业务逻辑哈希（contentHash / stateHash）跳过未变化文件；
 * 3. 在跨端落库时将章节序与段落序精确重映射为本机自增主键，保障批注、讲解卡、复习卡不串位。
 */
class WebDavSyncEngine(
    private val db: StudyDatabase,
    private val filesDir: File,
    private val transport: WebDavTransport,
    private val syncFigures: Boolean = true,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val syncDir = File(filesDir, "sync")
    private val localStateFile = File(syncDir, "local_state.json")
    private val bookRepo = BookRepository(db, filesDir)

    suspend fun sync(onProgress: (SyncProgress) -> Unit = {}): SyncReport {
        val now = nowProvider()
        val warnings = mutableListOf<String>()

        onProgress(SyncProgress("准备中", "正在检查远端目录与同步元数据"))
        val initialMeta = loadLocalMeta()
        val deviceId = initialMeta.deviceId.ifBlank { UUID.randomUUID().toString().replace("-", "").take(8) }
        val meta = initialMeta.copy(deviceId = deviceId)

        transport.ensureDir("")
        transport.ensureDir("books")
        if (syncFigures) transport.ensureDir("figures")

        onProgress(SyncProgress("拉取清单", "正在下载远端书籍索引"))
        val remoteManifest = loadRemoteManifest()

        // 读取本地全库快照并构建每本书的 syncKey / content / state
        val localSnapshot = readLocalSnapshot(meta, now)

        // 推导本机已删除书墓碑（此前在 knownBooks 中，但现在本机库里已找不到该 syncKey）
        val presentKeys = localSnapshot.booksByKey.keys
        val derivedDeletedBooks = meta.deletedBooks.toMutableMap()
        for ((_, prevKey) in meta.knownBooks) {
            if (prevKey !in presentKeys && prevKey !in derivedDeletedBooks) {
                derivedDeletedBooks[prevKey] = now
            }
        }

        val localEntries = localSnapshot.booksByKey.mapValues { it.value.entry }
        val (decisions, mergedDeletedBooks) = SyncMerger.mergeBookCatalog(
            localBooks = localEntries,
            remoteBooks = remoteManifest.books,
            localDeleted = derivedDeletedBooks,
            remoteDeleted = remoteManifest.deletedBooks,
            now = now,
        )

        val nextManifestBooks = remoteManifest.books.toMutableMap()
        val nextFigureIndex = remoteManifest.figureIndex.toMutableSet()
        val nextBaselines = meta.bookBaselines.toMutableMap()
        val nextKnownBooks = linkedMapOf<Long, String>()

        var uploadedBooks = 0
        var downloadedBooks = 0
        var mergedBooks = 0
        var deletedLocalBooks = 0
        var uploadedFigures = 0
        var downloadedFigures = 0
        var manifestDirty = mergedDeletedBooks != remoteManifest.deletedBooks

        val totalSteps = decisions.size.coerceAtLeast(1)
        var stepIdx = 0

        for ((syncKey, decision) in decisions) {
            stepIdx++
            val localBundle = localSnapshot.booksByKey[syncKey]
            val remoteEntry = remoteManifest.books[syncKey]
            val label = localBundle?.book?.title ?: remoteEntry?.title ?: syncKey

            when (decision) {
                BookCatalogDecision.UPLOAD_NEW -> {
                    localBundle!!
                    onProgress(SyncProgress("上传书籍 ($stepIdx/$totalSteps)", "《$label》"))
                    transport.ensureDir("books/$syncKey")
                    val contentBytes = json.encodeToString(localBundle.content).encodeToByteArray()
                    val stateBytes = json.encodeToString(localBundle.state).encodeToByteArray()
                    transport.putBytes("books/$syncKey/content.json", contentBytes)
                    transport.putBytes("books/$syncKey/state.json", stateBytes)
                    if (syncFigures) {
                        uploadedFigures += uploadMissingFigures(
                            bookId = localBundle.book.id,
                            figures = localBundle.content.figures,
                            figureIndex = nextFigureIndex,
                            warnings = warnings,
                        )
                    }
                    nextManifestBooks[syncKey] = localBundle.entry
                    nextKnownBooks[localBundle.book.id] = syncKey
                    nextBaselines[syncKey] = buildBaseline(
                        contentHash = localBundle.entry.contentHash,
                        stateHash = localBundle.entry.stateHash,
                        state = localBundle.state,
                        deviceId = deviceId,
                    )
                    uploadedBooks++
                    manifestDirty = true
                }

                BookCatalogDecision.DOWNLOAD_NEW -> {
                    onProgress(SyncProgress("下载书籍 ($stepIdx/$totalSteps)", "《$label》"))
                    val contentBytes = transport.getBytes("books/$syncKey/content.json")
                    val stateBytes = transport.getBytes("books/$syncKey/state.json")
                    if (contentBytes == null || stateBytes == null) {
                        warnings += "《$label》远端文件不完整，已跳过本次下载"
                        continue
                    }
                    val remoteContent = decodeJson<RemoteBookContent>(contentBytes)
                    val remoteState = decodeJson<RemoteBookState>(stateBytes)
                    if (remoteContent == null || remoteState == null) {
                        warnings += "《$label》远端格式无法解析，已跳过"
                        continue
                    }
                    val downloadedFigBytes = if (syncFigures) {
                        downloadFiguresToMemory(remoteContent.figures, warnings)
                    } else {
                        emptyMap()
                    }
                    downloadedFigures += downloadedFigBytes.size
                    val newBookId = insertDownloadedBook(remoteContent, remoteState, downloadedFigBytes, warnings)
                    nextKnownBooks[newBookId] = syncKey
                    nextBaselines[syncKey] = buildBaseline(
                        contentHash = contentHash(remoteContent),
                        stateHash = stateHash(remoteState),
                        state = remoteState,
                        deviceId = deviceId,
                    )
                    downloadedBooks++
                }

                BookCatalogDecision.MERGE -> {
                    localBundle!!
                    remoteEntry!!
                    nextKnownBooks[localBundle.book.id] = syncKey
                    val needContentSync = remoteEntry.contentHash != localBundle.entry.contentHash
                    val needStateSync = remoteEntry.stateHash != localBundle.entry.stateHash
                    val missingRemoteFigs = if (syncFigures) {
                        localBundle.content.figures.filter { it.md5 !in nextFigureIndex }
                    } else emptyList()
                    val missingLocalFigs = if (syncFigures) {
                        localBundle.figures.filter { f -> !hasLocalFigureFile(localBundle.book.id, f) }
                    } else emptyList()

                    if (!needContentSync && !needStateSync && missingRemoteFigs.isEmpty() && missingLocalFigs.isEmpty()) {
                        // 完全一致，仅确保基线存在
                        nextBaselines[syncKey] = buildBaseline(
                            contentHash = localBundle.entry.contentHash,
                            stateHash = localBundle.entry.stateHash,
                            state = localBundle.state,
                            deviceId = deviceId,
                        )
                        continue
                    }

                    onProgress(SyncProgress("增量合并 ($stepIdx/$totalSteps)", "《$label》"))
                    transport.ensureDir("books/$syncKey")

                    // 1. 内容合并（仅当 contentHash 不同时才拉远端 content.json）
                    val mergedContent: RemoteBookContent
                    val finalContentHash: String
                    if (needContentSync) {
                        val rBytes = transport.getBytes("books/$syncKey/content.json")
                        val rContent = rBytes?.let { decodeJson<RemoteBookContent>(it) }
                        if (rContent != null) {
                            mergedContent = SyncMerger.mergeBookContent(localBundle.content, rContent)
                            finalContentHash = contentHash(mergedContent)
                            if (finalContentHash != remoteEntry.contentHash) {
                                transport.putBytes(
                                    "books/$syncKey/content.json",
                                    json.encodeToString(mergedContent).encodeToByteArray(),
                                )
                                manifestDirty = true
                            }
                        } else {
                            mergedContent = localBundle.content
                            finalContentHash = localBundle.entry.contentHash
                            transport.putBytes(
                                "books/$syncKey/content.json",
                                json.encodeToString(mergedContent).encodeToByteArray(),
                            )
                            manifestDirty = true
                        }
                    } else {
                        mergedContent = localBundle.content
                        finalContentHash = localBundle.entry.contentHash
                    }

                    // 2. 状态合并（仅当 stateHash 不同时才拉远端 state.json）
                    val mergedState: RemoteBookState
                    val finalStateHash: String
                    if (needStateSync) {
                        val sBytes = transport.getBytes("books/$syncKey/state.json")
                        val rState = sBytes?.let { decodeJson<RemoteBookState>(it) }
                        if (rState != null) {
                            mergedState = SyncMerger.mergeBookState(localBundle.state, rState, now = now)
                            finalStateHash = stateHash(mergedState)
                            if (finalStateHash != remoteEntry.stateHash) {
                                transport.putBytes(
                                    "books/$syncKey/state.json",
                                    json.encodeToString(mergedState).encodeToByteArray(),
                                )
                                manifestDirty = true
                            }
                        } else {
                            mergedState = localBundle.state
                            finalStateHash = localBundle.entry.stateHash
                            transport.putBytes(
                                "books/$syncKey/state.json",
                                json.encodeToString(mergedState).encodeToByteArray(),
                            )
                            manifestDirty = true
                        }
                    } else {
                        mergedState = localBundle.state
                        finalStateHash = localBundle.entry.stateHash
                    }

                    // 3. 插图双向按 md5 补齐
                    val figBytesToSave = linkedMapOf<String, ByteArray>()
                    if (syncFigures) {
                        uploadedFigures += uploadMissingFigures(
                            bookId = localBundle.book.id,
                            figures = mergedContent.figures,
                            figureIndex = nextFigureIndex,
                            warnings = warnings,
                        ).also { if (it > 0) manifestDirty = true }

                        val localFigByMd5 = localBundle.figures.associateBy { it.md5 }
                        for (sf in mergedContent.figures) {
                            val localFig = localFigByMd5[sf.md5]
                            val needsDownload = localFig == null || !hasLocalFigureFile(localBundle.book.id, localFig)
                            if (needsDownload && !figBytesToSave.containsKey(sf.md5)) {
                                val bytes = runCatching { transport.getBytes("figures/${sf.md5}.${sf.format}") }.getOrNull()
                                if (bytes != null) {
                                    figBytesToSave[sf.md5] = bytes
                                } else {
                                    warnings += "插图下载缺失（p${sf.pageNo}）"
                                }
                            }
                        }
                        downloadedFigures += figBytesToSave.size
                    }

                    // 4. 仅当内容、状态或插图在本机有缺失/变更时才落库更新本机 Room
                    val localNeedsWrite = finalContentHash != localBundle.entry.contentHash ||
                        finalStateHash != localBundle.entry.stateHash ||
                        figBytesToSave.isNotEmpty()
                    if (localNeedsWrite) {
                        applyMergedBookToLocal(
                            localBundle = localBundle,
                            mergedContent = mergedContent,
                            mergedState = mergedState,
                            downloadedFigs = figBytesToSave,
                            warnings = warnings,
                        )
                    }

                    nextManifestBooks[syncKey] = BookManifestEntry(
                        syncKey = syncKey,
                        title = mergedState.bookTitle.ifBlank { mergedContent.title },
                        author = mergedState.bookAuthor,
                        updatedAt = maxOf(mergedState.bookUpdatedAt, mergedContent.contentUpdatedAt),
                        contentHash = finalContentHash,
                        stateHash = finalStateHash,
                        figureMd5s = mergedContent.figures.map { it.md5 }.distinct(),
                    )
                    nextBaselines[syncKey] = buildBaseline(
                        contentHash = finalContentHash,
                        stateHash = finalStateHash,
                        state = mergedState,
                        deviceId = deviceId,
                    )
                    mergedBooks++
                }

                BookCatalogDecision.DELETE_LOCAL -> {
                    localBundle?.let { bundle ->
                        onProgress(SyncProgress("清理已删书籍 ($stepIdx/$totalSteps)", "《$label》"))
                        bookRepo.removeBook(bundle.book)
                        nextBaselines.remove(syncKey)
                        deletedLocalBooks++
                    }
                    if (nextManifestBooks.remove(syncKey) != null) {
                        manifestDirty = true
                    }
                }

                BookCatalogDecision.KEEP_DELETED_REMOTE -> {
                    if (nextManifestBooks.remove(syncKey) != null) {
                        manifestDirty = true
                    }
                    nextBaselines.remove(syncKey)
                }
            }
        }

        if (manifestDirty) {
            onProgress(SyncProgress("收尾中", "正在更新远端索引清单"))
            val updatedManifest = SyncManifest(
                schemaVersion = 1,
                updatedAt = now,
                deviceId = deviceId,
                books = nextManifestBooks,
                deletedBooks = mergedDeletedBooks,
                figureIndex = nextFigureIndex,
            )
            transport.putBytes("manifest.json", json.encodeToString(updatedManifest).encodeToByteArray())
        }

        saveLocalMetaAtomic(
            SyncLocalMeta(
                deviceId = deviceId,
                knownBooks = nextKnownBooks,
                deletedBooks = mergedDeletedBooks,
                bookBaselines = nextBaselines,
            ),
        )

        return SyncReport(
            uploadedBooks = uploadedBooks,
            downloadedBooks = downloadedBooks,
            mergedBooks = mergedBooks,
            deletedLocalBooks = deletedLocalBooks,
            uploadedFigures = uploadedFigures,
            downloadedFigures = downloadedFigures,
            warnings = warnings,
            syncedAt = now,
        )
    }

    // ============ 本地读取与构造 ============

    private class LocalBookBundle(
        val syncKey: String,
        val book: BookEntity,
        val chapters: List<ChapterEntity>,
        val paragraphs: List<ParagraphEntity>,
        val figures: List<FigureEntity>,
        val paraNotes: List<ParaNoteEntity>,
        val chapterAssets: List<ChapterAssetEntity>,
        val quizAttempts: List<QuizAttemptEntity>,
        val reviewItems: List<ReviewItemEntity>,
        val bookmarks: List<BookmarkEntity>,
        val qaHistory: List<QaHistoryEntity>,
        val paraMemos: List<ParaMemoEntity>,
        val recallRecords: List<RecallRecordEntity>,
        val content: RemoteBookContent,
        val state: RemoteBookState,
        val entry: BookManifestEntry,
    )

    private class LocalDbSnapshot(val booksByKey: Map<String, LocalBookBundle>)

    private suspend fun readLocalSnapshot(meta: SyncLocalMeta, now: Long): LocalDbSnapshot {
        val dao = db.backupDao()
        val allBooks = dao.allBooks().filter { it.status == DbValues.BOOK_READY }
        val allChapters = dao.allChapters().groupBy { it.bookId }
        val allParagraphs = dao.allParagraphs().groupBy { it.chapterId }
        val allParaNotes = dao.allParaNotes().groupBy { it.chapterId }
        val allAssets = dao.allChapterAssets().associateBy { it.chapterId }
        val allAttempts = dao.allQuizAttempts().groupBy { it.chapterId }
        val allReviews = dao.allReviewItems().groupBy { it.bookId }
        val allBookmarks = dao.allBookmarks().groupBy { it.bookId }
        val allQa = dao.allQaHistory().groupBy { it.bookId }
        val allMemos = dao.allParaMemos().groupBy { it.bookId }
        val allRecalls = db.recallRecordDao().allOnce().groupBy { it.bookId }
        val allStats = dao.allReadingStats().groupBy { it.bookId }

        val byKey = linkedMapOf<String, LocalBookBundle>()
        for (book in allBooks) {
            val chs = allChapters[book.id].orEmpty().sortedBy { it.idx }
            val parasByCh = chs.associate { it.id to allParagraphs[it.id].orEmpty().sortedBy { p -> p.idx } }
            val syncKey = SyncBookKey.computeBookSyncKey(book, chs, parasByCh)
            val baseline = meta.bookBaselines[syncKey]
            val chIdxById = chs.associate { it.id to it.idx }
            val bookParas = chs.flatMap { parasByCh[it.id].orEmpty() }
            val paraIdxById = bookParas.associate { it.id to it.idx }
            val chIdsSet = chs.map { it.id }.toSet()

            val bookNotes = chs.flatMap { allParaNotes[it.id].orEmpty() }
            val bookAssets = chs.mapNotNull { allAssets[it.id] }
            val bookAttempts = chs.flatMap { allAttempts[it.id].orEmpty() }
            val bookReviews = allReviews[book.id].orEmpty()
            val bookBookmarks = allBookmarks[book.id].orEmpty()
            val bookQa = allQa[book.id].orEmpty()
            val bookMemos = allMemos[book.id].orEmpty()
            val bookRecalls = allRecalls[book.id].orEmpty()
            val bookStats = allStats[book.id].orEmpty()
            val bookFigs = db.figureDao().byBookOnce(book.id)

            val syncChapters = chs.map { c ->
                SyncChapter(
                    idx = c.idx,
                    title = c.title,
                    level = c.level,
                    parentOrder = c.parentOrder,
                    calibrated = c.calibrated,
                    gist = c.gist,
                    keyTermsJson = c.keyTermsJson,
                )
            }.sortedBy { it.idx }
            val syncParagraphs = chs.flatMap { c ->
                parasByCh[c.id].orEmpty().map { p ->
                    SyncParagraph(
                        chapterIdx = c.idx,
                        idx = p.idx,
                        text = p.text,
                        role = p.role,
                        aiAction = p.aiAction,
                        groupHeadIdx = p.groupId?.let { paraIdxById[it] },
                        why = p.why,
                        pageNo = p.pageNo,
                    )
                }
            }.sortedWith(compareBy<SyncParagraph> { it.chapterIdx }.thenBy { it.idx })
            val syncNotes = bookNotes.mapNotNull { n ->
                val chIdx = chIdxById[n.chapterId] ?: return@mapNotNull null
                val pIdxs = ParaIdsCodec.decode(n.paraIds).mapNotNull { paraIdxById[it] }.sorted()
                if (pIdxs.isEmpty()) return@mapNotNull null
                SyncParaNote(
                    chapterIdx = chIdx,
                    paraIdxs = pIdxs,
                    title = n.title,
                    friendly = n.friendly,
                    analogy = n.analogy,
                    keyPointsJson = n.keyPointsJson,
                    memoryHook = n.memoryHook,
                    questionsJson = n.questionsJson,
                    model = n.model,
                    promptVersion = n.promptVersion,
                    createdAt = n.createdAt,
                )
            }.sortedWith(compareBy<SyncParaNote> { it.chapterIdx }.thenBy { it.paraIdxs.minOrNull() ?: 0 })
            val syncAssets = bookAssets.mapNotNull { a ->
                val chIdx = chIdxById[a.chapterId] ?: return@mapNotNull null
                SyncChapterAsset(
                    chapterIdx = chIdx,
                    summaryMd = a.summaryMd,
                    mindmapTree = a.mindmapTree,
                    mindmapJson = a.mindmapJson,
                    memoryMd = a.memoryMd,
                    chainMd = a.chainMd,
                    quizJson = a.quizJson,
                    model = a.model,
                    promptVersion = a.promptVersion,
                    createdAt = a.createdAt,
                )
            }.sortedBy { it.chapterIdx }
            val syncFigs = bookFigs.mapNotNull { f ->
                val chIdx = chIdxById[f.chapterId] ?: return@mapNotNull null
                SyncFigure(
                    chapterIdx = chIdx,
                    pageNo = f.pageNo,
                    ordAfterPara = f.ordAfterPara,
                    bboxY0 = f.bboxY0,
                    seqNo = f.seqNo,
                    width = f.width,
                    height = f.height,
                    format = f.format,
                    md5 = f.md5,
                    createdAt = f.createdAt,
                )
            }.sortedWith(compareBy<SyncFigure> { it.pageNo }.thenBy { it.seqNo }.thenBy { it.ordAfterPara })
            val latestAiTime = maxOf(
                book.updatedAt,
                bookNotes.maxOfOrNull { it.createdAt } ?: 0L,
                bookAssets.maxOfOrNull { it.createdAt } ?: 0L,
                bookFigs.maxOfOrNull { it.createdAt } ?: 0L,
            )
            val content = RemoteBookContent(
                syncKey = syncKey,
                title = book.title,
                author = book.author,
                sourceType = book.sourceType,
                filePath = book.filePath,
                status = book.status,
                totalChapters = book.totalChapters,
                createdAt = book.createdAt,
                contentUpdatedAt = latestAiTime,
                chapters = syncChapters,
                paragraphs = syncParagraphs,
                paraNotes = syncNotes,
                chapterAssets = syncAssets,
                figures = syncFigs,
                subject = book.subject,
            )

            // 构造章节进度（对比基线保稳定时间戳，并与 SyncMerger 排序完全对齐）
            val chProgress = chs.map { c ->
                val prev = baseline?.chapterProgress?.get(c.idx)
                val unchanged = prev != null && prev.readState == c.readState && prev.lastReadParaIdx == c.lastReadParaIdx
                SyncChapterProgress(
                    chapterIdx = c.idx,
                    readState = c.readState,
                    lastReadParaIdx = c.lastReadParaIdx,
                    updatedAt = if (unchanged) prev!!.updatedAt else (book.lastReadAt ?: now),
                )
            }.sortedBy { it.chapterIdx }
            val syncBookmarks = bookBookmarks.mapNotNull { b ->
                val chIdx = chIdxById[b.chapterId] ?: return@mapNotNull null
                SyncBookmark(chIdx, b.paraIdx, b.preview, b.createdAt)
            }.sortedWith(compareByDescending<SyncBookmark> { it.createdAt }.thenBy { it.chapterIdx }.thenBy { it.paraIdx })
            val curBmKeys = syncBookmarks.map { SyncBookKey.bookmarkKey(it.chapterIdx, it.paraIdx) }.toSet()
            val delBookmarksRaw = SyncMerger.mergeTombstones(baseline?.deletedBookmarks.orEmpty(), emptyMap(), now)
            for (prevK in baseline?.bookmarkKeys.orEmpty()) {
                if (prevK !in curBmKeys && prevK !in delBookmarksRaw) {
                    delBookmarksRaw[prevK] = now
                }
            }
            val delBookmarks = delBookmarksRaw.toSortedMap()

            val syncMemos = bookMemos.mapNotNull { m ->
                val chIdx = chIdxById[m.chapterId] ?: return@mapNotNull null
                SyncMemo(
                    chapterIdx = chIdx,
                    paraIdx = m.paraIdx,
                    quote = m.quote,
                    text = m.text,
                    createdAt = m.createdAt,
                    kind = m.kind,
                    resolved = m.resolved,
                    resolvedAt = m.resolvedAt,
                    aiAnswer = m.aiAnswer,
                )
            }.sortedWith(compareByDescending<SyncMemo> { it.createdAt }.thenBy { it.chapterIdx }.thenBy { it.paraIdx })
            val curMemoKeys = syncMemos.map {
                SyncBookKey.memoKey(it.chapterIdx, it.paraIdx, it.kind, it.createdAt, it.quote)
            }.toSet()
            val delMemosRaw = SyncMerger.mergeTombstones(baseline?.deletedMemos.orEmpty(), emptyMap(), now)
            for (prevK in baseline?.memoKeys.orEmpty()) {
                if (prevK !in curMemoKeys && prevK !in delMemosRaw) {
                    delMemosRaw[prevK] = now
                }
            }
            val delMemos = delMemosRaw.toSortedMap()

            val syncQa = bookQa.mapNotNull { q ->
                val chIdx = if (q.chapterId in chIdsSet) chIdxById[q.chapterId] ?: -1 else -1
                SyncQa(chIdx, q.chapterTitle, q.question, q.answer, q.createdAt, q.quote, q.myGuess)
            }.sortedWith(compareByDescending<SyncQa> { it.createdAt }.thenBy { it.chapterIdx }).take(50)
            val syncAttempts = bookAttempts.mapNotNull { a ->
                val chIdx = chIdxById[a.chapterId] ?: return@mapNotNull null
                SyncQuizAttempt(chIdx, a.qIndex, a.answer, a.verdict, a.feedback, a.createdAt, a.source)
            }.sortedWith(compareBy<SyncQuizAttempt> { it.createdAt }.thenBy { it.chapterIdx }.thenBy { it.qIndex })
            val syncReviews = bookReviews.mapNotNull { r ->
                val chIdx = chIdxById[r.chapterId] ?: return@mapNotNull null
                SyncReviewItem(
                    chapterIdx = chIdx,
                    title = r.title,
                    itemType = r.itemType,
                    intervalIdx = r.intervalIdx,
                    dueAt = r.dueAt,
                    done = r.done,
                    fsrsState = r.fsrsState,
                    fsrsStability = r.fsrsStability,
                    fsrsDifficulty = r.fsrsDifficulty,
                    fsrsLastReviewAt = r.fsrsLastReviewAt,
                    refKey = r.refKey,
                )
            }.sortedWith(compareBy<SyncReviewItem> { it.chapterIdx }.thenBy { it.itemType }.thenBy { it.title })
            val syncRecalls = bookRecalls.mapNotNull { rec ->
                val chIdx = chIdxById[rec.chapterId] ?: return@mapNotNull null
                SyncRecallRecord(
                    chapterIdx = chIdx,
                    recallText = rec.recallText,
                    score = rec.score,
                    grade = rec.grade,
                    coveredJson = rec.coveredJson,
                    missedJson = rec.missedJson,
                    feedback = rec.feedback,
                    createdAt = rec.createdAt,
                )
            }.sortedWith(compareByDescending<SyncRecallRecord> { it.createdAt }.thenBy { it.chapterIdx })

            // 计算本机当前阅读分钟在 deviceId 名下的累计额，并保留基线中的其他设备份额以保证 stateHash 幂等
            val statsMapRaw = linkedMapOf<String, MutableMap<String, Int>>()
            for ((day, devMap) in baseline?.syncedReadingStats.orEmpty()) {
                statsMapRaw[day] = devMap.toMutableMap()
            }
            for (st in bookStats) {
                val prevSyncedTotal = baseline?.syncedTotalMinutesByDay?.get(st.day) ?: 0
                val prevSyncedDev = baseline?.syncedDeviceMinutesByDay?.get(st.day) ?: 0
                val delta = (st.minutes - prevSyncedTotal).coerceAtLeast(0)
                val curDevTotal = prevSyncedDev + delta
                if (curDevTotal > 0) {
                    val dayMap = statsMapRaw.getOrPut(st.day) { linkedMapOf() }
                    dayMap[meta.deviceId] = curDevTotal
                }
            }
            val statsMap = statsMapRaw.keys.sorted().associateWith { day ->
                statsMapRaw.getValue(day).toSortedMap()
            }

            val state = RemoteBookState(
                syncKey = syncKey,
                bookTitle = book.title,
                bookAuthor = book.author,
                overviewJson = book.overviewJson,
                bookUpdatedAt = book.updatedAt,
                lastReadChapterIdx = book.lastReadChapterId?.let { chIdxById[it] },
                lastReadAt = book.lastReadAt,
                chapterProgress = chProgress,
                bookmarks = syncBookmarks,
                memos = syncMemos,
                qaHistory = syncQa,
                quizAttempts = syncAttempts,
                reviewItems = syncReviews,
                recallRecords = syncRecalls,
                readingStats = statsMap,
                deletedBookmarks = delBookmarks,
                deletedMemos = delMemos,
            )

            val cHash = contentHash(content)
            val sHash = stateHash(state)
            val entry = BookManifestEntry(
                syncKey = syncKey,
                title = book.title,
                author = book.author,
                updatedAt = maxOf(book.updatedAt, book.lastReadAt ?: 0L, latestAiTime),
                contentHash = cHash,
                stateHash = sHash,
                figureMd5s = syncFigs.map { it.md5 }.distinct(),
            )
            byKey[syncKey] = LocalBookBundle(
                syncKey = syncKey,
                book = book,
                chapters = chs,
                paragraphs = bookParas,
                figures = bookFigs,
                paraNotes = bookNotes,
                chapterAssets = bookAssets,
                quizAttempts = bookAttempts,
                reviewItems = bookReviews,
                bookmarks = bookBookmarks,
                qaHistory = bookQa,
                paraMemos = bookMemos,
                recallRecords = bookRecalls,
                content = content,
                state = state,
                entry = entry,
            )
        }
        return LocalDbSnapshot(byKey)
    }

    // ============ 远端数据写入本地 Room（全事务 + ID 重映射） ============

    private suspend fun insertDownloadedBook(
        content: RemoteBookContent,
        state: RemoteBookState,
        figBytesByMd5: Map<String, ByteArray>,
        warnings: MutableList<String>,
    ): Long = db.withTransaction {
        val progressByChIdx = state.chapterProgress.associateBy { it.chapterIdx }
        val sortedChapters = content.chapters.sortedBy { it.idx }
        val newBookId = db.bookDao().insert(
            BookEntity(
                title = state.bookTitle.ifBlank { content.title },
                author = state.bookAuthor,
                sourceType = content.sourceType,
                filePath = content.filePath,
                status = DbValues.BOOK_READY,
                totalChapters = content.totalChapters,
                overviewJson = state.overviewJson,
                createdAt = content.createdAt,
                updatedAt = maxOf(content.contentUpdatedAt, state.bookUpdatedAt),
                lastReadChapterId = null,
                lastReadAt = state.lastReadAt,
                subject = content.subject,
            ),
        )

        val chapterIdByIdx = linkedMapOf<Int, Long>()
        val paraIdByChAndIdx = linkedMapOf<Pair<Int, Int>, Long>()

        val parasGrouped = content.paragraphs.groupBy { it.chapterIdx }
        for (sc in sortedChapters) {
            val prog = progressByChIdx[sc.idx]
            val chId = db.chapterDao().insertAll(
                listOf(
                    ChapterEntity(
                        bookId = newBookId,
                        idx = sc.idx,
                        title = sc.title,
                        readState = prog?.readState ?: DbValues.READ_NOT,
                        gist = sc.gist,
                        keyTermsJson = sc.keyTermsJson,
                        level = sc.level,
                        parentOrder = sc.parentOrder,
                        calibrated = sc.calibrated,
                        lastReadParaIdx = prog?.lastReadParaIdx,
                    ),
                ),
            )[0]
            chapterIdByIdx[sc.idx] = chId

            val chParas = parasGrouped[sc.idx].orEmpty().sortedBy { it.idx }
            if (chParas.isNotEmpty()) {
                val insertedParaIds = db.paragraphDao().insertAll(
                    chParas.map { sp ->
                        ParagraphEntity(
                            chapterId = chId,
                            idx = sp.idx,
                            text = sp.text,
                            role = sp.role,
                            aiAction = sp.aiAction,
                            groupId = null, // 插入拿到真实自增 ID 后回填
                            why = sp.why,
                            pageNo = sp.pageNo,
                        )
                    },
                )
                chParas.forEachIndexed { i, sp ->
                    paraIdByChAndIdx[sc.idx to sp.idx] = insertedParaIds[i]
                }
                // 回填 GROUP 段落的本机 groupId
                chParas.forEachIndexed { i, sp ->
                    val headIdx = sp.groupHeadIdx
                    if (headIdx != null) {
                        val headParaId = paraIdByChAndIdx[sc.idx to headIdx]
                        if (headParaId != null) {
                            db.paragraphDao().updateAiAction(insertedParaIds[i], sp.aiAction, headParaId, sp.why)
                        }
                    }
                }
            }
        }

        // 回填书级 lastReadChapterId
        state.lastReadChapterIdx?.let { lIdx ->
            chapterIdByIdx[lIdx]?.let { cid ->
                if (state.lastReadAt != null) {
                    db.bookDao().markReading(newBookId, cid, state.lastReadAt)
                }
            }
        }

        // 插入讲解卡（paraIdxs 重映射为本机 paraIds）
        for (sn in content.paraNotes) {
            val chId = chapterIdByIdx[sn.chapterIdx] ?: continue
            val mappedIds = sn.paraIdxs.mapNotNull { paraIdByChAndIdx[sn.chapterIdx to it] }
            if (mappedIds.isEmpty()) continue
            db.paraNoteDao().insert(
                ParaNoteEntity(
                    chapterId = chId,
                    paraIds = ParaIdsCodec.encode(mappedIds),
                    title = sn.title,
                    friendly = sn.friendly,
                    analogy = sn.analogy,
                    keyPointsJson = sn.keyPointsJson,
                    memoryHook = sn.memoryHook,
                    questionsJson = sn.questionsJson,
                    model = sn.model,
                    promptVersion = sn.promptVersion,
                    createdAt = sn.createdAt,
                ),
            )
        }

        // 插入章末资产
        for (sa in content.chapterAssets) {
            val chId = chapterIdByIdx[sa.chapterIdx] ?: continue
            db.chapterAssetDao().upsert(
                ChapterAssetEntity(
                    chapterId = chId,
                    summaryMd = sa.summaryMd,
                    mindmapTree = sa.mindmapTree,
                    mindmapJson = sa.mindmapJson,
                    memoryMd = sa.memoryMd,
                    chainMd = sa.chainMd,
                    quizJson = sa.quizJson,
                    model = sa.model,
                    promptVersion = sa.promptVersion,
                    createdAt = sa.createdAt,
                ),
            )
        }

        // 插入书签
        for (bm in state.bookmarks) {
            val chId = chapterIdByIdx[bm.chapterIdx] ?: continue
            db.bookmarkDao().insert(
                BookmarkEntity(
                    bookId = newBookId,
                    chapterId = chId,
                    paraIdx = bm.paraIdx,
                    preview = bm.preview,
                    createdAt = bm.createdAt,
                ),
            )
        }

        // 插入批注 / 存疑（paraId 重映射）
        for (m in state.memos) {
            val chId = chapterIdByIdx[m.chapterIdx] ?: continue
            val mappedParaId = paraIdByChAndIdx[m.chapterIdx to m.paraIdx] ?: -1L
            db.paraMemoDao().insert(
                ParaMemoEntity(
                    bookId = newBookId,
                    chapterId = chId,
                    paraId = mappedParaId,
                    paraIdx = m.paraIdx,
                    quote = m.quote,
                    text = m.text,
                    createdAt = m.createdAt,
                    kind = m.kind,
                    resolved = m.resolved,
                    resolvedAt = m.resolvedAt,
                    aiAnswer = m.aiAnswer,
                ),
            )
        }

        // 插入随手问历史（chapterId 不强求 FK，找不到时记 -1L）
        for (q in state.qaHistory.take(50)) {
            val chId = chapterIdByIdx[q.chapterIdx] ?: -1L
            db.qaHistoryDao().insert(
                QaHistoryEntity(
                    bookId = newBookId,
                    chapterId = chId,
                    chapterTitle = q.chapterTitle,
                    question = q.question,
                    answer = q.answer,
                    createdAt = q.createdAt,
                    quote = q.quote,
                    myGuess = q.myGuess,
                ),
            )
        }

        // 插入做题记录
        for (a in state.quizAttempts) {
            val chId = chapterIdByIdx[a.chapterIdx] ?: continue
            db.quizAttemptDao().insert(
                QuizAttemptEntity(
                    chapterId = chId,
                    qIndex = a.qIndex,
                    answer = a.answer,
                    verdict = a.verdict,
                    feedback = a.feedback,
                    createdAt = a.createdAt,
                    source = a.source,
                ),
            )
        }

        // 插入复习卡
        val reviewEntities = state.reviewItems.mapNotNull { r ->
            val chId = chapterIdByIdx[r.chapterIdx] ?: return@mapNotNull null
            ReviewItemEntity(
                bookId = newBookId,
                chapterId = chId,
                title = r.title,
                intervalIdx = r.intervalIdx,
                dueAt = r.dueAt,
                done = r.done,
                itemType = r.itemType,
                fsrsState = r.fsrsState,
                fsrsStability = r.fsrsStability,
                fsrsDifficulty = r.fsrsDifficulty,
                fsrsLastReviewAt = r.fsrsLastReviewAt,
                refKey = r.refKey,
            )
        }
        if (reviewEntities.isNotEmpty()) db.reviewItemDao().insertAll(reviewEntities)

        // 插入合书复述记录
        val recallEntities = state.recallRecords.mapNotNull { rec ->
            val chId = chapterIdByIdx[rec.chapterIdx] ?: return@mapNotNull null
            RecallRecordEntity(
                bookId = newBookId,
                chapterId = chId,
                recallText = rec.recallText,
                score = rec.score,
                grade = rec.grade,
                coveredJson = rec.coveredJson,
                missedJson = rec.missedJson,
                feedback = rec.feedback,
                createdAt = rec.createdAt,
            )
        }
        if (recallEntities.isNotEmpty()) db.recallRecordDao().insertAll(recallEntities)

        // 插入阅读时长（总分钟 = 各设备份额之和）
        for ((day, devMap) in state.readingStats) {
            val sumMin = devMap.values.sum()
            if (sumMin > 0) db.readingStatDao().upsert(ReadingStatEntity(newBookId, day, sumMin))
        }

        // 写图文件并落库 FigureEntity（写磁盘失败的不写行）
        if (content.figures.isNotEmpty() && figBytesByMd5.isNotEmpty()) {
            val figDir = File(filesDir, "figures/$newBookId").apply { mkdirs() }
            val toInsert = mutableListOf<FigureEntity>()
            for (sf in content.figures) {
                val chId = chapterIdByIdx[sf.chapterIdx] ?: continue
                val bytes = figBytesByMd5[sf.md5] ?: continue
                val rel = "figures/$newBookId/p${sf.pageNo}_f${sf.seqNo}.${sf.format}"
                val target = File(figDir, "p${sf.pageNo}_f${sf.seqNo}.${sf.format}")
                val ok = runCatching { target.writeBytes(bytes) }.isSuccess
                if (!ok) {
                    warnings += "保存插图文件失败（${target.name}）"
                    continue
                }
                toInsert += FigureEntity(
                    bookId = newBookId,
                    chapterId = chId,
                    pageNo = sf.pageNo,
                    ordAfterPara = sf.ordAfterPara,
                    bboxY0 = sf.bboxY0,
                    seqNo = sf.seqNo,
                    file = rel,
                    width = sf.width,
                    height = sf.height,
                    format = sf.format,
                    md5 = sf.md5,
                    createdAt = sf.createdAt,
                )
            }
            if (toInsert.isNotEmpty()) db.figureDao().insertAll(toInsert)
        }

        newBookId
    }

    private suspend fun applyMergedBookToLocal(
        localBundle: LocalBookBundle,
        mergedContent: RemoteBookContent,
        mergedState: RemoteBookState,
        downloadedFigs: Map<String, ByteArray>,
        warnings: MutableList<String>,
    ) = db.withTransaction {
        val bookId = localBundle.book.id
        if (mergedContent.subject != localBundle.book.subject) {
            db.studyLoopDao().updateBookSubject(bookId, mergedContent.subject, maxOf(localBundle.book.updatedAt, mergedContent.contentUpdatedAt))
        }
        val chapterByIdx = localBundle.chapters.associateBy { it.idx }.toMutableMap()
        val paraByChAndIdx = localBundle.chapters.associate { ch ->
            ch.idx to localBundle.paragraphs.filter { it.chapterId == ch.id }.associateBy { it.idx }.toMutableMap()
        }.toMutableMap()

        // 1. 补齐/更新章节与粗读要点
        val mergedChIdxMap = mergedContent.chapters.associateBy { it.idx }
        for (sc in mergedContent.chapters.sortedBy { it.idx }) {
            val existing = chapterByIdx[sc.idx]
            if (existing == null) {
                val newChId = db.chapterDao().insertAll(
                    listOf(
                        ChapterEntity(
                            bookId = bookId,
                            idx = sc.idx,
                            title = sc.title,
                            readState = DbValues.READ_NOT,
                            gist = sc.gist,
                            keyTermsJson = sc.keyTermsJson,
                            level = sc.level,
                            parentOrder = sc.parentOrder,
                            calibrated = sc.calibrated,
                        ),
                    ),
                )[0]
                chapterByIdx[sc.idx] = ChapterEntity(
                    id = newChId,
                    bookId = bookId,
                    idx = sc.idx,
                    title = sc.title,
                    readState = DbValues.READ_NOT,
                    gist = sc.gist,
                    keyTermsJson = sc.keyTermsJson,
                    level = sc.level,
                    parentOrder = sc.parentOrder,
                    calibrated = sc.calibrated,
                )
                paraByChAndIdx[sc.idx] = linkedMapOf()
            } else {
                if (existing.title != sc.title) db.chapterDao().updateTitle(existing.id, sc.title)
                if (!sc.gist.isNullOrBlank() && (existing.gist != sc.gist || existing.keyTermsJson != sc.keyTermsJson)) {
                    db.chapterDao().updateAiGist(existing.id, sc.gist, sc.keyTermsJson ?: "[]")
                }
            }
        }

        // 2. 更新段落标注（缺失段落先补插）
        val mergedParasByCh = mergedContent.paragraphs.groupBy { it.chapterIdx }
        for ((chIdx, spList) in mergedParasByCh) {
            val ch = chapterByIdx[chIdx] ?: continue
            val localParaMap = paraByChAndIdx.getOrPut(chIdx) { linkedMapOf() }
            val missing = spList.filter { !localParaMap.containsKey(it.idx) }
            if (missing.isNotEmpty()) {
                val insertedIds = db.paragraphDao().insertAll(
                    missing.map { sp ->
                        ParagraphEntity(
                            chapterId = ch.id,
                            idx = sp.idx,
                            text = sp.text,
                            role = sp.role,
                            aiAction = sp.aiAction,
                            groupId = null,
                            why = sp.why,
                            pageNo = sp.pageNo,
                        )
                    },
                )
                missing.forEachIndexed { i, sp ->
                    localParaMap[sp.idx] = ParagraphEntity(
                        id = insertedIds[i],
                        chapterId = ch.id,
                        idx = sp.idx,
                        text = sp.text,
                        role = sp.role,
                        aiAction = sp.aiAction,
                        groupId = null,
                        why = sp.why,
                        pageNo = sp.pageNo,
                    )
                }
            }
            for (sp in spList) {
                val localP = localParaMap[sp.idx] ?: continue
                val targetGroupId = sp.groupHeadIdx?.let { localParaMap[it]?.id }
                if (localP.aiAction != sp.aiAction || localP.groupId != targetGroupId || localP.why != sp.why) {
                    db.paragraphDao().updateAiAction(localP.id, sp.aiAction, targetGroupId, sp.why)
                }
            }
        }

        // 3. 同步讲解卡（先删旧 paraIds 再插）
        val existingNotesByKey = localBundle.paraNotes.associateBy { n ->
            val chIdx = localBundle.chapters.firstOrNull { it.id == n.chapterId }?.idx ?: -1
            val pIdxById = localBundle.paragraphs.filter { it.chapterId == n.chapterId }.associate { it.id to it.idx }
            chIdx to ParaIdsCodec.decode(n.paraIds).mapNotNull { pIdxById[it] }.sorted()
        }
        for (sn in mergedContent.paraNotes) {
            val ch = chapterByIdx[sn.chapterIdx] ?: continue
            val localParaMap = paraByChAndIdx[sn.chapterIdx].orEmpty()
            val mappedIds = sn.paraIdxs.mapNotNull { localParaMap[it]?.id }
            if (mappedIds.isEmpty()) continue
            val existing = existingNotesByKey[sn.chapterIdx to sn.paraIdxs.sorted()]
            if (existing == null || sn.createdAt > existing.createdAt) {
                val encodedIds = ParaIdsCodec.encode(mappedIds)
                if (existing != null) db.paraNoteDao().deleteById(existing.id)
                db.paraNoteDao().deleteByParaIds(encodedIds)
                db.paraNoteDao().insert(
                    ParaNoteEntity(
                        chapterId = ch.id,
                        paraIds = encodedIds,
                        title = sn.title,
                        friendly = sn.friendly,
                        analogy = sn.analogy,
                        keyPointsJson = sn.keyPointsJson,
                        memoryHook = sn.memoryHook,
                        questionsJson = sn.questionsJson,
                        model = sn.model,
                        promptVersion = sn.promptVersion,
                        createdAt = sn.createdAt,
                    ),
                )
            }
        }

        // 4. 同步章末资产
        val localAssetsByChIdx = localBundle.chapterAssets.associateBy { a ->
            localBundle.chapters.firstOrNull { it.id == a.chapterId }?.idx ?: -1
        }
        for (sa in mergedContent.chapterAssets) {
            val ch = chapterByIdx[sa.chapterIdx] ?: continue
            val existing = localAssetsByChIdx[sa.chapterIdx]
            if (existing == null || sa.createdAt > existing.createdAt) {
                db.chapterAssetDao().upsert(
                    ChapterAssetEntity(
                        chapterId = ch.id,
                        summaryMd = sa.summaryMd,
                        mindmapTree = sa.mindmapTree,
                        mindmapJson = sa.mindmapJson,
                        memoryMd = sa.memoryMd,
                        chainMd = sa.chainMd,
                        quizJson = sa.quizJson,
                        model = sa.model,
                        promptVersion = sa.promptVersion,
                        createdAt = sa.createdAt,
                    ),
                )
            }
        }

        // 5. 同步书级元数据与章级阅读进度
        val nextLastChId = mergedState.lastReadChapterIdx?.let { chapterByIdx[it]?.id } ?: localBundle.book.lastReadChapterId
        val nextLastAt = mergedState.lastReadAt ?: localBundle.book.lastReadAt
        db.bookDao().update(
            localBundle.book.copy(
                title = mergedState.bookTitle.ifBlank { localBundle.book.title },
                author = mergedState.bookAuthor,
                overviewJson = mergedState.overviewJson,
                totalChapters = maxOf(localBundle.book.totalChapters, mergedChIdxMap.values.count { it.level == 1 }),
                updatedAt = maxOf(localBundle.book.updatedAt, mergedState.bookUpdatedAt),
                lastReadChapterId = nextLastChId,
                lastReadAt = nextLastAt,
            ),
        )
        for (cp in mergedState.chapterProgress) {
            val ch = chapterByIdx[cp.chapterIdx] ?: continue
            if (ch.readState != cp.readState) {
                db.chapterDao().updateReadState(ch.id, cp.readState)
            }
            if (cp.lastReadParaIdx != null && ch.lastReadParaIdx != cp.lastReadParaIdx) {
                db.chapterDao().updateLastReadPara(ch.id, cp.lastReadParaIdx)
            }
        }

        // 6. 书签增删对齐
        val chIdxByIdLocal = localBundle.chapters.associate { it.id to it.idx }
        val localBmMap = localBundle.bookmarks.associateBy { b ->
            SyncBookKey.bookmarkKey(chIdxByIdLocal[b.chapterId] ?: -1, b.paraIdx)
        }
        val mergedBmKeys = mergedState.bookmarks.map { SyncBookKey.bookmarkKey(it.chapterIdx, it.paraIdx) }.toSet()
        for ((k, localBm) in localBmMap) {
            if (k !in mergedBmKeys) db.bookmarkDao().delete(localBm.id)
        }
        for (bm in mergedState.bookmarks) {
            val k = SyncBookKey.bookmarkKey(bm.chapterIdx, bm.paraIdx)
            if (k !in localBmMap) {
                val ch = chapterByIdx[bm.chapterIdx] ?: continue
                db.bookmarkDao().insert(
                    BookmarkEntity(
                        bookId = bookId,
                        chapterId = ch.id,
                        paraIdx = bm.paraIdx,
                        preview = bm.preview,
                        createdAt = bm.createdAt,
                    ),
                )
            }
        }

        // 7. 批注 / 存疑增删对齐
        val localMemoMap = localBundle.paraMemos.associateBy { m ->
            SyncBookKey.memoKey(chIdxByIdLocal[m.chapterId] ?: -1, m.paraIdx, m.kind, m.createdAt, m.quote)
        }
        val mergedMemoKeys = mergedState.memos.map {
            SyncBookKey.memoKey(it.chapterIdx, it.paraIdx, it.kind, it.createdAt, it.quote)
        }.toSet()
        for ((k, localM) in localMemoMap) {
            if (k !in mergedMemoKeys) db.paraMemoDao().delete(localM.id)
        }
        for (m in mergedState.memos) {
            val k = SyncBookKey.memoKey(m.chapterIdx, m.paraIdx, m.kind, m.createdAt, m.quote)
            val existing = localMemoMap[k]
            if (existing == null) {
                val ch = chapterByIdx[m.chapterIdx] ?: continue
                val mappedParaId = paraByChAndIdx[m.chapterIdx]?.get(m.paraIdx)?.id ?: -1L
                db.paraMemoDao().insert(
                    ParaMemoEntity(
                        bookId = bookId,
                        chapterId = ch.id,
                        paraId = mappedParaId,
                        paraIdx = m.paraIdx,
                        quote = m.quote,
                        text = m.text,
                        createdAt = m.createdAt,
                        kind = m.kind,
                        resolved = m.resolved,
                        resolvedAt = m.resolvedAt,
                        aiAnswer = m.aiAnswer,
                    ),
                )
            } else if (
                existing.resolved != m.resolved ||
                existing.resolvedAt != m.resolvedAt ||
                existing.aiAnswer != m.aiAnswer
            ) {
                db.studyLoopDao().resolveDoubt(existing.id, m.resolved, m.resolvedAt, m.aiAnswer)
            }
        }

        // 8. 随手问补插并保留 50 条
        val localQaKeys = localBundle.qaHistory.map { q ->
            val cIdx = chIdxByIdLocal[q.chapterId] ?: -1
            SyncBookKey.qaKey(cIdx, q.question, q.createdAt)
        }.toSet()
        var qaInserted = false
        for (q in mergedState.qaHistory) {
            val k = SyncBookKey.qaKey(q.chapterIdx, q.question, q.createdAt)
            if (k !in localQaKeys) {
                val chId = chapterByIdx[q.chapterIdx]?.id ?: -1L
                db.qaHistoryDao().insert(
                    QaHistoryEntity(
                        bookId = bookId,
                        chapterId = chId,
                        chapterTitle = q.chapterTitle,
                        question = q.question,
                        answer = q.answer,
                        createdAt = q.createdAt,
                        quote = q.quote,
                        myGuess = q.myGuess,
                    ),
                )
                qaInserted = true
            }
        }
        if (qaInserted) db.qaHistoryDao().trim(bookId, keep = 50)

        // 9. 做题记录补插
        val localAttemptKeys = localBundle.quizAttempts.map { a ->
            val cIdx = chIdxByIdLocal[a.chapterId] ?: -1
            SyncBookKey.quizAttemptKey(cIdx, a.source, a.qIndex, a.createdAt)
        }.toSet()
        for (a in mergedState.quizAttempts) {
            val k = SyncBookKey.quizAttemptKey(a.chapterIdx, a.source, a.qIndex, a.createdAt)
            if (k !in localAttemptKeys) {
                val ch = chapterByIdx[a.chapterIdx] ?: continue
                db.quizAttemptDao().insert(
                    QuizAttemptEntity(
                        chapterId = ch.id,
                        qIndex = a.qIndex,
                        answer = a.answer,
                        verdict = a.verdict,
                        feedback = a.feedback,
                        createdAt = a.createdAt,
                        source = a.source,
                    ),
                )
            }
        }

        // 10. FSRS 复习卡对齐更新/补插
        val localReviewMap = localBundle.reviewItems.associateBy { r ->
            SyncBookKey.reviewItemKey(chIdxByIdLocal[r.chapterId] ?: -1, r.itemType, r.title)
        }
        val toInsertReviews = mutableListOf<ReviewItemEntity>()
        for (r in mergedState.reviewItems) {
            val ch = chapterByIdx[r.chapterIdx] ?: continue
            val k = SyncBookKey.reviewItemKey(r.chapterIdx, r.itemType, r.title)
            val existing = localReviewMap[k]
            if (existing == null) {
                toInsertReviews += ReviewItemEntity(
                    bookId = bookId,
                    chapterId = ch.id,
                    title = r.title,
                    intervalIdx = r.intervalIdx,
                    dueAt = r.dueAt,
                    done = r.done,
                    itemType = r.itemType,
                    fsrsState = r.fsrsState,
                    fsrsStability = r.fsrsStability,
                    fsrsDifficulty = r.fsrsDifficulty,
                    fsrsLastReviewAt = r.fsrsLastReviewAt,
                    refKey = r.refKey,
                )
            } else if (
                existing.intervalIdx != r.intervalIdx ||
                existing.dueAt != r.dueAt ||
                existing.done != r.done ||
                existing.fsrsState != r.fsrsState ||
                existing.fsrsStability != r.fsrsStability ||
                existing.fsrsDifficulty != r.fsrsDifficulty ||
                existing.fsrsLastReviewAt != r.fsrsLastReviewAt
            ) {
                db.reviewItemDao().markResult(
                    id = existing.id,
                    intervalIdx = r.intervalIdx,
                    dueAt = r.dueAt,
                    done = r.done,
                    fsrsState = r.fsrsState,
                    fsrsStability = r.fsrsStability,
                    fsrsDifficulty = r.fsrsDifficulty,
                    fsrsLastReviewAt = r.fsrsLastReviewAt,
                )
            }
        }
        if (toInsertReviews.isNotEmpty()) db.reviewItemDao().insertAll(toInsertReviews)

        // 10b. 合书复述记录补插
        val localRecallKeys = localBundle.recallRecords.mapNotNull { rec ->
            val cIdx = chIdxByIdLocal[rec.chapterId] ?: return@mapNotNull null
            SyncBookKey.recallKey(cIdx, rec.createdAt, rec.recallText)
        }.toSet()
        val toInsertRecalls = mutableListOf<RecallRecordEntity>()
        for (rec in mergedState.recallRecords) {
            val k = SyncBookKey.recallKey(rec.chapterIdx, rec.createdAt, rec.recallText)
            if (k !in localRecallKeys) {
                val ch = chapterByIdx[rec.chapterIdx] ?: continue
                toInsertRecalls += RecallRecordEntity(
                    bookId = bookId,
                    chapterId = ch.id,
                    recallText = rec.recallText,
                    score = rec.score,
                    grade = rec.grade,
                    coveredJson = rec.coveredJson,
                    missedJson = rec.missedJson,
                    feedback = rec.feedback,
                    createdAt = rec.createdAt,
                )
            }
        }
        if (toInsertRecalls.isNotEmpty()) db.recallRecordDao().insertAll(toInsertRecalls)

        // 11. 阅读时长落库（总分钟 = 各设备份额之和）
        for ((day, devMap) in mergedState.readingStats) {
            val totalMin = devMap.values.sum()
            if (totalMin > 0) db.readingStatDao().upsert(ReadingStatEntity(bookId, day, totalMin))
        }

        // 12. 补写本地缺失插图
        if (downloadedFigs.isNotEmpty()) {
            val existingFigs = localBundle.figures
            val existingFigKeys = existingFigs.map { Triple(it.md5, it.pageNo, it.ordAfterPara) }.toSet()
            val figDir = File(filesDir, "figures/$bookId").apply { mkdirs() }
            val newEntities = mutableListOf<FigureEntity>()
            for (sf in mergedContent.figures) {
                val bytes = downloadedFigs[sf.md5] ?: continue
                val ch = chapterByIdx[sf.chapterIdx] ?: continue
                val rel = "figures/$bookId/p${sf.pageNo}_f${sf.seqNo}.${sf.format}"
                val target = File(figDir, "p${sf.pageNo}_f${sf.seqNo}.${sf.format}")
                if (!target.exists() || SyncBookKey.md5Hex(target.readBytes()) != sf.md5) {
                    val ok = runCatching { target.writeBytes(bytes) }.isSuccess
                    if (!ok) {
                        warnings += "写回插图失败（${target.name}）"
                        continue
                    }
                }
                val fk = Triple(sf.md5, sf.pageNo, sf.ordAfterPara)
                if (fk !in existingFigKeys) {
                    newEntities += FigureEntity(
                        bookId = bookId,
                        chapterId = ch.id,
                        pageNo = sf.pageNo,
                        ordAfterPara = sf.ordAfterPara,
                        bboxY0 = sf.bboxY0,
                        seqNo = sf.seqNo,
                        file = rel,
                        width = sf.width,
                        height = sf.height,
                        format = sf.format,
                        md5 = sf.md5,
                        createdAt = sf.createdAt,
                    )
                }
            }
            if (newEntities.isNotEmpty()) db.figureDao().insertAll(newEntities)
        }
    }

    // ============ 插图传输辅助 ============

    private suspend fun uploadMissingFigures(
        bookId: Long,
        figures: List<SyncFigure>,
        figureIndex: MutableSet<String>,
        warnings: MutableList<String>,
    ): Int {
        var uploaded = 0
        for (sf in figures) {
            if (sf.md5 in figureIndex) continue
            val localFile = File(filesDir, "figures/$bookId/p${sf.pageNo}_f${sf.seqNo}.${sf.format}")
            if (!localFile.exists()) {
                warnings += "本地插图文件缺失（${localFile.name}），跳过上传"
                continue
            }
            val remotePath = "figures/${sf.md5}.${sf.format}"
            val ok = runCatching {
                val bytes = localFile.readBytes()
                val mime = if (sf.format.equals("png", ignoreCase = true)) "image/png" else "image/jpeg"
                transport.putBytes(remotePath, bytes, mime)
            }.onFailure {
                warnings += "上传插图失败（${localFile.name}）：${it.message ?: "网络异常"}"
            }.isSuccess
            if (ok) {
                figureIndex += sf.md5
                uploaded++
            }
        }
        return uploaded
    }

    private suspend fun downloadFiguresToMemory(
        figures: List<SyncFigure>,
        warnings: MutableList<String>,
    ): Map<String, ByteArray> {
        val out = linkedMapOf<String, ByteArray>()
        for (sf in figures) {
            if (out.containsKey(sf.md5)) continue
            val remotePath = "figures/${sf.md5}.${sf.format}"
            val bytes = runCatching { transport.getBytes(remotePath) }.getOrNull()
            if (bytes != null) {
                out[sf.md5] = bytes
            } else {
                warnings += "远端插图缺失（p${sf.pageNo}）"
            }
        }
        return out
    }

    private fun hasLocalFigureFile(bookId: Long, fig: FigureEntity): Boolean {
        val f = File(filesDir, fig.file)
        val alt = File(filesDir, "figures/$bookId/p${fig.pageNo}_f${fig.seqNo}.${fig.format}")
        return f.exists() || alt.exists()
    }

    // ============ 稳定内容/状态指纹与本地元数据持久化 ============

    /** 内容指纹排除 contentUpdatedAt，防止只读看书引发无意义重传 */
    private fun contentHash(c: RemoteBookContent): String =
        SyncBookKey.sha256Hex(json.encodeToString(c.copy(contentUpdatedAt = 0L))).take(16)

    private fun stateHash(s: RemoteBookState): String =
        SyncBookKey.sha256Hex(json.encodeToString(s)).take(16)

    private fun buildBaseline(
        contentHash: String,
        stateHash: String,
        state: RemoteBookState,
        deviceId: String,
    ): LocalBookBaseline = LocalBookBaseline(
        contentHash = contentHash,
        stateHash = stateHash,
        bookmarkKeys = state.bookmarks.map { SyncBookKey.bookmarkKey(it.chapterIdx, it.paraIdx) }.toSet(),
        memoKeys = state.memos.map { SyncBookKey.memoKey(it.chapterIdx, it.paraIdx, it.kind, it.createdAt, it.quote) }.toSet(),
        chapterProgress = state.chapterProgress.associateBy { it.chapterIdx },
        syncedDeviceMinutesByDay = state.readingStats.mapValues { (_, devMap) -> devMap[deviceId] ?: 0 },
        syncedTotalMinutesByDay = state.readingStats.mapValues { (_, devMap) -> devMap.values.sum() },
        syncedReadingStats = state.readingStats,
        deletedBookmarks = state.deletedBookmarks,
        deletedMemos = state.deletedMemos,
    )

    private suspend fun loadRemoteManifest(): SyncManifest {
        val bytes = transport.getBytes("manifest.json") ?: return SyncManifest()
        return decodeJson<SyncManifest>(bytes) ?: SyncManifest()
    }

    private inline fun <reified T> decodeJson(bytes: ByteArray): T? =
        runCatching { json.decodeFromString<T>(bytes.decodeToString()) }.getOrNull()

    private fun loadLocalMeta(): SyncLocalMeta {
        if (!localStateFile.exists()) return SyncLocalMeta()
        return runCatching {
            json.decodeFromString<SyncLocalMeta>(localStateFile.readText(Charsets.UTF_8))
        }.getOrDefault(SyncLocalMeta())
    }

    private fun saveLocalMetaAtomic(meta: SyncLocalMeta) {
        syncDir.mkdirs()
        val tmp = File(syncDir, "local_state.json.tmp")
        tmp.writeText(json.encodeToString(meta), Charsets.UTF_8)
        if (!tmp.renameTo(localStateFile)) {
            localStateFile.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
            tmp.delete()
        }
    }
}
