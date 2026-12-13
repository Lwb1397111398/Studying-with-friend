package com.studyfriend.app.ui

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.studyfriend.app.ui.components.AiStreamErrorBlock
import com.studyfriend.app.ui.components.ThinkingFoldBlock
import com.studyfriend.app.ui.theme.StudyFriendTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AiStreamBlockTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun thinkingFoldBlock_showsStreamingAndCollapsesWhenDone() {
        compose.setContent {
            StudyFriendTheme {
                ThinkingFoldBlock(
                    thinking = "正在梳理善意取得的构成要件",
                    thinkingDone = false,
                    thinkMs = 0L,
                )
            }
        }
        compose.onNodeWithText("搭子正在想…").assertExists()
        compose.onNodeWithText("正在梳理善意取得的构成要件").assertExists()
    }

    @Test
    fun thinkingFoldBlock_togglesExpandedTextOnClick() {
        compose.setContent {
            StudyFriendTheme {
                ThinkingFoldBlock(
                    thinking = "核心依据是民法典第311条",
                    thinkingDone = true,
                    thinkMs = 2_400L,
                )
            }
        }
        compose.onNodeWithText("核心依据是民法典第311条").assertDoesNotExist()
        compose.onNodeWithText("已思考", substring = true).performClick()
        compose.onNodeWithText("核心依据是民法典第311条").assertExists()
        compose.onNodeWithText("收起思考过程").performClick()
        compose.onNodeWithText("核心依据是民法典第311条").assertDoesNotExist()
    }

    @Test
    fun errorBlock_triggersRetryAndOpenSettingsCallbacks() {
        var retried = false
        var openedSettings = false
        compose.setContent {
            StudyFriendTheme {
                AiStreamErrorBlock(
                    error = "网络超时",
                    noKey = true,
                    onRetry = { retried = true },
                    onOpenSettings = { openedSettings = true },
                )
            }
        }
        compose.onNodeWithText("网络超时").assertExists()
        compose.onNodeWithText("重试").performClick()
        compose.onNodeWithText("去填写 API Key").performClick()
        assertTrue(retried)
        assertTrue(openedSettings)
    }
}
