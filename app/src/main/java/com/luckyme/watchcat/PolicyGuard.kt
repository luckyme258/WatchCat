package com.luckyme.watchcat

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.webkit.WebView

/**
 * 系统角色探测（0.7.0）：**只读，不做任何否决**。
 *
 * 0.6.0 的写入时否决（`rejectReason`）已删除。理由：保护名单是"我不想让别人看见什么"，
 * 用户点选输入法、WebView、甚至桌面，都该由他自己决定；真正的硬禁只有风险名单那三条
 * （`system` / 当前桌面 / `uid<10000`），而那三条在选择器里按 uid 与角色判断，不需要这一层。
 *
 * 判据**全部取自 Android 自己的标记**，不自建角色清单：
 *   · 当前桌面：`ACTION_MAIN` + `CATEGORY_HOME` 的 `resolveActivity`；
 *   · 当前输入法：`Settings.Secure.DEFAULT_INPUT_METHOD`（形如 `pkg/.Service`）；
 *   · 当前 WebView：`WebView.getCurrentWebViewPackage()`。
 *
 * 取不到就给 null，界面少给一条提示，不猜、不拦。
 */
object PolicyGuard {

    /** 当前桌面。选择器用它把"桌面"这一行标灰（风险名单硬禁）。 */
    fun currentHome(ctx: Context): String? = runCatching {
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        ctx.packageManager.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName
    }.getOrNull()?.takeIf { it.isNotEmpty() }

    fun currentIme(ctx: Context): String? = runCatching {
        Settings.Secure.getString(ctx.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.substringBefore('/')
            ?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    fun currentWeb(ctx: Context): String? = runCatching { WebView.getCurrentWebViewPackage()?.packageName }
        .getOrNull()?.takeIf { it.isNotEmpty() }

    /** 预装标记，**只用于 UI 角标**（「系统」），不参与否决。 */
    fun isSystem(ai: android.content.pm.ApplicationInfo): Boolean =
        (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
}
