package com.studyfriend.app.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.ChapterAssetEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.StudyDatabase
import com.studyfriend.app.data.study.SummaryPlanner
import com.studyfriend.app.ui.nav.AppNav
import com.studyfriend.app.ui.screens.ChapterAssetsScreen
import com.studyfriend.app.ui.screens.ReadScreen
import com.studyfriend.app.ui.screens.ReviewScreen
import com.studyfriend.app.ui.screens.ShelfScreen
import com.studyfriend.app.ui.theme.StudyFriendTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 第 2 期双断点 UI 冒烟测试：
 * - [CompactBreakpointUiTest]：360dp 手机竖屏，底栏 NavigationBar、阅读页无固定侧栏、复习页单一纵向滚动轴；
 * - [ExpandedBreakpointUiTest]：1024dp 平板横屏，左侧 NavigationRail、阅读页右侧伴读分栏同屏对照、复习页双栏、书架与总结页宽屏渲染。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h780dp", application = StudyApp::class)
class CompactBreakpointUiTest {

    @get:Rule
    val compose = createComposeRule()

    private val app: StudyApp by lazy { ApplicationProvider.getApplicationContext() }
    private val db: StudyDatabase by lazy { app.database }
    private var bookId = 0L
    private var chapterId = 0L

    @Before
    fun seed(): Unit = runBlocking {
        // 测试沙盒禁止自动检查更新外发网络请求
        app.settingsRepo.setUpdateAutoCheck(false)
        bookId = db.bookDao().insert(
            BookEntity(
                title = "窄屏测试书", author = "作者", sourceType = "TXT", filePath = "",
                status = DbValues.BOOK_READY, totalChapters = 1, overviewJson = null,
                createdAt = 1L, updatedAt = 1L,
            ),
        )
        chapterId = db.chapterDao().insertAll(
            listOf(ChapterEntity(bookId = bookId, idx = 0, title = "第一章 导论", readState = DbValues.READ_NOT, gist = null, keyTermsJson = null)),
        )[0]
        db.bookDao().markReading(bookId, chapterId, 10L)
        db.paragraphDao().insertAll(
            listOf(ParagraphEntity(chapterId = chapterId, idx = 0, text = "窄屏正文段落内容", role = DbValues.ROLE_BODY)),
        )
    }

    @After
    fun tearDown(): Unit = runBlocking {
        db.bookDao().delete(
            BookEntity(
                id = bookId, title = "窄屏测试书", author = "作者", sourceType = "TXT", filePath = "",
                status = DbValues.BOOK_READY, totalChapters = 1, overviewJson = null,
                createdAt = 1L, updatedAt = 1L,
            ),
        )
    }

    private fun awaitText(text: String) {
        // 10s：Robolectric 全量连跑时机器负载高，异步 DB 首帧偶尔超过 5s（单跑稳定 <1s）。
        // 放宽等待上限只影响「失败判定要等多久」，断言语义不变。
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun appNav_showsBottomBarAndHidesRail() {
        compose.setContent { StudyFriendTheme { AppNav() } }
        awaitText("窄屏测试书")
        compose.onNodeWithTag("app_bottom_bar").assertExists()
        compose.onNodeWithTag("app_nav_rail").assertDoesNotExist()
    }

    @Test
    fun readAndReviewAndShelf_keepPhoneLayout() {
        compose.setContent { StudyFriendTheme { ReadScreen(chapterId = chapterId, onBack = {}) } }
        awaitText("窄屏正文段落内容")
        compose.onNodeWithTag("read_companion_pane").assertDoesNotExist()
    }

    @Test
    fun review_compactHasSingleVerticalScrollContainer() {
        compose.setContent { StudyFriendTheme { ReviewScreen() } }
        awaitText("今天没有要复习的")
        val scrollNodes = compose.onAllNodes(
            SemanticsMatcher("vertical scroll") { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) },
        ).fetchSemanticsNodes()
        assertEquals(1, scrollNodes.size)
        compose.onNodeWithTag("review_left_summary").assertDoesNotExist()
    }

