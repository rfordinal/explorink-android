package org.explorink.gpsbridge.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
        val codes = bigCodes()
        val level = WalletLevel(0, 0, 0, 0, emptyList(), null)
        val page = WalletPage("p001", "a4", linkedMapOf("fit" to level), codes)
        return WalletItem("bbbb000000000000", "Big", "2026-08-18T00:00:00Z", 0, listOf(page))
    }

    private fun bigCodes(): List<MachineReadableCode> {
        // One page with forty long codes: its chunk record alone is over 8,150 B,
        // and a page is never split across two chunks.
        return (0 until 40).map { i ->
            MachineReadableCode("c%03d".format(i), "qr", "X".repeat(200), true,
                "%016x".format(0x7700000000000000L + i), "portrait", 1, 4, 4, 100, 100,
                "0".repeat(64), null)
        }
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

    // --- T-2124 app review --------------------------------------------------

    /**
     * Finding 1: a re-import under the same item id that is refused as too big
     * leaves the old document's asset files byte-identical. The asset ids are the
     * same names, so an unstaged import had overwritten them before the refusal.
     */
    @Test
    fun a_refused_reimport_leaves_the_old_documents_assets_byte_identical() {
        val store = SyncFixtures.store()
        val old = SyncFixtures.addItem(store, "Passport")
        val before = store.treeDir.walk().filter { it.isFile }
            .associate { it.path to it.readBytes() }

        // The same id, other pixels: every asset gets the old file names and new bytes.
        val inverted = SyncFixtures.page().let { g ->
            GrayImage(g.width, g.height, ByteArray(g.pixels.size) { (255 - g.pixels[it]).toByte() })
        }
        val staged = store.stagingSink()
        val again = store.pipeline().buildItem(old.id, old.title, old.createdAt, 0,
            listOf(WalletPipeline.PageSource(inverted, "Passport-0.png")), staged, paper = "a5")
        val stagedDir = File(store.root, "staging")
        assertTrue("the re-render must reuse the old names with other bytes",
            stagedDir.walk().filter { it.isFile }.any { f ->
                val twin = File(File(store.treeDir, f.parentFile.name), f.name)
                twin.isFile && !twin.readBytes().contentEquals(f.readBytes())
            })
        val big = again.copy(pages = listOf(again.pages[0].copy(codes = bigCodes())))
        try {
            store.addItem(big, listOf("Passport-0.png"), staged = staged)
            fail("the store accepted a page over the device's list budget")
        } catch (e: WalletV3.TooBig) {
            // expected
        }
        val after = store.treeDir.walk().filter { it.isFile }
            .associate { it.path to it.readBytes() }
        assertEquals(before.keys, after.keys)
        for ((path, bytes) in before) assertTrue(path, bytes.contentEquals(after.getValue(path)))
        assertTrue(stagedDir.listFiles().isNullOrEmpty())
        assertEquals(old, store.load().items.single())
    }

    @Test
    fun two_imports_at_once_stage_apart() {
        // A rotation or a share intent runs a second import beside the first; a
        // shared staging directory let the second wipe the first's files.
        val store = SyncFixtures.store()
        val first = store.stagingSink()
        val a = store.pipeline().buildItem(WalletFormat.itemIdFor("A", listOf("a.png")),
            "A", "2026-08-19T00:00:00Z", 0,
            listOf(WalletPipeline.PageSource(SyncFixtures.page(), "a.png")), first, paper = "a5")
        val second = store.stagingSink()
        val b = store.pipeline().buildItem(WalletFormat.itemIdFor("B", listOf("b.png")),
            "B", "2026-08-19T00:00:00Z", 0,
            listOf(WalletPipeline.PageSource(SyncFixtures.page(), "b.png")), second, paper = "a5")
        store.addItem(a, listOf("a.png"), staged = first)
        store.addItem(b, listOf("b.png"), staged = second)
        val wallet = store.load()
        assertEquals(2, wallet.items.size)
        for (id in wallet.assetIds()) assertTrue(id, store.assetFile(id, "dat").isFile)
    }

    @Test
    fun an_accepted_staged_import_lands_in_the_tree() {
        val store = SyncFixtures.store()
        val staged = store.stagingSink()
        val item = store.pipeline().buildItem(WalletFormat.itemIdFor("Doc", listOf("d.png")),
            "Doc", "2026-08-19T00:00:00Z", 0,
            listOf(WalletPipeline.PageSource(SyncFixtures.page(), "d.png")), staged, paper = "a5")
        store.addItem(item, listOf("d.png"), staged = staged)
        val wallet = store.load()
        for (id in wallet.assetIds()) assertTrue(id, store.assetFile(id, "dat").isFile)
        assertTrue(File(store.root, "staging").listFiles().isNullOrEmpty())
        assertTrue(WalletSyncPlan.build(wallet, store.treeDir).isNotEmpty())
    }

    /** Fails one path once, then answers OK to everything. */
    private class FailOnce(val path: String) : WalletTransport {
        override val name = "fake"
        override val label = "fake"
        override val bytesPerSecond = 100_000
        override val resumesAcrossSessions = false
        val sentPaths = ArrayList<String>()
        private var done = false
        override fun isReady() = true
        override fun cancel() {}
        override fun send(job: SendJob, cb: SendCallback) {
            sentPaths.add(job.relPath)
            if (job.relPath == path && !done) {
                done = true
                cb.onFailed("timeout", retryable = true)
                return
            }
            cb.onConfirmed("ok")
        }
    }

    /**
     * Finding 3: the root is not sent while a list page or chunk failed in this
     * pass. The next pass sends the chunk, then the root -- no `ERR missing`, no
     * resend of every list file.
     */
    @Test
    fun the_root_waits_for_a_failed_chunk() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "One")
        SyncFixtures.addItem(store, "Two", pages = 2)
        val q = SyncFixtures.queue(store, full = true, board = boardA)
        q.queueAll()
        val chunk = q.plan.first { it.key.startsWith(SyncAsset.CHUNK_PREFIX) }
        val t = FailOnce(chunk.relPath)
        val e = WalletSyncEngine(SyncFixtures.bytesOf(store), Recorder())
        e.setQueue(q)
        e.useTransport(t)
        e.start()

        val manifests = q.plan.count { it.isManifest }
        assertEquals(manifests + 1, t.sentPaths.count { it.endsWith(".json") })
        assertEquals(1, t.sentPaths.count { it == WalletV3.ROOT_REL_PATH })
        assertTrue(t.sentPaths.indexOf(WalletV3.ROOT_REL_PATH) >
            t.sentPaths.lastIndexOf(chunk.relPath))
        assertTrue(q.pending().isEmpty())
    }

    @Test
    fun next_holds_the_root_while_a_wanted_list_file_is_failed() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val q = SyncFixtures.queue(store, full = true, board = boardA)
        q.queueAll()
        for (a in q.plan.filter { it.isListOrChunk }) q.fail(a.key, "timeout")
        val n = q.next()
        assertTrue(n != null && !n.isManifest)
    }

    /** Holds every send after the first [answered] are answered by [answer]. */
    private class ThenHold(val answer: (String) -> String?) : WalletTransport {
        override val name = "fake"
        override val label = "fake"
        override val bytesPerSecond = 100_000
        override val resumesAcrossSessions = false
        val sentPaths = ArrayList<String>()
        override fun isReady() = true
        override fun cancel() {}
        override fun send(job: SendJob, cb: SendCallback) {
            sentPaths.add(job.relPath)
            val reply = answer(job.relPath) ?: return // held: the link died
            if (reply == "OK") cb.onConfirmed("ok") else cb.onFailed(reply, retryable = true)
        }
    }

    /**
     * Finding 4: "resend the root this session" is a session flag. A session that
     * dies before the root lands leaves the documents usable on the phone, as the
     * device still lists them.
     */
    @Test
    fun a_session_that_dies_before_the_root_lands_keeps_the_root_confirmed() {
        val store = SyncFixtures.store()
        val item = SyncFixtures.addItem(store, "Passport")
        synced(store, boardA)

        // ERR missing on the root, then the link dies under the first list resend.
        // The heal persists the ledger; the old code persisted it without the root.
        var roots = 0
        val t = ThenHold { path ->
            when {
                path == WalletV3.ROOT_REL_PATH && roots++ == 0 -> "ERR missing 0123456789abcdef"
                path.endsWith(".json") -> null
                else -> "OK"
            }
        }
        val q = SyncFixtures.queue(store, full = true, board = boardA)
        q.queueAll()
        val e = WalletSyncEngine(SyncFixtures.bytesOf(store), Recorder(),
            persist = { store.saveSyncState(it) })
        e.setQueue(q)
        e.useTransport(t)
        e.start()
        e.stop("link lost")

        val reloaded = SyncFixtures.queue(store, full = true, board = boardA)
        reloaded.queueAll()
        assertTrue(SyncAsset.ROOT_KEY in reloaded.confirmed)
        val st = reloaded.statusOf(item.id)
        assertTrue(st.usable)
        assertNotEquals(SyncState.ERROR, st.state)
    }

    @Test
    fun resend_root_makes_it_pending_without_touching_the_ledger() {
        val store = SyncFixtures.store()
        val item = SyncFixtures.addItem(store, "Passport")
        synced(store, boardA)
        val q = SyncFixtures.queue(store, full = true, board = boardA)
        q.queueAll()
        q.resendRoot()
        assertEquals(listOf(SyncAsset.ROOT_KEY), q.pending().map { it.key })
        assertTrue(SyncAsset.ROOT_KEY in q.confirmed)
        assertEquals(SyncState.FULLY_SYNCED, q.statusOf(item.id).state)
        store.saveSyncState(q)
        assertTrue(SyncAsset.ROOT_KEY in store.loadState().ledgerOf(boardA).confirmed)
    }

    /**
     * Finding 5: retired list pages and chunks leave every board's ledger when the
     * wallet changes, not only the ledger of the board being synced.
     */
    @Test
    fun an_edit_prunes_retired_list_files_from_every_board() {
        val store = SyncFixtures.store()
        val item = SyncFixtures.addItem(store, "Passport")
        synced(store, boardA)
        synced(store, boardB)
        val oldLists = store.loadState().ledgerOf(boardB).confirmed.keys
            .filter { SyncAsset.isListOrChunkKey(it) }
        assertTrue(oldLists.isNotEmpty())

        store.rename(item.id, "Passport (renewed)")
        val files = WalletV3.split(store.load())
        val live = files.lists.map { SyncAsset.LIST_PREFIX + it.first }.toSet() +
            files.chunks.map { SyncAsset.CHUNK_PREFIX + it.first }
        for (b in listOf(boardA, boardB)) {
            val keys = store.loadState().ledgerOf(b).confirmed.keys
            assertTrue(b, keys.filter { SyncAsset.isListOrChunkKey(it) }.all { it in live })
            // Assets are not list files and stay.
            assertTrue(b, keys.any { !SyncAsset.isListOrChunkKey(it) && it != SyncAsset.ROOT_KEY })
        }
    }

    @Test
    fun a_wallet_that_cannot_split_does_not_wipe_list_confirmations() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val q = synced(store, boardA)
        val lists = q.confirmed.keys.filter { SyncAsset.isListOrChunkKey(it) }
        assertTrue(lists.isNotEmpty())
        // What syncQueue builds for a TooBig wallet: an empty plan, the ledger kept.
        val empty = WalletSyncQueue(emptyList(), q.confirmed, q.errors, board = boardA)
        store.saveSyncState(empty)
        assertTrue(store.loadState().ledgerOf(boardA).confirmed.keys.containsAll(lists))
    }
}
