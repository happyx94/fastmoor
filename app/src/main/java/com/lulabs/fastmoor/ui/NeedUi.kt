package com.lulabs.fastmoor.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.View
import com.lulabs.fastmoor.FastmoorAccessibilityService
import com.lulabs.fastmoor.engine.Need
import com.lulabs.fastmoor.engine.NeedAccess
import com.lulabs.fastmoor.engine.NeedInfo

/**
 * One place for what each [Need] looks like in the UI (badges in pickers, the editor and the parameter form) and
 * whether it's granted right now. Phase-2 checks are cheap and main-thread safe. Keep the `when`s exhaustive: a new
 * Need value must be added here (the compiler enforces it).
 */
internal object NeedUi {
    /** The triggers lane's notification listener (root NotifListener.kt). */
    fun notifListener(ctx: Context): ComponentName = com.lulabs.fastmoor.NotifListener.component(ctx)

    private fun has(ctx: Context, perm: String) = ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    fun runtime(n: Need): List<String> = NeedInfo.runtimePermissions(n, Build.VERSION.SDK_INT)

    // Triggers-lane needs: one source of truth, engine/P2Needs.kt NeedAccess (the engine gates on the same checks).
    fun usageGranted(ctx: Context): Boolean = NeedAccess.usageAccess(ctx)

    fun notifAccessGranted(ctx: Context): Boolean = NeedAccess.notifAccess(ctx)

    fun a11yOn(ctx: Context): Boolean = FastmoorAccessibilityService.running || FastmoorAccessibilityService.enabledInSettings(ctx)

    /** null = NFC hardware missing. */
    fun nfcOn(ctx: Context): Boolean? = if (!NeedAccess.hasNfc(ctx)) null else NeedAccess.nfcOn(ctx)

    /**
     * Granted right now? null = informational only (no live check; shown as a neutral "Uses …" badge).
     * [snap] supplies the phase-1 pairing / permission state.
     */
    fun granted(ctx: Context, n: Need, snap: StatusModel.Snap?): Boolean? = when (n) {
        Need.ADB -> snap?.paired == true
        Need.WRITE_SECURE_SETTINGS -> snap?.perm == true
        Need.NOTIFICATIONS, Need.EXACT_ALARM, Need.LOCATION, Need.NOTIF_POLICY, Need.CAMERA_TORCH -> null
        Need.ACCESSIBILITY -> a11yOn(ctx)
        Need.NOTIF_ACCESS, Need.USAGE_ACCESS, Need.BLUETOOTH, Need.SMS, Need.PHONE, Need.BACKGROUND_LOCATION, Need.NFC,
        Need.WEBHOOK -> NeedAccess.granted(ctx, n) == true // PHONE = READ_PHONE_STATE (call log optional); WEBHOOK = switch on
    }

    /** Badge label. [long] adds where to fix it ("(Setup)"). */
    fun label(n: Need, long: Boolean): String {
        val base = when (n) {
            Need.ADB, Need.WRITE_SECURE_SETTINGS, Need.NOTIFICATIONS, Need.EXACT_ALARM, Need.LOCATION, Need.NOTIF_POLICY, Need.CAMERA_TORCH,
            Need.NOTIF_ACCESS, Need.USAGE_ACCESS, Need.BLUETOOTH, Need.SMS, Need.PHONE, Need.BACKGROUND_LOCATION, Need.NFC, Need.WEBHOOK -> NeedInfo.label(n)
            Need.ACCESSIBILITY -> "Needs accessibility"
        }
        return if (long && n != Need.NOTIFICATIONS && n != Need.EXACT_ALARM && n != Need.CAMERA_TORCH && n != Need.LOCATION && n != Need.NOTIF_POLICY) "$base (Setup)" else base
    }

    fun tone(n: Need): Tone = when (n) {
        Need.WRITE_SECURE_SETTINGS -> Tone.BAD
        Need.ADB, Need.ACCESSIBILITY, Need.NOTIF_ACCESS, Need.USAGE_ACCESS, Need.BLUETOOTH, Need.SMS, Need.PHONE,
        Need.BACKGROUND_LOCATION, Need.NFC, Need.WEBHOOK -> Tone.WARN
        Need.NOTIFICATIONS, Need.EXACT_ALARM, Need.LOCATION, Need.NOTIF_POLICY, Need.CAMERA_TORCH -> Tone.NEUTRAL
    }

