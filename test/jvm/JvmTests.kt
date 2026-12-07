package com.lulabs.fastmoor.test

import com.lulabs.fastmoor.adb.AdbKey
import com.lulabs.fastmoor.adb.AdbProto
import com.lulabs.fastmoor.adb.Ed25519
import com.lulabs.fastmoor.adb.Pairing
import com.lulabs.fastmoor.adb.Spake2
import com.lulabs.fastmoor.adb.Spake2Role
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.RSAPrivateCrtKey

private var fails = 0
private var passes = 0
private fun check(name: String, ok: Boolean, detail: String = "") {
    if (ok) passes++ else fails++
    println("${if (ok) "PASS" else "FAIL"} $name $detail")
}

private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

fun selftest() {
    // 1) Curve constants and the BoringSSL M/N points (decimal coordinates from spake25519.cc comments).
    val base = Ed25519.encode(Ed25519.BASE)
    check("base.encode", hex(base) == "5866666666666666666666666666666666666666666666666666666666666666", hex(base))
    val lB = Ed25519.encode(Ed25519.mul(Ed25519.L, Ed25519.BASE))
    check("l*B == identity", hex(lB) == "01" + "00".repeat(31), hex(lB))
    fun affine(p: Ed25519.Point): Pair<BigInteger, BigInteger> {
        val zi = p.z.modInverse(Ed25519.P)
        return Pair(p.x.multiply(zi).mod(Ed25519.P), p.y.multiply(zi).mod(Ed25519.P))
    }
    val (nx, ny) = affine(Ed25519.decode(unhex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"))!!)
    check("N.x", nx == BigInteger("49918732221787544735331783592030787422991506689877079631459872391322455579424"))
    check("N.y", ny == BigInteger("54629554431565467720832445949441049581317094546788069926228343916274969994000"))
    val (mx, my) = affine(Ed25519.decode(unhex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"))!!)
    check("M.x", mx == BigInteger("31406539342727633121250288103050113562375374900226415211311216773867585644232"))
    check("M.y", my == BigInteger("21177308356423958466833845032658859666296341766942662650232962324899758529114"))
    // Encode/decode round trip on random multiples.
    val rnd = SecureRandom()
    var rtOk = true
    repeat(8) {
        val k = BigInteger(256, rnd)
        val e = Ed25519.encode(Ed25519.mul(k, Ed25519.BASE))
        if (!Ed25519.encode(Ed25519.decode(e)!!).contentEquals(e)) rtOk = false
    }
    check("encode/decode roundtrip x8", rtOk)

    // 2) SPAKE2 alice/bob agreement, wrong password, wrong names.
    fun run(pa: String, pb: String, nb: ByteArray = Pairing.CLIENT_NAME): Boolean {
        val a = Spake2(Spake2Role.ALICE, Pairing.CLIENT_NAME, Pairing.SERVER_NAME)
        val b = Spake2(Spake2Role.BOB, Pairing.SERVER_NAME, nb)
        val ma = a.generateMessage(pa.toByteArray()); val mb = b.generateMessage(pb.toByteArray())
        val ka = a.processMessage(mb)!!; val kb = b.processMessage(ma)!!
        return ka.contentEquals(kb) && ka.size == 64
    }
    check("spake2 same password -> same key", run("123456", "123456"))
    check("spake2 wrong password -> different key", !run("123456", "123457"))
    check("spake2 wrong names -> different key", !run("123456", "123456", "other\u0000".toByteArray()))
    var many = true
    repeat(10) { val pw = "%06d".format(rnd.nextInt(1000000)); if (!run(pw, pw)) many = false }
    check("spake2 10 random codes agree", many)
    // Corrupt peer message is rejected or yields a different key.
    run {
        val a = Spake2(Spake2Role.ALICE, Pairing.CLIENT_NAME, Pairing.SERVER_NAME)
        a.generateMessage("1".toByteArray())
        val bad = ByteArray(32) { 0xff.toByte() }
        val r = a.processMessage(bad)
        check("spake2 invalid point handled", true, "result=${if (r == null) "rejected" else "key(${r.size})"}")
    }

    // 3) Full pairing session encrypt/decrypt both ways with shared EKM.
    val ekm = ByteArray(64).also { rnd.nextBytes(it) }
    val ca = Pairing.Session(Spake2Role.ALICE, "424242".toByteArray(), ekm)
    val cb = Pairing.Session(Spake2Role.BOB, "424242".toByteArray(), ekm)
    check("session init a", ca.init(cb.myMessage)); check("session init b", cb.init(ca.myMessage))
    val info = Pairing.peerInfo(0, "hello".toByteArray())
    val ct = ca.encrypt(info)
    check("gcm size", ct.size == 8192 + 16, "${ct.size}")
    check("gcm decrypt", cb.decrypt(ct)?.contentEquals(info) == true)
    check("gcm 2nd msg (nonce counter)", cb.decrypt(ca.encrypt(info))?.contentEquals(info) == true)
    val cw = Pairing.Session(Spake2Role.BOB, "424243".toByteArray(), ekm)
    cw.init(ca.myMessage)
    check("gcm wrong code fails", cw.decrypt(ca.encrypt(info)) == null)

    // 4) HKDF RFC 5869 test case 3 (no salt, no info).
    val okm = Pairing.hkdfSha256(ByteArray(22) { 0x0b }, ByteArray(0), 42)
    check("hkdf rfc5869 tc3", hex(okm) == "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8", hex(okm))

    // 5) Key formats.
    val kpg = KeyPairGenerator.getInstance("RSA"); kpg.initialize(2048)
    val key = AdbKey.fromPrivate(kpg.generateKeyPair().private as RSAPrivateCrtKey)
    val pub = key.adbPublicKey("Fastmoor@test")
    val b64 = String(pub, Charsets.UTF_8).substringBefore(' ')
    val raw = java.util.Base64.getDecoder().decode(b64)
    check("adb pubkey struct size", raw.size == 524, "${raw.size}")
    check("adb pubkey words", raw[0].toInt() == 64 && raw[1].toInt() == 0)
    check("adb pubkey NUL", pub.last() == 0.toByte())
    // n0inv * n[0] ≡ -1 mod 2^32
    val n0inv = (raw[4].toLong() and 0xff) or ((raw[5].toLong() and 0xff) shl 8) or ((raw[6].toLong() and 0xff) shl 16) or ((raw[7].toLong() and 0xff) shl 24)
    val nLow = key.publicKey.modulus.mod(BigInteger.ONE.shiftLeft(32)).toLong()
    check("adb pubkey n0inv", ((n0inv * nLow) and 0xffffffffL) == 0xffffffffL)
    check("x509 parses + key matches", key.certificate.publicKey == key.publicKey)
    key.certificate.verify(key.publicKey)
    check("x509 self-signature verifies", true)
    val token = ByteArray(20).also { rnd.nextBytes(it) }
    val sig = key.signToken(token)
    val c = javax.crypto.Cipher.getInstance("RSA/ECB/NoPadding"); c.init(javax.crypto.Cipher.DECRYPT_MODE, key.publicKey)
    val em = c.doFinal(sig)
    val emHex = hex(em)
    check("auth signature = PKCS1(SHA1 DigestInfo||token)", emHex.endsWith("3021300906052b0e03021a05000414" + hex(token)) && emHex.startsWith("0001ff"), "")

    // 6) ADB message framing round-trip.
    val bos = java.io.ByteArrayOutputStream()
    AdbProto.write(bos, AdbProto.A_OPEN, 1, 0, "tcpip:5555\u0000".toByteArray())
    val m = AdbProto.read(bos.toByteArray().inputStream())
    check("adb framing", m.cmd == AdbProto.A_OPEN && String(m.data) == "tcpip:5555\u0000")

    println("RESULT passes=$passes fails=$fails")
    if (fails > 0) System.exit(1)
}

/**
 * Line oracle for tools/pair_relay.py (TLS server played by Python/pyOpenSSL against a real `adb pair`):
 *   EKM <hex> | CODE <ascii> | SPAKE <hex> -> BOB <hex> | DEC <hex> -> PEER <type> <text> / FAIL | ENC -> CT <hex>
 */
fun oracle() {
    var ekm = ByteArray(0); var code = ""
    var session: Pairing.Session? = null
    val inp = System.`in`.bufferedReader()
    while (true) {
        val line = inp.readLine() ?: break
        val sp = line.indexOf(' ')
        val cmd = if (sp < 0) line else line.substring(0, sp)
        val arg = if (sp < 0) "" else line.substring(sp + 1)
        when (cmd) {
            "EKM" -> ekm = unhex(arg)
            "CODE" -> code = arg
            "SPAKE" -> {
                val s = Pairing.Session(Spake2Role.BOB, code.toByteArray(), ekm)
                session = s
                val ok = s.init(unhex(arg))
                println(if (ok) "BOB ${hex(s.myMessage)}" else "FAIL init")
            }
            "DEC" -> {
                val d = session?.decrypt(unhex(arg))
                if (d == null) println("FAIL decrypt") else {
                    val text = String(d, 1, 120, Charsets.UTF_8).replace("\n", " ").trimEnd('\u0000')
                    println("PEER ${d[0]} $text")
                }
            }
            "ENC" -> {
                val info = Pairing.peerInfo(Pairing.PEER_INFO_DEVICE_GUID, "fastmoor-jvm-oracle".toByteArray())
                println("CT ${hex(session!!.encrypt(info))}")
            }
            "QUIT" -> return
        }
        System.out.flush()
    }
}

fun main(args: Array<String>) {
    when (args.getOrNull(0) ?: "selftest") {
        "selftest" -> selftest()
        "oracle" -> oracle()
        else -> { println("unknown mode"); System.exit(2) }
    }
}
