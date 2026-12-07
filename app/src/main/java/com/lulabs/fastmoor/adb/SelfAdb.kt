package com.lulabs.fastmoor.adb

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.provider.Settings
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.core.Prefs
import com.lulabs.fastmoor.core.de
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * Fastmoor's link to its OWN adbd ("self-ADB"): pair once with the Wireless-debugging pairing code, then connect over
 * TLS (or a legacy fixed port) to run shell commands as the shell user. All calls block — never call on the main thread.
 */
object SelfAdb {
    const val PKG = "com.lulabs.fastmoor"
    const val GRANT_CMD = "pm grant $PKG android.permission.WRITE_SECURE_SETTINGS"
    const val FIXED_PORT = 5555
    private const val LOOPBACK = "127.0.0.1"
    const val TYPE_PAIRING = "_adb-tls-pairing._tcp"
    const val TYPE_CONNECT = "_adb-tls-connect._tcp"

    data class Result(val ok: Boolean, val message: String, val output: String = "")

    @Volatile private var keyCache: AdbKey? = null
    private val lock = Any()

    fun keyName(): String = "Fastmoor@" + (Build.MODEL ?: "phone").replace(' ', '_')

    fun key(ctx: Context): AdbKey = keyCache ?: synchronized(lock) {
        keyCache ?: AdbKey.loadOrCreate(File(ctx.applicationContext.de().filesDir, "adb")).also { keyCache = it }
    }

    fun isPaired(ctx: Context) = Prefs.get(ctx).getLong(Prefs.PAIRED_AT, 0L) > 0L

    fun hasWriteSecureSettings(ctx: Context) =
        ctx.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED

    fun adbWifiEnabled(ctx: Context) = Settings.Global.getInt(ctx.contentResolver, "adb_wifi_enabled", 0) == 1

    /** In-app pairing needs TLS keying-material export: public API on 12+, Conscrypt reflection attempt on 11. */
    fun pairingSupported(): Boolean = Ekm.supported()

    fun sslContext(ctx: Context): SSLContext {
        val c = SSLContext.getInstance("TLSv1.3")
        c.init(arrayOf(key(ctx).keyManager()), arrayOf(TrustAll), null)
        return c
    }

    // ---------- network helpers ----------

