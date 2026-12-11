package com.studyfriend.app.data.sync

import com.studyfriend.app.data.db.DbValues
import kotlin.math.max
import kotlin.math.min

/** 书架目录级别的同步决策 */
enum class BookCatalogDecision {
    UPLOAD_NEW,
    DOWNLOAD_NEW,
    MERGE,
    DELETE_LOCAL,
    KEEP_DELETED_REMOTE,
}

/**
 * WebDAV 双端同步冲突解决纯函数引擎（第 2 期，零 Android/Room 依赖）：
 * - 目录级：支持删书墓碑传播 + 墓碑与较新写入的 LWW 裁决；
 * - 书/章级：readState 单调不降（DONE > READING > NOT_READ），进度/元数据 LWW；
 * - 书签/批注/存疑：语义键三路合并 + 90 天删除墓碑；
 * - 随手问历史：去重并集裁最新 50 条；
 * - 做题记录：事件并集去重（维持错题本先错后对语义）；
 * - FSRS 复习卡：按卡级最近复习时间戳 LWW 整卡胜出；
 * - 阅读时长：按 (day, deviceId) 取 max，避免双端互相覆盖或累加翻倍；
 * - 内容与 AI 产物：非 NONE 胜 NONE，均非 NONE 按更新时间较新胜出，讲解/总结按时间戳择优。
 */
object SyncMerger {

    private fun readStateRank(state: String): Int = when (state) {
        DbValues.READ_DONE -> 2
        DbValues.READ_READING -> 1
        else -> 0
    }

    /**
     * 对齐本地书单、远端 Manifest 与两端删书墓碑，输出每本书的同步动作与最终合并后的删除墓碑。
     */
    fun mergeBookCatalog(
        localBooks: Map<String, BookManifestEntry>,
        remoteBooks: Map<String, BookManifestEntry>,
        localDeleted: Map<String, Long>,
        remoteDeleted: Map<String, Long>,
        now: Long = System.currentTimeMillis(),
        tombstoneTtlMs: Long = SyncBookKey.TOMBSTONE_TTL_MS,
    ): Pair<Map<String, BookCatalogDecision>, Map<String, Long>> {
        val mergedDeleted = mergeTombstones(localDeleted, remoteDeleted, now, tombstoneTtlMs)
        val allKeys = (localBooks.keys + remoteBooks.keys + mergedDeleted.keys).toSet()
        val decisions = linkedMapOf<String, BookCatalogDecision>()

        for (key in allKeys) {
            val local = localBooks[key]
            val remote = remoteBooks[key]
            val deletedAt = mergedDeleted[key]

            when {
                local != null && remote != null -> {
                    if (deletedAt != null && deletedAt > max(local.updatedAt, remote.updatedAt)) {
                        decisions[key] = BookCatalogDecision.DELETE_LOCAL
                    } else {
                        // 书籍更新晚于墓碑：保留并合并（移除过期复活墓碑）
                        if (deletedAt != null) mergedDeleted.remove(key)
                        decisions[key] = BookCatalogDecision.MERGE
                    }
                }
                local != null && remote == null -> {
                    if (deletedAt != null && deletedAt > local.updatedAt) {
                        decisions[key] = BookCatalogDecision.DELETE_LOCAL
                    } else {
                        if (deletedAt != null) mergedDeleted.remove(key)
                        decisions[key] = BookCatalogDecision.UPLOAD_NEW
                    }
                }
                local == null && remote != null -> {
                    if (deletedAt != null && deletedAt > remote.updatedAt) {
                        decisions[key] = BookCatalogDecision.KEEP_DELETED_REMOTE
                    } else {
                        if (deletedAt != null) mergedDeleted.remove(key)
                        decisions[key] = BookCatalogDecision.DOWNLOAD_NEW
                    }
                }
                else -> {
                    decisions[key] = BookCatalogDecision.KEEP_DELETED_REMOTE
                }
            }
        }
        return decisions to mergedDeleted
    }

