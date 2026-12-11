package com.studyfriend.app.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/** 键值设置（AI 地址 / Key / 模型名等），key 为主键 */
@Entity(tableName = "settings")
data class SettingEntity(
    @PrimaryKey val key: String,
    val value: String,
)

/** 一本书；复杂 AI 产物存 JSON 字符串，时间戳一律 epoch ms */
@Entity(tableName = "books")
data class BookEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val author: String,
    val sourceType: String, // TXT / PDF / PASTE
    val filePath: String,
    val status: String, // IMPORTED / READY
    val totalChapters: Int,
    val overviewJson: String?, // M6 全书总览落点
    val createdAt: Long,
    val updatedAt: Long,
    /** 最近在读位置（v7）：进阅读页即更新——「继续读」入口与书架最近在读排序的数据源 */
    val lastReadChapterId: Long? = null,
    val lastReadAt: Long? = null,
    /** 学科提示词模板（v15）：LAW=法学教材 / HUMANITIES=通用社科 / STEM=理工技术 */
    val subject: String = DbValues.SUBJECT_LAW,
)

/** 一章/单元；gist、keyTermsJson 是粗读规划的章节级产物 */
@Entity(
    tableName = "chapters",
    foreignKeys = [
        ForeignKey(
            entity = BookEntity::class,
            parentColumns = ["id"],
            childColumns = ["bookId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("bookId")],
)
data class ChapterEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: Long,
    val idx: Int,
    val title: String,
    val readState: String, // NOT_READ / READING / DONE
    val gist: String?,
    val keyTermsJson: String?,
    /** P3b-2 节挂接产物：1=章 2=节（TocEntry.level 口径）。NOT NULL DEFAULT 1=未校准书
     *  自动同构（计划案 §3.3「level 全 1、旧查询零改动」），P3b-3/P5 消费 */
    val level: Int = 1,
    /** P3b-2 节挂接产物：父章在 level1 章序列中的 1-based 序号（TocChapterCalibrator 节挂接
     *  `parentOrder = level1IndexOf[host]`，以代码为准；本列旧注释「同级内的排序序号」系笔误已修正）。
     *  P5 章节树 UI 按此把节行挂到父章下 */
    val parentOrder: Int? = null,
    /** P3b-2 目录校准标志（false=未校准/目录不可用）。本期加列不消费，语义定义权归 P5 */
    val calibrated: Boolean = false,
    /** 阅读位置记忆（v7）：读到哪段的 0-based paragraphs.idx；null=未记录（重进从顶部）。
     *  存段 idx 而非列表行下标——图行混排与段落重排都会让行下标漂移，段 idx 稳定 */
    val lastReadParaIdx: Int? = null,
)

/** 一个自然段；aiAction 是粗读规划的三态决定（NONE 仅占位） */
@Entity(
    tableName = "paragraphs",
    foreignKeys = [
        ForeignKey(
            entity = ChapterEntity::class,
            parentColumns = ["id"],
            childColumns = ["chapterId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("chapterId"),
        Index(value = ["chapterId", "idx"], unique = true),
    ],
)
data class ParagraphEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val chapterId: Long,
    val idx: Int,
    val text: String,
    val role: String, // BODY / FRONT / TOC
    val aiAction: String = "NONE", // NONE / SKIP / EXPLAIN / GROUP
    val groupId: Long? = null, // GROUP 时同组合并号
    val why: String? = null, // AI 决定理由，界面"为什么讲这段"
    /** P3b-2：段首页码（1-based PDF 页，跨页并段取首页；TXT/粘贴=null）——目录驱动切章的锚定与段落重排依据 */
    val pageNo: Int? = null,
)

/**
 * 视觉后台队列（OPT-F）：超出单次同步转写上限的可疑页，导入时先用文字层内容
 * 入库，页级转写任务落此表交 WorkManager 慢慢消化（每页一任务，断点续跑）。
 * originChars 存该页清洗后段落字符合计（VisionTranscriber 长度守卫口径），
 * Worker 免重跑整书提取。
 */
@Entity(
    tableName = "vision_queue",
    foreignKeys = [
        ForeignKey(
            entity = BookEntity::class,
            parentColumns = ["id"],
            childColumns = ["bookId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("bookId"), Index(value = ["bookId", "pageNo"], unique = true)],
)
data class VisionQueueEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: Long,
    val uri: String, // PDF 内容 uri（Worker 重渲染视觉输入用，导入时已持久化读权限）
    val pageNo: Int, // 1-based PDF 页号
    val originChars: Int,
    val status: String, // PENDING / DONE / FAILED
    val attempts: Int = 0,
    /** P4 低质量放行标记：该页是幸存图页且文字层烂（第一道闸放行），第二道闸据此放行转写 */
    val lowQuality: Boolean = false,
    val updatedAt: Long,
)

/**
 * 导入时提取的原生 PDF 示意图（P4）；与 chapter_assets（AI 产物）语义正交，不共享列。
 * file 为相对 filesDir 路径 `figures/{bookId}/p{pageNo}_f{seqNo}.{format}`——seqNo 全书唯一，
 * 根除同页同锚多图的文件名碰撞（计划案 r9-P0-1）。
 */
@Entity(
    tableName = "figures",
    foreignKeys = [
        ForeignKey(
            entity = BookEntity::class,
            parentColumns = ["id"],
            childColumns = ["bookId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = ChapterEntity::class,
            parentColumns = ["id"],
            childColumns = ["chapterId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("bookId"), Index("chapterId")],
)
data class FigureEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: Long,
    val chapterId: Long,
    /** 1-based PDF 页号（与 paragraphs.pageNo 同口径） */
    val pageNo: Int,
    /** 页内锚定：插在该页第 N 段之后，0-based（页内全量段口径）；-1=页首前 */
    val ordAfterPara: Int,
    /** 同页多图的次级排序键：折算后显示空间图顶 y（pt） */
    val bboxY0: Float,
    /** 全书图序号：提取时按 pageNo/ordAfterPara/bboxY0 排序 1 起赋号（file 命名依赖，先于落盘算定） */
    val seqNo: Int,
    val file: String,
    /** 落盘文件的实际像素（aspectRatio 占位用） */
    val width: Int,
    val height: Int,
    val format: String, // png / jpg
    /** filesDir 最终落盘文件字节摘要（复制失败即不落库，无孤儿值） */
    val md5: String,
    /** 本期一次性写入，不预留 updatedAt（P6 caption 走独立表） */
    val createdAt: Long,
)

/** 一条段落讲解（可覆盖 1~N 个段落，paraIds 为 JSON 数组） */
@Entity(
    tableName = "para_notes",
    foreignKeys = [
        ForeignKey(
            entity = ChapterEntity::class,
            parentColumns = ["id"],
            childColumns = ["chapterId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("chapterId")],
)
data class ParaNoteEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val chapterId: Long,
    val paraIds: String,
    val title: String,
    val friendly: String,
    val analogy: String?,
    val keyPointsJson: String,
    val memoryHook: String?,
    val questionsJson: String?,
    val model: String,
    val promptVersion: String,
    val createdAt: Long,
)

/** 章末资产：一章一份，chapterId 即主键（@Upsert 冲突必命中本行，无自增 id） */
@Entity(
    tableName = "chapter_assets",
    foreignKeys = [
        ForeignKey(
            entity = ChapterEntity::class,
            parentColumns = ["id"],
            childColumns = ["chapterId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class ChapterAssetEntity(
    @PrimaryKey val chapterId: Long,
    val summaryMd: String,
    val mindmapTree: String, // TAB 缩进树（听的思维格式）
    val mindmapJson: String?, // mind-elixir 节点 JSON
    val memoryMd: String,
    val chainMd: String,
    val quizJson: String,
    val model: String,
    val promptVersion: String,
    val createdAt: Long,
)

/** 一条做题记录 */
@Entity(
    tableName = "quiz_attempts",
    foreignKeys = [
        ForeignKey(
            entity = ChapterEntity::class,
            parentColumns = ["id"],
            childColumns = ["chapterId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("chapterId")],
)
data class QuizAttemptEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val chapterId: Long,
    val qIndex: Int,
    val answer: String,
    val verdict: String, // CORRECT / WRONG / PARTIAL
    val feedback: String?,
    val createdAt: Long,
    /** 批D：作答来源——SUMMARY=章末自测（存量默认）；NOTE=讲解卡自问（qIndex=noteId*10+题序） */
    val source: String = "SUMMARY",
)

/** 间隔复习排期项；unique(bookId,chapterId,title) 防章末包重生成时重复排期 */
@Entity(
    tableName = "review_items",
    foreignKeys = [
        ForeignKey(
            entity = BookEntity::class,
            parentColumns = ["id"],
            childColumns = ["bookId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = ChapterEntity::class,
            parentColumns = ["id"],
            childColumns = ["chapterId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["bookId", "chapterId", "title"], unique = true),
        Index("dueAt"),
        Index("chapterId"),
    ],
)
data class ReviewItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: Long,
    val chapterId: Long,
    val title: String, // 章节名，到期列表展示用
    val intervalIdx: Int, // P0-① 起改存 FSRS 排出的天数（旧档位索引仅存量行遗留，只展示不消费）
    val dueAt: Long,
    val done: Boolean = false,
    /** 批D：排期项类型——CHAPTER=章末包（存量默认）；TERM=术语翻转卡（title=术语，问法由 UI 定） */
    val itemType: String = "CHAPTER",
    // ---- P0-① FSRS（java-fsrs 1.0.0）卡片状态：每行一张卡（章卡/术语卡），到期查询仍以 dueAt 为权威 ----
    /** 学习步留空：日粒度复习单元不走 Anki 式同日小步，任意评分后均转 REVIEW 按天排期 */
    val fsrsState: Int = DbValues.FSRS_STATE_LEARNING,
    /** null = 没复习过的新卡（首次评分由 FSRS 初始参数定 S/D）；迁移回填 = 旧档位折算 */
    val fsrsStability: Double? = null,
    val fsrsDifficulty: Double? = null,
    val fsrsLastReviewAt: Long? = null,
    /** 外部关联键（v15）：如 WRONG 卡存 "wrong:{bookId}:{chapterId}:{qIdx}" 用于与错题本双向同步 */
    val refKey: String = "",
)

/**
 * FSRS 复习日志（P0-①）：每条评分一行。用途：撤销评分（backlog）/ 未来 FSRS 参数训练数据。
 * 不进备份（恢复时 review_items 清空 → CASCADE 同步清空，排期状态随 review_items.fsrs* 列走）。
 */
@Entity(
    tableName = "review_log",
    foreignKeys = [
        ForeignKey(
            entity = ReviewItemEntity::class,
            parentColumns = ["id"],
            childColumns = ["itemId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("itemId")],
)
data class ReviewLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val itemId: Long,
    /** java-fsrs Rating：1=Again(忘了) 2=Hard(模糊) 3=Good(记得) 4=Easy(太简单) */
    val rating: Int,
    val stateBefore: Int,
    val stabilityBefore: Double?,
    val difficultyBefore: Double?,
    val dueBefore: Long,
    val scheduledDays: Double,
    val dueAt: Long,
    val reviewedAt: Long,
)

/**
 * 书签（v7）：锚到一个自然段（chapterId + paraIdx）；preview 冗余存段前 40 字，
 * 免得展示时再 join paragraphs（段落无 FK 依赖，章重建后段 id 会漂，preview 保底可读）。
 */
@Entity(
    tableName = "bookmarks",
    foreignKeys = [
        ForeignKey(
            entity = BookEntity::class,
            parentColumns = ["id"],
            childColumns = ["bookId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = ChapterEntity::class,
            parentColumns = ["id"],
            childColumns = ["chapterId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("bookId"), Index("chapterId")],
)
data class BookmarkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: Long,
    val chapterId: Long,
    val paraIdx: Int,
    val preview: String,
    val createdAt: Long,
)

/**
 * 随手问历史（v7）：每轮问答一行，每书保留最近 50 条（写入时 trim）。
 * chapterId 故意不建 FK——章可能因目录重切消失，历史应存活到删书为止；
 * chapterTitle 写入时冗余，展示不再依赖 chapters 行存在。
 */
@Entity(
    tableName = "qa_history",
    foreignKeys = [
        ForeignKey(
            entity = BookEntity::class,
            parentColumns = ["id"],
            childColumns = ["bookId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("bookId")],
)
data class QaHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: Long,
    val chapterId: Long,
    val chapterTitle: String,
    val question: String,
    val answer: String,
    val createdAt: Long,
    /** 发起提问时选中的原文片段（v15） */
    val quote: String = "",
    /** 发起提问时填写的「我的理解」（v15） */
    val myGuess: String = "",
)

/**
 * 段落批注（学习闭环轮）：用户自己的读书笔记，锚到一个自然段。
 * paraId 故意不建 FK——段落可能因章重建而漂移 id（与 qa_history 的 chapterId 同款取舍），
 * quote 冗余存划词选中的原文片段（≤100 字），段漂移后批注仍可读；
 * 阅读页标记按 paraId 匹配段落行，匹配不到不显示标记、抽屉列表里仍可见。
 */
@Entity(
    tableName = "para_memos",
    foreignKeys = [
        ForeignKey(
            entity = BookEntity::class,
            parentColumns = ["id"],
            childColumns = ["bookId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = ChapterEntity::class,
            parentColumns = ["id"],
            childColumns = ["chapterId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("bookId"), Index("chapterId")],
)
data class ParaMemoEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: Long,
    val chapterId: Long,
    val paraId: Long,
    val paraIdx: Int,
    val quote: String,
    val text: String,
    val createdAt: Long,
    /** 'note'=普通批注；'doubt'=存疑（待弄懂清单，实景体验轮第七波）。存量行回填 'note' */
    val kind: String = KIND_NOTE,
    /** 存疑销账状态（v15）：true=已弄懂 */
    val resolved: Boolean = false,
    /** 存疑销账时间戳（v15） */
    val resolvedAt: Long? = null,
    /** 存疑集中问 AI 得到的解答缓存（v15） */
    val aiAnswer: String? = null,
) {
    companion object {
        const val KIND_NOTE = "note"
        const val KIND_DOUBT = "doubt"
    }
}

/**
 * 合书复述记录（v15）：用户在章末资产页不看原文复述本章核心内容及 AI 判卷结果。
 */
@Entity(
    tableName = "recall_records",
    foreignKeys = [
        androidx.room.ForeignKey(
            entity = BookEntity::class,
            parentColumns = ["id"],
            childColumns = ["bookId"],
            onDelete = androidx.room.ForeignKey.CASCADE,
        ),
        androidx.room.ForeignKey(
            entity = ChapterEntity::class,
            parentColumns = ["id"],
            childColumns = ["chapterId"],
            onDelete = androidx.room.ForeignKey.CASCADE,
        ),
    ],
    indices = [androidx.room.Index("bookId"), androidx.room.Index("chapterId")],
)
data class RecallRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: Long,
    val chapterId: Long,
    val recallText: String,
    val score: Int,
    val grade: String, // GOOD / PARTIAL / MISSED
    val coveredJson: String = "[]",
    val missedJson: String = "[]",
    val feedback: String = "",
    val createdAt: Long,
)

/**
 * AI 调用 Token 与人民币成本账本（v15）。
 */
@Entity(
    tableName = "ai_usage_logs",
    indices = [androidx.room.Index("createdAt"), androidx.room.Index("profileId")],
)
data class AiUsageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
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

/**
 * 全要素跨书检索 FTS4 虚表（v15）：仅 tokens 列建索引（经 FtsTokenizer 拆词），
 * 其余定位与预览字段标记为 notIndexed。
 */
@androidx.room.Fts4(
    notIndexed = [
        "bookId",
        "chapterId",
        "paraIdx",
        "elemType",
        "targetId",
        "bookTitle",
        "title",
        "snippet",
    ],
)
@Entity(tableName = "search_fts")
data class SearchFtsEntity(
    val bookId: Long,
    val chapterId: Long,
    val paraIdx: Int,
    val elemType: String, // PARA / NOTE / MEMO / DOUBT / SUMMARY / TERM / QA / QUESTION
    val targetId: Long,
    val bookTitle: String,
    val title: String,
    val snippet: String,
    val tokens: String,
)

/**
 * 阅读时长统计（体验增量轮）：一本书一天一行，minutes 累计（upsert 递增）。
 * 复合主键 (bookId, day)，day 为本地时区 yyyy-MM-dd；删书 CASCADE。
 * 复合主键前缀已覆盖 bookId，不另建索引。
 */
@Entity(
    tableName = "reading_stats",
    primaryKeys = ["bookId", "day"],
    foreignKeys = [
        ForeignKey(
            entity = BookEntity::class,
            parentColumns = ["id"],
            childColumns = ["bookId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class ReadingStatEntity(
    val bookId: Long,
    val day: String,
    val minutes: Int,
)
