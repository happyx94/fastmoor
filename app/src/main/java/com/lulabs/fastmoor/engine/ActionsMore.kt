package com.lulabs.fastmoor.engine

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.provider.Settings
import com.lulabs.fastmoor.adb.SelfAdb
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.keeper.Keeper

/**
 * Settings, intents, sound and screen actions. Each tries the normal API first (WRITE_SECURE_SETTINGS / notification-policy
 * access / foreground activity start), then the self-ADB link when Fastmoor is paired, then tells the user what's missing.
 */
internal object MoreActions {
    val TYPES = setOf("adb_wifi_set", "usb_debugging", "settings_put", "force_stop", "open_url", "send_intent", "ringer_mode",
        "screen_timeout", "dnd", "brightness")
    private val WD_OK = setOf("ALREADY_ON", "ENABLE_OK")
    private val DND = mapOf("off" to NotificationManager.INTERRUPTION_FILTER_ALL, "priority" to NotificationManager.INTERRUPTION_FILTER_PRIORITY,
        "alarms" to NotificationManager.INTERRUPTION_FILTER_ALARMS, "none" to NotificationManager.INTERRUPTION_FILTER_NONE)
    private val RINGER = mapOf("normal" to AudioManager.RINGER_MODE_NORMAL, "vibrate" to AudioManager.RINGER_MODE_VIBRATE, "silent" to AudioManager.RINGER_MODE_SILENT)

    fun run(rc: RunCtx, type: String, p: Map<String, String>): Res {
        val ctx = rc.ctx
        return when (type) {
            "adb_wifi_set" -> if ((p["state"] ?: "on") == "off") putSetting(ctx, "global", "adb_wifi_enabled", "0")
                else Keeper.ensure(ctx, "macro", force = false).let { Res(it in WD_OK, it) }
            "usb_debugging" -> putSetting(ctx, "global", "development_settings_enabled", "1").let { d ->
                if (!d.ok) d else putSetting(ctx, "global", "adb_enabled", "1")
            }
            "settings_put" -> putSetting(ctx, p["ns"] ?: "global", p["key"]?.trim() ?: "", p["value"] ?: "")
            "force_stop" -> forceStop(ctx, p["package"]?.trim() ?: "")
            "open_url" -> {
                val url = p["url"]?.trim() ?: ""
                if (!IntentText.validUrl(url)) Res(false, "not a link: ${url.take(40)}")
                else startUi(ctx, Intent(Intent.ACTION_VIEW, Uri.parse(url)), "am start -a android.intent.action.VIEW -d ${ShellText.quote(url)}", url.take(60))
            }
            "send_intent" -> sendIntent(ctx, p)
            "ringer_mode" -> ringer(ctx, p["mode"] ?: "vibrate")
            "screen_timeout" -> {
                val s = p["seconds"]?.trim()?.toIntOrNull()
                if (s == null || s < 5 || s > 86_400) Res(false, "bad timeout") else putSetting(ctx, "system", "screen_off_timeout", (s * 1000L).toString())
            }
            "dnd" -> dnd(ctx, p["mode"]?.trim() ?: "priority")
            "brightness" -> if (p["auto"] == "true") putSetting(ctx, "system", "screen_brightness_mode", "1")
                else putSetting(ctx, "system", "screen_brightness_mode", "0").let { m ->
                    if (!m.ok) m else putSetting(ctx, "system", "screen_brightness", ShellText.scale(p["level"]?.trim()?.toIntOrNull() ?: 50, 255, 1).toString())
                }
            else -> Res(false, "unknown action $type")
        }
    }

    private fun read(ctx: Context, ns: String, key: String): String? = try {
        when (ns) {
            "secure" -> Settings.Secure.getString(ctx.contentResolver, key)
            "system" -> Settings.System.getString(ctx.contentResolver, key)
            else -> Settings.Global.getString(ctx.contentResolver, key)
        }
    } catch (_: Exception) { null }

