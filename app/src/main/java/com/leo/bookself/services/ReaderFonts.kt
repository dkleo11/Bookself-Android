package com.leo.bookself.services

/**
 * 阅读字体目录（纯逻辑，不依赖 Android，可直接 JVM 单测）。
 *
 * 设计原则：**字体的来源必须说得清**。每个选项要么有内置资源文件、要么有用户导入的
 * 落盘文件、要么明确是系统字体族；缺字体时返回「回退到系统字体 + 原因」，
 * 绝不允许拿别的字体渲染却显示一个并不存在的字体名。
 *
 * 许可事实（2026-12 核对字体文件自身的 name 表）：
 *  - 楷体 → 霞鹜文楷轻便版 LXGW WenKai Lite（SIL OFL 1.1，fsType=0 允许嵌入），
 *    随构建内置；name ID 13 写明 "licensed under the SIL Open Font License, Version 1.1"。
 *  - 圆体 → 寒蝉圆黑体 Chill Round Gothic Regular（SIL OFL 1.1，fsType=0 允许嵌入），
 *    来自 github.com/Warren2060/ChillRoundGothic 的 v3.750 发布，随构建内置。
 *  - 旧版的商业楷体固定项已移除（该字体从未随构建分发，只能由用户自行导入）。
 *    旧偏好 id 统一解析到通用「导入字体」，不再在字体列表里显示固定项。
 */
enum class ReaderFontSource { Bundled, Imported, SystemFamily, SystemDefault }

data class ReaderFontOption(
    val id: String,
    val label: String,
    /** 字体文件里真实的 family 名（从 name 表读出，不是编的）。 */
    val faceName: String,
    /** 面板上的一句话说明：实际用的是哪一款字体。 */
    val detail: String,
    val licenseName: String,
    val licenseNote: String,
    val assetPath: String? = null,
    val importedFileName: String? = null,
    val systemFamily: String? = null,
    val bundledInBuild: Boolean = false,
    /** 导入校验用：字体 family 名里必须命中的特征词，防止导入别的字体冒充。 */
    val familyTokens: List<String> = emptyList(),
)

/** 字体文件 name / OS-2 表里的可核对信息。 */
data class FontFaceInfo(
    val familyName: String,
    val fullName: String,
    val licenseText: String,
    val embeddable: Boolean,
    val fsType: Int,
)

/** 一次解析结果：请求的字体 id、实际生效的 id、来源、以及不可用时的原因。 */
data class ReaderFontPlan(
    val requestedId: String,
    val effectiveId: String,
    val source: ReaderFontSource,
    val unavailableReason: String? = null,
) {
    val isFallback: Boolean get() = unavailableReason != null
}

object ReaderFonts {
    const val PREF_KEY = "bookself.reader.customFont"
    const val FONT_SIZE_PREF_KEY = "bookself.reader.fontSize"
    const val LINE_HEIGHT_PREF_KEY = "bookself.reader.lineHeight"

    const val SystemId = "system"
    const val SongtiId = "songti"
    const val KaitiId = "kaiti"
    const val PingfangId = "pingfang"
    const val YuantiId = "yuanti"

    /** 通用「导入字体」入口：不绑定任何商业字体名，用户导入什么就用什么。 */
    const val ImportedId = "imported"

    /** 导入项在主界面的统一显示名；真实 family 只允许出现在日志/调试。 */
    const val IMPORTED_LABEL = "导入字体"
    const val IMPORTED_DISPLAY_NAME = "导入字体（已导入）"

    /**
     * 旧版偏好 id：只用于旧别名解析兼容，目录里已没有这个固定项。
     * 新代码一律用 [ImportedId]；不要再拿它做目录查询或界面文案。
     */
    @Deprecated("旧版固定项已移除，仅保留旧别名解析；新代码请用 ImportedId。")
    const val CangerJinkai04Id = "cangerJinkai04"

    const val DEFAULT_ID = SystemId
    const val DEFAULT_FONT_SIZE = 20f
    const val MIN_FONT_SIZE = 14f
    const val MAX_FONT_SIZE = 32f

