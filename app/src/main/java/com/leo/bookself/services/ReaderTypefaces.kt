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

    /**
     * 旧版固定项曾把用户导入的文件存成这个文件名。升级后通用「导入字体」读不到
     * imported.ttf 时继续认它，老用户已导入的字体不会因为目录项移除而失效。
     */
    private val LEGACY_IMPORTED_FILES = mapOf(
        ReaderFonts.ImportedId to listOf("tsanger-jinkai04.ttf"),
    )

    /** 旧导入文件候选（测试与迁移排查用；仍由 [importedFileFor] 按实际文件判断）。 */
    internal fun legacyImportedFileNames(optionId: String): List<String> =
        LEGACY_IMPORTED_FILES[optionId].orEmpty()

    data class Loaded(
        val plan: ReaderFontPlan,
        val typeface: Typeface,
        val faceName: String,
        val sourceLabel: String,
        val filePath: String?,
    ) {
        val isFallback: Boolean get() = plan.isFallback
    }

    private val cache = HashMap<String, Loaded>()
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
            .filter { option -> importedFileFor(dir, option) != null }
            .map { it.id }
            .toSet()
    }

    internal fun importedFileFor(dir: File, option: ReaderFontOption): File? {
        val names = buildList {
            option.importedFileName?.let(::add)
            addAll(LEGACY_IMPORTED_FILES[option.id].orEmpty())
        }
        return names.map { File(dir, it) }.firstOrNull { it.isFile }
    }

    fun planFor(context: Context, requestedId: String?): ReaderFontPlan =
        planReaderFont(requestedId, bundledIds(context), importedIds(context))

    fun plans(context: Context): Map<String, ReaderFontPlan> {
        val bundled = bundledIds(context)
        val imported = importedIds(context)
        return ReaderFonts.options.associate { it.id to planReaderFont(it.id, bundled, imported) }
    }

    fun importedFile(context: Context, option: ReaderFontOption): File? =
        importedFileFor(File(context.filesDir, FONT_DIR), option)

    fun load(context: Context, requestedId: String?, bold: Boolean): Loaded =
        load(context, requestedId, bold, fallbackAllowed = true)

    private fun load(context: Context, requestedId: String?, bold: Boolean, fallbackAllowed: Boolean): Loaded {
        val plan = planFor(context, requestedId)
        // 缓存键含 requestedId / effectiveId / 来源 / fallback 原因（P2-4）：
        // 导入项回退 system 时不会复用显式 system 的旧缓存，unavailableReason 不会再被吞。
        val key = readerFontLoadCacheKey(plan, bold)
        cache[key]?.let { return it }
        val option = ReaderFonts.option(plan.effectiveId) ?: ReaderFonts.option(ReaderFonts.DEFAULT_ID)!!
        val imported = if (plan.source == ReaderFontSource.Imported) importedFile(context, option) else null
        if (plan.source == ReaderFontSource.Imported && imported == null) {
            // `importedIds()` 与 `importedFile()` 之间存在 TOCTOU：字体文件被清缓存 / 迁移
            // 删掉后，原来的 `!!` 会在开书瞬间抛 NPE。退回默认字体重来一次；默认字体
            // 文件也缺时直接用系统字体，绝不因为一个可选装饰崩掉阅读页。
            val fallbackReason = "导入字体文件已丢失，已用系统字体"
            if (fallbackAllowed) {
                val fallback = load(context, ReaderFonts.DEFAULT_ID, bold, fallbackAllowed = false)
                val loaded = fallback.copy(
                    plan = fallbackFontPlan(plan, fallbackReason),
                    faceName = fallback.faceName,
                    sourceLabel = "已回退系统字体",
                    filePath = null,
                )
                cache[key] = loaded
                return loaded
            }
            return systemFallbackLoaded(plan, fallbackReason, bold).also { cache[key] = it }
        }
        val base: Typeface = when (plan.source) {
            ReaderFontSource.Bundled -> {
                // 12.7MB 字体文件损坏 / 解析时低内存会抛异常；这里必须兜住，
                // 回退系统字体并给可见原因，不许让异常冒到阅读页（P2-3）。
                val attempt = loadTypeface {
                    Typeface.createFromAsset(context.assets, option.assetPath!!)
                }
                attempt.getOrNull() ?: return systemFallbackLoaded(
                    plan,
                    loadFailureReason("内置字体「${option.label}」加载失败", attempt.exceptionOrNull()),
                    bold,
                ).also { cache[key] = it }
            }
            ReaderFontSource.Imported -> {
                val attempt = loadTypeface { Typeface.createFromFile(imported!!) }
                attempt.getOrNull() ?: return systemFallbackLoaded(
                    plan,
                    loadFailureReason("导入字体文件解析失败", attempt.exceptionOrNull()),
                    bold,
                ).also { cache[key] = it }
            }
            ReaderFontSource.SystemFamily, ReaderFontSource.SystemDefault ->
                Typeface.create(option.systemFamily ?: "sans-serif", Typeface.NORMAL)
        }
        val typeface = if (bold) Typeface.create(base, Typeface.BOLD) else base
        val filePath = when (plan.source) {
            ReaderFontSource.Bundled -> "asset://${option.assetPath}"
            ReaderFontSource.Imported -> imported?.absolutePath
            else -> null
        }
        val faceName = when {
            plan.source == ReaderFontSource.Bundled ->
                faceNameOf { context.assets.open(option.assetPath!!).use { it.readBytes() } } ?: option.faceName
            // 真实 family 只供日志/调试；主界面导入项统一显示「导入字体（已导入）」。
            plan.source == ReaderFontSource.Imported ->
                faceNameOf { imported!!.readBytes() } ?: option.faceName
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

    /** 字体解析兜底：createFromAsset / createFromFile 抛异常（损坏、低内存）不许冒到阅读页。 */
    internal fun loadTypeface(loader: () -> Typeface): Result<Typeface> = runCatching(loader)

    private fun loadFailureReason(prefix: String, error: Throwable?): String {
        val detail = error?.message?.takeIf { it.isNotBlank() }
        return if (detail == null) "$prefix，已用系统字体" else "$prefix：$detail，已用系统字体"
    }

    private fun systemFallbackLoaded(plan: ReaderFontPlan, reason: String, bold: Boolean): Loaded = Loaded(
        plan = fallbackFontPlan(plan, reason),
        typeface = if (bold) Typeface.create("sans-serif", Typeface.BOLD) else Typeface.SANS_SERIF,
        faceName = "系统默认字体",
        sourceLabel = "已回退系统字体",
        filePath = null,
    )

    sealed class ImportResult {
        data class Success(val familyName: String) : ImportResult()
        data class WrongFont(val familyName: String, val expected: String) : ImportResult()
        data class Failed(val message: String) : ImportResult()
    }

    /**
     * 导入用户自己提供的字体文件：先解析、再核对 family 名，最后才落盘。
     * 通用「导入字体」不限定 family；固定项（如内置字体的同名补充）名字对不上就拒绝。
     */
    fun import(context: Context, uri: Uri, optionId: String): ImportResult {
        val option = ReaderFonts.option(optionId) ?: return ImportResult.Failed("未知字体选项")
        val target = option.importedFileName ?: return ImportResult.Failed("${option.label} 不支持导入")
        return runCatching {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: return ImportResult.Failed("读不到字体文件")
            if (bytes.size < 4096) return ImportResult.Failed("字体文件过小，不是有效字体")
            if (!isSupportedFontFormat(bytes)) {
                return ImportResult.Failed("不支持这个字体格式，请选 TTF / OTF / TTC（字体集合）")
            }
            val info = FontNameTable.read(bytes)
            if (info.familyName.isBlank()) return ImportResult.Failed("字体文件缺少 name 表，无法核对")
            if (!ReaderFonts.matchesTargetFamily(optionId, info.familyName)) {
                return ImportResult.WrongFont(info.familyName, option.faceName)
            }
            val dir = File(context.filesDir, FONT_DIR).apply { mkdirs() }
            val committed = commitImportedFont(dir, target, bytes) { temp ->
                runCatching { Typeface.createFromFile(temp) }.getOrNull() != null
            }
            if (!committed) {
                return ImportResult.Failed("字体无法解析（Android 只支持 TTF/OTF/TTC 字面）")
            }
            clearCache()
            ImportResult.Success(info.familyName)
        }.getOrElse { error ->
            ImportResult.Failed(error.message ?: "导入失败")
        }
    }

    /**
     * 导入落盘：先写 `<target>.tmp` 并校验，通过后 rename 覆盖目标文件。
     * 任何失败路径（校验不通过、rename 失败后回写失败、写盘异常）都在 finally 删除
     * 临时文件，避免反复选坏字体在 filesDir 残留最大 12MB 的 imported.ttf.tmp（P2-10）。
     * @return 校验是否通过并完成落盘。
     */
    internal fun commitImportedFont(
        dir: File,
        targetName: String,
        bytes: ByteArray,
        validate: (File) -> Boolean,
    ): Boolean {
        val file = File(dir, targetName)
        val temp = File(dir, "$targetName.tmp")
        return try {
            temp.writeBytes(bytes)
            if (!validate(temp)) return false
            // rename 在同一目录内是原子的；极少数文件系统失败时回退为整文件覆盖写。
            if (!temp.renameTo(file)) {
                file.writeBytes(bytes)
            }
            true
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /**
     * Android `Typeface.createFromFile` 真正认得的是 SFNT 容器：TrueType/OpenType
     * （`0x00010000` / `OTTO` / `true` / `typ1`）与字体集合（`ttcf`）。
     * 文件扩展名不可靠（.ttf 也可能是坏文件，.otf/.ttc 也能直接读），所以按内容头判定；
     * WOFF/WOFF2 不在支持范围，直接给出可理解的失败文案。
     */
    private fun isSupportedFontFormat(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val tag = String(bytes.copyOfRange(0, 4), Charsets.US_ASCII)
        if (tag == "OTTO" || tag == "ttcf" || tag == "true" || tag == "typ1") return true
        return bytes[0].toInt() == 0 && bytes[1].toInt() == 1 && bytes[2].toInt() == 0 && bytes[3].toInt() == 0
    }

    private inline fun faceNameOf(bytes: () -> ByteArray): String? = runCatching {
        val info = FontNameTable.read(bytes())
        info.familyName.ifBlank { info.fullName.ifBlank { null } }?.also { name ->
            faceCache[name] = name
        }
    }.getOrNull()
}
