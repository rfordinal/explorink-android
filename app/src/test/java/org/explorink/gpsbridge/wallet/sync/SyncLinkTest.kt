package org.explorink.gpsbridge.wallet.sync

import org.explorink.gpsbridge.TransferFrames
import org.explorink.gpsbridge.wallet.Aes256CtrCipher
import org.explorink.gpsbridge.wallet.PlainOutbound
import org.explorink.gpsbridge.wallet.SendCallback
import org.explorink.gpsbridge.wallet.SendJob
import org.explorink.gpsbridge.wallet.Wallet
import org.explorink.gpsbridge.wallet.WalletBleTransport
import org.explorink.gpsbridge.wallet.WalletCrypto
import org.explorink.gpsbridge.wallet.WalletFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter

/**
 * What a sealed sync puts on the wire: the plaintext the device seals, never this
 * phone's own ciphertext (firmware `WalletAssetIngest.h`, `IngestStatus::Encrypted`).
 */
class PlainOutboundTest {

    private val key = ByteArray(32) { (it * 7 + 1).toByte() }
    private val payload = ByteArray(4800) { (it * 31 + 5).toByte() }

    private fun header(flags: Int) = WalletFormat.buildAssetHeader(
        WalletFormat.ASSET_PAGE_IMAGE, WalletFormat.BIT_DEPTH_1BPP, 0, 0, 480, 80, payload, 3, flags)

    @Test
    fun anEncryptedAssetGoesOutAsTheCleartextOne() {
        val cipher = Aes256CtrCipher(key)
        val h = header(cipher.flags)
        val id = "ab12cd34ef567890"
        val stored = h + cipher.seal(id, h, payload)
        val out = PlainOutbound(cipher, key).convert(SendJob("wallet/ab/$id.dat", stored, "x"))
        assertEquals("wallet/ab/$id.dat", out.relPath)
        // Byte for byte what a cleartext build of the same asset is: flags 0, the
        // same header otherwise, the bitmap after it.
        assertArrayEquals(header(0) + payload, out.bytes)
        assertEquals(WalletFormat.sha256Hex(out.bytes), out.sha256)
        assertEquals(0, WalletFormat.flagsOfHeader(out.bytes.copyOf(32)))
    }

    @Test
    fun aCleartextAssetPassesThrough() {
        val job = SendJob("wallet/ab/ab12.dat", header(0) + payload, "s")
        val out = PlainOutbound(Aes256CtrCipher(key), key).convert(job)
        assertTrue(out === job)
    }

    @Test
    fun theEncryptedManifestGoesOutAsManifestJsonWithNoCrypto() {
        val w = Wallet.empty(encrypted = true).copy(walletVersion = 9)
        val blob = WalletCrypto.encryptManifest(key, w.toManifestJson().toByteArray(), 9)
        val out = PlainOutbound(Aes256CtrCipher(key), key).convert(SendJob("wallet/manifest.enc", blob, "x"))
        assertEquals("wallet/manifest.json", out.relPath)
        val text = String(out.bytes, Charsets.UTF_8)
        assertEquals(w.copy(crypto = null).toManifestJson(), text)
        assertTrue(text.contains("\"crypto\": null") || text.contains("\"crypto\":null"))
    }
}

/**
 * [SyncLink] and [WalletBleTransport] together, against the device's own
 * `SyncChannel.h` (`sync_channel_host`, see [SyncChannelHostTest]): pair through
 * the link, OPEN, then let the unchanged transport send a file over the sealed
 * sink. The test plays the receiver behind the channel -- the host binary is the
 * channel only -- by answering `RDY` and `OK` through the device's own `sealLine`.
 */
class SyncLinkHostTest {

    private val binary: String? =
        (System.getProperty("sync.host") ?: System.getenv("SYNC_CHANNEL_HOST"))?.takeIf { File(it).canExecute() }

    private class Host(binary: String) : AutoCloseable {
        private val p = ProcessBuilder(binary).start()
        private val out = OutputStreamWriter(p.outputStream)
        private val inp = BufferedReader(InputStreamReader(p.inputStream))

        fun ask(line: String): String {
            out.write(line + "\n")
            out.flush()
            return inp.readLine()!!.trim()
        }

        override fun close() {
            out.close()
            p.waitFor()
        }
    }

    /** Runs scheduled work never: every reply here is synchronous. */
    private val scheduler = object : WalletBleTransport.Scheduler {
        override fun postDelayed(delayMs: Long, action: () -> Unit) =
            object : WalletBleTransport.Scheduler.Cancellable {
                override fun cancel() {}
            }
    }