    /** 旧版本 / iOS 侧的别名口径，迁移时不能丢用户已选的字。 */
    private val legacyAliases = mapOf(
        "serif" to SongtiId,
        "sans" to SystemId,
        "sans-serif" to SystemId,
        "kaishu" to KaitiId,
        "kai" to KaitiId,
        // 旧版固定项（用户可能已导入过自己的授权文件）：解析到通用导入字体，
        // 文件存在就继续用，不存在则回退系统字体并给出原因，绝不崩。
        "cangerjinkai04" to ImportedId,
        "cangerjinkai04-w02" to ImportedId,
        "tsangerjinkai04" to ImportedId,
        "tsangerjinkai04-w02" to ImportedId,
    )

    val options: List<ReaderFontOption> = listOf(
        ReaderFontOption(
            id = SystemId,
            label = "系统",
            faceName = "sans-serif",
            detail = "Android 系统默认（Noto Sans CJK）",
            licenseName = "系统字体",
            licenseNote = "随设备提供，不随应用分发。",
            systemFamily = "sans-serif",
        ),
        ReaderFontOption(
            id = SongtiId,
            label = "宋体",
            faceName = "serif",
            detail = "系统衬线体（Noto Serif CJK）",
            licenseName = "系统字体",
            licenseNote = "随设备提供，不随应用分发。",
            systemFamily = "serif",
        ),
        ReaderFontOption(
            id = KaitiId,
            label = "楷体",
            faceName = "LXGW WenKai Lite",
            detail = "霞鹜文楷轻便版 · 内置",
            licenseName = "SIL OFL 1.1",
            licenseNote = "霞鹜文楷轻便版按 SIL Open Font License 1.1 发布，允许随应用内置分发；" +
                "文件 name 表已声明该许可，fsType=0（可嵌入）。",
            assetPath = "fonts/LXGWWenKaiLite-Regular.ttf",
            bundledInBuild = true,
            familyTokens = listOf("LXGW WenKai", "霞鹜文楷", "霞鶩文楷"),
        ),
        ReaderFontOption(
            id = PingfangId,
            label = "苹方",
            faceName = "sans-serif",
            detail = "Android 无苹方，使用系统无衬线体",
            licenseName = "系统字体",
            licenseNote = "iOS 专用字体，Android 上按 PARITY 约定降级为系统无衬线体。",
            systemFamily = "sans-serif",
        ),
        ReaderFontOption(
            id = YuantiId,
            label = "圆体",
            faceName = "Chill Round Gothic",
            detail = "寒蝉圆黑体 Regular · 内置",
            licenseName = "SIL OFL 1.1",
            licenseNote = "寒蝉圆黑体（Chill Round Gothic）按 SIL Open Font License 1.1 发布，" +
                "允许随应用内置分发；文件 name 表声明 OFL 1.1，fsType=0（可嵌入）。",
            assetPath = "fonts/ChillRoundGothic-Regular.ttf",
            bundledInBuild = true,
            familyTokens = listOf("Chill Round Gothic", "寒蝉圆黑体", "寒蟬圓黑體"),
        ),
        ReaderFontOption(
            id = ImportedId,
            label = IMPORTED_LABEL,
            faceName = "导入的字体文件",
            detail = "从设备文件导入 TTF / OTF / TTC",
            licenseName = "用户自备字体",
            licenseNote = "字体文件由用户自行提供并自行确认许可；应用只读取文件里的 name 表核对，" +
                "不随构建分发任何第三方字体文件。",
            importedFileName = "imported.ttf",
            bundledInBuild = false,
        ),
    )

    /**
     * 导入项的展示名。`index` 预留给将来的多个导入槽（「导入字体 N（已导入）」）。
     * 无论底层文件真实的 family 是什么（包括老用户保留的 tsanger-jinkai04.ttf），
     * 主界面都只显示这个通用名，真实 family 只允许进日志/调试。
     */
    fun importedDisplayName(index: Int? = null): String =
        if (index == null) IMPORTED_DISPLAY_NAME else "$IMPORTED_LABEL $index（已导入）"

