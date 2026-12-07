package com.lulabs.fastmoor

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.engine.DeviceState
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.engine.NetWatch
import com.lulabs.fastmoor.engine.Runner
import com.lulabs.fastmoor.engine.TriggerHub

/**
 * Periodic safety net (JobScheduler, 15 min, persisted): re-arms triggers (restarting the service if it was killed),
 * catches missed network changes, and if the keeper macro is on while Wireless debugging is off fires adb_wifi_off(source=job).
 */
class SafetyJob : JobService() {
    companion object {
        const val JOB_ID = 7101
        private const val PERIOD_MS = 15 * 60 * 1000L

        /** Schedule once; re-scheduling a pending periodic job would reset its timer, so it's skipped. */
        fun schedule(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            try {
                if (js.getPendingJob(JOB_ID) != null) return
                js.schedule(JobInfo.Builder(JOB_ID, ComponentName(ctx, SafetyJob::class.java)).setPeriodic(PERIOD_MS).setPersisted(true).build())
            } catch (e: Exception) {
                EventLog.add(ctx, "SAFETY_JOB_FAIL", "ex" to (e.message ?: e.javaClass.simpleName))
            }
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        val ctx = applicationContext
        Engine.init(ctx)
        Bg.io.execute {
            try {
                val serviceWasUp = FastmoorService.instance != null
                TriggerHub.refresh(ctx)
                val runs = NetWatch.checkAndDispatch(ctx, "job").toMutableList()
                val adbOff = DeviceState.globalInt(ctx, "adb_wifi_enabled", 0) == 0
                if (Engine.keeperEnabled(ctx) && adbOff) Engine.fireAndWait(ctx, "adb_wifi_off", mapOf("source" to "job"), 40_000L)
                Runner.await(runs, 20_000L)
                // Only log when the service had died (a line every 15 min would flood the 200-entry event log).
                if (!serviceWasUp && TriggerHub.enabledTypes().isNotEmpty())
                    EventLog.add(ctx, "SAFETY_JOB", "service" to (if (FastmoorService.instance != null) "restarted" else "down"), "adbwifi" to (if (adbOff) 0 else 1))
            } catch (t: Throwable) {
                android.util.Log.e(EventLog.TAG, "safety job failed", t)
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true
}
