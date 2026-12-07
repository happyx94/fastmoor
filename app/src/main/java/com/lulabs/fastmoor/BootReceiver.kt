package com.lulabs.fastmoor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.engine.DeviceState
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.engine.EnginePrefs
import com.lulabs.fastmoor.engine.NetWatch
import com.lulabs.fastmoor.engine.TriggerHub

/**
 * LOCKED_BOOT_COMPLETED / BOOT_COMPLETED / MY_PACKAGE_REPLACED. Fires "boot" once per boot (LOCKED vs normal deduped by
 * Settings.Global boot_count). On package replace it re-arms, fires app_updated and, if Wireless debugging is off, fires adb_wifi_off
 * (source=package_replaced). Before the first unlock only device-protected storage exists — the store lives there.
 * Boot broadcasts are allowed to start the specialUse foreground service (TriggerHub.refresh does).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        val action = intent.action ?: return
        if (action != Intent.ACTION_LOCKED_BOOT_COMPLETED && action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        EventLog.add(ctx, "BOOT", "action" to action.substringAfterLast('.'))
        val replaced = action == Intent.ACTION_MY_PACKAGE_REPLACED
        val newBoot = !replaced && claimBoot(ctx)
        if (newBoot) { NetWatch.resetBaseline(ctx); PhoneStateReceiver.reset(ctx) } // a call state saved before the reboot is stale
        Engine.init(ctx)
        TriggerHub.refresh(ctx)
        val pending = goAsync()
        Bg.receiver(pending, Bg.io) {
            if (replaced) {
                Engine.fireAndWait(ctx, "app_updated", emptyMap(), 30_000L)
                if (DeviceState.globalInt(ctx, "adb_wifi_enabled", 0) == 0)
                    Engine.fireAndWait(ctx, "adb_wifi_off", mapOf("source" to "package_replaced"), 40_000L)
            } else if (newBoot) {
                Engine.fireAndWait(ctx, "boot", mapOf("action" to action.substringAfterLast('.')), 40_000L)
            }
        }
    }

    /** True the first time this is called for the current boot (boot_count; falls back to the boot wall-clock time). */
    private fun claimBoot(ctx: Context): Boolean {
        synchronized(BootReceiver::class.java) {
        val sp = EnginePrefs.get(ctx)
        val count = try { Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1) } catch (_: Exception) { -1 }
        if (count >= 0) {
            if (sp.getInt("boot_count_fired", -1) == count) return false
            sp.edit().putInt("boot_count_fired", count).commit()
            return true
        }
        val bootedAt = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        val last = sp.getLong("boot_at_fired", 0L)
        if (Math.abs(bootedAt - last) < 120_000L) return false
        sp.edit().putLong("boot_at_fired", bootedAt).commit()
        return true
        }
    }
}
