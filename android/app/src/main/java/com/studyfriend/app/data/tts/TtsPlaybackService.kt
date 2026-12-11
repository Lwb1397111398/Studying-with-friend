package com.studyfriend.app.data.tts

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
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media.session.MediaButtonReceiver
import com.studyfriend.app.MainActivity
import com.studyfriend.app.StudyApp
import com.studyfriend.app.data.DiagLog

/** 真机媒体前景服务驱动：同步状态到 [TtsPlaybackService] 的 MediaSession 与通知栏媒控 */
class AndroidTtsPlaybackServiceDriver(private val context: Context) : TtsPlaybackServiceDriver {

    override fun sync(session: TtsSession?, state: TtsState) {
        val s = session ?: return
        val intent = Intent(context, TtsPlaybackService::class.java).apply {
            action = TtsPlaybackService.ACTION_SYNC
            putExtra(TtsPlaybackService.EXTRA_TITLE, s.chapterTitle.ifBlank { "正在听书" })
            putExtra(TtsPlaybackService.EXTRA_SUBTITLE, s.bookTitle.ifBlank { "读书搭子" })
            putExtra(TtsPlaybackService.EXTRA_STATUS_CODE, encodeState(state))
            putExtra(TtsPlaybackService.EXTRA_SENTENCE_IDX, (state as? TtsState.Speaking)?.sentenceIdx ?: (state as? TtsState.Paused)?.sentenceIdx ?: 0)
            putExtra(TtsPlaybackService.EXTRA_SENTENCE_TOTAL, (state as? TtsState.Speaking)?.total ?: (state as? TtsState.Paused)?.total ?: 0)
        }
        runCatching {
            ContextCompat.startForegroundService(context, intent)
        }.onFailure { err ->
            DiagLog.w("TtsService", "启动 mediaPlayback 前台服务受限：${err.message}")
        }
    }

    override fun stop() {
        runCatching {
            val stopIntent = Intent(context, TtsPlaybackService::class.java).apply {
                action = TtsPlaybackService.ACTION_STOP
            }
            context.startService(stopIntent)
        }.onFailure {
            runCatching { context.stopService(Intent(context, TtsPlaybackService::class.java)) }
        }
    }

    private fun encodeState(state: TtsState): Int = when (state) {
        is TtsState.Preparing -> PlaybackStateCompat.STATE_BUFFERING
        is TtsState.Speaking -> PlaybackStateCompat.STATE_PLAYING
        is TtsState.Paused -> PlaybackStateCompat.STATE_PAUSED
        else -> PlaybackStateCompat.STATE_STOPPED
    }
}

/**
 * 标准锁屏听书前景服务（第 4 期，foregroundServiceType="mediaPlayback"）：
 * - 持有 [MediaSessionCompat] 响应锁屏/蓝牙/耳机按键（播放、暂停、上一段、下一段、停止）；
 * - 发布 [MediaStyle] 常驻媒体通知；
 * - 停止或销毁时释放 MediaSession 并撤销前台通知。
 */
class TtsPlaybackService : Service() {

    private var mediaSession: MediaSessionCompat? = null

    internal var lastNotificationForTest: Notification? = null
        private set

    internal var lastForegroundTypeForTest: Int = 0
        private set

