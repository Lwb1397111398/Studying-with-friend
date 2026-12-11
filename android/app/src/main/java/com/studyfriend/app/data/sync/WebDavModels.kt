package com.studyfriend.app.data.sync

import kotlinx.serialization.Serializable

/** WebDAV 配置摘要（明文密码不出库，仅给 hasPassword 标记） */
data class WebDavConfig(
    val serverUrl: String = "",
    val username: String = "",
    val hasPassword: Boolean = false,
    val remoteDir: String = DEFAULT_REMOTE_DIR,
    val syncFigures: Boolean = true,
    val lastSyncAt: Long = 0L,
    val lastSummary: String = "",
) {
    val isConfigured: Boolean
        get() = serverUrl.isNotBlank() && username.isNotBlank() && hasPassword

    companion object {
        const val JIANGUOYUN_URL = "https://dav.jianguoyun.com/dav/"
        const val DEFAULT_REMOTE_DIR = "StudyFriend"
    }
}

/** WebDAV 操作异常（message 均为可直接给用户看的人话） */
class WebDavException(message: String, val httpCode: Int? = null) : Exception(message)

/** 同步进度阶段提示（供 UI 展示实时进度） */
data class SyncProgress(val stage: String, val detail: String = "")

/** 同步完成后的人话统计报告 */
data class SyncReport(
    val uploadedBooks: Int = 0,
    val downloadedBooks: Int = 0,
    val mergedBooks: Int = 0,
    val deletedLocalBooks: Int = 0,
    val uploadedFigures: Int = 0,
    val downloadedFigures: Int = 0,
    val warnings: List<String> = emptyList(),
    val syncedAt: Long = System.currentTimeMillis(),
) {
    fun toSummaryText(): String {
        val parts = buildList {
            if (uploadedBooks > 0) add("上传 $uploadedBooks 本")
            if (downloadedBooks > 0) add("下载 $downloadedBooks 本")
            if (mergedBooks > 0) add("合并 $mergedBooks 本")
            if (deletedLocalBooks > 0) add("移除 $deletedLocalBooks 本")
            val figTotal = uploadedFigures + downloadedFigures
            if (figTotal > 0) add("同步插图 $figTotal 张")
        }
        val main = if (parts.isEmpty()) "两端已一致，无需更新" else parts.joinToString("、")
        return if (warnings.isEmpty()) main else "$main（另有 ${warnings.size} 条提示）"
    }
}

// ============ 远端同步协议 DTO（JSON，@Serializable） ============

@Serializable
data class SyncManifest(
    val schemaVersion: Int = 1,
    val updatedAt: Long = 0L,
    val deviceId: String = "",
    val books: Map<String, BookManifestEntry> = emptyMap(),
    /** 已删除书籍墓碑：syncKey -> 删除时间戳 ms */
    val deletedBooks: Map<String, Long> = emptyMap(),
    /** 远端已存插图 md5 集合（去重，跨书/重传零重复） */
    val figureIndex: Set<String> = emptySet(),
)

@Serializable
data class BookManifestEntry(
    val syncKey: String,
    val title: String,
    val author: String = "",
    val updatedAt: Long = 0L,
    val contentHash: String = "",
    val stateHash: String = "",
    val figureMd5s: List<String> = emptyList(),
)

@Serializable
data class RemoteBookContent(
    val syncKey: String,
    val title: String,
    val author: String,
    val sourceType: String,
    val filePath: String = "",
    val status: String = "READY",
    val totalChapters: Int,
    val createdAt: Long,
    val contentUpdatedAt: Long,
    val chapters: List<SyncChapter> = emptyList(),
    val paragraphs: List<SyncParagraph> = emptyList(),
    val paraNotes: List<SyncParaNote> = emptyList(),
    val chapterAssets: List<SyncChapterAsset> = emptyList(),
    val figures: List<SyncFigure> = emptyList(),
    val subject: String = "LAW",
)

@Serializable
data class SyncChapter(
    val idx: Int,
    val title: String,
    val level: Int = 1,
    val parentOrder: Int? = null,
    val calibrated: Boolean = false,
    val gist: String? = null,
    val keyTermsJson: String? = null,
)

@Serializable
data class SyncParagraph(
    val chapterIdx: Int,
    val idx: Int,
    val text: String,
    val role: String = "BODY",
    val aiAction: String = "NONE",
    /** 存同组首段的 idx（而非本机自增 paraId），落库重映射 */
    val groupHeadIdx: Int? = null,
    val why: String? = null,
    val pageNo: Int? = null,
)

