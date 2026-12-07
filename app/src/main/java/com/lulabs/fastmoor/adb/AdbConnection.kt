package com.lulabs.fastmoor.adb

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/** ADB transport protocol (AOSP protocol.txt / adb.h). */
object AdbProto {
    const val A_SYNC = 0x434e5953
    const val A_CNXN = 0x4e584e43
    const val A_AUTH = 0x48545541
    const val A_OPEN = 0x4e45504f
    const val A_OKAY = 0x59414b4f
    const val A_CLSE = 0x45534c43
    const val A_WRTE = 0x45545257
    const val A_STLS = 0x534c5453
    const val A_VERSION = 0x01000001
    const val A_STLS_VERSION = 0x01000000
    const val MAX_PAYLOAD = 1024 * 1024
    const val AUTH_TOKEN = 1
    const val AUTH_SIGNATURE = 2
    const val AUTH_RSAPUBLICKEY = 3
    const val HOST_BANNER = "host::features=shell_v2,cmd,stat_v2,ls_v2,fixed_push_mkdir,apex,abb,fixed_push_symlink_timestamp,abb_exec,remount_shell,track_app,sendrecv_v2,sendrecv_v2_brotli,sendrecv_v2_lz4,sendrecv_v2_zstd,sendrecv_v2_dry_run_send"

    class Msg(val cmd: Int, val arg0: Int, val arg1: Int, val data: ByteArray) {
        fun name() = when (cmd) {
            A_CNXN -> "CNXN"; A_AUTH -> "AUTH"; A_OPEN -> "OPEN"; A_OKAY -> "OKAY"; A_CLSE -> "CLSE"
            A_WRTE -> "WRTE"; A_STLS -> "STLS"; A_SYNC -> "SYNC"; else -> "0x" + Integer.toHexString(cmd)
        }
    }

    fun write(out: OutputStream, cmd: Int, arg0: Int, arg1: Int, data: ByteArray = ByteArray(0)) {
        val b = ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
        var sum = 0
        for (x in data) sum += (x.toInt() and 0xff)
        b.putInt(cmd).putInt(arg0).putInt(arg1).putInt(data.size).putInt(sum).putInt(cmd.inv())
        b.put(data)
        out.write(b.array())
        out.flush()
    }

    fun read(inp: InputStream): Msg {
        val din = DataInputStream(inp)
        val h = ByteArray(24)
        din.readFully(h)
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = b.int; val a0 = b.int; val a1 = b.int; val len = b.int; b.int /*crc*/; val magic = b.int
        if (magic != cmd.inv()) throw AdbException("bad adb message magic")
        if (len < 0 || len > MAX_PAYLOAD) throw AdbException("bad adb payload length $len")
        val d = ByteArray(len)
        din.readFully(d)
        return Msg(cmd, a0, a1, d)
    }
}

class AdbException(msg: String) : Exception(msg)

/**
 * A connection to an adbd: either the Wireless-debugging TLS port (STLS upgrade, key authorized by pairing)
 * or a legacy TCP port such as 5555 (AUTH signature with the same key).
 */
class AdbConnection private constructor(private var socket: Socket, private var inp: InputStream, private var out: OutputStream) : AutoCloseable {
    var banner: String = ""
        private set
    var usedTls = false
        private set
    private var nextLocalId = 1

    companion object {
        /**
         * Connect and authenticate. [sslContextFactory] builds a TLS 1.3 client context with our key (only used if the
         * peer asks for STLS). Throws AdbException with a clear reason on failure.
         * [onAuthLevel] reports how far a legacy handshake got: "adb" (peer spoke ADB) / "auth" (key accepted).
         */
        fun open(host: String, port: Int, key: AdbKey, keyName: String, sslContext: SSLContext,
                 timeoutMs: Int = 8000, allowPubkeyPrompt: Boolean = false, onAuthLevel: (String) -> Unit = {}): AdbConnection {
            val s = Socket()
            s.connect(InetSocketAddress(host, port), timeoutMs)
            s.soTimeout = timeoutMs
            s.tcpNoDelay = true
            val c = AdbConnection(s, s.getInputStream(), s.getOutputStream())
            try {
                c.handshake(host, port, key, keyName, sslContext, allowPubkeyPrompt, onAuthLevel)
            } catch (e: Exception) {
                c.close(); throw e
            }
            return c
        }
    }

