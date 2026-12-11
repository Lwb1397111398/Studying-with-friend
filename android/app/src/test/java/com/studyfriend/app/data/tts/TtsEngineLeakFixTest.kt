package com.studyfriend.app.data.tts

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 第 4 期 TTS 引擎资源泄漏修复回归单测：
 * 验证 EdgeTtsClient 共享 OkHttpClient 连接池、EdgeTtsEngine 与 SherpaTtsEngine shutdown 取消协程作用域。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TtsEngineLeakFixTest {

    @Test
    fun edgeTtsClients_shareSingleHttpClientPoolAndCancelCleanly() {
        val c1 = EdgeTtsClient(endpoint = "ws://127.0.0.1:1")
        val c2 = EdgeTtsClient(endpoint = "ws://127.0.0.1:2")
        assertSame("多实例应共享单例 OkHttpClient，防止连接池与线程泄漏", c1.httpClient, c2.httpClient)
        c1.cancelActive()
    }

    @Test
    fun edgeAndSherpaEngines_shutdownCancelsScopesAndBlocksNewSpeak() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()

        val edge = EdgeTtsEngine(ctx)
        edge.shutdown()
        assertFalse("EdgeTtsEngine.shutdown 后应取消 CoroutineScope", edge.isScopeActive)
        // 再次调用 speak 应安全早退而不崩
        edge.speak("测试文本", {}, {}, {})

        val sherpa = SherpaTtsEngine(ctx)
        sherpa.shutdown()
        assertFalse("SherpaTtsEngine.shutdown 后应取消 CoroutineScope", sherpa.isScopeActive)
        sherpa.speak("测试文本", {}, {}, {})

        val androidTts = AndroidTtsEngine(ctx)
        androidTts.shutdown()
    }
}