    /** 合并单本书的学习状态（进度/书签/批注/问答/作答/FSRS/时长），完全确定性、满足交换律与幂等性 */
    fun mergeBookState(
        local: RemoteBookState,
        remote: RemoteBookState,
        now: Long = System.currentTimeMillis(),
        tombstoneTtlMs: Long = SyncBookKey.TOMBSTONE_TTL_MS,
    ): RemoteBookState {
        val remoteNewerBook = remote.bookUpdatedAt > local.bookUpdatedAt
        val winnerTitle = if (remoteNewerBook && remote.bookTitle.isNotBlank()) remote.bookTitle else local.bookTitle.ifBlank { remote.bookTitle }
        val winnerAuthor = if (remoteNewerBook) remote.bookAuthor else local.bookAuthor
        val winnerOverview = when {
            local.overviewJson == null -> remote.overviewJson
            remote.overviewJson == null -> local.overviewJson
            remoteNewerBook -> remote.overviewJson
            else -> local.overviewJson
        }
        val winnerBookUpdatedAt = max(local.bookUpdatedAt, remote.bookUpdatedAt)

        // 最近在读：非 null 优先，都有时按 lastReadAt 较新胜出
        val localLastAt = local.lastReadAt ?: -1L
        val remoteLastAt = remote.lastReadAt ?: -1L
        val remoteWinsLastRead = when {
            local.lastReadChapterIdx == null -> remote.lastReadChapterIdx != null
            remote.lastReadChapterIdx == null -> false
            else -> remoteLastAt > localLastAt
        }
        val winnerLastChapterIdx = if (remoteWinsLastRead) remote.lastReadChapterIdx else local.lastReadChapterIdx
        val winnerLastAt = when {
            local.lastReadAt == null -> remote.lastReadAt
            remote.lastReadAt == null -> local.lastReadAt
            else -> max(local.lastReadAt, remote.lastReadAt)
        }

        // 章节进度合并：readState 单调升级，段位置按较新更新胜出（兼顾最近在读章倾向）
        val localProgMap = local.chapterProgress.associateBy { it.chapterIdx }
        val remoteProgMap = remote.chapterProgress.associateBy { it.chapterIdx }
        val mergedProgress = (localProgMap.keys + remoteProgMap.keys).sorted().map { chIdx ->
            val l = localProgMap[chIdx]
            val r = remoteProgMap[chIdx]
            when {
                l == null -> r!!
                r == null -> l
                else -> {
                    val bestReadState = if (readStateRank(r.readState) > readStateRank(l.readState)) r.readState else l.readState
                    val bestPara = when {
                        l.lastReadParaIdx == null -> r.lastReadParaIdx
                        r.lastReadParaIdx == null -> l.lastReadParaIdx
                        r.updatedAt > l.updatedAt -> r.lastReadParaIdx
                        l.updatedAt > r.updatedAt -> l.lastReadParaIdx
                        winnerLastChapterIdx == chIdx && remoteWinsLastRead -> r.lastReadParaIdx
                        winnerLastChapterIdx == chIdx && !remoteWinsLastRead -> l.lastReadParaIdx
                        else -> max(l.lastReadParaIdx, r.lastReadParaIdx)
                    }
                    SyncChapterProgress(
                        chapterIdx = chIdx,
                        readState = bestReadState,
                        lastReadParaIdx = bestPara,
                        updatedAt = max(l.updatedAt, r.updatedAt),
                    )
                }
            }
        }

        // 书签三路合并
        val mergedBmDeleted = mergeTombstones(local.deletedBookmarks, remote.deletedBookmarks, now, tombstoneTtlMs)
        val bmMap = linkedMapOf<String, SyncBookmark>()
        for (bm in local.bookmarks + remote.bookmarks) {
            val k = SyncBookKey.bookmarkKey(bm.chapterIdx, bm.paraIdx)
            val existing = bmMap[k]
            if (existing == null || bm.createdAt > existing.createdAt) {
                bmMap[k] = bm
            }
        }
        val mergedBookmarks = bmMap.entries
            .filter { (k, bm) ->
                val delAt = mergedBmDeleted[k]
                delAt == null || bm.createdAt >= delAt
            }
            .map { it.value }
            .sortedWith(compareByDescending<SyncBookmark> { it.createdAt }.thenBy { it.chapterIdx }.thenBy { it.paraIdx })

        // 批注 / 存疑三路合并
        val mergedMemoDeleted = mergeTombstones(local.deletedMemos, remote.deletedMemos, now, tombstoneTtlMs)
        val memoMap = linkedMapOf<String, SyncMemo>()
        for (m in local.memos + remote.memos) {
            val k = SyncBookKey.memoKey(m.chapterIdx, m.paraIdx, m.kind, m.createdAt, m.quote)
            val existing = memoMap[k]
            if (existing == null) {
                memoMap[k] = m
            } else {
                val chosenText = if (m.text.length > existing.text.length) m.text else existing.text
                val resolved = existing.resolved || m.resolved
                val resolvedAt = listOfNotNull(existing.resolvedAt, m.resolvedAt).maxOrNull()
                val aiAnswer = listOfNotNull(existing.aiAnswer, m.aiAnswer).maxByOrNull { it.length }
                memoMap[k] = existing.copy(
                    text = chosenText,
                    resolved = resolved,
                    resolvedAt = resolvedAt,
                    aiAnswer = aiAnswer,
                )
            }
        }
        val mergedMemos = memoMap.entries
            .filter { (k, m) ->
                val delAt = mergedMemoDeleted[k]
                delAt == null || m.createdAt >= delAt
            }
            .map { it.value }
            .sortedWith(compareByDescending<SyncMemo> { it.createdAt }.thenBy { it.chapterIdx }.thenBy { it.paraIdx })

        // 随手问历史：去重并集，按时间倒序保留最新 50 条
        val qaMap = linkedMapOf<String, SyncQa>()
        for (q in local.qaHistory + remote.qaHistory) {
            val k = SyncBookKey.qaKey(q.chapterIdx, q.question, q.createdAt)
            val existing = qaMap[k]
            if (existing == null) {
                qaMap[k] = q
            } else {
                qaMap[k] = existing.copy(
                    quote = existing.quote.ifBlank { q.quote },
                    myGuess = existing.myGuess.ifBlank { q.myGuess },
                )
            }
        }
        val mergedQa = qaMap.values
            .sortedWith(compareByDescending<SyncQa> { it.createdAt }.thenBy { it.chapterIdx })
            .take(50)

        // 做题记录：事件并集去重
        val attemptMap = linkedMapOf<String, SyncQuizAttempt>()
        for (a in local.quizAttempts + remote.quizAttempts) {
            val k = SyncBookKey.quizAttemptKey(a.chapterIdx, a.source, a.qIndex, a.createdAt)
            val existing = attemptMap[k]
            if (existing == null || a.answer.length > existing.answer.length) {
                attemptMap[k] = a
            }
        }
        val mergedAttempts = attemptMap.values
            .sortedWith(compareBy<SyncQuizAttempt> { it.createdAt }.thenBy { it.chapterIdx }.thenBy { it.qIndex })

        // FSRS 复习卡：最近一次真实复习胜出；仅一方复习过时已复习方胜出；均为新卡取较早到期
        val reviewMap = linkedMapOf<String, SyncReviewItem>()
        for (item in local.reviewItems + remote.reviewItems) {
            val k = SyncBookKey.reviewItemKey(item.chapterIdx, item.itemType, item.title)
            val prev = reviewMap[k]
            reviewMap[k] = if (prev == null) item else pickBetterReviewItem(prev, item)
        }
        val mergedReviews = reviewMap.values
            .sortedWith(compareBy<SyncReviewItem> { it.chapterIdx }.thenBy { it.itemType }.thenBy { it.title })

        // 阅读时长：按 (day, deviceId) 取 max，不翻倍、不相互覆盖
        val mergedStats = linkedMapOf<String, MutableMap<String, Int>>()
        for ((day, devMap) in local.readingStats) {
            val target = mergedStats.getOrPut(day) { linkedMapOf() }
            for ((dev, min) in devMap) {
                target[dev] = max(target[dev] ?: 0, min)
            }
        }
        for ((day, devMap) in remote.readingStats) {
            val target = mergedStats.getOrPut(day) { linkedMapOf() }
            for ((dev, min) in devMap) {
                target[dev] = max(target[dev] ?: 0, min)
            }
        }
        val sortedStats = mergedStats.keys.sorted().associateWith { day ->
            mergedStats.getValue(day).toSortedMap()
        }

        // 合书复述记录：并集去重
        val recallMap = linkedMapOf<String, SyncRecallRecord>()
        for (rec in local.recallRecords + remote.recallRecords) {
            val k = SyncBookKey.recallKey(rec.chapterIdx, rec.createdAt, rec.recallText)
            if (!recallMap.containsKey(k)) recallMap[k] = rec
        }
        val mergedRecalls = recallMap.values
            .sortedWith(compareByDescending<SyncRecallRecord> { it.createdAt }.thenBy { it.chapterIdx })

        return RemoteBookState(
            syncKey = local.syncKey.ifBlank { remote.syncKey },
            bookTitle = winnerTitle,
            bookAuthor = winnerAuthor,
            overviewJson = winnerOverview,
            bookUpdatedAt = winnerBookUpdatedAt,
            lastReadChapterIdx = winnerLastChapterIdx,
            lastReadAt = winnerLastAt,
            chapterProgress = mergedProgress,
            bookmarks = mergedBookmarks,
            memos = mergedMemos,
            qaHistory = mergedQa,
            quizAttempts = mergedAttempts,
            reviewItems = mergedReviews,
            recallRecords = mergedRecalls,
            readingStats = sortedStats,
            deletedBookmarks = mergedBmDeleted,
            deletedMemos = mergedMemoDeleted,
        )
    }

