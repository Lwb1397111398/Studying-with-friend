package com.studyfriend.app.data

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 阅读字体目录（2026-12-13 字体扩充）：内置三款的顺序与 id、本机导入字体的
 * 落位 / 去重 / 命名 / 移除，以及三道检查各自拦下什么样的文件。
 *
 * 「系统是否真能加载这个字体」在 Robolectric 里问不出真话，所以统一由用例说了算
 * （[ReadFonts.import] 的 systemCanLoad 参数）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReadFontsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val fontDir: File = listOf(File("src/main/res/font"), File("app/src/main/res/font"))
        .firstOrNull { it.isDirectory }
        ?: error("找不到 res/font 目录")
    private val kai = File(fontDir, "lxgw_wenkai_lite_regular.ttf")
    private val song = File(fontDir, "source_han_serif_cn_regular.otf")

    private val fontsDir: File get() = File(context.filesDir, "fonts")

    @After
    fun cleanUp() {
        fontsDir.deleteRecursively()
    }

    @Test
    fun builtinFontsAreListedInDisplayOrder() {
        val ids = ReadFonts.builtin().map { it.id }
        assertEquals(
            listOf(SettingsRepository.READ_FONT_DEFAULT, SettingsRepository.READ_FONT_LXGW, SettingsRepository.READ_FONT_SOURCE_HAN_SERIF),
            ids,
        )
        assertEquals(listOf("系统默认", "霞鹜文楷", "思源宋体"), ReadFonts.builtin().map { it.label })
        assertTrue("系统默认没有字体文件也没有资源：排版时跟随系统", ReadFonts.builtin().first().let { it.resId == null && it.file == null })
        assertTrue(ReadFonts.builtin().first().isSystem)
        assertFalse(ReadFonts.builtin().first().isImported)
    }

    @Test
    fun importStoresTheFileUnderItsContentHashAndNamesItFromTheFontItself() = runBlocking {
        val result = ReadFonts.import(context, Uri.fromFile(song), systemCanLoad = { true }) as ReadFonts.ImportResult.Ok

        assertFalse(result.alreadyExisted)
        assertEquals("显示名取字体内部的简体中文名", "思源宋体 CN", result.font.label)
        assertTrue("导入的字体带 file: 前缀的 id", result.font.isImported)
        val stored = result.font.file!!
        assertEquals(fontsDir.canonicalFile, stored.parentFile!!.canonicalFile)
        assertTrue("OpenType（CFF 轮廓）存成 .otf，文件名是内容哈希", Regex("^[0-9a-f]{16}\\.otf$").matches(stored.name))
        assertTrue("存进去的是原样的字节", stored.readBytes().contentEquals(song.readBytes()))
        assertEquals(stored.length(), result.font.sizeBytes)
        assertEquals(
            "目录里只有字体本身和它的显示名，临时文件要清掉",
            listOf(stored.name, stored.nameWithoutExtension + ".name").sorted(),
            fontsDir.listFiles()!!.map { it.name }.sorted(),
        )
    }

    @Test
    fun trueTypeFontIsStoredAsTtf() = runBlocking {
        val result = ReadFonts.import(context, Uri.fromFile(kai), systemCanLoad = { true }) as ReadFonts.ImportResult.Ok
        assertTrue(result.font.file!!.name.endsWith(".ttf"))
        assertEquals("霞鹜文楷 轻便版", result.font.label)
    }

    @Test
    fun importingTheSameFileTwiceKeepsOnlyOneCopy() = runBlocking {
        ReadFonts.import(context, Uri.fromFile(song), systemCanLoad = { true })
        val again = ReadFonts.import(context, Uri.fromFile(song), systemCanLoad = { true }) as ReadFonts.ImportResult.Ok

        assertTrue(again.alreadyExisted)
        assertEquals("目录里只有一个字体文件", 1, ReadFonts.imported(context).size)
        assertEquals("思源宋体 CN", again.font.label)
    }

    @Test
    fun importedFontAppearsInAllAfterTheBuiltinOnesAndCanBeDeleted() = runBlocking {
        val imported = (ReadFonts.import(context, Uri.fromFile(kai), systemCanLoad = { true }) as ReadFonts.ImportResult.Ok).font

        val all = ReadFonts.all(context)
        assertEquals(ReadFonts.builtin().size + 1, all.size)
        assertEquals(ReadFonts.builtin().map { it.id }, all.take(ReadFonts.builtin().size).map { it.id })
        assertEquals(imported.id, all.last().id)
        assertEquals(imported, ReadFonts.find(context, imported.id))
        assertEquals("系统默认", ReadFonts.find(context, SettingsRepository.READ_FONT_DEFAULT)!!.label)

        assertTrue(ReadFonts.delete(context, imported.id))
        assertEquals(0, ReadFonts.imported(context).size)
        assertNull("删掉后找不到", ReadFonts.find(context, imported.id))
        assertFalse("再删一次没有东西可删", ReadFonts.delete(context, imported.id))
    }

    @Test
    fun filesThatAreNotFontsAreRejectedAndLeaveNothingBehind() = runBlocking {
        val notFont = File(fontsDir.apply { mkdirs() }.parentFile, "看起来像字体.ttf").apply { writeText("其实是一段话") }
        val result = ReadFonts.import(context, Uri.fromFile(notFont), systemCanLoad = { true })

        val reason = (result as ReadFonts.ImportResult.Rejected).reason
        assertEquals("这不是字体文件（只支持 .ttf 和 .otf）", reason)
        assertEquals("被拒绝的文件不留任何残留", 0, fontsDir.listFiles()!!.size)
        Unit
    }

    @Test
    fun fontsTheSystemCannotLoadAreRejected() = runBlocking {
        val result = ReadFonts.import(context, Uri.fromFile(song), systemCanLoad = { false }) as ReadFonts.ImportResult.Rejected
        assertEquals("系统打不开这个字体文件（可能已损坏，或格式太特殊）", result.reason)
        assertEquals(0, fontsDir.listFiles()!!.size)
    }

    @Test
    fun unreadableUrisAreRejectedInsteadOfCrashing() = runBlocking {
        val missing = Uri.fromFile(File(fontsDir, "根本没有这个文件.ttf"))
        val result = ReadFonts.import(context, missing, systemCanLoad = { true }) as ReadFonts.ImportResult.Rejected
        assertEquals("读不到这个文件，换一个再试", result.reason)
    }

    @Test
    fun deleteIgnoresAnyIdThatIsNotAnImportedFont() {
        fontsDir.mkdirs()
        val decoy = File(context.filesDir, "重要资料.ttf").apply { writeText("别删我") }
        for (id in listOf(
            SettingsRepository.READ_FONT_DEFAULT,
            SettingsRepository.READ_FONT_LXGW,
            SettingsRepository.READ_FONT_IMPORTED_PREFIX + "../../重要资料",
            SettingsRepository.READ_FONT_IMPORTED_PREFIX + "zzzz",
            "",
        )) {
            assertFalse("不该删也不该崩：$id", ReadFonts.delete(context, id))
        }
        assertEquals("别删我", decoy.readText())
        decoy.delete()
    }

    @Test
    fun importedFontsWithTheSameNameAreNumbered() {
        fontsDir.mkdirs()
        for (hash in listOf("aaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbb")) {
            File(fontsDir, "$hash.ttf").writeText("占位")
            File(fontsDir, "$hash.name").writeText("测试字体")
        }
        val labels = ReadFonts.all(context).filter { it.isImported }.map { it.label }
        assertEquals(setOf("测试字体 1", "测试字体 2"), labels.toSet())
    }

    @Test
    fun stopsImportingOnceTheLimitIsReached() = runBlocking {
        fontsDir.mkdirs()
        repeat(ReadFonts.MAX_IMPORTED_COUNT) { i ->
            File(fontsDir, "%016x".format(i) + ".ttf").writeText("占位")
        }
        val result = ReadFonts.import(context, Uri.fromFile(song), systemCanLoad = { true }) as ReadFonts.ImportResult.Rejected
        assertEquals("最多导入 ${ReadFonts.MAX_IMPORTED_COUNT} 个字体，先删掉不用的再导", result.reason)
        assertEquals("没多出任何文件", ReadFonts.MAX_IMPORTED_COUNT, fontsDir.listFiles()!!.size)
    }

}
