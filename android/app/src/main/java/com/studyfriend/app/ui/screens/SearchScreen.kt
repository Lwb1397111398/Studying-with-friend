package com.studyfriend.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.SearchFtsHit
import com.studyfriend.app.data.db.escapeLikePattern
import com.studyfriend.app.data.study.LegalIndex
import com.studyfriend.app.data.study.SearchFtsIndexer
import com.studyfriend.app.data.study.TermComparison
import com.studyfriend.app.ui.components.SegmentedTabs
import com.studyfriend.app.ui.theme.AdaptiveDimens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 单次检索最大返回条数 */
private const val SEARCH_LIMIT = 200

/** 命中片段前后各取的字符数 */
private const val SNIPPET_PAD = 24

private data class LegalEntryUi(
    val bookTitle: String,
    val entry: LegalIndex.Entry,
)

/**
 * 全要素跨书/全书检索页（第 3 期升级）：
 * - bookId > 0：本书模式；bookId <= 0：全库跨书模式；
 * - Tab 0：全要素 FTS4 搜索（正文/讲解/批注/存疑/总结/术语/问答/自测题，单字自动回落 LIKE）；
 * - Tab 1：法条与判例自动索引；
 * - Tab 2：跨书同词对照（术语在不同教材中的释义对比）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(
    bookId: Long,
    onBack: () -> Unit,
    onOpenHit: (chapterId: Long, paraId: Long) -> Unit,
    initialTab: Int = 0,
    initialQuery: String = "",
    onOpenSummary: (chapterId: Long) -> Unit = { ch -> onOpenHit(ch, -1L) },
) {
    val app = LocalContext.current.applicationContext as StudyApp
    val scope = rememberCoroutineScope()
    val isGlobal = bookId <= 0L

    var tab by rememberSaveable { mutableIntStateOf(initialTab.coerceIn(0, 2)) }
    var query by rememberSaveable { mutableStateOf(initialQuery) }

    var hits by remember { mutableStateOf<List<SearchFtsHit>?>(null) }
    var searching by remember { mutableStateOf(false) }

    var legalEntries by remember { mutableStateOf<List<LegalEntryUi>?>(null) }
    var expandedLegalKey by remember { mutableStateOf<String?>(null) }

    var termMatches by remember { mutableStateOf<List<TermComparison.Match>?>(null) }
    var searchingTerms by remember { mutableStateOf(false) }

    // Tab 0：全要素 FTS4（防抖 280ms）
    LaunchedEffect(tab, query, bookId) {
        if (tab != 0) return@LaunchedEffect
        val q = query.trim()
        if (q.isEmpty()) {
            hits = null
            searching = false
            return@LaunchedEffect
        }
        delay(280)
        searching = true
        val result = withContext(Dispatchers.IO) {
            val fts = SearchFtsIndexer.search(
                db = app.database,
                rawQuery = q,
                bookId = bookId.takeIf { it > 0L },
                ensureIndexed = true,
                limit = SEARCH_LIMIT,
            )
            if (fts.isNotEmpty() || bookId <= 0L || q.length > 1) {
                fts
            } else {
                // 单字查段落保底（FTS bi-gram 对 1 字查询无索引词元时平滑回退）
                app.database.paragraphDao().searchInBook(bookId, escapeLikePattern(q), SEARCH_LIMIT)
                    .map { sh ->
                        SearchFtsHit(
                            bookId = bookId,
                            chapterId = sh.chapterId,
                            paraIdx = 0,
                            elemType = SearchFtsIndexer.ELEM_PARA,
                            targetId = sh.paraId,
                            bookTitle = "",
                            title = sh.chapterTitle,
                            snippet = sh.text,
                        )
                    }
            }
        }
        if (q == query.trim() && tab == 0) hits = result
        searching = false
    }

    // Tab 1：法条 / 判例索引（切入即建）
    LaunchedEffect(tab, bookId) {
        if (tab != 1 || legalEntries != null) return@LaunchedEffect
        legalEntries = withContext(Dispatchers.IO) {
            val books = if (bookId > 0L) {
                listOfNotNull(app.database.bookDao().get(bookId))
            } else {
                app.database.backupDao().allBooks().filter { it.status == DbValues.BOOK_READY }
            }
            books.flatMap { b ->
                LegalIndex.extractForBook(app.database, b.id).map { LegalEntryUi(b.title, it) }
            }
        }
    }

    // Tab 2：跨书同词对照（防抖 240ms）
    LaunchedEffect(tab, query) {
        if (tab != 2) return@LaunchedEffect
        val q = query.trim()
        if (q.isEmpty()) {
            termMatches = null
            searchingTerms = false
            return@LaunchedEffect
        }
        delay(240)
        searchingTerms = true
        val list = withContext(Dispatchers.IO) {
            TermComparison.compareAcrossBooks(app.database, q)
        }
        if (q == query.trim() && tab == 2) termMatches = list
        searchingTerms = false
    }

    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        TopAppBar(
            title = { Text(if (isGlobal) "跨书检索" else "全书检索") },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                }
            },
        )
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier
                    .widthIn(max = AdaptiveDimens.MaxContentWidth)
                    .fillMaxSize(),
            ) {
                SegmentedTabs(
                    titles = listOf(if (isGlobal) "全要素搜索" else "全书搜索", "法条/案例", "同词对照"),
                    selectedIndex = tab,
                    onSelect = { tab = it },
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    placeholder = {
                        Text(
                            when (tab) {
                                1 -> "筛选法条号或案号（如 民法典 第311条）…"
                                2 -> "输入术语查跨书对照（如 善意取得）…"
                                else -> "搜正文、讲解、批注、存疑、总结、术语…"
                            },
                        )
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(24.dp),
                )

                when (tab) {
                    0 -> {
                        val list = hits
                        when {
                            searching -> Text(
                                "搜索中…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            )
                            list == null -> EmptyState(
                                title = if (isGlobal) "输入关键词检索全库" else "输入关键词检索全书",
                                subtitle = "支持原文、AI 讲解、批注、存疑、总结、术语与错题题干（两个字以上直达全文索引）",
                                icon = Icons.Filled.Search,
                            )
                            list.isEmpty() -> EmptyState(
                                title = "没有找到",
                                subtitle = "换个关键词试试",
                                icon = Icons.Filled.Search,
                            )
                            else -> {
                                Text(
                                    if (list.size >= SEARCH_LIMIT) "命中较多，只显示前 $SEARCH_LIMIT 处" else "共 ${list.size} 处",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                                )
                                LazyColumn(Modifier.fillMaxSize()) {
                                    items(list, key = { "${it.elemType}_${it.chapterId}_${it.targetId}_${it.paraIdx}" }) { hit ->
                                        Column(
                                            Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    if (hit.elemType == SearchFtsIndexer.ELEM_SUMMARY || hit.elemType == SearchFtsIndexer.ELEM_QUESTION) {
                                                        onOpenSummary(hit.chapterId)
                                                    } else if (hit.elemType == SearchFtsIndexer.ELEM_PARA && hit.targetId > 0L) {
                                                        onOpenHit(hit.chapterId, hit.targetId)
                                                    } else {
                                                        scope.launch {
                                                            val pid = withContext(Dispatchers.IO) {
                                                                app.database.paragraphDao().byChapterAndIdx(hit.chapterId, hit.paraIdx)?.id ?: -1L
                                                            }
                                                            onOpenHit(hit.chapterId, pid)
                                                        }
                                                    }
                                                }
                                                .padding(horizontal = 16.dp, vertical = 10.dp),
                                        ) {
                                            Row(
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    SearchFtsIndexer.labelOf(hit.elemType),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier
                                                        .background(
                                                            MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                                                            RoundedCornerShape(6.dp),
                                                        )
                                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                                )
                                                val loc = if (isGlobal && hit.bookTitle.isNotBlank()) {
                                                    "《${hit.bookTitle}》· ${hit.title}"
                                                } else {
                                                    hit.title
                                                }
                                                Text(
                                                    loc,
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            Spacer(Modifier.height(4.dp))
                                            Text(
                                                snippet(
                                                    hit.snippet,
                                                    query.trim(),
                                                    MaterialTheme.colorScheme.primaryContainer,
                                                ),
                                                style = MaterialTheme.typography.bodyMedium,
                                                maxLines = 3,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        HorizontalDivider()
                                    }
                                    item { Spacer(Modifier.height(24.dp)) }
                                }
                            }
                        }
                    }

                    1 -> {
                        val all = legalEntries
                        val q = query.trim().lowercase()
                        val filtered = all?.filter { ui ->
                            q.isEmpty() || ui.entry.citation.lowercase().contains(q) ||
                                ui.bookTitle.lowercase().contains(q) ||
                                ui.entry.hits.any { it.chapterTitle.lowercase().contains(q) }
                        }
                        when {
                            filtered == null -> Box(
                                Modifier.fillMaxWidth().padding(vertical = 40.dp),
                                contentAlignment = Alignment.Center,
                            ) { CircularProgressIndicator() }
                            filtered.isEmpty() -> EmptyState(
                                title = "未识别到法条或判例",
                                subtitle = if (q.isNotBlank()) "换个条号或关键词试试" else "正文含《…法》第N条或法院案号时会自动归类索引",
                                icon = Icons.Filled.Search,
                            )
                            else -> {
                                LazyColumn(Modifier.fillMaxSize()) {
                                    items(filtered, key = { "${it.bookTitle}_${it.entry.kind.name}_${it.entry.citation}" }) { ui ->
                                        val k = "${ui.bookTitle}_${ui.entry.citation}"
                                        val expanded = expandedLegalKey == k
                                        Column(
                                            Modifier
                                                .fillMaxWidth()
                                                .clickable { expandedLegalKey = if (expanded) null else k }
                                                .padding(horizontal = 16.dp, vertical = 10.dp),
                                        ) {
                                            Row(
                                                Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Row(
                                                    Modifier.weight(1f),
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    Text(
                                                        ui.entry.kind.label,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.secondary,
                                                        modifier = Modifier
                                                            .background(
                                                                MaterialTheme.colorScheme.secondary.copy(alpha = 0.12f),
                                                                RoundedCornerShape(6.dp),
                                                            )
                                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                                    )
                                                    Text(
                                                        ui.entry.citation,
                                                        style = MaterialTheme.typography.bodyLarge,
                                                        fontWeight = FontWeight.Medium,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                                Text(
                                                    if (isGlobal) "《${ui.bookTitle}》 · ${ui.entry.hits.size} 处" else "${ui.entry.hits.size} 处",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                            if (expanded) {
                                                Spacer(Modifier.height(6.dp))
                                                ui.entry.hits.forEach { hit ->
                                                    Surface(
                                                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                                                        shape = RoundedCornerShape(8.dp),
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .padding(vertical = 3.dp)
                                                            .clickable { onOpenHit(hit.chapterId, hit.paraId) },
                                                    ) {
                                                        Column(Modifier.padding(10.dp)) {
                                                            Text(
                                                                hit.chapterTitle,
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = MaterialTheme.colorScheme.primary,
                                                            )
                                                            Text(
                                                                hit.snippet,
                                                                style = MaterialTheme.typography.bodySmall,
                                                                maxLines = 2,
                                                                overflow = TextOverflow.Ellipsis,
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        HorizontalDivider()
                                    }
                                    item { Spacer(Modifier.height(24.dp)) }
                                }
                            }
                        }
                    }

                    else -> {
                        val list = termMatches
                        when {
                            searchingTerms -> Text(
                                "对照查询中…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            )
                            list == null -> EmptyState(
                                title = "输入专业术语进行跨书对照",
                                subtitle = "汇集不同教材、不同章节对同一概念的大白话释义（需先对章节做过粗读或总结）",
                                icon = Icons.Filled.Search,
                            )
                            list.isEmpty() -> EmptyState(
                                title = "没有找到匹配术语",
                                subtitle = "换个关键词试试，或先对对应教材运行粗读生成术语卡",
                                icon = Icons.Filled.Search,
                            )
                            else -> {
                                Text(
                                    "共找到 ${list.size} 条不同章节释义（点击跳转原文）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                                )
                                LazyColumn(Modifier.fillMaxSize()) {
                                    items(list, key = { "${it.bookId}_${it.chapterId}_${it.term}" }) { m ->
                                        Column(
                                            Modifier
                                                .fillMaxWidth()
                                                .clickable { onOpenHit(m.chapterId, -1L) }
                                                .padding(horizontal = 16.dp, vertical = 10.dp),
                                        ) {
                                            Row(
                                                Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    "《${m.bookTitle}》· ${m.chapterTitle}",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.weight(1f),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                if (m.exactMatch) {
                                                    Text(
                                                        "精确一致",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.secondary,
                                                    )
                                                }
                                            }
                                            Spacer(Modifier.height(4.dp))
                                            Text(
                                                m.term,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                            Text(
                                                m.plain,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        HorizontalDivider()
                                    }
                                    item { Spacer(Modifier.height(24.dp)) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 命中片段：第一个命中位置前后各 [SNIPPET_PAD] 字，范围内所有命中词染色（LIKE 口径 ASCII 不分大小写） */
internal fun snippet(text: String, q: String, highlightColor: Color) = buildAnnotatedString {
    if (q.isEmpty()) {
        append(text.take(SNIPPET_PAD * 2))
        return@buildAnnotatedString
    }
    val first = text.indexOf(q, ignoreCase = true)
    if (first < 0) {
        // LIKE 转义通配符的极端情形下定位失败：退化为段首
        append(text.take(SNIPPET_PAD * 2))
        return@buildAnnotatedString
    }
    val start = (first - SNIPPET_PAD).coerceAtLeast(0)
    val end = (first + q.length + SNIPPET_PAD).coerceAtMost(text.length)
    val prefixLen = if (start > 0) 1 else 0 // 前置省略号占位
    if (start > 0) append('…')
    append(text.substring(start, end))
    if (end < text.length) append('…')
    // 片段内全部命中词染色（偏移按片段起点+省略号平移）
    val hl = SpanStyle(background = highlightColor)
    var from = start
    while (true) {
        val at = text.indexOf(q, from, ignoreCase = true)
        if (at < 0 || at + q.length > end) break
        addStyle(hl, at - start + prefixLen, at + q.length - start + prefixLen)
        from = at + q.length
    }
}
