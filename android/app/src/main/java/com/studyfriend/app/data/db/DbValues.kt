package com.studyfriend.app.data.db

/** 字符串枚举值的唯一定义处；DAO SQL 里出现的同名字面量须与此保持一致 */
object DbValues {
    // books.sourceType
    const val SRC_TXT = "TXT"
    const val SRC_PDF = "PDF"
    const val SRC_PASTE = "PASTE"
    const val SRC_MD = "MD"
    const val SRC_DOCX = "DOCX"

    // books.subject：按书切换 AI 提示词模板（默认 LAW，保持存量法学教材提示词行为不变）
    const val SUBJECT_LAW = "LAW"
    const val SUBJECT_HUMANITIES = "HUMANITIES"
    const val SUBJECT_STEM = "STEM"

    // books.status
    const val BOOK_IMPORTED = "IMPORTED"
    const val BOOK_READY = "READY"

    // chapters.readState
    const val READ_NOT = "NOT_READ"
    const val READ_READING = "READING"
    const val READ_DONE = "DONE"

    // paragraphs.role
    const val ROLE_BODY = "BODY"
    const val ROLE_FRONT = "FRONT"
    const val ROLE_BACK = "BACK"
    const val ROLE_TOC = "TOC" // 目录条目（特殊展示 + AI 全链路跳过）
    const val ROLE_FOOTNOTE = "FOOTNOTE" // 页面脚注（小字展示 + AI 全链路跳过）
    const val ROLE_FIGURE = "FIGURE" // bookocr 成品的〔图：…〕图描述行（次级展示 + AI 跳过）

    // paragraphs.aiAction（粗读三态 + 未规划占位）
    const val ACT_NONE = "NONE"
    const val ACT_SKIP = "SKIP"
    const val ACT_EXPLAIN = "EXPLAIN"
    const val ACT_GROUP = "GROUP"

    // vision_queue.status（视觉后台队列，OPT-F）
    const val VQ_PENDING = "PENDING"
    const val VQ_DONE = "DONE"
    const val VQ_FAILED = "FAILED"

    // quiz_attempts.verdict
    const val VERDICT_CORRECT = "CORRECT"
    const val VERDICT_WRONG = "WRONG"
    const val VERDICT_PARTIAL = "PARTIAL"

    // quiz_attempts.source（批D）：章末自测 / 讲解卡自问
    const val ATTEMPT_SUMMARY = "SUMMARY"
    const val ATTEMPT_NOTE = "NOTE"

    /** 讲解自问作答的 qIndex 基线：章末自测题 ≤5 条，10000 起空间隔离（生成页与错题本两侧共用） */
    const val NOTE_Q_BASE = 10000

    // review_items.itemType（批D + 第3期）：章末包 / 术语翻转卡 / 错题本同步卡
    const val ITEM_CHAPTER = "CHAPTER"
    const val ITEM_TERM = "TERM"
    const val ITEM_WRONG = "WRONG"

    // recall_records.grade（第3期）：合书复述评定档位
    const val RECALL_GOOD = "GOOD"
    const val RECALL_PARTIAL = "PARTIAL"
    const val RECALL_MISSED = "MISSED"

    // review_items.fsrsState（P0-① FSRS）：java-fsrs State 枚举值 1/2/3
    const val FSRS_STATE_LEARNING = 1
    const val FSRS_STATE_REVIEW = 2
    const val FSRS_STATE_RELEARNING = 3

    /** 复习间隔天数表，intervalIdx 0..4 对应（P0-① 前的旧档位制；列已改存 FSRS 排出天数，表仅存档） */
    val REVIEW_INTERVAL_DAYS = intArrayOf(1, 3, 7, 14, 30)
}
