package org.explorink.gpsbridge.wallet.sync

/**
 * X25519 (RFC 7748), in plain Kotlin.
 *
 * **Why not the platform's.** `KeyAgreement.getInstance("XDH")` is a JDK 11 name;
 * Android's providers do not promise it at this app's `minSdk 31`, and an app whose
 * pairing works on one phone and throws `NoSuchAlgorithmException` on another is
 * worse than one more file. The device side injects its primitive the same way
 * (`SyncCryptoDevice.cpp` binds mbedtls), and an iOS port binds CryptoKit's
 * `Curve25519.KeyAgreement` -- this file is the Android binding, not the protocol.
 *
 * **Where it comes from.** A line-for-line port of TweetNaCl's
 * `crypto_scalarmult` (public domain, Bernstein et al.): sixteen 16-bit limbs held
 * in `Long`, a Montgomery ladder with a constant-time conditional swap, no branch
 * and no table lookup on a secret. Checked against the RFC 7748 section 5.2 and
 * 6.1 vectors and, on the JVM, against the JDK's own XDH on random keys
 * (`X25519Test`). Both checks exist because a field-arithmetic slip produces a
 * wrong but plausible 32 bytes, never an exception.
 */
object X25519 {

    private val BASE = ByteArray(32).also { it[0] = 9 }
    private val A24 = longArrayOf(0xDB41, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)

    /** The public key for a 32-byte private key (clamped here, as RFC 7748 says). */
    fun publicKey(privateKey: ByteArray): ByteArray = scalarMult(privateKey, BASE)

    /** The shared secret. Throws on a low-order peer key (all-zero output). */
    fun agree(privateKey: ByteArray, peerPublic: ByteArray): ByteArray {
        val out = scalarMult(privateKey, peerPublic)
        var acc = 0
        for (b in out) acc = acc or b.toInt()
        // RFC 7748 section 6.1: a peer key of small order yields zero. Noise says
        // a DH that fails is a handshake that fails, never a key of zeros.
        require(acc != 0) { "low-order public key" }
        return out
    }

    fun scalarMult(n: ByteArray, p: ByteArray): ByteArray {
        require(n.size == 32 && p.size == 32) { "X25519 needs 32-byte inputs" }
        val z = n.copyOf()
        z[31] = ((z[31].toInt() and 127) or 64).toByte()
        z[0] = (z[0].toInt() and 248).toByte()
        val x = LongArray(16)
        unpack(x, p)
        val a = LongArray(16)
        val b = x.copyOf()
        val c = LongArray(16)
        val d = LongArray(16)
        val e = LongArray(16)
        val f = LongArray(16)
        a[0] = 1
        d[0] = 1
        for (i in 254 downTo 0) {
            val r = (z[i ushr 3].toInt() ushr (i and 7)) and 1
            sel(a, b, r)
            sel(c, d, r)
            add(e, a, c)
            sub(a, a, c)
            add(c, b, d)
            sub(b, b, d)
            mul(d, e, e)
            mul(f, a, a)
            mul(a, c, a)
            mul(c, b, e)
            add(e, a, c)
            sub(a, a, c)
            mul(b, a, a)
            sub(c, d, f)
            mul(a, c, A24)
            add(a, a, d)
            mul(c, c, a)
            mul(a, d, f)
            mul(d, b, x)
            mul(b, e, e)
            sel(a, b, r)
            sel(c, d, r)
        }
        inv(c, c)
        mul(a, a, c)
        val out = ByteArray(32)
        pack(out, a)
        return out
    }

    private fun car(o: LongArray) {
        for (i in 0 until 16) {
            o[i] += 1L shl 16
            val c = o[i] shr 16
            if (i < 15) o[i + 1] += c - 1 else o[0] += 38 * (c - 1)
            o[i] -= c shl 16
        }
    }

    /** Swap p and q when b is 1, in constant time. */
    private fun sel(p: LongArray, q: LongArray, b: Int) {
        val c = (b - 1).toLong().inv()
        for (i in 0 until 16) {
            val t = c and (p[i] xor q[i])
            p[i] = p[i] xor t
            q[i] = q[i] xor t
        }
    }

    private fun pack(o: ByteArray, n: LongArray) {
        val m = LongArray(16)
        val t = n.copyOf()
        car(t)
        car(t)
        car(t)
        for (j in 0 until 2) {
            m[0] = t[0] - 0xffed
            for (i in 1 until 15) {
                m[i] = t[i] - 0xffff - ((m[i - 1] shr 16) and 1)
                m[i - 1] = m[i - 1] and 0xffff
            }
            m[15] = t[15] - 0x7fff - ((m[14] shr 16) and 1)
            val b = ((m[15] shr 16) and 1).toInt()
            m[14] = m[14] and 0xffff
            sel(t, m, 1 - b)
        }
        for (i in 0 until 16) {
            o[2 * i] = (t[i] and 0xff).toByte()
            o[2 * i + 1] = (t[i] shr 8).toByte()
        }
    }

    private fun unpack(o: LongArray, n: ByteArray) {
        for (i in 0 until 16) {
            o[i] = (n[2 * i].toLong() and 0xff) + ((n[2 * i + 1].toLong() and 0xff) shl 8)
        }
        o[15] = o[15] and 0x7fff
    }

    private fun add(o: LongArray, a: LongArray, b: LongArray) {
        for (i in 0 until 16) o[i] = a[i] + b[i]
    }

    private fun sub(o: LongArray, a: LongArray, b: LongArray) {
        for (i in 0 until 16) o[i] = a[i] - b[i]
    }

    private fun mul(o: LongArray, a: LongArray, b: LongArray) {
        val t = LongArray(31)
        for (i in 0 until 16) for (j in 0 until 16) t[i + j] += a[i] * b[j]
        for (i in 0 until 15) t[i] += 38 * t[i + 16]
        for (i in 0 until 16) o[i] = t[i]
        car(o)
        car(o)
    }

    private fun inv(o: LongArray, i: LongArray) {
        val c = i.copyOf()
        for (a in 253 downTo 0) {
            mul(c, c, c)
            if (a != 2 && a != 4) mul(c, c, i)
        }
        for (k in 0 until 16) o[k] = c[k]
    }
}
