package com.studyfriend.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 读字体文件内部名字 + 导入前校验（2026-12-13 字体扩充）。测试数据就是随包的两款真实字体：
 * 霞鹜文楷（TrueType 轮廓）与思源宋体（OpenType/CFF 轮廓），两种格式各占一头。
 */
class SfntNamesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Gradle 的工作目录是 android/app；从 IDE 跑时可能是仓库根，两个位置都找一下 */
    private val fontDir: File = listOf(File("src/main/res/font"), File("app/src/main/res/font"))
        .firstOrNull { it.isDirectory }
        ?: error("找不到 res/font 目录，当前目录 ${File(".").absolutePath}")
    private val kai = File(fontDir, "lxgw_wenkai_lite_regular.ttf")
    private val song = File(fontDir, "source_han_serif_cn_regular.otf")

    @Test
    fun readsTheChineseFamilyNameFromInsideTheFont() {
        assertEquals("霞鹜文楷 轻便版", SfntNames.familyName(kai))
        assertEquals("思源宋体 CN", SfntNames.familyName(song))
    }

    @Test
    fun tellsTrueTypeFromOpenType() {
        // 决定导入后存成 .ttf 还是 .otf
        assertFalse(SfntNames.isCff(kai))
        assertTrue(SfntNames.isCff(song))
    }

    @Test
    fun bothBuiltinFontsPassValidation() {
        assertNull(SfntNames.validate(kai))
        assertNull(SfntNames.validate(song))
    }

    @Test
    fun rejectsFilesThatAreNotFonts() {
        val text = tmp.newFile("notes.txt").apply { writeText("这不是字体，只是一段话") }
        assertEquals("这不是字体文件（只支持 .ttf 和 .otf）", SfntNames.validate(text))
        assertNull("读不出名字时由调用方兜底，不抛异常", SfntNames.familyName(text))
    }

    @Test
    fun rejectsFilesCutShortMidDownload() {
        val bytes = song.readBytes()
        // 只剩表目录（目录本身完整，但表的数据没下到）与只剩半个文件头，都该判「不完整」
        val onlyDirectory = tmp.newFile("partial-otf").apply { writeBytes(bytes.copyOf(1_000)) }
        val onlyHeader = tmp.newFile("partial-otf-2").apply { writeBytes(bytes.copyOf(100)) }
        assertEquals("这个文件不完整，可能没下载完", SfntNames.validate(onlyDirectory))
        assertEquals("这个文件不完整，可能没下载完", SfntNames.validate(onlyHeader))
    }

    @Test
    fun rejectsMissingAndEmptyFiles() {
        assertEquals("这不是字体文件（只支持 .ttf 和 .otf）", SfntNames.validate(File(tmp.root, "no-such-font.ttf")))
        assertEquals("这不是字体文件（只支持 .ttf 和 .otf）", SfntNames.validate(tmp.newFile("empty.ttf")))
    }
}