    /**
     * 「当前生效字体」的主界面标签：只要请求的是导入项（含旧别名），就固定显示通用名；
     * 非导入项返回 null，由调用方继续显示 option 的 faceName + source。
     * 导入文件缺失/解析失败时明确显示不可用，绝不把真实 family 带进主界面。
     */
    fun importedDisplayLabel(plan: ReaderFontPlan, index: Int? = null): String? {
        val requested = normalizeId(plan.requestedId)
        if (plan.effectiveId != ImportedId && requested != ImportedId) return null
        return if (plan.effectiveId == ImportedId) {
            importedDisplayName(index)
        } else {
            "$IMPORTED_LABEL（不可用，已用系统字体）"
        }
    }

    /**
     * 某个字体 chip 实际该读的 plan：选中字体的**实际加载结果**优先于目录的
     * 「文件存在」判断。内置字体文件存在但 createFromAsset 解析失败时，`plans()`
     * 仍会说可用，必须用 `Loaded.plan.isFallback` 覆盖该字体的 chip，避免
     * 「当前使用」与「当前：系统默认字体（已回退系统字体）」同屏矛盾。
     */
    internal fun fontChipPlan(
        optionId: String,
        plans: Map<String, ReaderFontPlan>,
        applied: ReaderFontPlan,
    ): ReaderFontPlan? =
        if (applied.isFallback && normalizeId(applied.requestedId) == optionId) applied
        else plans[optionId]

    fun option(id: String?): ReaderFontOption? {
        val key = id?.trim().orEmpty()
        if (key.isEmpty()) return null
        return options.firstOrNull { it.id.equals(key, ignoreCase = true) }
    }

    /** 旧值 / 未知值 → 目录里的 id；未知一律回到系统字体（不是猜一个相似字体）。 */
    fun normalizeId(raw: String?): String {
        val key = raw?.trim().orEmpty()
        if (key.isEmpty()) return DEFAULT_ID
        option(key)?.let { return it.id }
        legacyAliases[key.lowercase()]?.let { return it }
        return DEFAULT_ID
    }

    /** 全新状态是 20sp；越界与非有限值都夹回 14–32。 */
    fun fontSize(raw: Float?): Float {
        val value = raw ?: return DEFAULT_FONT_SIZE
        if (!value.isFinite()) return DEFAULT_FONT_SIZE
        return value.coerceIn(MIN_FONT_SIZE, MAX_FONT_SIZE)
    }

    /**
     * 导入校验：字体文件的 family 名必须命中该选项的特征词（通用「导入字体」没有特征词，
     * 因此接受任意合法字体文件）。命中不了就是别的字体（例如把霞鹜文楷改名成内置字体骗不过去）。
     */
    fun matchesTargetFamily(id: String, familyName: String): Boolean {
        val option = option(id) ?: return false
        if (option.familyTokens.isEmpty()) return true
        val actual = familyName.lowercase().replace(" ", "")
        return option.familyTokens.any { token ->
            actual.contains(token.lowercase().replace(" ", ""))
        }
    }
}

/**
 * 请求的字体 → 实际能用的字体。`bundled` / `imported` 由调用方按磁盘实际状态给出，
 * 所以「声明内置但文件不在」不会被当成可用。
 */
internal fun planReaderFont(
    requested: String?,
    bundled: Set<String>,
    imported: Set<String>,
): ReaderFontPlan {
    val raw = requested?.trim().orEmpty()
    val id = ReaderFonts.normalizeId(raw)
    val option = ReaderFonts.option(id)
    val unknownRaw = raw.isNotEmpty() && ReaderFonts.option(raw) == null && id == ReaderFonts.DEFAULT_ID

    if (option == null) {
        return ReaderFontPlan(
            raw, ReaderFonts.DEFAULT_ID, ReaderFontSource.SystemDefault,
            "找不到字体「$raw」，已显示系统字体",
        )
    }
    return when {
        option.id in bundled -> ReaderFontPlan(raw, option.id, ReaderFontSource.Bundled)
        option.importedFileName != null && option.id in imported ->
            ReaderFontPlan(raw, option.id, ReaderFontSource.Imported)
        option.systemFamily != null -> ReaderFontPlan(
            raw, option.id,
            if (option.id == ReaderFonts.DEFAULT_ID) ReaderFontSource.SystemDefault else ReaderFontSource.SystemFamily,
        )
        unknownRaw -> ReaderFontPlan(raw, ReaderFonts.DEFAULT_ID, ReaderFontSource.SystemDefault,
            "找不到字体「$raw」，已显示系统字体")
        else -> ReaderFontPlan(
            raw, ReaderFonts.DEFAULT_ID, ReaderFontSource.SystemDefault,
            "${option.label} 当前不可用：${option.licenseNote}",
        )
    }
}

