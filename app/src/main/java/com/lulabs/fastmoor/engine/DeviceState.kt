package com.lulabs.fastmoor.engine

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.PowerManager
import android.provider.Settings
import com.lulabs.fastmoor.adb.SelfAdb
import com.lulabs.fastmoor.core.EventLog
import java.net.Inet4Address
import java.net.NetworkInterface

/** Read-only device state used by constraints, built-in variables and trigger detection. */
internal object DeviceState {
    /** Last SSID seen by the service's location-aware network callback (Android 12+ redacts it elsewhere). */
    @Volatile var callbackSsid: String? = null
    @Volatile private var ssidWarned = false

    fun batteryIntent(ctx: Context): Intent? = try {
        ctx.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    } catch (_: Exception) { null }

    fun levelFrom(i: Intent?): Int {
        val l = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val s = i?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        return if (l >= 0 && s > 0) (l * 100 + s / 2) / s else -1
    }

    fun batteryLevel(ctx: Context): Int {
        val v = try { ctx.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1 } catch (_: Exception) { -1 }
        return if (v in 0..100) v else levelFrom(batteryIntent(ctx))
    }

    fun pluggedIn(ctx: Context): Boolean = (batteryIntent(ctx)?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0

    fun screenOn(ctx: Context): Boolean = ctx.getSystemService(PowerManager::class.java)?.isInteractive ?: true

    fun hasLocation(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Current Wi-Fi SSID, or null when not on Wi-Fi or unreadable (needs ACCESS_FINE_LOCATION + location on). */
    fun ssid(ctx: Context): String? {
        if (!hasLocation(ctx)) return null
        val wm = ctx.applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        val s = try { TriggerMatch.normSsid(wm?.connectionInfo?.ssid) } catch (_: Exception) { null }
        return s ?: callbackSsid?.takeIf { net(ctx).wifiId != null }
    }

    /** Log once per process that a named-SSID trigger/constraint can't match. */
    fun warnSsidOnce(ctx: Context, where: String) {
        if (ssidWarned) return
        ssidWarned = true
        EventLog.add(ctx, "SSID_UNREADABLE", "where" to where, "location_perm" to hasLocation(ctx))
    }

    /** Physical network snapshot: primary transport (ethernet > wifi > cellular > none), its id, VPN flag, Wi-Fi id. */
    class Net(val transport: String, val primaryId: String, val vpn: Boolean, val wifiId: String?) {
        fun signature() = "$transport:$primaryId:vpn=$vpn"
    }

    fun net(ctx: Context): Net {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return Net("none", "-", false, null)
        var wifi: String? = null; var eth: String? = null; var cell: String? = null; var vpn = false
        @Suppress("DEPRECATION")
        val all: Array<android.net.Network> = try { cm.allNetworks } catch (_: Exception) { emptyArray() }
        for (n in all) {
            val c = try { cm.getNetworkCapabilities(n) } catch (_: Exception) { null } ?: continue
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) { vpn = true; continue }
            val usable = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) || c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            if (!usable) continue
            when {
                c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> if (wifi == null) wifi = n.toString()
                c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> if (eth == null) eth = n.toString()
                c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> if (cell == null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) cell = n.toString()
            }
        }
        return when {
            eth != null -> Net("ethernet", eth, vpn, wifi)
            wifi != null -> Net("wifi", wifi, vpn, wifi)
            cell != null -> Net("cellular", cell, vpn, null)
            else -> Net("none", "-", vpn, null)
        }
    }

    fun setting(ctx: Context, ns: String?, key: String): String? = try {
        val cr = ctx.contentResolver
        when (ns) {
            "secure" -> Settings.Secure.getString(cr, key)
            "system" -> Settings.System.getString(cr, key)
            else -> Settings.Global.getString(cr, key)
        }
    } catch (_: Exception) { null }

    fun settingUri(ns: String?, key: String): Uri = when (ns) {
        "secure" -> Settings.Secure.getUriFor(key)
        "system" -> Settings.System.getUriFor(key)
        else -> Settings.Global.getUriFor(key)
    }

    fun globalInt(ctx: Context, key: String, def: Int = 0): Int = try { Settings.Global.getInt(ctx.contentResolver, key, def) } catch (_: Exception) { def }

    fun ip(ctx: Context): String {
        SelfAdb.wifiIpv4(ctx)?.let { return it }
        val any = try {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address }?.hostAddress
        } catch (_: Exception) { null }
        return any ?: ""
    }

    /** True when one of our activities is visible (background activity starts are blocked otherwise). */
    fun appInForeground(): Boolean = try {
        val i = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(i)
        i.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    } catch (_: Exception) { false }
}
