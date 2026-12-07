package com.lulabs.fastmoor.adb

import android.os.Build
import javax.net.ssl.SSLSocket

/**
 * TLS keying-material exporter (RFC 5705/8446) needed by ADB pairing.
 * Android 12+ (API 31): public android.net.ssl.SSLSockets.exportKeyingMaterial.
 * Android 11: best-effort reflection on the platform Conscrypt socket (may be blocked by hidden-API rules).
 */
object Ekm {
    fun supported(): Boolean = Build.VERSION.SDK_INT >= 31 || legacyMethod() != null

    private fun legacyMethod(): java.lang.reflect.Method? = try {
        val c = Class.forName("com.android.org.conscrypt.AbstractConscryptSocket")
        c.getDeclaredMethod("exportKeyingMaterial", String::class.java, ByteArray::class.java, Int::class.javaPrimitiveType)
            .also { it.isAccessible = true }
    } catch (_: Throwable) { null }

    fun export(socket: SSLSocket, label: String, length: Int): ByteArray? {
        if (Build.VERSION.SDK_INT >= 31) {
            return try {
                if (!android.net.ssl.SSLSockets.isSupportedSocket(socket)) null
                else android.net.ssl.SSLSockets.exportKeyingMaterial(socket, label, null, length)
            } catch (_: Throwable) { null }
        }
        return try { legacyMethod()?.invoke(socket, label, null, length) as? ByteArray } catch (_: Throwable) { null }
    }
}
