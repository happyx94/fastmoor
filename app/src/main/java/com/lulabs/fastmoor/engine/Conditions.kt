package com.lulabs.fastmoor.engine

import android.content.Context
import com.lulabs.fastmoor.adb.SelfAdb
import com.lulabs.fastmoor.core.EventLog

/** Constraint evaluation (Registry constraint ids). Blocking calls (adb_ready) are fine: this runs on the runner pool. */
internal object Conditions {
    fun withDefaults(kind: Kind, type: String, params: Map<String, String>): Map<String, String> =
        (Registry.find(kind, type)?.let { Registry.defaults(it) } ?: emptyMap()) + params

    fun all(ctx: Context, conds: List<Cond>, mode: String, lookup: (String) -> String?): Boolean =
        CondLogic.eval(conds, mode) { check(ctx, it, lookup) }

    fun check(ctx: Context, c: Cond, lookup: (String) -> String?): Boolean {
        val r = try { eval(ctx, c, lookup) } catch (e: Exception) {
            EventLog.add(ctx, "COND_ERROR", "type" to c.type, "err" to (e.message ?: e.javaClass.simpleName)); false
        }
        return if (c.negate) !r else r
    }

    private fun eval(ctx: Context, c: Cond, lookup: (String) -> String?): Boolean {
        val p = Vars.substituteAll(withDefaults(Kind.CONSTRAINT, c.type, c.params), lookup)
        val now = System.currentTimeMillis()
        val zone = java.time.ZoneId.systemDefault()
        return when (c.type) {
            "wifi_connected" -> {
                if (DeviceState.net(ctx).wifiId == null) return false
                val want = TriggerMatch.normSsid(p["ssid"]) ?: return true
                val have = DeviceState.ssid(ctx)
                if (have == null) { DeviceState.warnSsidOnce(ctx, "constraint"); false } else have.equals(want, ignoreCase = true)
            }
            "charging" -> DeviceState.pluggedIn(ctx)
            "battery_level" -> {
                val lvl = DeviceState.batteryLevel(ctx)
                val want = p["level"]?.trim()?.toIntOrNull() ?: 50
                lvl >= 0 && (if (p["op"] == "gt") lvl > want else lvl < want)
            }
            "time_between" -> {
                val f = TimeLogic.parseHm(p["from"]) ?: return false
                val t = TimeLogic.parseHm(p["to"]) ?: return false
                TimeLogic.inWindow(TimeLogic.minuteOfDay(now, zone), f, t)
            }
            "days_of_week" -> TimeLogic.dayMatches(p["days"] ?: "12345", TimeLogic.isoDay(now, zone))
            "screen_on" -> DeviceState.screenOn(ctx)
            "variable" -> {
                val name = p["name"]?.trim() ?: return false
                Compare.compare(lookup(name), p["op"] ?: "eq", p["value"])
            }
            "setting_value" -> {
                val key = p["key"]?.trim()?.takeIf { it.isNotEmpty() } ?: return false
                Compare.compare(DeviceState.setting(ctx, p["ns"], key), p["op"] ?: "eq", p["value"])
            }
            "adb_ready" -> try { AdbExec.call(45_000L) { SelfAdb.linkReady(ctx) } } catch (_: Exception) { false }
            else -> false
        }
    }
}
