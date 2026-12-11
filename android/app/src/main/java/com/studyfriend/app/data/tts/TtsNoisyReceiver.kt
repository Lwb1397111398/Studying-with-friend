package com.studyfriend.app.data.tts

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean

/** 耳机/蓝牙断开广播接收器：收到系统 ACTION_AUDIO_BECOMING_NOISY 即通知暂停朗读 */
class TtsNoisyReceiver(
    private val onBecomingNoisy: () -> Unit,
) : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
            onBecomingNoisy()
        }
    }
}

/** 音频输出设备变化监听抽象 */
interface NoisyMonitor {
    fun register(onBecomingNoisy: () -> Unit)
    fun unregister()
}

/** 空监听：Robolectric/单测场景使用 */
object NoOpNoisyMonitor : NoisyMonitor {
    override fun register(onBecomingNoisy: () -> Unit) = Unit
    override fun unregister() = Unit
}

/**
 * 真机音频外放突发切换监听（Android 14+ 显式使用 RECEIVER_NOT_EXPORTED 兼容规范）：
 * 注册/注销幂等，防止重复注册泄漏或二次注销抛 IllegalArgumentException。
 */
class AndroidNoisyMonitor(context: Context) : NoisyMonitor {

    private val appContext = context.applicationContext
    private val lock = Any()
    private val registered = AtomicBoolean(false)

    @Volatile
    private var receiver: TtsNoisyReceiver? = null

    override fun register(onBecomingNoisy: () -> Unit) {
        synchronized(lock) {
            if (registered.compareAndSet(true, false)) {
                val old = receiver
                receiver = null
                old?.let { runCatching { appContext.unregisterReceiver(it) } }
            }
            val r = TtsNoisyReceiver(onBecomingNoisy)
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            val ok = runCatching {
                ContextCompat.registerReceiver(appContext, r, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            }.isSuccess
            if (ok) {
                receiver = r
                registered.set(true)
            }
        }
    }

    override fun unregister() {
        synchronized(lock) {
            if (!registered.compareAndSet(true, false)) return
            val r = receiver
            receiver = null
            r?.let { runCatching { appContext.unregisterReceiver(it) } }
        }
    }
}
