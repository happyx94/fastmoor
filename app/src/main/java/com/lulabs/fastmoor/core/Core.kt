package com.lulabs.fastmoor.core

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.lulabs.fastmoor.util.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Device-protected storage context: readable before first unlock (direct boot). */
fun Context.de(): Context = if (isDeviceProtectedStorage) this else createDeviceProtectedStorageContext()

object Prefs {
    private const val NAME = "fastmoor"
    fun get(ctx: Context): SharedPreferences = ctx.applicationContext.de().getSharedPreferences(NAME, Context.MODE_PRIVATE)

    // Keys (shared contract).
    const val FIXED_PORT = "fixed_port_enabled"          // Boolean, default false
    const val KEEP_USB_DEBUG = "keep_usb_debugging"      // Boolean, default true
    const val ONBOARDED = "onboarded"                    // Boolean
    const val LAST_TLS_PORT = "last_tls_port"            // Int
    const val PAIRED_AT = "paired_at"                    // Long (ms) — set by SelfAdb on successful pairing
    const val THEME = "theme"                            // "system" | "light" | "dark"
}

/**
 * Event log: last 200 events persisted (DE storage, survives reboot) + logcat lines
 * `Fastmoor: EVT <NAME> k=v …` — the CI harness greps these (see docs/AUTOMATION.md).
 */
object EventLog {
    const val TAG = "Fastmoor"
    private const val FILE = "events.json"
    private const val MAX = 200
    private val lock = Any()
    private var cache: ArrayList<Entry>? = null
    private val listeners = LinkedHashSet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    // Disk writes happen off the caller's thread, coalesced (≤ ~2/s): notification/receiver bursts used to rewrite
    // the whole 200-entry file synchronously on the main thread for every line (review P1). Logcat still gets every line at once.
    private val writer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "fastmoor-eventlog").apply { isDaemon = true } }
    private var savePending = false

    class Entry(val t: Long, val name: String, val detail: String) {
        fun timeText(): String = SimpleDateFormat("MMM d HH:mm:ss", Locale.US).format(Date(t))
    }

    fun add(ctx: Context, name: String, vararg kv: Pair<String, Any?>) {
        val detail = kv.joinToString(" ") { (k, v) -> "$k=${v.toString().replace(' ', '_').take(160)}" }
        Log.i(TAG, "EVT $name" + (if (detail.isEmpty()) "" else " $detail"))
        synchronized(lock) {
            val l = load(ctx)
            l.add(Entry(System.currentTimeMillis(), name, detail))
            while (l.size > MAX) l.removeAt(0)
            scheduleSave(ctx)
        }
        main.post { listeners.toList().forEach { try { it() } catch (_: Exception) {} } }
    }

    fun recent(ctx: Context, n: Int = 50): List<Entry> = synchronized(lock) { load(ctx).takeLast(n).reversed() }

    fun clear(ctx: Context) = synchronized(lock) { cache = ArrayList(); save(ctx, cache!!) }

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }

    private fun file(ctx: Context) = File(ctx.applicationContext.de().filesDir, FILE)

    private fun load(ctx: Context): ArrayList<Entry> {
        cache?.let { return it }
        val l = ArrayList<Entry>()
        try {
            val f = file(ctx)
            if (f.isFile) (Json.parse(f.readText()) as? List<*>)?.forEach { e ->
                (e as? Map<*, *>)?.let { l.add(Entry((it["t"] as? Number)?.toLong() ?: 0L, it["n"].toString(), it["d"]?.toString() ?: "")) }
            }
        } catch (_: Exception) {}
        cache = l
        return l
    }

    /** Call with [lock] held. */
    private fun scheduleSave(ctx: Context) {
        if (savePending) return
        savePending = true
        val app = ctx.applicationContext
        try {
            writer.schedule(Runnable {
                val snap = synchronized(lock) { savePending = false; cache?.let { ArrayList(it) } } ?: return@Runnable
                save(app, snap)
            }, 400L, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: Exception) { savePending = false; cache?.let { save(app, it) } }
    }

    private fun save(ctx: Context, l: List<Entry>) {
        try {
            val f = file(ctx)
            val tmp = File(f.parentFile, "$FILE.tmp")
            tmp.writeText(Json.stringify(l.map { linkedMapOf("t" to it.t, "n" to it.name, "d" to it.detail) }))
            tmp.renameTo(f)
        } catch (_: Exception) {}
    }
}
