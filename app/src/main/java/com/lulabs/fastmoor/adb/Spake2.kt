package com.lulabs.fastmoor.adb

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Minimal edwards25519 arithmetic (extended coordinates, BigInteger field) — just enough for SPAKE2.
 * Speed is irrelevant here (a pairing does ~5 scalar multiplications).
 */
internal object Ed25519 {
    val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    val L: BigInteger = BigInteger.ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))
    private val TWO = BigInteger.valueOf(2)
    val D: BigInteger = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val D2: BigInteger = D.multiply(TWO).mod(P)
    private val SQRT_M1: BigInteger = TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

    class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    val IDENTITY = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    val BASE: Point by lazy {
        val y = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
        val enc = toLe32(y) // x sign bit 0 (base point x is even)
        decode(enc) ?: error("base point")
    }

    fun add(a: Point, b: Point): Point {
        val aa = a.y.subtract(a.x).multiply(b.y.subtract(b.x)).mod(P)
        val bb = a.y.add(a.x).multiply(b.y.add(b.x)).mod(P)
        val cc = a.t.multiply(D2).multiply(b.t).mod(P)
        val dd = a.z.multiply(TWO).multiply(b.z).mod(P)
        val e = bb.subtract(aa)
        val f = dd.subtract(cc)
        val g = dd.add(cc)
        val h = bb.add(aa)
        return Point(e.multiply(f).mod(P), g.multiply(h).mod(P), f.multiply(g).mod(P), e.multiply(h).mod(P))
    }

    fun negate(a: Point): Point = Point(P.subtract(a.x).mod(P), a.y, a.z, P.subtract(a.t).mod(P))

    /** Exact integer scalar multiplication (no reduction of k), as BoringSSL's ge_scalarmult routines compute. */
    fun mul(k: BigInteger, p: Point): Point {
        require(k.signum() >= 0)
        var r = IDENTITY
        for (i in k.bitLength() - 1 downTo 0) {
            r = add(r, r)
            if (k.testBit(i)) r = add(r, p)
        }
        return r
    }

    fun encode(p: Point): ByteArray {
        val zi = p.z.modInverse(P)
        val x = p.x.multiply(zi).mod(P)
        val y = p.y.multiply(zi).mod(P)
        val out = toLe32(y)
        if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    /** Mirrors BoringSSL x25519_ge_frombytes_vartime: y taken mod p (top bit = x sign), no canonicality check. */
    fun decode(s: ByteArray): Point? {
        if (s.size != 32) return null
        val sign = (s[31].toInt() ushr 7) and 1
        val yb = s.copyOf(); yb[31] = (yb[31].toInt() and 0x7f).toByte()
        val y = fromLe(yb).mod(P)
        val u = y.multiply(y).subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y).multiply(y).add(BigInteger.ONE).mod(P)
        // x = u v^3 (u v^7)^((p-5)/8)
        val v3 = v.modPow(BigInteger.valueOf(3), P)
        val v7 = v3.multiply(v3).multiply(v).mod(P)
        var x = u.multiply(v3).multiply(u.multiply(v7).mod(P).modPow(P.subtract(BigInteger.valueOf(5)).shiftRight(3), P)).mod(P)
        val vxx = v.multiply(x).multiply(x).mod(P)
        if (vxx.subtract(u).mod(P).signum() != 0) {
            if (vxx.add(u).mod(P).signum() != 0) return null
            x = x.multiply(SQRT_M1).mod(P)
        }
        if ((if (x.testBit(0)) 1 else 0) != sign) x = P.subtract(x).mod(P)
        return Point(x, y, BigInteger.ONE, x.multiply(y).mod(P))
    }

    fun toLe32(v: BigInteger): ByteArray {
        val be = v.toByteArray()
        val out = ByteArray(32)
        var j = 0
        for (i in be.indices.reversed()) {
            if (j >= 32) break
            out[j++] = be[i]
        }
        return out
    }

    fun fromLe(b: ByteArray): BigInteger {
        val be = ByteArray(b.size + 1)
        for (i in b.indices) be[b.size - i] = b[i]
        return BigInteger(be)
    }
}

