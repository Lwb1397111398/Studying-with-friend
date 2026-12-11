package com.studyfriend.app.data.tts

import android.app.Notification
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.db.BookEntity
import com.studyfriend.app.data.db.ChapterEntity
import com.studyfriend.app.data.db.DbValues
import com.studyfriend.app.data.db.ParagraphEntity
import com.studyfriend.app.data.db.StudyDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 第 4 期应用级 [TtsPlaybackController] 跨章连播与 [TtsPlaybackService] `mediaPlayback` 前台服务单测（Robolectric sdk 34）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = StudyApp::class)
class TtsPlaybackControllerAndServiceTest {

    private class ControllableTtsEngine : TtsEngine {
        val spokenTexts = mutableListOf<String>()
        var lastOnSentence: ((Int) -> Unit)? = null
        var lastOnDone: (() -> Unit)? = null
        var stoppedCount = 0

        override suspend fun prepare(): String? = null

        override fun speak(
            text: String,
            onSentence: (Int) -> Unit,
            onDone: () -> Unit,
            onError: (String) -> Unit,
        ) {
            spokenTexts += text
            lastOnSentence = onSentence
            lastOnDone = onDone
        }

        override fun stop() {
            stoppedCount++
        }

        override fun shutdown() = Unit
    }

    @Test
    fun chapterCompletion_autoSkipsEmptyTocAndAdvancesToNextBodyChapterThenStopsAtEnd() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            StudyDatabase::class.java,
        ).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val bookId = db.bookDao().insert(
                BookEntity(
                    title = "刑法总论", author = "作者", sourceType = "TXT", filePath = "/tmp/c.txt",
                    status = "READY", totalChapters = 3, overviewJson = null, createdAt = 1L, updatedAt = 1L,
                ),
            )
            val chIds = db.chapterDao().insertAll(
                listOf(
                    ChapterEntity(bookId = bookId, idx = 0, title = "第一章 概论", readState = "NOT_READ", gist = null, keyTermsJson = null),
                    ChapterEntity(bookId = bookId, idx = 1, title = "空白过渡页", readState = "NOT_READ", gist = null, keyTermsJson = null),
                    ChapterEntity(bookId = bookId, idx = 2, title = "第二章 构成要件", readState = "NOT_READ", gist = null, keyTermsJson = null),
                ),
            )
            val ch1Paras = db.paragraphDao().insertAll(
                listOf(
                    ParagraphEntity(chapterId = chIds[0], idx = 0, text = "罪刑法定原则第一句。", role = DbValues.ROLE_BODY),
                    ParagraphEntity(chapterId = chIds[0], idx = 1, text = "法无明文规定不为罪。", role = DbValues.ROLE_BODY),
                ),
            )
            // 第二条故意只放 TOC 目录行，验证跨章连播自动跳过无正文空章
            db.paragraphDao().insertAll(
                listOf(ParagraphEntity(chapterId = chIds[1], idx = 0, text = "目录占位", role = DbValues.ROLE_TOC)),
            )
            val ch3Paras = db.paragraphDao().insertAll(
                listOf(
                    ParagraphEntity(chapterId = chIds[2], idx = 0, text = "构成要件该当性。", role = DbValues.ROLE_BODY),
                ),
            )

            val engine = ControllableTtsEngine()
            val player = TtsPlayer(engine, scope)
            val controller = TtsPlaybackController(
                player = player,
                scope = scope,
                chapterLoader = RoomChapterSourceLoader(db),
            )
            val switchedChapters = java.util.concurrent.CopyOnWriteArrayList<Long>()
            val collectorJob = scope.launch {
                controller.autoChapterSwitch.collect { switchedChapters += it }
            }

            controller.playChapterFrom(
                bookId = bookId,
                bookTitle = "刑法总论",
                chapterId = chIds[0],
                chapterTitle = "第一章 概论",
                paragraphs = listOf(
                    TtsParaItem(ch1Paras[0], 0, "罪刑法定原则第一句。"),
                    TtsParaItem(ch1Paras[1], 1, "法无明文规定不为罪。"),
                ),
                startIdx = 0,
            )

            // 验证句进度高亮准确落到第二段
            engine.lastOnSentence?.invoke(1)
            assertEquals(ch1Paras[1], controller.activeParaId.value)

            // 播完第一章 → 自动跳过 idx=1 空章，直接切到 idx=2「第二章 构成要件」
            engine.lastOnDone?.invoke()
            withTimeout(5_000) {
                controller.session.first { it?.chapterId == chIds[2] }
                controller.state.first { it is TtsState.Speaking }
            }
            assertEquals(chIds[2], controller.session.value?.chapterId)
            assertEquals("第二章 构成要件", controller.session.value?.chapterTitle)
            assertEquals(ch3Paras[0], controller.activeParaId.value)
            assertEquals(listOf(chIds[2]), switchedChapters.toList())
            assertEquals(2, engine.spokenTexts.size)

            // 再向前跳段退回到第一章末尾附近 / 手动切上一章也同样跳过空章
            controller.jumpParagraph(-1)
            withTimeout(5_000) {
                controller.session.first { it?.chapterId == chIds[0] }
                controller.state.first { it is TtsState.Speaking }
            }
            assertEquals(chIds[0], controller.session.value?.chapterId)
            assertEquals(listOf(chIds[2], chIds[0]), switchedChapters.toList())

            // 推进回末尾章再播完：无下一章时干净停播清空会话
            controller.skipChapter(+1)
            withTimeout(5_000) {
                controller.session.first { it?.chapterId == chIds[2] }
                controller.state.first { it is TtsState.Speaking }
            }
            assertEquals(chIds[2], controller.session.value?.chapterId)
            engine.lastOnDone?.invoke()
            withTimeout(5_000) { controller.session.first { it == null } }
            assertNull(controller.session.value)
            assertNull(controller.activeParaId.value)
            assertEquals(TtsState.Idle, controller.state.value)
            collectorJob.cancel()
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun ttsPlaybackService_runsMediaPlaybackForegroundHandlesButtonsAndReleasesMediaSession() {
        val serviceController = Robolectric.buildService(TtsPlaybackService::class.java)
        val service = serviceController.create().get()
        val syncIntent = Intent(service, TtsPlaybackService::class.java).apply {
            action = TtsPlaybackService.ACTION_SYNC
            putExtra(TtsPlaybackService.EXTRA_TITLE, "第一章 民事法律行为")
            putExtra(TtsPlaybackService.EXTRA_SUBTITLE, "民法总论")
            putExtra(TtsPlaybackService.EXTRA_STATUS_CODE, android.support.v4.media.session.PlaybackStateCompat.STATE_PLAYING)
            putExtra(TtsPlaybackService.EXTRA_SENTENCE_IDX, 2)
            putExtra(TtsPlaybackService.EXTRA_SENTENCE_TOTAL, 8)
        }

        service.onStartCommand(syncIntent, 0, 1)

        val notif = service.lastNotificationForTest
        assertNotNull("应生成 MediaStyle 前台通知", notif)
        assertEquals("第一章 民事法律行为", notif!!.extras.getString(Notification.EXTRA_TITLE))
        assertTrue(notif.extras.getString(Notification.EXTRA_TEXT)?.contains("句 3/8") == true)
        assertEquals(4, notif.actions?.size)
        val shadow = shadowOf(service)
        assertTrue(shadow.isLastForegroundNotificationAttached)
        assertEquals(TtsPlaybackService.NOTIF_ID, shadow.lastForegroundNotificationId)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, service.lastForegroundTypeForTest)

        // 模拟蓝牙/锁屏 MediaSession 按钮分发与销毁释放
        service.dispatchMediaButtonActionForTest(TtsPlaybackService.ACTION_PLAY_PAUSE)
        assertFalse(service.isMediaSessionReleasedForTest)

        service.onStartCommand(
            Intent(service, TtsPlaybackService::class.java).apply {
                action = TtsPlaybackService.ACTION_STOP
            },
            0,
            2,
        )
        assertTrue(shadow.isStoppedBySelf)
        serviceController.destroy()
        assertTrue("Service 销毁必须释放 MediaSession", service.isMediaSessionReleasedForTest)
    }
}
