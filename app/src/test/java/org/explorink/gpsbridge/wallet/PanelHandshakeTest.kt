package org.explorink.gpsbridge.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files

/**
 * T-185: the board says its panel, and the phone builds the wallet for it.
 *
 * Three states, not two (`docs/ble-version-handshake.md`, "Both halves are
 * optional, and an absence is not a value"): the board named a panel, the board
 * named a panel the wallet is not, the board has not said. Every test here is one
 * of those three, or the floor under them.
 */
class PanelHandshakeTest {

    // --- the field ---------------------------------------------------------

    @Test
    fun the_t5s3_profile_has_the_generators_numbers() {
        // tools/walletgen.py PANELS["t5s3"], firmware kPanelT5S3.
        val p = Panels.byName("t5s3")
        assertEquals(960, p.width)
        assertEquals(540, p.height)
        assertEquals(120, p.rowBytes)
        assertEquals(64_800, p.assetBytes)
    }

    @Test
    fun an_unknown_name_is_still_refused_by_name_and_lists_the_known_ones() {
        try {
            Panels.byName("x9")
            fail("x9 is not a panel")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("t5s3, x3, x4"))
        }
    }

    @Test
    fun the_three_known_fields_resolve_to_the_known_profiles() {
        assertSame(Panels.X4, Panels.fromField("x4,800,480,100,48000"))
        assertSame(Panels.X3, Panels.fromField("x3,792,528,99,52272"))
        assertSame(Panels.T5S3, Panels.fromField("t5s3,960,540,120,64800"))
    }

    @Test
    fun the_numbers_win_over_the_name() {
        // A known name with other numbers is not that panel: the device's own check
        // compares numbers and never reads the name.
        val p = Panels.fromField("x4,960,540,120,64800")!!
        assertEquals(960, p.width)
        assertTrue(p.sameGeometry(Panels.T5S3))
        assertFalse(p.sameGeometry(Panels.X4))
    }

    @Test
    fun a_field_that_does_not_parse_or_add_up_is_nothing() {
        for (bad in listOf(null, "", "t5s3", "t5s3,960,540,120", "t5s3,960,540,120,64800,1",
                           "T5S3,960,540,120,64800", "a-name-far-too-long,960,540,120,64800",
                           "t5s3,0,540,120,0", "t5s3,9999,540,1250,675000",
                           "t5s3,960,540,121,64800", "t5s3,960,540,120,64801",
                           "t5s3,960,x,120,64800")) {
            assertNull("'$bad'", Panels.fromField(bad))
        }
    }

    @Test
    fun the_refusal_carries_the_same_field() {
        assertSame(Panels.T5S3, Panels.fromRefusal("ERR wrong panel t5s3,960,540,120,64800"))
        assertSame(Panels.T5S3, Panels.fromRefusal("wrong panel t5s3,960,540,120,64800"))
        // A board before T-185 says only the words; it is still a wrong-panel refusal.
        assertNull(Panels.fromRefusal("ERR wrong panel"))
        assertTrue(Panels.isWrongPanel("ERR wrong panel"))
        assertTrue(Panels.isWrongPanel("ERR wrong panel t5s3,960,540,120,64800"))
        assertFalse(Panels.isWrongPanel("ERR wrong panelists"))
        assertFalse(Panels.isWrongPanel("ERR hash mismatch"))
        assertNull(Panels.fromRefusal("ERR hash mismatch"))
    }

    // --- the decision ------------------------------------------------------

    private fun wallet(panel: PanelProfile, items: Int): Wallet {
        val item = WalletItem(id = "0123456789abcdef", title = "t",
            createdAt = "2026-11-30T00:00:00Z", sortOrder = 0, pages = emptyList())
        return Wallet(WalletFormat.MANIFEST_FORMAT_VERSION, 1, panel.name,
            List(items) { item }, panelSpec = if (Panels.known(panel.name) === panel) null else panel)
    }

    @Test
    fun state_three_an_empty_wallet_with_no_answer_is_built_for_x4_as_before() {
        assertEquals(WalletPanelChoice.Import.Build(Panels.X4, fromBoard = false),
            WalletPanelChoice.forImport(wallet(Panels.X4, 0), null))
    }

    @Test
    fun state_three_a_wallet_with_documents_keeps_its_own_panel() {
        assertEquals(WalletPanelChoice.Import.Build(Panels.X3, fromBoard = false),
            WalletPanelChoice.forImport(wallet(Panels.X3, 1), null))
        assertNull(WalletPanelChoice.mismatch(wallet(Panels.X3, 1), null))
    }

    @Test
    fun state_one_an_empty_wallet_takes_the_boards_panel() {
        assertEquals(WalletPanelChoice.Import.Build(Panels.T5S3, fromBoard = true),
            WalletPanelChoice.forImport(wallet(Panels.X4, 0), Panels.T5S3))
    }

    @Test
    fun state_one_a_board_with_the_wallets_panel_adds_to_it() {
        assertEquals(WalletPanelChoice.Import.Build(Panels.T5S3, fromBoard = true),
            WalletPanelChoice.forImport(wallet(Panels.T5S3, 2), Panels.T5S3))
        assertNull(WalletPanelChoice.mismatch(wallet(Panels.T5S3, 2), Panels.T5S3))
    }

    @Test
    fun state_two_another_panel_is_a_mismatch_naming_both() {
        val m = WalletPanelChoice.forImport(wallet(Panels.X4, 1), Panels.T5S3)
        assertEquals(WalletPanelChoice.Import.Mismatch(Panels.X4, Panels.T5S3), m)
        assertEquals(m, WalletPanelChoice.mismatch(wallet(Panels.X4, 1), Panels.T5S3))
        assertEquals("800 x 480", Panels.X4.sizeLabel)
        assertEquals("960 x 540", Panels.T5S3.sizeLabel)
    }

    @Test
    fun the_connected_board_wins_then_the_only_paired_one_then_nobody() {
        val records = mapOf("AA" to Panels.X3, "BB" to Panels.T5S3)
        val rec: (String) -> PanelProfile? = { records[it] }
        // Connected: its live answer, else its record. Never another board's.
        assertSame(Panels.X4, WalletPanelChoice.boardPanel("AA", Panels.X4, listOf("BB"), rec))
        assertSame(Panels.X3, WalletPanelChoice.boardPanel("AA", null, listOf("BB"), rec))
        assertNull(WalletPanelChoice.boardPanel("CC", null, listOf("BB"), rec))
        // Not connected: the one paired board.
        assertSame(Panels.T5S3, WalletPanelChoice.boardPanel(null, null, listOf("BB"), rec))
        // Two paired boards and neither connected: not guessed.
        assertNull(WalletPanelChoice.boardPanel(null, null, listOf("AA", "BB"), rec))
        assertNull(WalletPanelChoice.boardPanel(null, null, emptyList(), rec))
    }

    // --- the record --------------------------------------------------------

    @Test
    fun the_record_holds_what_each_board_last_said_and_nothing_else() {
        val dir = Files.createTempDirectory("board-panels").toFile()
        try {
            val r = BoardPanels(dir)
            assertNull("no record is state three", r.panelOf("aa:bb"))
            assertTrue(r.fromInfo("aa:bb", "t5s3,960,540,120,64800"))
            assertSame(Panels.T5S3, r.panelOf("AA:BB"))
            // A new answer overwrites; a refusal is the same kind of answer.
            assertTrue(r.fromRefusal("AA:BB", "ERR wrong panel x3,792,528,99,52272"))
            assertSame(Panels.X3, BoardPanels(dir).panelOf("aa:bb"))
            // Nothing that is not the board's own panel words is written.
            assertFalse(r.fromInfo("AA:BB", "garbage"))
            assertFalse(r.fromRefusal("AA:BB", "ERR wrong panel"))
            assertFalse(r.fromRefusal("AA:BB", "ERR hash mismatch"))
            assertFalse(r.fromInfo(null, "t5s3,960,540,120,64800"))
            assertSame(Panels.X3, r.panelOf("AA:BB"))
            assertNull(r.panelOf("CC:DD"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun a_corrupt_record_file_is_moved_aside_and_reads_as_nothing() {
        val dir = Files.createTempDirectory("board-panels").toFile()
        try {
            java.io.File(dir, BoardPanels.FILE_NAME).writeText("{not json")
            val r = BoardPanels(dir)
            assertNull(r.panelOf("AA"))
            assertTrue(java.io.File(dir, BoardPanels.FILE_NAME + ".corrupt").isFile)
            assertTrue(r.fromInfo("AA", "x4,800,480,100,48000"))
            assertSame(Panels.X4, r.panelOf("AA"))
        } finally {
            dir.deleteRecursively()
        }
    }

    // --- the floor: one panel per wallet ------------------------------------

    @Test
    fun the_store_refuses_a_document_for_another_panel_beside_existing_ones() {
        val store = SyncFixtures.store()
        try {
            SyncFixtures.addItem(store, "Passport")
            assertEquals("x4", store.load().panelName)
            val item = store.pipeline(panel = Panels.T5S3).buildItem(
                itemId = WalletFormat.itemIdFor("Ticket", listOf("t.png")), title = "Ticket",
                createdAt = "2026-11-30T00:00:00Z", sortOrder = 0,
                sources = listOf(WalletPipeline.PageSource(SyncFixtures.page(), "t.png")),
                sink = MemoryAssetSink(), paper = "a5")
            try {
                store.addItem(item, listOf("t.png"), Panels.T5S3)
                fail("a t5s3 document joined an x4 wallet")
            } catch (e: IllegalStateException) {
                assertTrue(e.message!!.contains("800 x 480"))
            }
            assertEquals("the wallet was not rewritten", 1, store.load().items.size)
        } finally {
            store.root.deleteRecursively()
        }
    }

    @Test
    fun an_emptied_wallet_takes_the_next_boards_panel() {
        val store = SyncFixtures.store()
        try {
            val first = SyncFixtures.addItem(store, "Passport")
            store.deleteItem(first.id)
            val item = store.pipeline(panel = Panels.T5S3).buildItem(
                itemId = WalletFormat.itemIdFor("Ticket", listOf("t.png")), title = "Ticket",
                createdAt = "2026-11-30T00:00:00Z", sortOrder = 0,
                sources = listOf(WalletPipeline.PageSource(SyncFixtures.page(), "t.png")),
                sink = store.sink(), paper = "a5")
            store.addItem(item, listOf("t.png"), Panels.T5S3)
            val w = store.load()
            assertEquals("t5s3", w.panelName)
            assertSame(Panels.T5S3, w.panel)
            assertTrue(w.toManifestJson().contains("\"width\": 960"))
        } finally {
            store.root.deleteRecursively()
        }
    }

    @Test
    fun a_known_name_with_other_numbers_round_trips_by_its_numbers() {
        // T-185 review: "the numbers win" must survive a write and a read. A
        // manifest saying x4 at 960x540 is a 960x540 wallet, not an X4 one.
        val odd = Panels.resolve("x4", 960, 540)
        val w = Wallet(WalletFormat.MANIFEST_FORMAT_VERSION, 1, "x4", emptyList(), panelSpec = odd)
        val back = Wallet.fromManifestJson(w.toManifestJson())
        assertEquals(960, back.panel.width)
        assertEquals(540, back.panel.height)
        assertNotNull(back.panelSpec)
        assertEquals(w.toManifestJson(), back.toManifestJson())
        // A known name with its own numbers still needs no spec: every pre-T-185
        // manifest reads back byte-identical.
        val plain = Wallet(WalletFormat.MANIFEST_FORMAT_VERSION, 1, "x4", emptyList())
        val plainBack = Wallet.fromManifestJson(plain.toManifestJson())
        assertNull(plainBack.panelSpec)
        assertSame(Panels.X4, plainBack.panel)
        assertEquals(plain.toManifestJson(), plainBack.toManifestJson())
    }

    @Test
    fun an_unknown_name_without_numbers_is_refused_at_the_parse() {
        val text = Wallet(WalletFormat.MANIFEST_FORMAT_VERSION, 1, "x4", emptyList()).toManifestJson()
            .replace("\"name\": \"x4\"", "\"name\": \"zz\"")
            .replace(Regex("\"width\": \\d+,?\\s*"), "")
            .replace(Regex("\"height\": \\d+,?\\s*"), "")
        assertTrue(text.contains("\"zz\"") && !text.contains("\"width\""))
        try {
            Wallet.fromManifestJson(text)
            fail("a panel with no name this app knows and no numbers parsed")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("zz"))
        }
    }

    @Test
    fun a_panel_unknown_by_name_round_trips_through_the_manifest() {
        val odd = Panels.fromField("other,1024,600,128,76800")!!
        val w = wallet(odd, 1)
        val back = Wallet.fromManifestJson(w.toManifestJson())
        assertEquals("other", back.panelName)
        assertNotNull(back.panelSpec)
        assertTrue(back.panel.sameGeometry(odd))
        assertEquals(76_800, back.panel.assetBytes)
    }
}
