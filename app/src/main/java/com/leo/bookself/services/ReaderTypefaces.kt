package com.leo.bookself.services

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import java.io.File

/**
 * 字体加载（Android 侧）。分页的 StaticLayout 与正文 TextView 都必须拿到**同一个
 * Typeface 实例**（缓存按 id+bold 复用），这样 textSize/字距/行距之外的字体度量
 * 也逐项一致，页底才不会裁字。
 *
 * 这里同时负责「诚实」：实际加载了哪个文件、文件里真实的 family 名是什么，
 * 都从字体文件自身的 name 表读出，界面直接显示它，而不是照着选项名编一个。
 */
object ReaderTypefaces {

    private const val FONT_DIR = "fonts"

    data class Loaded(
        val plan: ReaderFontPlan,
        val typeface: Typeface,
        val faceName: String,
        val sourceLabel: String,
        val filePath: String?,
    ) {
        val isFallback: Boolean get() = plan.isFallback
    }

    private data class CacheKey(val id: String, val bold: Boolean)
    private val cache = HashMap<CacheKey, Loaded>()
    private val faceCache = HashMap<String, String>()

    fun clearCache() {
        cache.clear()
        faceCache.clear()
    }

    /** assets 里真实存在的字体文件 → 选项 id（声明内置但文件缺失时不会误报可用）。 */
    fun bundledIds(context: Context): Set<String> {
        val present = runCatching { context.assets.list(FONT_DIR).orEmpty().toSet() }.getOrDefault(emptySet())
        return ReaderFonts.options
            .filter { option -> option.assetPath?.substringAfterLast('/') in present }
            .map { it.id }
            .toSet()
    }

    /** filesDir/fonts 里用户导入过的字体 → 选项 id。 */
    fun importedIds(context: Context): Set<String> {
        val dir = File(context.filesDir, FONT_DIR)
        if (!dir.isDirectory) return emptySet()
        return ReaderFonts.options
            .filter { option -> option.importedFileName?.let { File(dir, it).isFile } == true }
            .map { it.id }
            .toSet()
    }

    fun planFor(context: Context, requestedId: String?): ReaderFontPlan =
        planReaderFont(requestedId, bundledIds(context), importedIds(context))

    fun plans(context: Context): Map<String, ReaderFontPlan> {
        val bundled = bundledIds(context)
        val imported = importedIds(context)
        return ReaderFonts.options.associate { it.id to planReaderFont(it.id, bundled, imported) }
    }

    fun importedFile(context: Context, option: ReaderFontOption): File? {
        val name = option.importedFileName ?: return null
        val file = File(File(context.filesDir, FONT_DIR), name)
        return file.takeIf { it.isFile }
    }

    fun load(context: Context, requestedId: String?, bold: Boolean): Loaded {
        val plan = planFor(context, requestedId)
        val key = CacheKey(plan.effectiveId, bold)
        cache[key]?.let { if (!it.isFallback) return it }
        val option = ReaderFonts.option(plan.effectiveId) ?: ReaderFonts.option(ReaderFonts.DEFAULT_ID)!!
        val base: Typeface = when (plan.source) {
            ReaderFontSource.Bundled -> Typeface.createFromAsset(context.assets, option.assetPath!!)
            ReaderFontSource.Imported -> {
                val file = importedFile(context, option)!!
                Typeface.createFromFile(file)
            }
            ReaderFontSource.SystemFamily, ReaderFontSource.SystemDefault ->
                Typeface.create(option.systemFamily ?: "sans-serif", Typeface.NORMAL)
        }
        val typeface = if (bold) Typeface.create(base, Typeface.BOLD) else base
        val filePath = when (plan.source) {
            ReaderFontSource.Bundled -> "asset://${option.assetPath}"
            ReaderFontSource.Imported -> importedFile(context, option)?.absolutePath
            else -> null
        }
        val faceName = when {
            plan.source == ReaderFontSource.Bundled ->
                faceNameOf { context.assets.open(option.assetPath!!).use { it.readBytes() } } ?: option.faceName
            plan.source == ReaderFontSource.Imported ->
                faceNameOf { (filePath?.let(::File) ?: error("missing")).readBytes() } ?: option.faceName
            else -> option.faceName
        }
        val loaded = Loaded(
            plan = plan,
            typeface = typeface,
            faceName = faceName,
            sourceLabel = when (plan.source) {
                ReaderFontSource.Bundled -> "内置字体文件"
                ReaderFontSource.Imported -> "已导入字体文件"
                ReaderFontSource.SystemFamily -> "系统字体族 ${option.systemFamily}"
                ReaderFontSource.SystemDefault -> "系统默认字体"
            },
            filePath = filePath,
        )
        cache[key] = loaded
        return loaded
    }

    sealed class ImportResult {
        data class Success(val familyName: String) : ImportResult()
        data class WrongFont(val familyName: String, val expected: String) : ImportResult()
        data class Failed(val message: String) : ImportResult()
    }

    /**
     * 导入用户自己已获授权的字体文件：先解析、再核对 family 名，最后才落盘。
     * 名字对不上就拒绝——不允许用别的字体冒充「仓耳今楷04」。
     */
    fun import(context: Context, uri: Uri, optionId: String): ImportResult {
        val option = ReaderFonts.option(optionId) ?: return ImportResult.Failed("未知字体选项")
        val target = option.importedFileName ?: return ImportResult.Failed("${option.label} 不支持导入")
        return runCatching {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: return ImportResult.Failed("读不到字体文件")
            if (bytes.size < 4096) return ImportResult.Failed("字体文件过小，不是有效字体")
            val info = FontNameTable.read(bytes)
            if (info.familyName.isBlank()) return ImportResult.Failed("字体文件缺少 name 表，无法核对")
            if (!ReaderFonts.matchesTargetFamily(optionId, info.familyName)) {
                return ImportResult.WrongFont(info.familyName, option.faceName)
            }
            val dir = File(context.filesDir, FONT_DIR).apply { mkdirs() }
            val file = File(dir, target)
            val temp = File(dir, "$target.tmp")
            temp.writeBytes(bytes)
            val probe = Typeface.createFromFile(temp)
            if (probe == null) return ImportResult.Failed("字体无法解析")
            if (!temp.renameTo(file)) {
                file.writeBytes(bytes)
                temp.delete()
            }
            clearCache()
            ImportResult.Success(info.familyName)
        }.getOrElse { error ->
            ImportResult.Failed(error.message ?: "导入失败")
        }
    }

    private inline fun faceNameOf(bytes: () -> ByteArray): String? = runCatching {
        val info = FontNameTable.read(bytes())
        info.familyName.ifBlank { info.fullName.ifBlank { null } }?.also { name ->
            faceCache[name] = name
        }
    }.getOrNull()
}
