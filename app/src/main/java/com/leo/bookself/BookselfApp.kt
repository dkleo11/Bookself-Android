package com.leo.bookself

import android.app.Application
import com.leo.bookself.data.LibraryRepository
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader

class BookselfApp : Application() {
    lateinit var repository: LibraryRepository
        private set

    override fun onCreate() {
        super.onCreate()
        PDFBoxResourceLoader.init(this)
        repository = LibraryRepository(this)
    }
}
