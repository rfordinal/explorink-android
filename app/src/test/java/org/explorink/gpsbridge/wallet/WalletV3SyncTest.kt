package org.explorink.gpsbridge.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * The phone side of manifest v3 sync (T-2124, `docs/tasks/T-2124.md`, "Phone sync"
 * and "Size budget is enforced where content changes"): the send order, the root
 * every session, the `ERR missing` heal, the per-board ledger, the refusal the
 * rider can act on, and the edit refused before it is written.
 */
class WalletV3SyncTest {

    private val boardA = "AA:BB:CC:DD:EE:01"
    private val boardB = "AA:BB:CC:DD:EE:02"

    private class Recorder : WalletSyncEngine.Listener {
        val confirmed = ArrayList<String>()
        val failed = ArrayList<Pair<String, String>>()
        var lastReason = ""

        override fun onAssetConfirmed(a: SyncAsset, transport: String, detail: String) {
            confirmed.add(a.key)
        }

        override fun onAssetFailed(a: SyncAsset, reason: String) {
            failed.add(a.key to reason)
        }

        override fun onSyncFinished(confirmed: Int, failed: Int, remaining: Int, reason: String) {
            lastReason = reason
        }
    }

    /** Answers the root with [rootReply] for the first [times] sends, OK otherwise. */
    private class RootRefusing(val rootReply: String, var times: Int) : WalletTransport {
        override val name = "fake"
        override val label = "fake"
        override val bytesPerSecond = 100_000
        override val resumesAcrossSessions = false
        val sentPaths = ArrayList<String>()
        override fun isReady() = true
        override fun cancel() {}
        override fun send(job: SendJob, cb: SendCallback) {
            sentPaths.add(job.relPath)
            if (job.relPath == WalletV3.ROOT_REL_PATH && times > 0) {
                times--
                cb.onFailed(rootReply, retryable = true)
                return
            }
            cb.onConfirmed("ok")
        }
    }

    private fun synced(store: WalletStore, board: String): WalletSyncQueue {
        val q = SyncFixtures.queue(store, full = true, board = board)
        q.queueAll()
        val e = WalletSyncEngine(SyncFixtures.bytesOf(store), Recorder(),
            persist = { store.saveSyncState(it) })
        e.setQueue(q)
        e.useTransport(SyncFixtures.FakeTransport())
        e.start()
        assertTrue(q.pending().isEmpty())
        return q
    }

    // --- order ---------------------------------------------------------------

