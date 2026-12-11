package com.studyfriend.app.data.tts

import android.content.Intent
import android.media.AudioManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 第 4 期音频焦点与噪声断开（耳机/蓝牙拔出）单测（Robolectric sdk 34）：
 * 验证焦点抢占/短暂丢失恢复/手动暂停不误恢复/永久丢失释放、广播噪声过滤等行为。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TtsAudioFocusAndNoisyTest {

    private class FakeTtsEngine : TtsEngine {
        var speakCalls = 0
        var stopCalls = 0
        var onSentenceCb: ((Int) -> Unit)? = null
        var onDoneCb: (() -> Unit)? = null

        override suspend fun prepare(): String? = null

        override fun speak(
            text: String,
            onSentence: (Int) -> Unit,
            onDone: () -> Unit,
            onError: (String) -> Unit,
        ) {
            speakCalls++
            onSentenceCb = onSentence
            onDoneCb = onDone
        }

        override fun stop() {
            stopCalls++
        }

        override fun shutdown() = Unit
    }

    private class RecordingAudioFocus(var grantNext: Boolean = true) : AudioFocusController {
        var requestCount = 0
        var abandonCount = 0
        var listener: ((Int) -> Unit)? = null

        override fun requestFocus(listener: (Int) -> Unit): Boolean {
            requestCount++
            this.listener = listener
            return grantNext
        }

        override fun abandonFocus() {
            abandonCount++
        }
    }

    private class RecordingNoisyMonitor : NoisyMonitor {
        var registered = false
        var registerCount = 0
        var unregisterCount = 0
        var callback: (() -> Unit)? = null

        override fun register(onBecomingNoisy: () -> Unit) {
            registered = true
            registerCount++
            callback = onBecomingNoisy
        }

        override fun unregister() {
            if (registered) unregisterCount++
            registered = false
        }
    }

    private class RecordingServiceDriver : TtsPlaybackServiceDriver {
        val syncedStates = mutableListOf<TtsState>()
        var stopCount = 0

        override fun sync(session: TtsSession?, state: TtsState) {
            syncedStates += state
        }

        override fun stop() {
            stopCount++
        }
    }

    @Test
    fun focusDenied_blocksPlaybackAndShowsNotice() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val engine = FakeTtsEngine()
            val focus = RecordingAudioFocus(grantNext = false)
            val noisy = RecordingNoisyMonitor()
            val driver = RecordingServiceDriver()
            val player = TtsPlayer(engine, scope)
            val controller = TtsPlaybackController(player, scope, focus, noisy, driver)

            controller.playChapterFrom(
                bookId = 1L,
                bookTitle = "民法",
                chapterId = 2L,
                chapterTitle = "第一章",
                paragraphs = listOf(TtsParaItem(10L, 0, "第一句。")),
            )

            assertEquals(0, engine.speakCalls)
            assertNull(controller.session.value)
            assertFalse(noisy.registered)
            assertTrue(controller.notice.value?.contains("音频焦点") == true)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun transientFocusLoss_pausesAndAutoResumesOnGain_butManualPauseDoesNotAutoResume() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val engine = FakeTtsEngine()
            val focus = RecordingAudioFocus(grantNext = true)
            val noisy = RecordingNoisyMonitor()
            val driver = RecordingServiceDriver()
            val player = TtsPlayer(engine, scope)
            val controller = TtsPlaybackController(player, scope, focus, noisy, driver)

            controller.playChapterFrom(
                bookId = 1L,
                bookTitle = "民法",
                chapterId = 2L,
                chapterTitle = "第一章",
                paragraphs = listOf(TtsParaItem(10L, 0, "第一句。第二句。")),
            )
            assertTrue(controller.state.value is TtsState.Speaking)
            assertEquals(1, engine.speakCalls)

            // 来电/外部语音：短暂失去焦点 → 暂停，等待焦点恢复
            focus.listener?.invoke(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            assertTrue(controller.state.value is TtsState.Paused)
            assertFalse(noisy.registered)

            // 焦点归还 → 自动恢复朗读
            focus.listener?.invoke(AudioManager.AUDIOFOCUS_GAIN)
            assertTrue(controller.state.value is TtsState.Speaking)
            assertEquals(2, engine.speakCalls)
            assertTrue(noisy.registered)

            // 再测 duck 模式也会暂停并在 GAIN 后恢复
            focus.listener?.invoke(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
            assertTrue(controller.state.value is TtsState.Paused)
            focus.listener?.invoke(AudioManager.AUDIOFOCUS_GAIN)
            assertTrue(controller.state.value is TtsState.Speaking)
            assertEquals(3, engine.speakCalls)

            // 用户主动暂停后，就算系统随后补发 AUDIOFOCUS_GAIN 也不能擅自恢复
            controller.pause()
            assertTrue(controller.state.value is TtsState.Paused)
            focus.listener?.invoke(AudioManager.AUDIOFOCUS_GAIN)
            assertTrue(controller.state.value is TtsState.Paused)
            assertEquals(3, engine.speakCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun permanentFocusLoss_pausesAndAbandonsFocusWithoutAutoResume() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val engine = FakeTtsEngine()
            val focus = RecordingAudioFocus(grantNext = true)
            val noisy = RecordingNoisyMonitor()
            val driver = RecordingServiceDriver()
            val player = TtsPlayer(engine, scope)
            val controller = TtsPlaybackController(player, scope, focus, noisy, driver)

            controller.playChapterFrom(
                bookId = 1L,
                bookTitle = "民法",
                chapterId = 2L,
                chapterTitle = "第一章",
                paragraphs = listOf(TtsParaItem(10L, 0, "第一句。")),
            )
            focus.listener?.invoke(AudioManager.AUDIOFOCUS_LOSS)

            assertTrue(controller.state.value is TtsState.Paused)
            assertEquals(1, focus.abandonCount)
            assertFalse(noisy.registered)

            // 永久丢失后即使意外收到 GAIN 也不自动续播
            focus.listener?.invoke(AudioManager.AUDIOFOCUS_GAIN)
            assertTrue(controller.state.value is TtsState.Paused)
            assertEquals(1, engine.speakCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun noisyReceiver_pausesOnlyOnBecomingNoisyIntent() {
        var noisyCount = 0
        val receiver = TtsNoisyReceiver { noisyCount++ }
        receiver.onReceive(null, Intent(Intent.ACTION_HEADSET_PLUG))
        assertEquals(0, noisyCount)

        receiver.onReceive(null, Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        assertEquals(1, noisyCount)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val engine = FakeTtsEngine()
            val focus = RecordingAudioFocus(grantNext = true)
            val noisy = RecordingNoisyMonitor()
            val driver = RecordingServiceDriver()
            val player = TtsPlayer(engine, scope)
            val controller = TtsPlaybackController(player, scope, focus, noisy, driver)

            controller.playChapterFrom(
                bookId = 1L,
                bookTitle = "法学",
                chapterId = 3L,
                chapterTitle = "第一章",
                paragraphs = listOf(TtsParaItem(20L, 0, "正文。")),
            )
            assertTrue(noisy.registered)

            noisy.callback?.invoke()
            assertTrue(controller.state.value is TtsState.Paused)
            assertFalse(noisy.registered)
            assertTrue(controller.notice.value?.contains("已暂停") == true)
        } finally {
            scope.cancel()
        }
    }
}
