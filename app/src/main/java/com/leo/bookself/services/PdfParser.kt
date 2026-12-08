package com.leo.bookself.services

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.io.IOException

object PdfParser {
    /**
     * 每页一篇。整本都抽不出文字分两种情况：
     * - 扫描版 PDF：每页正常提取但结果为空（返回空串，由上层放占位文案）；
     * - 损坏 / 加密 PDF：每页提取都抛异常，这里必须抛出去，不能当空白页糊过去
     *   （否则用户看到的是一本「全是空白页」的书，错误被彻底吞掉）。
     */
    fun pageTexts(file: File): List<String> {
        PDDocument.load(file).use { doc ->
            val stripper = PDFTextStripper()
            val pages = ArrayList<String>(doc.numberOfPages)
            var failures = 0
            var firstError: Exception? = null
            for (i in 1..doc.numberOfPages) {
                stripper.startPage = i
                stripper.endPage = i
                val text = runCatching { stripper.getText(doc) }
                    .onFailure { error ->
                        failures++
                        if (firstError == null) firstError = error as? Exception
                    }
                    .getOrDefault("")
                pages.add(text.trim())
            }
            if (pages.isNotEmpty() && failures == pages.size) {
                throw IOException("PDF 文字提取失败：${firstError?.message ?: "未知错误"}")
            }
            return pages
        }
    }

    fun metadata(file: File): Pair<String?, String?> = runCatching {
        PDDocument.load(file).use { doc ->
            val info = doc.documentInformation
            info.title?.trim()?.ifEmpty { null } to info.author?.trim()?.ifEmpty { null }
        }
    }.getOrDefault(null to null)

    /** Render page 1 to a JPEG cover (same as iOS PDFKit first-page cover). */
    fun extractCover(file: File, destination: File, targetWidth: Int = 600): Boolean {
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            PdfRenderer(pfd).use { renderer ->
                if (renderer.pageCount <= 0) return false
                renderer.openPage(0).use { page ->
                    val ratio = page.height.toFloat() / page.width.toFloat()
                    val width = targetWidth
                    val height = (width * ratio).toInt().coerceAtLeast(1)
                    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    try {
                        bitmap.eraseColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        destination.parentFile?.mkdirs()
                        destination.outputStream().use { out ->
                            bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
                        }
                        return true
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
        } finally {
            runCatching { pfd.close() }
        }
    }
}
