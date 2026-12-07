package com.lulabs.fastmoor.engine

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import com.lulabs.fastmoor.GeoReceiver
import com.lulabs.fastmoor.NfcActivity
import com.lulabs.fastmoor.NotifListener
import com.lulabs.fastmoor.PhoneStateReceiver
import com.lulabs.fastmoor.SmsReceiver
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.core.Prefs

/**
 * Phase-2 TRIGGERS-lane arming, called from [TriggerHub.refresh] (idempotent, cheap): manifest components on only while an
 * enabled macro needs them (SMS / phone-state receivers, NFC activity), notification-listener rebind/unbind, and geofence
 * proximity alerts. Service-hosted listeners (Bluetooth, headphones, app usage, webhook) live in P2Listeners.
 */
object P2Hub {
    fun refresh(app: Context, enabled: List<Macro>, types: Set<String>) {
        component(app, ComponentName(app, SmsReceiver::class.java), "sms_received" in types)
        if (component(app, ComponentName(app, PhoneStateReceiver::class.java), "call_incoming" in types || "call_ended" in types))
            PhoneStateReceiver.reset(app)
        component(app, ComponentName(app, NfcActivity::class.java), "nfc_tag" in types)
        try { NotifListener.sync(app, "notification_received" in types) } catch (_: Exception) {}
        try { Geofences.sync(app, enabled) } catch (e: Exception) { android.util.Log.e("FastmoorEngine", "geofence sync failed", e) }
    }

    /** Does a triggers-lane type need the foreground service? (webhook only while its switch is on). */
    fun needsService(app: Context, types: Set<String>): Boolean =
        types.any { it in Coverage.P2_SERVICE_TRIGGERS && (it != "webhook" || Webhook.enabled(app)) }

    /** True when the component was just switched ON. */
    private fun component(ctx: Context, cn: ComponentName, on: Boolean): Boolean {
        val pm = ctx.packageManager
        val want = if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        return try {
            if (pm.getComponentEnabledSetting(cn) == want) return false
            pm.setComponentEnabledSetting(cn, want, PackageManager.DONT_KILL_APP)
            EventLog.add(ctx, "P2_COMPONENT", "name" to cn.shortClassName.removePrefix("."), "on" to on)
            on
        } catch (_: Exception) { false }
    }
}

/**
 * Framework proximity alerts (LocationManager.addProximityAlert, no Play Services) for enabled geofence triggers. One
 * PendingIntent per (macro, trigger slot, fence); its data URI carries the fence so a moved fence is a new alert. An alert
 * whose PendingIntent no longer exists (reboot, force-stop) is re-added. Needs ACCESS_FINE_LOCATION (else nothing is armed)
 * and ACCESS_BACKGROUND_LOCATION to fire while Fastmoor is in the background.
 */
object Geofences {
    private const val K_ARMED = "p2_geo_armed"        // StringSet of "<macroId>/<slot>/<fenceKey>"
    private const val K_ARMED_AT = "p2_geo_armed_at_" // + id → ms of the (re)arm
    private const val K_STATE = "p2_geo_state_"       // + id → GeoState.encode (inside/outside/unknown, first report, last fired)
    const val ACTION = "com.lulabs.fastmoor.GEOFENCE"
    @Volatile private var noPermLogged = false
    @Volatile private var locOffLogged = false