    /** Badge for the parameter form: missing needs always; informational ones too. null when granted. */
    fun formBadge(u: Ui, ctx: Context, n: Need, snap: StatusModel.Snap?): View? {
        val g = granted(ctx, n, snap)
        if (g == true) return null
        return u.badge(label(n, long = g == false), tone(n))
    }

    /** Compact badge for picker / editor rows: only for needs that are checkable and missing. */
    fun rowBadge(u: Ui, ctx: Context, n: Need, snap: StatusModel.Snap): View? =
        if (granted(ctx, n, snap) == false) u.badge(label(n, long = false), tone(n)) else null

    /** Phase-2 needs shown in Setup › More permissions and on the Status page. */
    val EXTRA: List<Need> = listOf(Need.ACCESSIBILITY, Need.NOTIF_ACCESS, Need.USAGE_ACCESS, Need.BLUETOOTH, Need.SMS, Need.PHONE,
        Need.BACKGROUND_LOCATION, Need.NFC, Need.WEBHOOK)

    /** Row title for a need (Status page). */
    fun title(n: Need): String = when (n) {
        Need.ADB -> "Pairing"
        Need.WRITE_SECURE_SETTINGS -> "Permission to change system settings"
        Need.NOTIFICATIONS -> "Notifications"
        Need.EXACT_ALARM -> "Exact alarms"
        Need.LOCATION -> "Location"
        Need.NOTIF_POLICY -> "Do Not Disturb access"
        Need.CAMERA_TORCH -> "Flashlight"
        Need.ACCESSIBILITY -> "Accessibility service"
        Need.NOTIF_ACCESS -> "Notification access"
        Need.USAGE_ACCESS -> "Usage access"
        Need.BLUETOOTH -> "Bluetooth"
        Need.SMS -> "Texts"
        Need.PHONE -> "Calls"
        Need.BACKGROUND_LOCATION -> "Location all the time"
        Need.NFC -> "NFC"
        Need.WEBHOOK -> "Webhook server"
    }

    /** Needs used by the user's enabled macros (any trigger, condition or action). */
    fun usedByEnabled(ctx: Context): Set<Need> = try {
        com.lulabs.fastmoor.engine.Engine.macros(ctx).filter { it.enabled }.flatMap { m ->
            m.triggers.mapNotNull { com.lulabs.fastmoor.engine.Registry.find(com.lulabs.fastmoor.engine.Kind.TRIGGER, it.type) } +
                m.conds.mapNotNull { com.lulabs.fastmoor.engine.Registry.find(com.lulabs.fastmoor.engine.Kind.CONSTRAINT, it.type) } +
                m.steps.mapNotNull { com.lulabs.fastmoor.engine.Registry.find(com.lulabs.fastmoor.engine.Kind.ACTION, it.type) }
        }.flatMap { it.needs }.toSet()
    } catch (_: Exception) { emptySet() }

    // ---------- intents ----------

    fun appDetails(ctx: Context) = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))

    fun accessibilitySettings(): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

    /** Fastmoor's own page in Notification access when the phone supports it (Android 11+), else the list. */
    fun notifAccessIntent(ctx: Context): Intent =
        if (Build.VERSION.SDK_INT >= 30) Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, notifListener(ctx).flattenToString())
        else Intent(NeedInfo.settingsAction(Need.NOTIF_ACCESS) ?: Settings.ACTION_SETTINGS)

    fun notifAccessList(): Intent = Intent(NeedInfo.settingsAction(Need.NOTIF_ACCESS) ?: Settings.ACTION_SETTINGS)

    fun usageIntent(ctx: Context): Intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:${ctx.packageName}"))

    fun usageList(): Intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)

    fun nfcIntent(): Intent = Intent(NeedInfo.settingsAction(Need.NFC) ?: Settings.ACTION_WIRELESS_SETTINGS)
}

/** Highest Registry phase the pickers show. Phase 2 = notification/app/NFC/Bluetooth/… triggers + speak/tiles/widgets/screen actions. */
internal const val UI_PHASE = 2
