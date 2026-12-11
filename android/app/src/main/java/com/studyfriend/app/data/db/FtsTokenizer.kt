package com.studyfriend.app.data.db

/**
 * 纯 Kotlin 的中文 + 英文 FTS4 分词器。
 *
 * SQLite 内置 `simple` 分词器不会把连续汉字拆开，直接建 FTS 索引会搜不到短词。
 * 这里统一把文本拆成「单字汉字 + 小写英文/数字连续串」，写入 `search_fts.tokens`，
 * 查询时按空白切分关键词，每段拼成 FTS4 短语 `"t1 t2 ..."`（多词空格隔开即 AND）。
 */
object FtsTokenizer {

    fun tokenize(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val out = ArrayList<String>(text.length)
        val ascii = StringBuilder()
        fun flushAscii() {
            if (ascii.isNotEmpty()) {
                out += ascii.toString()
                ascii.setLength(0)
            }
        }
        for (ch in text) {
            when {
                ch.isAsciiWord() -> ascii.append(ch.lowercaseChar())
                ch.isCjkChar() -> {
                    flushAscii()
                    out += ch.toString()
                }
                else -> flushAscii()
            }
        }
        flushAscii()
        return out
    }

    fun tokenizeJoined(vararg parts: String?): String =
        parts.asSequence()
            .filterNotNull()
            .flatMap { tokenize(it).asSequence() }
            .joinToString(" ")

    /** 把用户输入的检索词转成安全的 FTS4 MATCH 表达式；无有效词则返回 null。 */
    fun buildMatchQuery(rawQuery: String): String? {
        val groups = rawQuery.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (groups.isEmpty()) return null
        val clauses = ArrayList<String>(groups.size)
        for (g in groups) {
            val tokens = tokenize(g)
            if (tokens.isEmpty()) continue
            if (tokens.size == 1) {
                val t = tokens[0]
                clauses += if (t[0].isAsciiWord() && !isReservedWord(t)) {
                    "$t*"
                } else {
                    "\"$t\""
                }
            } else {
                clauses += tokens.joinToString(" ", prefix = "\"", postfix = "\"")
            }
        }
        return if (clauses.isEmpty()) null else clauses.joinToString(" ")
    }

    private fun Char.isAsciiWord(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_'

    private fun Char.isCjkChar(): Boolean {
        val code = this.code
        return code in 0x4E00..0x9FFF ||
            code in 0x3400..0x4DBF ||
            code in 0xF900..0xFAFF ||
            code in 0x3040..0x30FF ||
            code in 0xAC00..0xD7AF
    }

    private fun isReservedWord(token: String): Boolean {
        val upper = token.uppercase()
        return upper == "AND" || upper == "OR" || upper == "NOT" || upper == "NEAR"
    }
}
