package com.lulabs.fastmoor.engine

import android.Manifest
import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Process
import android.provider.Settings
import com.lulabs.fastmoor.NotifListener
import com.lulabs.fastmoor.adb.SelfAdb

/**
 * Live state, Settings intents and self-ADB grants for the phase-2 TRIGGERS-lane needs (the Setup/Status UI of the actions
 * lane calls these; text lives in [NeedInfo]). Everything degrades: a trigger whose need is missing simply never fires.
 */
internal object NeedAccess {
    val NEEDS: Set<Need> = setOf(Need.NOTIF_ACCESS, Need.USAGE_ACCESS, Need.BLUETOOTH, Need.SMS, Need.PHONE,
        Need.BACKGROUND_LOCATION, Need.NFC, Need.WEBHOOK)

    private val SELF_GRANTABLE = setOf(Need.NOTIF_ACCESS, Need.USAGE_ACCESS, Need.BLUETOOTH, Need.SMS, Need.PHONE, Need.BACKGROUND_LOCATION)

    private fun perm(ctx: Context, p: String) = try { ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED } catch (_: Exception) { false }

    fun notifAccess(ctx: Context): Boolean = try {
        ctx.getSystemService(NotificationManager::class.java)?.isNotificationListenerAccessGranted(NotifListener.component(ctx)) == true
    } catch (_: Exception) { false }

    fun usageAccess(ctx: Context): Boolean = try {
        val ao = ctx.getSystemService(AppOpsManager::class.java)
        when (ao?.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)) {
            AppOpsManager.MODE_ALLOWED -> true
            AppOpsManager.MODE_DEFAULT -> perm(ctx, "android.permission.PACKAGE_USAGE_STATS")
            else -> false
        }
    } catch (_: Exception) { false }

    fun hasNfc(ctx: Context): Boolean = try { ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC) } catch (_: Exception) { false }
    fun nfcOn(ctx: Context): Boolean = try { NfcAdapter.getDefaultAdapter(ctx)?.isEnabled == true } catch (_: Exception) { false }

    fun bluetooth(ctx: Context): Boolean = if (Build.VERSION.SDK_INT >= 31) perm(ctx, "android.permission.BLUETOOTH_CONNECT") else true
    fun fineLocation(ctx: Context): Boolean = perm(ctx, Manifest.permission.ACCESS_FINE_LOCATION)
    fun backgroundLocation(ctx: Context): Boolean = fineLocation(ctx) && perm(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    /** Caller numbers for call triggers (optional extra on top of PHONE). */
    fun callLog(ctx: Context): Boolean = perm(ctx, Manifest.permission.READ_CALL_LOG)

    /** Is [n] granted? null when [n] isn't one of this lane's needs. WEBHOOK = the server switch is on. */
    fun granted(ctx: Context, n: Need): Boolean? = when (n) {
        Need.NOTIF_ACCESS -> notifAccess(ctx)
        Need.USAGE_ACCESS -> usageAccess(ctx)
        Need.BLUETOOTH -> bluetooth(ctx)
        Need.SMS -> perm(ctx, Manifest.permission.RECEIVE_SMS)
        Need.PHONE -> perm(ctx, Manifest.permission.READ_PHONE_STATE)
        Need.BACKGROUND_LOCATION -> backgroundLocation(ctx)
        Need.NFC -> nfcOn(ctx)
        Need.WEBHOOK -> Webhook.enabled(ctx)
        else -> null
    }

    /** Settings screen that grants [n] (runtime permissions → Fastmoor's App info page); null for WEBHOOK (in-app switch). */
    fun grantIntent(ctx: Context, n: Need): Intent? {
        val i = when (n) {
            Need.NOTIF_ACCESS -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            Need.USAGE_ACCESS -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            Need.NFC -> Intent(Settings.ACTION_NFC_SETTINGS)
            Need.BLUETOOTH, Need.SMS, Need.PHONE, Need.BACKGROUND_LOCATION ->
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName))
            else -> null
        }
        return i?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Runtime permissions to request from an Activity for [n] (BACKGROUND_LOCATION: request alone, after fine location). */
    fun runtimePermissions(n: Need): List<String> = NeedInfo.runtimePermissions(n, Build.VERSION.SDK_INT)

    fun canSelfGrant(ctx: Context, n: Need): Boolean = n in SELF_GRANTABLE && SelfAdb.isPaired(ctx)

    /** BLOCKING (call on Bg.io): grant [n] over self-ADB, then re-arm triggers. */
    fun selfGrantViaAdb(ctx: Context, n: Need): Res {
        val r = when (n) {
            Need.USAGE_ACCESS -> SelfGrant.usageAccess(ctx)
            Need.NOTIF_ACCESS -> SelfGrant.notificationListener(ctx, NotifListener.flat(ctx))
            Need.BLUETOOTH, Need.SMS -> SelfGrant.runtime(ctx, runtimePermissions(n))
            Need.PHONE -> SelfGrant.runtime(ctx, listOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG))
            Need.BACKGROUND_LOCATION -> SelfGrant.runtime(ctx, listOf(Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION))
            else -> Res(false, "Fastmoor can't grant this one itself")
        }
        if (r.ok) try { TriggerHub.refresh(ctx) } catch (_: Exception) {}
        return r
    }
}
