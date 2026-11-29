package org.explorink.gpsbridge.wallet.sync

import java.util.Base64

/**
 * The phone's half of the wallet sync channel (T-174, device half T-2098).
 *
 * The wire is the firmware's `src/activities/wallet/SyncChannel.h` header comment,
 * and the reference sender is the parent repo's `tools/syncchannel.py`; this file
 * follows both line by line, and `SyncChannelInteropTest` holds it to the bytes the
 * Python one writes. Version 1:
 *
 *     in  (transfer characteristic, one write each)
 *       0x10 PAIR    u8 version, Noise_IKpsk2 message 1   (98 bytes in all)
 *       0x11 OPEN    u8 version, Noise_IK message 1       (98 bytes in all)
 *       0x12 SEALED  one transport message: inner frame + 16-byte tag
 *     inner frames: 0x01..0x03 the plain transfer frames, 0x30 PAIRED
 *     out (status characteristic, one line each)
 *       NX2 <base64>  Noise message 2
 *       NXS <base64>  one sealed status line
 *       ERR <reason>  the channel refusing, in the clear
 *
 * Pure Kotlin, no Android import: the iOS port lifts this file
 * (`docs/android-wallet.md` 14.1, `docs/ios-app-plan.md`).
 */
object SyncWire {
    const val VERSION = 1
    const val OP_PAIR = 0x10
    const val OP_OPEN = 0x11
    const val OP_SEALED = 0x12
    const val INNER_PAIRED = 0x30
    val PROLOGUE = "explorink-sync/1".toByteArray(Charsets.US_ASCII)

    /** 2 + 32 (e) + 48 (s, sealed) + 16 (empty payload's tag). */
    const val HANDSHAKE_FRAME_LEN = 98

    /** The smallest ATT MTU that carries a handshake frame in one write. */
    const val MIN_MTU = HANDSHAKE_FRAME_LEN + 3

    /** One opcode byte in front of a sealed frame, the tag behind it. */
    const val SEALED_OVERHEAD = 1 + NoiseInitiator.TAG_LEN

    /** NimBLE caps one write at 512 bytes whatever the MTU (`SyncChannel.h`, kMaxFrameLen). */
    const val MAX_FRAME_LEN = 512
}

class SyncChannelException(message: String) : Exception(message)

/**
 * What the QR on the device's pairing screen carries: `EXPLORINK1:` and Base45
 * (RFC 9285) of the device's static public key and a one-time 32-byte secret.
 *
 * The secret is the psk of the pairing handshake. It is a secret for as long as
 * it lives -- one attempt, 90 s, never redrawn -- so this object is held only for
 * the one pairing it is for and never written anywhere.
 */
class PairingCode(val devicePublic: ByteArray, val psk: ByteArray) {
    companion object {
        const val PREFIX = "EXPLORINK1:"
        private const val B45 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:"

        fun parse(text: String): PairingCode {
            val t = text.trim()
            if (!t.startsWith(PREFIX)) {
                if (t.startsWith("EXPLORINK")) {
                    throw SyncChannelException("pairing code is another wire version; update the app")
                }
                throw SyncChannelException("not an ExplorInk pairing code")
            }
            val raw = base45Decode(t.substring(PREFIX.length))
            if (raw.size != 64) throw SyncChannelException("pairing code has the wrong length")
            return PairingCode(raw.copyOfRange(0, 32), raw.copyOfRange(32, 64))
        }

        /** RFC 9285: three characters make two bytes, a trailing pair makes one. */
        fun base45Decode(text: String): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            var i = 0
            while (i < text.length) {
                val chunk = text.substring(i, minOf(i + 3, text.length))
                var v = 0
                var m = 1
                for (ch in chunk) {
                    val d = B45.indexOf(ch)
                    if (d < 0) throw SyncChannelException("pairing code has a character outside Base45")
                    v += d * m
                    m *= 45
                }
                when {
                    chunk.length == 3 && v <= 0xFFFF -> {
                        out.write(v shr 8)
                        out.write(v and 0xFF)
                    }
                    chunk.length == 2 && v <= 0xFF -> out.write(v)
                    else -> throw SyncChannelException("pairing code is not valid Base45")
                }
                i += 3
            }
            return out.toByteArray()
        }
    }
}

