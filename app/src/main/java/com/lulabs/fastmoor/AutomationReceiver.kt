package com.lulabs.fastmoor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.lulabs.fastmoor.adb.SelfAdb
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.core.Prefs
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.keeper.Keeper

/**
 * Automation / agent / CI entry point (docs/AUTOMATION.md). Protected by INSTALL_PACKAGES (not pm-grantable), so only adb shell,
 * root or privileged callers can send. Example:
 *   adb shell am broadcast -a com.lulabs.fastmoor.action.PAIR --es code 123456 -n com.lulabs.fastmoor/.AutomationReceiver
 */
class AutomationReceiver : BroadcastReceiver() {
    companion object {
        const val P = "com.lulabs.fastmoor.action."
        const val DEFAULT_AUTH_TIMEOUT_MS = 604800000L // AOSP Settings.Global.DEFAULT_ADB_ALLOWED_CONNECTION_TIME (7 days)

        fun statusLine(ctx: Context): Array<Pair<String, Any?>> {
            val cr = ctx.contentResolver
            return arrayOf(
                "keeper" to Engine.keeperEnabled(ctx),
                "perm" to SelfAdb.hasWriteSecureSettings(ctx),
                "wifi" to Keeper.wifiState(ctx).onWifi,
                "adbwifi" to Settings.Global.getInt(cr, "adb_wifi_enabled", 0),
                "usb" to Settings.Global.getInt(cr, "adb_enabled", 0),
                "ip" to (SelfAdb.wifiIpv4(ctx) ?: "-"),
                "tls" to (SelfAdb.currentTlsPort(ctx, 4000) ?: "-"),
                "fixed" to Prefs.get(ctx).getBoolean(Prefs.FIXED_PORT, false),
                "p5555" to SelfAdb.probeFixedPort(ctx),
                "paired" to SelfAdb.isPaired(ctx),
                "authtimeout" to (Settings.Global.getString(cr, "adb_allowed_connection_time") ?: "default"),
                "sdk" to android.os.Build.VERSION.SDK_INT,
            )
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        val action = intent.action ?: return
        Engine.init(ctx)
        val pending = goAsync()
        when (action) {
            P + "RUN" -> Bg.receiver(pending, Bg.io) {
                val name = intent.getStringExtra("name") ?: ""
                val ok = Engine.runByName(ctx, name)
                EventLog.add(ctx, "AGENT_RUN", "name" to name, "matched" to ok)
            }
            P + "KEEPER_ON", P + "KEEPER_OFF" -> Bg.receiver(pending, Bg.io) {
                val on = action.endsWith("ON")
                Engine.setKeeperEnabled(ctx, on)
                EventLog.add(ctx, if (on) "KEEPER_ON" else "KEEPER_OFF", "via" to "broadcast")
                if (on) Engine.fire(ctx, "adb_wifi_off", mapOf("source" to "keeper_on"))
            }
            P + "ENSURE" -> Bg.receiver(pending) { Keeper.ensure(ctx, "broadcast", intent.getBooleanExtra("force", false)) }
            P + "FIXED_PORT_ON" -> Bg.receiver(pending) {
                Prefs.get(ctx).edit().putBoolean(Prefs.FIXED_PORT, true).apply()
                EventLog.add(ctx, "FIXED_PORT_SETTING", "on" to true)
                SelfAdb.openFixedPort(ctx)
            }
            P + "FIXED_PORT_OFF" -> Bg.receiver(pending) {
                Prefs.get(ctx).edit().putBoolean(Prefs.FIXED_PORT, false).apply()
                EventLog.add(ctx, "FIXED_PORT_SETTING", "on" to false)
            }
            P + "PAIR" -> Bg.receiver(pending) {
                val code = intent.getStringExtra("code") ?: ""
                val port = intent.getIntExtra("port", 0).takeIf { it > 0 }
                val r = SelfAdb.pair(ctx, code, port)
                if (r.ok && !SelfAdb.hasWriteSecureSettings(ctx)) SelfAdb.grantSelf(ctx)
            }
            P + "GRANT_SELF" -> Bg.receiver(pending) { SelfAdb.grantSelf(ctx) }
            P + "STATUS" -> Bg.receiver(pending) { EventLog.add(ctx, "STATUS", *statusLine(ctx)) }
            P + "AUTH_TIMEOUT" -> Bg.receiver(pending) {
                val disable = intent.getBooleanExtra("disable", true)
                val ok = setAuthTimeoutDisabled(ctx, disable)
                EventLog.add(ctx, "AUTH_TIMEOUT", "disable" to disable, "ok" to ok,
                    "value" to Settings.Global.getString(ctx.contentResolver, "adb_allowed_connection_time"))
            }
            P + "RESET_NET_BACKOFF" -> Bg.receiver(pending) { Keeper.resetBackoff(ctx) }
            P + "SHELL_TEST" -> Bg.receiver(pending) {
                val r = SelfAdb.shell(ctx, intent.getStringExtra("cmd") ?: "id")
                EventLog.add(ctx, if (r.ok) "SHELL_OK" else "SHELL_FAIL", "out" to (if (r.ok) r.output.trim() else r.message).replace('\n', ';').take(150))
            }
            P + "IMPORT_MACRO" -> Bg.receiver(pending, Bg.io) {
                // --es b64 <base64 of one macro JSON object (MacroCodec.macroToMap format)>; replaces by id.
                val ok = try {
                    val json = String(android.util.Base64.decode(intent.getStringExtra("b64") ?: "", android.util.Base64.DEFAULT), Charsets.UTF_8)
                    val m0 = com.lulabs.fastmoor.engine.MacroCodec.macroFromMap(com.lulabs.fastmoor.util.Json.parse(json) as Map<*, *>)
                    val m = if (m0.id.isBlank()) m0.copy(id = Engine.newId()) else m0
                    Engine.save(ctx, m)
                    EventLog.add(ctx, "MACRO_IMPORTED", "id" to m.id, "name" to m.name, "enabled" to m.enabled)
                    true
                } catch (e: Exception) { EventLog.add(ctx, "MACRO_IMPORT_FAIL", "err" to (e.message ?: e.javaClass.simpleName)); false }
                if (!ok) Unit
            }
            P + "DELETE_MACRO" -> Bg.receiver(pending, Bg.io) {
                val id = intent.getStringExtra("id") ?: ""
                Engine.delete(ctx, id)
                EventLog.add(ctx, "MACRO_DELETED", "id" to id)
            }
            // Phase 2 (triggers lane): webhook server switch for CI (`--ei port N` optional).
            P + "WEBHOOK_ON", P + "WEBHOOK_OFF" -> Bg.receiver(pending, Bg.io) {
                val port = intent.getIntExtra("port", 0)
                if (port > 0) com.lulabs.fastmoor.engine.Webhook.setPort(ctx, port)
                com.lulabs.fastmoor.engine.Webhook.setEnabled(ctx, action.endsWith("ON"))
            }
            else -> pending.finish()
        }
    }
}

/**
 * Developer options › "Disable adb authorization timeout" — verified against AOSP Settings
 * (AdbAuthorizationTimeoutPreferenceController): ON writes Settings.Global.ADB_ALLOWED_CONNECTION_TIME = 0,
 * OFF writes the default 604800000 ms (7 days).
 */
fun setAuthTimeoutDisabled(ctx: Context, disable: Boolean): Boolean = try {
    Settings.Global.putLong(ctx.contentResolver, "adb_allowed_connection_time",
        if (disable) 0L else AutomationReceiver.DEFAULT_AUTH_TIMEOUT_MS)
} catch (_: SecurityException) { false }

fun authTimeoutDisabled(ctx: Context): Boolean =
    Settings.Global.getLong(ctx.contentResolver, "adb_allowed_connection_time", AutomationReceiver.DEFAULT_AUTH_TIMEOUT_MS) == 0L
