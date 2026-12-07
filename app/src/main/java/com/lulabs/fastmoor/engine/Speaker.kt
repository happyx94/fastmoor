package com.lulabs.fastmoor.engine

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.lulabs.fastmoor.core.EventLog
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The `speak` action. One shared TextToSpeech, created on first use and shut down after [IDLE_MS] without speech.
 * Called on the runner pool (never the main thread); TTS callbacks arrive on the main/binder threads.
 *
 * Concurrency: `active` only goes up while holding [lock], and [shutdownIfIdle] re-checks it inside [lock], so an
 * idle shutdown can't pull the engine out from under a speak that's starting. Language is engine-wide, so each run
 * sets its language and queues its text under [queueLock] (speak() captures the voice per utterance). Each run tracks
 * its own utterances: cancelling one run only stops the engine when no other run has speech queued, and an utterance
 * that is stopped (interrupted or discarded) fails its run instead of counting as spoken.
 */
internal object Speaker {
    private const val IDLE_MS = 60_000L
    private const val INIT_WAIT_MS = 10_000L
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val queueLock = Any()
    private var tts: TextToSpeech? = null
    private var ready: CountDownLatch? = null
    @Volatile private var status = TextToSpeech.ERROR
    /** utterance id → the run it belongs to; removed when the engine reports it done / failed / stopped. */
    private val byUtt = ConcurrentHashMap<String, Utterances>()
    private val active = AtomicInteger()
    private val seq = AtomicInteger()
    private val release = Runnable { shutdownIfIdle() }

    /** One speak call's utterances: [done] opens when all of them finished, or at once when one is stopped. */
    private class Utterances(n: Int) {
        val done = CountDownLatch(1)
        val left = AtomicInteger(n)
        @Volatile var error = false
        @Volatile var stopped = false
    }

