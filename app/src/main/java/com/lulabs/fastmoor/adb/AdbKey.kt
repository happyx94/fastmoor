package com.lulabs.fastmoor.adb

import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * The app's own ADB identity: an RSA-2048 key (PKCS#8 file in app-private storage), its adb public-key
 * string (AOSP android_pubkey format) and a self-signed X.509 certificate for TLS.
 */
class AdbKey private constructor(val privateKey: RSAPrivateCrtKey, val publicKey: RSAPublicKey, val certificate: X509Certificate) {

    companion object {
        const val KEY_FILE = "adbkey.pk8"

        fun loadOrCreate(dir: File): AdbKey {
            val f = File(dir, KEY_FILE)
            val priv: RSAPrivateCrtKey = if (f.isFile && f.length() > 0) {
                KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(f.readBytes())) as RSAPrivateCrtKey
            } else {
                val kpg = KeyPairGenerator.getInstance("RSA")
                kpg.initialize(2048)
                val kp = kpg.generateKeyPair()
                dir.mkdirs()
                val tmp = File(dir, "$KEY_FILE.tmp")
                tmp.writeBytes(kp.private.encoded)
                tmp.setReadable(false, false); tmp.setReadable(true, true)
                if (!tmp.renameTo(f)) { f.writeBytes(kp.private.encoded); tmp.delete() }
                kp.private as RSAPrivateCrtKey
            }
            return fromPrivate(priv)
        }

        fun exists(dir: File) = File(dir, KEY_FILE).let { it.isFile && it.length() > 0 }

        fun fromPrivate(priv: RSAPrivateCrtKey): AdbKey {
            val pub = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(priv.modulus, priv.publicExponent)) as RSAPublicKey
            val cert = X509.selfSigned(priv, pub, "Fastmoor")
            return AdbKey(priv, pub, cert)
        }

        private val SHA1_DIGEST_INFO = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14)
    }

    /** AOSP RSAPublicKey struct (524 bytes, little-endian), base64 + " " + name + NUL. */
    fun adbPublicKey(name: String): ByteArray {
        val n = publicKey.modulus
        val words = 64
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = n.mod(r32).modInverse(r32).negate().mod(r32).toLong()
        val rr = BigInteger.ONE.shiftLeft(4096).mod(n)
        val buf = ByteArray(4 + 4 + 256 + 256 + 4)
        fun putLe32(off: Int, v: Long) { for (i in 0 until 4) buf[off + i] = ((v ushr (8 * i)) and 0xff).toByte() }
        fun putLeN(off: Int, v: BigInteger) {
            val be = v.toByteArray()
            var j = 0
            for (i in be.indices.reversed()) { if (j >= 256) break; buf[off + j++] = be[i] }
        }
        putLe32(0, words.toLong())
        putLe32(4, n0inv)
        putLeN(8, n)
        putLeN(8 + 256, rr)
        putLe32(8 + 512, publicKey.publicExponent.toLong())
        val b64 = Base64.getEncoder().encodeToString(buf)
        return ("$b64 $name").toByteArray(Charsets.UTF_8) + byteArrayOf(0)
    }

    /** ADB legacy AUTH signature: RSA PKCS#1 v1.5 over SHA-1 DigestInfo ‖ token (token used as the digest). */
    fun signToken(token: ByteArray): ByteArray {
        return try {
            val s = Signature.getInstance("NONEwithRSA")
            s.initSign(privateKey)
            s.update(SHA1_DIGEST_INFO + token)
            s.sign()
        } catch (e: Exception) {
            // Fallback: manual PKCS#1 type-1 padding + raw RSA.
            val k = 256
            val t = SHA1_DIGEST_INFO + token
            val em = ByteArray(k)
            em[0] = 0; em[1] = 1
            for (i in 2 until k - t.size - 1) em[i] = 0xff.toByte()
            em[k - t.size - 1] = 0
            System.arraycopy(t, 0, em, k - t.size, t.size)
            val c = javax.crypto.Cipher.getInstance("RSA/ECB/NoPadding")
            c.init(javax.crypto.Cipher.ENCRYPT_MODE, privateKey)
            c.doFinal(em)
        }
    }

    fun keyManager(): X509ExtendedKeyManager = object : X509ExtendedKeyManager() {
        private val alias = "adbkey"
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(alias)
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = alias
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = alias
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(alias)
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = alias
        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = alias
        override fun getCertificateChain(a: String?) = arrayOf(certificate)
        override fun getPrivateKey(a: String?): PrivateKey = privateKey
    }
}

