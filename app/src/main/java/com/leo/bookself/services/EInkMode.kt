package com.leo.bookself.services

import android.content.Context
import android.content.SharedPreferences

/**
 * 全局 E-Ink Mode（电子墨水/低刷新设备）：一个开关，贯穿阅读器与搜索。
 *
 * 目标不是「换一套皮肤」，而是**最简轻量运行**：
 *  - 阅读器直接切页，不跑滑动/淡化动画，不组合相邻页；
 *  - 搜索不再为结果自动拉取远端封面（避免 SMB 往返与解码抖动）；
 *  - 界面尽量少做大面积重绘。
 *
 * 偏好落在 `bookself.einkMode`（与其它界面设置同一个 SharedPreferences）。
 * **重启生效**：进程启动时 [initAtBoot] 读一次 prefs 到 [bootEnabled]，
 * 之后界面只读 [isBootEnabled] 这个普通 Boolean，不再监听/轮询偏好；
 * 设置页切换只写 prefs（[setEnabled]），当前会话行为不变，下次启动才生效。
 */
object EInkMode {
    const val PREF_KEY = "bookself.einkMode"
    const val PREFS_NAME = "bookself"

    /**
     * 启动快照：整个进程生命周期内只由 [initAtBoot] 写入。
     * 用 @Volatile 保证 Application 主线程写入后，其它线程读到的是同一个值。
     */
    @Volatile
    var bootEnabled: Boolean = false
        private set

    /** UI 判断运行期行为的唯一入口（阅读器/搜索都读它，不碰 SharedPreferences）。 */
    val isBootEnabled: Boolean get() = bootEnabled

    /** 进程启动时读一次 prefs；`BookselfApp.onCreate` 第一行调用。 */
    fun initAtBoot(context: Context) {
        initAtBoot(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    }

    /** 测试用重载：不依赖 Android Context，直接用 SharedPreferences 验证启动快照语义。 */
    internal fun initAtBoot(prefs: SharedPreferences) {
        bootEnabled = prefs.getBoolean(PREF_KEY, false)
    }

    /**
     * 设置页初始勾选状态：只读「已保存」的偏好用于显示，
     * 不改变本进程运行行为（运行行为只看 [isBootEnabled]）。
     */
    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(PREF_KEY, false)

    /** 只落盘，不更新内存快照：切换后当前会话行为不变，重启应用后生效。 */
    fun setEnabled(context: Context, enabled: Boolean) {
        setEnabled(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), enabled)
    }

    /** 测试用重载：验证写入 prefs 不会污染当前进程的启动快照。 */
    internal fun setEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(PREF_KEY, enabled).apply()
    }
}