    @Test
    fun pairThenSealedTransferThroughTheTransport() {
        assumeTrue("set -Dsync.host or SYNC_CHANNEL_HOST", binary != null)
        Host(binary!!).use { dev ->
            val delivered = ArrayList<ByteArray>()
            lateinit var link: SyncLink
            // The raw sink: one frame to the device, its reply back as a status line.
            val raw = object : WalletBleTransport.FrameSink {
                override fun maxChunkPayload() = TransferFrames.maxChunkPayload(247)
                override fun isConnected() = true
                override fun sendFrame(frame: ByteArray, done: (Boolean, String?) -> Unit) {
                    val r = dev.ask("frame 1000 ${frame.toHex()}")
                    done(true, null)
                    when {
                        r.startsWith("LINE ") -> link.onStatusLine(r.removePrefix("LINE "))
                        r.startsWith("DELIVER ") -> delivered.add(hex(r.removePrefix("DELIVER ")))
                    }
                }
            }
            link = SyncLink(raw, scheduler)
            val phone = JcaSyncPrimitives.random(32)

            var result: String? = "pending"
            link.pair(phone, PairingCode.parse(dev.ask("code 1000").removePrefix("QR "))) { result = it }
            assertNull(result)
            assertTrue(dev.ask("table").startsWith("TABLE 1"))
            assertEquals(SyncLink.State.CLOSED, link.state)

            dev.ask("disconnect")
            val devicePub = PairingCode.parse(dev.ask("code 2000").removePrefix("QR ")).devicePublic
            result = "pending"
            link.open(phone, devicePub) { result = it }
            assertNull(result)
            assertEquals(SyncLink.State.OPEN, link.state)

            val t = WalletBleTransport(link.sealedSink, scheduler)
            link.lineListener = { t.onStatusLine(it) }
            val file = ByteArray(1500) { (it * 13).toByte() }
            var verdict: String? = null
            t.send(SendJob("wallet/ab/ab12.dat", file, "x"), object : SendCallback {
                override fun onProgress(sentBytes: Int) {
                    // The device answers OK once every byte has arrived.
                    if (sentBytes == file.size) {
                        val crc = java.lang.Long.toHexString(TransferFrames.crc32(file))
                        link.onStatusLine(dev.ask("seal OK ${file.size} $crc").removePrefix("LINE "))
                    }
                }
                override fun onConfirmed(detail: String) { verdict = "OK" }
                override fun onFailed(reason: String, retryable: Boolean) { verdict = reason }
            })
            // The begin frame arrived sealed and opened to the plain transfer frame.
            assertEquals(0x01, delivered.first()[0].toInt())
            // Answer RDY through the device's sealer; the transport then streams.
            link.onStatusLine(dev.ask("seal RDY ${file.size}").removePrefix("LINE "))
            assertEquals("OK", verdict)
            // Every chunk opened on the device side and reassembles the file.
            val chunks = delivered.drop(1)
            assertTrue(chunks.all { it[0].toInt() == 0x02 })
            val got = chunks.fold(ByteArray(0)) { acc, c -> acc + c.copyOfRange(5, c.size) }
            assertArrayEquals(file, got)
            // Each sealed frame fits one write.
            assertTrue(link.sealedSink.maxChunkPayload() + 5 + SyncWire.SEALED_OVERHEAD <= 244)

            link.close()
            assertEquals(false, link.sealedSink.isConnected())
        }
    }
}

/** [SyncLink] rules that need no device: they are decided before the wire. */
class SyncLinkRulesTest {

    private class Sink : WalletBleTransport.FrameSink {
        val sent = ArrayList<ByteArray>()
        override fun maxChunkPayload() = TransferFrames.maxChunkPayload(247)
        override fun isConnected() = true
        override fun sendFrame(frame: ByteArray, done: (Boolean, String?) -> Unit) {
            sent.add(frame)
            done(true, null)
        }
    }

    private val scheduler = object : WalletBleTransport.Scheduler {
        override fun postDelayed(delayMs: Long, action: () -> Unit) =
            object : WalletBleTransport.Scheduler.Cancellable {
                override fun cancel() {}
            }
    }

    private val device = X25519.publicKey(ByteArray(32) { 7 })

    @Test
    fun aLowOrderDeviceKeyIsAnAnswerNotACrash() {
        val sink = Sink()
        val link = SyncLink(sink, scheduler)
        var result: String? = null
        link.pair(ByteArray(32) { 1 }, PairingCode(ByteArray(32), ByteArray(32) { 3 })) { result = it }
        assertEquals("not a valid device key", result)
        assertTrue(sink.sent.isEmpty())
        assertEquals(false, link.active)
    }