/** adbd identifies peers by key (pairing) — the TLS certificate chain itself is not validated by either side. */
@Suppress("CustomX509TrustManager")
object TrustAll : X509ExtendedTrustManager() {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
    override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
}

/** Tiny DER writer for a self-signed X.509 v3 certificate (sha256WithRSAEncryption). */
internal object X509 {
    private fun len(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
        n < 0x10000 -> byteArrayOf(0x82.toByte(), (n ushr 8).toByte(), n.toByte())
        else -> byteArrayOf(0x83.toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())
    }
    private fun tlv(tag: Int, body: ByteArray) = byteArrayOf(tag.toByte()) + len(body.size) + body
    private fun seq(vararg parts: ByteArray) = tlv(0x30, parts.fold(ByteArray(0)) { a, b -> a + b })
    private fun set(vararg parts: ByteArray) = tlv(0x31, parts.fold(ByteArray(0)) { a, b -> a + b })
    private fun int(v: BigInteger) = tlv(0x02, v.toByteArray())
    private fun oid(vararg arcs: Long): ByteArray {
        val o = ByteArrayOutputStream()
        o.write((arcs[0] * 40 + arcs[1]).toInt())
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            val stack = ArrayList<Int>()
            stack.add((v and 0x7f).toInt()); v = v ushr 7
            while (v > 0) { stack.add(((v and 0x7f) or 0x80).toInt()); v = v ushr 7 }
            for (j in stack.indices.reversed()) o.write(stack[j])
        }
        return tlv(0x06, o.toByteArray())
    }
    private fun utf8(s: String) = tlv(0x0c, s.toByteArray(Charsets.UTF_8))
    private fun genTime(s: String) = tlv(0x18, s.toByteArray(Charsets.US_ASCII))
    private val NULL = byteArrayOf(0x05, 0x00)
    private fun bitString(b: ByteArray) = tlv(0x03, byteArrayOf(0) + b)
    private fun octet(b: ByteArray) = tlv(0x04, b)

    fun selfSigned(priv: PrivateKey, pub: RSAPublicKey, cn: String): X509Certificate {
        val sigAlg = seq(oid(1, 2, 840, 113549, 1, 1, 11), NULL)
        val name = seq(set(seq(oid(2, 5, 4, 3), utf8(cn))))
        val validity = seq(genTime("20260101000000Z"), genTime("20990101000000Z"))
        val spki = pub.encoded // already DER SubjectPublicKeyInfo
        val basicConstraints = seq(oid(2, 5, 29, 19), tlv(0x01, byteArrayOf(0xff.toByte())), octet(seq(tlv(0x01, byteArrayOf(0xff.toByte())))))
        val keyUsage = seq(oid(2, 5, 29, 15), tlv(0x01, byteArrayOf(0xff.toByte())), octet(tlv(0x03, byteArrayOf(0x01, 0x86.toByte()))))
        val exts = tlv(0xa3, seq(basicConstraints, keyUsage))
        val serial = BigInteger(64, java.security.SecureRandom()).add(BigInteger.ONE)
        val tbs = seq(tlv(0xa0, int(BigInteger.valueOf(2))), int(serial), sigAlg, name, validity, name, spki, exts)
        val s = Signature.getInstance("SHA256withRSA")
        s.initSign(priv)
        s.update(tbs)
        val cert = seq(tbs, sigAlg, bitString(s.sign()))
        return CertificateFactory.getInstance("X.509").generateCertificate(cert.inputStream()) as X509Certificate
    }
}
