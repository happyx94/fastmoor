package com.lulabs.fastmoor

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.engine.A11ySetting

/**
 * Fastmoor's accessibility service (phase 2). It only reads the screen when a macro runs tap_text / read_screen /
 * wait_for_text (engine/ActionsP2.kt › Screen). A service has to subscribe to at least one event type, so the config
 * keeps typeWindowStateChanged (Android signals when the app on screen changes); those events are ignored, nothing is
 * recorded.
 * Config: res/xml/fastmoor_accessibility.xml (canRetrieveWindowContent, flagReportViewIds, flagRetrieveInteractiveWindows,
 * canPerformGestures for the tap-its-position fallback only).
 */
class FastmoorAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var instance: FastmoorAccessibilityService? = null
            private set

        fun component(ctx: Context) = ComponentName(ctx.packageName, FastmoorAccessibilityService::class.java.name)

        /** Flattened name as written into Settings.Secure enabled_accessibility_services. */
        fun flat(ctx: Context): String = component(ctx).flattenToString()

        fun enabledInSettings(ctx: Context): Boolean = try {
            A11ySetting.contains(Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), flat(ctx))
        } catch (_: Exception) { false }

        /** The service is bound and usable right now. */
        val running: Boolean get() = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        EventLog.add(this, "A11Y_CONNECTED")
    }

    /** Window-state events arrive because a service must subscribe to something; Fastmoor ignores them and keeps nothing. */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        EventLog.add(this, "A11Y_DISCONNECTED")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }
}
