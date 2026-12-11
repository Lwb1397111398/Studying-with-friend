package com.studyfriend.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.studyfriend.app.data.db.BookmarkWithChapter
import com.studyfriend.app.data.db.ChapterWithAsset
import com.studyfriend.app.data.db.ParaMemoEntity
import com.studyfriend.app.data.db.ParaMemoWithChapter

/**
 * 目录+书签+批注抽屉（功能补齐轮 + 学习闭环轮）：上半=全书章列表（当前章高亮，点章跳章）；
 * 下半=书签/批注/存疑三 Tab（「把当前位置加书签」按钮只在书签 Tab；批注 Tab=全书笔记列表：
 * 章名+笔记摘+删除，点批注跳段；存疑 Tab=待弄懂清单（第七波）：只存引用不写感想，
 * 攒着课后集中问 AI）。从阅读页顶栏目录按钮呼出。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReadTocSheet(
    chapters: List<ChapterWithAsset>,
    currentChapterId: Long,
    bookmarks: List<BookmarkWithChapter>,
    memos: List<ParaMemoWithChapter>,
    onOpenChapter: (chapterId: Long) -> Unit,
    onAddBookmark: () -> Unit,
    onOpenBookmark: (BookmarkWithChapter) -> Unit,
    onDeleteBookmark: (BookmarkWithChapter) -> Unit,
    onOpenMemo: (ParaMemoWithChapter) -> Unit,
    onDeleteMemo: (ParaMemoWithChapter) -> Unit,
    onDismiss: () -> Unit,
    onOpenSearch: (() -> Unit)? = null,
    onOpenBookDetail: (() -> Unit)? = null,
    onResolveDoubt: (id: Long, resolved: Boolean) -> Unit = { _, _ -> },
    onOpenBatchDoubts: () -> Unit = {},
) {
    // 下半区视图：0=书签，1=批注，2=存疑（第七波待弄懂清单）
    var memoTab by rememberSaveable { mutableStateOf(0) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        ReadTocSheetContent(
            chapters = chapters,
            currentChapterId = currentChapterId,
            bookmarks = bookmarks,
            memos = memos,
            memoTab = memoTab,
            onTabChange = { memoTab = it },
            onOpenChapter = onOpenChapter,
            onAddBookmark = onAddBookmark,
            onOpenBookmark = onOpenBookmark,
            onDeleteBookmark = onDeleteBookmark,
            onOpenMemo = onOpenMemo,
            onDeleteMemo = onDeleteMemo,
            onDismiss = onDismiss,
            onOpenSearch = onOpenSearch,
            onOpenBookDetail = onOpenBookDetail,
            onResolveDoubt = onResolveDoubt,
            onOpenBatchDoubts = onOpenBatchDoubts,
        )
    }
}

/** 抽屉内容（sheet 壳分离）：memoTab 参数化——Compose 测试直渲染本函数即可验证
 *  存疑 Tab 列表（弹层独立 window 的语义树测试点不到 Tab，第七波装机实录） */
