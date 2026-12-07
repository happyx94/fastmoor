package com.lulabs.fastmoor.engine

import android.content.Context
import com.lulabs.fastmoor.FastmoorService
import com.lulabs.fastmoor.SafetyJob

/**
 * Arms exactly what the enabled macros need: the foreground service (screen/unlock/power/battery/settings/
 * adb_wifi_off/network listeners), the network PendingIntent callback, time alarms, and the periodic SafetyJob.
 * Idempotent and cheap; called after every store change, at init, boot, package replace and from the SafetyJob.
 */
object TriggerHub {
    private val lock = Any()

    fun refresh(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(lock) {
            val enabled = Store.macros().filter { it.enabled }
            val types = enabled.flatMap { m -> m.triggers.map { it.type } }.toSet()
            try { Alarms.sync(app, enabled) } catch (e: Exception) { android.util.Log.e("FastmoorEngine", "alarm sync failed", e) }
            NetWatch.armPendingIntent(app, types.any { it in Coverage.NETWORK_TRIGGERS })
            try { P2Hub.refresh(app, enabled, types) } catch (e: Exception) { android.util.Log.e("FastmoorEngine", "p2 refresh failed", e) } // phase 2 triggers lane
            SafetyJob.schedule(app)
            if (types.any { it in Coverage.SERVICE_TRIGGERS } || P2Hub.needsService(app, types)) FastmoorService.ensure(app, "refresh") else FastmoorService.stop(app)
        }
    }

    /** Trigger types the enabled macros listen for. */
    fun enabledTypes(): Set<String> = Store.macros().filter { it.enabled }.flatMap { m -> m.triggers.map { it.type } }.toSet()

    /** Enabled triggers of one type across enabled macros (service uses this to decide what to register). */
    fun enabledTriggers(type: String): List<Trig> = Store.macros().filter { it.enabled }.flatMap { m -> m.triggers.filter { it.type == type } }
}
