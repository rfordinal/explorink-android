package org.explorink.gpsbridge.wallet.sync

import org.explorink.gpsbridge.wallet.WalletBleTransport

/**
 * The sync channel on a live BLE link: the handshake, then every frame sealed and
 * every status line opened.
 *
 * It sits **between** the raw transfer characteristic and [WalletBleTransport], and
 * neither of those changes shape: the transport still talks to a
 * [WalletBleTransport.FrameSink] and still reads `RDY`/`OK`/`ERR` lines, the sink
 * underneath still writes bytes. That is the device side's shape too -- the channel
 * is a layer in front of the receiver, not a new protocol beside it (firmware
 * `docs/sync-channel.md`, "Where the channel lives").
 *
 * ## One owner of the status line while it is up
 *
 * From the hello to [close], **every** status line goes through [onStatusLine]. The
 * transport's counter on the device side and [SyncSession]'s here advance together,
 * one per sealed line, so a line opened twice, skipped, or handed to another
 * listener (the tile fetcher) desynchronises the session for good. The service
 * routes to this object first for exactly that reason.
 *
 * ## What it does not decide
 *
 * Whether the rider has pressed **Receive documents** on the device is the device's
 * call (T-2097, "one accept, one sync"); this object reports `ERR not accepted` and
 * stops. It holds no timer of its own beyond the reply timeout.
 *
 * Pure Kotlin: the callback types are this app's own interfaces, no Android type.
 */