    private fun handshake(host: String, port: Int, key: AdbKey, keyName: String, ctx: SSLContext, allowPubkey: Boolean, onAuthLevel: (String) -> Unit) {
        AdbProto.write(out, AdbProto.A_CNXN, AdbProto.A_VERSION, AdbProto.MAX_PAYLOAD, (AdbProto.HOST_BANNER).toByteArray())
        var sentSignature = false
        while (true) {
            val m = AdbProto.read(inp)
            onAuthLevel("adb")
            when (m.cmd) {
                AdbProto.A_STLS -> {
                    AdbProto.write(out, AdbProto.A_STLS, AdbProto.A_STLS_VERSION, 0)
                    val ssl = ctx.socketFactory.createSocket(socket, host, port, true) as SSLSocket
                    ssl.useClientMode = true
                    ssl.enabledProtocols = arrayOf("TLSv1.3")
                    ssl.soTimeout = socket.soTimeout
                    ssl.startHandshake()
                    socket = ssl; inp = ssl.inputStream; out = ssl.outputStream
                    usedTls = true
                }
                AdbProto.A_AUTH -> {
                    if (m.arg0 != AdbProto.AUTH_TOKEN) throw AdbException("unexpected AUTH type ${m.arg0}")
                    if (!sentSignature) {
                        AdbProto.write(out, AdbProto.A_AUTH, AdbProto.AUTH_SIGNATURE, 0, key.signToken(m.data))
                        sentSignature = true
                    } else if (allowPubkey) {
                        AdbProto.write(out, AdbProto.A_AUTH, AdbProto.AUTH_RSAPUBLICKEY, 0, key.adbPublicKey(keyName))
                    } else {
                        throw AdbException("key not authorized on this port")
                    }
                }
                AdbProto.A_CNXN -> {
                    banner = String(m.data, Charsets.UTF_8).trimEnd('\u0000')
                    onAuthLevel("auth")
                    return
                }
                else -> throw AdbException("unexpected ${m.name()} during handshake")
            }
        }
    }

    /**
     * Open a service stream (e.g. "shell:pm grant …" or "tcpip:5555"), collect everything it writes until it
     * closes (or [maxMs]), and return the text.
     */
    fun runService(service: String, maxMs: Long = 15000): String {
        val localId = nextLocalId++
        AdbProto.write(out, AdbProto.A_OPEN, localId, 0, (service).toByteArray() + byteArrayOf(0))
        val buf = ByteArrayOutputStream()
        val deadline = System.currentTimeMillis() + maxMs
        var remoteId = 0
        val savedTimeout = try { socket.soTimeout } catch (_: Exception) { 0 }
        while (System.currentTimeMillis() < deadline) {
            // Wait up to the remaining budget for the next message (silent commands may print nothing for a while).
            try { socket.soTimeout = (deadline - System.currentTimeMillis()).coerceIn(250L, Int.MAX_VALUE.toLong()).toInt() } catch (_: Exception) {}
            val m = try { AdbProto.read(inp) } catch (e: java.io.EOFException) { break } catch (e: java.net.SocketTimeoutException) { break } catch (e: java.net.SocketException) { break }
            when (m.cmd) {
                AdbProto.A_OKAY -> remoteId = m.arg0
                AdbProto.A_WRTE -> {
                    buf.write(m.data)
                    remoteId = m.arg0
                    AdbProto.write(out, AdbProto.A_OKAY, localId, remoteId)
                }
                AdbProto.A_CLSE -> {
                    if (m.arg1 == localId || m.arg1 == 0) {
                        try { AdbProto.write(out, AdbProto.A_CLSE, localId, m.arg0) } catch (_: Exception) {}
                        break
                    }
                }
                else -> {}
            }
        }
        try { socket.soTimeout = savedTimeout } catch (_: Exception) {}
        return String(buf.toByteArray(), Charsets.UTF_8)
    }

    override fun close() { try { socket.close() } catch (_: Exception) {} }
}