@Composable
internal fun ReadTocSheetContent(
    chapters: List<ChapterWithAsset>,
    currentChapterId: Long,
    bookmarks: List<BookmarkWithChapter>,
    memos: List<ParaMemoWithChapter>,
    memoTab: Int,
    onTabChange: (Int) -> Unit,
    onOpenChapter: (chapterId: Long) -> Unit,
    onAddBookmark: () -> Unit,
    onOpenBookmark: (BookmarkWithChapter) -> Unit,
    onDeleteBookmark: (BookmarkWithChapter) -> Unit,
    onOpenMemo: (ParaMemoWithChapter) -> Unit,
    onDeleteMemo: (ParaMemoWithChapter) -> Unit,
    // 显式关闭按钮（第八波）：sheet 壳传入；带缺省空实现——测试直渲染本函数零改动
    onDismiss: () -> Unit = {},
    onOpenSearch: (() -> Unit)? = null,
    onOpenBookDetail: (() -> Unit)? = null,
    isSidePanel: Boolean = false,
    onResolveDoubt: (id: Long, resolved: Boolean) -> Unit = { _, _ -> },
    onOpenBatchDoubts: () -> Unit = {},
) {
    val noteMemos = memos.filter { it.memo.kind != ParaMemoEntity.KIND_DOUBT }
    val doubtMemos = memos.filter { it.memo.kind == ParaMemoEntity.KIND_DOUBT }
        .sortedWith(compareBy<ParaMemoWithChapter> { it.memo.resolved }.thenByDescending { it.memo.createdAt })
    val unresolvedDoubts = doubtMemos.count { !it.memo.resolved }
    Column(
        if (isSidePanel) Modifier.fillMaxSize() else Modifier.fillMaxWidth().navigationBarsPadding(),
    ) {
        // —— 目录（占上半，可滚）——
        // 显式关闭按钮（第八波装机实录）：sheet 点 scrim/下拉关闭手势本机实测无效，
        // 抽屉又没有其他出口（BACK 除外），标题行右侧给个可见的 ×；侧栏模式下由外层伴读顶栏统一承接标题与关闭
        if (!isSidePanel) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "目录",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.padding(horizontal = 8.dp).size(36.dp),
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "关闭",
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }
        if (onOpenSearch != null || onOpenBookDetail != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                onOpenSearch?.let { act ->
                    OutlinedButton(
                        onClick = act,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.height(32.dp),
                    ) {
                        Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.size(4.dp))
                        Text("全书搜索", style = MaterialTheme.typography.labelMedium)
                    }
                }
                onOpenBookDetail?.let { act ->
                    OutlinedButton(
                        onClick = act,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.height(32.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.List, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.size(4.dp))
                        Text("章节详情", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .let { if (isSidePanel) it.weight(0.45f) else it.heightIn(max = 320.dp) },
            ) {
                items(chapters, key = { it.id }) { ch ->
                    val current = ch.id == currentChapterId
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenChapter(ch.id) }
                            .background(
                                if (current) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent,
                            )
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // 前置/后置件徽标（第六波）：阅读抽屉里开篇/目录/附录同样弱化一档
                        val kindBadge = ChapterKinds.badgeOf(ch.title)
                        if (kindBadge != null) {
                            Text(
                                kindBadge,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .background(
                                        MaterialTheme.colorScheme.surfaceVariant,
                                        RoundedCornerShape(4.dp),
                                    )
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        } else {
                            Text(
                                "${ch.idx}",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(
                            ch.title,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (kindBadge != null && !current) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                Color.Unspecified
                            },
                            fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            // —— 书签 / 批注 双 Tab ——
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = memoTab == 0,
                    onClick = { onTabChange(0) },
                    label = { Text("书签 ${bookmarks.size}") },
                )
                FilterChip(
                    selected = memoTab == 1,
                    onClick = { onTabChange(1) },
                    label = { Text("批注 ${noteMemos.size}") },
                )
                FilterChip(
                    selected = memoTab == 2,
                    onClick = { onTabChange(2) },
                    label = { Text("存疑 $unresolvedDoubts") },
                )
            }
            if (memoTab == 0) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    OutlinedButton(
                        onClick = onAddBookmark,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Text("加书签")
                    }
                }
                if (bookmarks.isEmpty()) {
                    Text(
                        "还没有书签。读到哪段想回头，就点「加书签」。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .let { if (isSidePanel) it.weight(0.55f) else it.heightIn(max = 220.dp) },
                    ) {
                        items(bookmarks, key = { it.bookmark.id }) { bm ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onOpenBookmark(bm) }
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        bm.chapterTitle,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(
                                        bm.bookmark.preview,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                IconButton(onClick = { onDeleteBookmark(bm) }) {
                                    Icon(
                                        Icons.Filled.Close,
                                        contentDescription = "删除书签",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                // 批注（memoTab==1）与存疑（memoTab==2，第七波待弄懂清单）共用列表骨架
                val tabList = if (memoTab == 2) doubtMemos else noteMemos
                if (memoTab == 2 && unresolvedDoubts > 0) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        OutlinedButton(
                            onClick = onOpenBatchDoubts,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Text("一键集中问 AI ($unresolvedDoubts)")
                        }
                    }
                }
                if (tabList.isEmpty()) {
                    Text(
                        if (memoTab == 2) "还没有存疑。读到没弄懂的句子，长按选中点「记一笔」再勾「存疑」，可写下疑问攒起来集中问搭子。"
                        else "还没有批注。读到有想法的段落，长按选中文字点「记一笔」。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .let { if (isSidePanel) it.weight(0.55f) else it.heightIn(max = 240.dp) },
                    ) {
                        items(tabList, key = { it.memo.id }) { m ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onOpenMemo(m) }
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        if (memoTab == 2 && m.memo.resolved) "${m.chapterTitle} · 已弄懂" else m.chapterTitle,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (memoTab == 2 && m.memo.resolved) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                                    )
                                    val displayLine = if (m.memo.quote.isNotBlank()) {
                                        when {
                                            memoTab == 2 && m.memo.text.isNotBlank() -> "「${m.memo.quote}」\n疑问：${m.memo.text}"
                                            else -> "「${m.memo.quote}」${m.memo.text}"
                                        }
                                    } else {
                                        m.memo.text
                                    }
                                    Text(
                                        displayLine,
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            textDecoration = if (memoTab == 2 && m.memo.resolved) TextDecoration.LineThrough else null,
                                        ),
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (memoTab == 2 && !m.memo.aiAnswer.isNullOrBlank()) {
                                        Text(
                                            "AI 解答：${m.memo.aiAnswer}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.secondary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                if (memoTab == 2) {
                                    IconButton(onClick = { onResolveDoubt(m.memo.id, !m.memo.resolved) }) {
                                        Icon(
                                            if (m.memo.resolved) Icons.Filled.Refresh else Icons.Filled.Check,
                                            contentDescription = if (m.memo.resolved) "恢复待解答" else "标为已弄懂",
                                            tint = if (m.memo.resolved) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.secondary,
                                        )
                                    }
                                }
                                IconButton(onClick = { onDeleteMemo(m) }) {
                                    Icon(
                                        Icons.Filled.Close,
                                        contentDescription = "删除批注",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(if (isSidePanel) 8.dp else 24.dp))
    }
}