/**
 * One handshake and the transport keys after it: the same object as
 * `syncchannel.Session` in the parent repo's `tools/syncchannel.py`.
 *
 * A session is one sync, or one pairing, and nothing outlives it: the keys are
 * derived from two fresh ephemerals, are never K, never reach any file, and are
 * overwritten by [close]. A [pairing] session ends after `OK paired` on the device
 * side too, so a pairing never leaves a session that could carry a transfer.
 */
class SyncSession(
    private val c: SyncPrimitives,
    phonePrivate: ByteArray,
    val devicePublic: ByteArray,
    psk: ByteArray? = null,
    ephemeral: ByteArray? = null,
) {
    val pairing: Boolean = psk != null
    private var hs: NoiseInitiator? =
        NoiseInitiator(c, psk, SyncWire.PROLOGUE, phonePrivate, devicePublic, ephemeral)
    private var send: NoiseCipher? = null
    private var recv: NoiseCipher? = null

    val established: Boolean get() = send != null

    /** Frame 1: PAIR or OPEN, the version, Noise message 1. */
    fun hello(): ByteArray {
        val h = hs ?: throw IllegalStateException("session already used")
        val op = if (pairing) SyncWire.OP_PAIR else SyncWire.OP_OPEN
        return byteArrayOf(op.toByte(), SyncWire.VERSION.toByte()) + h.writeMessage1()
    }

    /**
     * Read the device's answer to [hello]: `NX2 <base64>`. Anything else is the
     * device refusing, and its text is the reason (`ERR not paired`,
     * `ERR not accepted`, `ERR no pairing code`, ...).
     */
    fun finish(line: String) {
        val h = hs ?: throw IllegalStateException("session already used")
        if (!line.startsWith("NX2 ")) throw SyncChannelException(line)
        val msg = try {
            Base64.getDecoder().decode(line.substring(4).trim())
        } catch (e: IllegalArgumentException) {
            throw SyncChannelException("handshake reply is not base64")
        }
        // A wrong psk or a wrong device key: the tag on message 2 fails.
        h.readMessage2(msg)
            ?: throw SyncChannelException("handshake failed: wrong pairing code, or a different device")
        val (s, r) = h.split()
        send = s
        recv = r
        hs = null
    }

    /** One inner frame, sealed: `0x12` and a transport message. */
    fun seal(inner: ByteArray): ByteArray {
        val s = send ?: throw IllegalStateException("no session")
        require(inner.size + SyncWire.SEALED_OVERHEAD <= SyncWire.MAX_FRAME_LEN) { "inner frame too long" }
        return byteArrayOf(SyncWire.OP_SEALED.toByte()) + s.encrypt(ByteArray(0), inner)
    }

    /**
     * One status line in the clear.
     *
     * - `NXS <base64>`: opened. One that will not open is [NOT_OPENED] -- the
     *   device ends the session on its side for the same fault, so it is a
     *   failure, not something to skip.
     * - `ERR <reason>`: as is. The device's only plain output inside a session is
     *   a refusal (`SyncChannel.h`, `refuse()`, `abandon()`, `fail()`).
     * - anything else: [UNSEALED]. The device seals every success line, so a plain
     *   `OK` or `RDY` here was not written by it, and believing one would let
     *   whoever relays the unpaired BLE link confirm a file that never landed.
     */
    fun openLine(line: String): String {
        if (line.startsWith("ERR ")) return line
        if (!line.startsWith("NXS ")) return UNSEALED
        val r = recv ?: return NOT_OPENED
        val ct = try {
            Base64.getDecoder().decode(line.substring(4).trim())
        } catch (e: IllegalArgumentException) {
            return NOT_OPENED
        }
        val pt = r.decrypt(ByteArray(0), ct) ?: return NOT_OPENED
        return String(pt, Charsets.UTF_8)
    }

    /**
     * The session is over: overwrite its keys. Best effort on the JVM -- the
     * platform AES key spec keeps its own copy for the life of a cipher object --
     * but nothing this class holds outlives the call.
     */
    fun close() {
        send?.wipe()
        recv?.wipe()
        hs?.wipe()
        send = null
        recv = null
        hs = null
    }

    companion object {
        const val NOT_OPENED = "ERR status line did not open"
        const val UNSEALED = "ERR unsealed status line in a session"
    }
}
