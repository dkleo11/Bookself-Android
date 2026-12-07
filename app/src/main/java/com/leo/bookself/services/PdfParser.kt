package com.leo.bookself.services

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File

object PdfParser {
    fun pageTexts(file: File): List<String> {
        PDDocument.load(file).use { doc ->
            val stripper = PDFTextStripper()
            val pages = ArrayList<String>(doc.numberOfPages)
            for (i in 1..doc.numberOfPages) {
                stripper.startPage = i
                stripper.endPage = i
                val text = runCatching { stripper.getText(doc) }.getOrDefault("")
                pages.add(text.trim())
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
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    destination.parentFile?.mkdirs()
                    destination.outputStream().use { out ->
                        bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
                    }
                    bitmap.recycle()
                    return true
                }
            }
        } finally {
            runCatching { pfd.close() }
        }
    }
}
