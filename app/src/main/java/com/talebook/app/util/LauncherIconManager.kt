package com.talebook.app.util

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.DrawableRes
import com.talebook.app.R

/**
 * 一种桌面图标。
 *
 * @param alias Manifest 里那个 activity-alias 的完整类名。
 *   写全名是因为 setComponentEnabledSetting 要按真实组件名找：Manifest 里写的
 *   `.launcher.IconWarm` 编译后是「namespace + 相对名」，跟 applicationId 无关
 *   （debug 包 applicationId 带 .debug 后缀，组件类名不变），所以这里固定写 namespace 全名。
 */
data class LauncherIconOption(
    val id: String,
    val label: String,
    val alias: String,
    @param:DrawableRes val previewRes: Int
)

/**
 * 桌面图标切换（3.4.6）。
 *
 * 每种图标是 Manifest 里一个指向 MainActivity 的 activity-alias，切换就是
 * 「启用选中的那条、禁用其余的」（PackageManager.setComponentEnabledSetting）。
 * 主 activity 自己没有 LAUNCHER 入口，否则换了图标桌面上会并排出现两个。
 *
 * 加新图标三步：切一套 mipmap 图、Manifest 加一个 alias（android:enabled="false"）、
 * 这里 [options] 加一行。选中项存 SettingsRepository 的 launcher_icon 键，
 * 启动时 TalebookApp 会调 [apply] 校对一次（防止用户在系统设置里动过组件状态）。
 */
object LauncherIconManager {

    const val DEFAULT_ID = "classic"

    val options = listOf(
        LauncherIconOption(DEFAULT_ID, "经典紫", "com.talebook.app.launcher.IconClassic", R.mipmap.ic_launcher),
        LauncherIconOption("warm", "暖橙书页", "com.talebook.app.launcher.IconWarm", R.mipmap.ic_launcher_warm),
        LauncherIconOption("ink", "墨紫金书签", "com.talebook.app.launcher.IconInk", R.mipmap.ic_launcher_ink)
    )

    fun option(id: String?): LauncherIconOption = options.firstOrNull { it.id == id } ?: options.first()

    private fun component(context: Context, option: LauncherIconOption): ComponentName =
        ComponentName(context.packageName, option.alias)

    /** 没在代码里显式设置过时按 Manifest 默认算：只有 classic 默认为启用。 */
    private fun isEnabled(pm: PackageManager, cmp: ComponentName, option: LauncherIconOption): Boolean =
        when (pm.getComponentEnabledSetting(cmp)) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> false
            else -> option.id == DEFAULT_ID
        }

    /**
     * 把选中的图标应用到系统；已经是这样就不动组件（免得每次启动都惊动桌面）。
     *
     * 先启用新的、再禁用其余的：反过来的话中间会有一瞬间桌面里一个入口都没有。
     */
    fun apply(context: Context, id: String?) {
        val pm = context.packageManager
        val chosen = option(id)
        val ordered = options.filter { it.id == chosen.id } + options.filter { it.id != chosen.id }
        ordered.forEach { option ->
            val want = option.id == chosen.id
            if (isEnabled(pm, component(context, option), option) != want) {
                pm.setComponentEnabledSetting(
                    component(context, option),
                    if (want) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
        }
    }
}
