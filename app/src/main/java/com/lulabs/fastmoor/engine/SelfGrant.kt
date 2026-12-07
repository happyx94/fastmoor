package com.lulabs.fastmoor.engine

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import com.lulabs.fastmoor.FastmoorAccessibilityService
import com.lulabs.fastmoor.adb.SelfAdb
import com.lulabs.fastmoor.core.EventLog
import java.util.concurrent.TimeoutException

/**
 * One-tap grants for the phase-2 permissions (Setup › More permissions). BLOCKING — call off the main thread
 * (the UI uses Bg.io; shell work is serialised on Bg.adb by AdbExec). Each logs
 * `EVT SELF_GRANT what=<a11y|usage|notif_listener|runtime> route=<settings|self_adb> ok=<bool> [out=]`.
 */
internal object SelfGrant {
    private fun pkg(ctx: Context) = ctx.packageName

    fun canUseAdb(ctx: Context): Boolean = SelfAdb.isPaired(ctx)

    private fun shell(ctx: Context, what: String, cmd: String): Res {
        if (!SelfAdb.isPaired(ctx)) return Res(false, "Fastmoor isn't paired (Setup step 3)")
        val r = AdbExec.shell(ctx, cmd, 20_000L)
        val out = r.output.trim()
        val ok = r.ok && !AdbExec.badOutput(out)
        EventLog.add(ctx, "SELF_GRANT", "what" to what, "route" to "self_adb", "ok" to ok, "out" to out.take(80).ifEmpty { r.message })
        return Res(ok, if (ok) "done" else out.take(120).ifEmpty { r.message })
    }

