package com.lulabs.fastmoor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.lulabs.fastmoor.adb.SelfAdb
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.keeper.Keeper

/**
 * No-computer pairing (Shizuku-style): watches for this phone's "Pair device with pairing code" service via NSD,
 * then asks for the 6-digit code in a notification reply so the user never leaves the Settings dialog.
 * On success it self-grants WRITE_SECURE_SETTINGS over the new self-ADB link.
 */
class PairingService : Service() {
    companion object {
        const val CH = "pairing"
        const val NOTIF = 3001
        const val ACTION_START = "com.lulabs.fastmoor.pairing.START"
        const val ACTION_STOP = "com.lulabs.fastmoor.pairing.STOP"
        const val ACTION_DONE = "com.lulabs.fastmoor.pairing.DONE"
        const val EXTRA_TITLE = "title"
        const val EXTRA_TEXT = "text"
        const val ACTION_PAIR_REPLY = "com.lulabs.fastmoor.action.PAIR_REPLY"
        const val KEY_CODE = "code"
        const val EXTRA_PORT = "port"
        private const val WAIT_MS = 5 * 60 * 1000L
        @Volatile var running = false
        @Volatile private var generation = 0

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, PairingService::class.java).setAction(ACTION_START))
        }

        fun stop(ctx: Context) {
            try { ctx.startService(Intent(ctx, PairingService::class.java).setAction(ACTION_STOP)) } catch (_: Exception) {}
        }

        /**
         * Remove the code-entry prompt (id [NOTIF]). After a successful reply it used to stay in the shade, still holding
         * the typed code, until swiped away (found in 0.1.1 real-phone testing): cancel it explicitly once the service has left the foreground.
         */
        fun clearPrompt(ctx: Context) {
            try { ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF) } catch (_: Exception) {}
        }

        fun channel(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CH) == null)
                nm.createNotificationChannel(NotificationChannel(CH, "Pairing", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Enter the Wireless debugging pairing code without leaving Settings"
                })
        }

        fun base(ctx: Context, title: String, text: String): Notification.Builder {
            channel(ctx)
            return Notification.Builder(ctx, CH).setSmallIcon(R.drawable.ic_stat_fastmoor).setContentTitle(title)
                .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text)).setOnlyAlertOnce(false)
                .setContentIntent(PendingIntent.getActivity(ctx, 10, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE))
        }

        /**
         * (Re)post the code-entry notification (id [NOTIF], replaces the "waiting" one and clears the reply spinner).
         * [port] null = discover the pairing port again when the code arrives (the old one closes after a wrong code).
         */
        fun codePrompt(ctx: Context, port: Int?, title: String, text: String) {
            val stopPi = PendingIntent.getService(ctx, 11, Intent(ctx, PairingService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
            val reply = RemoteInput.Builder(KEY_CODE).setLabel("6-digit pairing code").build()
            val i = Intent(ACTION_PAIR_REPLY).setClass(ctx, InternalReceiver::class.java)
            if (port != null) i.putExtra(EXTRA_PORT, port)
            val replyPi = PendingIntent.getBroadcast(ctx, 13, i, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n = base(ctx, title, text)
                .addAction(Notification.Action.Builder(null, "Enter code", replyPi).addRemoteInput(reply).build())
                .addAction(Notification.Action.Builder(null, "Cancel", stopPi).build())
                .setOngoing(true).build()
            try { ctx.getSystemService(NotificationManager::class.java)?.notify(NOTIF, n) } catch (_: SecurityException) {}
        }

        /** Final (non-foreground) result notification. */
        fun result(ctx: Context, ok: Boolean, text: String) {
            val n = base(ctx, if (ok) "Fastmoor is paired" else "Pairing didn't work", text).setAutoCancel(true).build()
            try { ctx.getSystemService(NotificationManager::class.java)?.notify(NOTIF + 1, n) } catch (_: SecurityException) {}
        }

        /**
         * 0.2.1 (seen in device testing): replace the code-entry prompt IN PLACE (same id [NOTIF]) with a plain card: no
         * reply field, not ongoing, no new alert. In an open shade SystemUI keeps a just-replied notification on screen
         * after a cancel (it showed a dead code field for ~30 s on HyperOS), but it applies an update at once.
         */
        fun resolvePrompt(ctx: Context, ok: Boolean, title: String, text: String) {
            val b = base(ctx, title, text).setOnlyAlertOnce(true).setAutoCancel(true).setOngoing(false)
            if (!ok) b.setTimeoutAfter(60_000L)
            try { ctx.getSystemService(NotificationManager::class.java)?.notify(NOTIF, b.build()) } catch (_: SecurityException) {}
        }

        /**
         * Paired: leave the foreground but KEEP notification [NOTIF] (detach), then re-post the result on it so it is a
         * normal, swipeable card. No cancel happens, so nothing lingers in an open shade.
         */
        fun done(ctx: Context, title: String, text: String) {
            val i = Intent(ctx, PairingService::class.java).setAction(ACTION_DONE).putExtra(EXTRA_TITLE, title).putExtra(EXTRA_TEXT, text)
            try { ctx.startService(i) } catch (_: Exception) { resolvePrompt(ctx, true, title, text) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { finish(); return START_NOT_STICKY }
            ACTION_DONE -> {
                finishKeepNotification(intent.getStringExtra(EXTRA_TITLE) ?: "Fastmoor is paired", intent.getStringExtra(EXTRA_TEXT) ?: "")
                return START_NOT_STICKY
            }
            else -> begin()
        }
        return START_NOT_STICKY
    }

    private fun fg(n: Notification) {
        if (android.os.Build.VERSION.SDK_INT >= 34) startForeground(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIF, n)
    }

    private fun begin() {
        val ctx = applicationContext
        val stopPi = PendingIntent.getService(ctx, 11, Intent(ctx, PairingService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val openPi = PendingIntent.getActivity(ctx, 12, Keeper.devSettingsIntent(), PendingIntent.FLAG_IMMUTABLE)
        fg(base(ctx, "Pair Fastmoor with this phone",
            "1) Open Developer options › Wireless debugging (turn it on). 2) Tap “Pair device with pairing code”. 3) Come back to this notification and type the 6-digit code.")
            .addAction(Notification.Action.Builder(null, "Open Wireless debugging", openPi).build())
            .addAction(Notification.Action.Builder(null, "Cancel", stopPi).build())
            .setOngoing(true).build())
        if (running) return
        running = true
        val gen = ++generation
        EventLog.add(ctx, "PAIRING_WAIT")
        Bg.io.execute {
            val deadline = System.currentTimeMillis() + WAIT_MS
            var port: Int? = null
            while (running && gen == generation && System.currentTimeMillis() < deadline && port == null) {
                port = SelfAdb.discoverPort(ctx, SelfAdb.TYPE_PAIRING, 5000)
            }
            if (!running || gen != generation) return@execute
            if (port == null) {
                EventLog.add(ctx, "PAIR_FAIL", "reason" to "pairing_dialog_not_found")
                result(ctx, false, "Didn't see the pairing dialog within 5 minutes. Open Fastmoor and try again.")
                finish(); return@execute
            }
            EventLog.add(ctx, "PAIRING_SERVICE_FOUND", "port" to port)
            codePrompt(ctx, port, "Pairing dialog found", "Type the 6-digit code shown in Settings.")
        }
    }

    private fun finish() {
        running = false
        generation++
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        clearPrompt(applicationContext)
        stopSelf()
    }

    /** Success path (0.2.1): detach instead of remove, then re-post the result on the same id with plain flags. */
    private fun finishKeepNotification(title: String, text: String) {
        running = false
        generation++
        try { stopForeground(STOP_FOREGROUND_DETACH) } catch (_: Exception) {}
        resolvePrompt(applicationContext, true, title, text)
        stopSelf()
    }
}

/** Non-exported receiver for notification actions (pairing-code reply, "Ask again"). */
class InternalReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        Engine.init(ctx)
        when (intent.action) {
            Keeper.ACTION_ASK_AGAIN -> {
                val p = goAsync()
                Bg.receiver(p) { Keeper.ensure(ctx, "ask_again", force = true) }
            }
            PairingService.ACTION_PAIR_REPLY -> {
                val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(PairingService.KEY_CODE)?.toString() ?: return
                val port = intent.getIntExtra(PairingService.EXTRA_PORT, 0).takeIf { it > 0 }
                val p = goAsync()
                Bg.receiver(p) {
                    val r = SelfAdb.pair(ctx, code, port)
                    if (r.ok) {
                        // 0.2.1: swap the code field out at once (an update shows even in an open shade; a cancel didn't).
                        PairingService.resolvePrompt(ctx, true, "Paired", "Paired. Finishing setup…")
                        EventLog.add(ctx, "PAIR_PROMPT_REPLACED")
                        val g = if (SelfAdb.hasWriteSecureSettings(ctx)) SelfAdb.Result(true, "already granted") else SelfAdb.grantSelf(ctx)
                        PairingService.done(ctx, "Fastmoor is paired", if (g.ok) "Paired, and Fastmoor now has the permission it needs. You can close Settings."
                            else "Paired, but the permission grant failed: ${g.message}. Open Fastmoor › Setup.")
                        Engine.fire(ctx, "adb_wifi_off", mapOf("source" to "paired"))
                    } else {
                        // Keep the service alive and re-post the code prompt (clears the reply spinner). Settings closes the
                        // old pairing port after a failed attempt, so look for the current one; if none is up yet, the
                        // next reply discovers it.
                        EventLog.add(ctx, "PAIR_RETRY_PROMPT", "reason" to r.message.take(80))
                        if (PairingService.running) {
                            val np = try { SelfAdb.discoverPort(ctx, SelfAdb.TYPE_PAIRING, 4000) } catch (_: Exception) { null }
                            PairingService.codePrompt(ctx, np, "That didn't work — try again",
                                "${r.message.trimEnd('.')}. If the Settings dialog closed, tap “Pair device with pairing code” again, then type the new code here.")
                        } else PairingService.result(ctx, false, r.message)
                    }
                }
            }
        }
    }
}
