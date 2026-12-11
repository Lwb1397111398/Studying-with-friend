package com.studyfriend.app.data.bg

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.studyfriend.app.MainActivity
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.DiagLog
import java.util.concurrent.atomic.AtomicBoolean

/** 真机前景服务驱动：通过 [LongTaskForegroundService] 维持 `dataSync` 前台通知与 WakeLock */
class AndroidLongTaskDriver(private val context: Context) : ForegroundServiceDriver {

    override fun startOrUpdate(snapshot: LongTaskSnapshot) {
        val intent = Intent(context, LongTaskForegroundService::class.java).apply {
            action = LongTaskForegroundService.ACTION_START_OR_UPDATE
            putExtra(LongTaskForegroundService.EXTRA_KIND, snapshot.kind.name)
            putExtra(LongTaskForegroundService.EXTRA_TITLE, snapshot.title)
            putExtra(LongTaskForegroundService.EXTRA_DETAIL, snapshot.detail)
            putExtra(LongTaskForegroundService.EXTRA_PROGRESS, snapshot.progress)
            putExtra(LongTaskForegroundService.EXTRA_MAX, snapshot.max)
            putExtra(LongTaskForegroundService.EXTRA_EXTRA_COUNT, snapshot.extraActiveCount)
        }
        runCatching {
            ContextCompat.startForegroundService(context, intent)
        }.onFailure { err ->
            // Android 12+ 在纯后台拉起 FGS 可能被系统拒绝：降级仅发普通进度通知，不带崩任务
            DiagLog.w("LongTaskFgs", "拉起 dataSync 前台服务受限，降级通知：${err.message}")
            if (canPostNotifications(context)) {
                ensureChannels(context)
                val notif = LongTaskForegroundService.buildOngoingNotification(context, snapshot)
                runCatching {
                    NotificationManagerCompat.from(context)
                        .notify(LongTaskForegroundService.NOTIF_ID_ONGOING, notif)
                }
            }
        }
    }

