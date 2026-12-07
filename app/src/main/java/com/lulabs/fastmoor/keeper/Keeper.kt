package com.lulabs.fastmoor.keeper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.net.NetworkCapabilities
import android.provider.Settings
import com.lulabs.fastmoor.R
import com.lulabs.fastmoor.adb.SelfAdb
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.core.Prefs
import java.security.MessageDigest

/**
 * The "keep Wireless debugging on" logic (action adb_wifi_ensure). Synchronous; call from a worker thread.
 *
 * Untrusted networks: Android only keeps adb_wifi_enabled=1 on a Wi-Fi it trusts ("Always allow on this network",
 * keyed by BSSID). On an untrusted one it flips the value back to 0 and shows a prompt. We detect that ("didn't
 * stick"), post ONE notification per network, and back off instead of re-triggering the prompt.
 * The network key hashes the Wi-Fi LinkProperties (interface, gateway, DNS, prefix, DHCP server) so no location
 * permission is needed.
 */
object Keeper {
    const val CH_APPROVAL = "approval"
    const val NOTIF_APPROVAL = 2001
    const val ACTION_ASK_AGAIN = "com.lulabs.fastmoor.action.ASK_AGAIN"

    private const val K_FAIL_PREFIX = "kfail_"        // netKey -> last failure ms
    private const val K_NOTIFIED_PREFIX = "knotif_"   // netKey -> notified (bool)
    private const val K_RETRIED_PREFIX = "kretry_"    // netKey -> association id when auto-retried
    private const val K_WRITES = "keeper_writes"      // csv of write timestamps
    private const val K_PAUSE_UNTIL = "keeper_pause_until"
    private const val BACKOFF_MS = 30 * 60 * 1000L
    private const val LOOP_WINDOW_MS = 10 * 60 * 1000L
    private const val LOOP_MAX_WRITES = 12
    private const val LOOP_PAUSE_MS = 15 * 60 * 1000L
    private const val READY_WAIT_MS = 25_000L

    /** Outcomes that are not failures (no backoff, no prompt): Wi-Fi not fully up yet, or it changed mid-verify. */
    const val NOT_READY = "NOT_READY"