@Serializable
data class SyncParaNote(
    val chapterIdx: Int,
    /** 使用章节内段 idx 列表替代本机自增 paraId，落库时反查本机段 id 重编码 */
    val paraIdxs: List<Int>,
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

@Serializable
data class SyncChapterAsset(
    val chapterIdx: Int,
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

@Serializable
data class SyncFigure(
    val chapterIdx: Int,
    val pageNo: Int,
    val ordAfterPara: Int,
    val bboxY0: Float,
    val seqNo: Int,
    val width: Int,
    val height: Int,
    val format: String,
    val md5: String,
    val createdAt: Long,
)

@Serializable
data class RemoteBookState(
    val syncKey: String,
    val bookTitle: String,
    val bookAuthor: String = "",
    val overviewJson: String? = null,
    val bookUpdatedAt: Long = 0L,
    val lastReadChapterIdx: Int? = null,
    val lastReadAt: Long? = null,
    val chapterProgress: List<SyncChapterProgress> = emptyList(),
    val bookmarks: List<SyncBookmark> = emptyList(),
    val memos: List<SyncMemo> = emptyList(),
    val qaHistory: List<SyncQa> = emptyList(),
    val quizAttempts: List<SyncQuizAttempt> = emptyList(),
    val reviewItems: List<SyncReviewItem> = emptyList(),
    val recallRecords: List<SyncRecallRecord> = emptyList(),
    /** day (yyyy-MM-dd) -> (deviceId -> minutes)；各设备独立累计后求 max 再 sum */
    val readingStats: Map<String, Map<String, Int>> = emptyMap(),
    val deletedBookmarks: Map<String, Long> = emptyMap(),
    val deletedMemos: Map<String, Long> = emptyMap(),
)

@Serializable
data class SyncChapterProgress(
    val chapterIdx: Int,
    val readState: String = "NOT_READ",
    val lastReadParaIdx: Int? = null,
    val updatedAt: Long = 0L,
)

@Serializable
data class SyncBookmark(
    val chapterIdx: Int,
    val paraIdx: Int,
    val preview: String,
    val createdAt: Long,
)

@Serializable
data class SyncMemo(
    val chapterIdx: Int,
    val paraIdx: Int,
    val quote: String,
    val text: String,
    val createdAt: Long,
    val kind: String = "note",
    val resolved: Boolean = false,
    val resolvedAt: Long? = null,
    val aiAnswer: String? = null,
)

@Serializable
data class SyncQa(
    val chapterIdx: Int,
    val chapterTitle: String,
    val question: String,
    val answer: String,
    val createdAt: Long,
    val quote: String = "",
    val myGuess: String = "",
)

@Serializable
data class SyncRecallRecord(
    val chapterIdx: Int,
    val recallText: String,
    val score: Int,
    val grade: String,
    val coveredJson: String = "[]",
    val missedJson: String = "[]",
    val feedback: String = "",
    val createdAt: Long,
)

@Serializable
data class SyncQuizAttempt(
    val chapterIdx: Int,
    val qIndex: Int,
    val answer: String,
    val verdict: String,
    val feedback: String? = null,
    val createdAt: Long,
    val source: String = "SUMMARY",
)

@Serializable
data class SyncReviewItem(
    val chapterIdx: Int,
    val title: String,
    val itemType: String = "CHAPTER",
    val intervalIdx: Int = 0,
    val dueAt: Long,
    val done: Boolean = false,
    val fsrsState: Int = 1,
    val fsrsStability: Double? = null,
    val fsrsDifficulty: Double? = null,
    val fsrsLastReviewAt: Long? = null,
    val refKey: String = "",
)

// ============ 本机同步元数据（存 filesDir/sync/local_state.json） ============

@Serializable
data class SyncLocalMeta(
    val deviceId: String = "",
    /** 本机 bookId -> syncKey 映射，用于推导删书墓碑 */
    val knownBooks: Map<Long, String> = emptyMap(),
    /** 本机产生过的删书墓碑（含已同步） */
    val deletedBooks: Map<String, Long> = emptyMap(),
    val bookBaselines: Map<String, LocalBookBaseline> = emptyMap(),
)

@Serializable
data class LocalBookBaseline(
    val contentHash: String = "",
    val stateHash: String = "",
    val bookmarkKeys: Set<String> = emptySet(),
    val memoKeys: Set<String> = emptySet(),
    val chapterProgress: Map<Int, SyncChapterProgress> = emptyMap(),
    /** 上次同步时已上传到远端「本设备累计阅读分钟」，用于零侵入算增量 */
    val syncedDeviceMinutesByDay: Map<String, Int> = emptyMap(),
    /** 上次同步后的总阅读分钟（全设备之和），用于推导本地新增阅读时长 */
    val syncedTotalMinutesByDay: Map<String, Int> = emptyMap(),
    /** 上次同步后的完整按设备分账统计（防止再次同步时因缺他机份额导致 stateHash 失效） */
    val syncedReadingStats: Map<String, Map<String, Int>> = emptyMap(),
    val deletedBookmarks: Map<String, Long> = emptyMap(),
    val deletedMemos: Map<String, Long> = emptyMap(),
)
