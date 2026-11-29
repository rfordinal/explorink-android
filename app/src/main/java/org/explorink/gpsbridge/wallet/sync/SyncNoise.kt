package org.explorink.gpsbridge.wallet.sync

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The four primitives `Noise_*_25519_AESGCM_SHA256` needs, and nothing else.
 *
 * An interface for the same reason the device's `SyncNoise.h` takes its primitives
 * injected: the protocol below is arithmetic over these, and an iOS port binds
 * CryptoKit here and lifts [NoiseInitiator] unchanged.
 */
interface SyncPrimitives {
    fun dh(privateKey: ByteArray, publicKey: ByteArray): ByteArray
    fun publicKey(privateKey: ByteArray): ByteArray
    fun random(n: Int): ByteArray

    /** AES-256-GCM, 12-byte nonce, ciphertext with the 16-byte tag behind it. */
    fun seal(key: ByteArray, nonce: ByteArray, ad: ByteArray, plaintext: ByteArray): ByteArray

    /** The inverse of [seal]; null when the tag does not verify. */
    fun open(key: ByteArray, nonce: ByteArray, ad: ByteArray, ciphertext: ByteArray): ByteArray?

    fun sha256(data: ByteArray): ByteArray
    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray
}

/**
 * The JVM / Android binding. `javax.crypto` has AES-GCM, SHA-256 and HMAC on every
 * API level this app supports; X25519 is [X25519] for the reason given there.
 */
object JcaSyncPrimitives : SyncPrimitives {
    private val rng = SecureRandom()

    override fun dh(privateKey: ByteArray, publicKey: ByteArray): ByteArray =
        X25519.agree(privateKey, publicKey)

    override fun publicKey(privateKey: ByteArray): ByteArray = X25519.publicKey(privateKey)

    override fun random(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }

    override fun seal(key: ByteArray, nonce: ByteArray, ad: ByteArray, plaintext: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        if (ad.isNotEmpty()) c.updateAAD(ad)
        return c.doFinal(plaintext)
    }

    override fun open(key: ByteArray, nonce: ByteArray, ad: ByteArray, ciphertext: ByteArray): ByteArray? {
        if (ciphertext.size < NoiseInitiator.TAG_LEN) return null
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            if (ad.isNotEmpty()) c.updateAAD(ad)
            c.doFinal(ciphertext)
        } catch (e: AEADBadTagException) {
            null
        }
    }

    override fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    override fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        return m.doFinal(data)
    }
}

/**
 * One direction of a Noise transport: a key and a 64-bit counter (Noise spec 5.1).
 *
 * The counter is the replay and reorder defence inside a session: each message
 * spends one nonce, so a frame repeated or swapped fails its tag on the other side.
 * **Every sealed status line from the device must be opened exactly once, in
 * arrival order**, or this side's counter falls behind and every later line fails.
 */
class NoiseCipher internal constructor(
    private val c: SyncPrimitives,
    private val key: ByteArray,
) {
    private var n: Long = 0

    fun encrypt(ad: ByteArray, plaintext: ByteArray): ByteArray {
        check(n != -1L) { "nonce exhausted" }
        return c.seal(key, nonce(n++), ad, plaintext)
    }

    /** Null when the tag fails. The counter only moves on success (spec 5.1). */
    fun decrypt(ad: ByteArray, ciphertext: ByteArray): ByteArray? {
        check(n != -1L) { "nonce exhausted" }
        val out = c.open(key, nonce(n), ad, ciphertext) ?: return null
        n++
        return out
    }

    /** Overwrite the key. Called when the session ends: it dies with the sync. */
    fun wipe() = key.fill(0)

    companion object {
        /** AESGCM's Noise nonce: 4 zero bytes, then the counter big-endian (spec 12.3). */
        fun nonce(n: Long): ByteArray {
            val out = ByteArray(12)
            for (i in 0 until 8) out[4 + i] = (n ushr (56 - 8 * i)).toByte()
            return out
        }
    }
}

/**
 * The initiator half of `Noise_IK_25519_AESGCM_SHA256` and
 * `Noise_IKpsk2_25519_AESGCM_SHA256`, from the Noise spec (revision 34) and nothing
 * else: CipherState, SymmetricState and the two token sequences.
 *
 *     <- s
 *     ...
 *     -> e, es, s, ss
 *     <- e, ee, se          (IKpsk2: then psk)
 *
 * **Only the initiator.** The phone always calls (firmware `docs/sync-channel.md`,
 * "Why IK and not KK"); a responder here would be code nothing runs.
 *
 * **Not composed by hand.** The device's rule for this channel is "a named pattern,
 * checked against published vectors", and this file is held to it: `SyncNoiseTest`
 * runs cacophony's two vectors for these exact protocol names byte for byte, the
 * same two the firmware's `SyncNoiseTest.cpp` runs, and `SyncChannelInteropTest`
 * replays transcripts written by `tools/syncchannel.py` (Python `noiseprotocol`).
 *
 * [ephemeral] is injectable only so the vectors can be run; the product always
 * draws a fresh one, which is what makes a recorded sync impossible to replay.
 */