    @Test
    fun the_plan_sends_lists_and_chunks_then_the_root_then_the_assets() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "One")
        SyncFixtures.addItem(store, "Two", pages = 2)
        val plan = WalletSyncPlan.build(store.load(), store.treeDir)
        val files = WalletV3.split(store.load())
        val expected = files.lists.map { "l/${it.first}" } + files.chunks.map { "m/${it.first}" } +
            SyncAsset.ROOT_KEY
        assertEquals(expected, plan.take(expected.size).map { it.key })
        assertTrue(plan.drop(expected.size).none { it.isManifest })
        assertTrue(plan.take(expected.size).all { it.cls == SyncClass.MANIFEST && it.inline != null })
    }

    // --- the root every session ---------------------------------------------

    @Test
    fun the_root_is_sent_again_in_every_session_and_nothing_else_is() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        synced(store, boardA)

        // The next session: a fresh queue off the ledger, as the sync screen builds it.
        val q = SyncFixtures.queue(store, full = true, board = boardA)
        q.queueAll()
        val t = SyncFixtures.FakeTransport()
        val e = WalletSyncEngine(SyncFixtures.bytesOf(store), Recorder())
        e.setQueue(q)
        e.useTransport(t)
        e.start()
        // Only the root: it is what makes the device check the card's list files.
        assertEquals(listOf(WalletV3.ROOT_REL_PATH), t.sentPaths)
        assertTrue(q.pending().isEmpty())
    }

    // --- ERR missing ----------------------------------------------------------

    @Test
    fun err_missing_on_the_root_resends_every_list_file_in_the_same_pass() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        synced(store, boardA)

        // The card lost a chunk behind this phone's back.
        val q = SyncFixtures.queue(store, full = true, board = boardA)
        q.queueAll()
        val rec = Recorder()
        val t = RootRefusing("ERR missing 0123456789abcdef", times = 1)
        val e = WalletSyncEngine(SyncFixtures.bytesOf(store), rec,
            persist = { store.saveSyncState(it) })
        e.setQueue(q)
        e.useTransport(t)
        e.start()

        val lists = q.plan.filter { it.isListOrChunk }.map { it.relPath }
        assertEquals(listOf(WalletV3.ROOT_REL_PATH) + lists + WalletV3.ROOT_REL_PATH, t.sentPaths)
        assertEquals("everything confirmed", rec.lastReason)
        assertTrue(q.pending().isEmpty())
        assertTrue(q.errors.isEmpty())
        assertEquals(SyncState.FULLY_SYNCED, q.statusOf(store.load().items[0].id).state)
    }

    @Test
    fun a_card_that_keeps_saying_missing_ends_the_run_instead_of_looping() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val q = SyncFixtures.queue(store, full = true, board = boardA)
        q.queueAll()
        val rec = Recorder()
        val t = RootRefusing("ERR missing 0123456789abcdef", times = Int.MAX_VALUE)
        val e = WalletSyncEngine(SyncFixtures.bytesOf(store), rec)
        e.setQueue(q)
        e.useTransport(t)
        e.start()

        // One heal, then the ordinary passes: never dozens of root sends.
        val roots = t.sentPaths.count { it == WalletV3.ROOT_REL_PATH }
        assertEquals(1 + WalletSyncEngine.MAX_PASSES, roots)
        assertTrue(rec.lastReason.startsWith("gave up"))
        assertFalse(q.statusOf(store.load().items[0].id).usable)
    }

    // --- per-board ledger ------------------------------------------------------

    @Test
    fun confirmations_from_one_board_are_not_believed_for_another() {
        val store = SyncFixtures.store()
        val item = SyncFixtures.addItem(store, "Passport")
        synced(store, boardA)

        val forA = SyncFixtures.queue(store, full = true, board = boardA)
        forA.queueAll()
        assertEquals(SyncState.FULLY_SYNCED, forA.statusOf(item.id).state)

        val forB = SyncFixtures.queue(store, full = true, board = boardB)
        forB.queueAll()
        assertTrue(forB.confirmed.isEmpty())
        assertEquals(forB.plan.size, forB.pending().size)
        assertEquals(SyncState.QUEUED, forB.statusOf(item.id).state)

        // Lowercase is the same board: the key BoardPanels uses is uppercase.
        assertEquals(forA.confirmed.keys,
            store.syncQueue(boardA.lowercase()).confirmed.keys)
        // No board known: nothing is on any card.
        assertTrue(store.syncQueue(null).confirmed.isEmpty())
        assertEquals(boardA, store.loadState().lastBoard)
    }

    @Test
    fun syncing_board_b_leaves_board_as_ledger_alone() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val a = synced(store, boardA)
        synced(store, boardB)
        assertEquals(a.confirmed.keys, store.loadState().ledgerOf(boardA).confirmed.keys)
        assertEquals(boardB, store.loadState().lastBoard)
    }

    @Test
    fun a_state_file_from_before_the_per_board_ledger_is_dropped() {
        val store = SyncFixtures.store()
        val item = SyncFixtures.addItem(store, "Passport")
        File(store.root, "state.json").writeText(
            "{\"version\": 2, \"confirmed\": {\"root\": {\"sha256\": \"x\", \"bytes\": 1, " +
                "\"transport\": \"ble\", \"atMs\": 1}}, \"queued\": [\"${item.id}\"], " +
                "\"errors\": {}, \"sourceNames\": {}}")
        val state = store.loadState()
        assertTrue(state.boards.isEmpty())
        assertEquals(null, state.lastBoard)
        // Intent is not about a card and survives.
        assertEquals(setOf(item.id), state.queued)
    }

    // --- refusals the rider can act on ----------------------------------------

    @Test
    fun manifest_too_big_or_oom_on_a_list_file_is_a_list_refusal() {
        for (reply in listOf("ERR manifest too big", "ERR oom")) {
            val store = SyncFixtures.store()
            SyncFixtures.addItem(store, "Passport")
            val q = SyncFixtures.queue(store, full = true, board = boardA)
            q.queueAll()
            val t = RootRefusing(reply, times = Int.MAX_VALUE)
            val e = WalletSyncEngine(SyncFixtures.bytesOf(store), Recorder())
            e.setQueue(q)
            e.useTransport(t)
            e.start()
            assertTrue(reply, q.listRefused())
        }
        assertTrue(WalletSyncQueue.isListRefusal("ERR manifest too big"))
        assertFalse(WalletSyncQueue.isListRefusal("ERR crc mismatch"))
        assertFalse(WalletSyncQueue.isListRefusal("ERR missing 0123456789abcdef"))
        assertTrue(WalletSyncQueue.isMissingRefusal("ERR missing 0123456789abcdef"))
        assertFalse(WalletSyncQueue.isMissingRefusal("ERR missing"))
    }

    @Test
    fun an_asset_refused_for_memory_is_not_a_list_refusal() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val q = SyncFixtures.queue(store, full = true, board = boardA)
        q.queueAll()
        q.fail(q.plan.first { !it.isManifest }.key, "ERR oom")
        assertFalse(q.listRefused())
        q.fail(SyncAsset.ROOT_KEY, "ERR crc mismatch")
        assertFalse(q.listRefused())
    }

    // --- the budget at edit time ------------------------------------------------

    private fun tooBigItem(): WalletItem {
        // One page with forty long codes: its chunk record alone is over 8,150 B,
        // and a page is never split across two chunks.
        val codes = (0 until 40).map { i ->
            MachineReadableCode("c%03d".format(i), "qr", "X".repeat(200), true,
                "%016x".format(0x7700000000000000L + i), "portrait", 1, 4, 4, 100, 100,
                "0".repeat(64), null)
        }
        val level = WalletLevel(0, 0, 0, 0, emptyList(), null)
        val page = WalletPage("p001", "a4", linkedMapOf("fit" to level), codes)
        return WalletItem("bbbb000000000000", "Big", "2026-08-18T00:00:00Z", 0, listOf(page))
    }

    @Test
    fun an_edit_that_would_not_fit_is_refused_and_changes_nothing() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        synced(store, boardA)
        val manifest = File(store.treeDir, "manifest.json")
        val before = manifest.readBytes()
        val stateBefore = File(store.root, "state.json").readBytes()
        val treeBefore = store.treeDir.walk().filter { it.isFile }.map { it.path }.toSet()

        val big = tooBigItem()
        // The pipeline writes assets before the store is asked: they must go again.
        for (c in big.pages[0].codes) store.sink().write(c.assetId, ByteArray(64), null)
        try {
            store.addItem(big, listOf("big.png"))
            fail("the store accepted a page over the device's list budget")
        } catch (e: WalletV3.TooBig) {
            assertTrue(e.bytes > WalletV3.PLAIN_FILE_MAX)
        }
        assertTrue(before.contentEquals(manifest.readBytes()))
        assertTrue(stateBefore.contentEquals(File(store.root, "state.json").readBytes()))
        assertEquals(treeBefore, store.treeDir.walk().filter { it.isFile }.map { it.path }.toSet())
        assertEquals(1, store.load().items.size)
    }
}
