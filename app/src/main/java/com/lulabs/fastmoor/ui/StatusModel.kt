package com.lulabs.fastmoor.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.lulabs.fastmoor.PairingService
import com.lulabs.fastmoor.adb.SelfAdb
import com.lulabs.fastmoor.authTimeoutDisabled
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.core.Prefs
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.keeper.Keeper

/**
 * Snapshot of everything the UI shows about the phone. Quick fields are read on Bg.io; slow fields (TLS port via
 * NSD, fixed-port probe that opens an ADB connection) on Bg.adb so they never overlap other self-ADB work.
 * Listeners run on the main thread.
 */
object StatusModel {
    data class Snap(
        val keeper: Boolean = false,
        val perm: Boolean = false,
        val paired: Boolean = false,
        val adbWifi: Boolean = false,
        val usbDebug: Boolean = false,
        val onWifi: Boolean = false,
        val ip: String? = null,
        val tailscale: String? = null,
        val authOff: Boolean = false,
        val authValue: String? = null,
        val fixedPref: Boolean = false,
        val keepUsb: Boolean = true,
        val pairingSupported: Boolean = false,
        val root: Boolean = false,
        val pairingRunning: Boolean = false,
        val quickAt: Long = 0L,
        // slow
        val tlsPort: Int? = null,
        val probe: String? = null,
        val slowAt: Long = 0L,
        val slowBusy: Boolean = false,
    ) {
        val fixedOpen: Boolean get() = probe == "open" || probe == "adb" || probe == "auth"
    }

    @Volatile var snap: Snap? = null
        private set

    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<() -> Unit>()
    private var quickBusy = false
    private var quickAgain = false
    private var slowBusy = false
    private var slowAgain = false
    private val debounced = Runnable { pendingCtx?.let { refresh(it, pendingSlow) }; pendingSlow = false }
    private var pendingCtx: Context? = null
    private var pendingSlow = false

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }

    private fun publish(s: Snap) {
        snap = s
        listeners.toList().forEach { try { it() } catch (_: Exception) {} }
    }

    /** Coalesce bursts (event log storms, settings observers). Main thread only. */
    fun refreshSoon(ctx: Context, slow: Boolean, delayMs: Long = 600) {
        pendingCtx = ctx.applicationContext
        pendingSlow = pendingSlow || slow
        main.removeCallbacks(debounced)
        main.postDelayed(debounced, delayMs)
    }

    /** Main thread only. */
    fun refresh(ctx: Context, slow: Boolean = true) {
        val c = ctx.applicationContext
        if (quickBusy) quickAgain = true else runQuick(c)
        if (slow) { if (slowBusy) slowAgain = true else runSlow(c) }
    }

    private fun runQuick(c: Context) {
        quickBusy = true
        Bg.io.execute {
            val cr = c.contentResolver
            val prefs = Prefs.get(c)
            val q = try {
                Snap(
                    keeper = Engine.keeperEnabled(c),
                    perm = SelfAdb.hasWriteSecureSettings(c),
                    paired = SelfAdb.isPaired(c),
                    adbWifi = SelfAdb.adbWifiEnabled(c),
                    usbDebug = Settings.Global.getInt(cr, "adb_enabled", 0) == 1,
                    onWifi = Keeper.wifiState(c).onWifi,
                    ip = SelfAdb.wifiIpv4(c),
                    tailscale = SelfAdb.tailscaleIpv4(),
                    authOff = authTimeoutDisabled(c),
                    authValue = Settings.Global.getString(cr, "adb_allowed_connection_time"),
                    fixedPref = prefs.getBoolean(Prefs.FIXED_PORT, false),
                    keepUsb = prefs.getBoolean(Prefs.KEEP_USB_DEBUG, true),
                    pairingSupported = SelfAdb.pairingSupported(),
                    root = SelfAdb.rootAvailable(),
                    pairingRunning = PairingService.running,
                    quickAt = System.currentTimeMillis(),
                )
            } catch (e: Exception) { null }
            main.post {
                quickBusy = false
                if (q != null) {
                    val old = snap
                    publish(q.copy(tlsPort = if (q.adbWifi) old?.tlsPort else null, probe = old?.probe, slowAt = old?.slowAt ?: 0L, slowBusy = slowBusy))
                }
                if (quickAgain) { quickAgain = false; runQuick(c) }
            }
        }
    }

    private fun runSlow(c: Context) {
        slowBusy = true
        snap?.let { publish(it.copy(slowBusy = true)) }
        Bg.adb.execute {
            val tls = try { SelfAdb.currentTlsPort(c, 4000) } catch (_: Exception) { null }
            val probe = try { SelfAdb.probeFixedPort(c) } catch (_: Exception) { "closed" }
            main.post {
                slowBusy = false
                val base = snap ?: Snap()
                publish(base.copy(tlsPort = tls, probe = probe, slowAt = System.currentTimeMillis(), slowBusy = slowAgain))
                if (slowAgain) { slowAgain = false; runSlow(c) }
            }
        }
    }

    // ---------- shared wording ----------

    /** Header chip: what's working, or the first thing that's missing. */
    fun chip(s: Snap?): Pair<String, Tone> {
        if (s == null) return "Checking…" to Tone.NEUTRAL
        if (!s.perm) return "Setup needed: permission" to Tone.BAD
        if (!s.onWifi) return "Not on Wi-Fi" to Tone.WARN
        if (!s.adbWifi) return "Wireless debugging off" to Tone.WARN
        val addr = when {
            s.ip != null && s.tlsPort != null -> " · ${s.ip}:${s.tlsPort}"
            s.ip != null -> " · ${s.ip}"
            else -> ""
        }
        return "Wireless debugging on$addr" to Tone.OK
    }

    /** One-line state for the built-in keeper card. */
    fun keeperLine(s: Snap?, keeperOn: Boolean): Pair<String, Tone> {
        if (!keeperOn) return "Off. Android may switch Wireless debugging off again." to Tone.NEUTRAL
        if (s == null) return "On · checking…" to Tone.NEUTRAL
        if (!s.perm) return "Can't work yet: needs the permission from Setup." to Tone.BAD
        if (!s.onWifi) return "On · waiting for Wi-Fi" to Tone.OK
        if (s.adbWifi) return "On · Wireless debugging is on" to Tone.OK
        return "On · Wireless debugging is off right now" to Tone.WARN
    }

    fun probeText(p: String?): Pair<String, Tone> = when (p) {
        null -> "Checking…" to Tone.NEUTRAL
        "auth" -> "Open · Fastmoor's key accepted" to Tone.OK
        "adb" -> "Open (ADB answers)" to Tone.OK
        "open" -> "Open" to Tone.OK
        else -> "Closed" to Tone.NEUTRAL
    }
}