    /** Write a setting: API (WRITE_SECURE_SETTINGS, or WRITE_SETTINGS for public System keys) → `settings put` over self-ADB. */
    fun putSetting(ctx: Context, ns0: String, key: String, value: String): Res {
        val ns = if (ns0 in setOf("global", "secure", "system")) ns0 else return Res(false, "bad table $ns0")
        if (!IntentText.validSettingKey(key)) return Res(false, "bad setting key")
        if (read(ctx, ns, key) == value) return Res(true, "$key=$value (already)")
        val cr = ctx.contentResolver
        var err = ""
        val wrote = try {
            when (ns) {
                "secure" -> Settings.Secure.putString(cr, key, value)
                "system" -> Settings.System.putString(cr, key, value)
                else -> Settings.Global.putString(cr, key, value)
            }
        } catch (e: Exception) { err = e.message?.take(60) ?: e.javaClass.simpleName; false }
        if (wrote && read(ctx, ns, key) == value) return Res(true, "$key=$value")
        if (SelfAdb.isPaired(ctx)) {
            val r = AdbExec.shell(ctx, "settings put $ns ${ShellText.quote(key)} ${ShellText.quote(value)}")
            if (r.ok && read(ctx, ns, key) == value) return Res(true, "$key=$value (adb)")
            if (!r.ok) err = r.message
        }
        if (ns == "system" && !SelfAdb.hasWriteSecureSettings(ctx) && !Settings.System.canWrite(ctx)) {
            hint(ctx, 4901, "Allow Fastmoor to change system settings", "A macro needs “Modify system settings” to change $key. Tap to allow it.",
                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + ctx.packageName)))
            return Res(false, "needs Modify system settings (notification posted)")
        }
        return Res(false, if (err.isNotEmpty()) err else if (!SelfAdb.hasWriteSecureSettings(ctx)) "needs the WRITE_SECURE_SETTINGS grant (Setup)" else "value didn't stick")
    }

    private fun forceStop(ctx: Context, pkg: String): Res {
        if (!ShellText.validPackage(pkg)) return Res(false, "no app chosen")
        if (pkg == ctx.packageName) return Res(false, "won't force-stop Fastmoor itself")
        if (!SelfAdb.isPaired(ctx)) return Res(false, "ADB link down: pair Fastmoor in Setup first")
        val r = AdbExec.shell(ctx, "am force-stop ${ShellText.quote(pkg)}")
        if (!r.ok) return Res(false, r.message)
        return if (AdbExec.badOutput(r.output)) Res(false, r.output.trim().take(80)) else Res(true, pkg)
    }

    /**
     * Start an activity: directly while Fastmoor is on screen; otherwise over self-ADB (`am start …`, since Android 10+
     * blocks background activity starts); otherwise a "Tap to open" notification.
     */
    private fun startUi(ctx: Context, intent: Intent, adbCmd: String, label: String): Res {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (DeviceState.appInForeground()) {
            try { ctx.startActivity(intent); return Res(true, "opened") } catch (e: Exception) { return Res(false, "no app can open this: ${e.javaClass.simpleName}") }
        }
        if (SelfAdb.isPaired(ctx)) {
            val r = AdbExec.shell(ctx, adbCmd)
            if (r.ok && r.output.contains("Starting") && !r.output.contains("Error")) return Res(true, "opened via adb")
        }
        val posted = hint(ctx, 4100 + Math.floorMod(label.hashCode(), 800), "Tap to open", "A macro wanted to open $label, but Android blocks background apps from opening screens.", intent)
        return Res(false, if (posted) "background start blocked; posted Tap to open" else "background start blocked and notifications are off")
    }

    private fun sendIntent(ctx: Context, p: Map<String, String>): Res {
        val action = p["action"]?.trim().orEmpty(); val data = p["data"]?.trim().orEmpty()
        val pkg = p["package"]?.trim().orEmpty(); val cls = p["class"]?.trim().orEmpty()
        if (action.isEmpty() && data.isEmpty() && (pkg.isEmpty() || cls.isEmpty())) return Res(false, "needs an action, data or package+class")
        if (pkg.isNotEmpty() && !ShellText.validPackage(pkg)) return Res(false, "bad package")
        val extras = IntentText.parseExtras(p["extras"])
        val i = Intent()
        if (action.isNotEmpty()) i.action = action
        if (data.isNotEmpty()) i.data = Uri.parse(data)
        if (pkg.isNotEmpty() && cls.isNotEmpty()) i.setClassName(pkg, if (cls.startsWith(".")) pkg + cls else cls) else if (pkg.isNotEmpty()) i.setPackage(pkg)
        for (e in extras) when (e.type) {
            "int" -> i.putExtra(e.key, e.value.toInt()); "long" -> i.putExtra(e.key, e.value.toLong())
            "bool" -> i.putExtra(e.key, e.value == "true"); "float" -> i.putExtra(e.key, e.value.toFloat())
            else -> i.putExtra(e.key, e.value)
        }
        val args = IntentText.amArgs(action, data, pkg, cls, extras)
        return when (p["target"] ?: "broadcast") {
            "activity" -> startUi(ctx, i, "am start $args", action.ifEmpty { data.ifEmpty { "$pkg/$cls" } }.take(60))
            "service" -> try {
                if (ctx.startService(i) != null) Res(true, "service started") else Res(false, "no such service")
            } catch (e: Exception) {
                if (!SelfAdb.isPaired(ctx)) Res(false, "Android blocked it (${e.javaClass.simpleName}); pair Fastmoor to start it over ADB")
                else AdbExec.shell(ctx, "am startservice $args").let { r ->
                    if (r.ok && !AdbExec.badOutput(r.output)) Res(true, "started via adb") else Res(false, r.output.trim().take(80).ifEmpty { r.message })
                }
            }
            else -> try { ctx.sendBroadcast(i); Res(true, "broadcast sent") } catch (e: Exception) { Res(false, e.message?.take(80) ?: "broadcast failed") }
        }
    }

    /** Notification-policy access, self-granted over ADB (`cmd notification allow_dnd`) when paired. */
    private fun policyAccess(ctx: Context): Boolean {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return false
        if (nm.isNotificationPolicyAccessGranted) return true
        if (SelfAdb.isPaired(ctx)) {
            AdbExec.shell(ctx, "cmd notification allow_dnd ${ctx.packageName}")
            if (nm.isNotificationPolicyAccessGranted) { EventLog.add(ctx, "DND_ACCESS_SELF_GRANTED"); return true }
        }
        return false
    }

    private fun askPolicy(ctx: Context) = hint(ctx, 4902, "Allow Do Not Disturb access", "A macro needs Do Not Disturb access. Tap and switch Fastmoor on.",
        Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))

    private fun dnd(ctx: Context, mode: String): Res {
        val f = DND[mode] ?: return Res(false, "bad mode $mode")
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return Res(false, "no notification service")
        if (policyAccess(ctx)) {
            nm.setInterruptionFilter(f)
            return Res(true, mode)
        }
        askPolicy(ctx)
        return Res(false, "needs Do Not Disturb access (notification posted)")
    }

    private fun ringer(ctx: Context, mode: String): Res {
        val m = RINGER[mode] ?: return Res(false, "bad mode $mode")
        val am = ctx.getSystemService(AudioManager::class.java) ?: return Res(false, "no audio service")
        if (am.ringerMode == m) return Res(true, "$mode (already)")
        fun attempt(): Boolean = try { am.ringerMode = m; Thread.sleep(300); am.ringerMode == m } catch (_: SecurityException) { false }
        if (attempt()) return Res(true, mode)
        if (policyAccess(ctx) && attempt()) return Res(true, mode)
        askPolicy(ctx)
        return Res(false, "blocked by Do Not Disturb rules (needs Do Not Disturb access)")
    }

    private fun hint(ctx: Context, id: Int, title: String, text: String, intent: Intent): Boolean {
        val pi = PendingIntent.getActivity(ctx, id, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Actions.post(ctx, id, title, text, pi)
    }
}