enum class Spake2Role { ALICE, BOB }

/**
 * Kotlin port of BoringSSL crypto/curve25519/spake25519.cc (Apache-2.0, Copyright 2016 The BoringSSL Authors),
 * including the "password scalar hack" (adding multiples of the group order so the scalar is ≡ 0 mod 8),
 * which adbd's BoringSSL build uses (disable_password_scalar_hack defaults to 0).
 */
class Spake2(private val role: Spake2Role, private val myName: ByteArray, private val theirName: ByteArray,
             private val random: SecureRandom = SecureRandom()) {
    companion object {
        private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        // Points from BoringSSL (generated from SHA-256 seeds "edwards25519 point generation seed (M|N)").
        internal val M_ENC = hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e")
        internal val N_ENC = hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778")
        internal val M: Ed25519.Point by lazy { Ed25519.decode(M_ENC)!! }
        internal val N: Ed25519.Point by lazy { Ed25519.decode(N_ENC)!! }
    }

    private var privateKey: BigInteger = BigInteger.ZERO
    private var passwordScalar: BigInteger = BigInteger.ZERO
    private var passwordHash: ByteArray = ByteArray(0)
    private var myMsg: ByteArray? = null
    private var done = false

    /** Test hook: fixed 64-byte "random" input. */
    internal var fixedRandom: ByteArray? = null

    fun generateMessage(password: ByteArray): ByteArray {
        check(myMsg == null)
        val tmp = fixedRandom ?: ByteArray(64).also { random.nextBytes(it) }
        // x25519_sc_reduce then left_shift_3 (multiply by the cofactor).
        privateKey = Ed25519.fromLe(tmp).mod(Ed25519.L).shiftLeft(3)
        val pub = Ed25519.mul(privateKey, Ed25519.BASE)

        val h = MessageDigest.getInstance("SHA-512").digest(password)
        passwordHash = h
        var ps = Ed25519.fromLe(h).mod(Ed25519.L)
        var order = Ed25519.L
        if (ps.testBit(0)) ps = ps.add(order)
        order = order.shiftLeft(1)
        if (ps.testBit(1)) ps = ps.add(order)
        order = order.shiftLeft(1)
        if (ps.testBit(2)) ps = ps.add(order)
        check(ps.and(BigInteger.valueOf(7)).signum() == 0)
        passwordScalar = ps

        val mask = Ed25519.mul(passwordScalar, if (role == Spake2Role.ALICE) M else N)
        val pStar = Ed25519.add(pub, mask)
        val msg = Ed25519.encode(pStar)
        myMsg = msg
        return msg.copyOf()
    }

    /** Returns the 64-byte shared key, or null if the peer message is not a curve point. */
    fun processMessage(theirMsg: ByteArray): ByteArray? {
        val mine = myMsg ?: return null
        if (done || theirMsg.size != 32) return null
        val qStar = Ed25519.decode(theirMsg) ?: return null
        val peersMask = Ed25519.mul(passwordScalar, if (role == Spake2Role.ALICE) N else M)
        val q = Ed25519.add(qStar, Ed25519.negate(peersMask))
        val dh = Ed25519.encode(Ed25519.mul(privateKey, q))
        val sha = MessageDigest.getInstance("SHA-512")
        fun lp(b: ByteArray) {
            var l = b.size.toLong()
            val le = ByteArray(8)
            for (i in 0 until 8) { le[i] = (l and 0xff).toByte(); l = l ushr 8 }
            sha.update(le); sha.update(b)
        }
        if (role == Spake2Role.ALICE) {
            lp(myName); lp(theirName); lp(mine); lp(theirMsg)
        } else {
            lp(theirName); lp(myName); lp(theirMsg); lp(mine)
        }
        lp(dh); lp(passwordHash)
        done = true
        return sha.digest()
    }
}