    @Test
    fun aSecondStartIsRefusedAndTheFirstLives() {
        val link = SyncLink(Sink(), scheduler)
        var first: String? = "pending"
        var second: String? = "pending"
        link.open(ByteArray(32) { 1 }, device) { first = it }
        link.open(ByteArray(32) { 1 }, device) { second = it }
        assertEquals("a sync session is already running", second)
        assertEquals("pending", first)
        assertEquals(SyncLink.State.HANDSHAKE, link.state)
    }

    @Test
    fun aStrayLineDoesNotEndTheHandshake() {
        val link = SyncLink(Sink(), scheduler)
        var result: String? = "pending"
        link.open(ByteArray(32) { 1 }, device) { result = it }
        assertTrue(link.onStatusLine("OK 32 12345678"))
        assertEquals("pending", result)
        assertEquals(SyncLink.State.HANDSHAKE, link.state)
        link.onStatusLine("ERR not accepted")
        assertEquals("ERR not accepted", result)
    }

    @Test
    fun closeAnswersWhoeverWaits() {
        val link = SyncLink(Sink(), scheduler)
        var result: String? = "pending"
        link.open(ByteArray(32) { 1 }, device) { result = it }
        link.onDisconnected()
        assertEquals("disconnected", result)
        assertEquals(false, link.active)
    }

    @Test
    fun theCallersKeysAreNotWipedUnderIt() {
        val key = ByteArray(32) { 1 }
        SyncLink(Sink(), scheduler).open(key, device) {}
        assertTrue(key.all { it == 1.toByte() })
    }
}

/** RFC 9285's own examples, and the inputs it says are invalid. */
class Base45Test {
    @Test
    fun rfcExamples() {
        assertEquals("AB", String(PairingCode.base45Decode("BB8")))
        assertEquals("Hello!!", String(PairingCode.base45Decode("%69 VD92EX0")))
        assertEquals("base-45", String(PairingCode.base45Decode("UJCLQE7W581")))
        assertEquals("ietf!", String(PairingCode.base45Decode("QED8WEX0")))
    }

    @Test
    fun invalidInputsAreRefused() {
        for (bad in listOf("GGW", "A", "ZZ", "abc")) {
            try {
                PairingCode.base45Decode(bad)
                org.junit.Assert.fail("decoded $bad")
            } catch (e: SyncChannelException) {
                // expected
            }
        }
    }
}

/**
 * What a relay on the unpaired BLE link can try, against the device's own channel
 * (`sync_channel_host`): a plain success line injected inside a session, and a
 * sealed write that fails. Skipped without `-Dsync.host`.
 */
class SyncLinkInjectionHostTest {

    private val binary: String? =
        (System.getProperty("sync.host") ?: System.getenv("SYNC_CHANNEL_HOST"))?.takeIf { File(it).canExecute() }

    private val scheduler = object : WalletBleTransport.Scheduler {
        override fun postDelayed(delayMs: Long, action: () -> Unit) =
            object : WalletBleTransport.Scheduler.Cancellable {
                override fun cancel() {}
            }
    }

    /** The device behind a raw sink. [dropSealed] drops the device's sealed replies. */
    private class Rig(binary: String) : AutoCloseable {
        private val p = ProcessBuilder(binary).start()
        private val out = OutputStreamWriter(p.outputStream)
        private val inp = BufferedReader(InputStreamReader(p.inputStream))
        lateinit var link: SyncLink
        var dropSealed = false
        var failWrites = false

        fun ask(line: String): String {
            out.write(line + "\n")
            out.flush()
            return inp.readLine()!!.trim()
        }

        val raw = object : WalletBleTransport.FrameSink {
            override fun maxChunkPayload() = TransferFrames.maxChunkPayload(247)
            override fun isConnected() = true
            override fun sendFrame(frame: ByteArray, done: (Boolean, String?) -> Unit) {
                if (failWrites) {
                    done(false, "GATT 133")
                    return
                }
                val r = ask("frame 1000 ${frame.toHex()}")
                done(true, null)
                if (r.startsWith("LINE NXS ") && dropSealed) return
                if (r.startsWith("LINE ")) link.onStatusLine(r.removePrefix("LINE "))
            }
        }

        override fun close() {
            out.close()
            p.waitFor()
        }
    }

    private fun opened(rig: Rig, phone: ByteArray) {
        rig.link = SyncLink(rig.raw, scheduler)
        var r: String? = "pending"
        rig.link.pair(phone, PairingCode.parse(rig.ask("code 1000").removePrefix("QR "))) { r = it }
        assertNull(r)
        rig.ask("disconnect")
        val pub = PairingCode.parse(rig.ask("code 2000").removePrefix("QR ")).devicePublic
        r = "pending"
        rig.link.open(phone, pub) { r = it }
        assertNull(r)
    }

