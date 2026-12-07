package com.lulabs.fastmoor.adb

import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * ADB Wi-Fi pairing protocol (AOSP packages/modules/adb pairing_auth + pairing_connection, Apache-2.0),
 * transport-agnostic so it can be unit-tested on the JVM against a real `adb pair` client.
 */
object Pairing {
    const val HEADER_VERSION: Int = 1
    const val TYPE_SPAKE2_MSG: Int = 0
    const val TYPE_PEER_INFO: Int = 1
    const val MAX_PEER_INFO_SIZE = 8192
    const val MAX_PAYLOAD = MAX_PEER_INFO_SIZE * 2
    const val PEER_INFO_RSA_PUB_KEY: Int = 0
    const val PEER_INFO_DEVICE_GUID: Int = 1
    const val EXPORTED_KEY_SIZE = 64
    /** BoringSSL label incl. the trailing NUL (AOSP uses sizeof("adb-label")). */
    const val EXPORTED_KEY_LABEL = "adb-label\u0000"
    val CLIENT_NAME = "adb pair client\u0000".toByteArray(Charsets.US_ASCII)
    val SERVER_NAME = "adb pair server\u0000".toByteArray(Charsets.US_ASCII)
    private val HKDF_INFO = "adb pairing_auth aes-128-gcm key".toByteArray(Charsets.US_ASCII)

    fun peerInfo(type: Int, data: ByteArray): ByteArray {
        val b = ByteArray(MAX_PEER_INFO_SIZE)
        b[0] = type.toByte()
        System.arraycopy(data, 0, b, 1, minOf(data.size, MAX_PEER_INFO_SIZE - 1))
        return b
    }

    fun writePacket(out: OutputStream, type: Int, payload: ByteArray) {
        val n = payload.size
        val h = byteArrayOf(HEADER_VERSION.toByte(), type.toByte(),
            (n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())
        out.write(h + payload)
        out.flush()
    }

    class Packet(val type: Int, val payload: ByteArray)

    fun readPacket(inp: InputStream): Packet {
        val din = DataInputStream(inp)
        val h = ByteArray(6)
        din.readFully(h)
        val ver = h[0].toInt() and 0xff
        if (ver != HEADER_VERSION) throw PairingException("unsupported pairing header version $ver")
        val type = h[1].toInt() and 0xff
        if (type != TYPE_SPAKE2_MSG && type != TYPE_PEER_INFO) throw PairingException("unknown packet type $type")
        val n = ((h[2].toInt() and 0xff) shl 24) or ((h[3].toInt() and 0xff) shl 16) or
            ((h[4].toInt() and 0xff) shl 8) or (h[5].toInt() and 0xff)
        if (n <= 0 || n > MAX_PAYLOAD) throw PairingException("bad payload size $n")
        val p = ByteArray(n)
        try { din.readFully(p) } catch (e: EOFException) { throw PairingException("truncated packet") }
        return Packet(type, p)
    }

    fun hkdfSha256(ikm: ByteArray, info: ByteArray, len: Int): ByteArray {
        // salt = none → HashLen zero bytes (identical HMAC key after zero padding).
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(len)
        var t = ByteArray(0)
        var off = 0
        var i = 1
        while (off < len) {
            mac.update(t); mac.update(info); mac.update(i.toByte())
            t = mac.doFinal()
            val c = minOf(t.size, len - off)
            System.arraycopy(t, 0, out, off, c)
            off += c; i++
        }
        return out
    }

    /** One side of a pairing exchange after the TLS handshake. */
    class Session(role: Spake2Role, code: ByteArray, ekm: ByteArray) {
        private val spake = if (role == Spake2Role.ALICE) Spake2(role, CLIENT_NAME, SERVER_NAME)
        else Spake2(role, SERVER_NAME, CLIENT_NAME)
        val myMessage: ByteArray = spake.generateMessage(code + ekm)
        private var key: SecretKeySpec? = null
        private var encSeq = 0L
        private var decSeq = 0L

        fun init(theirMsg: ByteArray): Boolean {
            val km = spake.processMessage(theirMsg) ?: return false
            key = SecretKeySpec(hkdfSha256(km, HKDF_INFO, 16), "AES")
            return true
        }

        private fun nonce(seq: Long): ByteArray {
            val n = ByteArray(12)
            var s = seq
            for (i in 0 until 8) { n[i] = (s and 0xff).toByte(); s = s ushr 8 }
            return n
        }

        fun encrypt(plain: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key ?: throw PairingException("cipher not ready"), GCMParameterSpec(128, nonce(encSeq++)))
            return c.doFinal(plain)
        }

        fun decrypt(ct: ByteArray): ByteArray? {
            return try {
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, key ?: return null, GCMParameterSpec(128, nonce(decSeq++)))
                c.doFinal(ct)
            } catch (e: Exception) { null }
        }
    }

    /**
     * Run the post-handshake exchange. Client (ALICE) writes first, as AOSP does on both sides
     * (each side writes its SPAKE2 msg, then reads). Returns the peer's decrypted PeerInfo (8192 bytes).
     */
    fun exchange(session: Session, inp: InputStream, out: OutputStream, myPeerInfo: ByteArray): ByteArray {
        writePacket(out, TYPE_SPAKE2_MSG, session.myMessage)
        val p1 = readPacket(inp)
        if (p1.type != TYPE_SPAKE2_MSG) throw PairingException("expected SPAKE2 msg, got ${p1.type}")
        if (!session.init(p1.payload)) throw PairingException("invalid SPAKE2 message from peer")
        writePacket(out, TYPE_PEER_INFO, session.encrypt(myPeerInfo))
        val p2 = readPacket(inp)
        if (p2.type != TYPE_PEER_INFO) throw PairingException("expected PeerInfo, got ${p2.type}")
        val their = session.decrypt(p2.payload)
            ?: throw PairingException("wrong pairing code (could not decrypt peer info)")
        if (their.size != MAX_PEER_INFO_SIZE) throw PairingException("bad peer info size ${their.size}")
        return their
    }
}

class PairingException(msg: String) : Exception(msg)
