package com.lulabs.fastmoor.util

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.Settings

/**
 * Phone-maker specifics (0.2.1, from testing on a Xiaomi HyperOS phone).
 * Xiaomi, Redmi and POCO phones (MIUI / HyperOS) gate home-screen widgets and shortcuts behind their own
 * 桌面捷徑 (Home screen shortcuts) permission, denied by default for apps installed from a file: a pin request
 * then "succeeds" but the launcher drops it without a word.
 */
object Oem {
    val isXiaomi: Boolean by lazy {
        val m = Build.MANUFACTURER.lowercase()
        val b = Build.BRAND.lowercase()
        m.contains("xiaomi") || b.contains("xiaomi") || b.contains("redmi") || b.contains("poco")
    }

    /** MIUI / HyperOS app op behind 桌面捷徑 (OP_INSTALL_SHORTCUT, a Xiaomi-only op number). */
    private const val OP_INSTALL_SHORTCUT = 10017

    /**
     * 桌面捷徑 state on Xiaomi phones: true = allowed, false = denied, null = unknown (not Xiaomi, an "ask" mode,
     * or the check isn't reachable on this build). Read-only; never changes anything.
     */
    fun shortcutAllowed(ctx: Context): Boolean? {
        if (!isXiaomi) return null
        return try {
            val ops = ctx.getSystemService(AppOpsManager::class.java) ?: return null
            val m = AppOpsManager::class.java.getMethod("checkOpNoThrow",
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java)
            when (m.invoke(ops, OP_INSTALL_SHORTCUT, Process.myUid(), ctx.packageName) as Int) {
                AppOpsManager.MODE_ALLOWED -> true
                AppOpsManager.MODE_IGNORED, AppOpsManager.MODE_ERRORED -> false
                else -> null
            }
        } catch (_: Throwable) { null }
    }

    /** Fastmoor's page in the Xiaomi security center's permission editor (權限管理), or null on other phones. */
    fun permEditor(ctx: Context): Intent? = if (!isXiaomi) null else
        Intent("miui.intent.action.APP_PERM_EDITOR").putExtra("extra_pkgname", ctx.packageName)

    /** Settings › Apps › Fastmoor (App info): the fallback, and on HyperOS the page that holds 權限管理. */
    fun appDetails(ctx: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))

    /** The Xiaomi 桌面捷徑 path, Chinese (as HyperOS shows it in zh-TW) plus the English labels. */
    const val SHORTCUT_PATH = "權限管理 › 其他權限 › 桌面捷徑 → 始終允許\n(Permissions › Other permissions › Home screen shortcuts → Always allow)"
}
