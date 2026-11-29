package org.explorink.gpsbridge.wallet.sync

import org.explorink.gpsbridge.wallet.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter

/**
 * The Kotlin channel against the reference sender's bytes.
 *
 * `src/test/resources/sync/transcripts.json` is written by
 * `scripts/sync_channel_fixtures.py`, which drives the parent repo's
 * `tools/syncchannel.py` -- the laptop sender that already pushes whole wallets to
 * boards -- with fixed keys, and plays the device with a second `noiseprotocol`
 * connection. Byte equality on every frame is the claim "the phone sends what the
 * laptop sends".
 */
class SyncChannelInteropTest {

    private fun doc(): Map<String, Any?> {
        val text = javaClass.classLoader!!.getResourceAsStream("sync/transcripts.json")!!
            .readBytes().toString(Charsets.UTF_8)
        return Json.asMap(Json.parse(text))
    }

    @Test
    fun qrParsesToTheSameKeyAndSecret() {
        val qr = Json.asMap(doc()["qr"])
        val code = PairingCode.parse(Json.asString(qr["text"]))
        assertEquals(Json.asString(qr["devicePublic"]), code.devicePublic.toHex())
        assertEquals(Json.asString(qr["psk"]), code.psk.toHex())
    }

    @Test
    fun qrRefusesOtherCodes() {
        for (bad in listOf("WIFI:T:nopass;S:x;;", "EXPLORINK2:ABC", "EXPLORINK1:abc", "EXPLORINK1:00")) {
            try {
                PairingCode.parse(bad)
                fail("parsed $bad")
            } catch (e: SyncChannelException) {
                // expected
            }
        }
    }

    @Test
    fun everyFrameMatchesSyncchannelPy() {
        for (t in Json.asList(doc()["transcripts"]).map { Json.asMap(it) }) {
            val pairing = t["pairing"] == true
            val psk = t["psk"]?.let { hex(Json.asString(it)) }
            val s = SyncSession(JcaSyncPrimitives, hex(Json.asString(t["phonePrivate"])),
                hex(Json.asString(t["devicePublic"])), psk, hex(Json.asString(t["phoneEphemeral"])))
            assertEquals(pairing, s.pairing)
            val hello = s.hello()
            assertEquals(SyncWire.HANDSHAKE_FRAME_LEN, hello.size)
            assertEquals("hello, pairing=$pairing", Json.asString(t["hello"]), hello.toHex())
            s.finish(Json.asString(t["nx2"]))
            assertTrue(s.established)
            val inner = Json.asList(t["inner"]).map { hex(Json.asString(it)) }
            val sealed = Json.asList(t["sealed"]).map { Json.asString(it) }
            for (i in inner.indices) assertEquals("sealed $i", sealed[i], s.seal(inner[i]).toHex())
            val lines = Json.asList(t["statusLines"]).map { Json.asString(it) }
            val opened = Json.asList(t["statusOpened"]).map { Json.asString(it) }
            for (i in lines.indices) assertEquals(opened[i], s.openLine(lines[i]))
        }
    }

    /** A status line opened twice, or skipped, desynchronises the counter: refused. */
    @Test
    fun aStatusLineOpensOnceAndInOrder() {
        val t = Json.asMap(Json.asList(doc()["transcripts"])[1])
        val s = SyncSession(JcaSyncPrimitives, hex(Json.asString(t["phonePrivate"])),
            hex(Json.asString(t["devicePublic"])), null, hex(Json.asString(t["phoneEphemeral"])))
        s.hello()
        s.finish(Json.asString(t["nx2"]))
        val lines = Json.asList(t["statusLines"]).map { Json.asString(it) }
        assertEquals("ERR status line did not open", s.openLine(lines[1]))
        assertEquals("RDY 32", s.openLine(lines[0]))
        assertEquals("ERR status line did not open", s.openLine(lines[0]))
        assertEquals("ERR not paired", s.openLine("ERR not paired"))
    }

    @Test
    fun aRefusalIsTheReason() {
        val s = SyncSession(JcaSyncPrimitives, ByteArray(32) { 1 }, X25519.publicKey(ByteArray(32) { 2 }))
        s.hello()
        try {
            s.finish("ERR not accepted")
            fail("a refusal finished the handshake")
        } catch (e: SyncChannelException) {
            assertEquals("ERR not accepted", e.message)
        }
        assertFalse(s.established)
    }

    @Test
    fun closeWipesTheSession() {
        val t = Json.asMap(Json.asList(doc()["transcripts"])[1])
        val s = SyncSession(JcaSyncPrimitives, hex(Json.asString(t["phonePrivate"])),
            hex(Json.asString(t["devicePublic"])), null, hex(Json.asString(t["phoneEphemeral"])))
        s.hello()
        s.finish(Json.asString(t["nx2"]))
        s.close()
        assertFalse(s.established)
        try {
            s.seal(byteArrayOf(1))
            fail("sealed after close")
        } catch (e: IllegalStateException) {
            // expected
        }
    }
}

/**
 * The Kotlin channel against **the device's own code**: firmware
 * `src/activities/wallet/SyncChannel.h`, compiled for the host as
 * `test/build/sync_channel/sync_channel_host` (firmware `docs/sync-channel.md`,
 * "Running it"). The same five scenarios as the firmware's
 * `scripts/sync_channel_phone.py`, with this app's [SyncSession] as the phone.
 *
 * Skipped unless `-Dsync.host=<path to sync_channel_host>` (or the env var
 * `SYNC_CHANNEL_HOST`) names the binary, because it lives in another repo. The
 * cacophony vectors and the transcripts above run everywhere.
 */
