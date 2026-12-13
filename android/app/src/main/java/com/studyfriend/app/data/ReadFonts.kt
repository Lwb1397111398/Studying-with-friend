package com.studyfriend.app.data

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import com.studyfriend.app.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale

/** 一个可选的阅读字体：内置的带 [resId]（随安装包），导入的带 [file]（本机 filesDir/fonts 下） */
data class ReadFontOption(
    val id: String,
    /** 选择时显示的名字 */
    val label: String,
    /** 一句说明，显示在字体行下方 */
    val description: String,
    val resId: Int? = null,
    val file: File? = null,
    val sizeBytes: Long = 0L,
) {
    val isSystem: Boolean get() = id == SettingsRepository.READ_FONT_DEFAULT
    val isImported: Boolean get() = id.startsWith(SettingsRepository.READ_FONT_IMPORTED_PREFIX)
}

/**
 * 阅读字体目录（2026-12-13 老板诉求「字体只有两种，可以增加」）。
 *
 * 两类来源：
 * - **内置**：随安装包走的 [builtin]——系统默认、霞鹜文楷、思源宋体。
 * - **导入**：老板从文件管理器里选进来的 `.ttf` / `.otf`，由 [import] 拷进
 *   `filesDir/fonts/`，文件名用文件内容的 SHA-256 前 16 位（同一个文件重复导入自动去重），
 *   显示名从字体文件内部读（[SfntNames]），读不出时叫「导入字体」。
 *
 * 导入的字体**只在本机**：不进备份 ZIP（字体文件动辄十几 MB），换机或恢复备份后要重新导入；
 * 那时设置里记的字体 id 找不到对应文件，界面自动回到系统字体，不会崩。
 */
object ReadFonts {

    /** 单个字体文件上限：中文全字库一般 10~25MB，超过 60MB 的多半不是给阅读用的 */
    const val MAX_IMPORT_BYTES = 60L * 1024 * 1024

    /** 最多导入几个：列表本身不该无限长 */
    const val MAX_IMPORTED_COUNT = 12

    /** 文件选择器放行的类型：各家文件管理器给 ttf/otf 报的 MIME 不统一，所以列全，
     *  最后兜一个通用二进制；选错了也没事，[import] 会按文件头校验 */
    val MIME_TYPES = arrayOf(
        "font/ttf",
        "font/otf",
        "application/x-font-ttf",
        "application/x-font-otf",
        "application/x-font-typetype",
        "application/font-sfnt",
        "application/octet-stream",
    )

    private const val DIR_NAME = "fonts"
    private const val HASH_LEN = 16
    private const val NAME_SUFFIX = ".name"
    private val HASH_FORMAT = Regex("^[0-9a-f]{$HASH_LEN}$")
    private val IMPORTED_ID = Regex("^${Regex.escape(SettingsRepository.READ_FONT_IMPORTED_PREFIX)}[0-9a-f]{$HASH_LEN}$")

    /** 内置字体（顺序即界面上的顺序） */
    fun builtin(): List<ReadFontOption> = listOf(
        ReadFontOption(
            id = SettingsRepository.READ_FONT_DEFAULT,
            label = "系统默认",
            description = "跟随设备自带字体",
        ),
        ReadFontOption(
            id = SettingsRepository.READ_FONT_LXGW,
            label = "霞鹜文楷",
            description = "楷体风格的开源字体（OFL 许可），笔画柔和，读起来像纸书",
            resId = R.font.lxgw_wenkai_lite_regular,
        ),
        ReadFontOption(
            id = SettingsRepository.READ_FONT_SOURCE_HAN_SERIF,
            label = "思源宋体",
            description = "Adobe 与 Google 联合出品的开源宋体（OFL 许可），横细竖粗，适合长篇正文",
            resId = R.font.source_han_serif_cn_regular,
        ),
    )