class SyncLink(
    private val raw: WalletBleTransport.FrameSink,
    private val scheduler: WalletBleTransport.Scheduler,
    private val c: SyncPrimitives = JcaSyncPrimitives,
) {
    enum class State { IDLE, HANDSHAKE, OPEN, PAIRING_CONFIRM, CLOSED }

    var state: State = State.IDLE
        private set

    private var session: SyncSession? = null
    private var onHandshake: ((String?) -> Unit)? = null
    private var onPaired: ((String?) -> Unit)? = null
    private var timeout: WalletBleTransport.Scheduler.Cancellable? = null

    /** Called once each time a live session (handshake, open or pairing) ends. */
    var onClosed: (() -> Unit)? = null

    /** Where opened status lines go while a sync session is up: the transport. */
    var lineListener: ((String) -> Unit)? = null

    /** True while the session in flight is a pairing rather than a sync. */
    val pairing: Boolean get() = active && session?.pairing == true

    /** True while this object owns the status line. */
    val active: Boolean get() = state == State.HANDSHAKE || state == State.OPEN || state == State.PAIRING_CONFIRM

    /**
     * Start a sync session: `OPEN` with the key this phone is paired under.
     * [done] gets null on success, or the reason in words.
     */
    fun open(phonePrivate: ByteArray, devicePublic: ByteArray, done: (String?) -> Unit) =
        start(SyncSession(c, phonePrivate, devicePublic), done)

    /**
     * Pair: `PAIR` with the QR's psk, then the sealed `PAIRED` byte, then wait for
     * `OK paired`. [done] gets null when the device stored this phone. The device
     * closes the session after it, so nothing is left that could carry a transfer.
     */
    fun pair(phonePrivate: ByteArray, code: PairingCode, done: (String?) -> Unit) {
        start(SyncSession(c, phonePrivate, code.devicePublic, code.psk)) { err ->
            if (err != null) {
                done(err)
                return@start
            }
            state = State.PAIRING_CONFIRM
            onPaired = done
            arm("no answer to PAIRED")
            sendSealed(byteArrayOf(SyncWire.INNER_PAIRED.toByte())) { ok, why ->
                if (!ok) finishPairing("PAIRED write failed: ${why ?: "?"}")
            }
        }
    }

    private fun start(s: SyncSession, done: (String?) -> Unit) {
        // One session at a time. A second start used to close() the first one --
        // a double tap, or a pairing started mid-sync, wiped the keys under a
        // transfer in flight and the device then saw a second OPEN under one accept,
        // which it refuses (review 2026-11-29). Refuse the newcomer instead.
        if (active) {
            s.close()
            done("a sync session is already running")
            return
        }
        close()
        if (!raw.isConnected()) {
            s.close()
            done("not connected")
            return
        }
        // A handshake frame is 98 bytes and must go in one write; a smaller MTU
        // gets "short frame" from the device rather than a half-read hello.
        if (raw.maxChunkPayload() + TRANSFER_CHUNK_HEADER < SyncWire.HANDSHAKE_FRAME_LEN) {
            s.close()
            done("link MTU too small for the handshake")
            return
        }
        // Message 1 runs two DHs against the device key from the QR (or the table).
        // A low-order key -- a crafted QR -- makes X25519 refuse, and that refusal
        // must be an answer, not an uncaught exception on the main thread.
        val hello = try {
            s.hello()
        } catch (e: IllegalArgumentException) {
            s.close()
            done("not a valid device key")
            return
        }
        session = s
        state = State.HANDSHAKE
        onHandshake = done
        arm("no handshake reply")
        raw.sendFrame(hello) { ok, why ->
            if (!ok && session === s && state == State.HANDSHAKE) {
                finishHandshake("hello write failed: ${why ?: "?"}")
            }
        }
    }

    /**
     * Every status line while [active]. Returns false when this object does not own
     * the line, so the caller can hand it to the tile side.
     *
     * **Inside a session only two kinds of line are believed**: a sealed `NXS` line
     * that opens, and a plain `ERR`, which is all the device ever sends in the clear
     * there (`SyncChannel.h`, `refuse()`/`abandon()`/`fail()`; a success line is
     * always sealed). BLE here is unpaired, so anyone relaying the link can inject
     * a line. A plain `OK ...` taken at its word would confirm a file that never
     * landed, and a plain `OK paired` would store a pairing the device refused
     * (review 2026-11-29). An `ERR` taken at its word only fails a sync, which the
     * same attacker could do by dropping frames.
     */
    fun onStatusLine(line: String): Boolean {
        val s = session ?: return false
        when (state) {
            State.HANDSHAKE -> {
                // Only the answer to the hello ends the handshake. A stray plain
                // line (a tile verdict left over from before) is not one, and must
                // not abort it.
                if (!line.startsWith("NX2 ") && !line.startsWith("ERR ")) return true
                try {
                    s.finish(line)
                    state = State.OPEN
                    finishHandshake(null)
                } catch (e: SyncChannelException) {
                    finishHandshake(e.message ?: "handshake failed")
                }
            }
            State.PAIRING_CONFIRM -> {
                // Same filter as the handshake: the answer is a sealed line or a
                // plain refusal. A stray plain line is not it, and ending the
                // pairing on one could strand a pairing the device already stored.
                if (!line.startsWith("NXS ") && !line.startsWith("ERR ")) return true
                val text = s.openLine(line)
                finishPairing(if (line.startsWith("NXS ") && text == "OK paired") null else text)
            }
            State.OPEN -> {
                val text = s.openLine(line)
                // A line that does not open, or one the device would never send
                // in the clear, means the session is over on its side or is under
                // attack on this one. Either way it carries nothing further, and
                // it is closed **before** the transport hears it: the transport
                // answers an ERR by starting the next file at once, and that frame
                // must find the sink disconnected, not be sealed under a session
                // about to be wiped (review round 2, 2026-11-29).
                if (text == SyncSession.NOT_OPENED || text == SyncSession.UNSEALED ||
                    text == "ERR no session" || text == "ERR bad sealed frame") {
                    val listener = lineListener
                    close("session ended: $text")
                    listener?.invoke(text)
                } else {
                    lineListener?.invoke(text)
                }
            }
            else -> return false
        }
        return true
    }

    /** The link dropped: the device has forgotten the session, so do we. */
    fun onDisconnected() = close("disconnected")

    /**
     * The sink [WalletBleTransport] writes through while the session is open: each
     * frame sealed, and a chunk budget 17 bytes smaller than the raw one (one opcode
     * byte, one tag).
     */
    val sealedSink: WalletBleTransport.FrameSink = object : WalletBleTransport.FrameSink {
        override fun maxChunkPayload(): Int =
            maxOf(1, minOf(raw.maxChunkPayload() + TRANSFER_CHUNK_HEADER, SyncWire.MAX_FRAME_LEN) -
                TRANSFER_CHUNK_HEADER - SyncWire.SEALED_OVERHEAD)

        override fun sendFrame(frame: ByteArray, done: (Boolean, String?) -> Unit) = sendSealed(frame, done)

        override fun isConnected(): Boolean = state == State.OPEN && raw.isConnected()

        override fun setFastLink(fast: Boolean) = raw.setFastLink(fast)
    }

    private fun sendSealed(inner: ByteArray, done: (Boolean, String?) -> Unit) {
        val s = session
        if (s == null || !s.established) {
            done(false, "no session")
            return
        }
        // Sealed here, on the caller's thread, in send order: the nonce is spent
        // when the frame is made, so frames must reach the wire in the order they
        // were sealed. WalletBleTransport writes one frame at a time and waits for
        // the write response, which keeps that order.
        raw.sendFrame(s.seal(inner)) { ok, why ->
            // **A write that failed has spent its nonce anyway.** Whether the
            // device saw it or not, the two counters can no longer be trusted to
            // agree, and a retry sealed under the next nonce would fail on the
            // device and end the session there. So a failed write ends it here,
            // first: [sealedSink] then reads disconnected, which is what stops
            // WalletBleTransport's same-offset retry -- that retry was written for
            // plain frames (review 2026-11-29).
            if (!ok && session === s) close("sealed write failed: ${why ?: "?"}")
            done(ok, why)
        }
    }

    /**
     * End the session and forget its keys. Idempotent. A handshake or a pairing
     * still waiting is answered with [reason] -- dropped silently, its caller would
     * wait for an answer that never comes.
     */
    fun close(reason: String = "session closed") {
        clearTimeout()
        val h = onHandshake
        val p = onPaired
        val wasActive = active
        session?.close()
        session = null
        onHandshake = null
        onPaired = null
        state = if (state == State.IDLE) State.IDLE else State.CLOSED
        h?.invoke(reason)
        p?.invoke(reason)
        if (wasActive) onClosed?.invoke()
    }

    private fun finishHandshake(err: String?) {
        clearTimeout()
        val cb = onHandshake
        onHandshake = null
        if (err != null) close()
        cb?.invoke(err)
    }

    private fun finishPairing(err: String?) {
        val cb = onPaired
        onPaired = null
        // Success or not, a pairing session carries nothing further: the device
        // closes it after `OK paired`, and so does this side.
        close()
        cb?.invoke(err)
    }

    private fun arm(reason: String) {
        clearTimeout()
        val s = session
        timeout = scheduler.postDelayed(REPLY_TIMEOUT_MS) {
            if (session !== s) return@postDelayed
            if (state == State.HANDSHAKE) finishHandshake(reason)
            else if (state == State.PAIRING_CONFIRM) finishPairing(reason)
        }
    }

    private fun clearTimeout() {
        timeout?.cancel()
        timeout = null
    }

    companion object {
        /** `TransferFrames.maxChunkPayload` subtracts the 5-byte chunk header. */
        const val TRANSFER_CHUNK_HEADER = 5

        /**
         * The device's half of a handshake is two X25519s: 1.37-1.39 s measured on an
         * X3, 1.68 s on a T5 S3 Pro (firmware `docs/sync-channel.md`, "On the
         * boards"). Ten times that, so a slow card never reads as a refusal.
         */
        const val REPLY_TIMEOUT_MS = 15_000L
    }
}