    /** True when some text-to-speech engine is installed (needs the TTS_SERVICE `<queries>` entry on Android 11+). */
    fun hasEngine(ctx: Context): Boolean = try {
        ctx.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0).isNotEmpty()
    } catch (_: Exception) { false }

    fun speak(rc: RunCtx, p: Map<String, String>): Res {
        val ctx = rc.ctx.applicationContext
        val max = try { TextToSpeech.getMaxSpeechInputLength() } catch (_: Throwable) { 4000 }
        val parts = SpeechText.chunks(p["text"], max - 1)
        if (parts.isEmpty()) return Res(false, "no text")
        val lang = p["language"]?.trim()?.replace('_', '-') ?: ""
        if (!SpeechText.validTag(lang)) return Res(false, "bad language tag “$lang”")
        if (!hasEngine(ctx)) return Res(false, "no text-to-speech engine")
        synchronized(lock) { active.incrementAndGet() }
        main.removeCallbacks(release)
        try {
            val t = obtain(ctx) ?: return Res(false, "no text-to-speech engine")
            val wait = p["wait"] != "false"
            val run = "u" + seq.incrementAndGet()
            val u = Utterances(parts.size)
            var queued = 0
            synchronized(queueLock) {
                val langRes = setLanguage(t, lang)
                if (langRes != null) return langRes
                parts.forEachIndexed { i, s ->
                    val id = "$run-$i"
                    byUtt[id] = u // before speak(): the engine can report back at once
                    val ok = try { t.speak(s, TextToSpeech.QUEUE_ADD, Bundle(), id) == TextToSpeech.SUCCESS } catch (_: Exception) { false }
                    if (ok) queued++
                    else if (byUtt.remove(id) != null) { u.error = true; if (u.left.decrementAndGet() <= 0) u.done.countDown() }
                }
            }
            if (queued == 0) return Res(false, "the speech engine refused the text")
            val chars = parts.sumOf { it.length }
            if (!wait) return Res(true, "speaking $chars chars")
            val end = System.currentTimeMillis() + SpeechText.waitMs(chars)
            while (true) {
                if (rc.cancel.get()) { cancelRun(t, u); return Res(false, "cancelled") }
                if (u.done.await(250, TimeUnit.MILLISECONDS)) break
                if (System.currentTimeMillis() > end) return Res(false, "speech timed out")
            }
            return when {
                u.stopped -> Res(false, "speech was interrupted")
                u.error -> Res(false, "the speech engine reported an error")
                else -> Res(true, "spoke $chars chars")
            }
        } finally {
            if (active.decrementAndGet() == 0) { main.removeCallbacks(release); main.postDelayed(release, IDLE_MS) }
        }
    }

    /**
     * Stop waiting for [u]. The engine is shared: stop() would also silence other macros' queued speech, so it's only
     * called when no other run has utterances outstanding (otherwise this run's queued text still plays out).
     */
    private fun cancelRun(t: TextToSpeech, u: Utterances) {
        synchronized(queueLock) {
            val others = byUtt.values.any { it !== u }
            byUtt.entries.removeIf { it.value === u }
            if (!others) try { t.stop() } catch (_: Exception) {}
        }
    }

    /** null = ok; otherwise the failure to report. */
    private fun setLanguage(t: TextToSpeech, tag: String): Res? {
        val loc = if (tag.isEmpty()) Locale.getDefault() else Locale.forLanguageTag(tag)
        val avail = try { t.isLanguageAvailable(loc) } catch (_: Exception) { TextToSpeech.LANG_NOT_SUPPORTED }
        if (avail < TextToSpeech.LANG_AVAILABLE) {
            return if (tag.isEmpty()) null else Res(false, "no voice installed for $tag")
        }
        try { t.language = loc } catch (_: Exception) {}
        return null
    }

    /** The shared engine, initialised (waits up to [INIT_WAIT_MS]); null when init failed. */
    private fun obtain(ctx: Context): TextToSpeech? {
        val latch: CountDownLatch
        synchronized(lock) {
            val cur = tts
            if (cur != null && status == TextToSpeech.SUCCESS) return cur
            if (cur == null) {
                val l = CountDownLatch(1)
                ready = l
                status = TextToSpeech.ERROR
                tts = TextToSpeech(ctx) { st ->
                    status = st
                    EventLog.add(ctx, "TTS_INIT", "ok" to (st == TextToSpeech.SUCCESS), "engine" to (tts?.defaultEngine ?: "-"))
                    l.countDown()
                }.apply {
                    setOnUtteranceProgressListener(listener)
                    try {
                        setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    } catch (_: Exception) {}
                }
            }
            latch = ready ?: return null
        }
        if (!latch.await(INIT_WAIT_MS, TimeUnit.MILLISECONDS)) { shutdownNow(); return null }
        synchronized(lock) {
            if (status != TextToSpeech.SUCCESS) { shutdownLocked(); return null }
            return tts
        }
    }

    private val listener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {}
        override fun onDone(utteranceId: String?) = finished(utteranceId, error = false, stopped = false)
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = finished(utteranceId, error = true, stopped = false)
        override fun onError(utteranceId: String?, errorCode: Int) = finished(utteranceId, error = true, stopped = false)
        // Interrupted mid-utterance or dropped from the queue: the run didn't get to say it, so it fails.
        override fun onStop(utteranceId: String?, interrupted: Boolean) = finished(utteranceId, error = false, stopped = true)
    }

    private fun finished(id: String?, error: Boolean, stopped: Boolean) {
        val u = id?.let { byUtt.remove(it) } ?: return
        if (error) u.error = true
        if (stopped) { u.stopped = true; u.done.countDown(); return }
        if (u.left.decrementAndGet() <= 0) u.done.countDown()
    }

    private fun shutdownIfIdle() {
        synchronized(lock) {
            if (active.get() > 0) return // checked under the lock: a speak() that's starting holds the engine
            val t = tts ?: return
            if (try { t.isSpeaking } catch (_: Exception) { false }) { main.postDelayed(release, IDLE_MS); return }
            shutdownLocked()
        }
    }

    private fun shutdownNow() = synchronized(lock) { shutdownLocked() }

    private fun shutdownLocked() {
        try { tts?.shutdown() } catch (_: Exception) {}
        tts = null
        ready = null
        status = TextToSpeech.ERROR
        byUtt.values.forEach { it.stopped = true; it.done.countDown() }
        byUtt.clear()
    }
}