    fun sync(app: Context, enabled: List<Macro>) {
        val desired = LinkedHashMap<String, GeoText.Fence>()
        for (m in enabled) m.triggers.forEachIndexed { i, t ->
            if (t.type != "geofence") return@forEachIndexed
            val f = GeoText.fence(t.params) ?: return@forEachIndexed
            desired["${m.id}/$i/${GeoText.key(t.params)}"] = f
        }
        val prefs = Prefs.get(app)
        val armed = prefs.getStringSet(K_ARMED, emptySet())!!.toMutableSet()
        if (desired.isEmpty() && armed.isEmpty()) return
        val lm = app.getSystemService(LocationManager::class.java) ?: return
        val ed = prefs.edit()
        for (id in armed.toList()) {
            val live = pi(app, id, PendingIntent.FLAG_NO_CREATE)
            if (id !in desired || live == null) {
                live?.let { try { lm.removeProximityAlert(it) } catch (_: Exception) {}; it.cancel() }
                armed.remove(id); ed.remove(K_ARMED_AT + id)
                if (id !in desired) ed.remove(K_STATE + id)
                if (id !in desired) EventLog.add(app, "GEOFENCE_DISARM", "macro" to id.substringBefore('/'))
            }
        }
        val locOn = try { lm.isLocationEnabled } catch (_: Exception) { true }
        if (desired.isNotEmpty() && !locOn) {
            if (!locOffLogged) { locOffLogged = true; EventLog.add(app, "GEOFENCE_LOCATION_OFF", "fences" to desired.size) }
        } else locOffLogged = false
        if (desired.keys.any { it !in armed } && !NeedAccess.fineLocation(app)) {
            if (!noPermLogged) { noPermLogged = true; EventLog.add(app, "GEOFENCE_NO_PERMISSION", "fences" to desired.size) }
        } else for ((id, f) in desired) {
            noPermLogged = false
            if (id in armed) continue
            val p = pi(app, id, 0) ?: continue
            try {
                // Decide the initial state BEFORE arming, so the first (initial) report is judged against it.
                val prev = GeoState.decode(prefs.getString(K_STATE + id, null))?.state
                val fix = freshFix(lm)
                val init = GeoState.initial(fix?.let { GeoState.distanceM(it.latitude, it.longitude, f.lat, f.lon) },
                    fix?.let { if (it.hasAccuracy()) it.accuracy.toDouble() else 50.0 } ?: 0.0, f.radius, prev)
                ed.putString(K_STATE + id, GeoState.encode(GeoState.S(init, true, null, 0L)))
                lm.addProximityAlert(f.lat, f.lon, f.radius.toFloat(), -1L, p)
                armed.add(id); ed.putLong(K_ARMED_AT + id, System.currentTimeMillis())
                EventLog.add(app, "GEOFENCE_ARM", "macro" to id.substringBefore('/'), "radius" to f.radius, "event" to f.event,
                    "initial" to init, "basis" to (if (fix != null) "fix" else if (prev != null) "previous" else "none"),
                    "background" to NeedAccess.backgroundLocation(app), "location_on" to locOn)
                if (init == GeoState.UNKNOWN) refineInitial(app, lm, id, f)
            } catch (e: Exception) {
                EventLog.add(app, "GEOFENCE_ARM_FAIL", "macro" to id.substringBefore('/'), "ex" to e.javaClass.simpleName)
            }
        }
        ed.putStringSet(K_ARMED, armed).apply()
    }

    fun armedAt(ctx: Context, id: String): Long = Prefs.get(ctx).getLong(K_ARMED_AT + id, 0L)

    /** Judge one proximity report against the stored state; persists the new state. */
    @Synchronized fun onReport(ctx: Context, id: String, entering: Boolean): GeoState.D {
        val prefs = Prefs.get(ctx)
        val cur = GeoState.decode(prefs.getString(K_STATE + id, null)) ?: GeoState.S(GeoState.UNKNOWN, true, null, 0L)
        val d = GeoState.decide(cur, entering, System.currentTimeMillis())
        prefs.edit().putString(K_STATE + id, GeoState.encode(d.next)).apply()
        return d
    }

    /** Most recent last-known fix from any enabled provider, if ≤10 min old. */
    private fun freshFix(lm: LocationManager): android.location.Location? = try {
        lm.getProviders(true).mapNotNull { pr -> try { lm.getLastKnownLocation(pr) } catch (_: SecurityException) { null } }
            .filter { System.currentTimeMillis() - it.time in 0..GeoState.LAST_KNOWN_MAX_AGE_MS }
            .maxByOrNull { it.time }
    } catch (_: Exception) { null }

    /** No usable fix at arm time: ask for one now (API 30+) and set the initial state if no report has arrived yet. */
    private fun refineInitial(app: Context, lm: LocationManager, id: String, f: GeoText.Fence) {
        val provider = listOf("fused", LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .firstOrNull { pr -> try { lm.isProviderEnabled(pr) } catch (_: Exception) { false } } ?: return
        try {
            lm.getCurrentLocation(provider, null, com.lulabs.fastmoor.core.Bg.io) { loc ->
                if (loc == null) return@getCurrentLocation
                synchronized(this) {
                    val prefs = Prefs.get(app)
                    val cur = GeoState.decode(prefs.getString(K_STATE + id, null)) ?: return@synchronized
                    if (cur.state != GeoState.UNKNOWN || !cur.first) return@synchronized
                    val acc = if (loc.hasAccuracy()) loc.accuracy.toDouble() else 50.0
                    val init = GeoState.initial(GeoState.distanceM(loc.latitude, loc.longitude, f.lat, f.lon), acc, f.radius, null)
                    prefs.edit().putString(K_STATE + id, GeoState.encode(cur.copy(state = init))).apply()
                    EventLog.add(app, "GEOFENCE_INITIAL", "macro" to id.substringBefore('/'), "state" to init, "reason" to "current_fix")
                }
            }
        } catch (_: Exception) {}
    }

    private fun pi(app: Context, id: String, flag: Int): PendingIntent? {
        val i = Intent(app, GeoReceiver::class.java).setAction(ACTION).setData(Uri.parse("fastmoor-geo://fence/" + Uri.encode(id)))
        // MUTABLE: LocationManager adds KEY_PROXIMITY_ENTERING. Explicit component, so allowed on targetSdk 34.
        return PendingIntent.getBroadcast(app, 0, i, flag or PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** "<macroId>/<slot>/<fenceKey>" from a GeoReceiver intent's data URI. */
    fun idOf(i: Intent): String? = i.data?.lastPathSegment
}
