package com.studyfriend.app.ui

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.QuizAttemptEntity
import com.studyfriend.app.data.db.ReviewItemEntity
import com.studyfriend.app.ui.screens.ReviewViewModel
import com.studyfriend.app.ui.screens.sameCalendarDay
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/**
 * 复习页重新进入时的刷新（2026-12-13）：底部 tab 的 ViewModel 不随切页销毁，
 * 以前「今日复习」的时间点是进页那刻固化的，隔天回到这页看到的还是昨天的到期列表。
 * 这里直接驱动 ViewModel：换了一天重进 → 到期列表按新时间点重取；同一天重进 → 不动。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = StudyApp::class)
class ReviewViewModelRefreshTest {

    private val app = ApplicationProvider.getApplicationContext<StudyApp>()
    private val db get() = app.database

    private val zone: ZoneId = ZoneId.systemDefault()
    /** 昨天 20:00：模拟「昨天晚上进过一次复习页」 */
    private val yesterdayEvening = LocalDate.now().minusDays(1).atTime(20, 0).atZone(zone).toInstant().toEpochMilli()
    /** 今天 00:00 整：从这一刻起「今天到期的卡」就该出现 */
    private val todayMidnight = LocalDate.now().atStartOfDay(zone).toInstant().toEpochMilli()

    private var bookId = 0L
    private var chapterId = 0L

    private fun book(id: Long = 0L) = BookEntity(
        id = id, title = "刷新测试书", author = "佚名", sourceType = "TXT", filePath = "/tmp/refresh.txt",
        status = "READY", totalChapters = 1, overviewJson = null, createdAt = 1L, updatedAt = 1L,
    )

    @Before
    fun seed(): Unit = runBlocking {
        bookId = db.bookDao().insert(book())
        chapterId = db.chapterDao().insertAll(
            listOf(
                ChapterEntity(bookId = bookId, idx = 1, title = "刷新章", readState = "READ", gist = null, keyTermsJson = null),
            ),
        )[0]
    }

    @After
    fun tearDown(): Unit = runBlocking {
        // 单例库不 close；删书级联清章节/排期/作答，防污染同 JVM 后续测试
        db.bookDao().delete(book(bookId))
    }

    private suspend fun reviewItem(title: String, dueAt: Long): Long = db.reviewItemDao().insertAll(
        listOf(
            ReviewItemEntity(
                bookId = bookId, chapterId = chapterId, title = title, intervalIdx = 1, dueAt = dueAt, done = false,
            ),
        ),
    )[0]

    private suspend fun wrongAttempt(qIndex: Int) {
        db.quizAttemptDao().insert(
            QuizAttemptEntity(
                chapterId = chapterId, qIndex = qIndex, answer = "我的作答", verdict = "WRONG",
                feedback = null, createdAt = System.currentTimeMillis(),
            ),
        )
    }

    /** ViewModel 的协程落在主线程消息队列里：空转消息队列直到条件成立（超时即失败） */
    private fun awaitUntil(what: String, cond: () -> Boolean) {
        runBlocking {
            withTimeout(5_000) {
                while (!cond()) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
        }
        assertTrue(what, cond())
    }

    @Test
    fun comingBackOnANewDayReloadsTheDueList() {
        var old = 0L
        runBlocking {
            old = reviewItem("旧卡", dueAt = yesterdayEvening - 3_600_000L)
            reviewItem("新卡", dueAt = todayMidnight)
        }
        val vm = ReviewViewModel(app, now = yesterdayEvening)

        awaitUntil("昨天进页：只看到昨天到期的卡") { vm.dueList.size == 1 }
        assertEquals(listOf("旧卡"), vm.dueList.map { it.item.title })

        // 昨天晚上 23:00 再进：还是同一天，时间点与列表都不动（随机排序也不会重排）
        vm.onEnter(yesterdayEvening + 3_600_000L)
        assertEquals(yesterdayEvening, vm.now)
        assertEquals(listOf("旧卡"), vm.dueList.map { it.item.title })
        // 差一毫秒到零点：仍然算昨天
        vm.onEnter(todayMidnight - 1)
        assertEquals(yesterdayEvening, vm.now)

        // 零点整再进：换天了
        vm.onEnter(todayMidnight)
        assertEquals("时间点换成重进这一刻", todayMidnight, vm.now)
        awaitUntil("零点才到期的卡出现了") { vm.dueList.map { it.item.title }.toSet() == setOf("旧卡", "新卡") }
        assertEquals("按到期先后排", listOf("旧卡", "新卡"), vm.dueList.map { it.item.title })

        // 换天后的新订阅得继续盯着数据：旧卡复习掉之后要从列表消失
        runBlocking {
            db.reviewItemDao().markResult(
                id = old, intervalIdx = 7, dueAt = todayMidnight + 7 * 86_400_000L, done = false,
                fsrsState = DbValues.FSRS_STATE_REVIEW, fsrsStability = 7.0, fsrsDifficulty = 5.0,
                fsrsLastReviewAt = todayMidnight,
            )
        }
        awaitUntil("新订阅仍然盯着数据变化") { vm.dueList.map { it.item.title } == listOf("新卡") }
    }

    @Test
    fun comingBackRefreshesTheWrongBookOnTheCurrentTab() {
        runBlocking { wrongAttempt(qIndex = 0) }
        val vm = ReviewViewModel(app)
        vm.selectTab(1)
        awaitUntil("切到错题本：读到那条错题") { vm.wrongRows?.size == 1 }

        // 人去了阅读页，又做错一道题（错题本没有 Flow 盯着，页面数据是旧的）
        runBlocking { wrongAttempt(qIndex = 1) }
        assertEquals("没有重进之前页面还是旧的", 1, vm.wrongRows?.size)

        vm.onEnter()
        awaitUntil("重进后新错题出现了") { vm.wrongRows?.size == 2 }
        assertEquals(listOf(0, 1), vm.wrongRows!!.map { it.qIndex })
    }

    @Test
    fun dayBoundaryIsTheMidnightOfTheDeviceTimeZone() {
        // 用设备时区拼「某天 23:59」：不管这台机器设的是哪个时区，零点都是换天的界线
        val night = LocalDate.now().atTime(23, 59, 0).atZone(zone).toInstant().toEpochMilli()

        assertTrue(sameCalendarDay(night - 6 * 3_600_000L, night))
        assertFalse(sameCalendarDay(night, night + 120_000L))
        assertFalse(sameCalendarDay(yesterdayEvening, todayMidnight))
        assertTrue(sameCalendarDay(todayMidnight, todayMidnight + 23 * 3_600_000L))
    }
}
