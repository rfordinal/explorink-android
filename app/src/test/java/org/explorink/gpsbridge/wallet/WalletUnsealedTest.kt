package org.explorink.gpsbridge.wallet

import org.explorink.gpsbridge.TransferFrames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-2124's last defect: a board whose card holds files the device will not draw
 * cannot be repaired from the phone, because nothing ever takes an asset back out
 * of the ledger. Measured on an X3 on 2026-12-02: ten assets sealed over BLE,
 * overwritten with the phone's `EWA1` over Wi-Fi minutes later, and every
 * Bluetooth sync after that sent only the root while the app said "Sent.".
 *
 * Two halves, two populations:
 *  - (c) the phone knows what it overwrote: a Wi-Fi upload drops that asset's
 *    confirmation from every board ledger ([WalletLocalState.overwrittenByWifi]).
 *  - (a) the device says what it holds unsealed, in the root's `OK`, and the phone
 *    drops those confirmations ([WalletSyncQueue.forgetUnsealed]).
 */
class WalletUnsealedTest {

    private val boardA = SyncFixtures.BOARD
    private val boardB = "AA:BB:CC:DD:EE:02"
    private val wifi = WalletSyncQueue.wifiBoard("192.168.69.142")

    /** Every asset of [store]'s plan confirmed on [board] over [transport] at [atMs]. */
    private fun confirmAll(store: WalletStore, board: String, transport: String, atMs: Long,
                           only: (SyncAsset) -> Boolean = { true }): WalletSyncQueue {
        val q = SyncFixtures.queue(store, full = true, board = board)
        q.queueAll()
        for (a in q.plan) if (only(a)) q.confirm(a, transport, atMs)
        store.saveSyncState(q)
        return q
    }

    private fun assets(q: WalletSyncQueue) = q.plan.filter { !it.isManifest }

    // --- (c) the phone invalidates what it overwrote -------------------------

    @Test
    fun a_wifi_upload_after_a_ble_confirmation_puts_the_asset_back_in_the_plan() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val sealed = confirmAll(store, boardA, "ble", 1_000L)
        val victim = assets(sealed).first()

        // The Wi-Fi run, credited to WIFI:<host> as it must be (T-2124 review 2):
        // the phone's EWA1 bytes now sit on the card under this id.
        confirmAll(store, wifi, "wifi", 2_000L, only = { it.key == victim.key })

