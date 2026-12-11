package com.studyfriend.app.data.bg

import android.app.Notification
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import com.studyfriend.app.StudyApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 第 4 期 `LongTaskForegroundService` 与停止 Action 广播接收器单测（Robolectric sdk 34）：
 * 验证通知栏进度与「停止」Action、分段 WakeLock 持有与释放、`onTimeout`（Android 14+）降级自停。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = StudyApp::class)
class LongTaskForegroundServiceTest {

    @Test
    fun startCommand_postsDataSyncForegroundNotificationAndHoldsWakeLockThenReleasesOnDismiss() {
        val controller = Robolectric.buildService(LongTaskForegroundService::class.java)
        val service = controller.create().get()
        val startIntent = Intent(service, LongTaskForegroundService::class.java).apply {
            action = LongTaskForegroundService.ACTION_START_OR_UPDATE
            putExtra(LongTaskForegroundService.EXTRA_KIND, LongTaskKind.OCR_IMPORT.name)
            putExtra(LongTaskForegroundService.EXTRA_TITLE, "扫描书识别 · 《民法》")
            putExtra(LongTaskForegroundService.EXTRA_DETAIL, "第 12/100 页")
            putExtra(LongTaskForegroundService.EXTRA_PROGRESS, 12)
            putExtra(LongTaskForegroundService.EXTRA_MAX, 100)
        }

        service.onStartCommand(startIntent, 0, 1)

        val notif = service.lastNotificationForTest
        assertNotNull("应构建常驻进度通知", notif)
        assertTrue("WakeLock 应在任务期间持有", service.isWakeLockHeldForTest)
        assertEquals("《民法》标题应写入通知", "扫描书识别 · 《民法》", notif!!.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(100, notif.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertEquals(12, notif.extras.getInt(Notification.EXTRA_PROGRESS))
        assertTrue("应包含停止按钮 Action", notif.actions?.any { it.title == "停止" } == true)

        val shadowService = shadowOf(service)
        assertTrue(shadowService.isLastForegroundNotificationAttached)
        assertEquals(LongTaskForegroundService.NOTIF_ID_ONGOING, shadowService.lastForegroundNotificationId)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, service.lastForegroundTypeForTest)

        // 下发撤销通知：立即释放 WakeLock 并退出前台
        service.onStartCommand(
            Intent(service, LongTaskForegroundService::class.java).apply {
                action = LongTaskForegroundService.ACTION_DISMISS
            },
            0,
            2,
        )
        assertFalse("撤销后必须释放 WakeLock", service.isWakeLockHeldForTest)
        assertTrue(shadowService.isStoppedBySelf)
    }

    @Test
    fun onTimeout_releasesWakeLockTriggersCoordinatorTimeoutAndStopsService() {
        val app = ApplicationProvider.getApplicationContext<StudyApp>()
        var cancelledByTimeout = false
        app.longTaskCoordinator.registerOrUpdate(
            kind = LongTaskKind.BOOK_ANALYSIS,
            title = "全书分析 · 《物权法》",
            detail = "第 3/10 章",
            progress = 3,
            max = 10,
        ) {
            cancelledByTimeout = true
        }

        val controller = Robolectric.buildService(LongTaskForegroundService::class.java)
        val service = controller.create().get()
        service.onStartCommand(
            Intent(service, LongTaskForegroundService::class.java).apply {
                action = LongTaskForegroundService.ACTION_START_OR_UPDATE
                putExtra(LongTaskForegroundService.EXTRA_KIND, LongTaskKind.BOOK_ANALYSIS.name)
                putExtra(LongTaskForegroundService.EXTRA_TITLE, "全书分析 · 《物权法》")
                putExtra(LongTaskForegroundService.EXTRA_DETAIL, "第 3/10 章")
                putExtra(LongTaskForegroundService.EXTRA_PROGRESS, 3)
                putExtra(LongTaskForegroundService.EXTRA_MAX, 10)
            },
            0,
            7,
        )
        assertTrue(service.isWakeLockHeldForTest)

        // 模拟 Android 14/15 dataSync 前台服务超时回调
        service.onTimeout(7, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        assertFalse("超时后必须立刻释放 WakeLock", service.isWakeLockHeldForTest)
        assertTrue("应通知 Coordinator 安全取消活跃任务", cancelledByTimeout)
        assertTrue("Coordinator 应标记 timedOut", app.longTaskCoordinator.timedOut.value)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun actionReceiver_stopBroadcastCancelsMatchingTask() {
        val app = ApplicationProvider.getApplicationContext<StudyApp>()
        var bookCancelled = false
        var ocrCancelled = false
        app.longTaskCoordinator.registerOrUpdate(LongTaskKind.BOOK_ANALYSIS, "书", "分析", 0, 2) {
            bookCancelled = true
        }
        app.longTaskCoordinator.registerOrUpdate(LongTaskKind.OCR_IMPORT, "OCR", "第 1 页", 1, 2) {
            ocrCancelled = true
        }

        val receiver = LongTaskActionReceiver()
        receiver.onReceive(
            app,
            Intent(LongTaskActionReceiver.ACTION_STOP_TASK).apply {
                putExtra(LongTaskActionReceiver.EXTRA_TASK_KIND, LongTaskKind.BOOK_ANALYSIS.name)
            },
        )

        assertTrue("通知栏点停止应取消目标任务", bookCancelled)
        assertFalse("不应误杀未点停止的另一长任务", ocrCancelled)
        app.longTaskCoordinator.cancel(null)
        assertTrue(ocrCancelled)
    }
}