class NoiseInitiator(
    private val c: SyncPrimitives,
    psk: ByteArray?,
    prologue: ByteArray,
    staticPrivate: ByteArray,
    private val remoteStatic: ByteArray,
    ephemeral: ByteArray? = null,
) {
    // Own copies, so [wipe] can overwrite them without reaching into arrays the
    // caller may still use (a test that pairs and then opens with one key).
    private val psk: ByteArray? = psk?.copyOf()
    private val staticPrivate: ByteArray = staticPrivate.copyOf()
    private val pskMode = psk != null
    private val e = ephemeral?.copyOf() ?: c.random(32)
    private var h: ByteArray
    private var ck: ByteArray
    private var k: ByteArray? = null
    private var n: Long = 0
    private var stage = 0

    init {
        require(staticPrivate.size == 32 && remoteStatic.size == 32) { "keys are 32 bytes" }
        require(psk == null || psk.size == 32) { "psk is 32 bytes" }
        val name = (if (pskMode) NAME_IKPSK2 else NAME_IK).toByteArray(Charsets.US_ASCII)
        h = if (name.size <= HASH_LEN) name.copyOf(HASH_LEN) else c.sha256(name)
        ck = h.copyOf()
        mixHash(prologue)
        mixHash(remoteStatic)
    }

    /** `-> e, es, s, ss` with [payload]; the bytes of Noise message 1. */
    fun writeMessage1(payload: ByteArray = ByteArray(0)): ByteArray {
        check(stage == 0) { "message 1 already written" }
        stage = 1
        val ePub = c.publicKey(e)
        mixHash(ePub)
        if (pskMode) mixKey(ePub)
        mixKeyWiping(c.dh(e, remoteStatic))
        val sEnc = encryptAndHash(c.publicKey(staticPrivate))
        mixKeyWiping(c.dh(staticPrivate, remoteStatic))
        val pEnc = encryptAndHash(payload)
        return ePub + sEnc + pEnc
    }

    /**
     * `<- e, ee, se[, psk]`. Returns the payload, or null when the message does not
     * verify -- a wrong psk, or a responder that is not [remoteStatic]: the tag on
     * the payload is the first thing that depends on both.
     */
    fun readMessage2(message: ByteArray): ByteArray? {
        check(stage == 1) { "message 1 not written" }
        stage = 2
        if (message.size < 32 + TAG_LEN) return null
        val re = message.copyOfRange(0, 32)
        mixHash(re)
        if (pskMode) mixKey(re)
        try {
            mixKeyWiping(c.dh(e, re))
            mixKeyWiping(c.dh(staticPrivate, re))
        } catch (x: IllegalArgumentException) {
            return null
        }
        if (pskMode) mixKeyAndHash(psk!!)
        val out = decryptAndHash(message.copyOfRange(32, message.size)) ?: return null
        stage = 3
        return out
    }

    /** The handshake hash, for the vectors. */
    val handshakeHash: ByteArray get() = h.copyOf()

    /** The two transport ciphers, initiator's send first (spec 5.2, `Split()`). */
    fun split(): Pair<NoiseCipher, NoiseCipher> {
        check(stage == 3) { "handshake not finished" }
        val (k1, k2) = hkdf(ck, ByteArray(0), 2)
        wipe()
        return NoiseCipher(c, k1) to NoiseCipher(c, k2)
    }

    /**
     * Overwrite every secret this handshake holds: the ephemeral, the chaining
     * key, the current key, and its own copies of the static key and the psk.
     * After a split or a failure nothing here is needed again. The caller wipes
     * the arrays it passed in.
     */
    fun wipe() {
        e.fill(0)
        ck.fill(0)
        k?.fill(0)
        staticPrivate.fill(0)
        psk?.fill(0)
        stage = 4
    }

    private fun mixHash(data: ByteArray) {
        h = c.sha256(h + data)
    }

    // The chaining key and the key it replaces are overwritten, not dropped for
    // the collector: they are secrets, and a heap dump should not hold the
    // handshake's history.
    private fun mixKey(ikm: ByteArray) {
        val (newCk, tempK) = hkdf(ck, ikm, 2)
        ck.fill(0)
        k?.fill(0)
        ck = newCk
        k = tempK
        n = 0
    }

    /** [mixKey] on a DH output, which is a secret too and is overwritten after. */
    private fun mixKeyWiping(dhOut: ByteArray) {
        mixKey(dhOut)
        dhOut.fill(0)
    }

    private fun mixKeyAndHash(ikm: ByteArray) {
        val out = hkdf(ck, ikm, 3)
        ck.fill(0)
        k?.fill(0)
        ck = out[0]
        mixHash(out[1])
        k = out[2]
        n = 0
    }

    private fun encryptAndHash(plaintext: ByteArray): ByteArray {
        val key = k
        val ct = if (key == null) plaintext else c.seal(key, NoiseCipher.nonce(n++), h, plaintext)
        mixHash(ct)
        return ct
    }

    private fun decryptAndHash(ciphertext: ByteArray): ByteArray? {
        val key = k
        val pt = if (key == null) ciphertext else (c.open(key, NoiseCipher.nonce(n), h, ciphertext) ?: return null)
        if (key != null) n++
        mixHash(ciphertext)
        return pt
    }

    private fun hkdf(chainingKey: ByteArray, ikm: ByteArray, outputs: Int): List<ByteArray> {
        val temp = c.hmacSha256(chainingKey, ikm)
        val out = ArrayList<ByteArray>(outputs)
        var prev = ByteArray(0)
        for (i in 1..outputs) {
            prev = c.hmacSha256(temp, prev + byteArrayOf(i.toByte()))
            out.add(prev)
        }
        temp.fill(0)
        return out
    }

    companion object {
        const val NAME_IK = "Noise_IK_25519_AESGCM_SHA256"
        const val NAME_IKPSK2 = "Noise_IKpsk2_25519_AESGCM_SHA256"
        const val HASH_LEN = 32
        const val TAG_LEN = 16
    }
}
