package com.lulabs.fastmoor

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.engine.NeedAccess

/**
 * Notification listener for the `notification_received` trigger. Android binds it once the user grants notification
 * access (Setup, or self-ADB `cmd notification allow_listener com.lulabs.fastmoor/com.lulabs.fastmoor.NotifListener`).
 * P2Hub asks it to unbind while no enabled macro uses the trigger, and to rebind when one does. Ignores Fastmoor's own
 * notifications, group summaries and re-posts with unchanged text. EVT: NOTIF_LISTENER state=… (no per-notification line; matches show as the Runner TRIGGER line)
 * (title/text are not logged).
 */
class NotifListener : NotificationListenerService() {
    companion object {
        @Volatile var connected = false
            private set
        @Volatile private var instance: NotifListener? = null
        @Volatile private var wanted = false
        /** Notifications seen since the process started (in memory only; not logged per notification). */
        @Volatile var seen = 0L
            private set

        fun component(ctx: Context) = ComponentName(ctx, NotifListener::class.java)
        fun flat(ctx: Context): String = component(ctx).flattenToString()

        /** Bind while [want] (and access is granted), unbind otherwise. */
        fun sync(ctx: Context, want: Boolean) {
            wanted = want
            if (want && !connected && NeedAccess.notifAccess(ctx)) {
                try { requestRebind(component(ctx)) } catch (_: Exception) {}
            } else if (!want && connected) {
                try { instance?.requestUnbind() } catch (_: Exception) {}
            }
        }
    }

    private val lastText = object : LinkedHashMap<String, Int>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Int>?) = size > 200
    }

    override fun onListenerConnected() {
        connected = true; instance = this
        EventLog.add(this, "NOTIF_LISTENER", "state" to "connected")
        val need = try { Engine.macros(this).any { m -> m.enabled && m.triggers.any { it.type == "notification_received" } } } catch (_: Exception) { true }
        wanted = need
        if (!need) try { requestUnbind() } catch (_: Exception) {}
    }

    override fun onListenerDisconnected() {
        connected = false; if (instance === this) instance = null
        EventLog.add(this, "NOTIF_LISTENER", "state" to "disconnected")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val s = sbn ?: return
        if (!wanted || s.packageName == packageName) return
        val n = s.notification ?: return
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        val ex = n.extras
        val title = ex?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (ex?.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex?.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        val h = (title + "\u0000" + text).hashCode()
        synchronized(lastText) {
            if (lastText[s.key] == h) return
            lastText[s.key] = h
        }
        val label = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(s.packageName, 0)).toString()
        } catch (_: Exception) { s.packageName }
        // No per-notification log line (review P1): it evicted the run history; Runner's TRIGGER line records matches.
        seen++
        Engine.fire(applicationContext, "notification_received", mapOf("app" to s.packageName, "label" to label,
            "title" to title.take(500), "text" to text.take(2000), "ongoing" to s.isOngoing.toString()))
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn?.key?.let { k -> synchronized(lastText) { lastText.remove(k) } }
    }
}
