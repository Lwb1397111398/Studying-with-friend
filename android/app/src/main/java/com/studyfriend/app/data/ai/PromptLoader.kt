package com.studyfriend.app.data.ai

import android.content.Context
import com.studyfriend.app.data.db.DbValues

/** assets/prompts 下 prompt 文本加载（单文件 <8KB，支持按学科模板路由并进程内缓存） */
object PromptLoader {

    private val cache = mutableMapOf<String, String>()

    fun load(
        context: Context,
        name: String,
        subject: String = DbValues.SUBJECT_LAW,
    ): String = synchronized(cache) {
        val suffix = when (subject.uppercase()) {
            DbValues.SUBJECT_HUMANITIES -> "_humanities"
            DbValues.SUBJECT_STEM -> "_stem"
            else -> ""
        }
        val key = if (suffix.isEmpty()) name else "$name$suffix"
        cache.getOrPut(key) {
            val candidate = if (suffix.isEmpty()) "prompts/$name.txt" else "prompts/$name$suffix.txt"
            try {
                context.assets.open(candidate).bufferedReader().use { it.readText() }
            } catch (_: Exception) {
                context.assets.open("prompts/$name.txt").bufferedReader().use { it.readText() }
            }
        }
    }
}
