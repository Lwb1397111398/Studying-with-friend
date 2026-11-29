package com.studyfriend.app.data.importer

import com.studyfriend.app.data.db.DbValues

/**
 * 章题破折号副标题归位（2026-11-29 老板装机实录）。
 *
 * 现象：《民法思维-王泽鉴2022》第五章章头在原书里是两行——
 * ```
 * 第五章 民法请求权基础体系
 * ——案例研习
 * ```
 * 排版/切块把副标题甩到下一块，于是「第五章 民法请求权基础体系」成章题、
 * 「——案例研习」成了本章第一段正文，章扉下面孤零零挂一行破折号，观感极差。
 *
 * 处理：解析入库前（以及存量书的一次性自愈迁移）把这种「章后紧跟的破折号短行」
 * 并回章题，段落本身删除——章扉/顶栏显示「第五章 民法请求权基础体系——案例研习」，
 * 正文从真正的第一节起。
 *
 * 判据刻意收窄（宁漏不误杀，正文段以破折号起头是常见修辞，不能乱并）：
 * 1. 只有「本章第一段」参与（只认 BODY 角色，目录/脚注/图题不算）；
 * 2. 以破折号起头（— ─ ― － -，含全角短横）；
 * 3. 破折号后仍有内容、整行 ≤ [MAX_TAIL_LEN] 字（副标题都是短词，长句是正文）；
 * 4. 行内不含任何句读标点、不以句末标点收尾（"——他说：……"这类台词行被 4 挡掉）；
 * 5. 本章至少还有第二段（否则并完就成空章，宁可留着不动）。
 *
 * 纯 Kotlin，无 Android 依赖：BookParser/KitBookParser 入库前调用一次，
 * MIGRATION_13_14 对存量书跑同一判据（单源，防两处漂移）。
 */
object ChapterSubtitle {

    /** 副标题长度上限（含破折号）：真书副标题都是 2~12 字的短词，「——案例研习」6 字 */
    const val MAX_TAIL_LEN = 24

    /** 合并后章题长度上限：防超长标题撑爆章扉 */
    private const val MAX_TITLE_LEN = 60

    /** 破折号族：全角长破折号/制表横线/横杠/全角减号/半角连字符（OCR 各有变体） */
    private val DASHES = charArrayOf('—', '─', '―', '－', '-')

    /** 句末标点（副标题不会以这些收尾） */
    private const val END_PUNCT = "。，、；：！？,.;:!?…"

    /** 行内句读标点（含括号/引号——出现即判为正文句子，不是副标题词） */
    private const val MID_PUNCT = "。，、；：！？,.;:!?（）()「」『』“”\"'《》"

    /**
     * 编号章题形态：「第五章 …」「Chapter 5 …」「附录一 …」「序言/导论 …」。
     * 副标题只挂在编号章题后面才是排版惯例；正文里「——以上乃本书梗概」这类短行
     * （同样无句读、同样以破折号起头）靠这条挡掉，防止存量书迁移误并。
     */
    private val CHAPTER_HEAD = Regex(
        "^(?:第[零〇一二三四五六七八九十百千0-9两]{1,7}[章编部篇节回讲课]|Chapter\\s*\\d+|附录[零〇一二三四五六七八九十百0-9]{0,4}|序章|序言|导论|前言)",
        RegexOption.IGNORE_CASE,
    )

    /**
     * 破折号副标题判定：命中返回原文（含破折号，可直接拼到章题后面），否则 null。
     * 只看单个段落的文本形态，不关心上下文。
     */
    fun subtitleTail(text: String?): String? {
        val t = text?.trim().orEmpty()
        if (t.length < 2) return null
        if (t.first() !in DASHES) return null
        if (t.last() in END_PUNCT) return null
        if (t.any { it in MID_PUNCT }) return null
        val body = t.trimStart(*DASHES).trim()
        if (body.isEmpty()) return null
        // 整行长度按「破折号 + 副标题」算；副标题本体另设上限，防「——」开头的长标题行
        if (t.length > MAX_TAIL_LEN || body.length > MAX_TAIL_LEN) return null
        return t
    }

    /**
     * 算出合并后的章题；不该并（判据不过）返回 null。
     * @param chapterTitle 现有章题（DB 里的 chapters.title / 解析产物 title）
     * @param firstParaText 本章第一段文本（调用方保证按 idx 取第一段、且是 BODY 段）
     * @param paraCount 本章段数（<2 不并，防并成空章）
     */
    fun mergedTitle(chapterTitle: String, firstParaText: String?, paraCount: Int): String? {
        if (paraCount < 2) return null
        val tail = subtitleTail(firstParaText) ?: return null
        val title = chapterTitle.trim()
        if (title.isEmpty()) return null
        // 只认编号章题（见 CHAPTER_HEAD 注释：正文短行误并防线）
        if (!CHAPTER_HEAD.containsMatchIn(title)) return null
        if (title.endsWith(tail)) return null // 已经并过（重复执行幂等）
        if (title.length + tail.length > MAX_TITLE_LEN) return null
        return title + tail
    }

    /**
     * 解析产物批量归位：逐章检查第一段，命中则章题拼上副标题、丢掉该段。
     * 调用点：BookParser.parse（TXT/PDF/OCR 通用路）与 KitBookParser.parse（成品书章表路）；
     * 存量书由 MIGRATION_13_14 走同一判据修数据。
     */
    fun apply(chapters: List<ParsedChapter>): List<ParsedChapter> = chapters.map { ch ->
        val first = ch.paras.firstOrNull()
        val merged = if (first != null && first.role == DbValues.ROLE_BODY) {
            mergedTitle(ch.title, first.text, ch.paras.size)
        } else {
            null
        }
        if (merged == null) ch else ch.copy(title = merged, paras = ch.paras.drop(1))
    }
}
