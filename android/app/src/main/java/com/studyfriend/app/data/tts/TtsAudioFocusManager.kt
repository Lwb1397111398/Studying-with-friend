package com.studyfriend.app.data.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager

/** 音频焦点控制抽象：真机走 [AndroidAudioFocusManager]，单测/Robolectric 沙盒注入替身 */
interface AudioFocusController {
    fun requestFocus(listener: (Int) -> Unit): Boolean
    fun abandonFocus()
}

/** 空实现：Robolectric 无真实音频焦点硬件时恒授予 */
object NoOpAudioFocusController : AudioFocusController {
    override fun requestFocus(listener: (Int) -> Unit): Boolean = true
    override fun abandonFocus() = Unit
}

/**
 * 标准安卓音频焦点管理器（minSdk 26，使用 AudioFocusRequest）：
 * - 以 USAGE_MEDIA / CONTENT_TYPE_SPEECH 申请 AUDIOFOCUS_GAIN；
 * - 告知系统被闪避提示时主动暂停语音（willPauseWhenDucked=true），减少导航/微信语音重声干扰；
 * - 停止播放或永久丢失焦点时归还焦点。
 */
class AndroidAudioFocusManager(context: Context) : AudioFocusController {

    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val lock = Any()

    @Volatile
    private var currentRequest: AudioFocusRequest? = null

    override fun requestFocus(listener: (Int) -> Unit): Boolean {
        val am = audioManager ?: return true
        synchronized(lock) {
            currentRequest?.let { old ->
                runCatching { am.abandonAudioFocusRequest(old) }
                currentRequest = null
            }
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener { focusChange -> listener(focusChange) }
                .build()
            val res = runCatching { am.requestAudioFocus(req) }
                .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            return if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                currentRequest = req
                true
            } else {
                false
            }
        }
    }

    override fun abandonFocus() {
        val am = audioManager ?: return
        synchronized(lock) {
            val req = currentRequest ?: return
            currentRequest = null
            runCatching { am.abandonAudioFocusRequest(req) }
        }
    }
}
