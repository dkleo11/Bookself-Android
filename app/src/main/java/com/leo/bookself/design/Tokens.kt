package com.leo.bookself.design

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Calendar

/**
 * Design tokens mirroring the iOS `BooksTheme` (Apple Books look), while the
 * component layer uses Material 3. Keep the numbers identical to iOS:
 * 32/40pt insets, 48pt header circles, 34pt large titles, 22pt section titles,
 * 1.38 cover aspect, 24pt grid spacing.
 */
object BooksTheme {
    val accent = Color(0xFFFF9500)          // Apple Books orange (#FF9500 family)
    val accentDark = Color(0xFFB26500)

    val paper = Color(0xFFFAF7EF)
    val ink = Color(0xFF211F1C)

    /** iPhone 32dp / tablet 40dp content inset. */
    fun padding(isWide: Boolean): Dp = if (isWide) 40.dp else 32.dp

    val screenPadding: Dp = 32.dp
    val sectionSpacing: Dp = 28.dp
    val coverCornerRadius: Dp = 6.dp
    val gridSpacing: Dp = 24.dp
    const val coverAspect = 1.38f
    val headerCircle: Dp = 48.dp

    val largeTitle = 34.sp
    val sectionTitle = 22.sp
    val caption = 12.sp
    val captionStrong = 13.sp

    private val palettes: List<Pair<Color, Color>> = listOf(
        Color(0xFF2E4260) to Color(0xFF5C7894),
        Color(0xFF8C2929) to Color(0xFFC75C40),
        Color(0xFF24574D) to Color(0xFF6B997A),
        Color(0xFFD1B88C) to Color(0xFFF0DEBD),
        Color(0xFF3D3354) to Color(0xFF7A6694),
        Color(0xFFB86B2E) to Color(0xFFE6A861),
    )

    /** Deterministic cover palette, same algorithm as iOS `GeneratedCover.palette`. */
    fun palette(title: String): Pair<Color, Color> {
        var seed = 0
        for (ch in title) {
            seed = (seed * 31 + ch.code) and 0x7fffffff
        }
        return palettes[seed % palettes.size]
    }

    fun cardTint(title: String): Color = palette(title).first
}

/** Timestamp helpers: iOS stores `Date` in JSON as seconds since 2001-01-01. */
object RefDate {
    private const val REFERENCE_OFFSET_SECONDS = 978307200.0

    fun now(): Double = System.currentTimeMillis() / 1000.0 - REFERENCE_OFFSET_SECONDS

    fun fromNowMinusSeconds(seconds: Long): Double = now() - seconds

    fun toMillis(refSeconds: Double): Long = ((refSeconds + REFERENCE_OFFSET_SECONDS) * 1000.0).toLong()

    fun formatDate(refSeconds: Double): String {
        val cal = Calendar.getInstance()
        cal.timeInMillis = toMillis(refSeconds)
        return "%d年%d月%d日".format(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))
    }
}
