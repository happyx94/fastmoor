package com.lulabs.fastmoor.engine

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import com.lulabs.fastmoor.AlarmReceiver
import com.lulabs.fastmoor.NetReceiver
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.core.de
import java.time.ZoneId

/** Engine-private persisted state (device-protected prefs "engine"). */
internal object EnginePrefs {
    fun get(ctx: Context): SharedPreferences = ctx.applicationContext.de().getSharedPreferences("engine", Context.MODE_PRIVATE)
}

/**
 * Network trigger detection shared by the service's in-process NetworkCallback and the PendingIntent → NetReceiver path.
 * Both compare against the same persisted snapshot under one lock, so a change is reported once (the Runner's 1.5 s
 * debounce covers the rest).
 */
internal object NetWatch {
    const val ACTION = "com.lulabs.fastmoor.action.NET"
    @Volatile private var piArmed = false

    /** Returns the events to fire for a change since the last snapshot. The first snapshot ever is a silent baseline. */
    @Synchronized fun check(ctx: Context, source: String): List<Pair<String, Map<String, String>>> {
        val n = DeviceState.net(ctx)
        val sp = EnginePrefs.get(ctx)
        val lastSig = sp.getString("net_sig", null)
        val lastWifi = sp.getString("net_wifi", "")!!.ifEmpty { null }
        val lastSsid = sp.getString("net_ssid", "")!!.ifEmpty { null }
        val ssid = if (n.wifiId != null) DeviceState.ssid(ctx) else null
        val sig = n.signature()
        val out = ArrayList<Pair<String, Map<String, String>>>()
        if (lastSig != null) {
            if (n.wifiId != lastWifi) {
                if (lastWifi != null) out.add("wifi_disconnected" to data(lastSsid, source))
                if (n.wifiId != null) out.add("wifi_connected" to data(ssid, source))
            }
            if (sig != lastSig) out.add("network_changed" to mapOf("transport" to n.transport, "vpn" to n.vpn.toString(), "source" to source))
        }
        val keepSsid = ssid ?: if (n.wifiId != null && n.wifiId == lastWifi) lastSsid else null
        if (lastSig != sig || n.wifiId != lastWifi || keepSsid != lastSsid) {
            sp.edit().putString("net_sig", sig).putString("net_wifi", n.wifiId ?: "").putString("net_ssid", keepSsid ?: "").commit()
        }
        return out
    }

    private fun data(ssid: String?, source: String): Map<String, String> =
        if (ssid != null) mapOf("ssid" to ssid, "source" to source) else mapOf("source" to source)

    /** Forget the snapshot (after a reboot network ids change; the first post-boot check becomes the baseline). */
    @Synchronized fun resetBaseline(ctx: Context) { EnginePrefs.get(ctx).edit().remove("net_sig").remove("net_wifi").apply() }

    /** Check and dispatch; returns the submitted runs (callers that must stay alive can await them). */
    fun checkAndDispatch(ctx: Context, source: String): List<java.util.concurrent.Future<*>> =
        check(ctx, source).flatMap { (type, d) -> Runner.dispatch(ctx, type, d) }

    private fun pendingIntent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(ctx, 1,
        Intent(ctx, NetReceiver::class.java).setAction(ACTION), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)

    /** registerNetworkCallback(request, PendingIntent→NetReceiver): survives process death, so changes wake us up. */
    fun armPendingIntent(ctx: Context, on: Boolean) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return
        try {
            if (on && !piArmed) {
                cm.registerNetworkCallback(NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), pendingIntent(ctx))
                piArmed = true
            } else if (!on && piArmed) {
                cm.unregisterNetworkCallback(pendingIntent(ctx))
                piArmed = false
            } else if (!on) {
                try { cm.unregisterNetworkCallback(pendingIntent(ctx)) } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            EventLog.add(ctx, "NET_PI_FAIL", "on" to on, "ex" to (e.message ?: e.javaClass.simpleName))
        }
    }
}

/** time_of_day / interval triggers: one AlarmManager alarm per (macro, trigger index) → AlarmReceiver. */
internal object Alarms {
    const val ACTION = "com.lulabs.fastmoor.action.ALARM"
    const val EXTRA_MACRO = "macro_id"
    const val EXTRA_IDX = "idx"
    const val EXTRA_TYPE = "type"
    const val EXTRA_DUE = "due"
    /** A due alarm not yet delivered when sync() runs is kept (fires at once) if it is at most this late (CI app bug 3). */
    private const val DUE_GRACE_MS = 10 * 60_000L
    private val TYPES = setOf("time_of_day", "interval")
    /** key → (time, signature) this process last handed to AlarmManager (APP BUG 5). Guarded by this object's lock. */
    private val armed = HashMap<String, Pair<Long, String>>()

    private class Spec(val macroId: String, val idx: Int, val t: Trig) {
        val key get() = "$macroId#$idx"
        val sig get() = t.type + "|" + t.params.entries.sortedBy { it.key }.joinToString(",") { it.key + "=" + it.value }
    }

    private fun intent(ctx: Context, macroId: String, idx: Int, type: String, due: Long) = Intent(ctx, AlarmReceiver::class.java).setAction(ACTION)
        .setData(Uri.parse("fastmoor://alarm/${Uri.encode(macroId)}/$idx")).putExtra(EXTRA_MACRO, macroId).putExtra(EXTRA_IDX, idx).putExtra(EXTRA_TYPE, type)
        .putExtra(EXTRA_DUE, due)