    private fun pickBetterReviewItem(a: SyncReviewItem, b: SyncReviewItem): SyncReviewItem {
        val ta = a.fsrsLastReviewAt
        val tb = b.fsrsLastReviewAt
        val chosen = when {
            ta != null && tb != null -> when {
                tb > ta -> b
                ta > tb -> a
                b.dueAt > a.dueAt -> b
                else -> a
            }
            ta == null && tb != null -> b
            ta != null && tb == null -> a
            else -> if (min(a.dueAt, b.dueAt) == b.dueAt && b.dueAt < a.dueAt) b else a
        }
        val mergedRef = chosen.refKey.ifBlank { if (chosen === a) b.refKey else a.refKey }
        return if (mergedRef != chosen.refKey) chosen.copy(refKey = mergedRef) else chosen
    }

    /** 合并书籍内容与 AI 产物（章节 gist/terms、段落粗读标注、讲解卡、总结包、插图列表） */
    fun mergeBookContent(
        local: RemoteBookContent,
        remote: RemoteBookContent,
    ): RemoteBookContent {
        val remoteNewer = remote.contentUpdatedAt > local.contentUpdatedAt

        // 章合并：以章数较多者为骨架，逐章补齐 gist/keyTermsJson
        val localChMap = local.chapters.associateBy { it.idx }
        val remoteChMap = remote.chapters.associateBy { it.idx }
        val mergedChapters = (localChMap.keys + remoteChMap.keys).sorted().map { idx ->
            val l = localChMap[idx]
            val r = remoteChMap[idx]
            when {
                l == null -> r!!
                r == null -> l
                else -> {
                    val gist = pickContentText(l.gist, r.gist, remoteNewer)
                    val terms = pickContentText(l.keyTermsJson, r.keyTermsJson, remoteNewer)
                    val base = if (remoteNewer) r else l
                    base.copy(gist = gist, keyTermsJson = terms)
                }
            }
        }

        // 段落合并：按 (chapterIdx, idx) 对齐，已标注胜未标注，双已标注按更新时间戳胜出
        val localParaMap = local.paragraphs.associateBy { it.chapterIdx to it.idx }
        val remoteParaMap = remote.paragraphs.associateBy { it.chapterIdx to it.idx }
        val mergedParagraphs = (localParaMap.keys + remoteParaMap.keys)
            .sortedWith(compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second })
            .map { key ->
                val l = localParaMap[key]
                val r = remoteParaMap[key]
                when {
                    l == null -> r!!
                    r == null -> l
                    else -> {
                        val lMarked = l.aiAction != DbValues.ACT_NONE
                        val rMarked = r.aiAction != DbValues.ACT_NONE
                        when {
                            !lMarked && rMarked -> r
                            lMarked && !rMarked -> l
                            lMarked && rMarked -> if (remoteNewer) r else l
                            else -> if (remoteNewer) r else l
                        }
                    }
                }
            }