    /**
     * Turn on Fastmoor's accessibility service, keeping every service that's already on. Writes Settings.Secure directly
     * when Fastmoor holds WRITE_SECURE_SETTINGS, otherwise runs `settings put secure …` over self-ADB. Then waits ≤4 s
     * for Android to bind the service.
     *
     * The current list is re-read immediately before each write (on the ADB thread for the self-ADB route), and a
     * read that fails aborts with nothing written — writing a list with only Fastmoor would switch off TalkBack,
     * Universal switch and every other service. Only a successful null/blank read means "none on".
     */
    fun enableAccessibility(ctx: Context): Res {
        val cr = ctx.contentResolver
        val me = FastmoorAccessibilityService.flat(ctx)
        var route = "settings"
        var wrote = false
        if (SelfAdb.hasWriteSecureSettings(ctx)) {
            val cur = readA11y(ctx)
            if (cur.isFailure) return a11yReadFailed(ctx, route)
            wrote = try {
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, A11ySetting.withService(cur.getOrNull(), me)) &&
                    Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            } catch (_: Exception) { false }
        }
        if (!wrote) {
            route = "self_adb"
            if (!SelfAdb.isPaired(ctx)) return Res(false, "Needs the permission from Setup step 2 or pairing from step 3")
            // Compose the command on the ADB thread, right before it runs: the ADB queue can hold it for a while.
            var readFailed = false
            val r = try {
                AdbExec.call(40_000L) {
                    val cur = readA11y(ctx)
                    if (cur.isFailure) { readFailed = true; SelfAdb.Result(false, "read failed") }
                    else SelfAdb.shell(ctx, "settings put secure enabled_accessibility_services " +
                        "${ShellText.quote(A11ySetting.withService(cur.getOrNull(), me))} && settings put secure accessibility_enabled 1", 20_000L)
                }
            } catch (e: TimeoutException) {
                SelfAdb.Result(false, "ADB busy (timed out)")
            } catch (e: Exception) {
                SelfAdb.Result(false, "adb error: ${e.cause?.message ?: e.message ?: e.javaClass.simpleName}")
            }
            if (readFailed) return a11yReadFailed(ctx, route)
            if (!r.ok || AdbExec.badOutput(r.output)) {
                EventLog.add(ctx, "SELF_GRANT", "what" to "a11y", "route" to route, "ok" to false, "out" to r.output.trim().take(80).ifEmpty { r.message })
                return Res(false, r.output.trim().take(120).ifEmpty { r.message })
            }
        }
        val end = System.currentTimeMillis() + 4000
        while (!FastmoorAccessibilityService.running && System.currentTimeMillis() < end) Thread.sleep(200)
        val on = FastmoorAccessibilityService.running
        EventLog.add(ctx, "SELF_GRANT", "what" to "a11y", "route" to route, "ok" to on)
        return if (on) Res(true, "Accessibility service is on")
        else Res(false, "The setting was written, but Android hasn't started the service. Turn it on in Accessibility settings.")
    }

    /** Success with null/blank = no service on; failure = the read itself threw (never treat that as "none on"). */
    private fun readA11y(ctx: Context): Result<String?> =
        runCatching { Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) }

    private fun a11yReadFailed(ctx: Context, route: String): Res {
        EventLog.add(ctx, "SELF_GRANT", "what" to "a11y", "route" to route, "ok" to false, "reason" to "read_failed")
        return Res(false, "Couldn't read your current accessibility settings — nothing changed")
    }

    /** Usage access (app opened/closed triggers). */
    fun usageAccess(ctx: Context): Res = shell(ctx, "usage", "appops set ${pkg(ctx)} GET_USAGE_STATS allow")

    /** Notification access for [component] (flattened ComponentName of the notification listener service). */
    fun notificationListener(ctx: Context, component: String): Res =
        shell(ctx, "notif_listener", "cmd notification allow_listener ${ShellText.quote(component)}")

    /**
     * `pm grant` each runtime permission as its own command (`;`, so one refusal doesn't skip the rest), then judge
     * by checkSelfPermission rather than shell output: Android refuses some grants quietly (hard-restricted SMS /
     * call-log permissions log to logcat, not stdout). Result: "Granted: X; not granted: Y" — ok only if all are held.
     */
    fun runtime(ctx: Context, perms: List<String>): Res {
        val want = perms.distinct().filter { it.matches(PERM_NAME) }
        if (want.isEmpty()) return Res(true, "nothing to grant")
        if (!SelfAdb.isPaired(ctx)) return Res(false, "Fastmoor isn't paired (Setup step 3)")
        val todo = want.filterNot { held(ctx, it) }
        var r: SelfAdb.Result? = null
        if (todo.isNotEmpty()) {
            r = AdbExec.shell(ctx, todo.joinToString("; ") { "pm grant ${pkg(ctx)} $it" }, 20_000L)
            // A grant is normally visible at once; allow a moment for the permission cache to catch up.
            val end = System.currentTimeMillis() + 1500
            while (want.any { !held(ctx, it) } && System.currentTimeMillis() < end) Thread.sleep(150)
        }
        val granted = want.filter { held(ctx, it) }
        val missing = want - granted.toSet()
        val ok = missing.isEmpty()
        EventLog.add(ctx, "SELF_GRANT", "what" to "runtime", "route" to "self_adb", "ok" to ok,
            "granted" to granted.joinToString(",") { short(it) }, "missing" to missing.joinToString(",") { short(it) },
            "out" to (r?.let { it.output.trim().take(80).ifEmpty { it.message } } ?: "already held"))
        if (ok) return Res(true, "Granted: " + granted.joinToString(", ") { short(it) })
        if (granted.isEmpty() && r != null && !r.ok) return Res(false, r.message)
        val msg = (if (granted.isNotEmpty()) "Granted: ${granted.joinToString(", ") { short(it) }}; " else "") +
            "not granted: ${missing.joinToString(", ") { short(it) }}"
        return Res(false, msg)
    }

    private fun held(ctx: Context, perm: String) = ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    private fun short(perm: String) = perm.removePrefix("android.permission.")

    private val PERM_NAME = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
}
