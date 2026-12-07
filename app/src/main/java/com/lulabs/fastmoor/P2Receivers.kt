package com.lulabs.fastmoor

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.provider.Telephony
import android.telephony.TelephonyManager
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.core.Prefs
import com.lulabs.fastmoor.engine.CallLogic
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.engine.Geofences

/*
 * Phase-2 TRIGGERS-lane manifest receivers. SmsReceiver and PhoneStateReceiver are declared android:enabled="false";
 * P2Hub enables them only while an enabled macro needs them. GeoReceiver receives the proximity-alert PendingIntents.
 */

/** SMS_RECEIVED → `sms_received` (needs RECEIVE_SMS). EVT SMS_RECEIVED senders=… len=… (sender and text not logged). */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val ctx = context.applicationContext
        val msgs = try { Telephony.Sms.Intents.getMessagesFromIntent(intent) } catch (_: Exception) { null }
        if (msgs.isNullOrEmpty()) return
        // One broadcast can carry several messages; multi-part texts share a sender — group by sender.
        val bySender = LinkedHashMap<String, StringBuilder>()
        for (m in msgs) {
            if (m == null) continue
            val from = (m.displayOriginatingAddress ?: m.originatingAddress ?: "").trim()
            bySender.getOrPut(from) { StringBuilder() }.append(m.displayMessageBody ?: m.messageBody ?: "")
        }
        val pending = goAsync()
        Bg.receiver(pending, Bg.io) {
            EventLog.add(ctx, "SMS_RECEIVED", "senders" to bySender.size, "len" to bySender.values.sumOf { it.length })
            val end = System.currentTimeMillis() + 8_000L // one budget for the whole broadcast (receiver time limit)
            for ((from, sb) in bySender) {
                Engine.fireAndWait(ctx, "sms_received", mapOf("from" to from, "text" to sb.toString().take(2000)),
                    maxOf(0L, end - System.currentTimeMillis()))
            }
        }
    }
}

/**
 * PHONE_STATE → `call_incoming` (RINGING) / `call_ended` (back to IDLE, `missed`=true when never answered). Needs
 * READ_PHONE_STATE; the number comes only with READ_CALL_LOG, in which case Android sends each change twice (with and
 * without the number) — the one without waits 1.2 s so the numbered one wins. EVT CALL_STATE state=… prev=…
 */
class PhoneStateReceiver : BroadcastReceiver() {
    companion object {
        private val lock = Any()
        private const val K_STATE = "p2_call_state"
        private const val K_NUMBER = "p2_call_number"

        /** Forget the last call state (component just enabled, or boot): a state saved while disabled is stale. */
        fun reset(ctx: Context) = synchronized(lock) { Prefs.get(ctx).edit().putString(K_STATE, "IDLE").putString(K_NUMBER, "").apply() }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val ctx = context.applicationContext
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        val hasNumber = intent.hasExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
        @Suppress("DEPRECATION") val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)?.trim().orEmpty()
        val callLog = ctx.checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED
        val pending = goAsync()
        Bg.receiver(pending, Bg.io) {
            if (callLog && !hasNumber) Thread.sleep(1200)
            class T(val prev: String, val ev: String?, val num: String, val missed: Boolean)
            val t: T = synchronized(lock) {
                val sp = Prefs.get(ctx)
                val prev = sp.getString(K_STATE, "IDLE") ?: "IDLE"
                if (prev == state) {
                    if (number.isNotEmpty() && state != "IDLE") sp.edit().putString(K_NUMBER, number).apply()
                    null
                } else {
                    val num = number.ifEmpty { sp.getString(K_NUMBER, "") ?: "" }
                    sp.edit().putString(K_STATE, state).putString(K_NUMBER, if (state == "IDLE") "" else num).apply()
                    T(prev, CallLogic.event(prev, state), num, CallLogic.missed(prev, state))
                }
            } ?: return@receiver
            EventLog.add(ctx, "CALL_STATE", "state" to state, "prev" to t.prev, "event" to t.ev)
            when (t.ev) {
                "call_incoming" -> Engine.fireAndWait(ctx, "call_incoming", mapOf("number" to t.num), 8_000L)
                "call_ended" -> Engine.fireAndWait(ctx, "call_ended", mapOf("number" to t.num, "missed" to t.missed.toString()), 8_000L)
            }
        }
    }
}

/** Proximity-alert PendingIntent → `geofence` (targeted at its macro). EVT GEOFENCE event=… macro=… / GEOFENCE_INITIAL. */
class GeoReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Geofences.ACTION) return
        val ctx = context.applicationContext
        val id = Geofences.idOf(intent) ?: return
        val macro = id.substringBefore('/')
        val fence = id.substringAfter('/').substringAfter('/')
        if (!intent.hasExtra(LocationManager.KEY_PROXIMITY_ENTERING)) return
        val entering = intent.getBooleanExtra(LocationManager.KEY_PROXIMITY_ENTERING, false)
        val event = if (entering) "enter" else "exit"
        val d = Geofences.onReport(ctx, id, entering)
        if (!d.fire) {
            EventLog.add(ctx, "GEOFENCE_INITIAL", "macro" to macro, "event" to event, "reason" to d.reason, "state" to d.next.state)
            return
        }
        EventLog.add(ctx, "GEOFENCE", "event" to event, "macro" to macro)
        val pending = goAsync()
        Bg.receiver(pending, Bg.io) {
            Engine.fireAndWait(ctx, "geofence", mapOf("macro_id" to macro, "event" to event, "fence" to fence, "source" to "proximity"), 8_000L)
        }
    }
}