/** 解析/加载失败的统一兜底：回退系统字体，并保留一条可见的 unavailableReason。 */
internal fun fallbackFontPlan(plan: ReaderFontPlan, reason: String): ReaderFontPlan =
    ReaderFontPlan(
        requestedId = plan.requestedId,
        effectiveId = ReaderFonts.DEFAULT_ID,
        source = ReaderFontSource.SystemDefault,
        unavailableReason = reason,
    )

/**
 * 字体加载缓存键。必须含 requestedId、effectiveId、来源与 fallback 原因：
 * 旧实现只按 effectiveId 缓存，导入文件缺失回退 system 时会直接复用显式 system 的
 * 旧缓存，把 unavailableReason 吞掉（P2-4）。
 */
internal fun readerFontLoadCacheKey(plan: ReaderFontPlan, bold: Boolean): String = buildString {
    append(plan.requestedId.trim())
    append('|').append(plan.effectiveId)
    append('|').append(plan.source.name)
    append('|').append(plan.unavailableReason.orEmpty())
    append('|').append(if (bold) "bold" else "regular")
}

/** 字体 chip 的展示状态（纯逻辑，便于 JVM 单测）。 */
internal data class FontChipState(
    val available: Boolean,
    /** plan 已回退系统字体：chip 必须显示「不可用」，绝不显示选中态。 */
    val fallback: Boolean,
    val selected: Boolean,
)

/**
 * chip 状态：只有 plan 非回退且 effectiveId 命中的字体才算可用；回退的计划
 * （与「当前：系统默认字体（已回退系统字体）」一致）不显示选中态。
 */
internal fun fontChipState(optionId: String, plan: ReaderFontPlan?, selectedId: String?): FontChipState {
    val fallback = plan?.isFallback == true
    val available = plan != null && !fallback && plan.effectiveId == optionId
    return FontChipState(
        available = available,
        fallback = fallback,
        selected = available && ReaderFonts.normalizeId(selectedId) == optionId,
    )
}

/**
 * 字体文件自身的 `name` / `OS/2` 表读取（纯 JVM，可用真实字体文件单测）。
 *
 * 用途：界面显示「实际用的这一款字体叫什么」，以及核对许可——不靠文件名猜。
 */
object FontNameTable {
    private const val SFNT_VERSION_TRUETYPE = 0x00010000
    private const val OS2_TAG = 0x4F532F32 // 'OS/2'
    private const val NAME_TAG = 0x6E616D65 // 'name'

    fun read(bytes: ByteArray): FontFaceInfo {
        val base = sfntBaseOffset(bytes) ?: return emptyInfo()
        val nameOffset = tableOffset(bytes, NAME_TAG, base) ?: return emptyInfo()
        val os2Offset = tableOffset(bytes, OS2_TAG, base)
        val fsType = os2Offset?.let { readU16(bytes, it + 8) } ?: 0
        val embeddable = (fsType and 0x000F) == 0
        val entries = readNameEntries(bytes, nameOffset)
        val family = pick(entries, listOf(1, 16)) ?: pick(entries, listOf(4))
        val full = pick(entries, listOf(4)) ?: family
        val license = entries.filter { it.nameId == 13 || it.nameId == 14 }
            .sortedBy { if (it.nameId == 13) 0 else 1 }
            .joinToString("\n") { it.text }
        return FontFaceInfo(
            familyName = family.orEmpty(),
            fullName = full.orEmpty(),
            licenseText = license,
            embeddable = embeddable,
            fsType = fsType,
        )
    }

