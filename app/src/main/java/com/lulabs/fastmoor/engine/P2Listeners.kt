package com.lulabs.fastmoor.engine

import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import com.lulabs.fastmoor.core.EventLog
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Phase-2 TRIGGERS-lane listeners hosted by FastmoorService (reconfigure() → [reconfigure], onDestroy → [stop]). Each part is
 * registered only while an enabled macro needs it:
 *  - Bluetooth ACL connect/disconnect (exported receiver: the Bluetooth stack is another uid; needs BLUETOOTH_CONNECT on 31+),
 *  - headphones (AudioDeviceCallback + ACTION_HEADSET_PLUG → presence per kind → plugged/unplugged),
 *  - app_opened/app_closed (UsageStatsManager.queryEvents every 2 s — 5 s after 60 s without an app change — only while
 *    the screen is on and usage access is granted; usage access is never granted automatically, Setup's "Allow for me" is
 *    the route),
 *  - the webhook server (only while its switch is on).
 * EVT: BT_DEVICE state=… name=… [skipped=le], HEADPHONES state=… kind=…, USAGE_POLL state=on|off|no_access|paused,
 *      USAGE_ACCESS_NEEDED (once per service start), APP_SWITCH app=…
 */
class P2Listeners(private val svc: Service) {
    private val main = Handler(Looper.getMainLooper())
    private var sysReceiver: BroadcastReceiver? = null
    private var sysActions: Set<String> = emptySet()
    private var screenReceiver: BroadcastReceiver? = null
    private var audioCb: AudioDeviceCallback? = null
    @Volatile private var hpPrev: Map<String, Boolean>? = null
    @Volatile private var wantApps = false
    @Volatile private var polling = false
    // Usage-poll state: used on USAGE_EXEC (one thread, so ticks never overlap); the main thread only resets `tracker`
    // to null and stamps `lastChangeAt` at screen on, hence @Volatile.
    @Volatile private var tracker: ForegroundTracker? = null
    @Volatile private var lastQuery = 0L
    @Volatile private var lastTs = 0L
    @Volatile private var lastChangeAt = 0L // SystemClock.elapsedRealtime() of the last app change / screen on
    @Volatile private var accessNeededLogged = false
    @Volatile private var noAccessLogged = false
    private val leSkipLogged = HashSet<String>() // main thread only
    private val hpCheck = Runnable { checkHeadphones("plug") }
    private var hpNames: Map<String, String> = emptyMap()

    private val ctx: Context get() = svc.applicationContext

