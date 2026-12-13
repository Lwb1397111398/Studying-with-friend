package com.studyfriend.app.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.studyfriend.app.data.ReadFontOption
import com.studyfriend.app.data.ReadFonts
import com.studyfriend.app.data.SettingsRepository
import com.studyfriend.app.ui.screens.ReadFontMessage
import com.studyfriend.app.ui.screens.ReadFontPicker
import com.studyfriend.app.ui.screens.ReadFontSelection
import com.studyfriend.app.ui.screens.readFontFamilyOf
import com.studyfriend.app.ui.theme.StudyFriendTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 「阅读字体」选择行（2026-12-13 字体扩充）：内置与本机导入的字体都列得出来、点哪个报哪个 id、
 * 只有导入的字体才能移除、导入结果有提示。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1000dp-h800dp")
class ReadFontPickerTest {

    @get:Rule
    val compose = createComposeRule()

    private val builtin = ReadFonts.builtin()
    private val mine = ReadFontOption(
        id = SettingsRepository.READ_FONT_IMPORTED_PREFIX + "0123456789abcdef",
        label = "我的字体",
        description = "本机导入的字体文件（3.5 MB）",
        file = File("/data/user/0/com.studyfriend.app/files/fonts/0123456789abcdef.ttf"),
        sizeBytes = 3_500_000L,
    )
    private val options = builtin + mine

    private fun setContent(
        selectedId: String,
        message: ReadFontMessage? = null,
        onSelect: (String) -> Unit = {},
        onDelete: (String) -> Unit = {},
    ) {
        compose.setContent {
            StudyFriendTheme {
                ReadFontPicker(
                    selectedId = selectedId,
                    options = options,
                    selectedFamily = null,
                    onSelect = onSelect,
                    onImportUri = {},
                    onDelete = onDelete,
                    message = message,
                    onMessageShown = {},
                )
            }
        }
    }

    @Test
    fun listsEveryFontAndTheImportEntry() {
        setContent(selectedId = SettingsRepository.READ_FONT_SOURCE_HAN_SERIF)
        for (label in listOf("系统默认", "霞鹜文楷", "思源宋体", "我的字体", "导入字体")) {
            compose.onNodeWithText(label).assertIsDisplayed()
        }
        compose.onNodeWithText("Adobe 与 Google 联合出品的开源宋体（OFL 许可），横细竖粗，适合长篇正文").assertIsDisplayed()
        compose.onNodeWithText("导入的字体只保存在本机，换机或恢复备份后需要重新导入").assertIsDisplayed()
    }

    @Test
    fun tappingAFontReportsItsId() {
        var picked: String? = null
        setContent(selectedId = SettingsRepository.READ_FONT_DEFAULT, onSelect = { picked = it })
        compose.onNodeWithText("思源宋体").performClick()
        assertEquals(SettingsRepository.READ_FONT_SOURCE_HAN_SERIF, picked)
        compose.onNodeWithText("我的字体").performClick()
        assertEquals(mine.id, picked)
    }

    @Test
    fun onlyImportedFontsOfferRemove() {
        val selected = mutableStateOf(SettingsRepository.READ_FONT_LXGW)
        var removed: String? = null
        compose.setContent {
            StudyFriendTheme {
                ReadFontPicker(
                    selectedId = selected.value,
                    options = options,
                    selectedFamily = null,
                    onSelect = {},
                    onImportUri = {},
                    onDelete = { removed = it },
                    message = null,
                    onMessageShown = {},
                )
            }
        }
        compose.onNodeWithText("移除").assertDoesNotExist()

        selected.value = mine.id
        compose.onNodeWithText("移除").performClick()
        assertEquals("移除报的是这个字体的 id", mine.id, removed)
    }

    @Test
    fun showsTheImportResultAsAHint() {
        val message = mutableStateOf<ReadFontMessage?>(ReadFontMessage("已导入「我的字体」并切换过去"))
        compose.setContent {
            StudyFriendTheme {
                ReadFontPicker(
                    selectedId = SettingsRepository.READ_FONT_DEFAULT,
                    options = options,
                    selectedFamily = null,
                    onSelect = {},
                    onImportUri = {},
                    onDelete = {},
                    message = message.value,
                    onMessageShown = {},
                )
            }
        }
        compose.onNodeWithText("已导入「我的字体」并切换过去").assertIsDisplayed()

        val failedText = "导入失败：这不是字体文件（只支持 .ttf 和 .otf）"
        message.value = ReadFontMessage(failedText, isError = true)
        compose.onNodeWithText(failedText).assertIsDisplayed()
        compose.onNodeWithText("已导入「我的字体」并切换过去").assertDoesNotExist()
    }

    @Test
    fun systemDefaultAndMissingFontsFallBackToTheSystemFont() {
        val system = ReadFontSelection(selected = builtin.first(), options = builtin)
        assertEquals(SettingsRepository.READ_FONT_DEFAULT, system.selectedId)
        assertNull("系统默认：不指定字族", readFontFamilyOf(system.selected))
        assertNull("什么都没读出来：跟随系统", readFontFamilyOf(ReadFontSelection().selected))
        assertNotNull("内置字体解析得出字族", readFontFamilyOf(builtin.first { it.id == SettingsRepository.READ_FONT_SOURCE_HAN_SERIF }))
        assertNotNull("导入的字体解析得出字族", readFontFamilyOf(mine))
    }
}