        // The next Bluetooth sync to that board plans it again, and only it.
        val next = SyncFixtures.queue(store, full = true, board = boardA)
        assertFalse("overwritten over Wi-Fi", next.isConfirmed(victim))
        assertEquals(listOf(victim.key), next.pending().filter { !it.isManifest }.map { it.key })
        // ...and the first save drops the dead entry from disk, not only from view.
        store.saveSyncState(next)
        assertFalse(store.loadState().boards[boardA]!!.confirmed.containsKey(victim.key))
    }

    @Test
    fun a_wifi_upload_drops_the_confirmation_on_every_board() {
        // Nothing says which board's network the phone was on, so every board's
        // file is presumed overwritten. One resend too many on the board that never
        // saw that network beats a refused document on the one that did.
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val q = confirmAll(store, boardA, "ble", 1_000L)
        confirmAll(store, boardB, "ble", 1_500L)
        val victim = assets(q).first()
        confirmAll(store, wifi, "wifi", 2_000L, only = { it.key == victim.key })

        for (b in listOf(boardA, boardB)) {
            assertFalse(b, SyncFixtures.queue(store, board = b).isConfirmed(victim))
        }
        // The Wi-Fi ledger itself is left alone: it is the record of what was written.
        assertTrue(store.loadState().ledgerOf(wifi).confirmed.containsKey(victim.key))
    }

    @Test
    fun a_ble_confirmation_after_the_wifi_upload_stands() {
        // The repair itself: once Bluetooth has sent the file again, the device
        // sealed it, and the old Wi-Fi record must not undo that for ever.
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val q = confirmAll(store, boardA, "ble", 1_000L)
        val victim = assets(q).first()
        confirmAll(store, wifi, "wifi", 2_000L, only = { it.key == victim.key })
        confirmAll(store, boardA, "ble", 3_000L, only = { it.key == victim.key })

        val next = SyncFixtures.queue(store, full = true, board = boardA)
        assertTrue(next.isConfirmed(victim))
        assertTrue(next.pending().none { !it.isManifest })
    }

    @Test
    fun a_wifi_confirmation_on_a_board_ledger_never_counts() {
        // A Bluetooth run switched to Wi-Fi mid-way confirms into the board's own
        // queue (WalletSyncEngine.useTransport keeps the queue). That file is the
        // phone's EWA1 on that board just the same.
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val q = SyncFixtures.queue(store, full = true, board = boardA)
        q.queueAll()
        val victim = assets(q).first()
        for (a in q.plan) q.confirm(a, if (a.key == victim.key) "wifi" else "ble", 1_000L)
        store.saveSyncState(q)

        val next = SyncFixtures.queue(store, full = true, board = boardA)
        assertFalse(next.isConfirmed(victim))
        assertTrue(next.isConfirmed(assets(q)[1]))
    }

    @Test
    fun the_x3_ledger_of_2026_12_02_heals_on_its_first_read() {
        // The shape of the failed run's state.json, written by an app that predates
        // this rule: lists, chunk, root and assets over BLE, then the assets again
        // under WIFI:<host> a few minutes later. Nothing in it changes; the read does.
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        SyncFixtures.addItem(store, "Licence")
        val q = confirmAll(store, boardA, "ble", 1_796_209_265_292L)
        val assetKeys = assets(q).map { it.key }.toSet()
        confirmAll(store, wifi, "wifi", 1_796_209_554_640L, only = { !it.isManifest })

        val next = SyncFixtures.queue(store, full = true, board = boardA)
        next.resendRoot()
        val pendingAssets = next.pending().filter { !it.isManifest }.map { it.key }.toSet()
        assertEquals("every overwritten asset goes again", assetKeys, pendingAssets)
        assertTrue("the list itself was never overwritten",
            next.plan.filter { it.isListOrChunk }.all { next.isConfirmed(it) })
    }

    // --- (a) the device says what it holds unsealed --------------------------

    @Test
    fun the_bin_is_the_first_byte_low_seven_bits_like_the_firmware() {
        // The same cases as the firmware's WalletUnsealed.TheBinIsTheFirstByteLowSevenBits.
        assertEquals(0x0c, WalletSyncQueue.unsealedBin("0c5901686dec30b8"))
        assertEquals(0x30, WalletSyncQueue.unsealedBin("b02fd1071ca5887f"))
        assertEquals(0x7f, WalletSyncQueue.unsealedBin("ffffffffffffffff"))
        assertEquals(0x00, WalletSyncQueue.unsealedBin("80aaaaaaaaaaaaaa"))
        assertEquals(-1, WalletSyncQueue.unsealedBin(SyncAsset.ROOT_KEY))
        assertEquals(-1, WalletSyncQueue.unsealedBin("m/45bb8a680b6ee647"))
    }

    @Test
    fun the_filter_reads_the_firmwares_own_tail() {
        // Byte for byte the string WalletUnsealed.TheTailIsByteOrderedLowBitFirst
        // pins on the device side: bins 0, 9 and 127.
        val bins = WalletSyncQueue.parseUnsealedFilter("01020000000000000000000000000080")!!
        assertTrue(bins.test(0))
        assertTrue(bins.test(9))
        assertTrue(bins.test(127))
        assertFalse(bins.test(8))
        assertFalse(bins.test(1))
        assertNull(WalletSyncQueue.parseUnsealedFilter("0102"))
        assertNull(WalletSyncQueue.parseUnsealedFilter("01020000000000000000000000000080ff"))
    }

    @Test
    fun the_status_line_carries_the_tail_and_an_old_line_still_parses() {
        val ok = TransferFrames.parseStatus("OK 150 1a2b3c4d unsealed 01020000000000000000000000000080")
        assertEquals(TransferFrames.Status.Ok(150, 0x1a2b3c4dL, "01020000000000000000000000000080"), ok)
        assertEquals(TransferFrames.Status.Ok(150, 0x1a2b3c4dL), TransferFrames.parseStatus("OK 150 1a2b3c4d"))
        // A tail that says "unsealed" and does not read is kept as unreadable, so
        // the transport can log it; it is never guessed at.
        assertEquals(TransferFrames.Status.Ok(150, 0x1a2b3c4dL, TransferFrames.UNSEALED_UNREADABLE),
            TransferFrames.parseStatus("OK 150 1a2b3c4d unsealed zz"))
        // Any other tail is ignored, as an older app ignores this one.
        assertEquals(TransferFrames.Status.Ok(150, 0x1a2b3c4dL),
            TransferFrames.parseStatus("OK 150 1a2b3c4d later 0102"))
        // Upper case and a doubled space read the same filter.
        assertEquals(TransferFrames.Status.Ok(150, 0x1a2b3c4dL, "01020000000000000000000000000080"),
            TransferFrames.parseStatus("OK 150 1a2b3c4d  unsealed 01020000000000000000000000000080".uppercase()
                .replace("UNSEALED", "unsealed").replace("OK", "OK")))
        assertEquals("01020000000000000000000000000080",
            WalletSyncQueue.unsealedOf("OK 150 1a2b3c4d  unsealed 01020000000000000000000000000080".uppercase()
                .replace("UNSEALED", "unsealed")))
        assertEquals("01020000000000000000000000000080",
            WalletSyncQueue.unsealedOf("OK 150 1a2b3c4d unsealed 01020000000000000000000000000080"))
        assertNull(WalletSyncQueue.unsealedOf("OK 150 1a2b3c4d"))
    }

    private fun filterFor(vararg keys: String): String {
        val b = ByteArray(16)
        for (k in keys) {
            val bin = WalletSyncQueue.unsealedBin(k)
            b[bin shr 3] = (b[bin shr 3].toInt() or (1 shl (bin and 7))).toByte()
        }
        return b.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    @Test
    fun forget_unsealed_drops_the_assets_of_a_set_bin_and_nothing_else() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        SyncFixtures.addItem(store, "Licence")
        val q = confirmAll(store, boardA, "ble", 1_000L)
        val victim = assets(q).first()
        val sharing = assets(q).filter { WalletSyncQueue.unsealedBin(it.key) == WalletSyncQueue.unsealedBin(victim.key) }

        assertEquals(sharing.size, q.forgetUnsealed(filterFor(victim.key)))
        assertFalse(q.isConfirmed(victim))
        for (a in q.plan) {
            if (a in sharing) continue
            assertTrue("${a.key} untouched", q.isConfirmed(a))
        }
        // A malformed filter drops nothing.
        assertEquals(0, q.forgetUnsealed("not a filter"))
    }

    @Test
    fun a_dropped_asset_leaves_the_riders_queue_alone() {
        // Unqueue is the rider cancelling a send (WalletItemActivity). The device's
        // report drops the confirmation -- the document reads as not on the device,
        // which is true -- and must not put the document back in the queue.
        val store = SyncFixtures.store()
        val item = SyncFixtures.addItem(store, "Passport")
        val q = confirmAll(store, boardA, "ble", 1_000L)
        q.unqueue(item.id)
        val victim = assets(q).first()
        assertEquals(1, q.forgetUnsealed(filterFor(victim.key)))
        assertFalse(item.id in q.queuedItems)
        assertFalse(q.isConfirmed(victim))
        assertFalse(victim in q.pending())
    }

    @Test
    fun a_queued_dropped_asset_is_pending_again() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val q = confirmAll(store, boardA, "ble", 1_000L)
        val victim = assets(q).first()
        q.forgetUnsealed(filterFor(victim.key))
        assertTrue(victim in q.pending())
    }

    // --- converging: a bad file the phone will not send -----------------------

    /** Two assets of one item in one bin (0x0c): a wanted FIT, a deferred 1:1. */
    private fun sharedBinQueue(confirmed: Map<String, ConfirmedAsset>,
                               wifiWritten: Set<String> = emptySet()): WalletSyncQueue {
        fun a(key: String, cls: SyncClass, order: Long) = SyncAsset(key, "item1", "p0", cls,
            "wallet/${key.take(2)}/$key.dat", 100, "sha-$key", order)
        val plan = listOf(a("0c00000000000001", SyncClass.FIT, 1), a("8c00000000000002", SyncClass.ONE_TO_ONE, 2))
        return WalletSyncQueue(plan, confirmed, queued = setOf("item1"), board = boardA,
            wifiWritten = wifiWritten)
    }

    private fun ble(key: String, at: Long) = ConfirmedAsset("sha-$key", 100, "ble", at)

    @Test
    fun a_bad_file_the_phone_will_not_send_stops_costing_resends_after_one_session() {
        // The deferred 1:1 level was sealed over Bluetooth once, then went bad on
        // the card (a card reader). The phone will not send it, so the device keeps
        // naming its bin -- and its
        // good FIT neighbour in that bin was resent in every session, for ever
        // (T-2124 review, firmware 1).
        val filter = filterFor("0c00000000000001")
        val q = sharedBinQueue(mapOf(
            "0c00000000000001" to ble("0c00000000000001", 1L),
            "8c00000000000002" to ble("8c00000000000002", 1L)))
        val fit = q.plan[0]
        val oneToOne = q.plan[1]

        // Session 1: both leave the delivered count, the FIT goes again.
        assertEquals(2, q.forgetUnsealed(filter))
        assertEquals(listOf(fit), q.pending())
        assertFalse(q.isConfirmed(oneToOne))
        assertEquals(WalletSyncQueue.UNSEALED_MARK, q.confirmed[oneToOne.key]?.transport)
        q.confirm(fit, "ble", 2L)

        // Session 2: the same report. The mark explains the bin; nothing is resent.
        assertEquals(0, q.forgetUnsealed(filter))
        assertTrue(q.isConfirmed(fit))
        assertTrue(q.pending().isEmpty())
    }

    @Test
    fun the_mark_survives_a_save_and_goes_when_the_file_is_sent() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val q = confirmAll(store, boardA, "ble", 1_000L)
        val deferred = q.plan.first { it.cls.deferred }
        q.deferFullQuality(deferred.itemId!!)
        q.forgetUnsealed(filterFor(deferred.key))
        store.saveSyncState(q)

        val again = SyncFixtures.queue(store, board = boardA)
        assertEquals(WalletSyncQueue.UNSEALED_MARK, again.confirmed[deferred.key]?.transport)
        assertFalse(again.isConfirmed(deferred))
        // The rider asks for full quality: it is pending, and its confirmation
        // replaces the mark.
        again.requestFullQuality(deferred.itemId!!)
        assertTrue(deferred in again.pending())
        again.confirm(deferred, "ble", 3_000L)
        assertTrue(again.isConfirmed(deferred))
    }

    @Test
    fun a_wifi_written_file_the_phone_will_not_send_explains_its_bin_at_once() {
        // The X3's own cause, for a level the rider no longer sends: full quality
        // on, a Wi-Fi run wrote the 1:1 as the phone's EWA1, full quality off. That
        // file never has a board confirmation to mark (Wi-Fi credits WIFI:<host>),
        // so the good FIT sharing its bin was resent in every Bluetooth session
        // (T-2124 review round 2, measured [1, 1, 1]).
        val filter = filterFor("0c00000000000001")
        val resends = (1..3).map {
            val q = sharedBinQueue(mapOf("0c00000000000001" to ble("0c00000000000001", 1L)),
                wifiWritten = setOf("8c00000000000002"))
            q.forgetUnsealed(filter)
            q.pending().size
        }
        assertEquals(listOf(0, 0, 0), resends)
    }

    @Test
    fun a_wifi_written_file_sealed_since_over_bluetooth_explains_nothing() {
        // The Wi-Fi record is old news once this board confirmed the file over
        // Bluetooth: the bin then points at something else, and the FIT goes.
        val q = sharedBinQueue(mapOf(
            "0c00000000000001" to ble("0c00000000000001", 1L),
            "8c00000000000002" to ble("8c00000000000002", 5L)),
            wifiWritten = setOf("8c00000000000002"))
        q.forgetUnsealed(filterFor("0c00000000000001"))
        assertEquals(listOf("0c00000000000001"), q.pending().map { it.key })
    }

    @Test
    fun the_store_hands_a_board_queue_what_wifi_wrote_and_a_wifi_queue_nothing() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val q = confirmAll(store, boardA, "ble", 1_000L)
        val victim = assets(q).first()
        confirmAll(store, wifi, "wifi", 2_000L, only = { it.key == victim.key })
        assertEquals(setOf(victim.key), SyncFixtures.queue(store, board = boardA).wifiWritten)
        assertTrue(SyncFixtures.queue(store, board = wifi).wifiWritten.isEmpty())
    }

    @Test
    fun a_wifi_write_inside_a_bluetooth_run_counts_as_wifi_written() {
        // A Bluetooth run switched to Wi-Fi confirms into the board's own queue
        // with transport "wifi"; ledgerOf hides it, and the record must still say
        // what Wi-Fi wrote (T-2124 review round 3).
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val q = SyncFixtures.queue(store, full = true, board = boardA)
        q.queueAll()
        val victim = assets(q).first()
        for (a in q.plan) q.confirm(a, if (a.key == victim.key) "wifi" else "ble", 1_000L)
        store.saveSyncState(q)
        assertEquals(setOf(victim.key), store.loadState().wifiWritten())
    }

    @Test
    fun a_wanted_wifi_written_file_explains_nothing() {
        // The phone sends a wanted file again, so it is no reason to spare its
        // neighbours: the FIT here is the wanted one Wi-Fi wrote.
        val q = sharedBinQueue(mapOf("8c00000000000002" to ble("8c00000000000002", 1L)),
            wifiWritten = setOf("0c00000000000001"))
        q.requestFullQuality("item1")
        assertEquals(1, q.forgetUnsealed(filterFor("0c00000000000001")))
        assertTrue(q.pending().any { it.key == "8c00000000000002" })
    }

    @Test
    fun a_marked_bin_without_a_wanted_neighbour_confirmed_still_drops_nothing_twice() {
        // A report with no mark yet drops; a later one with the mark in place does
        // not touch a fresh Bluetooth confirmation, and a malformed one changes nothing.
        val q = sharedBinQueue(mapOf("8c00000000000002" to ble("8c00000000000002", 1L)))
        assertEquals(1, q.forgetUnsealed(filterFor("0c00000000000001")))
        assertEquals(0, q.forgetUnsealed("zz"))
    }

    /** Answers the root with [tail] once, everything else like [SyncFixtures.FakeTransport]. */
    private class TailTransport(val tail: String) : WalletTransport {
        override val name = "ble"
        override val label = "BLE"
        override val bytesPerSecond = 100_000
        override val resumesAcrossSessions = false
        val sent = ArrayList<String>()
        private var told = false
        override fun isReady() = true
        override fun cancel() {}
        override fun send(job: SendJob, cb: SendCallback) {
            sent.add(job.relPath)
            val root = job.relPath.endsWith("index.json")
            val t = if (root && !told) { told = true; " unsealed $tail" } else ""
            cb.onConfirmed("OK ${job.bytes.size} 0$t")
        }
    }

    @Test
    fun a_root_verdict_naming_a_bin_resends_its_assets_in_the_same_run() {
        // The board's whole repair, in one Bluetooth session: the root first, the
        // device's answer, then the assets it named. Before this the run sent the
        // root and finished with "everything confirmed".
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val confirmed = confirmAll(store, boardA, "ble", 1_000L)
        val victim = assets(confirmed).first()

        val q = SyncFixtures.queue(store, full = true, board = boardA)
        val t = TailTransport(filterFor(victim.key))
        val e = WalletSyncEngine(SyncFixtures.bytesOf(store), object : WalletSyncEngine.Listener {},
            persist = { store.saveSyncState(it) }, clock = { 2_000L })
        e.setQueue(q)
        e.useTransport(t)
        e.start()

        val rootPath = q.plan.first { it.isRoot }.relPath
        assertEquals(rootPath, t.sent.first())
        assertTrue("the named asset went again", victim.relPath in t.sent)
        assertTrue(q.isConfirmed(victim))
        assertTrue(q.pending().isEmpty())
        // And on disk: the next session starts from a ledger that is true.
        assertTrue(store.loadState().ledgerOf(boardA).confirmed[victim.key]!!.atMs == 2_000L)
    }
}
