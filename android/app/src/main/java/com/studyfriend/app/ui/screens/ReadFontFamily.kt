package com.studyfriend.app.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.studyfriend.app.data.ReadFontOption
import com.studyfriend.app.data.ReadFonts
import kotlinx.coroutines.delay

/** 阅读字体的当前选择与全部可选项（内置 + 本机导入的） */
data class ReadFontSelection(
    val selected: ReadFontOption? = null,
    val options: List<ReadFontOption> = emptyList(),
) {
    /** 界面上高亮哪个字体；还没读出来或选的是系统字体时都是系统默认 */
    val selectedId: String get() = selected?.id ?: com.studyfriend.app.data.SettingsRepository.READ_FONT_DEFAULT
}

/** 导入字体后的结果提示：成功（或被拒绝的原因） */
data class ReadFontMessage(val text: String, val isError: Boolean = false)

/**
 * 字体选项 → 排版用的字族。系统默认、或字体文件已经不在了，都返回 null = 跟随系统字体。
 * 只构造对象、不读盘：真正的字体文件在第一次排版时才加载，所以这里放在主线程也没负担。
 */
internal fun readFontFamilyOf(option: ReadFontOption?): FontFamily? = when {
    option == null || option.isSystem -> null
    option.resId != null -> FontFamily(Font(option.resId))
    option.file != null -> FontFamily(Font(option.file))
    else -> null
}

/**
 * 「阅读字体」选择行（2026-12-13 字体扩充）：一行胶囊列出内置与本机导入的全部字体，
 * 末尾是「导入字体」。选中哪个，那个胶囊的名字就用它自己的字体写出来（所见即所得）；
 * 没选中的胶囊一律系统字体——不然一打开弹层就要把每个十几 MB 的字体文件都加载一遍。
 *
 * 横向列表用 LazyRow 而不是普通 Row：只组合屏幕里看得见的胶囊。
 */
@Composable
internal fun ReadFontPicker(
    selectedId: String,
    options: List<ReadFontOption>,
    selectedFamily: FontFamily?,
    onSelect: (String) -> Unit,
    onImportUri: (Uri) -> Unit,
    onDelete: (String) -> Unit,
    message: ReadFontMessage?,
    onMessageShown: () -> Unit,
) {
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportUri(uri)
    }
    LazyRow(
        modifier = Modifier
            .fillMaxWidth()
            // 弹层整体是纵向滚动的 Column，高度没有上界；横向列表必须给定高度才知道自己多高
            .height(56.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(options, key = { it.id }) { option ->
            val selected = option.id == selectedId
            FilterChip(
                selected = selected,
                onClick = { onSelect(option.id) },
                label = {
                    Text(option.label, fontFamily = if (selected) selectedFamily else null, maxLines = 1)
                },
            )
        }
        item(key = "import") {
            FilterChip(
                selected = false,
                onClick = { importLauncher.launch(ReadFonts.MIME_TYPES) },
                label = { Text("导入字体") },
                leadingIcon = {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                },
            )
        }
    }

    val current = options.firstOrNull { it.id == selectedId }
    if (current != null) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                current.description,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            // 只有导入的字体才能移除；内置的随安装包走
            if (current.isImported) {
                TextButton(
                    onClick = { onDelete(current.id) },
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    Text("移除", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    if (options.any { it.isImported }) {
        Text(
            "导入的字体只保存在本机，换机或恢复备份后需要重新导入",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (message != null) {
        val failed = message.isError
        Text(
            message.text,
            style = MaterialTheme.typography.labelSmall,
            color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
        // 提示自己消失：失败原因多留几秒，够看清是哪里不对
        LaunchedEffect(message) {
            delay(if (failed) 8_000 else 4_000)
            onMessageShown()
        }
    }
}