    override fun postCompletion(completion: LongTaskCompletion) {
        if (!canPostNotifications(context)) return
        ensureChannels(context)
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(context, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            context,
            completion.kind.ordinal + 100,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(context, LongTaskForegroundService.CHANNEL_COMPLETION)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle(completion.title)
            .setContentText(completion.message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(completion.message))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching {
            NotificationManagerCompat.from(context)
                .notify(LongTaskForegroundService.NOTIF_ID_COMPLETION_BASE + completion.kind.ordinal, notif)
        }
    }

    override fun stopForeground() {
        runCatching {
            val stopIntent = Intent(context, LongTaskForegroundService::class.java).apply {
                action = LongTaskForegroundService.ACTION_DISMISS
            }
            context.startService(stopIntent)
        }.onFailure {
            runCatching {
                context.stopService(Intent(context, LongTaskForegroundService::class.java))
            }
        }
    }

    companion object {
        fun canPostNotifications(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
            return NotificationManagerCompat.from(context).areNotificationsEnabled()
        }

        fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.createNotificationChannel(
                NotificationChannel(
                    LongTaskForegroundService.CHANNEL_ONGOING,
                    "后台任务进度",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
            nm.createNotificationChannel(
                NotificationChannel(
                    LongTaskForegroundService.CHANNEL_COMPLETION,
                    "后台任务结果提醒",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }
    }
}

/**
 * 统一 `dataSync` 前台保活服务（第 4 期）：
 * - 承接全书一键分析、一章到底、本地扫描 OCR 期间的通知栏实时进度与「停止」Action；
 * - 分段申请 `PARTIAL_WAKE_LOCK`（每次 30 分钟超时自动续约），在停止/超时/销毁三处必释放；
 * - 覆盖 Android 14 `onTimeout(startId)` 与 Android 15 `onTimeout(startId, fgsType)`，
 *   到期前安全暂停协程、保存断点、发提醒并撤除前台服务。
 */
class LongTaskForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private val timeoutHandled = AtomicBoolean(false)

    internal val isWakeLockHeldForTest: Boolean
        get() = wakeLock?.isHeld == true

    internal var lastNotificationForTest: Notification? = null
        private set

    internal var lastForegroundTypeForTest: Int = 0
        private set

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AndroidLongTaskDriver.ensureChannels(this)
        when (intent?.action) {
            ACTION_DISMISS -> {
                stopAndCleanup()
                return START_NOT_STICKY
            }
            ACTION_START_OR_UPDATE -> {
                timeoutHandled.set(false)
                val snapshot = parseSnapshot(intent)
                val notification = buildOngoingNotification(this, snapshot)
                lastNotificationForTest = notification
                renewWakeLock()
                lastForegroundTypeForTest = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                runCatching {
                    ServiceCompat.startForeground(
                        this,
                        NOTIF_ID_ONGOING,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                    )
                }.onFailure { err ->
                    DiagLog.w("LongTaskFgs", "startForeground 异常：${err.message}")
                    if (AndroidLongTaskDriver.canPostNotifications(this)) {
                        runCatching {
                            NotificationManagerCompat.from(this).notify(NOTIF_ID_ONGOING, notification)
                        }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        handleTimeout(startId, fgsType = -1)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleTimeout(startId, fgsType)
    }

    private fun handleTimeout(startId: Int, fgsType: Int) {
        if (!timeoutHandled.compareAndSet(false, true)) return
        releaseWakeLock()
        (applicationContext as? StudyApp)?.longTaskCoordinator?.onServiceTimeout(fgsType)
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf(startId)
    }

    private fun stopAndCleanup() {
        releaseWakeLock()
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        runCatching { NotificationManagerCompat.from(this).cancel(NOTIF_ID_ONGOING) }
        stopSelf()
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun renewWakeLock() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val wl = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
                setReferenceCounted(false)
                wakeLock = this
            }
            wl.acquire(WAKELOCK_SEGMENT_MS)
        }.onFailure { err ->
            DiagLog.w("LongTaskFgs", "申请 WakeLock 失败：${err.message}")
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            val wl = wakeLock
            if (wl != null && wl.isHeld) {
                wl.release()
            }
        }
        wakeLock = null
    }

    private fun parseSnapshot(intent: Intent): LongTaskSnapshot {
        val kindName = intent.getStringExtra(EXTRA_KIND)
        val kind = LongTaskKind.entries.firstOrNull { it.name == kindName } ?: LongTaskKind.BOOK_ANALYSIS
        return LongTaskSnapshot(
            kind = kind,
            title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { kind.displayName },
            detail = intent.getStringExtra(EXTRA_DETAIL).orEmpty().ifBlank { "正在后台执行，可切换应用或锁屏…" },
            progress = intent.getIntExtra(EXTRA_PROGRESS, -1),
            max = intent.getIntExtra(EXTRA_MAX, 0),
            extraActiveCount = intent.getIntExtra(EXTRA_EXTRA_COUNT, 0),
        )
    }

    companion object {
        const val CHANNEL_ONGOING = "long_task_progress"
        const val CHANNEL_COMPLETION = "long_task_result"
        const val NOTIF_ID_ONGOING = 0x5210
        const val NOTIF_ID_COMPLETION_BASE = 0x5220

        const val ACTION_START_OR_UPDATE = "com.studyfriend.app.bg.START_OR_UPDATE"
        const val ACTION_DISMISS = "com.studyfriend.app.bg.DISMISS"

        const val EXTRA_KIND = "extra_kind"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_DETAIL = "extra_detail"
        const val EXTRA_PROGRESS = "extra_progress"
        const val EXTRA_MAX = "extra_max"
        const val EXTRA_EXTRA_COUNT = "extra_extra_count"

        private const val WAKELOCK_TAG = "StudyFriend:LongTaskSync"
        private const val WAKELOCK_SEGMENT_MS = 30 * 60 * 1000L

        fun buildOngoingNotification(context: Context, snapshot: LongTaskSnapshot): Notification {
            val contentIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
                ?: Intent(context, MainActivity::class.java)
            val contentPi = PendingIntent.getActivity(
                context,
                1,
                contentIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val stopIntent = Intent(context, LongTaskActionReceiver::class.java).apply {
                action = LongTaskActionReceiver.ACTION_STOP_TASK
                putExtra(LongTaskActionReceiver.EXTRA_TASK_KIND, snapshot.kind.name)
            }
            val stopPi = PendingIntent.getBroadcast(
                context,
                snapshot.kind.ordinal + 200,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val detailText = if (snapshot.extraActiveCount > 0) {
                "${snapshot.detail}（另有 ${snapshot.extraActiveCount} 项任务）"
            } else {
                snapshot.detail
            }
            val builder = NotificationCompat.Builder(context, CHANNEL_ONGOING)
                .setSmallIcon(android.R.drawable.ic_menu_edit)
                .setContentTitle(snapshot.title)
                .setContentText(detailText)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(contentPi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stopPi)
            if (snapshot.max > 0 && snapshot.progress >= 0) {
                builder.setProgress(snapshot.max, snapshot.progress.coerceIn(0, snapshot.max), false)
            } else {
                builder.setProgress(0, 0, true)
            }
            return builder.build()
        }
    }
}
