package com.studyfriend.app.ui.nav

import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.studyfriend.app.ui.theme.LocalWindowWidthSizeClass
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.importer.SharedImportPayload
import com.studyfriend.app.ui.screens.AiLogScreen
import com.studyfriend.app.ui.screens.AiLogViewModel
import com.studyfriend.app.ui.screens.BookOverviewScreen
import com.studyfriend.app.ui.screens.ChapterAssetsScreen
import com.studyfriend.app.ui.screens.ChapterListScreen
import com.studyfriend.app.ui.screens.ImportScreen
import com.studyfriend.app.ui.screens.ImportViewModel
import com.studyfriend.app.ui.screens.ModelsScreen
import com.studyfriend.app.ui.screens.ModelsViewModel
import com.studyfriend.app.ui.screens.ReadScreen
import com.studyfriend.app.ui.screens.ReviewScreen
import com.studyfriend.app.ui.screens.SearchScreen
import com.studyfriend.app.ui.screens.SettingsScreen
import com.studyfriend.app.ui.screens.SettingsViewModel
import com.studyfriend.app.ui.screens.ShelfScreen
import com.studyfriend.app.ui.screens.TocConfirmScreen
import com.studyfriend.app.ui.screens.UpdateDialog
import com.studyfriend.app.ui.screens.UpdateViewModel

object Routes {
    const val SHELF = "shelf"
    const val REVIEW = "review"
    const val SETTINGS = "settings"
    // 模型页（设置页入口的二级页）：全部 AI 模型配置收拢于此
    const val MODELS = "models"
    const val IMPORT = "import"
    const val TOC = "toc"
    // AI 运行日志（一级 tab，2026-12-12 从设置页二级页升上来）：实时看每次 AI 调用的
    // 思考、流式正文、首字速度，并就地调「请求节奏」（最大并发 / 讲解批大小）
    const val AILOG = "ailog"
    const val BOOK = "book/{bookId}"
    // highlight 为可选参数（P5 章节树）：节行点击带节标题，ReadScreen 滚动定位到该段
    // paraId 为可选参数（功能补齐轮全书搜索）：点搜索结果直接滚到命中段，优先级高于 highlight
    // fresh 为可选参数（第九波切章落章头）：true=箭头/章尾卡/抽屉跳章，落章头不恢复旧位置
    const val READ = "read/{chapterId}?highlight={highlight}&paraId={paraId}&fresh={fresh}"
    // tab 为可选参数（2026-11-29 一章到底轮）：阅读页「导图」chip 直达总结包导图 Tab
    const val SUMMARY = "summary/{chapterId}?tab={tab}"
    const val OVERVIEW = "overview/{bookId}"
    // v7 全书搜索页：bookId > 0 限定单书，<= 0 全库跨书检索；支持 tab(0=全要素,1=法条/案例,2=同词对照) 与初始 query
    const val SEARCH = "search/{bookId}?tab={tab}&q={q}"

    fun book(bookId: Long) = "book/$bookId"
    fun read(chapterId: Long, highlight: String? = null, paraId: Long = -1L, fresh: Boolean = false): String {
        val params = buildList {
            if (!highlight.isNullOrBlank()) add("highlight=${android.net.Uri.encode(highlight)}")
            if (paraId >= 0) add("paraId=$paraId")
            if (fresh) add("fresh=true")
        }
        return if (params.isEmpty()) "read/$chapterId" else "read/$chapterId?${params.joinToString("&")}"
    }
    fun summary(chapterId: Long, tab: String? = null) =
        if (tab == null) "summary/$chapterId" else "summary/$chapterId?tab=$tab"
    fun overview(bookId: Long) = "overview/$bookId"
    fun search(bookId: Long, tab: Int = 0, query: String? = null): String {
        val params = buildList {
            if (tab != 0) add("tab=$tab")
            if (!query.isNullOrBlank()) add("q=${android.net.Uri.encode(query)}")
        }
        return if (params.isEmpty()) "search/$bookId" else "search/$bookId?${params.joinToString("&")}"
    }
}

private data class TabItem(val route: String, val label: String, val icon: ImageVector)

/**
 * 「AI」tab 图标（2026-12-12）：core 图标集里没有 AI/日志类图标，为这一个图标引整套
 * material-icons-extended 不值得——手画一条脉搏波形，语义就是「AI 在运转」。
 * 颜色由 Icon 统一 tint，这里给黑色占位。
 */