class SyncChannelHostTest {

    private val binary: String? =
        (System.getProperty("sync.host") ?: System.getenv("SYNC_CHANNEL_HOST"))?.takeIf { File(it).canExecute() }

    private class Device(binary: String) : AutoCloseable {
        private val p = ProcessBuilder(binary).start()
        private val out = OutputStreamWriter(p.outputStream)
        private val inp = BufferedReader(InputStreamReader(p.inputStream))
        var now = 1000L

        fun ask(line: String): String {
            out.write(line + "\n")
            out.flush()
            return inp.readLine()!!.trim()
        }

        fun code(): String = ask("code $now").also { assertTrue(it, it.startsWith("QR ")) }.substring(3)
        fun frame(b: ByteArray): String = ask("frame $now ${b.toHex()}")

        override fun close() {
            out.close()
            p.waitFor()
        }
    }

    private class Phone {
        val priv = JcaSyncPrimitives.random(32)
        lateinit var code: PairingCode
        lateinit var s: SyncSession

        fun hello(pairing: Boolean): ByteArray {
            s = SyncSession(JcaSyncPrimitives, priv, code.devicePublic, if (pairing) code.psk else null)
            return s.hello()
        }

        /** The device's reply to a hello; true when the handshake finished. */
        fun finish(reply: String): Boolean {
            if (!reply.startsWith("LINE ")) return false
            return try {
                s.finish(reply.removePrefix("LINE "))
                true
            } catch (e: SyncChannelException) {
                false
            }
        }

        fun open(reply: String): String {
            assertTrue(reply, reply.startsWith("LINE "))
            return s.openLine(reply.removePrefix("LINE "))
        }
    }

    private val begin = byteArrayOf(0x01, 5, 0, 0, 0, 1, 2, 3, 4, 3) + "a/b".toByteArray()

    private fun pair(dev: Device, phone: Phone): String {
        phone.code = PairingCode.parse(dev.code())
        assertTrue("pairing handshake", phone.finish(dev.frame(phone.hello(true))))
        return phone.open(dev.frame(phone.s.seal(byteArrayOf(SyncWire.INNER_PAIRED.toByte()))))
    }

    private fun scenario(body: (Device) -> Unit) {
        assumeTrue("set -Dsync.host or SYNC_CHANNEL_HOST to run against the device's code", binary != null)
        Device(binary!!).use(body)
    }

    @Test
    fun pairByQrThenSync() = scenario { dev ->
        val phone = Phone()
        assertEquals("OK paired", pair(dev, phone))
        assertTrue(dev.ask("table").startsWith("TABLE 1 stored=1"))
        dev.ask("disconnect")
        assertTrue("sync handshake", phone.finish(dev.frame(phone.hello(false))))
        assertEquals("DELIVER " + begin.toHex(), dev.frame(phone.s.seal(begin)))
        assertEquals("RDY 0 a/b", phone.open(dev.ask("seal RDY 0 a/b")))
    }

    @Test
    fun anUnpairedPhoneGetsNoSession() = scenario { dev ->
        val paired = Phone()
        pair(dev, paired)
        val stranger = Phone()
        stranger.code = PairingCode(paired.code.devicePublic, JcaSyncPrimitives.random(32))
        assertEquals("LINE ERR not paired", dev.frame(stranger.hello(false)))
    }

    @Test
    fun aWrongCodeNeverPairsAndSpendsTheCode() = scenario { dev ->
        val honest = Phone()
        honest.code = PairingCode.parse(dev.code())
        val stranger = Phone()
        stranger.code = PairingCode(honest.code.devicePublic, JcaSyncPrimitives.random(32))
        assertFalse("a wrong psk finished", stranger.finish(dev.frame(stranger.hello(true))))
        assertTrue(dev.ask("table").startsWith("TABLE 0"))
        assertEquals("LINE ERR no pairing code", dev.frame(honest.hello(true)))
    }

    @Test
    fun aRecordedSyncDoesNotReplay() = scenario { dev ->
        val phone = Phone()
        pair(dev, phone)
        dev.ask("disconnect")
        val hello = phone.hello(false)
        assertTrue(phone.finish(dev.frame(hello)))
        val sealed = phone.s.seal(begin)
        assertTrue(dev.frame(sealed).startsWith("DELIVER "))
        dev.ask("disconnect")
        assertTrue(dev.frame(hello).startsWith("LINE NX2 "))
        assertEquals("LINE ERR bad sealed frame", dev.frame(sealed))
    }

    @Test
    fun aCodeDiesAfter90s() = scenario { dev ->
        val phone = Phone()
        phone.code = PairingCode.parse(dev.code())
        dev.now += 90_000
        assertEquals("LINE ERR no pairing code", dev.frame(phone.hello(true)))
    }

    /** The session key is per sync: two OPENs from one phone share no ciphertext. */
    @Test
    fun twoSyncsShareNoKey() = scenario { dev ->
        val phone = Phone()
        pair(dev, phone)
        dev.ask("disconnect")
        assertTrue(phone.finish(dev.frame(phone.hello(false))))
        val a = phone.s.seal(begin)
        dev.ask("disconnect")
        assertTrue(phone.finish(dev.frame(phone.hello(false))))
        val b = phone.s.seal(begin)
        assertFalse(a.contentEquals(b))
        assertArrayEquals(a.copyOf(1), b.copyOf(1))
    }
}