    @Test
    fun aPlainOkInsideASessionConfirmsNothing() {
        assumeTrue("set -Dsync.host", binary != null)
        Rig(binary!!).use { rig ->
            opened(rig, JcaSyncPrimitives.random(32))
            val t = WalletBleTransport(rig.link.sealedSink, scheduler)
            val heard = ArrayList<String>()
            var activeWhenHeard: Boolean? = null
            rig.link.lineListener = {
                heard.add(it)
                if (activeWhenHeard == null) activeWhenHeard = rig.link.active
                t.onStatusLine(it)
            }
            val file = ByteArray(100) { it.toByte() }
            var verdict: String? = null
            t.send(SendJob("wallet/ab/ab12.dat", file, "x"), object : SendCallback {
                override fun onProgress(sentBytes: Int) {}
                override fun onConfirmed(detail: String) { verdict = "CONFIRMED" }
                override fun onFailed(reason: String, retryable: Boolean) { verdict = reason }
            })
            // The relay forges the device's RDY and OK in the clear.
            rig.link.onStatusLine("RDY 100")
            rig.link.onStatusLine("OK 100 " + java.lang.Long.toHexString(TransferFrames.crc32(file)))
            assertTrue(verdict != "CONFIRMED")
            assertEquals(SyncSession.UNSEALED, heard.first())
            // Closed before the transport heard it, so its next frame cannot be
            // sealed under the dying session.
            assertEquals(false, activeWhenHeard)
            assertEquals(false, rig.link.active)
        }
    }

    @Test
    fun aPlainOkPairedPairsNothing() {
        assumeTrue("set -Dsync.host", binary != null)
        Rig(binary!!).use { rig ->
            rig.link = SyncLink(rig.raw, scheduler)
            rig.dropSealed = true
            var r: String? = "pending"
            rig.link.pair(JcaSyncPrimitives.random(32),
                PairingCode.parse(rig.ask("code 1000").removePrefix("QR "))) { r = it }
            // The handshake went through; now the relay drops the device's sealed
            // answer and says `OK paired` in the clear instead.
            assertEquals("pending", r)
            assertEquals(SyncLink.State.PAIRING_CONFIRM, rig.link.state)
            // Ignored, like any stray plain line: only a sealed answer or a plain
            // refusal ends the wait, so nothing is remembered on a forgery.
            assertTrue(rig.link.onStatusLine("OK paired"))
            assertEquals("pending", r)
            assertEquals(SyncLink.State.PAIRING_CONFIRM, rig.link.state)
            rig.link.onStatusLine("ERR table full")
            assertEquals("ERR table full", r)
        }
    }

    @Test
    fun aFailedSealedWriteEndsTheSessionAndIsNotRetried() {
        assumeTrue("set -Dsync.host", binary != null)
        Rig(binary!!).use { rig ->
            opened(rig, JcaSyncPrimitives.random(32))
            val t = WalletBleTransport(rig.link.sealedSink, scheduler)
            rig.link.lineListener = { t.onStatusLine(it) }
            var failed: Pair<String, Boolean>? = null
            rig.failWrites = true
            t.send(SendJob("wallet/ab/ab12.dat", ByteArray(100), "x"), object : SendCallback {
                override fun onProgress(sentBytes: Int) {}
                override fun onConfirmed(detail: String) {}
                override fun onFailed(reason: String, retryable: Boolean) { failed = reason to retryable }
            })
            // The begin frame failed: the session is gone, the sink reads
            // disconnected, and the transport gives up rather than resealing.
            assertEquals(false, rig.link.active)
            assertEquals(false, rig.link.sealedSink.isConnected())
            assertEquals(false, failed?.second)
        }
    }
}

/** The service frees the channel when a session ends, and only then. */
class SyncLinkClosedHookTest {
    private val scheduler = object : WalletBleTransport.Scheduler {
        override fun postDelayed(delayMs: Long, action: () -> Unit) =
            object : WalletBleTransport.Scheduler.Cancellable {
                override fun cancel() {}
            }
    }
    private val sink = object : WalletBleTransport.FrameSink {
        override fun maxChunkPayload() = TransferFrames.maxChunkPayload(247)
        override fun isConnected() = true
        override fun sendFrame(frame: ByteArray, done: (Boolean, String?) -> Unit) = done(true, null)
    }

    @Test
    fun firesOncePerLiveSession() {
        val link = SyncLink(sink, scheduler)
        var closed = 0
        link.onClosed = { closed++ }
        link.close()
        assertEquals(0, closed)
        link.open(ByteArray(32) { 1 }, X25519.publicKey(ByteArray(32) { 7 })) {}
        link.onStatusLine("ERR not accepted")
        assertEquals(1, closed)
        link.close()
        assertEquals(1, closed)
    }
}