    /** Main thread. [types] = trigger types of the enabled macros. */
    fun reconfigure(types: Set<String>) {
        // 1) Bluetooth ACL + headset plug (exported: these come from the Bluetooth / audio stacks).
        val actions = HashSet<String>()
        val bt = "bluetooth_connected" in types || "bluetooth_disconnected" in types
        if (bt && NeedAccess.bluetooth(ctx)) { actions.add(BluetoothDevice.ACTION_ACL_CONNECTED); actions.add(BluetoothDevice.ACTION_ACL_DISCONNECTED) }
        val hp = "headphones" in types
        if (hp) actions.add(AudioManager.ACTION_HEADSET_PLUG)
        if (actions != sysActions) {
            sysReceiver?.let { try { svc.unregisterReceiver(it) } catch (_: Exception) {} }
            sysReceiver = null; sysActions = actions
            if (actions.isNotEmpty()) {
                val r = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = onSystem(i) }
                val f = IntentFilter().apply { actions.forEach { addAction(it) } }
                try {
                    if (Build.VERSION.SDK_INT >= 33) svc.registerReceiver(r, f, Context.RECEIVER_EXPORTED) else svc.registerReceiver(r, f)
                    sysReceiver = r
                } catch (e: Exception) { EventLog.add(ctx, "P2_RECEIVER_FAIL", "ex" to e.javaClass.simpleName) }
            }
        }
        // 2) headphones: audio device callback (BT / USB / wired outputs).
        if (hp && audioCb == null) {
            val am = svc.getSystemService(AudioManager::class.java)
            if (am != null) {
                hpNames = try { devices(am) } catch (_: Exception) { emptyMap() }
                hpPrev = hpNames.keys.associateWith { true }
                val cb = object : AudioDeviceCallback() {
                    override fun onAudioDevicesAdded(d: Array<out AudioDeviceInfo>?) = checkHeadphones("added")
                    override fun onAudioDevicesRemoved(d: Array<out AudioDeviceInfo>?) = checkHeadphones("removed")
                }
                am.registerAudioDeviceCallback(cb, main); audioCb = cb
            }
        } else if (!hp && audioCb != null) unregisterAudio()
        // 3) app usage polling.
        wantApps = "app_opened" in types || "app_closed" in types
        updatePolling()
        // 4) webhook server.
        try { Webhook.sync(ctx, "webhook" in types && Webhook.enabled(ctx)) } catch (_: Exception) {}
    }

    fun stop() {
        main.removeCallbacks(hpCheck); stopPolling()
        sysReceiver?.let { try { svc.unregisterReceiver(it) } catch (_: Exception) {} }
        sysReceiver = null; sysActions = emptySet()
        screenReceiver?.let { try { svc.unregisterReceiver(it) } catch (_: Exception) {} }
        screenReceiver = null
        unregisterAudio()
        wantApps = false; polling = false; tracker = null
        try { Webhook.sync(ctx, false) } catch (_: Exception) {}
    }

    private fun unregisterAudio() {
        audioCb?.let { cb -> try { svc.getSystemService(AudioManager::class.java)?.unregisterAudioDeviceCallback(cb) } catch (_: Exception) {} }
        audioCb = null; hpPrev = null
    }

    private fun onSystem(i: Intent) {
        when (i.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                val d: BluetoothDevice? = try {
                    if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    else @Suppress("DEPRECATION") i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                } catch (_: Exception) { null }
                // The name the user gave the device in Settings (alias, API 30+; needs BLUETOOTH_CONNECT on 31+), else its own name.
                val realName = try { d?.name } catch (_: SecurityException) { null }
                val alias = try { d?.alias } catch (_: SecurityException) { null }
                val name = (alias?.takeIf { it.isNotBlank() } ?: realName).orEmpty()
                val addr = (try { d?.address } catch (_: SecurityException) { null }).orEmpty()
                val type = if (i.action == BluetoothDevice.ACTION_ACL_CONNECTED) "bluetooth_connected" else "bluetooth_disconnected"
                // Bluetooth LE links (watch reconnects, earbud cases, trackers) come and go all day: only a macro that
                // names the device runs for them; "any device" macros don't.
                if (isLe(i, d) && !namedByMacro(type, listOfNotNull(name, realName).distinct(), addr)) {
                    if (leSkipLogged.size < 32 && leSkipLogged.add(type + "|" + name)) {
                        EventLog.add(ctx, "BT_DEVICE", "state" to type.substringAfter('_'), "name" to name, "skipped" to "le")
                    }
                    return
                }
                EventLog.add(ctx, "BT_DEVICE", "state" to type.substringAfter('_'), "name" to name)
                Engine.fire(ctx, type, mapOf("name" to name, "address" to addr))
            }
            AudioManager.ACTION_HEADSET_PLUG -> { main.removeCallbacks(hpCheck); main.postDelayed(hpCheck, 300) }
        }
    }

    /** LE transport: EXTRA_TRANSPORT on 33+, the device type on 30–32 (needs BLUETOOTH_CONNECT on 31–32; unreadable = not LE). */
    private fun isLe(i: Intent, d: BluetoothDevice?): Boolean =
        if (Build.VERSION.SDK_INT >= 33) i.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, -1) == BluetoothDevice.TRANSPORT_LE
        else try { d?.type == BluetoothDevice.DEVICE_TYPE_LE } catch (_: SecurityException) { false }

    /** An enabled [type] macro whose device field is filled in and matches one of [names] or [addr]. */
    private fun namedByMacro(type: String, names: List<String>, addr: String): Boolean = try {
        TriggerHub.enabledTriggers(type).any { t ->
            !t.params["device"].isNullOrBlank() &&
                (names.ifEmpty { listOf("") }).any { n -> P2Match.matches(t, type, mapOf("name" to n, "address" to addr)) }
        }
    } catch (_: Exception) { false }

    /**
     * A2DP sinks include car head units and speakers. When the Bluetooth class is readable (BLUETOOTH_CONNECT on 31+),
     * count only Audio/Video headphones or wearable headsets; when it isn't, keep counting every A2DP output.
     */
    private fun a2dpIsHeadphones(d: AudioDeviceInfo): Boolean {
        val cls = (try {
            val addr = d.address
            if (addr.isNullOrEmpty() || !BluetoothAdapter.checkBluetoothAddress(addr)) null
            else svc.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(addr)?.bluetoothClass
        } catch (_: Exception) { null }) ?: return true
        return cls.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO &&
            (cls.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES || cls.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET)
    }

    /** Output-device presence per kind ("wired", "bluetooth", "usb") + a display name per kind. */
    private fun devices(am: AudioManager): Map<String, String> {
        val out = HashMap<String, String>()
        for (d in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            val kind = when (d.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired"
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> if (a2dpIsHeadphones(d)) "bluetooth" else null
                AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID -> "bluetooth"
                AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "usb" // USB-C DACs often enumerate as USB_DEVICE
                else -> null
            } ?: continue
            out.putIfAbsent(kind, d.productName?.toString().orEmpty())
        }
        return out
    }

    private fun snapshot(am: AudioManager): Map<String, Boolean> = devices(am).keys.associateWith { true }

    private fun checkHeadphones(why: String) {
        val am = svc.getSystemService(AudioManager::class.java) ?: return
        if (audioCb == null) return
        val names = try { devices(am) } catch (_: Exception) { return }
        val now = names.keys.associateWith { true }
        val changes = HeadphoneLogic.changes(hpPrev, now)
        hpPrev = now
        val prevNames = hpNames; hpNames = names
        for ((kind, state) in changes) {
            EventLog.add(ctx, "HEADPHONES", "state" to state, "kind" to kind, "why" to why)
            Engine.fire(ctx, "headphones", mapOf("state" to state, "kind" to kind, "name" to (names[kind] ?: prevNames[kind] ?: "")))
        }
    }

    // ---------------- app_opened / app_closed: usage-event polling ----------------
    private val pollToken = Any()
    @Volatile private var gen = 0 // written on the main thread only; ticks read it

    private fun interactive(): Boolean = try { svc.getSystemService(PowerManager::class.java)?.isInteractive != false } catch (_: Exception) { true }

    /** Main thread. Screen receiver while app triggers exist; poll only while the screen is on and usage access is granted. */
    private fun updatePolling() {
        if (!wantApps) {
            if (polling) EventLog.add(ctx, "USAGE_POLL", "state" to "off")
            stopPolling()
            screenReceiver?.let { try { svc.unregisterReceiver(it) } catch (_: Exception) {} }
            screenReceiver = null; tracker = null
            return
        }
        if (screenReceiver == null) {
            val r = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = updatePolling() }
            val f = IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) }
            try {
                if (Build.VERSION.SDK_INT >= 33) svc.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED) else svc.registerReceiver(r, f)
                screenReceiver = r
            } catch (_: Exception) {}
        }
        if (!NeedAccess.usageAccess(ctx)) {
            stopPolling()
            if (!noAccessLogged) { noAccessLogged = true; EventLog.add(ctx, "USAGE_POLL", "state" to "no_access") }
            // Never granted silently: usage access (every app's usage history) waits for Setup › More "Allow for me".
            if (!accessNeededLogged) { accessNeededLogged = true; EventLog.add(ctx, "USAGE_ACCESS_NEEDED") }
            return
        }
        noAccessLogged = false
        val on = interactive()
        if (on && !polling) {
            polling = true; gen++
            lastChangeAt = SystemClock.elapsedRealtime() // screen on: poll fast at first
            EventLog.add(ctx, "USAGE_POLL", "state" to "on")
            main.removeCallbacksAndMessages(pollToken)
            schedule(gen, 0L)
        } else if (!on && polling) {
            stopPolling()
            EventLog.add(ctx, "USAGE_POLL", "state" to "paused")
        }
    }

    private fun stopPolling() { polling = false; gen++; main.removeCallbacksAndMessages(pollToken) }

    private fun schedule(g: Int, delay: Long) {
        main.postAtTime({ if (g == gen && polling) try { USAGE_EXEC.execute { tick(g) } } catch (_: Exception) {} },
            pollToken, SystemClock.uptimeMillis() + delay)
    }

    /** USAGE_EXEC only. A tick from an older generation (screen off→on while it was queued) does nothing. */
    private fun tick(g: Int) {
        if (g != gen || !polling) return
        try { if (queryUsage()) lastChangeAt = SystemClock.elapsedRealtime() } catch (_: Exception) {}
        val idle = SystemClock.elapsedRealtime() - lastChangeAt >= IDLE_AFTER_MS
        main.post { if (g == gen && polling) schedule(g, if (idle) POLL_IDLE_MS else POLL_MS) }
    }

    /** USAGE_EXEC only (one thread, so ticks never overlap). Returns true when the foreground app changed. */
    private fun queryUsage(): Boolean {
        val usm = svc.getSystemService(UsageStatsManager::class.java) ?: return false
        val now = System.currentTimeMillis()
        val e = UsageEvents.Event()
        var tr = tracker
        if (tr == null) { // prime from the last 10 minutes without firing
            tr = ForegroundTracker()
            val ev = usm.queryEvents(now - 10 * 60_000L, now) ?: return false
            var last: String? = null
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e)
                if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) { last = e.packageName; lastTs = maxOf(lastTs, e.timeStamp) }
            }
            tr.prime(last); tracker = tr; lastQuery = now
            return false
        }
        val ev = usm.queryEvents(maxOf(lastQuery - 2000L, now - 60_000L), now) ?: return false
        lastQuery = now
        val want = HashMap<String, MutableSet<String>>() // type → packages some enabled macro watches
        for (type in APP_TYPES) for (t in TriggerHub.enabledTriggers(type)) t.params["app"]?.trim()?.takeIf { it.isNotEmpty() }?.let {
            want.getOrPut(type) { HashSet() }.add(it.lowercase(java.util.Locale.US))
        }
        var changed = false
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e)
            if (e.timeStamp <= lastTs) continue
            if (e.eventType != UsageEvents.Event.ACTIVITY_RESUMED) continue
            lastTs = e.timeStamp
            val switches = tr.onEvent(ForegroundTracker.RESUMED, e.packageName)
            if (switches.isNotEmpty()) changed = true
            for ((type, pkg) in switches) {
                if (want[type]?.contains(pkg.lowercase(java.util.Locale.US)) != true) continue
                val label = try { svc.packageManager.getApplicationLabel(svc.packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
                EventLog.add(ctx, "APP_SWITCH", "type" to type, "app" to pkg)
                Engine.fire(ctx, type, mapOf("app" to pkg, "label" to label))
            }
        }
        return changed
    }

    companion object {
        /** Poll interval right after the screen comes on or the foreground app changes … */
        const val POLL_MS = 2000L
        /** … and after [IDLE_AFTER_MS] without an app change. */
        const val POLL_IDLE_MS = 5000L
        const val IDLE_AFTER_MS = 60_000L
        private val APP_TYPES = listOf("app_opened", "app_closed")

        /** One worker thread (started on demand, gone after 30 s idle) so usage ticks run strictly one at a time. */
        private val USAGE_EXEC = ThreadPoolExecutor(0, 1, 30L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>(),
            ThreadFactory { r -> Thread(r, "fastmoor-usage").apply { isDaemon = true } })
    }
}
