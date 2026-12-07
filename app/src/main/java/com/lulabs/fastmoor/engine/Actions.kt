package com.lulabs.fastmoor.engine

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.widget.Toast
import com.lulabs.fastmoor.R
import com.lulabs.fastmoor.adb.SelfAdb
import com.lulabs.fastmoor.core.Prefs
import com.lulabs.fastmoor.keeper.Keeper

/** Device actions (non-ADB) + dispatch to AdbActions / Http / Torch. Runs on the runner pool. */
internal object Actions {
    const val CH_MACRO = "macro"
    private val main = Handler(Looper.getMainLooper())
    private val KEEPER_OK = setOf("ALREADY_ON", "ENABLE_OK", "NO_WIFI", "NOT_READY")
    private val STREAMS = mapOf("media" to AudioManager.STREAM_MUSIC, "ring" to AudioManager.STREAM_RING,
        "notification" to AudioManager.STREAM_NOTIFICATION, "alarm" to AudioManager.STREAM_ALARM, "call" to AudioManager.STREAM_VOICE_CALL)

    fun run(rc: RunCtx, type: String, p: Map<String, String>): Res {
        val ctx = rc.ctx
        return when (type) {
            in AdbActions.TYPES -> AdbActions.run(rc, type, p)
            in MoreActions.TYPES -> MoreActions.run(rc, type, p)
            in P2Actions.TYPES -> P2Actions.run(rc, type, p)
            "launch_app" -> launchApp(ctx, p)
            "notify" -> notify(rc, p["title"] ?: "Fastmoor", p["text"] ?: "")
            "toast" -> toast(ctx, p["text"] ?: "")
            "vibrate" -> vibrate(ctx, p["ms"]?.trim()?.toIntOrNull() ?: 300)
            "volume" -> volume(ctx, p["stream"] ?: "media", p["level"]?.trim()?.toIntOrNull() ?: 50)
            "flashlight" -> Torch.set(ctx, p["state"] ?: "toggle")
            "http" -> Http.run(rc, p)
            "adb_wifi_ensure" -> Keeper.ensure(ctx, rc.trigger).let { Res(it in KEEPER_OK, it) }
            "fixed_port" -> fixedPort(ctx, p)
            else -> Res(false, "unknown action $type")
        }
    }

    private fun fixedPort(ctx: Context, p: Map<String, String>): Res {
        if (p["only_if_enabled"] == "true" && !Prefs.get(ctx).getBoolean(Prefs.FIXED_PORT, false)) return Res(true, "setting_off")
        if (!SelfAdb.isPaired(ctx)) return Res(false, "ADB link down: pair Fastmoor in Setup first")
        val r = try { AdbExec.call(90_000L) { SelfAdb.openFixedPort(ctx) } } catch (e: Exception) { SelfAdb.Result(false, "ADB busy (timed out)") }
        return Res(r.ok, r.message)
    }

    fun ensureChannel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CH_MACRO) == null)
            nm.createNotificationChannel(NotificationChannel(CH_MACRO, "Macro notifications", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Notifications posted by your macros"
            })
    }

    private fun canNotify(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        return ctx.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true
    }

    fun post(ctx: Context, id: Int, title: String, text: String, tap: PendingIntent?): Boolean {
        if (!canNotify(ctx)) return false
        ensureChannel(ctx)
        val n = Notification.Builder(ctx, CH_MACRO).setSmallIcon(R.drawable.ic_stat_fastmoor).setContentTitle(title)
            .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text)).setAutoCancel(true)
            .setContentIntent(tap).build()
        ctx.getSystemService(NotificationManager::class.java)?.notify(id, n)
        return true
    }

    private fun openApp(ctx: Context): PendingIntent? = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.let {
        PendingIntent.getActivity(ctx, 0, it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun notify(rc: RunCtx, title: String, text: String): Res {
        val id = 3000 + Math.floorMod((rc.macro.id + "|" + title).hashCode(), 1000)
        return if (post(rc.ctx, id, title.ifBlank { "Fastmoor" }, text, openApp(rc.ctx))) Res(true) else Res(false, "notifications are off for Fastmoor")
    }

    private fun toast(ctx: Context, text: String): Res {
        if (text.isBlank()) return Res(false, "no text")
        val app = ctx.applicationContext
        main.post { try { Toast.makeText(app, text, if (text.length > 40) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show() } catch (_: Exception) {} }
        return Res(true)
    }

    private fun vibrate(ctx: Context, ms: Int): Res {
        val v: Vibrator? = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator
            else ctx.getSystemService(Vibrator::class.java)
        if (v == null || !v.hasVibrator()) return Res(false, "no vibrator")
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
        v.vibrate(VibrationEffect.createOneShot(ms.coerceIn(10, 5000).toLong(), VibrationEffect.DEFAULT_AMPLITUDE), attrs)
        return Res(true, "${ms}ms")
    }

    private fun volume(ctx: Context, stream: String, level: Int): Res {
        val st = STREAMS[stream] ?: AudioManager.STREAM_MUSIC
        val am = ctx.getSystemService(AudioManager::class.java) ?: return Res(false, "no audio service")
        val max = am.getStreamMaxVolume(st)
        val idx = ShellText.scale(level, max, am.getStreamMinVolume(st))
        return try {
            am.setStreamVolume(st, idx, 0)
            Res(true, "$stream $idx/$max")
        } catch (e: SecurityException) {
            if (!SelfAdb.isPaired(ctx)) return Res(false, "blocked by Do Not Disturb (needs ADB link)")
            val r = AdbExec.shell(ctx, "cmd media_session volume --stream $st --set $idx")
            if (r.ok && !AdbExec.badOutput(r.output)) Res(true, "$stream $idx/$max (adb)") else Res(false, r.output.trim().take(80).ifEmpty { r.message })
        }
    }

    /**
     * Open an app: startActivity when Fastmoor is visible; otherwise `monkey` over self-ADB (background activity starts are
     * blocked on Android 10+); otherwise a "Tap to open" notification.
     */
    private fun launchApp(ctx: Context, p: Map<String, String>): Res {
        val pkg = p["package"]?.trim() ?: ""
        if (!ShellText.validPackage(pkg)) return Res(false, "no app chosen")
        val pm = ctx.packageManager
        val intent = pm.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return Res(false, "$pkg isn't installed or can't be opened")
        if (DeviceState.appInForeground()) {
            try { ctx.startActivity(intent); return Res(true, "opened") } catch (_: Exception) {}
        }
        if (SelfAdb.isPaired(ctx)) {
            val r = AdbExec.shell(ctx, "monkey -p $pkg -c android.intent.category.LAUNCHER 1")
            if (r.ok && r.output.contains("Events injected: 1")) return Res(true, "opened via adb")
        }
        val label = p["label"]?.takeIf { it.isNotBlank() }
            ?: try { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
        val pi = PendingIntent.getActivity(ctx, Math.floorMod(pkg.hashCode(), 100_000), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val posted = post(ctx, 4000 + Math.floorMod(pkg.hashCode(), 1000), "Tap to open $label", "A macro wanted to open $label, but Android blocks apps from opening others in the background.", pi)
        return Res(false, if (posted) "background start blocked; posted Tap to open" else "background start blocked and notifications are off")
    }
}
