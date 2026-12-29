package com.leo.bookself.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Selection
import android.text.Spannable
import android.text.SpannableString
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.text.style.UnderlineSpan
import android.util.TypedValue
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandIn
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.LifecycleEventObserver
import com.leo.bookself.data.LibraryRepository
import com.leo.bookself.data.chooseRecordOnOpen
import com.leo.bookself.data.refDateIso
import com.leo.bookself.data.shouldAutoFinish
import com.leo.bookself.design.BooksTheme
import com.leo.bookself.design.RefDate
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.BookHighlight
import com.leo.bookself.model.BookNote
import com.leo.bookself.model.RecordDeletion
import com.leo.bookself.model.ReaderLocator
import com.leo.bookself.model.deleting
import com.leo.bookself.model.iso8601Now
import com.leo.bookself.services.BookPaginator
import com.leo.bookself.services.EInkMode
import com.leo.bookself.services.EinkMotion
import com.leo.bookself.services.PageImage
import com.leo.bookself.services.PageLink
import com.leo.bookself.services.ReaderFontOption
import com.leo.bookself.services.ReaderFonts
import com.leo.bookself.services.ReaderPage
import com.leo.bookself.services.ReaderTypefaces
import com.leo.bookself.services.SidecarStore
import com.leo.bookself.services.SyncOutcome
import com.leo.bookself.services.fontChipState
import com.leo.bookself.services.imageLineAscentPx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** 阅读主题的纸色/字色；`internal` 是为了 JVM 单测能核对「自订主题预览与正文同色」。 */
internal data class ReaderThemeSpec(
    val key: String,
    val label: String,
    val lightBackground: Long,
    val darkBackground: Long,
    val lightText: Long,
    val darkText: Long,
    val swatch: Long,
    val bold: Boolean = false,
)

/** 主题表：预览与正文共用一个来源，单测据此核对两边的纸色/字色。 */
internal val ReaderThemes = listOf(
    ReaderThemeSpec("original", "原始", 0xFFFFFFFF, 0xFF000000, 0xFF1A1A1A, 0xFFEDEDED, 0xFF000000),
    ReaderThemeSpec("quiet", "低调", 0xFFEDEDEF, 0xFF1C1C1F, 0xFF1A1A1A, 0xFFEDEDED, 0xFF1C1C1F),
    ReaderThemeSpec("paper", "纸张", 0xFFF7F0E0, 0xFF17171A, 0xFF1A1A1A, 0xFFEDEDED, 0xFF38352F),
    ReaderThemeSpec("bold", "粗体", 0xFFFFFFFF, 0xFF000000, 0xFF000000, 0xFFFFFFFF, 0xFF000000, bold = true),
    ReaderThemeSpec("calm", "平静", 0xFFEDEBDF, 0xFF21241C, 0xFF333328, 0xFFDEDBC9, 0xFF3F3D2E),
    ReaderThemeSpec("focus", "专注", 0xFFFAF5EE, 0xFF1A1412, 0xFF2E2824, 0xFFE8E0D3, 0xFF2E241C),
)

private val HighlightPalette = listOf(
    "#FFD54A" to "黄色",
    "#FF9EB5" to "粉色",
    "#9BC7FF" to "蓝色",
    "#A8E6A1" to "绿色",
    "#D5B8FF" to "紫色",
)

/** 正文不可用的原因：错误页标题与下一步动作按类别给（解析失败 ≠ 还没下载到本机）。 */
private data class UnavailableText(val title: String, val message: String)

/** 选区快照：必须记住所在页号——横屏双页时右页 idx ≠ 外层 pageIndex。
 *  `locator` 是选区生成的新定位串（章节 key + 章内偏移），换字号后另一端仍能落在原句。 */
private data class SelectionMark(
    val pageIndex: Int,
    val start: Int,
    val end: Int,
    val quote: String,
    val locator: String,
)

/**
 * 脚注/尾注弹窗内容（Apple Books / Readest FootnotePopup 语义）：
 * 正文可滚动阅读；目标在正文页序里时才给「跳到注释」入口（-1 = 注释文件不在 spine）。
 */
private data class FootnotePopupState(
    val text: String,
    val targetPage: Int,
    val anchorOffset: Int?,
)

/**
 * 页面触摸几何（屏幕坐标）。点击三分区、横滑方向都按「页面」算：
 * 转场（AnimatedContent 横滑）时 view 被平移，只有屏幕坐标稳定，用 view 内坐标会把
 * 右 1/6 的连点算成中间区（开关工具栏），表现为快速连点漏翻页。
 */
private data class PageTouchBox(val leftPx: Int, val widthPx: Int)

/**
 * 正文 TextView 的复用状态（不参与重组）：跨页时重置选区；整章滚动模式已移除，
 * 这里只保留 spannable / 可选中状态，避免 update 重跑时重复 setText。
 */
private class PageScrollMemory {
    var pageIndex: Int = -1
    var selectableState: Boolean? = null
    var spannable: Spannable? = null
}

/**
 * 重排（改字号 / 旋转）后的落页：按旧页的「章节 key + 章内起点」找新排版里包含该字符的页，
 * 找不到再退回「同章同页码」，最后夹进新页范围。页面内不再有滚动偏移，位置只由页首决定。
 */
internal fun restoreAfterRepagination(
    oldPage: ReaderPage,
    newPages: List<ReaderPage>,
    fallbackIndex: Int,
): Int {
    if (newPages.isEmpty()) return 0
    val characterOffset = oldPage.chapterStartOffset
    val resolved = if (oldPage.chapterKey.isNotBlank()) {
        ReaderLocator.pageIndex(oldPage.chapterKey, characterOffset, pageAnchorsOf(newPages))
    } else {
        null
    }
    val byPage = newPages.indexOfFirst {
        it.chapterIndex == oldPage.chapterIndex && it.pageInChapter == oldPage.pageInChapter
    }.takeIf { it >= 0 }
    return resolved ?: byPage ?: fallbackIndex.coerceIn(0, newPages.size - 1)
}

/**
 * 「没有可选正文的页」（整页插图 / 空白实际上无字的页）必须由阅读器自己消费 ACTION_DOWN。
 *
 * TextView 在纯图页被 `setTextIsSelectable(false)` 之后既不 clickable 也没有 MovementMethod，
 * `onTouchEvent` 对 DOWN 返回 false；控件不消费起手事件，后续 MOVE/UP 就**不会**再发给
 * OnTouchListener —— 点击三分区和横滑翻页全部收不到，真机表现就是「含图片的页面翻不了页」。
 * 正文页必须继续把 DOWN 交给 TextView，否则长按选词、系统标注菜单直接失效。
 */
internal fun pageConsumesDown(hasText: Boolean): Boolean = !hasText

/**
 * 页脚左槽位只放一个回退入口：链接/目录跳转的「返回」优先，其次才是快速翻页/
 * 进度拖动的「撤销」。两态互斥，槽位尺寸不变，进度条与页码的坐标不受影响。
 */
internal enum class FooterLeadingAction { JumpBack, Rewind, None }

internal fun footerLeadingAction(hasJumpBack: Boolean, showRewind: Boolean): FooterLeadingAction =
    when {
        hasJumpBack -> FooterLeadingAction.JumpBack
        showRewind -> FooterLeadingAction.Rewind
        else -> FooterLeadingAction.None
    }

/**
 * 阅读器页脚占用高度（纯函数，JVM 单测可直接验证）：
 * - 按钮带保持 48dp（满足无障碍触控热区）；
 * - 上下内边距由 8dp 收紧至 4dp；
 * - 正文与页脚净距由 `max(8dp, fontPx * 1.2 * 0.4)`（14sp≈8dp / 20sp≈10dp / 32sp≈15dp）
 *   收紧至 `max(2dp, fontPx * 1.2 * 0.15)`（14sp≈3dp / 20sp≈4dp / 32sp≈6dp）。
 */
internal data class ReaderFooterMetrics(
    val buttonSizeDp: Float,
    val verticalPaddingDp: Float,
    val textToFooterGapPx: Int,
    val footerSpacePx: Int,
)

internal fun readerFooterMetrics(density: Float, fontPx: Float): ReaderFooterMetrics {
    val buttonSizeDp = 48f
    val verticalPaddingDp = 4f
    val safeDensity = density.coerceAtLeast(0.5f)
    val buttonPx = (buttonSizeDp * safeDensity).roundToInt()
    val verticalPaddingPx = (verticalPaddingDp * safeDensity).roundToInt()
    val textToFooterGapPx = maxOf(
        (2f * safeDensity).roundToInt(),
        (fontPx.coerceAtLeast(1f) * 1.2f * 0.15f).roundToInt(),
    )
    val footerSpacePx = buttonPx + verticalPaddingPx * 2 + textToFooterGapPx
    return ReaderFooterMetrics(
        buttonSizeDp = buttonSizeDp,
        verticalPaddingDp = verticalPaddingDp,
        textToFooterGapPx = textToFooterGapPx,
        footerSpacePx = footerSpacePx,
    )
}

/**
 * 量出来的版心是否值得分页。
 *
 * 窗口过渡 / 键盘收起 / 旋转的中间帧里 `BoxWithConstraints` 可能先给出一个极小的尺寸
 * （高度只有几十 px）。拿它分页会把整本书排成「一行一页」，既卡死主线程又瞬间吃光内存，
 * 紧接着真实尺寸到了又白排一遍。低于 [minWidthPx] / [minHeightPx] 就跳过这一帧，
 * 等下一次真实测量再排（旧页继续显示，界面不闪空）。
 */
internal fun pageBoxIsUsable(widthPx: Int, heightPx: Int, minWidthPx: Int, minHeightPx: Int): Boolean =
    widthPx >= minWidthPx.coerceAtLeast(1) && heightPx >= minHeightPx.coerceAtLeast(1)

/**
 * 翻页落定后要预取插图的邻页下标（纯函数，JVM 单测可直接跑）。
 *
 * - 普通模式：下一页 + 上一页各 1 页；**下一页排前面**——插图缓存只有 2 张，
 *   当前页渲染已经占掉 1 张，先预取下一页才能保证「往前读」永远命中；
 * - E-Ink 模式：只预取下一页 1 页（用户明确要求保留预取，但电纸书内存/电量优先）；
 * - 越界（第一页没有上一页 / 最后一页没有下一页）直接不返回，绝不夹取到端点页。
 */
internal fun prefetchNeighborPages(pageIndex: Int, pageCount: Int, eInk: Boolean): List<Int> {
    if (pageCount <= 0 || pageIndex !in 0 until pageCount) return emptyList()
    return buildList {
        if (pageIndex + 1 < pageCount) add(pageIndex + 1)
        if (!eInk && pageIndex - 1 >= 0) add(pageIndex - 1)
    }
}

/**
 * 按 [targets] 逐页预取该页的真实插图（在后台线程调用）。
 *
 * 尺寸直接交给 [com.leo.bookself.services.BookImageSource.prefetch] 的 `PageImage` 重载：
 * 它与渲染路径（`buildSpannable` → `bitmap(entry, inline, imageWidthPx ?: widthPx,
 * imageHeightPx ?: heightPx)`）取同一组目标像素尺寸，也就生成同一个 render key，
 * 翻到那一页时命中同一 Bitmap 实例、不再二次解码。
 *
 * 缓存满（`ImageDecodeCache.isFull`）的判定在 `BookImageSource.prefetch` 内部：满了返回
 * null、不触发解码，也不会把当前页挤出去。阅读器只按计划点名，不重复实现内存策略。
 * 返回实际发起预取的插图张数（单测断言用）。
 */
internal fun prefetchPageImages(
    pages: List<ReaderPage>,
    targets: List<Int>,
    prefetch: (PageImage) -> Unit,
): Int {
    var count = 0
    for (target in targets) {
        val page = pages.getOrNull(target) ?: continue
        for (image in page.images) {
            // 目标尺寸不可用时渲染也不会解图，预取同样跳过（与 bitmap() 的有效性门槛一致）。
            if (image.widthPx <= 0 || image.heightPx <= 0) continue
            prefetch(image)
            count += 1
        }
    }
    return count
}

/**
 * 「自订主题」预览排版：**必须与正文 [BookPaginator.PageTextStyle] 的 effective 参数一致**。
 *
 * E-Ink Mode 下正文强制字距 0、行距 [BookPaginator.EINK_LINE_SPACING_MULTIPLIER]（1.8）。
 * 预览若还按用户滑杆原值渲染，就会看到「拖了字距/行距滑杆，正文却一动不动」的假象。
 * 这里直接构造同一套 PageTextStyle 再取 effective 值，口径只有一个来源，不复制常量判断。
 */
internal data class ReaderPreviewTypography(
    val letterSpacingEm: Float,
    val lineSpacingMultiplier: Float,
    /** true = 当前面板受 E-Ink 固定排版约束（滑杆值不会改变正文与预览）。 */
    val fixedByEInk: Boolean,
)

internal fun readerPreviewTypography(
    charSpacing: Float,
    fontSize: Float,
    lineMultiplier: Float,
    eInk: Boolean,
): ReaderPreviewTypography {
    val style = BookPaginator.PageTextStyle(
        textSizePx = fontSize,
        letterSpacingEm = charSpacing / fontSize,
        lineSpacingMultiplier = lineMultiplier,
        justify = false,
        eInk = eInk,
    )
    return ReaderPreviewTypography(
        letterSpacingEm = style.effectiveLetterSpacingEm,
        lineSpacingMultiplier = style.effectiveLineSpacingMultiplier,
        fixedByEInk = eInk,
    )
}

/**
 * 自订主题预览的纸色/字色：与正文 `background` / `textColor` 用同一个函数算出来。
 * 预览以前固定 `MaterialTheme.colorScheme.onSurfaceVariant`，深色/纸张主题下
 * 预览与正文的对比度完全不同（P2-26）。
 */
internal data class PreviewPaper(val background: Long, val text: Long)

internal fun previewPaper(theme: ReaderThemeSpec, dark: Boolean): PreviewPaper = PreviewPaper(
    background = if (dark) theme.darkBackground else theme.lightBackground,
    text = if (dark) theme.darkText else theme.lightText,
)

/** 滑杆「临时值 → 已应用值」的提交延迟：整本分页是全量 StaticLayout，拖动期间不重排。 */
private const val SLIDER_COMMIT_DELAY_MS = 250L

/**
 * 滑杆的「临时值」与「已应用排版值」分开（P2-17）。
 *
 * 拖动只改 [value]（拇指/数字/预览跟手），停手 [SLIDER_COMMIT_DELAY_MS] 后才提交一次；
 * 外部改了已应用值（「大」按钮、重设主题、重进面板）会同步回来，滑杆不会停在旧刻度。
 * 离开面板时 [commitNow] 把最后一次拖动值补上，避免面板关闭太快丢掉设置。
 */
private class SliderCommitState(
    val value: androidx.compose.runtime.MutableFloatState,
    val onValueChange: (Float) -> Unit,
    val commitNow: () -> Unit,
)

@Composable
private fun rememberSliderCommit(appliedValue: Float, onApply: (Float) -> Unit): SliderCommitState {
    val pending = remember { mutableFloatStateOf(appliedValue) }
    val appliedNow = remember { mutableFloatStateOf(appliedValue) }
    // 已应用值变了（含首次进入）：滑杆跟上；此时不去触发提交。
    LaunchedEffect(appliedValue) {
        pending.floatValue = appliedValue
        appliedNow.floatValue = appliedValue
    }
    LaunchedEffect(pending.floatValue) {
        val target = pending.floatValue
        if (target == appliedNow.floatValue) return@LaunchedEffect
        delay(SLIDER_COMMIT_DELAY_MS)
        appliedNow.floatValue = target
        onApply(target)
    }
    return SliderCommitState(
        value = pending,
        onValueChange = { pending.floatValue = it },
        commitNow = {
            appliedNow.floatValue = pending.floatValue
            onApply(pending.floatValue)
        },
    )
}

@Composable
private fun CommitSlider(value: SliderCommitState, range: ClosedFloatingPointRange<Float>, steps: Int = 0) {
    androidx.compose.material3.Slider(
        value = value.value.floatValue,
        onValueChange = value.onValueChange,
        onValueChangeFinished = value.commitNow,
        valueRange = range,
        steps = steps,
    )
}

