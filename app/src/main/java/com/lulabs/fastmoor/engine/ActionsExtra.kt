package com.lulabs.fastmoor.engine

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** Web request action: method, headers ("Name: value" lines), body, content type, 15 s timeouts, ≤64 KB response. */
internal object Http {
    private const val LIMIT = 64 * 1024
    private val METHODS = setOf("GET", "POST", "PUT", "DELETE")

    fun run(rc: RunCtx, p: Map<String, String>): Res {
        val ctx = rc.ctx
        val url = p["url"]?.trim() ?: ""
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return Res(false, "URL must start with http:// or https://")
        val method = (p["method"] ?: "GET").trim().uppercase().takeIf { it in METHODS } ?: "GET"
        var c: HttpURLConnection? = null
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            c = conn
            conn.requestMethod = method
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Fastmoor (Android automation)")
            (p["headers"] ?: "").lines().forEach { line ->
                val i = line.indexOf(':')
                if (i > 0) conn.setRequestProperty(line.substring(0, i).trim(), line.substring(i + 1).trim())
            }
            val body = p["body"] ?: ""
            if (body.isNotEmpty() && method != "GET") {
                if (conn.getRequestProperty("Content-Type") == null)
                    conn.setRequestProperty("Content-Type", p["content_type"]?.trim()?.takeIf { it.isNotEmpty() } ?: "application/json")
                val bytes = body.toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val stream = try { if (code >= 400) conn.errorStream else conn.inputStream } catch (_: Exception) { conn.errorStream }
            val text = stream?.use { read(it) } ?: ""
            Store.setVar(ctx, "http_code", code.toString())
            p["save_to"]?.trim()?.takeIf { Vars.validUserName(it) }?.let { Store.setVar(ctx, it, text) }
            Res(code in 200..299, "HTTP $code")
        } catch (e: Exception) {
            Store.setVar(ctx, "http_code", "0")
            Res(false, "${e.javaClass.simpleName}: ${e.message ?: ""}")
        } finally {
            try { c?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun read(s: InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (out.size() < LIMIT) {
            val n = s.read(buf, 0, minOf(buf.size, LIMIT - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }
}

/** Flashlight via CameraManager.setTorchMode (no CAMERA permission needed); a TorchCallback tracks state for toggle. */
internal object Torch {
    private val state = ConcurrentHashMap<String, Boolean>()
    @Volatile private var registered = false

    private val cb = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) { state[cameraId] = enabled }
        override fun onTorchModeUnavailable(cameraId: String) { state[cameraId] = false }
    }

    private fun pick(cm: CameraManager): String? {
        val ids = try { cm.cameraIdList.toList() } catch (_: Exception) { emptyList() }
        val withFlash = ids.filter { id ->
            try { cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } catch (_: Exception) { false }
        }
        return withFlash.firstOrNull { id ->
            try { cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK } catch (_: Exception) { false }
        } ?: withFlash.firstOrNull()
    }

    fun set(ctx: Context, s: String): Res {
        val cm = ctx.applicationContext.getSystemService(CameraManager::class.java) ?: return Res(false, "no camera service")
        if (!registered) synchronized(this) {
            if (!registered) {
                cm.registerTorchCallback(cb, Handler(Looper.getMainLooper()))
                registered = true
                Thread.sleep(300) // first callbacks report the current torch state
            }
        }
        val id = pick(cm) ?: return Res(false, "no flashlight")
        val on = ShellText.target(s, state[id] ?: false)
        return try {
            cm.setTorchMode(id, on)
            state[id] = on
            Res(true, if (on) "on" else "off")
        } catch (e: Exception) {
            Res(false, "camera busy: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}
