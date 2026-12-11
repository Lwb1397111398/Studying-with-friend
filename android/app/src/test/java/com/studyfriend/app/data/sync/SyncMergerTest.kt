package com.studyfriend.app.data.sync

import com.studyfriend.app.data.db.DbValues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncMergerTest {

    private val base = 1_699_999_000_000L
    private val now = base + 10_000L

    @Test
    fun mergeBookCatalog_combinesNewUploadsAndDownloads() {
        val local = mapOf(
            "k1" to BookManifestEntry("k1", "本地新书", updatedAt = 100L),
            "k2" to BookManifestEntry("k2", "共同书", updatedAt = 200L),
        )
        val remote = mapOf(
            "k2" to BookManifestEntry("k2", "共同书", updatedAt = 200L),
            "k3" to BookManifestEntry("k3", "远端新书", updatedAt = 300L),
        )
        val (decisions, tombstones) = SyncMerger.mergeBookCatalog(local, remote, emptyMap(), emptyMap(), now)
        assertEquals(BookCatalogDecision.UPLOAD_NEW, decisions["k1"])
        assertEquals(BookCatalogDecision.MERGE, decisions["k2"])
        assertEquals(BookCatalogDecision.DOWNLOAD_NEW, decisions["k3"])
        assertTrue(tombstones.isEmpty())
    }

    @Test
    fun mergeBookCatalog_tombstoneDeletesOlderBook_andNewerUpdateRevives() {
        val local = mapOf(
            "kDel" to BookManifestEntry("kDel", "该删的书", updatedAt = base + 500L),
            "kRevive" to BookManifestEntry("kRevive", "重新修改的书", updatedAt = base + 900L),
        )
        val remoteDeleted = mapOf("kDel" to base + 800L, "kRevive" to base + 600L)
        val (decisions, tombstones) = SyncMerger.mergeBookCatalog(local, emptyMap(), emptyMap(), remoteDeleted, now)
        assertEquals(BookCatalogDecision.DELETE_LOCAL, decisions["kDel"])
        assertEquals(BookCatalogDecision.UPLOAD_NEW, decisions["kRevive"])
        assertTrue("kDel" in tombstones)
        assertFalse("较新更新应清除旧墓碑", "kRevive" in tombstones)
    }

    @Test
    fun mergeBookState_chapterReadStateIsMonotonicAndParaIdxUsesLatestTime() {
        val local = RemoteBookState(
            syncKey = "k1",
            bookTitle = "民法总则",
            lastReadChapterIdx = 0,
            lastReadAt = 100L,
            chapterProgress = listOf(
                SyncChapterProgress(0, DbValues.READ_READING, 12, updatedAt = 200L),
                SyncChapterProgress(1, DbValues.READ_DONE, 5, updatedAt = 100L),
            ),
        )
        val remote = RemoteBookState(
            syncKey = "k1",
            bookTitle = "民法总则",
            lastReadChapterIdx = 1,
            lastReadAt = 300L,
            chapterProgress = listOf(
                SyncChapterProgress(0, DbValues.READ_NOT, 30, updatedAt = 350L),
                SyncChapterProgress(1, DbValues.READ_READING, 20, updatedAt = 400L),
            ),
        )
        val merged = SyncMerger.mergeBookState(local, remote, now)
        assertEquals(1, merged.lastReadChapterIdx)
        assertEquals(300L, merged.lastReadAt)
        val p0 = merged.chapterProgress.first { it.chapterIdx == 0 }
        val p1 = merged.chapterProgress.first { it.chapterIdx == 1 }
        // readState 单调不降：READING > NOT，DONE > READING
        assertEquals(DbValues.READ_READING, p0.readState)
        assertEquals(30, p0.lastReadParaIdx)
        assertEquals(DbValues.READ_DONE, p1.readState)
        assertEquals(20, p1.lastReadParaIdx)
    }

    @Test
    fun mergeBookState_bookmarksAndMemosUseThreeWayTombstones() {
        val bmKeep = SyncBookmark(0, 1, "保留段", createdAt = base + 100L)
        val bmDeleted = SyncBookmark(0, 2, "已删书签", createdAt = base + 100L)
        val bmReadded = SyncBookmark(0, 3, "删后又加", createdAt = base + 500L)
        val delKey2 = SyncBookKey.bookmarkKey(0, 2)
        val delKey3 = SyncBookKey.bookmarkKey(0, 3)

        val mNote = SyncMemo(0, 1, "原文", "批注笔记", createdAt = base + 100L, kind = "note")
        val mDoubt = SyncMemo(0, 4, "疑问句", "", createdAt = base + 200L, kind = "doubt")
        val mDel = SyncMemo(1, 2, "旧疑问", "", createdAt = base + 100L, kind = "doubt")
        val mDelKey = SyncBookKey.memoKey(1, 2, "doubt", base + 100L, "旧疑问")

        val local = RemoteBookState(
            syncKey = "k1",
            bookTitle = "B",
            bookmarks = listOf(bmKeep, bmDeleted),
            memos = listOf(mNote, mDel),
        )
        val remote = RemoteBookState(
            syncKey = "k1",
            bookTitle = "B",
            bookmarks = listOf(bmReadded),
            deletedBookmarks = mapOf(delKey2 to base + 200L, delKey3 to base + 300L),
            memos = listOf(mDoubt),
            deletedMemos = mapOf(mDelKey to base + 300L),
        )
        val merged = SyncMerger.mergeBookState(local, remote, now)
        assertEquals(setOf(1, 3), merged.bookmarks.map { it.paraIdx }.toSet())
        assertEquals(listOf("note", "doubt"), merged.memos.sortedBy { it.createdAt }.map { it.kind })
    }

    @Test
    fun mergeBookState_fsrsPicksMostRecentlyReviewedCard() {
        val freshCard = SyncReviewItem(0, "第一章", "CHAPTER", 0, dueAt = 1000L, fsrsLastReviewAt = null)
        val reviewedOld = SyncReviewItem(0, "第一章", "CHAPTER", 3, dueAt = 5000L, fsrsState = 2, fsrsStability = 3.2, fsrsDifficulty = 5.1, fsrsLastReviewAt = 2000L)
        val reviewedNew = SyncReviewItem(0, "第一章", "CHAPTER", 7, dueAt = 9000L, fsrsState = 2, fsrsStability = 7.4, fsrsDifficulty = 4.6, fsrsLastReviewAt = 4000L)

        // 新卡 vs 已复习卡 -> 已复习胜出
        val m1 = SyncMerger.mergeBookState(
            RemoteBookState("k", "B", reviewItems = listOf(freshCard)),
            RemoteBookState("k", "B", reviewItems = listOf(reviewedOld)),
            now,
        )
        assertEquals(3, m1.reviewItems.single().intervalIdx)

        // 双复习卡 -> fsrsLastReviewAt 较新胜出
        val m2 = SyncMerger.mergeBookState(
            RemoteBookState("k", "B", reviewItems = listOf(reviewedNew)),
            RemoteBookState("k", "B", reviewItems = listOf(reviewedOld)),
            now,
        )
        assertEquals(7, m2.reviewItems.single().intervalIdx)
        assertEquals(7.4, m2.reviewItems.single().fsrsStability ?: 0.0, 1e-6)
    }

    @Test
    fun mergeBookState_readingStatsAggregatesPerDeviceIdempotently() {
        val local = RemoteBookState(
            syncKey = "k",
            bookTitle = "B",
            readingStats = mapOf("2026-12-11" to mapOf("phone" to 20, "tablet" to 5)),
        )
        val remote = RemoteBookState(
            syncKey = "k",
            bookTitle = "B",
            readingStats = mapOf("2026-12-11" to mapOf("phone" to 10, "tablet" to 15)),
        )
        val m1 = SyncMerger.mergeBookState(local, remote, now)
        val day = m1.readingStats["2026-12-11"]!!
        assertEquals(20, day["phone"])
        assertEquals(15, day["tablet"])
        assertEquals(35, day.values.sum())

        // 幂等性验证：再次与自身合并总量不翻倍
        val m2 = SyncMerger.mergeBookState(m1, m1, now)
        assertEquals(35, m2.readingStats["2026-12-11"]!!.values.sum())
    }

    @Test
    fun mergeBookState_qaTrimsTo50AndQuizAttemptsUnionDedupes() {
        val qaLocal = (1..40).map { SyncQa(0, "章", "q$it", "a$it", createdAt = it.toLong()) }
        val qaRemote = (30..65).map { SyncQa(0, "章", "q$it", "a$it", createdAt = it.toLong()) }
        val attemptsLocal = listOf(SyncQuizAttempt(0, 0, "错", "WRONG", null, 100L))
        val attemptsRemote = listOf(
            SyncQuizAttempt(0, 0, "错", "WRONG", null, 100L),
            SyncQuizAttempt(0, 0, "对", "CORRECT", null, 200L),
        )
        val merged = SyncMerger.mergeBookState(
            RemoteBookState("k", "B", qaHistory = qaLocal, quizAttempts = attemptsLocal),
            RemoteBookState("k", "B", qaHistory = qaRemote, quizAttempts = attemptsRemote),
            now,
        )
        assertEquals(50, merged.qaHistory.size)
        assertEquals(65L, merged.qaHistory.first().createdAt)
        assertEquals(2, merged.quizAttempts.size)
    }

    @Test
    fun mergeBookContent_prefersMarkedParagraphsAndNewerAssets() {
        val local = RemoteBookContent(
            syncKey = "k", title = "书", author = "作者", sourceType = "TXT",
            totalChapters = 1, createdAt = 1L, contentUpdatedAt = 500L,
            chapters = listOf(SyncChapter(0, "第一章", gist = null)),
            paragraphs = listOf(
                SyncParagraph(0, 0, "段0", aiAction = DbValues.ACT_NONE),
                SyncParagraph(0, 1, "段1", aiAction = DbValues.ACT_EXPLAIN, why = "旧讲"),
            ),
            paraNotes = listOf(
                SyncParaNote(0, listOf(1), "旧标题", "旧内容", null, "[]", null, null, "m", "v1", createdAt = 100L),
            ),
            chapterAssets = listOf(
                SyncChapterAsset(0, "旧总结", "树", null, "记", "串", "[]", "m", "v1", createdAt = 100L),
            ),
        )
        val remote = RemoteBookContent(
            syncKey = "k", title = "书", author = "作者", sourceType = "TXT",
            totalChapters = 1, createdAt = 1L, contentUpdatedAt = 800L,
            chapters = listOf(SyncChapter(0, "第一章", gist = "远端要点")),
            paragraphs = listOf(
                SyncParagraph(0, 0, "段0", aiAction = DbValues.ACT_SKIP),
                SyncParagraph(0, 1, "段1", aiAction = DbValues.ACT_EXPLAIN, why = "新讲"),
            ),
            paraNotes = listOf(
                SyncParaNote(0, listOf(1), "新标题", "新内容", null, "[]", null, null, "m", "v1", createdAt = 400L),
            ),
            chapterAssets = listOf(
                SyncChapterAsset(0, "新总结", "树", null, "记", "串", "[]", "m", "v1", createdAt = 300L),
            ),
        )
        val merged = SyncMerger.mergeBookContent(local, remote)
        assertEquals("远端要点", merged.chapters.single().gist)
        assertEquals(DbValues.ACT_SKIP, merged.paragraphs[0].aiAction)
        assertEquals("新讲", merged.paragraphs[1].why)
        assertEquals("新标题", merged.paraNotes.single().title)
        assertEquals("新总结", merged.chapterAssets.single().summaryMd)
    }

    @Test
    fun mergeBookState_mergesDoubtResolutionQaGuessRecallRecordsAndSubject() {
        val local = RemoteBookState(
            syncKey = "k1",
            bookTitle = "物理学",
            memos = listOf(
                SyncMemo(0, 1, "原文", "疑惑点", createdAt = base + 100L, kind = "doubt", resolved = false, aiAnswer = null),
            ),
            qaHistory = listOf(
                SyncQa(0, "第一章", "为何成立", "解答", createdAt = base + 200L, quote = "原文", myGuess = ""),
            ),
            recallRecords = listOf(
                SyncRecallRecord(0, "复述A", 80, DbValues.RECALL_GOOD, createdAt = base + 300L),
            ),
        )
        val remote = RemoteBookState(
            syncKey = "k1",
            bookTitle = "物理学",
            memos = listOf(
                SyncMemo(0, 1, "原文", "疑惑点", createdAt = base + 100L, kind = "doubt", resolved = true, resolvedAt = base + 500L, aiAnswer = "AI 详解"),
            ),
            qaHistory = listOf(
                SyncQa(0, "第一章", "为何成立", "解答", createdAt = base + 200L, quote = "", myGuess = "我的猜想"),
            ),
            recallRecords = listOf(
                SyncRecallRecord(0, "复述A", 80, DbValues.RECALL_GOOD, createdAt = base + 300L),
                SyncRecallRecord(0, "复述B", 65, DbValues.RECALL_PARTIAL, createdAt = base + 400L),
            ),
        )
        val merged = SyncMerger.mergeBookState(local, remote, now)
        val memo = merged.memos.single()
        assertTrue(memo.resolved)
        assertEquals(base + 500L, memo.resolvedAt)
        assertEquals("AI 详解", memo.aiAnswer)
        val qa = merged.qaHistory.single()
        assertEquals("原文", qa.quote)
        assertEquals("我的猜想", qa.myGuess)
        assertEquals(2, merged.recallRecords.size)
        assertEquals("复述B", merged.recallRecords.first().recallText)

        val mergedContent = SyncMerger.mergeBookContent(
            RemoteBookContent("k1", "书", "作者", "MD", totalChapters = 1, createdAt = 1L, contentUpdatedAt = 100L, subject = DbValues.SUBJECT_LAW),
            RemoteBookContent("k1", "书", "作者", "MD", totalChapters = 1, createdAt = 1L, contentUpdatedAt = 200L, subject = DbValues.SUBJECT_STEM),
        )
        assertEquals(DbValues.SUBJECT_STEM, mergedContent.subject)
    }
}