    /**
     * SFNT 起始表目录：普通 TTF/OTF 从 0 开始；TTC/OTC 字体集合是 `ttcf` 头 +
     * 第 0 个字体表的偏移。Android `Typeface.createFromFile` 对 TTC 默认取第一张字面，
     * 这里也按第一张读 name 表，保证「导入校验的名字」与「实际渲染的字面」一致。
     */
    private fun sfntBaseOffset(bytes: ByteArray): Int? {
        if (bytes.size < 12) return null
        if (readU32(bytes, 0) == 0x74746366) { // 'ttcf'
            if (bytes.size < 16) return null
            val first = readU32(bytes, 12)
            return first.takeIf { it in 0 until bytes.size }
        }
        return 0
    }

    private data class NameEntry(
        val nameId: Int,
        val platformId: Int,
        val languageId: Int,
        val text: String,
    )

    private fun emptyInfo() = FontFaceInfo("", "", "", false, 0)

    private fun tableOffset(bytes: ByteArray, tag: Int, base: Int = 0): Int? {
        if (base < 0 || base + 12 > bytes.size) return null
        val numTables = readU16(bytes, base + 4)
        for (i in 0 until numTables) {
            val record = base + 12 + i * 16
            if (record + 16 > bytes.size) return null
            val recordTag = readU32(bytes, record)
            if (recordTag == tag) {
                val offset = readU32(bytes, record + 8)
                if (offset in 0 until bytes.size) return offset
            }
        }
        return null
    }

    private fun readNameEntries(bytes: ByteArray, nameOffset: Int): List<NameEntry> {
        if (nameOffset + 6 > bytes.size) return emptyList()
        val count = readU16(bytes, nameOffset + 2)
        val stringOffset = readU16(bytes, nameOffset + 4)
        if (count == 0 || count > 512) return emptyList()
        val result = ArrayList<NameEntry>(count)
        for (i in 0 until count) {
            val record = nameOffset + 6 + i * 12
            if (record + 12 > bytes.size) break
            val platformId = readU16(bytes, record)
            val languageId = readU16(bytes, record + 4)
            val nameId = readU16(bytes, record + 6)
            val length = readU16(bytes, record + 8)
            val offset = readU16(bytes, record + 10)
            val start = nameOffset + stringOffset + offset
            val end = start + length
            if (start < 0 || end > bytes.size) continue
            val text = decodeText(bytes, start, length, platformId) ?: continue
            result.add(NameEntry(nameId, platformId, languageId, text))
        }
        return result
    }

    /** 同名条目优先 Windows/英语记录（0x409），其次任意语言。 */
    private fun pick(entries: List<NameEntry>, ids: List<Int>): String? {
        for (id in ids) {
            val candidates = entries.filter { it.nameId == id && it.text.isNotBlank() }
            candidates.firstOrNull { it.platformId == 3 && it.languageId == 0x409 }?.let { return it.text.trim() }
            candidates.firstOrNull { it.platformId == 3 }?.let { return it.text.trim() }
            candidates.firstOrNull()?.let { return it.text.trim() }
        }
        return null
    }

    private fun decodeText(bytes: ByteArray, start: Int, length: Int, platformId: Int): String? {
        val raw = bytes.copyOfRange(start, start + length)
        return when (platformId) {
            3, 0 -> runCatching {
                val chars = CharArray(raw.size / 2) { i -> (raw[i * 2].toInt() shl 8 or raw[i * 2 + 1].toInt()).toChar() }
                String(chars)
            }.getOrNull()
            1 -> runCatching { String(raw, Charsets.ISO_8859_1) }.getOrNull()
            else -> null
        }
    }

    private fun readU16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun readU32(bytes: ByteArray, offset: Int): Int {
        val a = (bytes[offset].toInt() and 0xFF) shl 24
        val b = (bytes[offset + 1].toInt() and 0xFF) shl 16
        val c = (bytes[offset + 2].toInt() and 0xFF) shl 8
        val d = bytes[offset + 3].toInt() and 0xFF
        return a or b or c or d
    }

    @Suppress("unused")
    private fun isTrueType(bytes: ByteArray): Boolean =
        bytes.size >= 4 && readU32(bytes, 0) == SFNT_VERSION_TRUETYPE
}
