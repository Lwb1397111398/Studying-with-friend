package com.studyfriend.app.data.importer

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 系统 ACTION_SEND / ACTION_VIEW 分享接收单测 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SharedImportParserTest {

    @Test
    fun parse_actionSendStreamUriAndSubject() {
        val uri = Uri.parse("content://com.tencent.mm.file/lecture.docx")
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "刑法讲义")
        }
        val payload = SharedImportParser.parse(intent)
        assertNotNull(payload)
        assertEquals(uri, payload!!.uri)
        assertEquals("刑法讲义", payload.titleHint)
        assertNull(payload.text)
    }

    @Test
    fun parse_actionSendClipDataFallbackAndPlainText() {
        val clipUri = Uri.parse("content://docs/note.md")
        val clipIntent = Intent(Intent.ACTION_SEND).apply {
            clipData = ClipData.newRawUri("shared", clipUri)
        }
        val fromClip = SharedImportParser.parse(clipIntent)
        assertEquals(clipUri, fromClip?.uri)

        val textIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "第一章 总则\n民法调整平等主体的财产关系。")
            putExtra(Intent.EXTRA_TITLE, "分享摘录")
        }
        val fromText = SharedImportParser.parse(textIntent)
        assertEquals("第一章 总则\n民法调整平等主体的财产关系。", fromText?.text)
        assertEquals("分享摘录", fromText?.titleHint)
    }

    @Test
    fun parse_ignoresMainLauncherIntent() {
        assertNull(SharedImportParser.parse(Intent(Intent.ACTION_MAIN)))
        assertNull(SharedImportParser.parse(null))
    }
}
