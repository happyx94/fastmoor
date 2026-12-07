package com.lulabs.fastmoor.core

import android.content.BroadcastReceiver
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Background executors. [adb] is single-threaded so self-ADB operations never overlap. */
object Bg {
    val adb: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "fastmoor-adb").apply { isDaemon = true } }
    val io: ExecutorService = Executors.newCachedThreadPool { r -> Thread(r, "fastmoor-io").apply { isDaemon = true } }

    /** Run [block] on [exec] while keeping a receiver's goAsync() result alive. */
    fun receiver(pending: BroadcastReceiver.PendingResult?, exec: ExecutorService = adb, block: () -> Unit) {
        exec.execute {
            try { block() } catch (t: Throwable) { android.util.Log.e(EventLog.TAG, "bg task failed", t) } finally { try { pending?.finish() } catch (_: Exception) {} }
        }
    }
}
