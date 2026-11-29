package org.explorink.gpsbridge.wallet.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.NamedParameterSpec
import java.security.spec.XECPrivateKeySpec
import java.security.spec.XECPublicKeySpec
import javax.crypto.KeyAgreement

fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

/**
 * X25519 against RFC 7748, and against the JDK's own XDH on random keys.
 *
 * Two checks because a field-arithmetic slip gives a wrong but plausible 32 bytes,
 * never an exception: the RFC vectors pin known points, the JDK comparison covers
 * inputs nobody chose. The JDK is the instrument here only -- the app cannot rely
 * on it on Android (`X25519`'s comment).
 */
class X25519Test {

    @Test
    fun rfc7748Section52() {
        assertEquals("c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552",
            X25519.scalarMult(
                hex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4"),
                hex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c")).toHex())
    }

    @Test
    fun rfc7748Section61() {
        val alice = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val bob = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        assertEquals("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a",
            X25519.publicKey(alice).toHex())
        assertEquals("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f",
            X25519.publicKey(bob).toHex())
        val shared = "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"
        assertEquals(shared, X25519.agree(alice, X25519.publicKey(bob)).toHex())
        assertEquals(shared, X25519.agree(bob, X25519.publicKey(alice)).toHex())
    }

    @Test
    fun matchesTheJdkOnRandomKeys() {
        val rng = SecureRandom()
        val kf = KeyFactory.getInstance("XDH")
        repeat(200) {
            val a = ByteArray(32).also { rng.nextBytes(it) }
            val bPub = X25519.publicKey(ByteArray(32).also { rng.nextBytes(it) })
            val ka = KeyAgreement.getInstance("XDH")
            ka.init(kf.generatePrivate(XECPrivateKeySpec(NamedParameterSpec.X25519, a)))
            // XECPublicKeySpec takes u as a BigInteger, little-endian on the wire.
            val u = BigInteger(1, bPub.reversedArray())
            ka.doPhase(kf.generatePublic(XECPublicKeySpec(NamedParameterSpec.X25519, u)), true)
            assertArrayEquals(ka.generateSecret(), X25519.agree(a, bPub))
        }
    }

    @Test
    fun lowOrderPointIsRefused() {
        try {
            X25519.agree(ByteArray(32) { 1 }, ByteArray(32))
            fail("a zero public key produced a shared secret")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }
}

/**
 * [NoiseInitiator] against cacophony's published vectors for the two exact
 * protocol names the channel uses -- the same two the firmware's
 * `test/sync_channel/SyncNoiseTest.cpp` runs, copied from there verbatim.
 *
 * Initiator only, because the phone is only ever the initiator: message 1 must be
 * the published bytes, message 2 must open to the published payload, the handshake
 * hash must match, and the four transport messages must match in both directions.
 */
class SyncNoiseVectorTest {

    private class Vector(
        val psk: String?,
        val handshakeHash: String,
        val messages: List<Pair<String, String>>,
    )

    private val prologue = "4a6f686e2047616c74"
    private val initStatic = "e61ef9919cde45dd5f82166404bd08e38bceb5dfdfded0a34c8df7ed542214d1"
    private val initEphemeral = "893e28b9dc6ca8d611ab664754b8ceb7bac5117349a4439a6b0569da977c464a"
    private val respStatic = "4a3acbfdb163dec651dfa3194dece676d437029c62a408b4c5ea9114246e4893"

    private val ik = Vector(
        null,
        "669c8640d9e42a3cda2f232f78597ceefb01daa6e3df81181ccce6fc6b5026bf",
        listOf(
            "4c756477696720766f6e204d69736573" to
                "ca35def5ae56cec33dc2036731ab14896bc4c75dbb07a61f879f8e3afa4c79444e417bc55c7a8166c993356c1be41ef67818a292426f30" +
                "1556c7f26b21d25ddb097153891a9a956cff47b83e63ad8d701c1342c209cff1ca5ecd43402762ac249e3bd3a4c0a145fe07cb5dae28ea" +
                "13a3",
            "4d757272617920526f746862617264" to
                "95ebc60d2b1fa672c1f46a8aa265ef51bfe38e7ccb39ec5be34069f144808843af2ccf9972e22afc67aeafcd25162f7f98c363b7762e3e" +
                "4cb7d272e39f27a5",
            "462e20412e20486179656b" to "66acfc92e3197de166809e6d4d5d003dcc819a84bc3522ca53c9d9",
            "4361726c204d656e676572" to "71f89aa6533a6de70b0826864dd75f60806ee40170c16290189eb3",
            "4a65616e2d426170746973746520536179" to "4795a3423550c8bf00386bd496a3e2c76c10669d2a75ab8f79b5094c5412a25705",
            "457567656e2042f6686d20766f6e2042617765726b" to
                "aa0bb39097555c918e40be82abc2b909eb79d9eb87adb07e268fc37323a6cf904fd01fb391",
        ),
    )

    private val ikpsk2 = Vector(
        "54686973206973206d7920417573747269616e20706572737065637469766521",
        "48c3f1eb397c797af6b139032c6074cb41282ff033ee25d5aee4a4badd3a2c3f",
        listOf(
            "4c756477696720766f6e204d69736573" to
                "ca35def5ae56cec33dc2036731ab14896bc4c75dbb07a61f879f8e3afa4c79445a1baf339186d7867062b0dd31f5de322d370165d21793" +
                "9b2b7ed9e2bae7840458ea65c2ce1554e0e8077fe7334c4bd514c658fd04d97b86d216f58f59714a7e24144155045c8f36bed85a2cb0fd" +
                "9af7",
            "4d757272617920526f746862617264" to
                "95ebc60d2b1fa672c1f46a8aa265ef51bfe38e7ccb39ec5be34069f1448088432fe8d675e949799d2a968211a66cc7ba2b0f4cad8eda3c" +
                "2bd37eae737bbf88",
            "462e20412e20486179656b" to "38cbf3835c78b7802df0dd0d9640ff8575debd0cb61cfb52590da1",
            "4361726c204d656e676572" to "ffc365ff6955fc66c5d809b31ac995f812c5770bd29f0df12f0ffd",
            "4a65616e2d426170746973746520536179" to "a7f2828174c4ead2491ffeb77c41c890fd1229ee36f23ccb9066a795daff1cad6b",
            "457567656e2042f6686d20766f6e2042617765726b" to
                "3b86963d5c0e6e3b4153d77153836606393eefc4e5e6dae97796552d1265839ee3825cb80c",
        ),
    )

    private fun run(v: Vector) {
        val c = JcaSyncPrimitives
        val init = NoiseInitiator(c, v.psk?.let(::hex), hex(prologue), hex(initStatic),
            X25519.publicKey(hex(respStatic)), hex(initEphemeral))
        assertEquals(v.messages[0].second, init.writeMessage1(hex(v.messages[0].first)).toHex())
        val p1 = init.readMessage2(hex(v.messages[1].second))
        assertEquals(v.messages[1].first, p1?.toHex())
        val hh = init.handshakeHash.toHex()
        val (send, recv) = init.split()
        assertEquals(v.handshakeHash, hh)
        for (i in 2 until 6) {
            val (pt, ct) = v.messages[i]
            if (i % 2 == 0) {
                assertEquals("message $i", ct, send.encrypt(ByteArray(0), hex(pt)).toHex())
            } else {
                assertEquals("message $i", pt, recv.decrypt(ByteArray(0), hex(ct))?.toHex())
            }
        }
    }

    @Test
    fun ik() = run(ik)

    @Test
    fun ikpsk2() = run(ikpsk2)

    /** The psk enters at message 2, so a wrong one fails exactly there. */
    @Test
    fun wrongPskFailsMessage2() {
        val c = JcaSyncPrimitives
        val wrong = hex(ikpsk2.psk!!).also { it[0] = (it[0].toInt() xor 1).toByte() }
        val init = NoiseInitiator(c, wrong, hex(prologue), hex(initStatic),
            X25519.publicKey(hex(respStatic)), hex(initEphemeral))
        init.writeMessage1(hex(ikpsk2.messages[0].first))
        assertNull(init.readMessage2(hex(ikpsk2.messages[1].second)))
    }
}