    internal var isMediaSessionReleasedForTest: Boolean = false
        private set

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        isMediaSessionReleasedForTest = false
        mediaSession = MediaSessionCompat(this, "StudyFriendTts").apply {
            setCallback(
                object : MediaSessionCompat.Callback() {
                    override fun onPlay() {
                        controllerOrNull()?.togglePlayPause()
                    }

                    override fun onPause() {
                        controllerOrNull()?.pause()
                    }

                    override fun onStop() {
                        controllerOrNull()?.stop()
                    }

                    override fun onSkipToNext() {
                        controllerOrNull()?.jumpParagraph(1)
                    }

                    override fun onSkipToPrevious() {
                        controllerOrNull()?.jumpParagraph(-1)
                    }
                },
            )
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel(this)
        mediaSession?.let { MediaButtonReceiver.handleIntent(it, intent) }

        when (intent?.action) {
            ACTION_PLAY_PAUSE -> {
                controllerOrNull()?.togglePlayPause()
                return START_NOT_STICKY
            }
            ACTION_PREV -> {
                controllerOrNull()?.jumpParagraph(-1)
                return START_NOT_STICKY
            }
            ACTION_NEXT -> {
                controllerOrNull()?.jumpParagraph(1)
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                if (intent.getBooleanExtra(EXTRA_FROM_NOTIFICATION, false)) {
                    controllerOrNull()?.stop()
                }
                stopAndRemove()
                return START_NOT_STICKY
            }
            ACTION_SYNC -> {
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "正在听书" }
                val subtitle = intent.getStringExtra(EXTRA_SUBTITLE).orEmpty().ifBlank { "读书搭子" }
                val statusCode = intent.getIntExtra(EXTRA_STATUS_CODE, PlaybackStateCompat.STATE_PLAYING)
                val sentenceIdx = intent.getIntExtra(EXTRA_SENTENCE_IDX, 0)
                val sentenceTotal = intent.getIntExtra(EXTRA_SENTENCE_TOTAL, 0)

                if (statusCode == PlaybackStateCompat.STATE_STOPPED) {
                    stopAndRemove()
                    return START_NOT_STICKY
                }

                updateSessionMetadata(title, subtitle, statusCode, sentenceIdx)
                val notif = buildMediaNotification(title, subtitle, statusCode, sentenceIdx, sentenceTotal)
                lastNotificationForTest = notif
                lastForegroundTypeForTest = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK

                runCatching {
                    ServiceCompat.startForeground(
                        this,
                        NOTIF_ID,
                        notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                    )
                }.onFailure { err ->
                    DiagLog.w("TtsService", "startForeground 失败：${err.message}")
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                        NotificationManagerCompat.from(this).areNotificationsEnabled()
                    ) {
                        runCatching { NotificationManagerCompat.from(this).notify(NOTIF_ID, notif) }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    /** 测试与系统回调入口：触发 MediaSession 回调执行媒控命令 */
    internal fun dispatchMediaButtonActionForTest(action: String) {
        val cb = mediaSession?.controller?.transportControls ?: return
        when (action) {
            ACTION_PLAY_PAUSE -> {
                val st = mediaSession?.controller?.playbackState?.state
                if (st == PlaybackStateCompat.STATE_PAUSED || st == PlaybackStateCompat.STATE_STOPPED) {
                    cb.play()
                } else {
                    cb.pause()
                }
            }
            ACTION_PREV -> cb.skipToPrevious()
            ACTION_NEXT -> cb.skipToNext()
            ACTION_STOP -> cb.stop()
        }
    }

    private fun updateSessionMetadata(title: String, subtitle: String, statusCode: Int, pos: Int) {
        val session = mediaSession ?: return
        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_STOP or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
        val speed = if (statusCode == PlaybackStateCompat.STATE_PLAYING) 1.0f else 0f
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(statusCode, pos.toLong(), speed)
                .build(),
        )
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, subtitle)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, "读书搭子")
                .build(),
        )
        session.isActive = true
    }

    private fun buildMediaNotification(
        title: String,
        subtitle: String,
        statusCode: Int,
        sentenceIdx: Int,
        sentenceTotal: Int,
    ): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(this, MainActivity::class.java)
        val contentPi = PendingIntent.getActivity(
            this,
            10,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val prevPi = serviceActionPi(ACTION_PREV, 21)
        val playPausePi = serviceActionPi(ACTION_PLAY_PAUSE, 22)
        val nextPi = serviceActionPi(ACTION_NEXT, 23)
        val stopPi = PendingIntent.getService(
            this,
            24,
            Intent(this, TtsPlaybackService::class.java).apply {
                action = ACTION_STOP
                putExtra(EXTRA_FROM_NOTIFICATION, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val isPlayingOrPreparing = statusCode == PlaybackStateCompat.STATE_PLAYING ||
            statusCode == PlaybackStateCompat.STATE_BUFFERING
        val progressSuffix = when {
            statusCode == PlaybackStateCompat.STATE_BUFFERING -> "正在准备…"
            sentenceTotal > 0 -> "句 ${sentenceIdx + 1}/$sentenceTotal"
            else -> ""
        }
        val contentText = if (progressSuffix.isNotEmpty()) "$subtitle · $progressSuffix" else subtitle

        val builder = NotificationCompat.Builder(this, CHANNEL_TTS)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(contentPi)
            .setOngoing(isPlayingOrPreparing)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_previous, "上一段", prevPi)
            .addAction(
                if (isPlayingOrPreparing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (isPlayingOrPreparing) "暂停" else "继续",
                playPausePi,
            )
            .addAction(android.R.drawable.ic_media_next, "下一段", nextPi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stopPi)

        mediaSession?.let { ms ->
            builder.setStyle(
                MediaStyle()
                    .setMediaSession(ms.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2),
            )
        }
        return builder.build()
    }

    private fun serviceActionPi(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, TtsPlaybackService::class.java).apply { this.action = action },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun stopAndRemove() {
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        runCatching { NotificationManagerCompat.from(this).cancel(NOTIF_ID) }
        stopSelf()
    }

    private fun controllerOrNull(): TtsPlaybackController? =
        (applicationContext as? StudyApp)?.ttsController

    override fun onDestroy() {
        mediaSession?.let { ms ->
            runCatching { ms.isActive = false }
            runCatching { ms.release() }
        }
        mediaSession = null
        isMediaSessionReleasedForTest = true
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_TTS = "tts_playback"
        const val NOTIF_ID = 0x5230

        const val ACTION_SYNC = "com.studyfriend.app.tts.SYNC"
        const val ACTION_PLAY_PAUSE = "com.studyfriend.app.tts.PLAY_PAUSE"
        const val ACTION_PREV = "com.studyfriend.app.tts.PREV"
        const val ACTION_NEXT = "com.studyfriend.app.tts.NEXT"
        const val ACTION_STOP = "com.studyfriend.app.tts.STOP"

        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_SUBTITLE = "extra_subtitle"
        const val EXTRA_STATUS_CODE = "extra_status_code"
        const val EXTRA_SENTENCE_IDX = "extra_sentence_idx"
        const val EXTRA_SENTENCE_TOTAL = "extra_sentence_total"
        const val EXTRA_FROM_NOTIFICATION = "extra_from_notification"

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_TTS,
                    "听书控制",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
    }
}
