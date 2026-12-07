package com.lulabs.fastmoor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.engine.NetWatch
import com.lulabs.fastmoor.engine.Runner

/**
 * Target of ConnectivityManager.registerNetworkCallback(request, PendingIntent): wakes us for network changes even after
 * process death. Shares NetWatch's persisted snapshot with the service callback, so a change fires once. Android 12+
 * blocks starting the FGS from here, so matched macros run directly while goAsync keeps the process alive.
 */
class NetReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        Engine.init(ctx) // re-arms; starting the service may be refused here, which is fine
        val pending = goAsync()
        Bg.receiver(pending, Bg.io) {
            Thread.sleep(800) // let the network settle (same 1 s coalescing as the in-process callback)
            Runner.await(NetWatch.checkAndDispatch(ctx, "pending_intent"), 40_000L)
        }
    }
}