    private val lock = Any()
    private val retries = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * After NOT_READY, look again in 20 s (a trigger arriving while this run was busy was skipped). At most 3 in a row;
     * the counter resets on any other outcome.
     */
    private fun scheduleRetry(ctx: Context) {
        if (retries.incrementAndGet() > 3) return
        val app = ctx.applicationContext
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            try { com.lulabs.fastmoor.engine.Engine.fire(app, "adb_wifi_off", mapOf("source" to "keeper_retry")) } catch (_: Exception) {}
        }, 20_000L)
    }

    /** [complete] = LinkProperties have an address + default route (DHCP done), so [key] is the steady-state key. */
    class NetState(val onWifi: Boolean, val key: String?, val assoc: String?, val complete: Boolean = false)

    /**
     * The sticky WifiManager.NETWORK_STATE_CHANGED_ACTION's NetworkInfo.isConnected — the exact signal Android's
     * AdbDebuggingManager re-reads when Wireless debugging is enabled ("Network disconnected. Disabling adbwifi." when
     * it isn't connected yet). null = not available on this build.
     */
    @Suppress("DEPRECATION")
    fun stickyWifiConnected(ctx: Context): Boolean? = try {
        val f = IntentFilter(WifiManager.NETWORK_STATE_CHANGED_ACTION)
        val i = if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(null, f, Context.RECEIVER_EXPORTED) else ctx.registerReceiver(null, f)
        i?.getParcelableExtra<NetworkInfo>(WifiManager.EXTRA_NETWORK_INFO)?.isConnected
    } catch (_: Exception) { null }

    private fun wifiOn(ctx: Context): Boolean = try { ctx.getSystemService(WifiManager::class.java)?.isWifiEnabled != false } catch (_: Exception) { true }

    /** Wi-Fi is fully up in the way AdbDebuggingManager checks it (CI run 41184355557: enabling earlier gets undone). */
    fun wifiReady(ctx: Context, net: NetState): Boolean = net.onWifi && net.complete && wifiOn(ctx) && stickyWifiConnected(ctx) != false

    fun wifiState(ctx: Context): NetState {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return NetState(false, null, null)
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)) continue
            val lp = cm.getLinkProperties(n)
            val sb = StringBuilder()
            if (lp != null) {
                sb.append(lp.interfaceName).append('|')
                lp.routes.filter { it.isDefaultRoute }.mapNotNull { it.gateway?.hostAddress }.sorted().forEach { sb.append(it).append(',') }
                sb.append('|')
                lp.dnsServers.mapNotNull { it.hostAddress }.sorted().forEach { sb.append(it).append(',') }
                sb.append('|')
                lp.linkAddresses.filter { it.address is java.net.Inet4Address }.forEach { la ->
                    val a = la.address.address; val pl = la.prefixLength
                    val masked = ByteArray(4) { i -> val bits = (pl - i * 8).coerceIn(0, 8); (a[i].toInt() and (0xff shl (8 - bits))).toByte() }
                    sb.append(java.net.InetAddress.getByAddress(masked).hostAddress).append('/').append(pl).append(',')
                }
                if (android.os.Build.VERSION.SDK_INT >= 30) lp.dhcpServerAddress?.hostAddress?.let { sb.append("|dhcp=").append(it) }
            }
            val key = MessageDigest.getInstance("SHA-256").digest(sb.toString().toByteArray()).take(6).joinToString("") { "%02x".format(it) }
            val complete = lp != null && lp.routes.any { it.isDefaultRoute } &&
                lp.linkAddresses.any { !it.address.isLinkLocalAddress && !it.address.isLoopbackAddress }
            return NetState(true, key, "$key/${n}", complete)
        }
        return NetState(false, null, null)
    }

    private fun get(ctx: Context, ns: String, k: String): Int = try {
        when (ns) {
            "secure" -> Settings.Secure.getInt(ctx.contentResolver, k, 0)
            else -> Settings.Global.getInt(ctx.contentResolver, k, 0)
        }
    } catch (_: Exception) { 0 }

    private fun put(ctx: Context, k: String, v: Int): Boolean = try {
        Settings.Global.putInt(ctx.contentResolver, k, v)
    } catch (e: SecurityException) { false }

    /**
     * Ensure Wireless debugging is on. [force] (user tapped "Ask again") skips the per-network backoff.
     * Returns the outcome event name.
     */
    fun ensure(ctx: Context, reason: String, force: Boolean = false): String {
        val r = ensureInner(ctx, reason, force)
        if (r == NOT_READY) scheduleRetry(ctx) else retries.set(0)
        return r
    }

    private fun ensureInner(ctx: Context, reason: String, force: Boolean): String = synchronized(lock) {
        val p = Prefs.get(ctx)
        val adbWifi = get(ctx, "global", "adb_wifi_enabled")
        var net = wifiState(ctx)
        if (adbWifi == 1) {
            net.key?.let { clearNet(ctx, it) }
            cancelApproval(ctx)
            EventLog.add(ctx, "ALREADY_ON", "reason" to reason)
            return "ALREADY_ON"
        }
        if (!SelfAdb.hasWriteSecureSettings(ctx)) {
            EventLog.add(ctx, "NO_PERMISSION", "reason" to reason)
            return "NO_PERMISSION"
        }
        if (!net.onWifi || net.key == null) {
            EventLog.add(ctx, "NO_WIFI", "reason" to reason)
            return "NO_WIFI"
        }
        // Boot / fresh connect: wait until Wi-Fi is fully up (DHCP done, connected broadcast sent). Writing earlier makes
        // Android switch it straight back off, which used to be misread as "network needs approval".
        if (!wifiReady(ctx, net)) {
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < READY_WAIT_MS) {
                Thread.sleep(500)
                net = wifiState(ctx)
                if (!net.onWifi || wifiReady(ctx, net)) break
            }
            val waited = System.currentTimeMillis() - t0
            if (!net.onWifi || net.key == null || !wifiReady(ctx, net)) {
                EventLog.add(ctx, "WIFI_NOT_READY", "reason" to reason, "waited_ms" to waited, "on_wifi" to net.onWifi)
                return NOT_READY
            }
            Thread.sleep(1500)  // let the system's own connected handling settle
            net = wifiState(ctx)
            EventLog.add(ctx, "WIFI_READY", "reason" to reason, "waited_ms" to waited, "net" to net.key)
            if (get(ctx, "global", "adb_wifi_enabled") == 1) {
                net.key?.let { clearNet(ctx, it) }
                EventLog.add(ctx, "ALREADY_ON", "reason" to reason)
                return "ALREADY_ON"
            }
            if (!net.onWifi || net.key == null) { EventLog.add(ctx, "NO_WIFI", "reason" to reason); return "NO_WIFI" }
        }
        val now = System.currentTimeMillis()
        val pausedUntil = p.getLong(K_PAUSE_UNTIL, 0L)
        if (now < pausedUntil) {  // loop guard applies even when forced (review P0)
            EventLog.add(ctx, "LOOP_GUARD", "reason" to reason, "paused_s" to (pausedUntil - now) / 1000)
            return "LOOP_GUARD"
        }
        val lastFail = p.getLong(K_FAIL_PREFIX + net.key, 0L)
        if (!force && lastFail > 0) {
            val retried = p.getString(K_RETRIED_PREFIX + net.key, null)
            val within = now - lastFail < BACKOFF_MS
            if (within || retried == net.assoc) {
                EventLog.add(ctx, "BACKOFF", "net" to net.key, "reason" to reason, "since_fail_s" to (now - lastFail) / 1000)
                return "BACKOFF"
            }
            p.edit().putString(K_RETRIED_PREFIX + net.key, net.assoc).apply()
        }
        // Loop guard: too many writes in the window → pause.
        val writes = (p.getString(K_WRITES, "") ?: "").split(',').mapNotNull { it.toLongOrNull() }.filter { now - it < LOOP_WINDOW_MS }.toMutableList()
        if (writes.size >= LOOP_MAX_WRITES) {
            p.edit().putLong(K_PAUSE_UNTIL, now + LOOP_PAUSE_MS).apply()
            EventLog.add(ctx, "LOOP_GUARD", "reason" to reason, "writes" to writes.size)
            return "LOOP_GUARD"
        }
        writes.add(now)
        p.edit().putString(K_WRITES, writes.joinToString(",")).apply()

        if (get(ctx, "global", "development_settings_enabled") != 1) put(ctx, "development_settings_enabled", 1)
        if (p.getBoolean(Prefs.KEEP_USB_DEBUG, true) && get(ctx, "global", "adb_enabled") != 1) put(ctx, "adb_enabled", 1)
        val wrote = put(ctx, "adb_wifi_enabled", 1)
        EventLog.add(ctx, "ENABLE_WRITE", "reason" to reason, "net" to net.key, "ok" to wrote)
        if (!wrote) return "NO_PERMISSION"

        // Verify it sticks: Android flips it back to 0 within ~1 s on an untrusted network.
        val start = System.currentTimeMillis()
        var stuck = false
        var sawOne = false
        while (System.currentTimeMillis() - start < 4000) {
            Thread.sleep(250)
            val v = get(ctx, "global", "adb_wifi_enabled")
            if (v == 1) sawOne = true
            if (v == 0 && sawOne) break
        }
        stuck = get(ctx, "global", "adb_wifi_enabled") == 1
        val ms = System.currentTimeMillis() - start
        if (!stuck) {
            // Was it Android's "untrusted network" flip-back, or did Wi-Fi drop / change during the check?
            Thread.sleep(1500)
            val after = wifiState(ctx)
            val sticky = stickyWifiConnected(ctx)
            if (!after.onWifi || after.key != net.key || !after.complete || sticky == false || !wifiOn(ctx)) {
                EventLog.add(ctx, "VERIFY_INTERRUPTED", "net" to net.key, "now" to (after.key ?: "none"), "on_wifi" to after.onWifi,
                    "sticky" to (sticky?.toString() ?: "na"), "verify_ms" to ms)
                return NOT_READY
            }
        }
        return if (stuck) {
            net.key?.let { clearNet(ctx, it) }
            cancelApproval(ctx)
            EventLog.add(ctx, "ENABLE_OK", "net" to net.key, "verify_ms" to ms)
            "ENABLE_OK"
        } else {
            p.edit().putLong(K_FAIL_PREFIX + net.key, System.currentTimeMillis()).apply()
            EventLog.add(ctx, "NOT_STUCK", "net" to net.key, "verify_ms" to ms)
            if (!p.getBoolean(K_NOTIFIED_PREFIX + net.key, false) || force) {
                notifyApproval(ctx)
                p.edit().putBoolean(K_NOTIFIED_PREFIX + net.key, true).apply()
                EventLog.add(ctx, "NEEDS_APPROVAL_NOTIFIED", "net" to net.key)
            }
            "NOT_STUCK"
        }
    }

    private fun clearNet(ctx: Context, key: String) {
        val p = Prefs.get(ctx)
        if (p.contains(K_FAIL_PREFIX + key) || p.contains(K_NOTIFIED_PREFIX + key) || p.contains(K_RETRIED_PREFIX + key))
            p.edit().remove(K_FAIL_PREFIX + key).remove(K_NOTIFIED_PREFIX + key).remove(K_RETRIED_PREFIX + key).apply()
    }

    fun resetBackoff(ctx: Context) {
        val p = Prefs.get(ctx)
        val e = p.edit()
        p.all.keys.filter { it.startsWith(K_FAIL_PREFIX) || it.startsWith(K_NOTIFIED_PREFIX) || it.startsWith(K_RETRIED_PREFIX) }.forEach { e.remove(it) }
        e.remove(K_PAUSE_UNTIL).remove(K_WRITES).apply()
        EventLog.add(ctx, "BACKOFF_RESET")
    }

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CH_APPROVAL) == null) {
            nm.createNotificationChannel(NotificationChannel(CH_APPROVAL, "Network approval", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Asks you once per new Wi-Fi network to allow Wireless debugging"
            })
        }
    }

    fun devSettingsIntent(): Intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
    }

    private fun notifyApproval(ctx: Context) {
        ensureChannels(ctx)
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        val pi = PendingIntent.getActivity(ctx, 1, devSettingsIntent(), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val ask = PendingIntent.getBroadcast(ctx, 2, Intent(ACTION_ASK_AGAIN).setPackage(ctx.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(ctx, CH_APPROVAL)
            .setSmallIcon(R.drawable.ic_stat_fastmoor)
            .setContentTitle("Allow Wireless debugging on this Wi-Fi")
            .setContentText("Tap “Ask again”, tick “Always allow on this network”, then Allow. Needed once per network.")
            .setStyle(Notification.BigTextStyle().bigText("Android wants your OK before Wireless debugging can stay on for this Wi-Fi. Tap “Ask again”, tick “Always allow on this network”, then tap Allow. You'll only need to do this once per network."))
            .setContentIntent(pi)
            .addAction(Notification.Action.Builder(null, "Ask again", ask).build())
            .addAction(Notification.Action.Builder(null, "Open settings", pi).build())
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_RECOMMENDATION)
            .build()
        try { nm.notify(NOTIF_APPROVAL, n) } catch (_: SecurityException) {}
    }

    private fun cancelApproval(ctx: Context) {
        try { ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_APPROVAL) } catch (_: Exception) {}
    }
}
