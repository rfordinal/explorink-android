package org.explorink.gpsbridge.wallet

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [WalletV3.split] against `tools/walletgen.py` `split_manifest()` (T-2124).
 *
 * Each resource directory holds a wallet as the phone keeps it (`wallet.json`, the
 * manifest at rest) and the v3 files walletgen wrote for the same wallet
 * (`index.json`, `l/`, `m/`). The phone must produce the same bytes under the same
 * names: a name is a hash of the bytes, so anything less means the device holds
 * two copies of one chunk, or a root that names a file the phone never sends.
 *
 * `wallet-v3-compact`: two documents, a code, a title with a Latin-2 letter, a
 * dash, a non-BMP symbol and a quote. `wallet-v3-fifty`: fifty grey A4 sheets from
 * `tools/wallet_grey_sheets.py` -- 25 chunks of two documents and two list pages,
 * so next fit is exercised across both kinds of boundary.
 */
class WalletV3Test {

    private fun resource(path: String): ByteArray =
        WalletV3Test::class.java.classLoader!!.getResourceAsStream(path)!!.use { it.readBytes() }

    private fun check(dir: String, lists: Int, chunks: Int) {
        val wallet = Wallet.fromManifestJson(String(resource("$dir/wallet.json"), Charsets.UTF_8))
        val files = WalletV3.split(wallet)
        assertArrayEquals("$dir root", resource("$dir/index.json"), files.root)
        assertEquals("$dir list pages", lists, files.lists.size)
        assertEquals("$dir chunks", chunks, files.chunks.size)
        for ((id, bytes) in files.lists) {
            assertArrayEquals("$dir l/$id", resource("$dir/l/$id.json"), bytes)
            assertEquals(id, WalletV3.idOf(bytes))
        }
        for ((id, bytes) in files.chunks) {
            assertArrayEquals("$dir m/$id", resource("$dir/m/$id.json"), bytes)
            assertTrue("$dir m/$id over budget", bytes.size <= WalletV3.PLAIN_FILE_MAX)
        }
    }

    @Test
    fun two_documents_split_byte_identical_to_walletgen() = check("wallet-v3-compact", 1, 1)

    @Test
    fun fifty_grey_sheets_split_byte_identical_to_walletgen() = check("wallet-v3-fifty", 2, 25)

    @Test
    fun the_budget_is_derived_from_the_sealed_cap() {
        assertEquals(8150, WalletV3.PLAIN_FILE_MAX)
    }
}
