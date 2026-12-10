package com.leo.bookself.services

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.leo.bookself.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 系统应用图标。
 *
 * 共六款：棕色（默认）、蓝色、旧版两张原图，以及 renders 里的四张满幅底色图。
 * Android 不允许运行时修改 `android:icon`，只能预先声明若干个 activity-alias
 * （每个 alias 一套图标），每次只启用其中一个。所以「哪个 alias 被启用」才是
 * 事实来源：SharedPreferences 只记录上一次的选择，启动时一律按系统状态回写。
 */
data class AppIconOption(
    val id: String,
    val title: String,
    val previewRes: Int,
    val alias: String,
    val enabledByDefault: Boolean,
)

/** 一步组件启停；alias 是完整的 activity-alias 组件名。 */
data class AppIconStep(val alias: String, val enabled: Boolean)

object AppIconCatalog {
    const val PREFS_NAME = "bookself"
    const val PREF_KEY = "bookself.appIcon"

    /**
     * 棕色沿用旧「默认」组件身份，升级后已安装的桌面入口不会失效，
     * 只是它指向的图标资源从旧主图换成棕色。
     */
    const val DEFAULT_ALIAS = "com.leo.bookself.IconDefault"

    /** 旧版蓝色入口；保留原组件名，升级后已选蓝色不失效。 */
    const val BLUE_ALIAS = "com.leo.bookself.IconBlue"

    /**
     * 旧版的棕色入口。保留它只为了把已选棕色的老用户迁移到 [DEFAULT_ALIAS]：
     * 它不在选项里（不会出现额外选项），清单里也只指向棕色图标。
     */
    const val LEGACY_BROWN_ALIAS = "com.leo.bookself.IconBrown"

    val options = listOf(
        AppIconOption("", "棕色", R.drawable.ic_launcher_preview_brown, DEFAULT_ALIAS, true),
        AppIconOption("blue", "蓝色", R.drawable.ic_launcher_preview_blue, BLUE_ALIAS, false),
        // 新增四款：id 用 renders 源文件名，资源名 / 组件名保持稳定映射。
        AppIconOption("01_black_bg_brown", "黑底棕色", R.drawable.ic_launcher_preview_01_black_bg_brown,
            "com.leo.bookself.Icon01BlackBgBrown", false),
        AppIconOption("02_black_bg_blue", "黑底蓝色", R.drawable.ic_launcher_preview_02_black_bg_blue,
            "com.leo.bookself.Icon02BlackBgBlue", false),
        AppIconOption("03_brown_bg_brown", "棕底棕色", R.drawable.ic_launcher_preview_03_brown_bg_brown,
            "com.leo.bookself.Icon03BrownBgBrown", false),
        AppIconOption("04_blue_bg_blue", "蓝底蓝色", R.drawable.ic_launcher_preview_04_blue_bg_blue,
            "com.leo.bookself.Icon04BlueBgBlue", false),
    )

    /** 旧偏好值 `brown`（甚至旧组件名）也收敛到棕色默认项，未知值同样回棕色。 */
    fun option(id: String): AppIconOption = when (id) {
        "brown", "IconBrown" -> options.first { it.id.isEmpty() }
        else -> options.firstOrNull { it.id == id } ?: options.first()
    }
}

/**
 * 一次图标切换的进程级状态（P2-32）：页面只观察，不负责写。
 *
 * `pendingId` 非空时按钮禁用并显示转圈；`currentId` 永远是**系统实际启用**的 alias，
 * 切换失败不做乐观更新。
 */
data class AppIconSwitchState(
    val currentId: String,
    val pendingId: String? = null,
    val errorMessage: String? = null,
)

/** 纯逻辑，不碰 Android API，JVM 单测直接测这里。 */
object AppIconPlanner {
    /**
     * 已启用多个入口时收敛到哪个选项：蓝色优先（升级时保留用户已选蓝），
     * 否则取目录里第一个启用的；全关时回棕色。旧 `.IconBrown` 也是棕色，
     * 天然映射到 `""`。
     */
    fun currentId(isEnabled: (alias: String) -> Boolean): String {
        val blue = AppIconCatalog.option("blue")
        if (isEnabled(blue.alias)) return blue.id
        return AppIconCatalog.options.firstOrNull { isEnabled(it.alias) }?.id ?: ""
    }