    /** 本机导入的字体，按导入先后排列（临时文件 `.part`、显示名 `.name` 不算） */
    fun imported(context: Context): List<ReadFontOption> {
        val dir = dir(context)
        val files = dir.listFiles { f: File ->
            f.isFile && f.extension.lowercase(Locale.ROOT) in setOf("ttf", "otf") && HASH_FORMAT.matches(f.nameWithoutExtension)
        }?.toList().orEmpty()
        return files.sortedBy { it.lastModified() }.map { f ->
            val hash = f.nameWithoutExtension
            ReadFontOption(
                id = importedId(hash),
                label = File(dir, hash + NAME_SUFFIX).takeIf { it.isFile }
                    ?.readText()?.trim()?.takeIf { it.isNotBlank() }?.take(24) ?: FALLBACK_LABEL,
                description = "本机导入的字体文件（%.1f MB）".format(Locale.ROOT, f.length() / 1024f / 1024f),
                file = f,
                sizeBytes = f.length(),
            )
        }
    }

    /** 全部可选项 = 内置 + 导入；导入字体重名时给后面的加序号，免得两个胶囊长得一模一样 */
    fun all(context: Context): List<ReadFontOption> {
        val imported = imported(context)
        val counts = imported.groupingBy { it.label }.eachCount()
        val seen = HashMap<String, Int>()
        val disambiguated = imported.map { f ->
            if ((counts[f.label] ?: 0) <= 1) {
                f
            } else {
                val n = (seen[f.label] ?: 0) + 1
                seen[f.label] = n
                f.copy(label = "${f.label} $n")
            }
        }
        return builtin() + disambiguated
    }

    fun find(context: Context, id: String): ReadFontOption? = all(context).firstOrNull { it.id == id }

    sealed class ImportResult {
        class Ok(val font: ReadFontOption, val alreadyExisted: Boolean) : ImportResult()
        class Rejected(val reason: String) : ImportResult()
    }

    /**
     * 把用户选中的字体文件导入本机。先拷到临时文件，过三道检查再改名落位：
     * ①大小不超 [MAX_IMPORT_BYTES]；②文件头是字体且关键表齐全（[SfntNames.validate]）；
     * ③系统真能把它当字体加载（[systemCanLoad]——坏字体如果拖到排版时才暴露会直接崩）。
     */
    suspend fun import(
        context: Context,
        uri: Uri,
        systemCanLoad: (File) -> Boolean = ::systemCanLoad,
    ): ImportResult = withContext(Dispatchers.IO) {
        val dir = dir(context).apply { mkdirs() }
        val staged = File(dir, ".import-${System.nanoTime()}.part")
        try {
            val hash = try {
                context.contentResolver.openInputStream(uri)?.use { copyAndHash(it, staged) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TooLargeException) {
                return@withContext ImportResult.Rejected("这个文件超过 60 MB，不像是在阅读时用的字体")
            } catch (e: Exception) {
                null
            } ?: return@withContext ImportResult.Rejected("读不到这个文件，换一个再试")

            SfntNames.validate(staged)?.let { reason ->
                return@withContext ImportResult.Rejected(reason)
            }
            val target = File(dir, hash + if (SfntNames.isCff(staged)) ".otf" else ".ttf")
            val existing = target.takeIf { it.isFile }
            if (existing != null) {
                // 内容完全一样：不重复存，直接把已有的那个交回去
                return@withContext ImportResult.Ok(
                    imported(context).firstOrNull { it.file == existing } ?: describe(existing, hash, FALLBACK_LABEL),
                    alreadyExisted = true,
                )
            }
            if (imported(context).size >= MAX_IMPORTED_COUNT) {
                return@withContext ImportResult.Rejected("最多导入 $MAX_IMPORTED_COUNT 个字体，先删掉不用的再导")
            }
            if (!systemCanLoad(staged)) {
                return@withContext ImportResult.Rejected("系统打不开这个字体文件（可能已损坏，或格式太特殊）")
            }
            if (!staged.renameTo(target)) {
                staged.copyTo(target, overwrite = true)
            }
            val name = SfntNames.familyName(target)
            File(dir, hash + NAME_SUFFIX).writeText(name ?: "")
            ImportResult.Ok(
                imported(context).firstOrNull { it.file == target } ?: describe(target, hash, name ?: FALLBACK_LABEL),
                alreadyExisted = false,
            )
        } finally {
            staged.delete()
        }
    }

    /** 删除一个导入的字体（字体文件 + 显示名）；不是导入字体的 id 直接返回 false */
    fun delete(context: Context, id: String): Boolean {
        if (!IMPORTED_ID.matches(id)) return false
        val hash = id.removePrefix(SettingsRepository.READ_FONT_IMPORTED_PREFIX)
        val dir = dir(context)
        var removed = false
        for (name in listOf("$hash.ttf", "$hash.otf", "$hash$NAME_SUFFIX")) {
            val f = File(dir, name)
            if (f.exists()) removed = f.delete() || removed
        }
        return removed
    }

    private class TooLargeException : IOException()

    /** 逐块拷贝并算 SHA-256，返回前 16 位十六进制 */
    private fun copyAndHash(input: InputStream, target: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        target.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > MAX_IMPORT_BYTES) throw TooLargeException()
                digest.update(buf, 0, n)
                out.write(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }.take(HASH_LEN)
    }

