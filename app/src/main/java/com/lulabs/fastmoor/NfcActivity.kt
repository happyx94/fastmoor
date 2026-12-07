package com.lulabs.fastmoor

import android.app.Activity
import android.content.Intent
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.nfc.tech.MifareUltralight
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.nfc.tech.NfcA
import android.nfc.tech.NfcB
import android.nfc.tech.NfcF
import android.nfc.tech.NfcV
import android.nfc.tech.TagTechnology
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.engine.NfcText

/**
 * Invisible activity for the `nfc_tag` trigger (TAG / TECH / NDEF_DISCOVERED). Enabled by P2Hub only while an enabled
 * macro uses the trigger. Logs `EVT NFC_TAG id=<hex> tech=… ndef=<bool>` so users can copy a tag's ID, fires the trigger,
 * and finishes at once.
 */
class NfcActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
        finish()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handle(intent)
        finish()
    }

    private fun handle(i: Intent?) {
        if (i == null) return
        val a = i.action
        if (a != NfcAdapter.ACTION_TAG_DISCOVERED && a != NfcAdapter.ACTION_TECH_DISCOVERED && a != NfcAdapter.ACTION_NDEF_DISCOVERED) return
        val tag: Tag? = try {
            if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
            else @Suppress("DEPRECATION") i.getParcelableExtra(NfcAdapter.EXTRA_TAG)
        } catch (_: Exception) { null }
        if (tag == null) { // only the NFC service delivers a Tag; a bare intent from another app is ignored
            EventLog.add(this, "NFC_TAG_IGNORED", "reason" to "no_tag")
            return
        }
        val id = NfcText.hex(tag.id ?: i.getByteArrayExtra(NfcAdapter.EXTRA_ID))
        val tech = tag.techList?.joinToString(",") { it.substringAfterLast('.') }.orEmpty()
        val app = applicationContext
        // Review P1: android.nfc.Tag is publicly parcelable, so another app can forge one. A forged ("mock") tag has no
        // tag service behind it and connect() throws; a real tag that is still in the field connects. Off the main thread,
        // NDEF is read from the live tag when possible (falling back to the intent's message only after a live connect).
        // A forged intent while NFC is off, or with the screen off (the phone doesn't poll for tags then), is ignored too.
        val nfcOn = try { NfcAdapter.getDefaultAdapter(app)?.isEnabled == true } catch (_: Exception) { false }
        val awake = try { (getSystemService(POWER_SERVICE) as android.os.PowerManager).isInteractive } catch (_: Exception) { true }
        if (!nfcOn || !awake) { EventLog.add(this, "NFC_TAG_IGNORED", "reason" to if (!nfcOn) "nfc_off" else "screen_off"); return }
        Bg.io.execute {
            val live = liveCheck(tag)
            if (live == null) {
                EventLog.add(app, "NFC_TAG_IGNORED", "reason" to "not_live", "tech" to tech)
                return@execute
            }
            val text = live.ifEmpty { null } ?: ndefText(i)
            EventLog.add(app, "NFC_TAG", "id" to id, "tech" to tech, "ndef" to (text != null))
            Engine.fire(app, "nfc_tag", mapOf("tag_id" to id, "text" to (text ?: ""), "tech" to tech))
        }
    }

    /** Null when the tag can't be connected (forged or already gone); otherwise the live NDEF text, or "" when none. */
    private fun liveCheck(tag: Tag): String? {
        val ndef = try { Ndef.get(tag) } catch (_: Exception) { null }
        if (ndef != null) {
            return try {
                ndef.connect()
                val msg = try { ndef.ndefMessage } catch (_: Exception) { null }
                (msg?.let { firstText(it) } ?: "")
            } catch (_: Exception) { null } finally { try { ndef.close() } catch (_: Exception) {} }
        }
        val tech: TagTechnology = try {
            NfcA.get(tag) ?: IsoDep.get(tag) ?: NfcB.get(tag) ?: NfcF.get(tag) ?: NfcV.get(tag) ?: MifareUltralight.get(tag) ?: NdefFormatable.get(tag)
        } catch (_: Exception) { null } ?: return null
        return try { tech.connect(); "" } catch (_: Exception) { null } finally { try { tech.close() } catch (_: Exception) {} }
    }

    /** First text / URI / text-MIME record of the first NDEF message, or null. */
    private fun ndefText(i: Intent): String? {
        val raw: Array<out Parcelable>? = try {
            if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES, NdefMessage::class.java)
            else @Suppress("DEPRECATION") i.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES)
        } catch (_: Exception) { null }
        val msg = raw?.firstOrNull() as? NdefMessage ?: return null
        return firstText(msg)
    }

    private fun firstText(msg: NdefMessage): String? {
        for (r in msg.records) {
            val t = try {
                when {
                    r.tnf == NdefRecord.TNF_WELL_KNOWN && r.type.contentEquals(NdefRecord.RTD_TEXT) -> NfcText.text(r.payload)
                    r.tnf == NdefRecord.TNF_WELL_KNOWN && r.type.contentEquals(NdefRecord.RTD_URI) -> r.toUri()?.toString()
                    r.tnf == NdefRecord.TNF_ABSOLUTE_URI -> r.toUri()?.toString()
                    r.tnf == NdefRecord.TNF_MIME_MEDIA && String(r.type, Charsets.US_ASCII).startsWith("text/") -> String(r.payload, Charsets.UTF_8)
                    else -> null
                }
            } catch (_: Exception) { null }
            if (t != null) return t.take(1000)
        }
        return null
    }
}