    // Extras aren't part of PendingIntent identity, so [due] doesn't matter for cancel().
    private fun pi(ctx: Context, macroId: String, idx: Int, type: String, due: Long = 0L): PendingIntent =
        PendingIntent.getBroadcast(ctx, 0, intent(ctx, macroId, idx, type, due), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun canExact(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 31 || ctx.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true

    /** Arm exactly the alarms the enabled macros need; cancel the rest. */
    @Synchronized fun sync(ctx: Context, enabled: List<Macro>) {
        val sp = EnginePrefs.get(ctx)
        val wanted = LinkedHashMap<String, Spec>()
        for (m in enabled) m.triggers.forEachIndexed { i, t -> if (t.type in TYPES) Spec(m.id, i, t).let { wanted[it.key] = it } }
        val old = sp.getStringSet("alarm_keys", emptySet()) ?: emptySet()
        for (k in old - wanted.keys) cancelKey(ctx, k)
        for (s in wanted.values) schedule(ctx, s, fired = false)
        sp.edit().putStringSet("alarm_keys", HashSet(wanted.keys)).apply()
    }

    /** Called by AlarmReceiver before running: re-arm the next occurrence. Returns false if the trigger no longer exists. */
    @Synchronized fun onFired(ctx: Context, macroId: String, idx: Int, due: Long = 0L): Boolean {
        val m = Store.get(macroId)
        val t = m?.triggers?.getOrNull(idx)
        if (m == null || !m.enabled || t == null || t.type !in TYPES) { cancelKey(ctx, "$macroId#$idx"); return false }
        val sp = EnginePrefs.get(ctx)
        val key = "$macroId#$idx"
        // A kept due alarm (see schedule) can be delivered twice when the original was already in flight: run it once.
        if (due > 0L && sp.getLong("alarm_done_$key", 0L) == due) { EventLog.add(ctx, "ALARM_DUP", "macro" to macroId, "idx" to idx); return false }
        if (due > 0L) sp.edit().putLong("alarm_done_$key", due).apply()
        schedule(ctx, Spec(macroId, idx, t), fired = true)
        return true
    }

    private fun schedule(ctx: Context, s: Spec, fired: Boolean) {
        val sp = EnginePrefs.get(ctx)
        val now = System.currentTimeMillis()
        val storedSig = sp.getString("alarm_sig_${s.key}", null)
        val storedNext = sp.getLong("alarm_next_${s.key}", 0L)
        val p = Conditions.withDefaults(Kind.TRIGGER, s.t.type, s.t.params)
        // Due but not yet delivered (a save/import ran sync() in the delivery gap): keep it — set() with a past time fires
        // at once — instead of moving it a period / a day ahead (CI app bug 3).
        val dueUndelivered = !fired && storedSig == s.sig && storedNext in 1..now && now - storedNext <= DUE_GRACE_MS &&
            sp.getLong("alarm_done_${s.key}", 0L) != storedNext
        val next: Long? = if (dueUndelivered) storedNext else if (s.t.type == "interval") {
            val period = (p["minutes"]?.trim()?.toIntOrNull() ?: 15).coerceIn(1, 1440) * 60_000L
            if (!fired && storedSig == s.sig && storedNext > now && storedNext - now <= period) storedNext else now + period
        } else {
            val mod = TimeLogic.parseHm(p["time"])
            // After a fire, base on the occurrence that just fired only if the alarm came a little early; otherwise "now"
            // (sync may already have stored the next occurrence, and basing on that would skip a day).
            val base = if (fired && storedNext > now && storedNext - now < 60_000L) storedNext else now
            if (mod == null) null else TimeLogic.nextOccurrence(base, ZoneId.systemDefault(), mod, p["days"])
        }
        val pi = pi(ctx, s.macroId, s.idx, s.t.type, next ?: 0L)
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        if (next == null) { am.cancel(pi); armed.remove(s.key); sp.edit().remove("alarm_next_${s.key}").remove("alarm_sig_${s.key}").apply(); return }
        val exact = canExact(ctx)
        val armSig = s.sig + "|exact=" + exact
        val prev = armed[s.key]
        val arm = AlarmArm.needed(fired, prev?.first, prev?.second, next, armSig)
        if (dueUndelivered) EventLog.add(ctx, "ALARM_KEPT_DUE", "macro" to s.macroId, "idx" to s.idx, "late_ms" to (now - storedNext), "rearm" to arm)
        if (arm) {
            try {
                if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi)
                else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi)
            } catch (e: SecurityException) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi)
            }
            armed[s.key] = next to armSig
        }
        if (storedNext != next || storedSig != s.sig) sp.edit().putLong("alarm_next_${s.key}", next).putString("alarm_sig_${s.key}", s.sig).apply()
    }

    private fun cancelKey(ctx: Context, key: String) {
        val i = key.lastIndexOf('#')
        if (i <= 0) return
        val mid = key.substring(0, i); val idx = key.substring(i + 1).toIntOrNull() ?: return
        // The type extra isn't part of PendingIntent identity (action + data + component are), so any type cancels it.
        ctx.getSystemService(AlarmManager::class.java)?.cancel(pi(ctx, mid, idx, "interval"))
        armed.remove(key)
        EnginePrefs.get(ctx).edit().remove("alarm_next_$key").remove("alarm_sig_$key").remove("alarm_done_$key").apply()
    }

    /** Next scheduled time for a macro's trigger (for UI/status), or 0. */
    fun nextFor(ctx: Context, macroId: String, idx: Int): Long = EnginePrefs.get(ctx).getLong("alarm_next_$macroId#$idx", 0L)
}