    private fun describe(file: File, hash: String, label: String) = ReadFontOption(
        id = importedId(hash),
        label = label,
        description = "本机导入的字体文件",
        file = file,
        sizeBytes = file.length(),
    )

    private fun systemCanLoad(file: File): Boolean =
        runCatching { Typeface.Builder(file).build() != null }.getOrDefault(false)

    private fun dir(context: Context): File = File(context.filesDir, DIR_NAME)

    private fun importedId(hash: String) = SettingsRepository.READ_FONT_IMPORTED_PREFIX + hash

    private const val FALLBACK_LABEL = "导入字体"
}

/**
 * 读 TrueType / OpenType 字体文件里的 `name` 表（文件内部记着「这字体叫什么」）。
 * 只看文件头和表目录，不加载字形——给导入字体起显示名、以及导入前校验用。
 */
object SfntNames {

    private const val NOT_FONT = "这不是字体文件（只支持 .ttf 和 .otf）"
    private const val TRUNCATED = "这个文件不完整，可能没下载完"
    private const val BROKEN = "这个字体文件的目录损坏，系统用不了"

    /** 认得的文件头：0x00010000 = TrueType、OTTO = OpenType(CFF)、true/typ1 = 旧式写法 */
    private val PLAIN_MAGIC = setOf(0x00010000, 0x4F54544F, 0x74727565, 0x74797031)
    private const val TTC_MAGIC = 0x74746366
    private const val OTTO_MAGIC = 0x4F54544F
    private const val NAME_FAMILY = 1
    private const val NAME_TYPOGRAPHIC_FAMILY = 16

    /** 简体中文优先，其次其它中文区，再英文 */
    private val LANG_PRIORITY = listOf(0x0804, 0x0404, 0x0C04, 0x1004, 0x1404, 0x0409)

    private class NameRecord(val platformId: Int, val languageId: Int, val nameId: Int, val length: Int, val offset: Int)

    /**
     * 校验是不是一份结构完整的字体文件。返回 null = 可用；否则是一句给老板看的原因。
     * 只看文件头与表目录——目的是挡住「选错文件」和「下了一半的文件」。
     */
    fun validate(file: File): String? {
        if (!file.isFile || file.length() < 28) return NOT_FONT
        return try {
            RandomAccessFile(file, "r").use { r -> validateOpen(r, file.length()) }
        } catch (e: IOException) {
            "读不到这个文件，换一个再试"
        } catch (e: RuntimeException) {
            BROKEN
        }
    }

    private fun validateOpen(r: RandomAccessFile, length: Long): String? {
        val base = when (val off = fontOffset(r)) {
            -1L -> return NOT_FONT
            -2L -> return TRUNCATED
            else -> off
        }
        val numTables = u16(r, base + 4)
        if (numTables == 0 || numTables > 4096) return BROKEN
        val tags = HashSet<String>()
        for (i in 0 until numTables) {
            val rec = base + 12 + 16L * i
            val tag = ascii(r, rec, 4) ?: return TRUNCATED
            val off = u32(r, rec + 8)
            val len = u32(r, rec + 12)
            if (off < 0 || len < 0 || off + len > length) return TRUNCATED
            tags += tag
        }
        return if (listOf("cmap", "head", "maxp", "name").all { it in tags }) null else NOT_FONT
    }

