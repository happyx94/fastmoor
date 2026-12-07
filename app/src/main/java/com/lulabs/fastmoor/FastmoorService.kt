package com.lulabs.fastmoor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.engine.DeviceState
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.engine.EnginePrefs
import com.lulabs.fastmoor.engine.NetWatch
import com.lulabs.fastmoor.engine.TriggerHub
import com.lulabs.fastmoor.engine.TriggerMatch
import java.util.concurrent.ConcurrentHashMap

/**
 * Foreground service (specialUse) hosting the dynamic trigger listeners: screen on/off + unlock, power, battery level,
 * setting observers (setting_changed + adb_wifi_off), and an in-process NetworkCallback. TriggerHub decides whether it
 * runs; [reconfigure] re-registers exactly what the enabled macros need.
 */
class FastmoorService : Service() {
    companion object {
        const val CH = "service"
        const val NOTIF_ID = 1001
        @Volatile var instance: FastmoorService? = null
            private set
        @Volatile private var blockedLogged = false

        /** Start (or reconfigure) the service. Returns false when Android blocks a background FGS start. */
        fun ensure(ctx: Context, why: String): Boolean {
            instance?.let { s -> s.main.post { s.reconfigure() }; return true }
            return try {
                ctx.applicationContext.startForegroundService(Intent(ctx, FastmoorService::class.java).putExtra("why", why))
                true
            } catch (e: Exception) { // ForegroundServiceStartNotAllowedException / IllegalStateException
                if (!blockedLogged) { blockedLogged = true; EventLog.add(ctx, "SERVICE_START_BLOCKED", "why" to why, "ex" to e.javaClass.simpleName) }
                false
            }
        }

        fun stop(ctx: Context) {
            if (instance != null) try { ctx.applicationContext.stopService(Intent(ctx, FastmoorService::class.java)) } catch (_: Exception) {}
        }
    }