    /**
     * 切换落定后的状态（P2-32）：`select` 返回的是「打算启用的 id」，不是事务结果，
     * 所以必须再用系统实际启用的 alias 复核——失败时保留实际值并给出错误文案，
     * 不做乐观更新（否则图标没换、界面却打勾）。
     */
    fun settled(
        requestedId: String,
        landedId: String,
        actualId: String,
        failureMessage: String = "图标没有更换成功，请稍后再试。",
    ): AppIconSwitchState = AppIconSwitchState(
        currentId = actualId,
        pendingId = null,
        errorMessage = if (actualId == requestedId && landedId == requestedId) null else failureMessage,
    )

    /**
     * 切换步骤：先启用目标，再关掉其余（包括旧棕色迁移入口）。
     * 顺序不能颠倒——先关后开的一瞬间会有 0 个桌面入口，启动器可能把 App 判为卸载。
     */
    fun steps(target: AppIconOption): List<AppIconStep> =
        listOf(AppIconStep(target.alias, true)) +
            AppIconCatalog.options
                .filter { it.id != target.id }
                .map { AppIconStep(it.alias, false) } +
            AppIconStep(AppIconCatalog.LEGACY_BROWN_ALIAS, false)
}

class AppIconController(private val context: Context) {
    private val prefs = context.getSharedPreferences(AppIconCatalog.PREFS_NAME, Context.MODE_PRIVATE)
    private val pm: PackageManager get() = context.packageManager

    /**
     * 切换图标跑在**进程级** scope，而不是设置页的组合协程（P2-32）。
     *
     * 写 activity-alias 的 PackageManager 调用在协程被取消后仍可能已经生效：
     * 用户在切换瞬间返回，页面协程作废，界面就永远拿不到「换了/没换成」的结果。
     * 放进独立 scope 后页面只观察 [switchState]，离页/重建都只是少一个观察者。
     */
    private val switchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _switchState = MutableStateFlow(AppIconSwitchState(currentId()))
    val switchState: StateFlow<AppIconSwitchState> = _switchState.asStateFlow()

    /** 发起切换；已有切换在跑或是同一款图标时返回 false（不重复启用/关闭 alias）。 */
    fun selectAsync(option: AppIconOption): Boolean {
        val state = _switchState.value
        if (state.pendingId != null) return false
        if (state.currentId == option.id) return false
        _switchState.value = state.copy(pendingId = option.id, errorMessage = null)
        switchScope.launch {
            val landed = runCatching { select(option) }.getOrDefault("")
            val actual = runCatching { currentId() }.getOrDefault(state.currentId)
            _switchState.value = AppIconPlanner.settled(option.id, landed, actual)
        }
        return true
    }

    fun isEnabled(alias: String): Boolean =
        when (pm.getComponentEnabledSetting(component(alias))) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> false
            else -> AppIconCatalog.options.firstOrNull { it.alias == alias }?.enabledByDefault ?: false
        }

    fun isEnabled(option: AppIconOption): Boolean = isEnabled(option.alias)

    fun currentId(): String = AppIconPlanner.currentId(::isEnabled)

    /**
     * 每次启动时对齐一次：一个入口都没有就补回棕色；覆盖安装 / 旧版棕色
     * （`.IconBrown`）留下的入口这时迁到 `.IconDefault`；多个入口收敛成一个。
     */
    fun reconcile(): String {
        val target = AppIconCatalog.option(currentId())
        normalize(target)
        return target.id
    }

    fun select(option: AppIconOption): String {
        normalize(option)
        return option.id
    }

    private fun normalize(target: AppIconOption) {
        // 目标没开成就立刻收手：否则会先把其余入口关掉，桌面一个图标都不剩。
        if (!isEnabled(target.alias) && !setEnabled(target.alias, true)) return
        for (step in AppIconPlanner.steps(target)) {
            if (!step.enabled && isEnabled(step.alias)) setEnabled(step.alias, false)
        }
        prefs.edit().putString(AppIconCatalog.PREF_KEY, target.id).apply()
    }

    private fun setEnabled(alias: String, enabled: Boolean): Boolean = runCatching {
        pm.setComponentEnabledSetting(
            component(alias),
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            // 不杀进程：切换时 App 还在前台，杀进程会直接把用户踢回桌面。
            PackageManager.DONT_KILL_APP,
        )
    }.isSuccess

    private fun component(alias: String) = ComponentName(context.packageName, alias)
}
