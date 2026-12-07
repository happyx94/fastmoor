package com.lulabs.fastmoor.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.core.de
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Macro + variable store: one JSON file (MacroCodec.encodeAll) in the device-protected files dir so it is readable
 * before the first unlock. Atomic write (tmp + fsync + rename), in-memory cache, listeners notified on the main thread.
 */
internal object Store {
    private const val FILE = "macros.json"
    private val lock = Any()
    @Volatile private var cache: List<Macro>? = null
    private val vars = LinkedHashMap<String, String>()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    private fun file(ctx: Context) = File(ctx.applicationContext.de().filesDir, FILE)

    /** Load once per process. Returns true on first run (no store yet) so the caller can insert built-ins. */
    fun load(ctx: Context): Boolean = synchronized(lock) {
        if (cache != null) return false
        val f = file(ctx)
        if (!f.isFile) { cache = emptyList(); return true }
        try {
            val d = MacroCodec.decodeAll(f.readText())
            cache = d.macros
            vars.clear(); vars.putAll(d.vars)
            false
        } catch (e: Exception) {
            try { f.copyTo(File(f.parentFile, "macros.corrupt-${System.currentTimeMillis()}.json"), overwrite = true) } catch (_: Exception) {}
            EventLog.add(ctx, "STORE_CORRUPT", "err" to (e.message ?: e.javaClass.simpleName))
            cache = emptyList()
            true
        }
    }

    fun macros(): List<Macro> = cache ?: emptyList()

    fun get(id: String): Macro? = macros().firstOrNull { it.id == id }

    fun vars(): Map<String, String> = synchronized(lock) { LinkedHashMap(vars) }

    fun getVar(name: String): String? = synchronized(lock) { vars[name] }

    /** Insert or replace by id. A built-in keeps its builtin tag even if the incoming copy lost it. Returns the stored macro. */
    fun put(ctx: Context, m: Macro): Macro {
        val stored: Macro
        synchronized(lock) {
            val list = ArrayList(macros())
            val i = list.indexOfFirst { it.id == m.id }
            stored = if (i >= 0 && list[i].builtin != null && m.builtin == null) m.copy(builtin = list[i].builtin) else m
            if (i >= 0) list[i] = stored else list.add(stored)
            cache = list
            write(ctx)
        }
        notifyListeners()
        return stored
    }

    /** Remove a non-built-in macro. Returns false for built-ins or unknown ids. */
    fun remove(ctx: Context, id: String): Boolean {
        synchronized(lock) {
            val list = ArrayList(macros())
            val m = list.firstOrNull { it.id == id } ?: return false
            if (m.builtin != null) return false
            list.remove(m)
            cache = list
            write(ctx)
        }
        notifyListeners()
        return true
    }

    fun setVar(ctx: Context, name: String, value: String) {
        synchronized(lock) {
            varWrites[name] = (varWrites[name] ?: 0L) + 1L
            if (vars[name] == value) return
            vars[name] = value
            write(ctx)
        }
        notifyListeners()
    }

    /** In-memory per-name count of [setVar] calls (no-op writes included): tells the runner whether a step wrote its save_to. */
    private val varWrites = HashMap<String, Long>()

    fun varWriteCount(name: String): Long = synchronized(lock) { varWrites[name] ?: 0L }

    fun removeVar(ctx: Context, name: String) {
        synchronized(lock) { if (vars.remove(name) == null) return; write(ctx) }
        notifyListeners()
    }

    /** Caller holds [lock]. */
    private fun write(ctx: Context) {
        try {
            val f = file(ctx)
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "$FILE.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(MacroCodec.encodeAll(macros(), vars).toByteArray(Charsets.UTF_8))
                out.flush()
                try { out.fd.sync() } catch (_: Exception) {}
            }
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        } catch (e: Exception) {
            android.util.Log.e(EventLog.TAG, "store write failed", e)
        }
    }

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }

    fun notifyListeners() {
        main.post { listeners.forEach { try { it() } catch (e: Exception) { android.util.Log.e(EventLog.TAG, "engine listener failed", e) } } }
    }
}