private val AiPulseIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "AiPulse",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(3f, 12.5f)
            lineTo(7.5f, 12.5f)
            lineTo(10f, 6.5f)
            lineTo(14f, 18f)
            lineTo(16.5f, 12.5f)
            lineTo(21f, 12.5f)
        }
    }.build()
}

// 一级 tab（2026-12-12）：AI 运行日志从设置页二级页升为一级页——它是「随时瞄一眼」
// 的看板，不该藏在设置里；宽屏进左侧 NavigationRail，窄屏进底部栏，同一份内容
private val tabs = listOf(
    TabItem(Routes.SHELF, "书架", Icons.Filled.Home),
    TabItem(Routes.REVIEW, "复习", Icons.Filled.Refresh),
    TabItem(Routes.AILOG, "AI", AiPulseIcon),
    TabItem(Routes.SETTINGS, "设置", Icons.Filled.Settings),
)

@Composable
fun AppNav(
    pendingSharedImport: SharedImportPayload? = null,
    onConsumeSharedImport: () -> Unit = {},
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route

    // Activity 级共享：Import 与 TocConfirm 两屏用同一份解析状态
    val importVm: ImportViewModel = viewModel()

    LaunchedEffect(pendingSharedImport) {
        val payload = pendingSharedImport ?: return@LaunchedEffect
        onConsumeSharedImport()
        importVm.reset()
        payload.titleHint?.takeIf { it.isNotBlank() }?.let { importVm.bookTitle = it }
        when {
            payload.uri != null -> importVm.loadFile(payload.uri)
            !payload.text.isNullOrBlank() -> importVm.loadPasted(payload.text)
        }
        navController.navigate(Routes.IMPORT) {
            launchSingleTop = true
        }
    }

    // 批B：屏幕常亮从 ImportScreen 上移到应用级——OCR 期间用户可离开导入页让识别
    // 继续跑（App 在前台任意页面都算），黑屏进程被冻结就会中断；busy 结束自动解除
    val keepOnView = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(importVm.busy) {
        if (importVm.busy) keepOnView.keepScreenOn = true
        onDispose { keepOnView.keepScreenOn = false }
    }
    // 应用自更新（M7）：Activity 级单例，弹窗挂全局任何页面都能弹；进 App 静默检查一次
    val updateVm: UpdateViewModel = viewModel()
    LaunchedEffect(Unit) { updateVm.autoCheckIfNeeded() }

    val isRootTab = currentRoute in tabs.map { it.route }
    val isExpanded = LocalWindowWidthSizeClass.current.isExpanded
    val showRail = isRootTab && isExpanded
    val showBottomBar = isRootTab && !isExpanded
    val navigateTab: (String) -> Unit = { route ->
        navController.navigate(route) {
            popUpTo(navController.graph.startDestinationId) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    Scaffold(
        contentWindowInsets = when {
            showBottomBar -> ScaffoldDefaults.contentWindowInsets
            // 宽屏下左侧 NavigationRail 自带系统栏避让，主内容区只保留纵向与右侧 insets，防重复加宽
            showRail -> ScaffoldDefaults.contentWindowInsets.only(WindowInsetsSides.Vertical + WindowInsetsSides.End)
            else -> WindowInsets(0, 0, 0, 0)
        },
        bottomBar = {
            // 导入/确认目录是子流程，不显示底部导航；宽屏下切至左侧 NavigationRail
            if (showBottomBar) {
                NavigationBar(
                    modifier = Modifier.testTag("app_bottom_bar"),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    tonalElevation = 0.dp,
                ) {
                    tabs.forEach { tab ->
                        NavigationBarItem(
                            selected = currentRoute == tab.route,
                            onClick = { navigateTab(tab.route) },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label) },
                        )
                    }
                }
            }
        },
    ) { padding ->
        UpdateDialog(vm = updateVm)
        // 固定双子节点 Row：Slot 0 仅在宽屏一级 Tab 展开 NavigationRail，Slot 1 始终承托 NavHost，防断点切换重建导航栈
        Row(Modifier.fillMaxSize()) {
            Box {
                if (showRail) {
                    Row(Modifier.fillMaxHeight()) {
                        NavigationRail(
                            modifier = Modifier.testTag("app_nav_rail"),
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ) {
                            Spacer(Modifier.height(12.dp))
                            tabs.forEach { tab ->
                                NavigationRailItem(
                                    selected = currentRoute == tab.route,
                                    onClick = { navigateTab(tab.route) },
                                    icon = { Icon(tab.icon, contentDescription = tab.label) },
                                    label = { Text(tab.label) },
                                )
                            }
                        }
                        VerticalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxHeight()) {
                NavHost(
                    navController = navController,
                    startDestination = Routes.SHELF,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .consumeWindowInsets(padding),
                    enterTransition = { fadeIn(tween(200)) },
                    exitTransition = { fadeOut(tween(180)) },
                    popEnterTransition = { fadeIn(tween(200)) },
                    popExitTransition = { fadeOut(tween(180)) },
                ) {
            composable(Routes.SHELF) {
                ShelfScreen(
                    onImport = {
                        // 上次流程可能中途返回残留状态，重新进入一律从零开始
                        importVm.reset()
                        navController.navigate(Routes.IMPORT)
                    },
                    // 体验优化轮：点书直达上次阅读位置——有阅读记忆（解析完成+lastReadChapterId）
                    // 直接进阅读页（进页后位置记忆恢复到段）；没读过的书进章目录页挑选
                    onOpenBook = { book ->
                        val cid = book.lastReadChapterId
                        if (book.status == DbValues.BOOK_READY && cid != null) {
                            navController.navigate(Routes.read(cid))
                        } else {
                            navController.navigate(Routes.book(book.id))
                        }
                    },
                    // 长按菜单「查看章节目录」：全书搜索/总览的入口还在章目录页
                    onOpenChapters = { bookId -> navController.navigate(Routes.book(bookId)) },
                    onContinueRead = { chapterId -> navController.navigate(Routes.read(chapterId)) },
                    onOpenGlobalSearch = { navController.navigate(Routes.search(-1L)) },
                )
            }
            composable(Routes.REVIEW) {
                ReviewScreen(
                    // 空态续读卡（第八波）：与书架「继续读」同款直达——Routes.read 进页后位置记忆恢复到段
                    onContinueRead = { chapterId -> navController.navigate(Routes.read(chapterId)) },
                    onOpenPara = { cid, pid -> navController.navigate(Routes.read(cid, paraId = pid)) },
                    onCompareTerm = { term -> navController.navigate(Routes.search(-1L, tab = 2, query = term)) },
                )
            }
            composable(Routes.SETTINGS) {
                val settingsVm: SettingsViewModel = viewModel()
                SettingsScreen(
                    vm = settingsVm,
                    updateVm = updateVm,
                    onOpenModels = { navController.navigate(Routes.MODELS) },
                )
            }
            composable(Routes.MODELS) {
                val modelsVm: ModelsViewModel = viewModel()
                ModelsScreen(vm = modelsVm, onBack = { navController.popBackStack() })
            }
            composable(Routes.AILOG) {
                val aiLogVm: AiLogViewModel = viewModel()
                AiLogScreen(vm = aiLogVm)
            }
            composable(Routes.IMPORT) {
                ImportScreen(vm = importVm, onNext = { navController.navigate(Routes.TOC) })
            }
            composable(Routes.TOC) {
                TocConfirmScreen(
                    vm = importVm,
                    onDone = {
                        android.util.Log.i("P5Nav", "④ onDone → popBackStack 回书架")
                        navController.popBackStack(Routes.SHELF, inclusive = false)
                    },
                )
            }
            composable(
                Routes.BOOK,
                arguments = listOf(navArgument("bookId") { type = NavType.LongType }),
            ) { entry ->
                val bookId = entry.arguments?.getLong("bookId") ?: 0L
                ChapterListScreen(
                    bookId = bookId,
                    onBack = { navController.popBackStack() },
                    // P5 章节树：节行点击带节标题（highlight），跳父章并滚动定位
                    onOpenChapter = { chapterId, highlight ->
                        navController.navigate(Routes.read(chapterId, highlight))
                    },
                    onOpenOverview = { navController.navigate(Routes.overview(bookId)) },
                    onOpenSearch = { navController.navigate(Routes.search(bookId)) },
                )
            }
            composable(
                Routes.READ,
                arguments = listOf(
                    navArgument("chapterId") { type = NavType.LongType },
                    navArgument("highlight") {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                    navArgument("paraId") {
                        type = NavType.LongType
                        defaultValue = -1L
                    },
                    // 第九波切章落章头：箭头/章尾卡/抽屉跳章（paraId=-1 口径）落章头不恢复旧位置
                    navArgument("fresh") {
                        type = NavType.BoolType
                        defaultValue = false
                    },
                ),
            ) { entry ->
                val chapterId = entry.arguments?.getLong("chapterId") ?: 0L
                val highlight = entry.arguments?.getString("highlight")
                val paraId = entry.arguments?.getLong("paraId") ?: -1L
                val freshOpen = entry.arguments?.getBoolean("fresh") ?: false
                ReadScreen(
                    chapterId = chapterId,
                    highlight = highlight,
                    scrollParaId = paraId,
                    freshOpen = freshOpen,
                    onBack = { navController.popBackStack() },
                    // 这三个页面上的入口全是「没配 API Key 时去填」：Key 在模型页（二级页），直接送到那里
                    onOpenSettings = { navController.navigate(Routes.MODELS) },
                    onOpenSummary = { navController.navigate(Routes.summary(chapterId)) },
                    // 一章到底轮（2026-11-29）：导图 chip 直达总结包导图页签
                    onOpenSummaryMindmap = { navController.navigate(Routes.summary(chapterId, tab = "mindmap")) },
                    onOpenChapter = { target, pid ->
                        // paraId=-1 = 箭头/章尾卡/抽屉跳章：fresh 落章头；带段锚（书签/批注）照旧定位；弹出旧阅读页避免栈堆积
                        navController.navigate(Routes.read(target, paraId = pid, fresh = pid < 0)) {
                            popUpTo(Routes.READ) { inclusive = true }
                        }
                    },
                    onOpenSearch = { bid -> navController.navigate(Routes.search(bid)) },
                    onOpenBookDetail = { bid -> navController.navigate(Routes.book(bid)) },
                )
            }
            composable(
                Routes.SEARCH,
                arguments = listOf(
                    navArgument("bookId") { type = NavType.LongType },
                    navArgument("tab") {
                        type = NavType.IntType
                        defaultValue = 0
                    },
                    navArgument("q") {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                ),
            ) { entry ->
                val bookId = entry.arguments?.getLong("bookId") ?: 0L
                val initialTab = entry.arguments?.getInt("tab") ?: 0
                val initialQuery = entry.arguments?.getString("q") ?: ""
                SearchScreen(
                    bookId = bookId,
                    initialTab = initialTab,
                    initialQuery = initialQuery,
                    onBack = { navController.popBackStack() },
                    onOpenHit = { chapterId, paraId ->
                        navController.navigate(Routes.read(chapterId, paraId = paraId))
                    },
                    onOpenSummary = { chapterId ->
                        navController.navigate(Routes.summary(chapterId))
                    },
                )
            }
            composable(
                Routes.SUMMARY,
                arguments = listOf(
                    navArgument("chapterId") { type = NavType.LongType },
                    navArgument("tab") {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                ),
            ) { entry ->
                val chapterId = entry.arguments?.getLong("chapterId") ?: 0L
                ChapterAssetsScreen(
                    chapterId = chapterId,
                    initialTabId = entry.arguments?.getString("tab"),
                    onBack = { navController.popBackStack() },
                    // 这三个页面上的入口全是「没配 API Key 时去填」：Key 在模型页（二级页），直接送到那里
                    onOpenSettings = { navController.navigate(Routes.MODELS) },
                    onOpenChapter = { cid -> navController.navigate(Routes.read(cid)) },
                    // P1-③ 引用溯源：总结/串联胶囊跳阅读页指定段（ReadScreen scrollParaId 消费）
                    onOpenPara = { cid, pid -> navController.navigate(Routes.read(cid, paraId = pid)) },
                )
            }
            composable(
                Routes.OVERVIEW,
                arguments = listOf(navArgument("bookId") { type = NavType.LongType }),
            ) { entry ->
                val bookId = entry.arguments?.getLong("bookId") ?: 0L
                BookOverviewScreen(
                    bookId = bookId,
                    onBack = { navController.popBackStack() },
                    // 这三个页面上的入口全是「没配 API Key 时去填」：Key 在模型页（二级页），直接送到那里
                    onOpenSettings = { navController.navigate(Routes.MODELS) },
                    onOpenChapter = { chapterId -> navController.navigate(Routes.read(chapterId)) },
                )
            }
                }
            }
        }
    }
}