    val main = Handler(Looper.getMainLooper())
    private var receiver: BroadcastReceiver? = null
    private var receiverActions: Set<String> = emptySet()
    private val observers = HashMap<String, ContentObserver>()   // "ns/key" → observer
    private val lastValues = ConcurrentHashMap<String, String>()
    @Volatile private var wantSettings: Set<String> = emptySet()
    @Volatile private var wantAdbOff = false
    private var netCb: ConnectivityManager.NetworkCallback? = null
    private val netCheck = Runnable { Bg.io.execute { try { NetWatch.checkAndDispatch(applicationContext, "callback") } catch (_: Exception) {} } }
    /** Phase 2 (triggers lane): Bluetooth, headphones, app-usage polling, webhook server. */
    private val p2 = com.lulabs.fastmoor.engine.P2Listeners(this)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        goForeground()
        EventLog.add(this, "SERVICE_START")
        Engine.init(applicationContext)
        reconfigure()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        return START_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacks(netCheck)
        try { p2.stop() } catch (_: Exception) {}
        unregisterAll()
        if (instance === this) instance = null
        EventLog.add(this, "SERVICE_STOP")
        super.onDestroy()
    }

    private fun count(): Int = Engine.macros(this).count { it.enabled }

    private fun notification(n: Int): Notification {
        val tap = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        return Notification.Builder(this, CH).setSmallIcon(R.drawable.ic_stat_fastmoor)
            .setContentTitle("Fastmoor is watching $n macro${if (n == 1) "" else "s"}")
            .setOngoing(true).setShowWhen(false).setContentIntent(tap).build()
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm?.getNotificationChannel(CH) == null)
            nm?.createNotificationChannel(NotificationChannel(CH, "Running in the background", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Keeps Fastmoor's macros listening. You can hide this channel."
                setShowBadge(false)
            })
        try {
            val n = notification(count())
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTIF_ID, n)
        } catch (e: Exception) {
            EventLog.add(this, "SERVICE_FG_FAIL", "ex" to "${e.javaClass.simpleName}:${e.message}")
            stopSelf()
        }
    }

    /** Register exactly the listeners the enabled macros need (main thread). */
    fun reconfigure() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { reconfigure() }; return }
        val types = TriggerHub.enabledTypes()
        // 1) broadcast receiver: screen / unlock / power / battery
        val actions = HashSet<String>()
        if ("screen_on" in types) actions.add(Intent.ACTION_SCREEN_ON)
        if ("screen_off" in types) actions.add(Intent.ACTION_SCREEN_OFF)
        if ("unlocked" in types) actions.add(Intent.ACTION_USER_PRESENT)
        if ("power_connected" in types) actions.add(Intent.ACTION_POWER_CONNECTED)
        if ("power_disconnected" in types) actions.add(Intent.ACTION_POWER_DISCONNECTED)
        if ("battery_level" in types) actions.add(Intent.ACTION_BATTERY_CHANGED)
        if (actions != receiverActions) {
            receiver?.let { try { unregisterReceiver(it) } catch (_: Exception) {} }
            receiver = null
            receiverActions = actions
            if (actions.isNotEmpty()) {
                val r = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = onSystemBroadcast(i) }
                val f = IntentFilter().apply { actions.forEach { addAction(it) } }
                // Every action here is a protected broadcast (only the system can send it), so EXPORTED is safe — and needed:
                // USER_PRESENT comes from SystemUI's own uid, which a NOT_EXPORTED receiver never hears (CI app bug 4, API 33+).
                if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, Context.RECEIVER_EXPORTED) else registerReceiver(r, f)
                receiver = r
            }
        }
        // 2) settings observers (setting_changed + adb_wifi_off)
        val settings = TriggerHub.enabledTriggers("setting_changed").mapNotNull { t ->
            val key = t.params["key"]?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            (t.params["ns"]?.takeIf { it.isNotBlank() } ?: "global") + "/" + key
        }.toSet()
        wantSettings = settings
        wantAdbOff = "adb_wifi_off" in types
        val observe = if (wantAdbOff) settings + "global/adb_wifi_enabled" else settings
        for (id in observers.keys - observe) observers.remove(id)?.let { try { contentResolver.unregisterContentObserver(it) } catch (_: Exception) {} }
        for (id in observe - observers.keys) {
            val ns = id.substringBefore('/'); val key = id.substringAfter('/')
            lastValues[id] = DeviceState.setting(this, ns, key) ?: ""
            val o = object : ContentObserver(main) {
                override fun onChange(selfChange: Boolean) { Bg.io.execute { onSetting(ns, key) } }
            }
            try { contentResolver.registerContentObserver(DeviceState.settingUri(ns, key), false, o); observers[id] = o } catch (_: Exception) {}
        }
        // 3) network callback
        val wantNet = types.any { it == "wifi_connected" || it == "wifi_disconnected" || it == "network_changed" }
        if (wantNet && netCb == null) registerNet() else if (!wantNet && netCb != null) unregisterNet()
        if (wantNet) Bg.io.execute { try { NetWatch.checkAndDispatch(applicationContext, "service") } catch (_: Exception) {} }
        // 3b) phase 2 (triggers lane) listeners
        try { p2.reconfigure(types) } catch (e: Exception) { EventLog.add(this, "P2_LISTENERS_FAIL", "ex" to e.javaClass.simpleName) }
        // 4) notification count
        try { getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, notification(count())) } catch (_: Exception) {}
    }

    private fun onSystemBroadcast(i: Intent) {
        val ctx = applicationContext
        when (i.action) {
            Intent.ACTION_SCREEN_ON -> Engine.fire(ctx, "screen_on")
            Intent.ACTION_SCREEN_OFF -> Engine.fire(ctx, "screen_off")
            Intent.ACTION_USER_PRESENT -> Engine.fire(ctx, "unlocked")
            Intent.ACTION_POWER_CONNECTED -> Engine.fire(ctx, "power_connected")
            Intent.ACTION_POWER_DISCONNECTED -> Engine.fire(ctx, "power_disconnected")
            Intent.ACTION_BATTERY_CHANGED -> {
                val level = DeviceState.levelFrom(i)
                if (level < 0) return
                val sp = EnginePrefs.get(ctx)
                val prev = sp.getInt("batt_last", -1)
                if (prev == level) return
                sp.edit().putInt("batt_last", level).apply()
                if (prev >= 0) Engine.fire(ctx, "battery_level", mapOf("level" to level.toString(), "prev" to prev.toString()))
            }
        }
    }

    private fun onSetting(ns: String, key: String) {
        val id = "$ns/$key"
        val v = DeviceState.setting(this, ns, key) ?: ""
        val last = lastValues.put(id, v)
        if (last == v) return
        if (wantAdbOff && id == "global/adb_wifi_enabled" && v == "0") Engine.fire(this, "adb_wifi_off", mapOf("source" to "observer"))
        if (id in wantSettings) Engine.fire(this, "setting_changed", mapOf("ns" to ns, "key" to key, "value" to v))
    }

    private fun registerNet() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = if (Build.VERSION.SDK_INT >= 31) object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
            override fun onAvailable(n: Network) = poke()
            override fun onLost(n: Network) = poke()
            override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) = caps(c)
            override fun onLinkPropertiesChanged(n: Network, lp: android.net.LinkProperties) = poke()
        } else object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) = poke()
            override fun onLost(n: Network) = poke()
            override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) = caps(c)
            override fun onLinkPropertiesChanged(n: Network, lp: android.net.LinkProperties) = poke()
        }
        try {
            cm.registerNetworkCallback(NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), cb, main)
            netCb = cb
        } catch (e: Exception) { EventLog.add(this, "NET_CB_FAIL", "ex" to (e.message ?: e.javaClass.simpleName)) }
    }

    private fun caps(c: NetworkCapabilities) {
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            (c.transportInfo as? WifiInfo)?.ssid?.let { s -> TriggerMatch.normSsid(s)?.let { DeviceState.callbackSsid = it } }
        }
        poke()
    }

    /** Coalesce bursts of callbacks: check the network 1 s after the last one. */
    private fun poke() { main.removeCallbacks(netCheck); main.postDelayed(netCheck, 1000) }

    private fun unregisterNet() {
        netCb?.let { try { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        netCb = null
    }

    private fun unregisterAll() {
        receiver?.let { try { unregisterReceiver(it) } catch (_: Exception) {} }
        receiver = null; receiverActions = emptySet()
        observers.values.forEach { try { contentResolver.unregisterContentObserver(it) } catch (_: Exception) {} }
        observers.clear()
        unregisterNet()
    }
}
