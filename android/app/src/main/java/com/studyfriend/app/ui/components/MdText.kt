package com.studyfriend.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** 轻量 markdown 块：标题 / 无序列表 / 有序列表 / 引用块 / 段落 */
internal sealed class MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock()
    data class Bullet(val text: String) : MdBlock()
    data class Ordered(val num: String, val text: String) : MdBlock()
    data class Quote(val text: String) : MdBlock()
    data class Para(val text: String) : MdBlock()
}

private val headingRegex = Regex("^(#{1,6})\\s+(.+)$")
private val bulletRegex = Regex("^[-*•]\\s+(.+)$")
private val orderedRegex = Regex("^(\\d+\\.)\\s+(.+)$")
private val quoteRegex = Regex("^>\\s*(.+)$")

/** 逐行块解析：#/##/### 标题（更深层级归 3）、无序/有序列表、> 引用块、其余段落；空行跳过 */
internal fun parseMdBlocks(md: String): List<MdBlock> {
    if (md.isBlank()) return emptyList()
    val blocks = mutableListOf<MdBlock>()
    for (raw in md.lines()) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        val h = headingRegex.find(line)
        val b = bulletRegex.find(line)
        val o = orderedRegex.find(line)
        val q = quoteRegex.find(line)
        when {
            h != null -> blocks.add(
                MdBlock.Heading(level = minOf(h.groupValues[1].length, 3), text = h.groupValues[2].trim()),
            )
            b != null -> blocks.add(MdBlock.Bullet(b.groupValues[1].trim()))
            o != null -> blocks.add(MdBlock.Ordered(o.groupValues[1], o.groupValues[2].trim()))
            q != null -> blocks.add(MdBlock.Quote(q.groupValues[1].trim()))
            else -> blocks.add(MdBlock.Para(line))
        }
    }
    return blocks
}

private val boldRegex = Regex("\\*\\*(.+?)\\*\\*")
private val italicRegex = Regex("(?<!\\*)\\*([^*\\s](?:[^*]*?[^*\\s])?)\\*(?!\\*)")
private val codeRegex = Regex("`([^`]+)`")

/** 行内记号：**粗体**、*斜体* 与 `代码`，span 用注解 tag "b"/"i"/"code" 标记（测试断言边界） */
internal fun buildInline(text: String): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i <= text.lastIndex) {
        val bold = boldRegex.find(text, i)
        val italic = italicRegex.find(text, i)
        val code = codeRegex.find(text, i)
        val next = listOfNotNull(bold, italic, code).minByOrNull { it.range.first }
        if (next == null) {
            append(text.substring(i))
            break
        }
        append(text.substring(i, next.range.first))
        val (tag, style) = when {
            next === bold -> "b" to SpanStyle(fontWeight = FontWeight.Bold)
            next === code -> "code" to SpanStyle(fontFamily = FontFamily.Monospace)
            else -> "i" to SpanStyle(fontStyle = FontStyle.Italic)
        }
        pushStyle(style)
        pushStringAnnotation(tag, next.groupValues[1])
        append(next.groupValues[1])
        pop()
        pop()
        i = next.range.last + 1
    }
}

/** 总结包 md 渲染（计划 M5 §3.3）：标题分三级加粗、列表、引用竖条、粗体/斜体/行内代码生效；
 *  P1-③ 引用溯源：onParaRef 非空时〔p编号〕渲染成可点胶囊（回调标记编号=段落 idx）。
 *  [selectable] 为 true（默认）时外面套系统选择框：长按可选中复制（2026-12-13）——总结、记忆思路、
 *  串联、随手问回答这些 AI 写的文字经常要摘一段出去，〔p编号〕胶囊照旧可点。流式输出途中传 false：
 *  文字还在一个字一个字变的时候不开放选择。阅读页的讲解卡不走这里，那边的单击与长按另有一套手势。 */
@Composable
fun MdText(
    md: String,
    modifier: Modifier = Modifier,
    onParaRef: ((Int) -> Unit)? = null,
    selectable: Boolean = true,
) {
    val blocks = remember(md) { parseMdBlocks(md) }
    MdTextContainer(selectable = selectable, modifier = modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            blocks.forEach { block ->
                when (block) {
                    is MdBlock.Heading -> RefAwareText(
                        block.text,
                        when (block.level) {
                            1 -> MaterialTheme.typography.titleLarge
                            2 -> MaterialTheme.typography.titleMedium
                            else -> MaterialTheme.typography.titleSmall
                        },
                        onParaRef,
                    )
                    is MdBlock.Bullet -> Row {
                        Text("• ", style = MaterialTheme.typography.bodyLarge)
                        RefAwareText(block.text, MaterialTheme.typography.bodyLarge, onParaRef)
                    }
                    is MdBlock.Ordered -> Row {
                        Text("${block.num} ", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        RefAwareText(block.text, MaterialTheme.typography.bodyLarge, onParaRef)
                    }
                    is MdBlock.Quote -> Row(
                        Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min),
                    ) {
                        Box(
                            Modifier
                                .width(3.dp)
                                .fillMaxHeight()
                                .background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(2.dp)),
                        )
                        Spacer(Modifier.width(10.dp))
                        RefAwareText(
                            block.text,
                            MaterialTheme.typography.bodyMedium,
                            onParaRef,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    is MdBlock.Para -> RefAwareText(
                        block.text,
                        MaterialTheme.typography.bodyLarge,
                        onParaRef,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

/** [selectable] 时套系统选择框（长按选中、拖把手、复制），否则原样输出 */
@Composable
private fun MdTextContainer(selectable: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    if (selectable) {
        SelectionContainer(modifier = modifier, content = content)
    } else {
        Box(modifier) { content() }
    }
}