    fun wifiIpv4(ctx: Context): String? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            val lp = cm.getLinkProperties(n) ?: continue
            lp.linkAddresses.firstOrNull { it.address is Inet4Address }?.let { return it.address.hostAddress }
        }
        return null
    }

    /** Tailscale (CGNAT 100.64.0.0/10) address on a tun interface, if any. */
    fun tailscaleIpv4(): String? = try {
        NetworkInterface.getNetworkInterfaces()?.toList()?.flatMap { it.inetAddresses.toList() }?.firstOrNull { a ->
            a is Inet4Address && a.address[0].toInt() and 0xff == 100 && (a.address[1].toInt() and 0xc0) == 64
        }?.hostAddress
    } catch (_: Exception) { null }

    private fun ownAddresses(): Set<String> = try {
        NetworkInterface.getNetworkInterfaces()?.toList()?.flatMap { it.inetAddresses.toList() }
            ?.mapNotNull { it.hostAddress?.substringBefore('%') }?.toSet() ?: emptySet()
    } catch (_: Exception) { emptySet() }

    /**
     * Find this phone's own adbd service port of [type] via NSD (mDNS). Returns null on timeout.
     * Only services whose resolved address is one of this phone's own addresses are accepted.
     */
    fun discoverPort(ctx: Context, type: String, timeoutMs: Long = 8000): Int? {
        val nsd = ctx.getSystemService(NsdManager::class.java) ?: return null
        val own = ownAddresses()
        val latch = CountDownLatch(1)
        var found: Int? = null
        val resolving = java.util.concurrent.atomic.AtomicBoolean(false)
        val queue = java.util.ArrayDeque<NsdServiceInfo>()

        fun resolveNext() {
            val next = synchronized(queue) { if (resolving.get()) null else queue.poll()?.also { resolving.set(true) } } ?: return
            @Suppress("DEPRECATION")
            nsd.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(si: NsdServiceInfo, err: Int) { resolving.set(false); resolveNext() }
                override fun onServiceResolved(si: NsdServiceInfo) {
                    resolving.set(false)
                    @Suppress("DEPRECATION")
                    val host: InetAddress? = si.host
                    val addr = host?.hostAddress?.substringBefore('%')
                    if (addr != null && (own.contains(addr) || host.isLoopbackAddress) && si.port > 0) {
                        found = si.port; latch.countDown()
                    } else resolveNext()
                }
            })
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(t: String?, e: Int) { latch.countDown() }
            override fun onStopDiscoveryFailed(t: String?, e: Int) {}
            override fun onDiscoveryStarted(t: String?) {}
            override fun onDiscoveryStopped(t: String?) {}
            override fun onServiceFound(si: NsdServiceInfo) { synchronized(queue) { queue.add(si) }; resolveNext() }
            override fun onServiceLost(si: NsdServiceInfo) {}
        }
        try {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        } finally {
            try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
        }
        return found
    }

    // ---------- pairing ----------

    /** Pair with this phone's adbd using the 6-digit code from "Pair device with pairing code". */
    fun pair(ctx: Context, code: String, portHint: Int? = null): Result {
        val c = code.filter { it.isDigit() }
        if (c.length != 6) return Result(false, "The pairing code has 6 digits.")
        if (!Ekm.supported()) {
            EventLog.add(ctx, "EKM_UNAVAILABLE", "sdk" to Build.VERSION.SDK_INT)
            return Result(false, "In-app pairing needs Android 12 or newer on this phone. Use the computer route instead.")
        }
        EventLog.add(ctx, "PAIR_START", "port_hint" to (portHint ?: "nsd"))
        val port = portHint ?: discoverPort(ctx, TYPE_PAIRING, 12000)
            ?: return Result(false, "Couldn't find the pairing service. Keep the “Pair device with pairing code” dialog open and try again, or enter the port shown there.").also {
                EventLog.add(ctx, "PAIR_FAIL", "reason" to "no_pairing_service")
            }
        return try {
            val key = key(ctx)
            val sock = sslContext(ctx).socketFactory.createSocket() as SSLSocket
            sock.connect(InetSocketAddress(LOOPBACK, port), 8000)
            sock.soTimeout = 15000
            sock.enabledProtocols = arrayOf("TLSv1.3")
            sock.useClientMode = true
            sock.startHandshake()
            val ekm = Ekm.export(sock, Pairing.EXPORTED_KEY_LABEL, Pairing.EXPORTED_KEY_SIZE)
                ?: run { sock.close(); EventLog.add(ctx, "EKM_UNAVAILABLE", "sdk" to Build.VERSION.SDK_INT); return Result(false, "This Android version doesn't allow in-app pairing (no TLS key export).") }
            val session = Pairing.Session(Spake2Role.ALICE, c.toByteArray(Charsets.US_ASCII), ekm)
            val mine = Pairing.peerInfo(Pairing.PEER_INFO_RSA_PUB_KEY, key.adbPublicKey(keyName()))
            val theirs = sock.use { Pairing.exchange(session, it.inputStream, it.outputStream, mine) }
            val guid = String(theirs, 1, theirs.size - 1, Charsets.UTF_8).trimEnd('\u0000').take(64)
            Prefs.get(ctx).edit().putLong(Prefs.PAIRED_AT, System.currentTimeMillis()).apply()
            EventLog.add(ctx, "PAIR_OK", "port" to port, "peer" to guid)
            Result(true, "Paired with this phone.")
        } catch (e: PairingException) {
            EventLog.add(ctx, "PAIR_FAIL", "reason" to (e.message ?: "pairing"))
            Result(false, if ((e.message ?: "").contains("wrong pairing code")) "Wrong code — check the 6 digits and try again." else "Pairing failed: ${e.message}")
        } catch (e: Exception) {
            EventLog.add(ctx, "PAIR_FAIL", "reason" to (e.javaClass.simpleName + ":" + (e.message ?: "")))
            Result(false, "Pairing failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    // ---------- connecting ----------

    private fun readTlsPortProp(): Int? = try {
        val sp = Class.forName("android.os.SystemProperties")
        val v = sp.getMethod("get", String::class.java, String::class.java).invoke(null, "service.adb.tls.port", "") as String
        v.toIntOrNull()?.takeIf { it > 0 }
    } catch (_: Throwable) { null }

    /** Current Wireless-debugging TLS port (property, then NSD), or null. */
    fun currentTlsPort(ctx: Context, nsdTimeoutMs: Long = 5000): Int? {
        if (!adbWifiEnabled(ctx)) return null
        val p = readTlsPortProp() ?: discoverPort(ctx, TYPE_CONNECT, nsdTimeoutMs)
        if (p != null) {
            if (Prefs.get(ctx).getInt(Prefs.LAST_TLS_PORT, 0) != p) EventLog.add(ctx, "TLS_PORT", "port" to p)
            Prefs.get(ctx).edit().putInt(Prefs.LAST_TLS_PORT, p).apply()
        }
        return p
    }

    private fun tryOpen(ctx: Context, port: Int, timeoutMs: Int = 6000): AdbConnection? = try {
        AdbConnection.open(LOOPBACK, port, key(ctx), keyName(), sslContext(ctx), timeoutMs)
    } catch (_: Exception) { null }

    /** Connect to our own adbd: last known TLS port → fresh TLS port → fixed port 5555. */
    fun connect(ctx: Context): AdbConnection? {
        if (!isPaired(ctx)) return null
        val cached = Prefs.get(ctx).getInt(Prefs.LAST_TLS_PORT, 0)
        if (adbWifiEnabled(ctx)) {
            if (cached > 0) tryOpen(ctx, cached)?.let { return it }
            currentTlsPort(ctx)?.let { p -> if (p != cached) tryOpen(ctx, p)?.let { return it } }
        }
        return tryOpen(ctx, FIXED_PORT, 3000)
    }

    fun linkReady(ctx: Context): Boolean = connect(ctx)?.use { true } ?: false

    /** Run `shell:<cmd>` as the shell user. */
    fun shell(ctx: Context, cmd: String, timeoutMs: Long = 20000): Result {
        val c = connect(ctx) ?: return Result(false, if (!isPaired(ctx)) "Not paired yet — pair Fastmoor in Setup." else "ADB link unavailable (Wireless debugging off and no fixed port).")
        return try {
            c.use { Result(true, "ok", it.runService("shell:$cmd", timeoutMs)) }
        } catch (e: Exception) { Result(false, "adb error: ${e.message ?: e.javaClass.simpleName}") }
    }

    /** Self-grant WRITE_SECURE_SETTINGS over the self-ADB link. */
    fun grantSelf(ctx: Context): Result {
        val r = shell(ctx, GRANT_CMD)
        val ok = hasWriteSecureSettings(ctx)
        EventLog.add(ctx, if (ok) "GRANT_OK" else "GRANT_FAIL", "route" to "self_adb", "out" to r.output.trim().ifEmpty { r.message })
        return if (ok) Result(true, "Permission granted.") else Result(false, r.output.trim().ifEmpty { r.message })
    }

    /** Root route: `su -c pm grant …`. */
    fun grantWithRoot(ctx: Context): Result {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", GRANT_CMD))
            val done = p.waitFor(20, TimeUnit.SECONDS)
            val ok = hasWriteSecureSettings(ctx)
            EventLog.add(ctx, if (ok) "GRANT_OK" else "GRANT_FAIL", "route" to "root", "exit" to (if (done) p.exitValue() else "timeout"))
            if (ok) Result(true, "Permission granted with root.") else Result(false, "Root didn't grant the permission.")
        } catch (e: Exception) {
            EventLog.add(ctx, "GRANT_FAIL", "route" to "root", "reason" to "no_su")
            Result(false, "Root (su) isn't available on this phone.")
        }
    }

    fun rootAvailable(): Boolean = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su", "/debug_ramdisk/su").any { File(it).exists() }

    // ---------- fixed port ----------

    /** "closed" | "adb" (something speaks ADB on 5555) | "auth" (our key accepted). */
    fun probeFixedPort(ctx: Context): String {
        try {
            Socket().use { s -> s.connect(InetSocketAddress(LOOPBACK, FIXED_PORT), 1500) }
        } catch (_: Exception) { return "closed" }
        var level = "open"
        try {
            AdbConnection.open(LOOPBACK, FIXED_PORT, key(ctx), keyName(), sslContext(ctx), 4000, onAuthLevel = { level = it }).close()
        } catch (_: Exception) {}
        return level
    }

    /** Ask adbd to (also) listen on TCP 5555, then verify it really does. */
    fun openFixedPort(ctx: Context): Result {
        val before = probeFixedPort(ctx)
        if (before == "auth") {
            EventLog.add(ctx, "PORT5555_OK", "state" to "already", "level" to before)
            return Result(true, "Port 5555 is already open.")
        }
        val c = connect(ctx) ?: return Result(false, "ADB link unavailable — pair Fastmoor first and make sure Wireless debugging is on.").also {
            EventLog.add(ctx, "PORT5555_FAIL", "reason" to "no_link")
        }
        val out = try { c.use { it.runService("tcpip:$FIXED_PORT", 8000) } } catch (e: Exception) { "error: ${e.message}" }
        EventLog.add(ctx, "TCPIP_SENT", "reply" to out.trim())
        var level = "closed"
        val deadline = System.currentTimeMillis() + 12000
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(700)
            level = probeFixedPort(ctx)
            if (level == "auth" || level == "adb") break
        }
        val ok = level == "auth" || level == "adb"
        EventLog.add(ctx, if (ok) "PORT5555_OK" else "PORT5555_FAIL", "level" to level)
        return if (ok) Result(true, "Port 5555 is listening.") else Result(false, "adbd didn't open port 5555 (reply: ${out.trim().take(80)}).")
    }
}
