package com.lulabs.fastmoor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.engine.Alarms
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.engine.TriggerHub

/**
 * time_of_day / interval alarms (one per macro trigger). Re-arms the next occurrence first, then runs the macro.
 * Exact alarms may start the specialUse FGS (TriggerHub.refresh tries; a refusal is caught), runs happen either way.
 */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        if (intent.action != Alarms.ACTION) return
        val macroId = intent.getStringExtra(Alarms.EXTRA_MACRO) ?: return
        val idx = intent.getIntExtra(Alarms.EXTRA_IDX, -1)
        val type = intent.getStringExtra(Alarms.EXTRA_TYPE) ?: "interval"
        Engine.init(ctx)
        val pending = goAsync()
        Bg.receiver(pending, Bg.io) {
            if (Alarms.onFired(ctx, macroId, idx, intent.getLongExtra(Alarms.EXTRA_DUE, 0L))) {
                TriggerHub.refresh(ctx) // also restarts the service if it was killed (allowed from an exact alarm)
                Engine.fireAndWait(ctx, type, mapOf("macro_id" to macroId), 40_000L)
            }
        }
    }
}
