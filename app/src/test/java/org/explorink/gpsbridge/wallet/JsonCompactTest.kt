package org.explorink.gpsbridge.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * [Json.writeCompact] against `tools/walletgen.py` `compact()`, on real manifest v3
 * files (T-2124).
 *
 * Why it matters more than a layout test: a list page or chunk is **named** by
 * `sha256(its bytes)[0:8]`. If the phone serialises one byte differently from the
 * generator, the same content gets another name, the parity fixtures stop
 * matching, and a device holds two copies of one chunk under two names.
 *
 * The vectors in `wallet-v3-compact/` are verbatim walletgen output: a root, one
 * list page whose first title carries a Latin-2 letter, an en dash, a BMP symbol, a
 * non-BMP symbol (a surrogate pair) and an escaped quote, and one chunk with grey
 * levels and a machine-readable code. Regenerate them with walletgen only when the
 * format changes on purpose.
 */
class JsonCompactTest {

    private fun resource(name: String): ByteArray =
        JsonCompactTest::class.java.classLoader!!
            .getResourceAsStream("wallet-v3-compact/$name")!!.use { it.readBytes() }

    private fun idOf(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).copyOf(8)
            .joinToString("") { "%02x".format(it) }

    private val names = listOf("index.json", "l/25bd55a5501f336a.json", "m/657edeeff36dfe2f.json")

    @Test
    fun round_trip_is_byte_identical_to_walletgen() {
        for (name in names) {
            val bytes = resource(name)
            val text = String(bytes, Charsets.US_ASCII)
            assertEquals(name, text, Json.writeCompact(Json.parse(text)))
        }
    }

    @Test
    fun file_names_are_the_hash_of_these_exact_bytes() {
        for (name in names.filter { it != "index.json" }) {
            assertEquals(name, name.substringAfter('/').removeSuffix(".json"), idOf(resource(name)))
        }
    }

    @Test
    fun compact_has_no_whitespace_outside_strings_and_no_newline() {
        val v = linkedMapOf<String, Any?>("a" to listOf(1, 2), "b" to emptyMap<String, Any?>(),
            "c" to emptyList<Any?>(), "t" to "x y")
        assertEquals("{\"a\":[1,2],\"b\":{},\"c\":[],\"t\":\"x y\"}", Json.writeCompact(v))
        assertTrue(!Json.writeCompact(v).endsWith("\n"))
    }
}
