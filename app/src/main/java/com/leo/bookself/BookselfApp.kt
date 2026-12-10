package com.leo.bookself

import android.app.Application
import com.leo.bookself.data.LibraryRepository
import com.leo.bookself.services.AppIconController
import com.leo.bookself.services.EInkMode
import com.leo.bookself.services.UpdateChecker
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader

class BookselfApp : Application() {
    lateinit var repository: LibraryRepository
        private set

    /** 更新检查器：设置页、启动 / 回前台自动检查共用同一个实例。 */
    lateinit var updateChecker: UpdateChecker
        private set

    override fun onCreate() {
        // E-Ink Mode 重启生效：进程启动先读一次 prefs 到内存快照，之后 UI 只读普通 Boolean。
        EInkMode.initAtBoot(this)
        super.onCreate()
        PDFBoxResourceLoader.init(this)
        // 桌面入口对齐：清数据 / 覆盖安装 / 切换中途被杀之后，保证恰好一个图标入口在用。
        AppIconController(this).reconcile()
        repository = LibraryRepository(this)
        updateChecker = UpdateChecker(this)
    }
}
