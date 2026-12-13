package com.studyfriend.app.ui

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.studyfriend.app.data.ai.AiLogBus
import com.studyfriend.app.data.ai.AiLogSession
import com.studyfriend.app.data.ai.AiLogState
import com.studyfriend.app.ui.screens.AiLogCard
import com.studyfriend.app.ui.screens.AiPauseControlCard
import com.studyfriend.app.ui.screens.concurrencyNote
import com.studyfriend.app.ui.screens.timingLine
import com.studyfriend.app.ui.screens.volumeLine
import com.studyfriend.app.ui.theme.StudyFriendTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * AI 日志卡片（2026-12-12 美化轮）：锁住老板要的三件事——
 * 思考中看得见、出正文后思考自动收起只留正文、收起后点一下还能翻回来看。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AiLogScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private fun session(
        state: AiLogState,
        thinking: String = "",
        text: String = "",
        thinkFirstMs: Long? = null,
        firstDeltaMs: Long? = null,
        endMs: Long? = null,
        chars: Int = text.length,
        totalTokens: Int = 0,
    ) = AiLogSession(
        id = 1L,
        source = "段落讲解",
        model = "doubao-seed",
        state = state,
        startMs = 1_000L,
        connectMs = 1_100L,
        firstDeltaMs = firstDeltaMs,
        endMs = endMs,
        thinkFirstMs = thinkFirstMs,
        thinking = thinking,
        text = text,
        chars = chars,
        totalTokens = totalTokens,
    )

    @Test
    fun thinking_isVisibleWhileStillThinking() {
        compose.setContent {
            StudyFriendTheme {
                AiLogCard(
                    s = session(
                        state = AiLogState.STREAMING,
                        thinking = "先看善意取得的构成要件",
                        thinkFirstMs = 1_200L,
                    ),
                    nowMs = 4_400L,
                )
            }
        }
        compose.onNodeWithText("先看善意取得的构成要件").assertExists()
        compose.onNodeWithText("搭子正在想…", substring = true).assertExists()
    }

    @Test
    fun thinking_autoCollapsesOnceBodyArrives() {
        compose.setContent {
            StudyFriendTheme {
                AiLogCard(
                    s = session(
                        state = AiLogState.STREAMING,
                        thinking = "先看善意取得的构成要件",
                        text = "本段讲善意取得",
                        thinkFirstMs = 1_200L,
                        firstDeltaMs = 6_600L,
                    ),
                    nowMs = 7_000L,
                )
            }
        }
        // 思考正文默认收起，只留一行摘要 + 正文
        compose.onNodeWithText("先看善意取得的构成要件").assertDoesNotExist()
        compose.onNodeWithText("已思考", substring = true).assertExists()
        compose.onNodeWithText("本段讲善意取得", substring = true).assertExists()
    }

    @Test
    fun collapsedThinking_canBeReopenedByTap() {
        compose.setContent {
            StudyFriendTheme {
                AiLogCard(
                    s = session(
                        state = AiLogState.DONE,
                        thinking = "第 311 条三个要件",
                        text = "正文",
                        thinkFirstMs = 1_200L,
                        firstDeltaMs = 6_600L,
                        endMs = 9_000L,
                    ),
                    nowMs = 9_500L,
                )
            }
        }
        compose.onNodeWithText("第 311 条三个要件").assertDoesNotExist()
        compose.onNodeWithText("已思考", substring = true).performClick()
        compose.onNodeWithText("第 311 条三个要件").assertExists()
    }

    @Test
    fun noticeCard_showsStopReasonWithoutFailurePrefix() {
        val s = session(
            state = AiLogState.ERROR,
            thinkFirstMs = null,
        ).copy(
            source = "已自动停止",
            isNotice = true,
            error = "渠道额度已耗尽，整批任务已停止",
        )
        assertEquals("渠道额度已耗尽，整批任务已停止", timingLine(s, 10_000L))
        compose.setContent {
            StudyFriendTheme { AiLogCard(s = s, nowMs = 10_000L) }
        }
        compose.onNodeWithText("已停止").assertExists()
        compose.onNodeWithText("渠道额度已耗尽，整批任务已停止").assertExists()
    }

    @Test
    fun timingLine_queuedTellsHowLongItHasBeenWaiting() {
        val s = session(state = AiLogState.QUEUED)
        assertTrue(timingLine(s, 3_000L).startsWith("已提交，等待发出 2.0秒"))
    }

    @Test
    fun volumeLine_hidesWhenNothingToShow_andShowsTokensWhenAvailable() {
        assertNull(volumeLine(session(state = AiLogState.QUEUED)))
        val done = session(state = AiLogState.DONE, text = "一二三四", totalTokens = 1_200)
        val line = volumeLine(done)
        assertTrue(line!!.contains("共 4 字"))
        assertTrue(line.contains("1200 tok"))
    }

    @Test
    fun pauseControlCard_activeShowsPauseButtonAndInvokesCallback() {
        var pausedCalled = 0
        compose.setContent {
            StudyFriendTheme {
                AiPauseControlCard(
                    hasActiveWork = true,
                    isPaused = false,
                    inFlightCount = 3,
                    gateLabel = "全书分析",
                    resumableLabel = null,
                    onPause = { pausedCalled++ },
                    onForceStop = {},
                    onResume = {},
                    onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("全书分析 运行中 · 当前 3 路在途").assertExists()
        compose.onNodeWithText("暂停新请求").performClick()
        assertEquals(1, pausedCalled)
    }

    @Test
    fun pauseControlCard_drainingShowsWaitMessageAndForceStop() {
        var forceStopped = 0
        compose.setContent {
            StudyFriendTheme {
                AiPauseControlCard(
                    hasActiveWork = true,
                    isPaused = true,
                    inFlightCount = 2,
                    gateLabel = "全书分析",
                    resumableLabel = null,
                    onPause = {},
                    onForceStop = { forceStopped++ },
                    onResume = {},
                    onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("等待当前 2 路流式输出收尾并保存", substring = true).assertExists()
        compose.onNodeWithText("立即强停").performClick()
        assertEquals(1, forceStopped)
    }

    @Test
    fun pauseControlCard_pausedShowsResumeButtonAndInvokesCallback() {
        var resumed = 0
        compose.setContent {
            StudyFriendTheme {
                AiPauseControlCard(
                    hasActiveWork = false,
                    isPaused = true,
                    inFlightCount = 0,
                    gateLabel = null,
                    resumableLabel = "全书分析《民法》",
                    onPause = {},
                    onForceStop = {},
                    onResume = { resumed++ },
                    onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("已暂停 · 在途内容已全部保存").assertExists()
        compose.onNodeWithText("继续全书分析《民法》").performClick()
        assertEquals(1, resumed)
    }

    @Test
    fun truncatedBody_showsTailHintCollapsedAndFullOutputNoteExpanded() {
        val tailText = "…" + "正".repeat(AiLogBus.TEXT_TAIL_MAX)
        val totalChars = AiLogBus.TEXT_TAIL_MAX + 500
        compose.setContent {
            StudyFriendTheme {
                AiLogCard(
                    s = session(
                        state = AiLogState.DONE,
                        text = tailText,
                        chars = totalChars,
                        firstDeltaMs = 1_200L,
                        endMs = 5_000L,
                    ),
                    nowMs = 6_000L,
                )
            }
        }
        compose.onNodeWithText("点开看已保留内容", substring = true).assertExists()
        compose.onNodeWithText("点开看已保留内容", substring = true).performClick()
        compose.onNodeWithText("实际输出完整未丢失", substring = true).assertExists()
    }

    /** 并发调小后的过渡提示：只在「在途数高于新上限」这段窗口出现，文案要把规则说清楚 */
    @Test
    fun concurrencyNote_onlyShowsWhileInFlightExceedsNewLimit() {
        assertNull("没超上限：不占位", concurrencyNote(limit = 4, inFlight = 4))
        assertNull("没有任务在跑", concurrencyNote(limit = 3, inFlight = 0))
        assertEquals(
            "已调小：在途 5 路照常跑完、不打断；跑完的前 1 路不补位，之后保持 4 路",
            concurrencyNote(limit = 4, inFlight = 5),
        )
        assertEquals(
            "已调小：在途 9 路照常跑完、不打断；跑完的前 7 路不补位，之后保持 2 路",
            concurrencyNote(limit = 2, inFlight = 9),
        )
    }
}