    /** 字体内部的名字：优先中文名，其次英文名；读不出返回 null */
    fun familyName(file: File): String? {
        val names = readNames(file) ?: return null
        for (nameId in listOf(NAME_TYPOGRAPHIC_FAMILY, NAME_FAMILY)) {
            for (lang in LANG_PRIORITY) {
                names.firstOrNull { it.nameId == nameId && it.languageId == lang }?.let { text(file, it) }?.let { return it }
            }
            names.firstOrNull { it.nameId == nameId }?.let { text(file, it) }?.let { return it }
        }
        return null
    }

    /** 是 OpenType（CFF 轮廓，扩展名 .otf）还是 TrueType 轮廓（.ttf） */
    fun isCff(file: File): Boolean = try {
        RandomAccessFile(file, "r").use { r -> fontOffset(r) >= 0 && u32(r, fontOffset(r).coerceAtLeast(0)) == OTTO_MAGIC }
    } catch (e: IOException) {
        false
    } catch (e: RuntimeException) {
        false
    }

    /** -1 = 文件头不认识；-2 = 认识但被截断；其余 = 第一个字体的表目录起点 */
    private fun fontOffset(r: RandomAccessFile): Long {
        val magic = try {
            u32(r, 0)
        } catch (e: IOException) {
            return -2L
        }
        if (magic in PLAIN_MAGIC) return 0L
        if (magic != TTC_MAGIC) return -1L
        val first = u32(r, 12)
        return if (first < 0 || first >= r.length()) -2L else first.toLong()
    }

    private fun readNames(file: File): List<NameRecord>? = try {
        RandomAccessFile(file, "r").use { r ->
            val base = fontOffset(r)
            if (base < 0) return@use null
            val nameStart = tableStart(r, base, "name") ?: return@use null
            if (nameStart + 6 > r.length()) return@use null
            val count = u16(r, nameStart + 2)
            if (count > 4096) return@use null
            (0 until count).mapNotNull { i ->
                val rec = nameStart + 6 + 12L * i
                if (rec + 12 > r.length()) return@mapNotNull null
                val platformId = u16(r, rec)
                NameRecord(
                    platformId,
                    u16(r, rec + 4),
                    u16(r, rec + 6),
                    u16(r, rec + 8),
                    u16(r, rec + 10),
                )
            }
        }
    } catch (e: IOException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    /** 把一条 name 记录解成文字：Windows / Unicode 平台是 UTF-16 大端，Mac 平台是 Latin-1 */
    private fun text(file: File, rec: NameRecord): String? {
        if (rec.length <= 0) return null
        return try {
            RandomAccessFile(file, "r").use { r ->
                val base = fontOffset(r)
                val nameStart = tableStart(r, base, "name") ?: return@use null
                val strings = nameStart + u16(r, nameStart + 4)
                val from = strings + rec.offset
                if (from + rec.length > r.length()) return@use null
                val bytes = ByteArray(rec.length)
                r.seek(from)
                r.readFully(bytes)
                when (rec.platformId) {
                    0, 3 -> String(bytes, Charsets.UTF_16BE)
                    1 -> String(bytes, Charsets.ISO_8859_1)
                    else -> null
                }?.let { clean(it) }
            }
        } catch (e: IOException) {
            null
        } catch (e: RuntimeException) {
            null
        }
    }

    private fun tableStart(r: RandomAccessFile, base: Long, tag: String): Long? {
        val numTables = u16(r, base + 4)
        if (numTables == 0 || numTables > 4096) return null
        for (i in 0 until numTables) {
            val rec = base + 12 + 16L * i
            if (ascii(r, rec, 4) == tag) return u32(r, rec + 8).toLong() and 0xFFFFFFFFL
        }
        return null
    }

    /** 去掉版权、商标符号与首尾空白；清完为空返回 null */
    private fun clean(s: String): String? = s.replace(Regex("[©™]"), "").trim().take(24).ifBlank { null }

    private fun u16(r: RandomAccessFile, at: Long): Int {
        r.seek(at)
        return r.readUnsignedShort()
    }

    private fun u32(r: RandomAccessFile, at: Long): Int {
        r.seek(at)
        return r.readInt()
    }

    private fun ascii(r: RandomAccessFile, at: Long, len: Int): String? {
        r.seek(at)
        val bytes = ByteArray(len)
        if (r.read(bytes) < len) return null
        return String(bytes, Charsets.ISO_8859_1)
    }
}
