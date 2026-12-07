package com.leo.bookself.services

import android.os.Build
import java.text.Normalizer
import java.util.Locale

/** Search folding: width/case folding + pinyin (Han-Latin) when the platform has ICU transliteration. */
object SearchText {
    fun fold(value: String): String {
        var text = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        if (Build.VERSION.SDK_INT >= 29) {
            text = runCatching {
                android.icu.text.Transliterator.getInstance("Han-Latin").transliterate(text)
            }.getOrDefault(text)
        }
        text = Normalizer.normalize(text, Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
        return text.replace(" ", "").replace("\u3000", "").trim()
    }
}