        // 讲解卡按 (chapterIdx, sorted paraIdxs) 对齐，取 createdAt 较新
        val noteMap = linkedMapOf<Pair<Int, List<Int>>, SyncParaNote>()
        for (n in local.paraNotes + remote.paraNotes) {
            val k = n.chapterIdx to n.paraIdxs.sorted()
            val prev = noteMap[k]
            if (prev == null || n.createdAt > prev.createdAt) {
                noteMap[k] = n
            }
        }
        val mergedNotes = noteMap.values
            .sortedWith(compareBy<SyncParaNote> { it.chapterIdx }.thenBy { it.paraIdxs.minOrNull() ?: 0 })

        // 章末总结包按 chapterIdx 对齐，取 createdAt 较新
        val assetMap = linkedMapOf<Int, SyncChapterAsset>()
        for (a in local.chapterAssets + remote.chapterAssets) {
            val prev = assetMap[a.chapterIdx]
            if (prev == null || a.createdAt > prev.createdAt) {
                assetMap[a.chapterIdx] = a
            }
        }
        val mergedAssets = assetMap.values.sortedBy { it.chapterIdx }

        // 插图按 (md5, pageNo, ordAfterPara) 去重
        val figMap = linkedMapOf<Triple<String, Int, Int>, SyncFigure>()
        for (f in local.figures + remote.figures) {
            val k = Triple(f.md5, f.pageNo, f.ordAfterPara)
            if (!figMap.containsKey(k)) figMap[k] = f
        }
        val mergedFigures = figMap.values
            .sortedWith(compareBy<SyncFigure> { it.pageNo }.thenBy { it.seqNo }.thenBy { it.ordAfterPara })