/** 与 iOS 一致的示例正文（历史样书没有真实文件时使用，页首标明示例）。 */
private val SAMPLE_READER_TEXT = """桃花源记

晋太元中，武陵人捕鱼为业。缘溪行，忘路之远近。忽逢桃花林，夹岸数百步，中无杂树，芳草鲜美，落英缤纷。渔人甚异之。复前行，欲穷其林。

林尽水源，便得一山，山有小口，仿佛若有光。便舍船，从口入。初极狭，才通人。复行数十步，豁然开朗。土地平旷，屋舍俨然，有良田、美池、桑竹之属。阡陌交通，鸡犬相闻。其中往来种作，男女衣着，悉如外人。黄发垂髫，并怡然自乐。

见渔人，乃大惊，问所从来。具答之。便要还家，设酒杀鸡作食。村中闻有此人，咸来问讯。自云先世避秦时乱，率妻子邑人来此绝境，不复出焉，遂与外人间隔。问今是何世，乃不知有汉，无论魏晋。此人一一为具言所闻，皆叹惋。余人各复延至其家，皆出酒食。停数日，辞去。此中人语云：「不足为外人道也。」

既出，得其船，便扶向路，处处志之。及郡下，诣太守，说如此。太守即遣人随其往，寻向所志，遂迷，不复得路。

南阳刘子骥，高尚士也，闻之，欣然规往。未果，寻病终。后遂无问津者。""".trimIndent()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(
    repo: LibraryRepository,
    bookId: String,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val book = remember(bookId) { repo.bookById(bookId) }
    if (book == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("找不到这本书") }
        return
    }

    val prefs = remember { context.getSharedPreferences("bookself", Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    EnsureImeResize()
    val dismissIme = rememberImeDismiss()
    val density = LocalDensity.current
    val darkSystem = androidx.compose.foundation.isSystemInDarkTheme()

    var themeRaw by remember { mutableStateOf(prefs.getString("bookself.reader.theme", "original") ?: "original") }
    // 全新状态（prefs 里没有这个键）必须是 20sp：默认值只在这里定义一次（ReaderFonts）。
    var fontSize by remember { mutableStateOf(ReaderFonts.fontSize(prefs.getFloat(ReaderFonts.FONT_SIZE_PREF_KEY, ReaderFonts.DEFAULT_FONT_SIZE))) }
    var lineMultiplier by remember { mutableStateOf(prefs.getFloat("bookself.reader.lineHeight", 2f).coerceIn(1f, 3f)) }
    var charSpacing by remember { mutableStateOf(prefs.getFloat("bookself.reader.charSpacing", 0f).coerceIn(0f, 10f)) }
    var pageMargin by remember { mutableStateOf(prefs.getFloat("bookself.reader.pageMargin", 0.02f).coerceIn(0f, 0.10f)) }
    var customBold by remember { mutableStateOf(prefs.getBoolean("bookself.reader.bold", false)) }
    var customFont by remember { mutableStateOf(prefs.getString(ReaderFonts.PREF_KEY, ReaderFonts.DEFAULT_ID) ?: ReaderFonts.DEFAULT_ID) }
    var customAlignment by remember { mutableStateOf(prefs.getString("bookself.reader.customAlignment", "left") ?: "left") }
    var allowJustify by remember { mutableStateOf(prefs.getInt("bookself.reader.allowJustify", 1) == 1) }
    var pageTurn by remember { mutableStateOf(prefs.getString("bookself.reader.pageTurn", "slide") ?: "slide") }
    var readerAppearance by remember { mutableStateOf(prefs.getString("bookself.reader.appearance", "system") ?: "system") }
    // 全局 E-Ink Mode：重启生效——Application 启动时读一次 prefs，本会话只读快照。
    val eInk = EInkMode.isBootEnabled
    // E-Ink 下顶栏/底栏显隐也直切：跳过 Material 默认的「淡入 + 展开」转场。
    val chromeEnter: EnterTransition = if (EinkMotion.enabled) EnterTransition.None else fadeIn() + expandIn()
    val chromeExit: ExitTransition = if (EinkMotion.enabled) ExitTransition.None else fadeOut() + shrinkOut()
    /** 导入字体后 +1，让字体解析、分页与预览一起刷新。 */
    var fontVersion by remember { mutableIntStateOf(0) }
    var fontNotice by remember { mutableStateOf<String?>(null) }

    val dark = when (readerAppearance) {
        "dark" -> true
        "light" -> false
        else -> darkSystem
    }
    val theme = ReaderThemes.firstOrNull { it.key == themeRaw } ?: ReaderThemes.first()
    // 纸色/字色只有 previewPaper 一处口径：自订主题预览与正文读同一份（P2-26）。
    val paper = previewPaper(theme, dark)
    val background = Color(paper.background)
    val textColor = Color(paper.text)
    val isBold = theme.bold || customBold

    var chapters by remember { mutableStateOf<List<com.leo.bookself.services.ParsedChapter>?>(null) }
    var chaptersLoading by remember { mutableStateOf(false) }
    var pages by remember { mutableStateOf<List<ReaderPage>>(emptyList()) }
    /** 这本书的真实文件（本机或缓存）；插图按条目名从它里面取。 */
    var bookFile by remember { mutableStateOf<java.io.File?>(null) }
    var pageIndex by remember { mutableStateOf(0) }
    /** 分页 / 重排进行中：保留上一份可横向翻的页，只叠「正在排版…」提示。 */
    var paginationPending by remember { mutableStateOf(true) }
    var initialPageNumber by remember { mutableStateOf<Int?>(null) }
    var initialProgress by remember { mutableStateOf(0.0) }
    /** 打开时记录里的跨排版定位串：优先按章节字符偏移恢复，失败才回退页号/进度。 */
    var initialLocator by remember { mutableStateOf<String?>(null) }
    var record by remember { mutableStateOf<BookRecord?>(null) }
    var preparing by remember { mutableStateOf(true) }
    var fallbackNotified by remember { mutableStateOf(false) }
    var unavailable by remember { mutableStateOf<UnavailableText?>(null) }
    var chromeVisible by remember { mutableStateOf(true) }
    var showSettings by remember { mutableStateOf(false) }
    var showCustomTheme by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var showContents by remember { mutableStateOf(false) }
    var showSearch by remember { mutableStateOf(false) }
    var searchDraft by remember { mutableStateOf("") }
    var jumpPageDialog by remember { mutableStateOf(false) }
    var jumpPageText by remember { mutableStateOf("") }
    var colorDialog by remember { mutableStateOf<SelectionMark?>(null) }
    var noteDialog by remember { mutableStateOf<SelectionMark?>(null) }
    var noteDraft by remember { mutableStateOf("") }
    /** 脚注/尾注弹窗：null = 关闭。 */
    var footnotePopup by remember { mutableStateOf<FootnotePopupState?>(null) }
    /** 当前排版是否双页（脚注弹窗的「跳到注释」在面板外，需要知道屏内可见范围）。 */
    var spreadLayout by remember { mutableStateOf(false) }
    var toast by remember { mutableStateOf<String?>(null) }
    var jumpBackStack by remember { mutableStateOf<List<JumpBackMark>>(emptyList()) }
    val recordMutex = remember { Mutex() }

    // 小回跳：10 秒滚动窗口内用户自己翻过 > 10 页才出现（见 RewindTracker）。
    val rewindTracker = remember { RewindTracker() }
    var rewindOffered by remember { mutableStateOf(false) }
    var rewindCause by remember { mutableStateOf<RewindCause?>(null) }
    var rewindTarget by remember { mutableStateOf<ReaderAnchor?>(null) }

    // 可打断的横向翻页：turnOffset 是唯一渲染源（0 = 当前页，±1 = 邻页就位）。
    var turnOffset by remember { mutableFloatStateOf(0f) }
    var turnActive by remember { mutableStateOf(false) }
    var turnInFlight by remember { mutableStateOf(false) }
    var queuedTurns by remember { mutableIntStateOf(0) }
    var dragBaseOffset by remember { mutableFloatStateOf(0f) }
    var turnDragging by remember { mutableStateOf(false) }
    /** 动画代号：新横拖 / 新点击会 +1，旧动画的帧写入立即作废。 */
    var turnGen by remember { mutableIntStateOf(0) }
    val turnAnim = remember { Animatable(0f) }
    val turnScope = rememberCoroutineScope()

    val serverBook = repo.records.isServerBook(book)

    fun showToast(text: String) {
        toast = text
    }

    // 跨排版定位接线：页锚点 / 页首 locator / 记录与书签的落页解析都在 ReaderSession 的纯函数里。
    fun pageAnchorsFor(list: List<ReaderPage>): List<ReaderLocator.PageAnchor> = pageAnchorsOf(list)
    fun pageLocator(index: Int): String? = pageStartLocator(pages.getOrNull(index))
    fun bookmarkPage(bookmark: com.leo.bookself.model.BookBookmark): Int? =
        bookmarkPageIndex(bookmark, chapters.orEmpty(), pageAnchorsFor(pages), pages.size)
    fun pageIsBookmarked(index: Int): Boolean =
        isPageBookmarked(record?.bookmarks.orEmpty(), index, chapters.orEmpty(), pageAnchorsFor(pages), pages.size)
    fun restoredPageFor(targetPages: List<ReaderPage>): Int? =
        pageForRecordLocator(initialLocator, chapters.orEmpty(), pageAnchorsOf(targetPages))

    // 同一段文字的既有标注：先按新 locator 命中，再按「本页页内区间相同」命中旧 page: 标注，
    // 命中后升级 locator，避免同一句话出现新旧两条重复标注。
    fun existingHighlightFor(mark: SelectionMark): BookHighlight? {
        val current = record ?: return null
        val page = pages.getOrNull(mark.pageIndex) ?: return current.highlights.firstOrNull { it.locator == mark.locator }
        return current.highlights.firstOrNull { highlight ->
            if (highlight.locator == mark.locator) return@firstOrNull true
            val local = ReaderLocator.localRange(
                highlight.locator, mark.pageIndex, page.chapterKey, page.chapterStartOffset, page.text.length,
            ) ?: return@firstOrNull false
            local.start == mark.start && local.length == mark.end - mark.start
        }
    }

    fun existingNoteFor(mark: SelectionMark): BookNote? {
        val current = record ?: return null
        val page = pages.getOrNull(mark.pageIndex) ?: return current.notes.firstOrNull { it.locator == mark.locator }
        return current.notes.firstOrNull { note ->
            if (note.locator == mark.locator) return@firstOrNull true
            val local = ReaderLocator.localRange(
                note.locator, mark.pageIndex, page.chapterKey, page.chapterStartOffset, page.text.length,
            ) ?: return@firstOrNull false
            local.start == mark.start && local.length == mark.end - mark.start
        }
    }

    /**
     * 这次打开是否真的由用户翻过页 / 主动跳过页。
     *
     * 恢复落页、旋转 / 改字号重排、排版完成后的补落都可能把旧排版口径的页号写成
     * 「用户读到的位置」（最典型是把「读到一半」写成 100%）；这些程序化落页一律
     * 不置位，退出/后台 flush 也就不会写记录。
     */
    var userMovedPage by remember { mutableStateOf(false) }

    fun persistProgress(index: Int) {
        if (!userMovedPage || unavailable != null || pages.isEmpty()) return
        val progress = (index + 1).toDouble() / pages.size
        // 已读完的书翻页即取消已读完（progress < 1），书库 / 详情立即回到未读完。
        // 自动完成前的真实进度必须先取：markOpened 会把 progress 写成 1.0，之后
        // markFinished 只读当前值会拿到 1.0 这个无效快照。
        val previousProgress = repo.bookById(book.id)?.progress
        repo.markOpened(book, progress)
        // 最后一页保存即 100%：自动标记已读完。必须读仓库里的实时状态，不能再用
        // 组合期捕获的 [book] 快照：重读时 markOpened 刚把 isFinished 清成 false，
        // 快照仍是 true 的话，读到 100% 就不会再次自动完成。
        val liveFinished = repo.bookById(book.id)?.isFinished ?: book.isFinished
        val autoFinished = shouldAutoFinish(progress, liveFinished)
        if (autoFinished) repo.markFinished(book, previousProgress = previousProgress)
        val current = record ?: BookRecord(
            bookKey = if (serverBook) SidecarStore.bookKeyForRelativePath(book.remotePath.orEmpty()) else book.id,
            relativePath = book.remotePath.orEmpty(),
            title = book.title,
        )
        // 刚打开书时页码/进度/定位与已加载记录一致：只更新「最近阅读」，不必多写一次侧车。
        val locator = pageLocator(index) ?: "page:${index + 1}"
        if (current.page == index + 1 && abs(current.progress - progress) < 1e-9 && current.locator == locator) {
            return
        }
        // 读到末页时记完成**事件**时间（仓库里自动完成那一刻），供跨端按事件时间
        // 决胜；不能用这里的写入时刻，否则离线读完延迟上传会晚于另一台设备的取消。
        val finishedEventAt = if (progress >= 1.0) {
            refDateIso(repo.bookById(book.id)?.finishedUpdatedAt ?: RefDate.now())
        } else {
            // 继续阅读会清掉 cancelled 标记，但保留取消事件时间，继续挡住取消前的旧 1.0。
            current.finishedChangedAt
        }
        val updated = current.copy(
            page = index + 1,
            progress = progress,
            // 位置写「章节 key + 章内字符偏移 + 可校验片段」：另一台设备换字号后仍落回原句。
            // 拿不到章节 key（示例文本）时保留旧页码口径。
            locator = locator,
            updatedAt = iso8601Now(),
            cancelled = null,
            finishedChangedAt = finishedEventAt,
        )
        record = updated
        // 本机书每页直写；服务器书进长期同步队列（先落本机镜像，再防抖合并成一次
        // SMB 写），退出/后台再 flush，避免每翻一页一次网络往返。
        repo.saveRecordAsync(book, updated)
        // 本机进度刚进同步队列：立即插一轮被动同步，把这次更新推上去并顺带拉回
        // 对方设备的进度。本机书不参与同步，不发唤醒；节流在仓库里（15 秒窗口）。
        if (serverBook) repo.requestImmediatePassiveSync()
    }

    /** 页 → 跨排版锚点：小回跳、进度条回退都按「章节 key + 章内偏移」记，不按页号。 */
    fun anchorForPage(index: Int): ReaderAnchor? {
        val p = pages.getOrNull(index) ?: return null
        return ReaderAnchor(index, p.chapterKey, p.chapterStartOffset, pageLocator(index))
    }

    fun syncRewind() {
        rewindOffered = rewindTracker.offered
        rewindCause = rewindTracker.cause
        rewindTarget = rewindTracker.offeredTarget
    }

    fun goToReadingPage(
        target: Int,
        origin: PageChangeOrigin = PageChangeOrigin.Programmatic,
    ) {
        // 落页、回跳计数、写不写进度都走同一个纯函数闸门：程序化落页（恢复记录、
        // 重排、补落）永远不置位 userMovedPage，退出时也就不会把新排版页号写进记录。
        val landing = planPageLanding(pageIndex, target, pages.size, origin, userMovedPage) ?: return
        if (pageChangeCountsForRewind(origin)) {
            // 只有用户自己翻的页才计入「快速翻页」窗口；程序化落页、目录/进度/链接
            // 跳转都不走这里，所以不会把小回跳按钮误触发出来。
            anchorForPage(pageIndex)?.let { before ->
                rewindTracker.onUserTurn(System.currentTimeMillis(), before, landing.index)
                syncRewind()
            }
        }
        userMovedPage = landing.userMovedPage
        pageIndex = landing.index
        persistProgress(landing.index)
    }

    fun persistRecordNow() {
        record?.let { repo.saveRecordAsync(book, it, flush = true) }
        // 退出阅读器 / 退后台的最后一笔已经落盘：立刻插一轮被动同步，别等下一轮 30 秒。
        // 若此刻 App 已转入后台，仓库会直接忽略（前台才跑被动循环）。
        if (serverBook) repo.requestImmediatePassiveSync()
    }

    /**
     * 压一条跳转来路（目录 / 内链 / 标注 / 笔记 / 书签 / 搜索共用这一处）。
     *
     * 栈里存的是当前页的页首 locator 而不是裸页号：改字号 / 旋转重排后按当前排版重解析，
     * 返回落在原文字附近；没有章节 key（示例文本）时 `locator == null`，退回页号。
     * 同屏可见（双页模式下右页也算当前屏）不算跳转，不压栈。
     */
    fun pushJumpBack(target: Int, spread: Boolean) {
        if (pages.isEmpty() || target !in pages.indices) return
        if (isPageVisibleOnScreen(pageIndex, target, pages.size, spread)) return
        jumpBackStack = pushJumpBackMark(
            jumpBackStack,
            jumpBackMarkFor(pageIndex, pages.getOrNull(pageIndex), pageLocator(pageIndex)),
        )
    }

    /**
     * 内部链接跳转（P2-28）：目标页在分页阶段已按 anchor 解析好；
     * 跳转前记下来路，支持「返回上一处」。目标缺失时明确提示，不静默。
     */
    fun openInternalLink(targetPage: Int, anchorOffset: Int?, spread: Boolean) {
        if (pages.isEmpty()) return
        if (targetPage !in pages.indices) {
            showToast("找不到链接目标，链接可能指向本书之外")
            return
        }
        pushJumpBack(targetPage, spread)
        goToReadingPage(targetPage, PageChangeOrigin.UserJump)
    }

    /** 返回上一处：按当前排版重解析来路 locator；解析失败才用压栈时的页号兜底。 */
    fun jumpBack() {
        val mark = jumpBackStack.lastOrNull() ?: return
        jumpBackStack = jumpBackStack.dropLast(1)
        val target = resolveJumpBackPage(
            mark,
            chapters.orEmpty(),
            pageAnchorsFor(pages),
            pages.size,
        ) ?: return
        goToReadingPage(target, PageChangeOrigin.UserJump)
    }

    // Load record then parse/paginate content.
    LaunchedEffect(book.id) {
        if (repo.consumeSyncFailedFlag(book.id)) {
            showToast("上次的阅读进度未能同步到服务器，已保存在本机")
        }
        // 服务器书：先读服务器记录决定开书起点。服务器有记录 → 服务器标量 + 本机集合；
        // 无记录才首推本机；连不上 → 本机兜底。这里不再「有未同步改动就先同步一次」。
        val syncOutcome = if (serverBook) {
            try {
                repo.prepareRecordOnOpen(book)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        } else {
            null
        }
        if (syncOutcome is SyncOutcome.Conflict) {
            showToast("发现阅读进度冲突，请到书库卡片「更多」里选择保留哪一份")
        }
        // 服务器可达且该书记录存在时，`prepareRecordOnOpen` 已经把「服务器标量 + 本机集合」
        // 作为同步结果交回来（Synchronized / Pending），这里直接用，不再比较本机时间戳。
        // 万一开书时撞上并发冲突（服务器刚被另一台设备写），同样以服务器那份为进度起点。
        val syncedRecord = when (syncOutcome) {
            is SyncOutcome.Conflict -> chooseRecordOnOpen(syncOutcome.remote, syncOutcome.local).record
            else -> recordFromSyncOutcome(syncOutcome)
        }
        val loadAttempt = if (syncedRecord != null) {
            null
        } else {
            try {
                // 同样是 SMB 读：限时（P1-1），超时当「读不到」处理 → 下面退回本机镜像。
                repo.loadRecordForOpen(book)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }
        // 兜底分支（服务器没配置 / 不归这台服务器 / 记录读失败）：真正读到服务器时同样以
        // 服务器记录为进度权威（`chooseRecordOnOpen`）；退回本机副本时（usedLocalFallback）
        // 两份都是本机数据，仍按「较新一份」取，保证离线不降级。
        val loadedRecord = syncedRecord
            ?: if (loadAttempt?.usedLocalFallback == true) {
                preferFreshestRecord(loadAttempt.record, repo.localRecordMirror(book))
            } else {
                chooseRecordOnOpen(loadAttempt?.record, repo.localRecordMirror(book)).record
            }
        // 连不上服务器时同步结果是 Pending（本机副本），也要给一次明确提示。
        val offlineOpen = syncOutcome is SyncOutcome.Pending
        val usedFallback = syncedRecord == null &&
            (loadAttempt?.usedLocalFallback == true || loadAttempt == null)
        if ((usedFallback || offlineOpen) && serverBook && !fallbackNotified) {
            fallbackNotified = true
            showToast(
                if (!repo.settingsStore.settings.isConfigured) "服务器未配置，阅读记录暂存在本机"
                else "连不上服务器，显示本机保存的阅读进度"
            )
        }
        record = loadedRecord ?: BookRecord(
            bookKey = if (serverBook) SidecarStore.bookKeyForRelativePath(book.remotePath.orEmpty()) else book.id,
            relativePath = book.remotePath.orEmpty(),
            title = book.title,
        )
        val currentBook = repo.bookById(book.id) ?: book
        val start = readingStartForOpen(
            isFinished = currentBook.isFinished,
            progressBeforeFinish = currentBook.progressBeforeFinish,
            recordPage = record?.page,
            recordProgress = record?.progress ?: 0.0,
            recordLocator = record?.locator,
            bookProgress = currentBook.progress,
        )
        initialPageNumber = start.page
        initialProgress = start.progress
        initialLocator = start.locator
        val file = repo.parser.fileFor(book)
        if (file == null) {
            if (serverBook) {
                unavailable = UnavailableText(
                    title = "尚未下载到本机",
                    message = "《${book.title}》的文件还没有下载到本机。回到详情页点「下载到本机」，保存离线副本后再打开。",
                )
            } else {
                // 历史样书没有正文文件：回退示例文本，并明确提示（iOS 同款）。
                chapters = listOf(com.leo.bookself.services.ParsedChapter("示例内容", SAMPLE_READER_TEXT))
                showToast("这本书没有正文文件，当前显示的是示例内容")
            }
        } else {
            bookFile = file
            chaptersLoading = true
            chapters = withContext(Dispatchers.IO) {
                runCatching { BookPaginator.chaptersFor(file, book.format) }.getOrNull()
            }
            chaptersLoading = false
            if (chapters.isNullOrEmpty()) {
                unavailable = UnavailableText(
                    title = "无法解析正文",
                    message = "文件已在本机，但解析正文失败：文件可能已损坏。可以回到书库重新下载这本书，或换一个版本的文件。",
                )
            } else {
                // 旧坐标重新锚定（reanchor-1）：正文随解析器演进变化后，修复前写下的 `ep:`
                // 章内偏移会整体漂移。用 locator 自带的校验片段在当前正文里重新定位，
                // 命中即改、已是当前坐标即不动（幂等），判定不了就保守不动。
                val current = record
                val parsedChapters = chapters
                if (current != null && parsedChapters != null &&
                    !com.leo.bookself.services.FootnoteOffsetMigration.isMigrated(current)
                ) {
                    val outcome = withContext(Dispatchers.IO) {
                        com.leo.bookself.services.FootnoteOffsetMigration.migrate(
                            current,
                            chapterIndex = { key ->
                                val chapter = parsedChapters.firstOrNull { it.key == key }
                                if (chapter == null) {
                                    null
                                } else {
                                    com.leo.bookself.services.FootnoteChapterIndex.fromLinks(
                                        chapter.text,
                                        chapter.links.map { it.start to it.length },
                                    )
                                }
                            },
                        )
                    }
                    record = outcome.record
                    // 版本标记首次写入也要落盘：Android 没有 iOS 那样的本机台账，不落盘的话
                    // 每次打开书都会重新折叠整章再判一次（幂等但白费电纸书的电）。
                    if (outcome.changed ||
                        outcome.record.footnoteOffsetVersion != current.footnoteOffsetVersion
                    ) {
                        repo.saveRecordAsync(book, outcome.record)
                    }
                }
            }
        }
        preparing = false
    }

    // Repaginate is driven by the measured page box inside BoxWithConstraints below.

    // Reading session + brightness restore. 与 iOS 一致按秒累计：
    // 退到后台（ON_STOP）先结算再停表，回前台（ON_START）重新起表，避免后台虚增时长。
    var readingStartedAt by remember { mutableStateOf<Long?>(System.currentTimeMillis()) }
    val activity = remember(context) { context.findActivity() }
    val activityLifecycle = remember(activity) { activity as? androidx.lifecycle.LifecycleOwner }
    val originalBrightness = remember { activity?.window?.attributes?.screenBrightness ?: -1f }
    // 亮度滑杆必须是受控状态：只改 window.attributes 不会触发 Compose 重组，
    // 拇指会停在原位、看起来像滑杆坏了。-1（跟随系统）映射为 0.5 显示。
    var brightnessState by remember {
        mutableFloatStateOf(originalBrightness.takeIf { it >= 0f } ?: 0.5f)
    }

    fun settleReadingTime() {
        val started = readingStartedAt ?: return
        val seconds = (System.currentTimeMillis() - started) / 1000
        if (seconds > 0) {
            repo.readingPlan.addSeconds(seconds)
            // 退出阅读 / 进后台立即把当次时长并入 reading-plan.json（失败落 pending，
            // 下一轮前台同步重试）。不依赖本页的 rememberCoroutineScope。
            repo.requestReadingPlanSync(force = true, delayMs = 0L)
        }
        readingStartedAt = null
    }

    DisposableEffect(Unit) {
        val observer = LifecycleEventObserver { _, event ->
            // 事件 → 动作的映射放在 ReaderSession.readerLifecycleActions，便于单测：
            // 退后台要结算时长、立刻 flush 进度，回前台只重新起表。
            for (action in readerLifecycleActions(event.name)) {
                when (action) {
                    ReaderLifecycleAction.SettleReadingTime -> settleReadingTime()
                    ReaderLifecycleAction.FlushRecord -> {
                        // 整章页可能刚滚到别处：先把当前页内位置写进记录，再 flush。
                        if (pages.isNotEmpty()) persistProgress(pageIndex)
                        persistRecordNow()
                    }
                    ReaderLifecycleAction.StartReadingClock -> if (readingStartedAt == null) {
                        readingStartedAt = System.currentTimeMillis()
                    }
                }
            }
        }
        activityLifecycle?.lifecycle?.addObserver(observer)
        onDispose {
            activityLifecycle?.lifecycle?.removeObserver(observer)
            settleReadingTime()
            if (pages.isNotEmpty()) persistProgress(pageIndex)
            persistRecordNow()
            activity?.window?.attributes?.screenBrightness = originalBrightness
            activity?.window?.attributes = activity?.window?.attributes
        }
    }

    // 插图读取器：分页（Default 线程）与渲染（主线程）共用同一份宽高，退出时关闭 zip 句柄。
    // 只有 EPUB 有内嵌插图；PDF 的整页渲染不在本次范围内。
    val imageSource = remember(bookFile) {
        bookFile?.takeIf { book.format == com.leo.bookself.model.BookFormat.epub }
            ?.let { com.leo.bookself.services.BookImageSource(it) }
    }
    // 分页结果备忘：旋转回来 / 设置改回去 / 开书时窗口先给错尺寸，都是同一组参数重排整本书。
    // 和界面同生命周期（退出阅读器即释放），所以不会把分页结果留在内存里。
    val paginationMemo = remember(bookFile) { com.leo.bookself.services.BookPaginator.PaginationMemo() }
    DisposableEffect(imageSource) {
        onDispose { imageSource?.close() }
    }

    /**
     * 邻页插图预取接线：翻页落定（[pageIndex] 提交）后，在后台按 [prefetchNeighborPages]
     * 的计划预解下一页/上一页的插图——普通模式 ±1 页，E-Ink 只取 1 页（下一页）。
     *
     * - 不阻塞翻页：解码在 [Dispatchers.IO] 上，主线程只提交一个协程；
     * - 越界页由计划函数剔除；没有插图的页/尺寸无效的图自然跳过；
     * - 缓存满（`ImageDecodeCache.isFull`）由 `BookImageSource.prefetch` 内部判定并跳过，
     *   不会把用户正在看的当前页挤出 2 张的缓存；
     * - 尺寸由 `prefetch(PageImage)` 与渲染取同一映射，render key 一致，翻到该页直接命中。
     */
    LaunchedEffect(pages, pageIndex, imageSource, eInk, paginationPending) {
        val source = imageSource ?: return@LaunchedEffect
        if (paginationPending || pages.isEmpty()) return@LaunchedEffect
        val targets = prefetchNeighborPages(pageIndex, pages.size, eInk)
        if (targets.isEmpty()) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            // 连续翻页时旧协程会被取消：每张图前检查一次，别让过期邻页把新页挤出缓存。
            val jobContext = kotlinx.coroutines.currentCoroutineContext()
            prefetchPageImages(pages, targets) { image ->
                jobContext.ensureActive()
                source.prefetch(image)
            }
        }
    }

    Box(Modifier.fillMaxSize().background(background)) {
        if (preparing) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                androidx.compose.material3.CircularProgressIndicator()
                Spacer(Modifier.height(14.dp))
                Text("正在排版…", fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else if (unavailable != null) {
            val unavailableInfo = unavailable!!
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = 44.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(unavailableInfo.title, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = textColor)
                Spacer(Modifier.height(8.dp))
                Text(unavailableInfo.message, fontSize = 14.sp, color = textColor.copy(alpha = 0.6f), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                Spacer(Modifier.height(18.dp))
                Button(
                    onClick = onClose,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF9500)),
                    shape = CircleShape,
                ) { Text("返回", color = Color.White, fontWeight = FontWeight.SemiBold) }
            }
        } else {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val gutterPx = with(density) { 56.dp.roundToPx() }
                val marginAdjustmentPx = constraints.maxWidth * pageMargin
                val spreadSidePadding = with(density) { 28.dp + marginAdjustmentPx.toDp() }
                val sidePadPx = with(density) { spreadSidePadding.roundToPx() }
                // 双页每一栏的宽度（与下面 Row 的 weight + spacedBy(56.dp) 一致）：
                // 点击三分区必须按「栏宽」算，不能按整屏宽。
                val spreadColumnPx = ((constraints.maxWidth - sidePadPx * 2 - gutterPx) / 2).coerceAtLeast(1)
                // 双页只在「平板 + 横屏」出现（iOS 是 regular size class）：
                // Pixel 6 横屏宽 914dp 也会命中旧的 840dp 阈值，导致手机上双页。
                val isTablet = LocalConfiguration.current.smallestScreenWidthDp >= 600
                val spread = isTablet && constraints.maxWidth > constraints.maxHeight * 1.2f
                // 脚注弹窗在 Box 之外，「跳到注释」要按同一份双页可见范围判断（同屏不压返回栈）。
                SideEffect { if (spreadLayout != spread) spreadLayout = spread }
                val horizontalPad = if (spread) {
                    with(density) { 16.dp.roundToPx() }
                } else {
                    with(density) { (48.dp + marginAdjustmentPx.toDp()).roundToPx() }
                }
                // 页脚占用固定空间，正文视图及翻页手势在页脚前结束。
                val fontPx = with(density) { fontSize.sp.toPx() }
                val footerMetrics = readerFooterMetrics(density.density, fontPx)
                val footerButtonSize = footerMetrics.buttonSizeDp.dp
                val footerSidePadding = 18.dp
                val footerControlSpacing = 12.dp
                val footerVerticalPadding = footerMetrics.verticalPaddingDp.dp
                // 中央页码/进度条放在按钮同一带内（与 iOS 一致），带高 48dp。
                val footerLabelHeight = with(density) { 18.sp.toDp() }
                val footerProgressHeight = 26.dp
                // 按钮带 + 上下 padding 完全不压正文；正文底部再留一段随字号缩放的紧凑净距。
                val textToFooterGapPx = footerMetrics.textToFooterGapPx
                val footerSpacePx = footerMetrics.footerSpacePx
                val footerSpace = with(density) { footerSpacePx.toDp() }
                val topPadPx = with(density) { 52.dp.roundToPx() }
                val textWidthPx = if (spread) {
                    ((constraints.maxWidth - sidePadPx * 2 - gutterPx) / 2 - horizontalPad * 2)
                        .coerceAtLeast(1)
                } else {
                    (constraints.maxWidth - horizontalPad * 2).coerceAtLeast(1)
                }
                val textHeightPx = (constraints.maxHeight - topPadPx - footerSpacePx).coerceAtLeast(1)
                // 分页与正文 TextView 共用同一个 Typeface 实例（ReaderTypefaces 按 id+bold 缓存），
                // 这样 TextPaint 的字体度量完全相同，页底不会因为字体没对上而裁字。
                val loadedFont = remember(customFont, isBold, fontVersion) {
                    ReaderTypefaces.load(context, customFont, isBold)
                }
                val textStyle = BookPaginator.PageTextStyle(
                    textSizePx = fontPx,
                    typeface = loadedFont.typeface,
                    letterSpacingEm = charSpacing / fontSize,
                    lineSpacingMultiplier = lineMultiplier,
                    justify = allowJustify && customAlignment == "justified",
                    // 图注与 iOS 一致用固定小字号（12sp）；分页测量与渲染都读这一份，
                    // 图注占位高度才不会与实际绘制差一行。
                    captionTextSizePx = with(density) { 12.sp.toPx() },
                    // 显式传启动快照：设置面板预览（readerPreviewTypography）与正文必须
                    // 从同一份 PageTextStyle 的 effective 值出发，E-Ink 固定字距 0/行距 1.8。
                    eInk = eInk,
                )

                // 字体缺失（例如导入的字体文件被系统清理掉）必须看得见，不能悄悄换成系统字体。
                LaunchedEffect(loadedFont.plan.unavailableReason, fontVersion) {
                    loadedFont.plan.unavailableReason?.let { fontNotice = it }
                }

                LaunchedEffect(
                    chapters, textWidthPx, textHeightPx, fontSize, lineMultiplier,
                    charSpacing, customFont, isBold, allowJustify, customAlignment, fontVersion,
                    imageSource,
                ) {
                    val source = chapters ?: return@LaunchedEffect
                    // 版心还没量准（窗口过渡 / 键盘 / 旋转中间帧）就先别排：拿几十 px 的高度
                    // 会把整本书排成一行一页，白耗 CPU 与内存，真实尺寸到了还得重排。
                    val minWidth = with(density) { 120.dp.roundToPx() }
                    val minHeight = with(density) { 120.dp.roundToPx() }
                    if (!pageBoxIsUsable(textWidthPx, textHeightPx, minWidth, minHeight)) return@LaunchedEffect
                    paginationPending = true
                    try {
                        // 同一组参数（含插图读取器）重排：直接复用上一次结果，不必再量一遍整本书。
                        val layoutKey = textStyle.layoutKey()
                        val cached = paginationMemo.get(
                            source, textWidthPx, textHeightPx, layoutKey, imageSource,
                        )
                        val result = cached ?: withContext(Dispatchers.Default) {
                            // 阻塞分页必须能被取消打断（P2-17）：字号/行距滑杆每提交一次都会
                            // 取消上一次重排，旧协程若一路排到底，CPU 会连续打满并堆叠多次全量排版。
                            val job = kotlinx.coroutines.currentCoroutineContext()
                            try {
                                BookPaginator.paginate(
                                    source, textWidthPx, textHeightPx, textStyle, imageSource,
                                    isCancelled = { !job.isActive },
                                )
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                null
                            }
                        }
                        // 分页失败（抛异常）、被取消（空页）时保留上一份可用页；首次打开时会
                        // 继续显示「正在排版…」。分页器内部已有「保守估算切页」兜底。
                        if (result == null || !acceptPaginationResult(result)) return@LaunchedEffect
                        // 只有现算出来的结果才进备忘；缓存命中的本来就在里面。
                        if (cached == null) {
                            paginationMemo.put(
                                source, textWidthPx, textHeightPx, layoutKey, imageSource, result,
                            )
                        }
                        // 命中的就是当前这份结果（例如旋转回原方向）：页号在原处，不用恢复。
                        if (result.pages === pages) return@LaunchedEffect
                        val old = pages
                        val oldPage = old.getOrNull(pageIndex)
                        // 重排是程序化落页：清掉进行中的转场动画，也不计入回跳窗口，
                        // 更不能置位 userMovedPage（否则退出时会把新排版页号写成进度）。
                        turnAnim.stop()
                        turnInFlight = false
                        turnDragging = false
                        queuedTurns = 0
                        turnActive = false
                        turnOffset = 0f
                        pages = result.pages
                        // 返回栈跟着换排版重映射：栈里存 locator，返回时按新排版重解析；
                        // 旧页号兜底也按「章节 key + 章内起点」挪到新页。
                        jumpBackStack = remapJumpBackStack(jumpBackStack, old, result.pages, chapters.orEmpty())
                        val restoredIndex = if (oldPage != null) {
                            // 改字号 / 旋转：按旧页的「章节 key + 章内起点」选新页。
                            restoreAfterRepagination(oldPage, result.pages, pageIndex)
                        } else {
                            // 首次排版：progress/page 是跨端一致的位置权威；locator 只在
                            // progress 缺失时兜底，或与 progress 换算页偏差很小时精修落页。
                            // 服务器上的 locator 可能只是章节级锚点，直接按它落页会跳回章首。
                            resolveReadingPage(
                                locatorPage = restoredPageFor(result.pages),
                                pageNumber = initialPageNumber,
                                progress = initialProgress,
                                pageCount = result.pages.size,
                            )
                        }
                        pageIndex = restoredIndex
                    } finally {
                        // 被新参数取消的旧重排不要把「正在排版…」清掉：新 effect 已经置 true。
                        if (isActive) paginationPending = false
                    }
                }

                val displayIndex = if (spread) pageIndex - pageIndex % 2 else pageIndex
                val page = pages.getOrNull(displayIndex)
                val pageStep = if (spread) 2 else 1
                val screenWidthPx = constraints.maxWidth
                // 「淡化」模式同样走可打断模型，只是把位移换成透明度。
                // E-Ink Mode / 直接切页：无转场动画，落页即换页。
                val instantTurn = eInk || pageTurn == "instant"
                val fadeMode = pageTurn == "fade" && !instantTurn

                // ------------------------------------------------------------------
                // 可打断的横向翻页：touch → turnOffset（0 当前页 / ±1 邻页就位）
                // ------------------------------------------------------------------

                /** 平滑落定：取消 → 回 0；未过阈值 → 回 0；都不提交、不写进度。 */
                fun settleTurn(from: Float, to: Float) {
                    if (instantTurn) {
                        turnOffset = to
                        turnActive = false
                        turnInFlight = false
                        return
                    }
                    val gen = turnGen + 1
                    turnGen = gen
                    turnScope.launch {
                        turnAnim.snapTo(from)
                        turnAnim.animateTo(
                            to,
                            spring(stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow),
                        ) { if (turnGen == gen) turnOffset = value }
                        if (turnGen != gen) return@launch
                        turnOffset = to
                        turnActive = false
                        turnInFlight = false
                    }
                }

                /** 点击左 1/6 / 右 1/6：同向连点排队继续翻，反向点一下取消排队。 */
                var startTurn: (Int) -> Unit = { }

                /** 提交：动画滑到邻页就位，同一帧换页并归零，视觉连续、进度只写一次。 */
                fun commitTurn(target: Int, fromOffset: Float, direction: Int) {
                    if (instantTurn) {
                        // 直接切页：不做位移动画，也不排邻页；一次状态快照内落页。
                        turnGen += 1
                        turnScope.launch { turnAnim.stop() }
                        turnActive = false
                        turnInFlight = false
                        turnDragging = false
                        queuedTurns = 0
                        Snapshot.withMutableSnapshot {
                            turnOffset = 0f
                            goToReadingPage(target, PageChangeOrigin.UserTurn)
                        }
                        return
                    }
                    val gen = turnGen + 1
                    turnGen = gen
                    turnActive = true
                    turnInFlight = true
                    turnScope.launch {
                        turnAnim.snapTo(fromOffset)
                        turnAnim.animateTo(
                            if (direction > 0) 1f else -1f,
                            tween(140, easing = FastOutSlowInEasing),
                        ) { if (turnGen == gen) turnOffset = value }
                        if (turnGen != gen) return@launch
                        Snapshot.withMutableSnapshot {
                            turnOffset = 0f
                            goToReadingPage(target, PageChangeOrigin.UserTurn)
                        }
                        turnActive = false
                        turnInFlight = false
                        val queued = queuedTurns
                        if (queued != 0) {
                            val next = if (queued > 0) 1 else -1
                            queuedTurns -= next
                            turnScope.launch { startTurn(next) }
                        }
                    }
                }

                startTurn = { direction ->
                    if (pages.isNotEmpty()) {
                        if (turnInFlight || turnDragging) {
                            queuedTurns = queuedTurnsAfterTap(queuedTurns, direction)
                            if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                                android.util.Log.d("BookselfTurn", "tap dir=$direction QUEUED=$queuedTurns page=$pageIndex")
                            }
                        } else {
                            val target = turnTarget(pageIndex, pages.size, direction, spread)
                            if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                                android.util.Log.d("BookselfTurn", "tap dir=$direction START page=$pageIndex target=$target queued=$queuedTurns")
                            }
                            if (target != pageIndex) commitTurn(target, 0f, direction)
                        }
                    }
                }

                /** 起飞：滑出动画期间再来横拖，从「当前可见位置」接管，不跳回整页。 */
                fun beginTurnDrag() {
                    if (pages.isEmpty()) return
                    val tookOver = turnInFlight
                    // +1 让还在跑的那段动画立刻失去写权限；随后 snapTo 把它取消掉。
                    turnGen += 1
                    turnScope.launch { turnAnim.snapTo(turnOffset) }
                    turnInFlight = false
                    queuedTurns = 0
                    turnDragging = true
                    turnActive = true
                    dragBaseOffset = turnOffset
                    // 直接切页不做跟手位移：不组合相邻页，松手时按位移/速度提交。
                    if (instantTurn) turnActive = false
                    if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                        android.util.Log.d(
                            "BookselfTurn",
                            "TAKEOVER=$tookOver base=$dragBaseOffset page=$pageIndex",
                        )
                    }
                }

                fun dragTurn(dxPx: Float, widthPx: Int) {
                    if (!turnDragging || instantTurn) return
                    turnOffset = turnOffsetAfterDrag(dxPx, widthPx, dragBaseOffset)
                    if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                        android.util.Log.d("BookselfTurn", "DRAG move offset=$turnOffset base=$dragBaseOffset active=$turnActive")
                    }
                }

                fun endTurnDrag(dxPx: Float, velocityX: Float, widthPx: Int) {
                    if (!turnDragging) return
                    turnDragging = false
                    val offset = turnOffsetAfterDrag(dxPx, widthPx, dragBaseOffset)
                    val target = when (turnSettleFor(offset, velocityX)) {
                        TurnSettle.SnapBack -> null
                        TurnSettle.Forward -> turnTarget(pageIndex, pages.size, 1, spread)
                        TurnSettle.Backward -> turnTarget(pageIndex, pages.size, -1, spread)
                    }
                    when {
                        target == null -> settleTurn(offset, 0f)
                        // 到头了（第一页/最后一页）：没有邻页可翻，平滑落回。
                        target == pageIndex -> settleTurn(offset, 0f)
                        else -> commitTurn(target, offset, if (target > pageIndex) 1 else -1)
                    }
                }

                fun cancelTurnDrag() {
                    if (!turnDragging) return
                    turnDragging = false
                    // 取消（系统收回手势 / 竖屏接管）：平滑落回，不提交、不写进度。
                    settleTurn(turnOffset, 0f)
                }

                /** 小回跳：回到「这一批操作之前」的正文锚点，按 ReaderLocator 在当前排版重解析。 */
                fun rewindToBatchStart() {
                    // take() 会清空 cause，提示文案要先用掉这一次的值再取锚点，
                    // 否则进度拖动触发也会被说成「快速翻页」。
                    val cause = rewindTracker.cause
                    val anchor = rewindTracker.take() ?: return
                    syncRewind()
                    val resolved = ReaderLocator.pageIndex(
                        anchor.chapterKey,
                        anchor.chapterStartOffset,
                        pageAnchorsFor(pages),
                    ) ?: anchor.pageIndex
                    // 回跳本身是程序化落页：不计数、不过动画、不会反过来再触发一次。
                    turnGen += 1
                    turnInFlight = false
                    queuedTurns = 0
                    turnDragging = false
                    turnActive = false
                    turnOffset = 0f
                    goToReadingPage(
                        resolved.coerceIn(0, (pages.size - 1).coerceAtLeast(0)),
                        PageChangeOrigin.UserJump,
                    )
                    showToast(if (cause == RewindCause.ProgressJump) "已回到拖动前的位置" else "已回到快速翻页前")
                }

                val renderPage: @Composable (Int, Int, PageTouchBox) -> Unit =
                    { idx, hPad, touchBox ->
                        PageText(
                            page = pages.getOrNull(idx),
                            pageIndex = idx,
                            record = record,
                            style = textStyle,
                            color = textColor,
                            imageSource = imageSource,
                            horizontalPadPx = hPad,
                            topPadPx = topPadPx,
                            contentHeightPx = textHeightPx,
                            pageLeftPx = touchBox.leftPx,
                            pageWidthPx = touchBox.widthPx,
                            onTapLeft = { startTurn(-1) },
                            onTapRight = { startTurn(+1) },
                            onTapCenter = { chromeVisible = !chromeVisible },
                            onTurnDragStart = { beginTurnDrag() },
                            onTurnDrag = { dx -> dragTurn(dx, screenWidthPx) },
                            onTurnDragEnd = { dx, velocity -> endTurnDrag(dx, velocity, screenWidthPx) },
                            onTurnDragCancel = { cancelTurnDrag() },
                            onOpenLink = { targetPage, anchorOffset -> openInternalLink(targetPage, anchorOffset, spread) },
                            onOpenFootnote = { note, targetPage, anchorOffset ->
                                // preventDefault：只弹面板，不挪页/不压返回栈（Apple Books 同款）。
                                footnotePopup = FootnotePopupState(note, targetPage, anchorOffset)
                            },
                            onHighlight = { start, end, quote, locator ->
                                colorDialog = SelectionMark(idx, start, end, quote, locator)
                            },
                            onNote = { start, end, quote, locator ->
                                val mark = SelectionMark(idx, start, end, quote, locator)
                                noteDraft = existingNoteFor(mark)?.text.orEmpty()
                                noteDialog = mark
                            },
                            onOpenNote = { start, end, quote, locator ->
                                // 笔记首字笔形图标：复用同一套笔记面板，按原 locator 定位既有笔记。
                                val mark = SelectionMark(idx, start, end, quote, locator)
                                noteDraft = existingNoteFor(mark)?.text.orEmpty()
                                noteDialog = mark
                            },
                            onRemoveHighlights = { updated ->
                                record = updated
                                persistRecordNow()
                            },
                            onSearchInBook = { text ->
                                searchDraft = text
                                showSearch = true
                            },
                        )
                    }

                // 一屏 = 单页或横屏双页；[fraction] 是这一屏相对视口的位移（单位：页宽）。
                val renderScreen: @Composable (Int, Float) -> Unit = { idx, fraction ->
                    val alpha = if (fadeMode) (1f - abs(fraction)).coerceIn(0f, 1f) else 1f
                    val shift = if (fadeMode) 0f else fraction
                    Box(
                        Modifier
                            .fillMaxSize()
                            .graphicsLayer { this.alpha = alpha }
                            .offset { IntOffset((shift * screenWidthPx).roundToInt(), 0) },
                    ) {
                        if (spread) {
                            Row(
                                modifier = Modifier.fillMaxSize().padding(horizontal = spreadSidePadding),
                                horizontalArrangement = Arrangement.spacedBy(56.dp),
                            ) {
                                Box(Modifier.weight(1f)) {
                                    renderPage(idx, horizontalPad, PageTouchBox(sidePadPx, spreadColumnPx))
                                }
                                Box(Modifier.weight(1f)) {
                                    if (idx + 1 < pages.size) {
                                        renderPage(
                                            idx + 1,
                                            horizontalPad,
                                            // 右栏起点 = 左边距 + 栏宽 + 栏间距
                                            PageTouchBox(sidePadPx + spreadColumnPx + gutterPx, spreadColumnPx),
                                        )
                                    } else {
                                        Spacer(Modifier.fillMaxSize())
                                    }
                                }
                            }
                        } else {
                            renderPage(idx, horizontalPad, PageTouchBox(0, screenWidthPx))
                        }
                    }
                }

                if (pages.isNotEmpty()) {
                    Box(Modifier.fillMaxSize().padding(bottom = footerSpace).clipToBounds()) {
                        // 当前屏：跟着手指/动画移动（turnOffset 是唯一渲染源）。
                        renderScreen(displayIndex, -turnOffset)
                        // 转场或跟手期间把相邻屏也组合好：新横拖要能「接管当前可见位置」，
                        // 邻页必须已经在正确位置，接管时才不会白屏或闪一帧旧页。
                        if (turnActive) {
                            val forwardIndex = displayIndex + pageStep
                            val backwardIndex = displayIndex - pageStep
                            if (forwardIndex < pages.size) renderScreen(forwardIndex, 1f - turnOffset)
                            if (backwardIndex >= 0) renderScreen(backwardIndex, -1f - turnOffset)
                        }
                    }
                }

                if (pages.isEmpty() && unavailable == null) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        androidx.compose.material3.CircularProgressIndicator(color = textColor.copy(alpha = 0.6f))
                        Spacer(Modifier.height(14.dp))
                        Text("正在排版…", fontSize = 15.sp, color = textColor.copy(alpha = 0.6f))
                    }
                } else if (paginationPending) {
                    // 重排期间保留上一份页：可以照常横向翻，只叠一条不可点的提示。
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Surface(
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.82f),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(
                                "正在排版…",
                                fontSize = 13.sp,
                                color = textColor.copy(alpha = 0.7f),
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                        }
                    }
                }

                if (page != null && chromeVisible) {
                    Text(
                        // 与 iOS `chromeCenterLabel` 同口径；横屏双页也用同一句，
                        // 页码信息全部由页眉承担（竖屏页脚另有 x / 总页数）。
                        text = "${page.chapterTitle} · ${page.pageInChapter + 1}/${page.pagesInChapter}",
                        fontSize = 13.sp,
                        color = textColor.copy(alpha = 0.55f),
                        maxLines = 1,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 22.dp),
                    )
                }

                if (pages.isNotEmpty()) {
                    var dragState by remember { mutableStateOf<ProgressDragState>(ProgressDragState.Idle) }
                    val previewPage = (dragState as? ProgressDragState.Dragging)?.previewPage
                    // 拖动加粗只缩放绘制层（graphicsLayer），不参与布局：命中区、坐标
                    // 与页码行位置都不变，正文和回跳钮不会被挤压；松手/取消平滑复原。
                    val progressBarScale by animateFloatAsState(
                        targetValue = if (!eInk && dragState is ProgressDragState.Dragging) 1.8f else 1f,
                        // E-Ink 下时长归零（直切）；普通模式保持 160ms。
                        animationSpec = tween(durationMillis = EinkMotion.duration(160), easing = FastOutSlowInEasing),
                        label = "progressBarThickness",
                    )
                    // 预览页所属章节：EPUB 有章节元数据才提示「第 N 章」，PDF 只留页码。
                    val previewChapterHint = previewPage?.let { index ->
                        pages.getOrNull(index)?.let { preview ->
                            scrubChapterHint(
                                chapterTitle = preview.chapterTitle,
                                chapterIndex = preview.chapterIndex,
                                hasChapterMetadata = book.format != com.leo.bookself.model.BookFormat.pdf,
                            )
                        }
                    }
                    val shownPage = previewPage ?: pageIndex
                    val shownProgress = (shownPage + 1).toFloat() / pages.size
                    val canScrub = chromeVisible && pages.size > 1
                    val showRewind = rewindOffered && !turnDragging
                    Column(
                        modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                            .padding(horizontal = footerSidePadding, vertical = footerVerticalPadding),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(footerControlSpacing),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // 两侧槽位始终保留：显隐按钮时，轨道和拖动坐标保持原位。
                            // 链接/目录跳转后，返回钮统一落在左下角（与 iOS 一致），
                            // 与「撤销回跳」互斥，同一槽位只出现一个按钮。
                            Box(Modifier.size(footerButtonSize)) {
                                when (footerLeadingAction(jumpBackStack.isNotEmpty(), showRewind)) {
                                    FooterLeadingAction.JumpBack -> ReaderCircle(
                                        Icons.AutoMirrored.Filled.ArrowBack,
                                        "回到链接跳转前的位置",
                                        background,
                                        textColor,
                                        onClick = ::jumpBack,
                                    )
                                    FooterLeadingAction.Rewind -> ReaderCircle(
                                        Icons.AutoMirrored.Filled.Undo,
                                        if (rewindCause == RewindCause.ProgressJump) {
                                            "回到拖动前的位置"
                                        } else {
                                            "回到快速翻页前"
                                        },
                                        background,
                                        textColor,
                                        onClick = ::rewindToBatchStart,
                                    )
                                    FooterLeadingAction.None -> Unit
                                }
                            }
                            if (spread) {
                                Spacer(Modifier.weight(1f))
                            } else {
                                // 中央进度条 + 页码与左右按钮同一带内（与 iOS 一致），
                                // 两者各有独立命中区：上 26dp 拖进度，下 18dp 点页码跳页。
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(footerButtonSize)
                                        .semantics {
                                            contentDescription = "阅读进度"
                                            progressBarRangeInfo = ProgressBarRangeInfo(shownProgress, 0f..1f)
                                        },
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center,
                                ) {
                                    Box(
                                        Modifier
                                            .fillMaxWidth()
                                            .height(footerProgressHeight)
                                            .then(
                                                if (canScrub) {
                                                    Modifier.pointerInput(pages.size, pageIndex, chromeVisible) {
                                                        detectHorizontalDragGestures(
                                                            onDragStart = { offset ->
                                                                // 只有横拖过阈值才会到这里：空点不跳。
                                                                val page = progressPageForX(
                                                                    offset.x, size.width, pages.size,
                                                                )
                                                                dragState = ProgressDragState.Dragging(pageIndex, page)
                                                            },
                                                            onHorizontalDrag = { change, _ ->
                                                                change.consume()
                                                                val from = (dragState as? ProgressDragState.Dragging)?.fromPage
                                                                    ?: pageIndex
                                                                val page = progressPageForX(
                                                                    change.position.x, size.width, pages.size,
                                                                )
                                                                dragState = ProgressDragState.Dragging(from, page)
                                                            },
                                                            onDragEnd = {
                                                                val from = (dragState as? ProgressDragState.Dragging)?.fromPage
                                                                    ?: pageIndex
                                                                // 松手只提交一次；提交后复用回跳钮回到拖动前。
                                                                val target = dragState.takeCommit()
                                                                dragState = ProgressDragState.Idle
                                                                if (target != null) {
                                                                    anchorForPage(from)?.let { before ->
                                                                        rewindTracker.onJumpCommitted(System.currentTimeMillis(), before)
                                                                        syncRewind()
                                                                    }
                                                                    turnGen += 1
                                                                    turnInFlight = false
                                                                    queuedTurns = 0
                                                                    turnDragging = false
                                                                    turnActive = false
                                                                    turnOffset = 0f
                                                                    goToReadingPage(target, PageChangeOrigin.UserJump)
                                                                }
                                                            },
                                                            onDragCancel = { dragState = ProgressDragState.Idle },
                                                        )
                                                    }
                                                } else {
                                                    Modifier
                                                },
                                            ),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        LinearProgressIndicator(
                                            progress = { shownProgress },
                                            modifier = Modifier.fillMaxWidth().height(3.dp).clearAndSetSemantics {}
                                                .graphicsLayer { scaleY = progressBarScale },
                                            color = textColor.copy(alpha = if (chromeVisible) 0.75f else 0.55f),
                                            trackColor = textColor.copy(alpha = 0.16f),
                                        )
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth().height(footerLabelHeight),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        if (previewChapterHint != null) {
                                            Text(
                                                text = "$previewChapterHint · ",
                                                modifier = Modifier.weight(1f, fill = false),
                                                fontSize = 12.sp,
                                                color = textColor.copy(alpha = 0.60f),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        Text(
                                            text = "${shownPage + 1} / ${pages.size}",
                                            modifier = Modifier.clickable(onClickLabel = "跳页") {
                                                jumpPageText = ""
                                                jumpPageDialog = true
                                            },
                                            fontSize = 12.sp,
                                            color = textColor.copy(alpha = 0.60f),
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                            Box(Modifier.size(footerButtonSize)) {
                                androidx.compose.animation.AnimatedVisibility(visible = chromeVisible && page != null, enter = chromeEnter, exit = chromeExit) {
                                    ReaderCircle(Icons.Filled.MoreVert, "更多", background, textColor) { showMenu = true }
                                    DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                                        DropdownMenuItem(text = { Text("目录") }, onClick = { showMenu = false; showContents = true })
                                        DropdownMenuItem(
                                            text = { Text("跳页") },
                                            onClick = {
                                                showMenu = false
                                                jumpPageText = ""
                                                jumpPageDialog = true
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("搜索书籍") },
                                            // 清掉上次「选区搜索」留下的词，否则一打开就显示旧结果。
                                            onClick = { showMenu = false; searchDraft = ""; showSearch = true },
                                        )
                                        DropdownMenuItem(text = { Text("主题与设定") }, onClick = { showMenu = false; showSettings = true })
                                        DropdownMenuItem(text = { Text("共享") }, onClick = {
                                            showMenu = false
                                            val shareText = pages.getOrNull(pageIndex)?.text.orEmpty()
                                            val intent = Intent(Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(Intent.EXTRA_TEXT, shareText)
                                            }
                                            context.startActivity(Intent.createChooser(intent, "共享"))
                                        })
                                    }
                                }
                            }
                        }
                    }
                }

                androidx.compose.animation.AnimatedVisibility(visible = chromeVisible && page != null, modifier = Modifier.fillMaxSize(), enter = chromeEnter, exit = chromeExit) {
                    Box(Modifier.fillMaxSize()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ReaderCircle(Icons.Filled.Close, "关闭", background, textColor, onClick = onClose)
                            // 链接/目录跳转的返回钮不在页眉：统一放在页脚左下角（与 iOS 一致）。
                            Spacer(Modifier.weight(1f))
                            val bookmarked = pageIsBookmarked(pageIndex)
                            ReaderCircle(
                                icon = if (bookmarked) Icons.Filled.Bookmark else Icons.Filled.BookmarkBorder,
                                label = "书签",
                                background = background,
                                textColor = textColor,
                                // iOS：已加书签时 bookmark.fill + .red；未加时普通正文色。
                                tint = if (bookmarked) Color.Red else textColor,
                                onClick = {
                                    val current = record ?: return@ReaderCircle
                                    // 新书签锚在章节字符偏移；已有书签按当前排版解析到页，
                                    // 换字号后图标仍亮在同一句，不会重复添加同页书签。
                                    val toggle = toggleBookmark(
                                        current.bookmarks,
                                        pageIndex,
                                        locator = pageLocator(pageIndex),
                                        pageOf = { bookmarkPage(it) },
                                    )
                                    val now = iso8601Now()
                                    // 移除书签必须写墓碑：否则另一台设备 / 服务器副本按 id 并集
                                    // 合并时会把这条书签加回来（「删了又出现」）。
                                    record = current.copy(bookmarks = toggle.bookmarks, updatedAt = now)
                                        .deleting(RecordDeletion.Kind.bookmark, toggle.removedIds, now)
                                    persistRecordNow()
                                    showToast(if (toggle.removed) "已移除书签" else "已添加书签")
                                },
                            )
                        }

                    }
                }

                // Only explicit reader actions persist page changes (see goToReadingPage).
            }
        }

        toast?.let { message ->
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = CircleShape,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 52.dp),
            ) {
                Text(message, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
            }
            LaunchedEffect(message) {
                kotlinx.coroutines.delay(1400)
                if (toast == message) toast = null
            }
        }

        // 字体文件缺失（例如导入的授权文件被清理）：必须明确说出来，而不是静默换字体。
        fontNotice?.let { notice ->
            LaunchedEffect(notice) {
                showToast(notice)
                fontNotice = null
            }
        }
    }

    // Dialogs and panels live outside the page Box but inside the composable.
    // 设置面板直接展开到内容高度：默认半展开会把六色主题和「自订主题」压在屏幕底边以下。
    val settingsSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    if (showSettings) {
        ModalBottomSheet(
            onDismissRequest = { showSettings = false },
            containerColor = MaterialTheme.colorScheme.surface,
            sheetState = settingsSheetState,
        ) {
            ReaderSettingsSheet(
                theme = theme,
                themes = ReaderThemes,
                fontSize = fontSize,
                dark = dark,
                pageTurn = pageTurn,
                eInk = eInk,
                appearance = readerAppearance,
                brightness = brightnessState,
                onTheme = { themeRaw = it; prefs.edit().putString("bookself.reader.theme", it).apply() },
                onFontSize = { fontSize = it; prefs.edit().putFloat("bookself.reader.fontSize", it).apply() },
                onBrightness = { value ->
                    // 先更新 Compose 状态（滑杆拇指跟手），再写窗口属性。
                    brightnessState = value
                    activity?.let { act ->
                        val attrs = act.window.attributes
                        attrs.screenBrightness = value.coerceIn(0.01f, 1f)
                        act.window.attributes = attrs
                    }
                },
                onPageTurn = { pageTurn = it; prefs.edit().putString("bookself.reader.pageTurn", it).apply() },
                onAppearance = {
                    readerAppearance = it
                    prefs.edit().putString("bookself.reader.appearance", it).apply()
                },
                onCustomize = { showSettings = false; showCustomTheme = true },
                onClose = { showSettings = false },
            )
        }
    }

    // 字体导入：系统文件选择器 → 校验 family 名 → 落盘 filesDir/fonts → 重新解析字体。
    // 选择器返回时对话框早已关闭，所以目标字体单独存在 importingFont 里（不能从对话框状态读）。
    var importingFont by remember { mutableStateOf<ReaderFontOption?>(null) }
    val fontImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val option = importingFont
        importingFont = null
        if (uri == null || option == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) { ReaderTypefaces.import(context, uri, option.id) }
            when (result) {
                is ReaderTypefaces.ImportResult.Success -> {
                    fontVersion += 1
                    customFont = option.id
                    prefs.edit().putString(ReaderFonts.PREF_KEY, option.id).apply()
                    fontNotice = null
                    android.util.Log.i("BookselfFonts", "import ok id=${option.id} family=${result.familyName}")
                    // 主界面口径：导入项只显示通用名，真实 family 只进上面的日志。
                    showToast(
                        if (option.id == ReaderFonts.ImportedId) ReaderFonts.importedDisplayName()
                        else "已导入字体文件",
                    )
                }
                is ReaderTypefaces.ImportResult.WrongFont -> {
                    android.util.Log.w("BookselfFonts", "import rejected id=${option.id} family=${result.familyName}")
                    // 防御性通用文案：当前只有通用导入项可导入（WrongFont 不可达），
                    // 未来若给固定项加导入槽，真实 family 也只能留在日志里，不能进 toast。
                    showToast("字体文件不包含「${option.label}」所需的字形，已拒绝导入")
                }
                is ReaderTypefaces.ImportResult.Failed -> {
                    android.util.Log.w("BookselfFonts", "import failed id=${option.id} reason=${result.message}")
                    showToast(result.message)
                }
            }
        }
    }

    // 首次导入与「更换字体文件…」共用同一个入口：始终走 SAF picker；启动失败要有 toast，
    // 不能像以前那样 runCatching 静默吞掉（P2-10）。
    val launchFontImport: (ReaderFontOption) -> Unit = { option ->
        importingFont = option
        runCatching { fontImportLauncher.launch(arrayOf("*/*")) }
            .onFailure { error ->
                importingFont = null
                showToast("无法打开文件选择器：${error.message ?: "未知错误"}")
            }
    }

    if (showCustomTheme) {
        val fontPlans = remember(fontVersion) { ReaderTypefaces.plans(context) }
        val appliedFont = remember(customFont, isBold, fontVersion) {
            ReaderTypefaces.load(context, customFont, isBold)
        }
        ModalBottomSheet(onDismissRequest = { showCustomTheme = false }, containerColor = MaterialTheme.colorScheme.surface) {
            CustomThemeSheet(
                previewText = pages.getOrNull(pageIndex)?.text.orEmpty().lineSequence()
                    .map(String::trim).firstOrNull(String::isNotEmpty).orEmpty(),
                fontSize = fontSize,
                lineMultiplier = lineMultiplier,
                charSpacing = charSpacing,
                pageMargin = pageMargin,
                // E-Ink 下预览必须按正文 effective 参数（字距 0 / 行距 1.8）渲染，
                // 否则滑杆拖了字距/行距、正文却固定，预览会误导用户。
                eInk = eInk,
                bold = customBold,
                fontFamily = customFont,
                appliedFontLabel = ReaderFonts.importedDisplayLabel(appliedFont.plan)
                    ?: "${appliedFont.faceName}（${appliedFont.sourceLabel}）",
                // chip 要读实际加载结果：内置字体文件在但解析失败时，plans() 仍说可用，
                // 必须用回退 plan 覆盖该字体 chip，避免与「当前：系统默认字体」矛盾。
                appliedPlan = appliedFont.plan,
                // 预览必须复用正文实际用的 Typeface 与纸色/字色（P2-26）：
                // 以前用 BookPaginator.typefaceFor 只认 songti/serif，导入字体/内置字体都显示成系统 sans。
                previewTypeface = appliedFont.typeface,
                previewPaper = previewPaper(theme, dark),
                fontPlans = fontPlans,
                alignment = customAlignment,
                allowJustify = allowJustify,
                onFontSize = { fontSize = it; prefs.edit().putFloat(ReaderFonts.FONT_SIZE_PREF_KEY, it).apply() },
                onLine = { lineMultiplier = it; prefs.edit().putFloat("bookself.reader.lineHeight", it).apply() },
                onSpacing = { charSpacing = it; prefs.edit().putFloat("bookself.reader.charSpacing", it).apply() },
                onMargin = { pageMargin = it; prefs.edit().putFloat("bookself.reader.pageMargin", it).apply() },
                onBold = { customBold = it; prefs.edit().putBoolean("bookself.reader.bold", it).apply() },
                onFont = { customFont = it; prefs.edit().putString(ReaderFonts.PREF_KEY, it).apply() },
                // 通用「导入字体」直接开系统文件选择器；其余不可用项只提示「没有可用文件」，
                // 不再进入对当前目录不可达的许可对话框（那些项没有 importedFileName，旧对话框
                // 的「选择字体文件」实际是 no-op，P2-5）。
                onFontUnavailable = { option ->
                    if (option.id == ReaderFonts.ImportedId) {
                        launchFontImport(option)
                    } else {
                        showToast("「${option.label}」没有可用的字体文件，当前已用系统字体")
                    }
                },
                // 已导入项也可以重新选文件：单击仍是选中，次级入口「更换字体文件…」走这里。
                onFontReplace = launchFontImport,
                onAlignment = { customAlignment = it; prefs.edit().putString("bookself.reader.customAlignment", it).apply() },
                onJustify = { allowJustify = it; prefs.edit().putInt("bookself.reader.allowJustify", if (it) 1 else 0).apply() },
                onReset = {
                    fontSize = ReaderFonts.DEFAULT_FONT_SIZE
                    lineMultiplier = 2f
                    charSpacing = 0f
                    pageMargin = 0.02f
                    customBold = false
                    prefs.edit()
                        .putFloat(ReaderFonts.FONT_SIZE_PREF_KEY, ReaderFonts.DEFAULT_FONT_SIZE)
                        .putFloat("bookself.reader.lineHeight", 2f)
                        .putFloat("bookself.reader.charSpacing", 0f)
                        .putFloat("bookself.reader.pageMargin", 0.02f)
                        .putBoolean("bookself.reader.bold", false)
                        .apply()
                },
            )
        }
    }

    if (showContents) {
        AlertDialog(
            onDismissRequest = { showContents = false },
            title = { Text("目录", fontWeight = FontWeight.Bold) },
            text = {
                val chapterList = chapters.orEmpty()
                val highlights = record?.highlights.orEmpty()
                val notes = record?.notes.orEmpty()
                val bookmarks = record?.bookmarks.orEmpty()
                val anchors = pageAnchorsFor(pages)
                // 目录面板的四个分段：默认「章节」，每次重新打开都回到默认段。
                var sectionState by remember { mutableStateOf(ContentsSectionState()) }
                val listState = rememberLazyListState()
                val sectionTabs = contentsSectionTabs(
                    // 目录还在解析时数量未知：按钮只写「章节」，不拿 0 冒充。
                    chapterCount = if (chaptersLoading || chapters == null) null else chapterList.size,
                    highlightCount = highlights.size,
                    noteCount = notes.size,
                    bookmarkCount = bookmarks.size,
                )

                // 标注 locator（新 `ep:` / 旧 `page:`）→ 当前排版的页下标；解析不到时
                // 行照样列出，但不可点击（与 iOS 目录面板同一口径）。
                fun pageForAnnotation(locator: String): Int? =
                    when (val target = ReaderLocator.parse(locator)) {
                        is ReaderLocator.Target.Chapter ->
                            pageForRecordLocator(locator, chapterList, anchors)
                        is ReaderLocator.Target.LegacyPage ->
                            target.page.takeIf { it in pages.indices }
                        null -> null
                    }

                fun annotationLocation(locator: String, page: Int?): String {
                    val chapter = when (val target = ReaderLocator.parse(locator)) {
                        is ReaderLocator.Target.Chapter ->
                            chapterForKey(target.key, chapterList)?.title
                                ?: page?.let { pages.getOrNull(it)?.chapterTitle }
                        else -> page?.let { pages.getOrNull(it)?.chapterTitle }
                    }
                    val parts = buildList {
                        if (!chapter.isNullOrBlank()) add(chapter)
                        if (page != null) add("第 ${page + 1} 页")
                    }
                    return if (parts.isEmpty()) "位置不可用" else parts.joinToString(" · ")
                }

                Column(Modifier.fillMaxWidth()) {
                    // 顶部四个并列分段（章节 / 高亮 / 笔记 / 书签）：选中段用 BooksTheme.accent
                    // 胶囊底色，未选中用次级色；数量为 0 的段照样可点，点后显示该段空态。
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        sectionTabs.forEach { tab ->
                            val selected = tab.section == sectionState.selected
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(50))
                                    .background(
                                        if (selected) {
                                            BooksTheme.accent
                                        } else {
                                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                                        },
                                    )
                                    .selectable(
                                        selected = selected,
                                        role = Role.Tab,
                                    ) { sectionState = sectionState.switchTo(tab.section) }
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    tab.label,
                                    fontSize = 12.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    // 分段切换后列表回到顶部：LaunchedEffect 以选中段为 key，
                    // 每次真正换段都 scrollToItem(0)；重复点当前段不重置滚动位置。
                    LaunchedEffect(sectionState.selected) { listState.scrollToItem(0) }
                    LazyColumn(Modifier.heightIn(max = 420.dp), state = listState) {
                        when (sectionState.selected) {
                            ContentsSection.Chapters -> {
                                if (chaptersLoading || chapters == null) {
                                    // 真实 EPUB 还在解析（大书较慢）：目录里先明确「正在读取」，
                                    // 不拿空列表/旧样书标题冒充。
                                    item {
                                        Column(
                                            Modifier.fillMaxWidth().height(120.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.Center,
                                        ) {
                                            androidx.compose.material3.CircularProgressIndicator()
                                            Spacer(Modifier.height(12.dp))
                                            Text(
                                                "正在读取真实 EPUB 目录…",
                                                fontSize = 13.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                } else if (chapterList.isEmpty()) {
                                    item { ContentsEmptyState(ContentsSection.Chapters.emptyText) }
                                } else {
                                    // P2-11：用下标定位，标题+正文相同的重复短章不会跳错。
                                    itemsIndexed(chapterList) { chapterIndex, chapter ->
                                        val start = pages.indexOfFirst { it.chapterIndex == chapterIndex }
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 10.dp)
                                                .clickable {
                                                    if (start >= 0) {
                                                        // 目录跳转也记下来路：左下角返回钮据此回到
                                                        // 点目录前的位置；同屏可见的目标不算跳转。
                                                        pushJumpBack(start, spreadLayout)
                                                        goToReadingPage(start, PageChangeOrigin.UserJump)
                                                        showContents = false
                                                    }
                                                },
                                        ) {
                                            Text(chapter.title, fontSize = 15.sp)
                                        }
                                    }
                                }
                            }

                            ContentsSection.Highlights -> {
                                if (highlights.isEmpty()) {
                                    item { ContentsEmptyState(ContentsSection.Highlights.emptyText) }
                                } else {
                                    itemsIndexed(highlights) { _, highlight ->
                                        val page = pageForAnnotation(highlight.locator)
                                        ContentsAnnotationRow(
                                            title = annotationSnippet(highlight.text),
                                            subtitle = annotationLocation(highlight.locator, page),
                                            enabled = page != null,
                                            onClick = { page?.let { pushJumpBack(it, spreadLayout); goToReadingPage(it, PageChangeOrigin.UserJump); showContents = false } },
                                        ) {
                                            androidx.compose.foundation.layout.Box(
                                                Modifier.size(9.dp).background(parseHex(highlight.colorHex), CircleShape),
                                            )
                                        }
                                    }
                                }
                            }

                            ContentsSection.Notes -> {
                                if (notes.isEmpty()) {
                                    item { ContentsEmptyState(ContentsSection.Notes.emptyText) }
                                } else {
                                    itemsIndexed(notes) { _, note ->
                                        val page = pageForAnnotation(note.locator)
                                        ContentsAnnotationRow(
                                            title = annotationSnippet(note.text),
                                            subtitle = annotationLocation(note.locator, page),
                                            enabled = page != null,
                                            onClick = { page?.let { pushJumpBack(it, spreadLayout); goToReadingPage(it, PageChangeOrigin.UserJump); showContents = false } },
                                        ) {
                                            Icon(
                                                Icons.Filled.Edit,
                                                contentDescription = null,
                                                tint = Color(0xFFFF9500),
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                    }
                                }
                            }

                            ContentsSection.Bookmarks -> {
                                if (bookmarks.isEmpty()) {
                                    item { ContentsEmptyState(ContentsSection.Bookmarks.emptyText) }
                                } else {
                                    itemsIndexed(bookmarks) { _, bookmark ->
                                        val page = bookmarkPage(bookmark)
                                        val title = bookmark.label.takeIf { it.isNotBlank() }?.let { annotationSnippet(it) }
                                            ?: page?.let { "第 ${it + 1} 页" } ?: "书签"
                                        ContentsAnnotationRow(
                                            title = title,
                                            subtitle = annotationLocation(bookmark.locator, page),
                                            enabled = page != null,
                                            onClick = { page?.let { pushJumpBack(it, spreadLayout); goToReadingPage(it, PageChangeOrigin.UserJump); showContents = false } },
                                        ) {
                                            Icon(
                                                Icons.Filled.Bookmark,
                                                contentDescription = null,
                                                tint = Color(0xFFFF9500),
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showContents = false }) { Text("关闭") } },
        )
    }

    if (showSearch) {
        var query by remember { mutableStateOf(searchDraft) }
        AlertDialog(
            onDismissRequest = { showSearch = false },
            title = { Text("搜索书籍", fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    OutlinedTextField(value = query, onValueChange = { query = it }, placeholder = { Text("书内搜索") }, singleLine = true)
                    // 用下标配对而不是 pages.indexOf(hit)：ReaderPage 是 data class，
                    // 两页正文恰好相同（空白章节/版权页）时 indexOf 会跳到第一处。
                    // 搜索放到 IO/Default 线程并去抖：大书 600+ 页逐键在主线程扫文本会卡。
                    var hits by remember { mutableStateOf<List<Pair<Int, ReaderPage>>>(emptyList()) }
                    var searching by remember { mutableStateOf(false) }
                    LaunchedEffect(query, pages) {
                        if (query.isBlank()) {
                            hits = emptyList()
                            searching = false
                            return@LaunchedEffect
                        }
                        searching = true
                        kotlinx.coroutines.delay(250)
                        hits = withContext(Dispatchers.Default) {
                            pages.mapIndexedNotNull { index, page ->
                                if (page.text.contains(query, true)) index to page else null
                            }
                        }
                        searching = false
                    }
                    Text(
                        if (searching) "搜索中…" else "${hits.size} 处结果",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    LazyColumn(Modifier.height(260.dp)) {
                        items(hits.size.coerceAtMost(50)) { i ->
                            val (globalIndex, hit) = hits[i]
                            Column(
                                Modifier.fillMaxWidth()
                                    .clickable {
                                        dismissIme()
                                        // 搜索结果也记来路：返回钮回到搜索前读到的位置。
                                        pushJumpBack(globalIndex, spreadLayout)
                                        goToReadingPage(globalIndex, PageChangeOrigin.UserJump)
                                        showSearch = false
                                    }
                                    .padding(vertical = 8.dp),
                            ) {
                                Text(hit.chapterTitle, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                Text(hit.text.take(80).replace("\n", " "), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSearch = false }) { Text("关闭") } },
        )
    }

    colorDialog?.let { mark ->
        AlertDialog(
            onDismissRequest = { colorDialog = null },
            title = { Text("重点标示") },
            text = {
                Row(horizontalArrangement = Arrangement.SpaceEvenly, modifier = Modifier.fillMaxWidth()) {
                    HighlightPalette.forEach { (hex, name) ->
                        // 外层 48dp 命中区 + 可读名称（TalkBack 只报「可点击」的话色块无法区分），
                        // 视觉仍是 36dp 圆点，与之前一致。
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .semantics {
                                    contentDescription = "标示颜色：$name"
                                    role = Role.Button
                                }
                                .clickable(onClickLabel = "使用${name}色标示") {
                                    val current = record ?: return@clickable
                                    // 页号取选区所在页，不能取外层 pageIndex：横屏双页时右页 idx ≠ pageIndex。
                                    // 定位串用的是选区生成时的章节 key + 章内偏移（跨排版）。
                                    val locator = mark.locator
                                    val existing = existingHighlightFor(mark)
                                    val highlights = if (existing != null) {
                                        // 保留 id（并集合并按 id 去重），把旧 page: 标注升级成新定位串。
                                        current.highlights.map {
                                            if (it.id == existing.id) it.copy(locator = locator, colorHex = hex) else it
                                        }
                                    } else {
                                        current.highlights + BookHighlight(locator = locator, text = mark.quote, colorHex = hex)
                                    }
                                    record = current.copy(highlights = highlights, updatedAt = iso8601Now())
                                    persistRecordNow()
                                    colorDialog = null
                                    showToast("已标示")
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(Modifier.size(36.dp).background(parseHex(hex), CircleShape))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { colorDialog = null }) { Text("取消") } },
        )
    }

    noteDialog?.let { mark ->
        // 笔形图标进入时这条笔记已存在：标题改成「笔记」，保存走编辑（保留原 quote）。
        val editingNote = existingNoteFor(mark)
        AlertDialog(
            onDismissRequest = { noteDialog = null },
            title = { Text(if (editingNote != null) "笔记" else "加入笔记") },
            text = {
                Column {
                    Text(mark.quote.take(120), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value = noteDraft, onValueChange = { noteDraft = it }, minLines = 4)
                }
            },
            confirmButton = {
                TextButton(
                    // 新建笔记时空内容没有意义；编辑既有笔记时清空 = 删除（见下）。
                    enabled = noteDraft.isNotBlank() || editingNote != null,
                    onClick = {
                        // 中文输入法的 marked text 还没上屏时先收键盘，避免保存半截词。
                        dismissIme()
                        val trimmed = noteDraft.trim()
                        val current = record
                        if (current != null) {
                            val existing = editingNote
                            if (trimmed.isEmpty() && existing != null) {
                                // 旧实现只关闭对话框：用户清空后保存以为删掉了，笔记其实还在。
                                // 删除必须写墓碑，否则另一台设备按 id 并集合并时会把笔记复活。
                                val now = iso8601Now()
                                record = current.copy(
                                    notes = current.notes.filterNot { it.id == existing.id },
                                    updatedAt = now,
                                ).deleting(RecordDeletion.Kind.note, listOf(existing.id), now)
                                persistRecordNow()
                                showToast("已删除笔记")
                            } else if (trimmed.isNotEmpty()) {
                                val locator = mark.locator
                                val notes = if (existing != null) {
                                    current.notes.map {
                                        if (it.id == existing.id) it.copy(
                                            locator = locator,
                                            text = trimmed,
                                            // 编辑既有笔记：quote 保持原样（跨页笔记本页只是截断的续段）。
                                            quote = it.quote ?: mark.quote,
                                            updatedAt = iso8601Now(),
                                        ) else it
                                    }
                                } else {
                                    current.notes + BookNote(locator = locator, text = trimmed, quote = mark.quote)
                                }
                                record = current.copy(notes = notes, updatedAt = iso8601Now())
                                persistRecordNow()
                            }
                        }
                        noteDialog = null
                    },
                ) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { noteDialog = null }) { Text("取消") } },
        )
    }

    // 脚注/尾注弹窗：可滚动正文 + 明确「关闭」；目标在正文页序里时才给「跳到注释」。
    footnotePopup?.let { popup ->
        AlertDialog(
            onDismissRequest = { footnotePopup = null },
            title = { Text("注释", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        popup.text,
                        fontSize = 15.sp,
                        lineHeight = 23.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { footnotePopup = null }) { Text("关闭") }
            },
            dismissButton = if (popup.targetPage >= 0) {
                {
                    TextButton(
                        onClick = {
                            val target = popup.targetPage
                            val anchor = popup.anchorOffset
                            footnotePopup = null
                            openInternalLink(target, anchor, spreadLayout)
                        },
                    ) { Text("跳到注释") }
                }
            } else {
                null
            },
        )
    }

    if (jumpPageDialog) {
        AlertDialog(
            onDismissRequest = { jumpPageDialog = false },
            title = { Text("跳页", fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text(
                        "当前 ${pageIndex + 1} / ${pages.size} 页",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = jumpPageText,
                        onValueChange = { raw ->
                            // 只收数字；最多 6 位，避免溢出/误触。
                            if (raw.length <= 6 && raw.all { it.isDigit() }) jumpPageText = raw
                        },
                        singleLine = true,
                        label = { Text("页码 1–${pages.size.coerceAtLeast(1)}") },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                            imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                val target = jumpPageText.toIntOrNull()
                                if (target != null && pages.isNotEmpty()) {
                                    dismissIme()
                                    goToReadingPage((target - 1).coerceIn(0, pages.size - 1), PageChangeOrigin.UserJump)
                                    jumpPageDialog = false
                                }
                            },
                        ),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = pages.isNotEmpty(),
                    onClick = {
                        val target = jumpPageText.toIntOrNull()
                        if (target != null) {
                            goToReadingPage((target - 1).coerceIn(0, pages.size - 1), PageChangeOrigin.UserJump)
                            jumpPageDialog = false
                        }
                    },
                ) { Text("跳转") }
            },
            dismissButton = { TextButton(onClick = { jumpPageDialog = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun ReaderCircle(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    background: Color,
    textColor: Color,
    // 允许单独调图标色（书签激活态红色，与 iOS tint 一致）；默认跟正文色。
    tint: Color = textColor,
    onClick: () -> Unit,
) {
    Surface(
        shape = CircleShape,
        color = textColor.copy(alpha = 0.08f),
        modifier = Modifier.size(48.dp),
    ) {
        IconButton(onClick = onClick) {
            Icon(icon, contentDescription = label, tint = tint)
        }
    }
}

@Composable
private fun PageText(
    page: ReaderPage?,
    pageIndex: Int,
    record: BookRecord?,
    style: BookPaginator.PageTextStyle,
    color: Color,
    imageSource: com.leo.bookself.services.BookImageSource?,
    horizontalPadPx: Int,
    topPadPx: Int,
    contentHeightPx: Int,
    pageLeftPx: Int,
    pageWidthPx: Int,
    onTapLeft: () -> Unit,
    onTapRight: () -> Unit,
    onTapCenter: () -> Unit,
    onTurnDragStart: () -> Unit,
    onTurnDrag: (Float) -> Unit,
    onTurnDragEnd: (Float, Float) -> Unit,
    onTurnDragCancel: () -> Unit,
    onOpenLink: (Int, Int?) -> Unit,
    /** 脚注/尾注：注释正文 + 目标页（-1 = 注释不在正文页序里，只能弹窗阅读）+ 页内锚点。 */
    onOpenFootnote: (String, Int, Int?) -> Unit,
    onHighlight: (Int, Int, String, String) -> Unit,
    onNote: (Int, Int, String, String) -> Unit,
    /** 轻点笔记首字笔形图标：打开该笔记的查看/编辑面板（参数口径与 onNote 相同）。 */
    onOpenNote: (Int, Int, String, String) -> Unit,
    onRemoveHighlights: (BookRecord) -> Unit,
    onSearchInBook: (String) -> Unit,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val pageText = page?.text.orEmpty()
    // 纯插图页：正文为空，用一个占位符承载 ImageSpan（选区的字符偏移不会变，因为页内没有可选的正文）。
    val pageImages = page?.images.orEmpty()
    val displayText = if (pageText.isEmpty() && pageImages.isNotEmpty()) {
        "\uFFFC".repeat(pageImages.size)
    } else {
        pageText
    }
    val pageLinks = page?.links.orEmpty()
    val chapterKey = page?.chapterKey.orEmpty()
    val chapterStartOffset = page?.chapterStartOffset ?: 0
    // 与 iOS 对齐：正文内部链接固定 systemBlue，不跟主题 accent 走。
    val linkColor = Color(0xFF007AFF)

    val iconSizePx = style.textSizePx.toInt().coerceAtLeast(1)
    // 图注颜色：正文色的 60% 不透明度，近似 iOS 的 secondaryLabel（不随主题重设正文色）。
    val captionColor = Color(color.red, color.green, color.blue, alpha = 0.6f).toArgb()
    val spannable = remember(
        displayText, pageImages, imageSource, record?.highlights, record?.notes, pageIndex, pageLinks,
        linkColor, chapterKey, chapterStartOffset, iconSizePx, style, captionColor,
    ) {
        buildSpannable(
            displayText,
            // 纯插图页的占位符不是正文：不挂高亮/笔记/旧标注，避免把图当作可标注文本。
            if (pageText.isEmpty()) null else record,
            pageIndex, chapterKey, chapterStartOffset,
            pageLinks, linkColor.toArgb(), onOpenLink, pageImages, imageSource, context, onOpenFootnote,
            iconSizePx = iconSizePx,
            captionStyle = style,
            captionColor = captionColor,
        )
    }
    // 笔记笔形图标：只算「首字偏移」，绘制在 TextView.onDraw 的 Canvas 层完成，
    // 绝不往 spannable 插入任何字符（否则 locator 偏移全体漂移）。
    val notePenSpecs = remember(
        displayText, record?.notes, pageIndex, chapterKey, chapterStartOffset, style,
    ) {
        record?.notes.orEmpty().mapNotNull { note ->
            if (pageText.isEmpty()) return@mapNotNull null
            val offset = notePenOffset(
                note.locator, pageIndex, chapterKey, chapterStartOffset, displayText.length,
            ) ?: return@mapNotNull null
            NotePenSpec(note.id, note.locator, offset)
        }
    }
    // 手势起点放在 remember 里：update 会随每次重组重跑；状态若声明在 update 内，
    // 手指按下到抬起之间的一次重组就会清掉 downAt，那一下既不算点击也不算滑动。
    val tapTracker = remember { PageTapTracker() }
    val scrollMemory = remember { PageScrollMemory() }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx -> ReaderBodyTextView(ctx).apply { setTextIsSelectable(true) } },
        update = { view ->
            // 正文容器已经为页脚留位，页眉及左右内边距与分页使用同一组 px。
            // 纯插图页：把图垂直居中在版心内（图本身仍按分页算好的尺寸画）。
            val imageTopPad = if (pageText.isEmpty() && pageImages.isNotEmpty()) {
                val imageHeight = pageImages.sumOf { it.heightPx }
                topPadPx + ((contentHeightPx - imageHeight) / 2).coerceAtLeast(0)
            } else {
                topPadPx
            }
            view.setPadding(horizontalPadPx, imageTopPad, horizontalPadPx, 0)
            // 纯插图页没有可选的正文：关掉选区（否则长按会留下选区/系统菜单，
            // 让「图片/图注」页面既不能翻页又可能产生空引用的标注）。
            val selectable = pageText.isNotEmpty()
            if (scrollMemory.selectableState != selectable) {
                view.setTextIsSelectable(selectable)
                scrollMemory.selectableState = selectable
            }
            view.isVerticalScrollBarEnabled = false
            view.setTextColor(color.toArgb())
            view.gravity = android.view.Gravity.TOP or android.view.Gravity.START
            // textSize / typeface / letterSpacing / 行距 / includeFontPadding /
            // breakStrategy / hyphenation / justificationMode 与分页逐项同参。
            style.applyTo(view)
            // 只有 span 串真的变了才 setText：避免每次重组都把 TextView 选区/测量状态打断。
            if (scrollMemory.spannable !== spannable) {
                view.setText(spannable, TextView.BufferType.SPANNABLE)
                scrollMemory.spannable = spannable
            }
            // 笔形图标：每次 update 同步（只影响 Canvas 绘制，不改 text/spannable）。
            view.notePenColor = Color(0xFFFF9500).toArgb()
            view.notePenSpecs = notePenSpecs
            // 翻到新页时清掉上一页残留的选区。
            if (scrollMemory.pageIndex != pageIndex) {
                (view.text as? Spannable)?.let { Selection.setSelection(it, 0, 0) }
                scrollMemory.pageIndex = pageIndex
            }

            // 分页与渲染同参的运行时读数（`adb shell setprop log.tag.BookselfPager DEBUG` 打开）：
            // 逐页记录「StaticLayout 行数 vs TextView 实际行数、Typeface 是否同一实例、
            // 末行墨迹底边是否落在可视区内」，用来发现字体/字距只改一边导致的页底裁字。
            if (android.util.Log.isLoggable("BookselfPager", android.util.Log.DEBUG)) {
                // 视图槽会在翻页/转场时复用：post 回调必须确认「现在装的还是这一页的这段文本」，
                // 否则量到的是另一页的行数，读数不可信。
                val measuredText = pageText
                view.post {
                    if (view.text?.toString() != measuredText) return@post
                    val textWidth = (view.width - horizontalPadPx * 2).coerceAtLeast(1)
                    val paginatedLayout = style.buildLayout(measuredText, textWidth)
                    val paginated = paginatedLayout.lineCount
                    val rendered = view.layout
                    if (paginated != (rendered?.lineCount ?: 0) && android.util.Log.isLoggable("BookselfPager", android.util.Log.DEBUG)) {
                        val staticEnds = (0 until paginated).joinToString(",") { paginatedLayout.getLineEnd(it).toString() }
                        val viewEnds = rendered?.let { l -> (0 until l.lineCount).joinToString(",") { l.getLineEnd(it).toString() } } ?: "-"
                        android.util.Log.d(
                            "BookselfPager",
                            "LINE-MISMATCH page=$pageIndex len=${measuredText.length} " +
                                "static=[$staticEnds] view=[$viewEnds] " +
                                "staticWidth=${paginatedLayout.width} viewWidth=${rendered?.width ?: -1} " +
                                "viewTextSize=${view.textSize} letterSpacing=${view.letterSpacing} " +
                                "scaleX=${view.paint.textScaleX} " +
                                "paintSize=${view.paint.textSize} " +
                                "staticMeasure=${paginatedLayout.paint.measureText(measuredText)} " +
                                "viewMeasure=${view.paint.measureText(measuredText)} " +
                                "staticTypeface=${paginatedLayout.paint.typeface} " +
                                "text=${measuredText.replace("\n", "\\n").take(40)} " +
                                "endsWithNewline=${measuredText.endsWith('\n')}",
                        )
                    }
                    val renderedLines = rendered?.lineCount ?: 0
                    val lastBottom = rendered?.let { it.getLineBottom(it.lineCount - 1) } ?: -1
                    val viewport = (view.height - topPadPx).coerceAtLeast(1)
                    android.util.Log.d(
                        "BookselfPager",
                        "page=$pageIndex font=${style.typeface} px=${style.textSizePx} " +
                            "paginatedLines=$paginated renderedLines=$renderedLines " +
                            "viewWidth=${view.width} pad=$horizontalPadPx textWidth=$textWidth " +
                            "layoutWidth=${rendered?.width ?: -1} " +
                            "lastLineBottom=$lastBottom viewport=$viewport " +
                            "fits=${lastBottom in 0..viewport} " +
                            "sameTypeface=${view.typeface === style.typeface}",
                    )
                }
            }

            val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
            val swipeThresholdPx = with(density) { 60.dp.toPx() }
            view.setOnTouchListener { _, event ->
                val now = android.os.SystemClock.uptimeMillis()
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        tapTracker.downRawX = event.rawX
                        tapTracker.downRawY = event.rawY
                        tapTracker.downAt = now
                        tapTracker.lastRawX = event.rawX
                        tapTracker.lastAtMs = now
                        tapTracker.velocityX = 0f
                        tapTracker.dragging = false
                        tapTracker.verticalLocked = false
                        if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                            android.util.Log.d("BookselfTurn", "DOWN page=$pageIndex x=${event.rawX} t=$now")
                        }
                        // 整页插图 / 无字页：TextView 不可选也不 clickable，自己不会消费 DOWN，
                        // 这里必须接管起手事件，否则 MOVE/UP 根本到不了本监听器（图片页翻不了页）。
                        if (pageConsumesDown(pageText.isNotEmpty())) return@setOnTouchListener true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        // 选区在场时一律不接管：否则拖选区手柄会变成翻页。
                        if (view.selectionStart != view.selectionEnd) return@setOnTouchListener false
                        val dx = event.rawX - tapTracker.downRawX
                        val dy = event.rawY - tapTracker.downRawY
                        val dt = (now - tapTracker.lastAtMs).coerceAtLeast(1L)
                        tapTracker.velocityX =
                            (event.rawX - tapTracker.lastRawX) / dt.toFloat() * 1000f
                        tapTracker.lastRawX = event.rawX
                        tapTracker.lastAtMs = now
                        when (classifyProgressDrag(dx, dy, touchSlop.toFloat())) {
                            DragVerdict.Vertical -> {
                                // 竖滑：正文页面内不允许滚动（上下拖不动），也不翻页；
                                // 这里吃掉手势，避免它被外层误判成横滑。
                                if (!tapTracker.verticalLocked) {
                                    tapTracker.verticalLocked = true
                                    view.cancelLongPress()
                                }
                                return@setOnTouchListener true
                            }
                            DragVerdict.Horizontal -> {
                                if (!tapTracker.dragging) {
                                    tapTracker.dragging = true
                                    view.cancelLongPress()
                                    view.parent?.requestDisallowInterceptTouchEvent(true)
                                    onTurnDragStart()
                                    if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                                        android.util.Log.d("BookselfTurn", "DRAG start page=$pageIndex dx=$dx")
                                    }
                                }
                                onTurnDrag(dx)
                                return@setOnTouchListener true
                            }
                            DragVerdict.Idle -> Unit
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        // 转场期间页面被横向平移，event.x 是 view 内坐标会跟着位移：
                        // 连点右 1/6 会被算成中间区。判定一律用 rawX/rawY（屏幕坐标）。
                        val dx = event.rawX - tapTracker.downRawX
                        val dy = event.rawY - tapTracker.downRawY
                        val holdMs = now - tapTracker.downAt
                        val hasSelection = view.selectionStart != view.selectionEnd
                        if (tapTracker.dragging) {
                            tapTracker.dragging = false
                            view.parent?.requestDisallowInterceptTouchEvent(false)
                            // 跟手结算：过阈值/有速度才提交，一次手势只提交一次。
                            if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                                android.util.Log.d(
                                    "BookselfTurn",
                                    "DRAG release page=$pageIndex dx=$dx v=${tapTracker.velocityX} offset=${turnOffsetAfterDrag(dx, pageWidthPx.takeIf { it > 0 } ?: view.width, 0f)}",
                                )
                            }
                            onTurnDragEnd(dx, tapTracker.velocityX)
                            return@setOnTouchListener true
                        }
                        if (tapTracker.verticalLocked) {
                            tapTracker.verticalLocked = false
                            return@setOnTouchListener true
                        }
                        if (hasSelection) return@setOnTouchListener false
                        when (val gesture = classifyPageGesture(dx, dy, holdMs, touchSlop.toFloat(), swipeThresholdPx)) {
                            PageGesture.Tap -> {
                                // 笔形图标优先：命中图标矩形 → 打开该笔记的查看/编辑面板。
                                // 图标是 Canvas 绘制，不占字符；命中失败才继续链接/翻页判定。
                                val pen = view.notePenAt(event.x, event.y)
                                if (pen != null) {
                                    val note = record?.notes?.firstOrNull { it.id == pen.id }
                                    val range = note?.let {
                                        ReaderLocator.localRange(
                                            it.locator, pageIndex, chapterKey, chapterStartOffset, displayText.length,
                                        )
                                    }
                                    if (note != null && range != null) {
                                        val start = range.start
                                        val end = start + range.length
                                        val quote = pageText.substring(
                                            start.coerceIn(0, pageText.length),
                                            end.coerceIn(0, pageText.length),
                                        )
                                        onOpenNote(start, end, quote, note.locator)
                                    }
                                    return@setOnTouchListener true
                                }
                                // 链接优先于 1/6 翻页区；链接命中仍用 view 内坐标（与文字排版同坐标系）。
                                val span = linkAt(view, event.x, event.y)
                                if (span != null) {
                                    span.onClick(view)
                                    return@setOnTouchListener true
                                }
                                val width = pageWidthPx.takeIf { it > 0 } ?: view.width
                                val zone = tapZoneFor(event.rawX - pageLeftPx, width)
                                if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                                    android.util.Log.d("BookselfTurn", "touch tap page=$pageIndex zone=$zone rawX=${event.rawX}")
                                }
                                when (zone) {
                                    ReaderTapZone.Previous -> onTapLeft()
                                    ReaderTapZone.Next -> onTapRight()
                                    ReaderTapZone.Chrome -> onTapCenter()
                                }
                                return@setOnTouchListener true
                            }
                            // 极快的轻扫可能只有 DOWN/UP 两个事件（没有 MOVE），
                            // 这时还没进入跟手流程：按方向直接翻一页，别让「轻扫」失效。
                            is PageGesture.Swipe -> {
                                if (gesture.direction > 0) onTapRight() else onTapLeft()
                                return@setOnTouchListener true
                            }
                            PageGesture.None -> Unit
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                            android.util.Log.d("BookselfTurn", "CANCEL page=$pageIndex dragging=${tapTracker.dragging}")
                        }
                        if (tapTracker.dragging) {
                            tapTracker.dragging = false
                            onTurnDragCancel()
                        }
                        tapTracker.verticalLocked = false
                    }
                }
                false
            }

            view.customSelectionActionModeCallback = object : ActionMode.Callback {
                fun localSpan(locator: String): Pair<Int, Int>? =
                    ReaderLocator.localRange(
                        locator, pageIndex, chapterKey, chapterStartOffset, pageText.length,
                    )?.let { it.start to it.start + it.length }

                override fun onCreateActionMode(mode: ActionMode?, menu: Menu?): Boolean {
                    // 纯插图页没有可选正文（占位符不是文字）：不弹标注菜单，避免产生空引用的标注。
                    if (pageText.isEmpty()) return false
                    menu?.clear()
                    menu?.add(0, 1, 1, "重点标示")
                    menu?.add(0, 2, 2, "加入笔记")
                    val start = minOf(view.selectionStart, view.selectionEnd).coerceAtLeast(0)
                    val end = maxOf(view.selectionStart, view.selectionEnd).coerceAtLeast(0)
                    val overlapping = record?.highlights?.any { highlight ->
                        val span = localSpan(highlight.locator) ?: return@any false
                        span.first < end && span.second > start
                    } == true
                    if (overlapping) menu?.add(0, 6, 3, "移除重点标示")
                    menu?.add(0, 3, 4, "复制")
                    menu?.add(0, 4, 5, "搜索")
                    menu?.add(0, 5, 6, "共享…")
                    return true
                }

                override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?): Boolean = false

                override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?): Boolean {
                    // 纯插图页没有正文可标注（占位符不是文字）：直接拒绝，避免空引用。
                    if (pageText.isEmpty()) {
                        mode?.finish()
                        return false
                    }
                    val start = minOf(view.selectionStart, view.selectionEnd).coerceAtLeast(0)
                    val end = maxOf(view.selectionStart, view.selectionEnd).coerceAtLeast(0)
                    val quote = pageText.substring(start.coerceIn(0, pageText.length), end.coerceIn(0, pageText.length))
                    // 选区定位串在选区生成时就算好：章节 key + 章内偏移，另一台设备换字号后仍落在原句。
                    val locator = selectionLocator(page, pageIndex, start, end, quote)
                    when (item?.itemId) {
                        1 -> onHighlight(start, end, quote, locator)
                        2 -> onNote(start, end, quote, locator)
                        6 -> {
                            val current = record ?: return false
                            val removed = current.highlights.filter { highlight ->
                                val span = localSpan(highlight.locator) ?: return@filter false
                                span.first < end && span.second > start
                            }
                            if (removed.isNotEmpty()) {
                                val now = iso8601Now()
                                val removedIds = removed.map { it.id }.toSet()
                                // 按 id 写入删除墓碑：只从列表里删，另一台设备下一次并集合并
                                // 会把这条标注加回来（跨端「删了又出现」）。
                                val next = current.copy(
                                    highlights = current.highlights.filterNot { it.id in removedIds },
                                    updatedAt = now,
                                ).deleting(RecordDeletion.Kind.highlight, removedIds, now)
                                onRemoveHighlights(next)
                            }
                            mode?.finish()
                        }
                        3 -> {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("Bookself", quote))
                            mode?.finish()
                        }
                        4 -> {
                            onSearchInBook(quote.take(60))
                            mode?.finish()
                        }
                        5 -> {
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, quote)
                            }
                            context.startActivity(Intent.createChooser(intent, "共享"))
                            mode?.finish()
                        }
                    }
                    return true
                }

                override fun onDestroyActionMode(mode: ActionMode?) {}
            }
        },
    )
}

/**
 * 页内链接点击后的语义（纯逻辑，JVM 可测）。
 *
 * 脚注/尾注引用带 `footnote` 正文时**只弹面板，不跳页**（Readest / Apple Books 的
 * preventDefault 语义）；普通内链照旧跳页。把这条判定单独抽出来，是因为真机上出现过
 * 「脚注被当成普通内链 / 或干脆没有 span」两种失效，必须能被单测锁住。
 */
internal sealed class ReaderLinkAction {
    /** 弹注释面板；[targetPage] >= 0 时面板里再给「跳到注释」。 */
    data class ShowFootnote(val note: String, val targetPage: Int, val anchorOffset: Int?) : ReaderLinkAction()

    /** 普通内链：跳到 [targetPage]（-1 = 目标不在本书内，由上层提示）。 */
    data class Navigate(val targetPage: Int, val anchorOffset: Int?) : ReaderLinkAction()
}

internal fun readerLinkAction(footnote: String?, targetPage: Int, anchorOffset: Int?): ReaderLinkAction =
    // 空注释正文等同没有：宁可跳页，也不弹空面板。
    if (!footnote.isNullOrBlank()) ReaderLinkAction.ShowFootnote(footnote, targetPage, anchorOffset)
    else ReaderLinkAction.Navigate(targetPage, anchorOffset)

// MARK: - 目录面板的分段（章节 / 高亮 / 笔记 / 书签）

/**
 * 目录面板的四个分段，顺序即顶部按钮顺序（默认选中「章节」）。
 * 纯逻辑，JVM 可测：分段与内容数量无关，任何一段为空都不影响其它段的显示与切换。
 */
internal enum class ContentsSection(val label: String) {
    Chapters("章节"),
    Highlights("高亮"),
    Notes("笔记"),
    Bookmarks("书签");

    /** 该段无内容时的独立空态文案（不能因为某一段为空就让整个面板消失）。 */
    val emptyText: String
        get() = when (this) {
            Chapters -> "该 PDF 无章节"
            Highlights -> "暂无高亮"
            Notes -> "暂无笔记"
            Bookmarks -> "暂无书签"
        }
}

/**
 * 分段选中状态。[switchCount] 只统计「真正换段」的次数，列表以它为回顶信号；
 * 重复点当前段不重置滚动位置。
 */
internal data class ContentsSectionState(
    val selected: ContentsSection = ContentsSection.Chapters,
    val switchCount: Int = 0,
) {
    fun switchTo(section: ContentsSection): ContentsSectionState =
        if (section == selected) this
        else copy(selected = section, switchCount = switchCount + 1)
}

/**
 * 顶部一个分段按钮的渲染数据：[count] 为 null 表示数量未知（目录还在解析），
 * 此时按钮只写分段名；数量为 0 也照常显示并保持可点（点后展示该段空态）。
 */
internal data class ContentsSectionTab(
    val section: ContentsSection,
    val count: Int?,
) {
    val label: String get() = if (count == null) section.label else "${section.label} $count"

    /** 分段按钮永不置灰：0 条也能点，空态由列表区负责。 */
    val selectable: Boolean get() = true
}

/** 四个并列分段按钮的数据：始终四段齐全，数量只影响文案，不影响是否可切换。 */
internal fun contentsSectionTabs(
    chapterCount: Int?,
    highlightCount: Int,
    noteCount: Int,
    bookmarkCount: Int,
): List<ContentsSectionTab> = listOf(
    ContentsSectionTab(ContentsSection.Chapters, chapterCount),
    ContentsSectionTab(ContentsSection.Highlights, highlightCount),
    ContentsSectionTab(ContentsSection.Notes, noteCount),
    ContentsSectionTab(ContentsSection.Bookmarks, bookmarkCount),
)

/** 分段的空态：独立展示在本段列表区，不牵连其它分段。 */
@Composable
private fun ContentsEmptyState(text: String) {
    Text(
        text,
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 8.dp),
    )
}

/**
 * 目录「标注」区的一行：主文本（原文 / 笔记正文 / 书签页）+ 副文本（章节 · 第 N 页）。
 * 与 iOS 一致：解析不到位置时行照样列出，但置灰不可点。
 */
@Composable
private fun ContentsAnnotationRow(
    title: String,
    subtitle: String?,
    enabled: Boolean,
    onClick: () -> Unit,
    leading: @Composable () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.45f)
            .then(
                if (enabled) {
                    Modifier.clickable(onClickLabel = "跳转") { onClick() }
                } else {
                    Modifier
                }
            )
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading()
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title.ifEmpty { "（无内容）" },
                fontSize = 14.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (enabled) {
            Text("›", fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** 标注摘要：折成单行并限长（长笔记不撑爆目录行高）。 */
private fun annotationSnippet(text: String, limit: Int = 80): String {
    val single = text.replace('\n', ' ').trim()
    return if (single.length <= limit) single else single.take(limit) + "…"
}

// MARK: - 笔记笔形图标（Canvas 覆盖绘制，不改字符数）

/**
 * 这条笔记在本页的「首字」UTF-16 偏移；null = 笔记不在本页，或本页只是跨页笔记的续段。
 *
 * 纯逻辑：只读 locator / 页锚点，不修改任何文本。笔形图标由 TextView.onDraw 的
 * Canvas 覆盖绘制，绝不向 Spannable 插入字符（否则 locator 偏移全体漂移）。
 */
internal fun notePenOffset(
    locator: String?,
    pageIndex: Int,
    chapterKey: String,
    chapterStartOffset: Int,
    pageLength: Int,
): Int? {
    val target = ReaderLocator.parse(locator) ?: return null
    val local = ReaderLocator.localRange(
        locator, pageIndex, chapterKey, chapterStartOffset, pageLength,
    ) ?: return null
    return when (target) {
        is ReaderLocator.Target.Chapter -> {
            val pageStart = chapterStartOffset.coerceAtLeast(0)
            if (target.offset >= pageStart && target.offset < pageStart + pageLength) local.start else null
        }
        is ReaderLocator.Target.LegacyPage -> local.start
    }
}

/** 一条笔记的笔形图标规格：笔记 id + locator + 页内首字偏移。 */
internal data class NotePenSpec(val id: String, val locator: String, val offset: Int)

/** 笔形图标主色：与 iOS BooksTheme.accent / 阅读器按钮同一橙色。 */
internal const val NOTE_PEN_COLOR: Long = 0xFFFF9500

/**
 * 正文 TextView：在 onDraw 里把笔记笔形图标画在「首字」上（Canvas 覆盖层）。
 *
 * 只画、不插入：Spannable 的字符数与 UTF-16 偏移保持 `buildSpannable` 的原样，
 * `ReaderLocator.localRange` 解出的 startOffset 与绘制前完全一致（单测锁住）。
 */
private class ReaderBodyTextView(context: Context) : TextView(context) {
    var notePenSpecs: List<NotePenSpec> = emptyList()
        set(value) {
            if (field == value) return
            field = value
            penRects = emptyList()
            invalidate()
        }
    var notePenColor: Int = NOTE_PEN_COLOR.toInt()

    private var penRects: List<Pair<NotePenSpec, RectF>> = emptyList()
    private var penRectsLayout: android.text.Layout? = null
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val penPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (notePenSpecs.isEmpty()) {
            penRects = emptyList()
            penRectsLayout = null
            return
        }
        val layout = layout ?: return
        penRects = rectsFor(layout)
        penRectsLayout = layout
        for ((_, rect) in penRects) drawPen(canvas, rect)
    }

    /** 命中判定：按图标矩形（外加 6dp 触控余量），不读字符、不改选区。 */
    fun notePenAt(x: Float, y: Float): NotePenSpec? {
        val layout = layout ?: return null
        if (penRects.isEmpty() || penRectsLayout !== layout) {
            penRects = rectsFor(layout)
            penRectsLayout = layout
        }
        val pad = 6f * resources.displayMetrics.density
        return penRects.firstOrNull { (_, rect) ->
            RectF(rect).apply { inset(-pad, -pad) }.contains(x, y)
        }?.first
    }

    private fun rectsFor(layout: android.text.Layout): List<Pair<NotePenSpec, RectF>> {
        val length = text?.length ?: return emptyList()
        if (length <= 0) return emptyList()
        val left = totalPaddingLeft.toFloat()
        val top = totalPaddingTop.toFloat()
        return notePenSpecs.mapNotNull { spec ->
            if (spec.offset < 0 || spec.offset >= length) return@mapNotNull null
            val line = layout.getLineForOffset(spec.offset)
            val x = left + layout.getPrimaryHorizontal(spec.offset)
            val nextX = if (spec.offset + 1 < length) {
                left + layout.getPrimaryHorizontal(spec.offset + 1)
            } else {
                x + textSize
            }
            val lineTop = top + layout.getLineTop(line)
            val lineBottom = top + layout.getLineBottom(line)
            val lineHeight = layout.getLineBottom(line) - layout.getLineTop(line)
            if (lineHeight <= 0) return@mapNotNull null
            val side = minOf(textSize * 0.92f, lineHeight.toFloat()).coerceAtLeast(1f)
            var charWidth = nextX - x
            // 代理对 / 行尾时 primaryHorizontal(offset+1) 可能等于 x 或跳行：
            // 回退成 1em，图标仍叠在首字附近。
            if (charWidth <= side * 0.25f) charWidth = side
            val centerX = x + minOf(charWidth, side) / 2f
            val centerY = (lineTop + lineBottom) / 2f
            spec to RectF(
                centerX - side / 2f, centerY - side / 2f,
                centerX + side / 2f, centerY + side / 2f,
            )
        }
    }

    /** 圆底 accent + 白色笔杆/笔尖：浅色 / 深色主题下都与正文有对比。 */
    private fun drawPen(canvas: Canvas, rect: RectF) {
        val side = minOf(rect.width(), rect.height())
        if (side <= 2f) return
        val radius = side / 2f
        val cx = rect.centerX()
        val cy = rect.centerY()
        iconPaint.style = Paint.Style.FILL
        iconPaint.color = notePenColor
        canvas.drawCircle(cx, cy, radius, iconPaint)

        val l = cx - radius
        val t = cy - radius
        penPaint.color = android.graphics.Color.WHITE
        penPaint.style = Paint.Style.STROKE
        penPaint.strokeWidth = side * 0.13f
        penPaint.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(
            l + side * 0.30f, t + side * 0.72f,
            l + side * 0.74f, t + side * 0.26f,
            penPaint,
        )

        penPaint.style = Paint.Style.FILL
        val tip = Path()
        tip.moveTo(l + side * 0.17f, t + side * 0.84f)
        tip.lineTo(l + side * 0.31f, t + side * 0.70f)
        tip.lineTo(l + side * 0.39f, t + side * 0.79f)
        tip.close()
        canvas.drawPath(tip, penPaint)
    }
}

private fun buildSpannable(
    text: String,
    record: BookRecord?,
    pageIndex: Int,
    chapterKey: String,
    chapterStartOffset: Int,
    links: List<PageLink>,
    linkColor: Int,
    onOpenLink: (Int, Int?) -> Unit,
    images: List<com.leo.bookself.services.PageImage> = emptyList(),
    imageSource: com.leo.bookself.services.BookImageSource? = null,
    context: Context? = null,
    onOpenFootnote: (String, Int, Int?) -> Unit = { _, _, _ -> },
    /** 图标型脚注标记的绘制高度（= 正文字号，图标不高于一行）。 */
    iconSizePx: Int = 0,
    /** 图注排版（字号/字体与分页测量同一份）；null = 不画图注。 */
    captionStyle: com.leo.bookself.services.BookPaginator.PageTextStyle? = null,
    /** 图注颜色（主题次要文字色）。 */
    captionColor: Int = 0xFF6B6B6B.toInt(),
): SpannableString {
    val spannable = SpannableString(text)
    // 空页 / 纯插图页的占位串都不该挂标注 span：locator 的页长度是 0，硬算会把
    // 「图片占位符」当成可标注正文。插图的 ImageSpan 仍在下面单独处理。
    if (text.isEmpty()) return spannable
    // 纯插图页：每个占位符（U+FFFC）挂一张 ImageSpan。宽高来自分页，和版心算好的完全一致。
    if (images.isNotEmpty() && imageSource != null) {
        for (image in images) {
            val start = image.index
            if (start !in 0 until text.length) continue
            val bitmap = runCatching {
                imageSource.bitmap(
                    image.entry,
                    image.inline,
                    image.imageWidthPx.takeIf { it > 0 } ?: image.widthPx,
                    image.imageHeightPx.takeIf { it > 0 } ?: image.heightPx,
                )
            }.getOrNull()
            // 图注与图片共用一个 ReplacementSpan：图注在分页算好的剩余高度里绘制，
            // 与图片共享同一个 glyph，永远不会被拆到下一页或被页脚裁掉。
            val captionLayout = image.caption?.takeIf { it.isNotBlank() }?.let { caption ->
                captionStyle?.captionLayout(caption, image.widthPx, captionColor)
            }
            val span = if ((bitmap != null && context != null) || captionLayout != null) {
                // 不能用 ImageSpan：它按 drawable 的 intrinsic 宽度量行，位图 intrinsic
                // （原图像素）不是分页算好的 box 宽，会把这一行撑到视口外，正文只剩一行。
                // 这里宽高都锁定 box，绘制时按 box 缩放位图。
                BitmapBoxSpan(
                    bitmap = bitmap,
                    widthPx = image.widthPx,
                    imageWidthPx = image.imageWidthPx.takeIf { it > 0 } ?: image.widthPx,
                    imageHeightPx = image.imageHeightPx,
                    boxHeightPx = image.heightPx,
                    captionLayout = captionLayout,
                    captionGapPx = captionLayout?.let { captionStyle?.captionGapPx(it) ?: 0 } ?: 0,
                    // 行距倍数会被 StaticLayout 再乘一次；span 内先折算，图片行高才等于 box。
                    lineSpacingMultiplier = captionStyle?.effectiveLineSpacingMultiplier ?: 1f,
                )
            } else {
                // 解不出来时用零尺寸占位，避免把 U+FFFC 画成豆腐块。
                InvisibleSpan(image.widthPx.coerceAtLeast(1))
            }
            spannable.setSpan(span, start, start + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
    // 内部链接：iOS 的 systemBlue（#007AFF），无下划线。
    // 脚注/尾注引用带注释正文：点击弹注释面板（不跳页），面板里再给「跳到注释」。
    for (link in links) {
        val start = link.start.coerceIn(0, text.length)
        val end = (link.start + link.length).coerceIn(0, text.length)
        if (start >= end) continue
        val span = when (val action = readerLinkAction(link.footnote, link.targetPage, link.anchorOffsetInPage)) {
            is ReaderLinkAction.ShowFootnote ->
                FootnoteSpan(action.note, action.targetPage, action.anchorOffset, linkColor, onOpenFootnote)
            is ReaderLinkAction.Navigate ->
                ReaderLinkSpan(action.targetPage, action.anchorOffset, linkColor, onOpenLink)
        }
        spannable.setSpan(span, start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        // 图标型脚注标记（`<a><img class="epub-footnote"/></a>`）：把占位符 U+FFFC 画成
        // 一个小图标（高度 = 正文字号），点击范围就是这个字符，跟文字型标记完全一致。
        val iconEntry = link.icon
        if (iconEntry != null && iconSizePx > 0) {
            val bitmap = imageSource?.let { source ->
                val height = iconSizePx
                val width = source.intrinsicSize(iconEntry, null)?.let { (iw, ih) ->
                    if (ih > 0) (height * iw / ih).coerceIn(1, height * 3) else height
                } ?: height
                runCatching { source.bitmap(iconEntry, null, width, height) }.getOrNull()
                    ?.let { bmp -> bmp to width }
            }
            val span2 = if (bitmap != null && context != null) {
                val drawable = android.graphics.drawable.BitmapDrawable(context.resources, bitmap.first)
                drawable.setBounds(0, 0, bitmap.second, iconSizePx)
                android.text.style.ImageSpan(drawable, android.text.style.ImageSpan.ALIGN_BASELINE)
            } else {
                // 解不出来也不能留一个豆腐块：宽度占位、不画东西，但点击仍然命中这个字符。
                InvisibleSpan(iconSizePx)
            }
            spannable.setSpan(span2, start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
    record ?: return spannable
    for (highlight in record.highlights) {
        // 新/旧 locator 统一换算：`ep:` 按章节偏移映射到本页，存量 `page:` 仍按原页渲染。
        val local = ReaderLocator.localRange(
            highlight.locator, pageIndex, chapterKey, chapterStartOffset, text.length,
        ) ?: continue
        spannable.setSpan(
            BackgroundColorSpan(parseHex(highlight.colorHex).copy(alpha = 0.55f).toArgb()),
            local.start, local.start + local.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
    }
    for (note in record.notes) {
        val local = ReaderLocator.localRange(
            note.locator, pageIndex, chapterKey, chapterStartOffset, text.length,
        ) ?: continue
        spannable.setSpan(UnderlineSpan(), local.start, local.start + local.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    return spannable
}

/** 解不出位图时的隐形占位：宽度占位、高度 0，不画任何东西（避免 U+FFFC 显示成豆腐块）。 */
private class InvisibleSpan(private val width: Int) : android.text.style.ReplacementSpan() {
    override fun getSize(
        paint: android.graphics.Paint,
        text: CharSequence,
        start: Int,
        end: Int,
        fm: android.graphics.Paint.FontMetricsInt?,
    ): Int {
        fm?.apply {
            ascent = 0
            descent = 0
            top = 0
            bottom = 0
        }
        return width
    }

    override fun draw(
        canvas: android.graphics.Canvas,
        text: CharSequence,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: android.graphics.Paint,
    ) = Unit
}

/** 正文内部链接：点击后跳到分页阶段解析好的目标页（targetPage = -1 时由上层提示）。 */
private class ReaderLinkSpan(
    private val targetPage: Int,
    private val anchorOffset: Int?,
    private val linkColor: Int,
    private val onOpen: (Int, Int?) -> Unit,
) : ClickableSpan() {
    override fun updateDrawState(ds: TextPaint) {
        super.updateDrawState(ds)
        ds.color = linkColor
        // iOS 的 linkTextAttributes 只有 systemBlue，没有下划线。
        ds.isUnderlineText = false
    }

    override fun onClick(widget: View) {
        onOpen(targetPage, anchorOffset)
    }
}

/**
 * 脚注/尾注引用：轻点弹注释面板，**不跳页**（等价于 Readest/Apple Books 的
 * preventDefault + FootnotePopup）。目标在正文页序里时面板另给「跳到注释」。
 */
private class FootnoteSpan(
    private val note: String,
    private val targetPage: Int,
    private val anchorOffset: Int?,
    private val linkColor: Int,
    private val onOpen: (String, Int, Int?) -> Unit,
) : ClickableSpan() {
    override fun updateDrawState(ds: TextPaint) {
        super.updateDrawState(ds)
        ds.color = linkColor
        ds.isUnderlineText = false
    }

    override fun onClick(widget: View) {
        onOpen(note, targetPage, anchorOffset)
    }
}

/**
 * TextView 开着 setTextIsSelectable(true) 时用的是 ArrowKeyMovementMethod,
 * ClickableSpan 不会自动收到点击，所以在 OnTouchListener 里手动命中检测。
 * 返回 null 时不消费事件，长按选区不受影响。
 */
private fun linkAt(view: TextView, x: Float, y: Float): ClickableSpan? {
    val text = view.text as? Spannable ?: return null
    if (text.isEmpty()) return null
    val offset = view.getOffsetForPosition(x, y).coerceIn(0, text.length - 1)
    for (span in text.getSpans(offset, offset, ClickableSpan::class.java)) {
        val start = text.getSpanStart(span)
        val end = text.getSpanEnd(span)
        if (offset in start until end) return span
    }
    return null
}

private fun parseHex(hex: String): Color {
    val clean = hex.removePrefix("#")
    val value = clean.toLongOrNull(16) ?: 0xFFFFD54A
    return if (clean.length == 8) Color(value) else Color(0xFF000000 or value)
}

private fun Context.findActivity(): android.app.Activity? {
    var ctx = this
    while (ctx is android.content.ContextWrapper) {
        if (ctx is android.app.Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

@Composable
private fun ReaderSettingsSheet(
    theme: ReaderThemeSpec,
    themes: List<ReaderThemeSpec>,
    fontSize: Float,
    dark: Boolean,
    pageTurn: String,
    eInk: Boolean,
    appearance: String,
    brightness: Float,
    onTheme: (String) -> Unit,
    onFontSize: (Float) -> Unit,
    onBrightness: (Float) -> Unit,
    onPageTurn: (String) -> Unit,
    onAppearance: (String) -> Unit,
    onCustomize: () -> Unit,
    onClose: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            // 内容整体可滚动，底部再让出系统手势条，避免六色主题与「自订主题」被面板底边切掉。
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, contentDescription = "关闭") }
            Text("主题与设定", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = { onFontSize((fontSize + 1).coerceAtMost(32f)) }) { Text("大", fontSize = 18.sp) }
        }
        Text("字号 ${fontSize.toInt()} sp", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val fontSlider = rememberSliderCommit(fontSize, onFontSize)
        // 离开面板时补交最后一次拖动值（面板关闭比 250ms 快也不会丢字号）。
        val latestFontCommit = rememberUpdatedState(fontSlider.commitNow)
        DisposableEffect(Unit) { onDispose { latestFontCommit.value() } }
        CommitSlider(fontSlider, 14f..32f, steps = 17)
        Text("亮度", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Slider(
            value = if (brightness < 0f) 0.5f else brightness,
            onValueChange = onBrightness,
            valueRange = 0.05f..1f,
        )
        Text("深浅", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色").forEach { (key, label) ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (appearance == key) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.clickable { onAppearance(key) },
                ) { Text(label, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) }
            }
        }
        Text("翻页方式", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                "slide" to "滑动（轻扫）",
                "fade" to "淡化（渐变）",
                "instant" to "直接切页",
            ).forEach { (key, label) ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (pageTurn == key) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.clickable { onPageTurn(key) },
                ) { Text(label, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) }
            }
        }
        if (eInk) {
            Text(
                "E-Ink Mode 已开启：阅读器固定直接切页，不播放滑动/淡化动画；正文排版固定字距 0、行距 ${
                    "%.1f".format(BookPaginator.EINK_LINE_SPACING_MULTIPLIER)
                }（自订主题的预览即真实效果）。",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        Spacer(Modifier.height(14.dp))
        Text("主题", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 8.dp)) {
            themes.take(3).forEach { item ->
                ThemeTile(item, item.key == theme.key, dark, onTheme)
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            themes.drop(3).forEach { item ->
                ThemeTile(item, item.key == theme.key, dark, onTheme)
            }
        }
        Spacer(Modifier.height(14.dp))
        TextButton(onClick = onCustomize) { Text("自订主题") }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun FontChip(
    option: ReaderFontOption,
    selectedId: String,
    plan: com.leo.bookself.services.ReaderFontPlan?,
    onFont: (String) -> Unit,
    onFontUnavailable: (ReaderFontOption) -> Unit,
    onFontReplace: (ReaderFontOption) -> Unit,
) {
    val importedAction = option.id == ReaderFonts.ImportedId
    // 回退（如 createFromAsset 失败）的 plan 不算可用：不显示选中态，状态写「不可用」，
    // 与「当前：系统默认字体（已回退系统字体）」保持一致。
    val chip = fontChipState(option.id, plan, selectedId)
    val available = chip.available
    val selected = chip.selected
    Column {
        Surface(
            color = when {
                selected -> MaterialTheme.colorScheme.primaryContainer
                importedAction && !available -> MaterialTheme.colorScheme.surfaceVariant
                available -> MaterialTheme.colorScheme.surfaceVariant
                else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
            },
            shape = RoundedCornerShape(8.dp),
            // 单击只负责选中/首次导入；已导入后的换文件走下面的次级入口，不改原流程。
            modifier = Modifier.clickable { if (available) onFont(option.id) else onFontUnavailable(option) },
        ) {
            Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                // 导入项主界面固定通用名：旧 tsanger 文件也不能把真实 family 带出来。
                Text(
                    if (importedAction && available) ReaderFonts.importedDisplayName() else option.label,
                    fontSize = 12.sp,
                )
                when {
                    chip.fallback && importedAction -> Text(
                        "不可用，点按重新导入",
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.error,
                    )
                    chip.fallback -> Text(
                        "不可用，已回退系统字体",
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.error,
                    )
                    importedAction -> Text(
                        when {
                            selected -> "当前使用"
                            available -> "点按选中"
                            else -> "点此导入"
                        },
                        fontSize = 10.sp,
                        color = if (available) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    !available -> Text("未内置", fontSize = 10.sp, color = MaterialTheme.colorScheme.error)
                }
            }
        }
        if (importedAction && available) {
            // 已导入后仍可重新打开 SAF picker 换一个字体文件（P1-1）。
            Text(
                "更换字体文件…",
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .clickable { onFontReplace(option) }
                    .padding(vertical = 2.dp, horizontal = 2.dp),
            )
        }
    }
}

@Composable
private fun ThemeTile(theme: ReaderThemeSpec, selected: Boolean, dark: Boolean, onTheme: (String) -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickable { onTheme(theme.key) },
    ) {
        Box(
            Modifier
                .size(width = 64.dp, height = 84.dp)
                .background(Color(theme.swatch), RoundedCornerShape(10.dp))
                .then(if (selected) Modifier.padding(2.dp).background(Color.White, RoundedCornerShape(8.dp)) else Modifier),
        ) {
            Text(
                theme.label,
                color = Color.White,
                fontSize = 13.sp,
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }
}

@Composable
private fun CustomThemeSheet(
    previewText: String,
    fontSize: Float,
    lineMultiplier: Float,
    charSpacing: Float,
    pageMargin: Float,
    /** E-Ink Mode：预览与正文一样强制字距 0、行距 1.8（滑杆只影响非 E-Ink 排版）。 */
    eInk: Boolean,
    bold: Boolean,
    fontFamily: String,
    appliedFontLabel: String,
    /** 正文实际加载结果：回退时该字体 chip 必须同步显示「不可用」，不能还标「当前使用」。 */
    appliedPlan: com.leo.bookself.services.ReaderFontPlan,
    /** 正文实际使用的 Typeface（含已导入字体/内置字体），预览与分页必须是同一个实例。 */
    previewTypeface: Typeface,
    /** 预览纸色/字色：与正文同一份 [previewPaper] 结果。 */
    previewPaper: PreviewPaper,
    fontPlans: Map<String, com.leo.bookself.services.ReaderFontPlan>,
    alignment: String,
    allowJustify: Boolean,
    onFontSize: (Float) -> Unit,
    onLine: (Float) -> Unit,
    onSpacing: (Float) -> Unit,
    onMargin: (Float) -> Unit,
    onBold: (Boolean) -> Unit,
    onFont: (String) -> Unit,
    onFontUnavailable: (ReaderFontOption) -> Unit,
    onFontReplace: (ReaderFontOption) -> Unit,
    onAlignment: (String) -> Unit,
    onJustify: (Boolean) -> Unit,
    onReset: () -> Unit,
) {
    // 四个排版滑杆都走「停手才提交」：整本分页是全量 StaticLayout，每动一格重排一次
    // 会把 CPU 打满并把多次重排堆在一起（P2-17）。预览读临时值，所以拖动仍然跟手。
    val sizeCommit = rememberSliderCommit(fontSize, onFontSize)
    val lineCommit = rememberSliderCommit(lineMultiplier, onLine)
    val spacingCommit = rememberSliderCommit(charSpacing, onSpacing)
    val marginCommit = rememberSliderCommit(pageMargin, onMargin)
    val commitAll = rememberUpdatedState {
        sizeCommit.commitNow()
        lineCommit.commitNow()
        spacingCommit.commitNow()
        marginCommit.commitNow()
    }
    // 面板被直接关掉（滑杆还在防抖窗口内）时补交，不丢最后一次拖动。
    DisposableEffect(Unit) { onDispose { commitAll.value() } }

    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 20.dp),
    ) {
        Text("自订主题", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(12.dp))
        // 预览与正文共用同一份 effective 排版参数：E-Ink 下就是真实的「字距 0 / 行距 1.8」，
        // 不是把用户滑杆原值缩样。
        val previewTypography = readerPreviewTypography(
            spacingCommit.value.floatValue,
            sizeCommit.value.floatValue,
            lineCommit.value.floatValue,
            eInk,
        )
        Surface(shape = RoundedCornerShape(14.dp), color = Color(previewPaper.background)) {
            AndroidView(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                factory = { TextView(it) },
                update = { view ->
                    view.text = previewText
                    view.maxLines = 3
                    view.ellipsize = android.text.TextUtils.TruncateAt.END
                    // 纸色/字色/字体都取自正文的实际口径（P2-26），预览与正文不再两套外观。
                    view.setTextColor(Color(previewPaper.text).toArgb())
                    view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeCommit.value.floatValue)
                    view.setLineSpacing(0f, previewTypography.lineSpacingMultiplier)
                    view.letterSpacing = previewTypography.letterSpacingEm
                    view.typeface = previewTypeface
                },
            )
        }
        if (previewTypography.fixedByEInk) {
            // 滑杆在 E-Ink 下仍可调（保存给下次非 E-Ink 启动用），但正文与预览都不跟它变，
            // 必须明确说出来，避免被当成滑杆坏了。
            Text(
                "E-Ink 模式固定排版：字距 0、行距 ${
                    "%.1f".format(BookPaginator.EINK_LINE_SPACING_MULTIPLIER)
                }（预览即正文实际效果，字距/行距滑杆不改变正文）",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        Text("字号 ${sizeCommit.value.floatValue.toInt()} sp", fontSize = 12.sp)
        CommitSlider(sizeCommit, 14f..32f, steps = 17)
        Text("行距 ${"%.2f".format(lineCommit.value.floatValue)}", fontSize = 12.sp)
        CommitSlider(lineCommit, 1f..3f)
        Text("字符间距 ${"%.1f".format(spacingCommit.value.floatValue)}", fontSize = 12.sp)
        CommitSlider(spacingCommit, 0f..10f)
        Text("左右页边距 ${"%.0f".format(marginCommit.value.floatValue * 100)}%", fontSize = 12.sp)
        CommitSlider(marginCommit, 0f..0.10f)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("粗体文字", fontSize = 14.sp, modifier = Modifier.weight(1f))
            Switch(checked = bold, onCheckedChange = onBold)
        }
        Text("字体", fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
        Text(
            "当前：$appliedFontLabel",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // 字体来源必须看得见：内置 / 已导入 / 系统族；缺文件或加载回退时标「未内置/不可用」，
        // 点按只给明确提示（通用导入项才开文件选择器），绝不悄悄换字体。
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
            ReaderFonts.options.take(3).forEach { option ->
                val plan = ReaderFonts.fontChipPlan(option.id, fontPlans, appliedPlan)
                FontChip(option, fontFamily, plan, onFont, onFontUnavailable, onFontReplace)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
            ReaderFonts.options.drop(3).forEach { option ->
                val plan = ReaderFonts.fontChipPlan(option.id, fontPlans, appliedPlan)
                FontChip(option, fontFamily, plan, onFont, onFontUnavailable, onFontReplace)
            }
        }
        Text("文字对齐", fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("left" to "左对齐", "justified" to "两端对齐").forEach { (key, label) ->
                Surface(
                    color = if (alignment == key) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.clickable { onAlignment(key) },
                ) { Text(label, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            Text("允许两端对齐", fontSize = 14.sp, modifier = Modifier.weight(1f))
            Switch(checked = allowJustify, onCheckedChange = onJustify)
        }
        TextButton(onClick = onReset) { Text("重设主题", color = MaterialTheme.colorScheme.error) }
        Spacer(Modifier.height(24.dp))
    }
}

/**
 * 正文内插图 / 插图页的绘制 span：宽度返回 box 宽，行高撑到 box 高，绘制时把位图
 * 缩放铺满 box；有图注时位图只占上面 [imageHeightPx]，下面在分页预留的剩余高度里
 * 画图注（超出 45% 页高上限的部分被裁剪）。
 *
 * 用 `ImageSpan` 会踩两个坑：`getSize()` 取 drawable 的 intrinsic 宽度（位图原像素宽度，
 * 常常比版心宽），行高也按 intrinsic 算；`setBounds` 只影响绘制，不影响测量。结果就是
 * 这一行被撑爆、页面里的正文只剩一行。
 */
private class BitmapBoxSpan(
    private val bitmap: android.graphics.Bitmap?,
    widthPx: Int,
    imageWidthPx: Int,
    private val imageHeightPx: Int,
    boxHeightPx: Int,
    private val captionLayout: android.text.StaticLayout?,
    private val captionGapPx: Int,
    lineSpacingMultiplier: Float = 1f,
) : android.text.style.ReplacementSpan() {

    private val boxWidth = widthPx.coerceAtLeast(1)
    private val boxHeight = boxHeightPx.coerceAtLeast(1)
    private val imageWidth = imageWidthPx.coerceIn(0, boxWidth)
    private val imageHeight = imageHeightPx.coerceIn(0, boxHeight)
    // StaticLayout 会把行高再乘一次行距倍数；先折算 ascent，图片行高才等于分页盒高。
    private val ascentPx = imageLineAscentPx(boxHeight, lineSpacingMultiplier)

    init {
        // 分页已经按宽高比收敛过，这里只在极端降级时防溢出。
        require(boxWidth > 0 && boxHeight > 0)
    }

    override fun getSize(
        paint: android.graphics.Paint,
        text: CharSequence,
        start: Int,
        end: Int,
        fm: android.graphics.Paint.FontMetricsInt?,
    ): Int {
        fm?.apply {
            ascent = -ascentPx
            top = -ascentPx
            descent = 0
            bottom = 0
        }
        return boxWidth
    }

    override fun draw(
        canvas: android.graphics.Canvas,
        text: CharSequence,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: android.graphics.Paint,
    ) {
        // 行距被 StaticLayout 乘过之后，基线以上只剩 ascended 高度；图片从行顶开始画，
        // 才能真正占满分页算好的 boxHeight（旧的 y - boxHeight 会画到上一行/页外）。
        val glyphTop = top.toFloat()
        bitmap?.let { image ->
            // 位图按分页算好的宽高居中；有图注时高度只占 imageHeight，图注在下方。
            val left = x + (boxWidth - imageWidth) / 2f
            val dst = android.graphics.RectF(
                left,
                glyphTop,
                left + imageWidth,
                glyphTop + imageHeight,
            )
            canvas.drawBitmap(image, null, dst, null)
        }
        captionLayout?.let { layout ->
            val captionTop = glyphTop + imageHeight + captionGapPx
            canvas.save()
            // 分页按 45% 页高封顶；超出部分裁剪，绝不让图注画到页脚/下一页。
            canvas.clipRect(
                x,
                captionTop,
                x + boxWidth,
                glyphTop + boxHeight,
            )
            canvas.translate(x, captionTop)
            layout.draw(canvas)
            canvas.restore()
        }
    }
}
