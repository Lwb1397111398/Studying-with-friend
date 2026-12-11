package com.studyfriend.app.data.importer

import android.content.Intent
import android.net.Uri
import android.os.Build

/**
 * 系统「分享 / 打开」外部传入载体（第 3 期多格式导入）：
 * 解析微信、浏览器、文件管理器通过 `ACTION_SEND`（文件或纯文本）传入的内容。
 */
data class SharedImportPayload(
    val uri: Uri? = null,
    val text: String? = null,
    val titleHint: String? = null,
)

object SharedImportParser {

    fun parse(intent: Intent?): SharedImportPayload? {
        if (intent == null) return null
        val action = intent.action ?: return null
        val titleHint = (intent.getStringExtra(Intent.EXTRA_SUBJECT)
            ?: intent.getStringExtra(Intent.EXTRA_TITLE))
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        return when (action) {
            Intent.ACTION_SEND -> {
                val streamUri = readStreamUri(intent)
                    ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
                    ?: intent.data
                if (streamUri != null) {
                    SharedImportPayload(uri = streamUri, titleHint = titleHint)
                } else {
                    val sharedText = (intent.getStringExtra(Intent.EXTRA_TEXT)
                        ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString())
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                    sharedText?.let { SharedImportPayload(text = it, titleHint = titleHint) }
                }
            }
            Intent.ACTION_VIEW -> {
                intent.data?.let { SharedImportPayload(uri = it, titleHint = titleHint) }
            }
            else -> null
        }
    }

    @Suppress("DEPRECATION")
    private fun readStreamUri(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
}