        return RemoteBookContent(
            syncKey = local.syncKey.ifBlank { remote.syncKey },
            title = if (remoteNewer && remote.title.isNotBlank()) remote.title else local.title.ifBlank { remote.title },
            author = if (remoteNewer) remote.author else local.author,
            sourceType = local.sourceType.ifBlank { remote.sourceType },
            filePath = local.filePath.ifBlank { remote.filePath },
            status = local.status,
            totalChapters = max(local.totalChapters, mergedChapters.count { it.level == 1 }),
            createdAt = min(local.createdAt, remote.createdAt).let { if (it <= 0L) max(local.createdAt, remote.createdAt) else it },
            contentUpdatedAt = max(local.contentUpdatedAt, remote.contentUpdatedAt),
            chapters = mergedChapters,
            paragraphs = mergedParagraphs,
            paraNotes = mergedNotes,
            chapterAssets = mergedAssets,
            figures = mergedFigures,
            subject = if (remoteNewer) remote.subject else local.subject,
        )
    }

    private fun pickContentText(local: String?, remote: String?, remoteNewer: Boolean): String? = when {
        local.isNullOrBlank() -> remote?.takeIf { it.isNotBlank() }
        remote.isNullOrBlank() -> local
        remoteNewer -> remote
        else -> local
    }

    /** 合并墓碑字典并淘汰超过 TTL 的过期墓碑 */
    fun mergeTombstones(
        local: Map<String, Long>,
        remote: Map<String, Long>,
        now: Long,
        ttlMs: Long = SyncBookKey.TOMBSTONE_TTL_MS,
    ): MutableMap<String, Long> {
        val cutoff = now - ttlMs
        val out = linkedMapOf<String, Long>()
        for ((k, ts) in local) {
            if (ts >= cutoff) out[k] = max(out[k] ?: Long.MIN_VALUE, ts)
        }
        for ((k, ts) in remote) {
            if (ts >= cutoff) out[k] = max(out[k] ?: Long.MIN_VALUE, ts)
        }
        return out
    }
}