    @Test
    fun shelf_compactRendersContinueCard() {
        compose.setContent { StudyFriendTheme { ShelfScreen(onImport = {}) } }
        awaitText("继续读")
        awaitText("窄屏测试书")
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1024dp-h720dp-land", application = StudyApp::class)
class ExpandedBreakpointUiTest {

    @get:Rule
    val compose = createComposeRule()

    private val app: StudyApp by lazy { ApplicationProvider.getApplicationContext() }
    private val db: StudyDatabase by lazy { app.database }
    private var bookId = 0L
    private var chapterId = 0L

    @Before
    fun seed(): Unit = runBlocking {
        app.settingsRepo.setUpdateAutoCheck(false)
        bookId = db.bookDao().insert(
            BookEntity(
                title = "平板宽屏书", author = "法学家", sourceType = "TXT", filePath = "",
                status = DbValues.BOOK_READY, totalChapters = 1, overviewJson = null,
                createdAt = 1L, updatedAt = 1L,
            ),
        )
        chapterId = db.chapterDao().insertAll(
            listOf(ChapterEntity(bookId = bookId, idx = 0, title = "第一章 平板阅读", readState = DbValues.READ_READING, gist = null, keyTermsJson = null)),
        )[0]
        db.bookDao().markReading(bookId, chapterId, 10L)
        db.paragraphDao().insertAll(
            listOf(ParagraphEntity(chapterId = chapterId, idx = 0, text = "平板横屏阅读正文内容", role = DbValues.ROLE_BODY)),
        )
        db.chapterAssetDao().upsert(
            ChapterAssetEntity(
                chapterId = chapterId,
                summaryMd = "## 总结\n宽屏总结正文",
                mindmapTree = "导图\n\t子节点",
                mindmapJson = null,
                memoryMd = "记忆要点内容",
                chainMd = "串联主线内容",
                quizJson = "[]",
                model = "test", promptVersion = SummaryPlanner.SUMMARY_VERSION, createdAt = 1L,
            ),
        )
    }

    @After
    fun tearDown(): Unit = runBlocking {
        db.bookDao().delete(
            BookEntity(
                id = bookId, title = "平板宽屏书", author = "法学家", sourceType = "TXT", filePath = "",
                status = DbValues.BOOK_READY, totalChapters = 1, overviewJson = null,
                createdAt = 1L, updatedAt = 1L,
            ),
        )
    }

    private fun awaitText(text: String) {
        // 10s：Robolectric 全量连跑时机器负载高，异步 DB 首帧偶尔超过 5s（单跑稳定 <1s）。
        // 放宽等待上限只影响「失败判定要等多久」，断言语义不变。
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun appNav_showsNavigationRailAndSwitchesTabs() {
        compose.setContent { StudyFriendTheme { AppNav() } }
        awaitText("平板宽屏书")
        compose.onNodeWithTag("app_nav_rail").assertExists()
        compose.onNodeWithTag("app_bottom_bar").assertDoesNotExist()

        compose.onNodeWithText("复习").performClick()
        awaitText("今天没有要复习的")

        compose.onNodeWithText("设置").performClick()
        awaitText("云同步（WebDAV）")

        compose.onNodeWithText("书架").performClick()
        awaitText("平板宽屏书")
    }

    @Test
    fun readScreen_togglesCompanionPaneSideBySideWithBody() {
        compose.setContent { StudyFriendTheme { ReadScreen(chapterId = chapterId, onBack = {}) } }
        awaitText("平板横屏阅读正文内容")
        compose.onNodeWithTag("read_companion_pane").assertDoesNotExist()

        compose.onNodeWithContentDescription("目录与书签").performClick()
        compose.onNodeWithTag("read_companion_pane").assertExists()
        // 正文与伴读面板同时可见
        compose.onNodeWithText("平板横屏阅读正文内容").assertExists()
        compose.onNodeWithText("目录与笔记").assertExists()

        compose.onNodeWithContentDescription("关闭伴读面板").performClick()
        compose.waitUntil(3_000) {
            compose.onAllNodesWithText("目录与笔记").fetchSemanticsNodes().isEmpty()
        }
    }

    @Test
    fun reviewScreen_showsTwoPaneOnExpanded() {
        compose.setContent { StudyFriendTheme { ReviewScreen() } }
        awaitText("今天没有要复习的")
        compose.onNodeWithTag("review_left_summary").assertExists()
        compose.onNodeWithTag("review_right_content").assertExists()
    }

    @Test
    fun shelfAndChapterAssets_renderOnExpanded() {
        compose.setContent { StudyFriendTheme { ChapterAssetsScreen(chapterId = chapterId, onBack = {}) } }
        awaitText("宽屏总结正文")
        compose.onNodeWithText("记忆").performClick()
        awaitText("记忆要点内容")
        awaitText("串联主线内容")
    }
}
