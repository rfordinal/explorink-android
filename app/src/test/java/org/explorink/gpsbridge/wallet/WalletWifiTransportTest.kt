package org.explorink.gpsbridge.wallet

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * The Wi-Fi transport against a localhost double ([WifiDeviceDouble]) that
 * reproduces the device's real endpoint behaviour, quirks and all.
 *
 * The two things being tested are the two that would silently ruin a card:
 *
 *  - **stage, verify, swap, in that order.** A host script that deleted first and
 *    uploaded second wiped a card's manifest and wrote nothing back -- brief
 *    section 31's failure exactly. The order is asserted from the double's own
 *    request log, not from reading the code.
 *  - **a 200 from `/upload` is not a confirmation.** `GET /api/hash` is, and when
 *    the two disagree nothing is confirmed and the live file is left alone.
 */
class WalletWifiTransportTest {

    private lateinit var device: WifiDeviceDouble
    private lateinit var transport: WalletWifiTransport

    @Before
    fun setUp() {
        device = WifiDeviceDouble().start()
        transport = WalletWifiTransport(device.host, device.port)
        File(device.cardRoot, "explorink").mkdirs()
    }

    @After
    fun tearDown() {
        device.stop()
    }

    private class Result {
        var confirmed: String? = null
        var failed: String? = null
        var retryable = true
        var progress = 0
    }

    private fun send(relPath: String, bytes: ByteArray): Result {
        val r = Result()
        transport.send(SendJob(relPath, bytes, WalletFormat.sha256Hex(bytes)),
            object : SendCallback {
                override fun onProgress(sentBytes: Int) {
                    r.progress = sentBytes
                }

                override fun onConfirmed(detail: String) {
                    r.confirmed = detail
                }

                override fun onFailed(reason: String, retryable: Boolean) {
                    r.failed = reason
                    r.retryable = retryable
                }
            })
        return r
    }

    private fun card(rel: String): File = File(device.cardRoot, "explorink/$rel")

    @Test
    fun the_device_answers_a_probe() {
        assertTrue(transport.probe())
        assertTrue(transport.lastProbeDetail.startsWith("HTTP 200"))
    }

    @Test
    fun a_fresh_asset_is_uploaded_hashed_and_renamed_into_place() {
        val bytes = ByteArray(4096) { (it % 251).toByte() }
        val r = send("wallet/ab/abcdef0123456789.dat", bytes)

        assertNull(r.failed)
        assertTrue(r.confirmed!!.startsWith("api/hash 4096 B sha256 "))
        assertEquals(4096, r.progress)
        assertArrayEquals_(bytes, card("wallet/ab/abcdef0123456789.dat").readBytes())
        // No temp left over.
        assertFalse(card("wallet/ab/abcdef0123456789.dat.part").exists())
    }

    @Test
    fun the_shard_is_created_because_upload_will_not_do_it() {
        assertFalse(card("wallet/cd").exists())
        val r = send("wallet/cd/1122334455667788.dat", ByteArray(64) { 7 })
        assertNull(r.failed)
        assertTrue(card("wallet/cd").isDirectory)
        // Both components, parent first: `wallet` then `cd`.
        val mkdirs = device.requests.filter { it.startsWith("POST /mkdir") }
        assertEquals(2, mkdirs.size)
    }

    @Test
    fun a_second_asset_in_the_same_shard_does_not_mkdir_again() {
        send("wallet/ef/aaaaaaaaaaaaaaaa.dat", ByteArray(32) { 1 })
        val before = device.requests.count { it.startsWith("POST /mkdir") }
        send("wallet/ef/bbbbbbbbbbbbbbbb.dat", ByteArray(32) { 2 })
        assertEquals(before, device.requests.count { it.startsWith("POST /mkdir") })
    }

    @Test
    fun the_order_is_upload_hash_delete_rename_and_never_delete_first() {
        val path = "wallet/ab/1111111111111111.dat"
        card("wallet/ab").mkdirs()
        card(path).writeBytes(ByteArray(100) { 9 })      // a good old version on the card
        device.requests.clear()

        val r = send(path, ByteArray(200) { 3 })
        assertNull(r.failed)

        // "POST /upload?path=... HTTP/1.1" -> "/upload"; a delete carries its target.
        val ops = device.requests.map {
            val parts = it.split(' ')
            if (parts[1] == "/delete") "/delete ${parts.getOrNull(2)}" else parts[1].substringBefore('?')
        }
        val abs = "/explorink/$path"
        val uploadAt = ops.indexOfFirst { it == "/upload" }
        val hashAt = ops.indexOfFirst { it == "/api/hash" }
        val renameAt = ops.indexOfLast { it == "/rename" }
        val liveDeleteAt = ops.indexOfFirst { it == "/delete $abs" }

        assertTrue("upload before hash", uploadAt < hashAt)
        // THE rule: the live file is deleted only after its replacement has been
        // verified on the card, and only because /rename refused to overwrite it.
        assertTrue("the live file is deleted at all", liveDeleteAt > 0)
        assertTrue("hash before the live delete", hashAt < liveDeleteAt)
        assertTrue("live delete before the final rename", liveDeleteAt < renameAt)
        // And nothing touched the live file before it was verified. A host script that
        // deleted first and uploaded second wiped a card's manifest and wrote nothing
        // back -- brief section 31.
        assertTrue("no delete of the live path before the hash",
            ops.take(hashAt).none { it == "/delete $abs" })
        assertArrayEquals_(ByteArray(200) { 3 }, card(path).readBytes())
    }

    @Test
    fun a_fresh_card_costs_no_wasted_delete_at_all() {
        // Deleting the temp and the live file unconditionally cost one wasted round
        // trip each per asset -- 160 of them on an 80-asset wallet, every one a 400.
        // Optimistic first, repair on the specific error.
        val r = send("wallet/ab/7777777777777777.dat", ByteArray(128) { 4 })
        assertNull(r.failed)
        assertEquals(0, device.requests.count { it.startsWith("POST /delete") })
        assertEquals(1, device.requests.count { it.startsWith("POST /upload") })
        assertEquals(1, device.requests.count { it.startsWith("POST /rename") })
    }

    @Test
    fun a_hash_mismatch_confirms_nothing_and_leaves_the_old_file_alone() {
        val path = "wallet/ab/2222222222222222.dat"
        card("wallet/ab").mkdirs()
        val old = ByteArray(100) { 9 }
        card(path).writeBytes(old)

        // The upload succeeds with a 200 and the card holds something else. This is
        // the case a "200 means written" transport would have called success.
        device.corruptNextUpload = true
        val r = send(path, ByteArray(200) { 3 })

        assertNull(r.confirmed)
        assertTrue(r.failed!!.startsWith("hash mismatch"))
        assertTrue(r.retryable)
        // The live file is untouched, which is the whole point of staging.
        assertArrayEquals_(old, card(path).readBytes())
        // And the bad temp is gone, so the retry is not blocked by it.
        assertFalse(card("$path.part").exists())
    }

    @Test
    fun a_leftover_temp_from_a_killed_run_does_not_block_the_retry() {
        val path = "wallet/ab/3333333333333333.dat"
        card("wallet/ab").mkdirs()
        card("$path.part").writeBytes(ByteArray(11) { 1 })
        // `/upload` refuses to overwrite, so without deleting the temp first this
        // would fail for ever.
        val r = send(path, ByteArray(64) { 5 })
        assertNull(r.failed)
        assertArrayEquals_(ByteArray(64) { 5 }, card(path).readBytes())
    }

    @Test
    fun a_failed_upload_is_retryable_and_confirms_nothing() {
        device.failUploads = 1
        val r = send("wallet/ab/4444444444444444.dat", ByteArray(64) { 5 })
        assertNull(r.confirmed)
        assertTrue(r.failed!!.startsWith("upload 400"))
        assertTrue(r.retryable)
    }

    @Test
    fun a_firmware_with_no_hash_endpoint_can_never_confirm() {
        // An older device: the upload lands and there is no way to check it. The
        // transport must refuse to confirm rather than trust the 200 -- otherwise
        // "on device" would mean "we posted it".
        device.hashEndpointMissing = true
        val path = "wallet/ab/5555555555555555.dat"
        val r = send(path, ByteArray(64) { 5 })
        assertNull(r.confirmed)
        assertTrue(r.failed!!.startsWith("no hash for"))
        // The bytes are on the card under the TEMP name, and the live name is
        // untouched, so nothing is half-swapped.
        assertTrue(card("$path.part").isFile)
        assertFalse(card(path).exists())
    }

    @Test
    fun a_dead_host_fails_without_being_retried_forever() {
        device.stop()
        val r = send("wallet/ab/6666666666666666.dat", ByteArray(64) { 5 })
        assertNull(r.confirmed)
        // -1 from the request layer means "not answering", and that is not retryable:
        // marching through the queue against a dead hotspot would fail every asset
        // and bury the reason.
        assertFalse(r.retryable)
    }

    /**
     * Every asset goes over and matches byte for byte; the manifest v3 files never
     * do. `/upload` writes what it is given, and they are plaintext titles only the
     * sealed BLE channel may carry (T-2124). So the documents are on the card and
     * not listed, and the states say exactly that -- without an ERROR: the list was
     * never offered to this wire, so nothing failed (T-2124 app review, 2).
     */
    @Test
    fun a_whole_wallets_assets_go_over_and_the_list_never_does() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport", codes = listOf(
            WalletPipeline.CodeRequest(Symbology.QR, "TEST12345")))
        val q = SyncFixtures.queue(store, full = true)
        q.queueAll()
        val rec = ArrayList<String>()
        val refused = ArrayList<String>()
        var finished = ""
        val engine = WalletSyncEngine(SyncFixtures.bytesOf(store),
            object : WalletSyncEngine.Listener {
                override fun onAssetConfirmed(a: SyncAsset, transport: String, detail: String) {
                    rec.add(a.key)
                }

                override fun onAssetFailed(a: SyncAsset, reason: String) {
                    refused.add(a.key)
                }

                override fun onSyncFinished(confirmed: Int, failed: Int, remaining: Int, reason: String) {
                    finished = reason
                }
            }, persist = { store.saveSyncState(it) })
        engine.setQueue(q)
        engine.useTransport(transport)
        engine.start()

        val assets = q.plan.filter { !it.isManifest }
        assertEquals(assets.map { it.key }, rec)
        assertTrue(q.pending().all { it.isManifest })
        // The card's bytes, compared against the phone's own tree. This is the check
        // `/api/hash` performs on the device, done again from the outside.
        for (a in assets) {
            val onCard = card(a.relPath)
            assertTrue("${a.relPath} is on the card", onCard.isFile)
            assertEquals(a.sha256, WalletFormat.sha256Hex(onCard.readBytes()))
        }
        for (m in q.plan.filter { it.isManifest }) assertFalse(card(m.relPath).exists())
        assertTrue(refused.isEmpty())
        assertTrue(q.pending().isEmpty())
        assertEquals("everything confirmed", finished)
        // Not one request for a list file reached the device.
        assertTrue(device.requests.none { it.contains(".json") })
        // Nothing was left staged.
        assertTrue(card("wallet").walk().none { it.name.endsWith(".part") })
        val st = q.statusOf(store.load().items[0].id)
        assertNotEquals(SyncState.FULLY_SYNCED, st.state)
        assertNotEquals(SyncState.ERROR, st.state)
        assertFalse(st.usable)
        // Not failed, so nothing reads ERROR after a reload either.
        assertTrue(store.loadState().ledgerOf(SyncFixtures.BOARD).errors.isEmpty())
    }

    /** A Wi-Fi plan holds no manifest file to send (T-2124 app review, 2). */
    @Test
    fun a_wifi_queue_has_no_manifest_file_pending() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val q = SyncFixtures.queue(store, full = true)
        q.queueAll()
        val engine = WalletSyncEngine(SyncFixtures.bytesOf(store), object : WalletSyncEngine.Listener {})
        engine.setQueue(q)
        engine.useTransport(transport)
        assertTrue(q.assetsOnly)
        assertTrue(q.pending().isNotEmpty())
        assertTrue(q.pending().none { it.isManifest })
        assertNull(generateSequence { q.takeNext()?.also { q.confirm(it, "wifi", 0) } }
            .firstOrNull { it.isManifest })
    }

    /**
     * Confirmations from a Wi-Fi run go to the bound board's ledger, so the next
     * Bluetooth sync sends only the list, and the root the BLE path confirmed
     * earlier is not forgotten (T-2124 app review, 2).
     */
    @Test
    fun a_wifi_run_credits_the_host_and_no_board() {
        // The phone may sit on board B's network while bound to board A; crediting
        // A left A listing documents whose pages it never received.
        val store = SyncFixtures.store()
        val item = SyncFixtures.addItem(store, "Passport")
        val board = WalletSyncQueue.wifiBoard("192.168.4.1")
        assertEquals("WIFI:192.168.4.1", board)
        val q = store.syncQueue(board)
        q.requestFullQuality(item.id)
        val engine = WalletSyncEngine(SyncFixtures.bytesOf(store),
            object : WalletSyncEngine.Listener {}, persist = { store.saveSyncState(it) })
        engine.setQueue(q)
        engine.useTransport(transport)
        engine.start()

        assertTrue(store.loadState().boards.containsKey("WIFI:192.168.4.1"))
        // A Wi-Fi ledger never becomes "the board last synced".
        assertTrue(store.loadState().lastBoard?.startsWith("WIFI:") != true)
        val ble = SyncFixtures.queue(store, full = true, board = SyncFixtures.BOARD)
        ble.queueAll()
        assertTrue(ble.pending().any { !it.isManifest })

        // Bluetooth on the same screen next: the Wi-Fi transport is still
        // installed in the stopped engine, and must not turn the Bluetooth plan
        // into "assets only" (round 2, 1) -- that plan then read "nothing pending".
        assertFalse(engine.running)
        val next = store.syncQueue(SyncFixtures.BOARD)
        next.resendRoot()
        next.assetsOnly = false
        engine.setQueue(next)
        assertFalse(engine.queue.assetsOnly)
        assertTrue(engine.queue.pending().any { it.isRoot })
    }

    /**
     * The ledger a Wi-Fi run is credited to, as WalletSyncActivity.startWifi builds
     * it. A Wi-Fi confirmation filed under a board is not read back
     * (WalletLocalState.overwrittenByWifi), so a test that means "the second Wi-Fi
     * run" has to use the key the app uses.
     */
    private val wifiLedger = WalletSyncQueue.wifiBoard("127.0.0.1")

    @Test
    fun a_second_sync_of_an_unchanged_wallet_sends_nothing_at_all() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val q = SyncFixtures.queue(store, full = true, board = wifiLedger)
        q.queueAll()
        val engine = WalletSyncEngine(SyncFixtures.bytesOf(store),
            object : WalletSyncEngine.Listener {}, persist = { store.saveSyncState(it) })
        engine.setQueue(q)
        engine.useTransport(transport)
        engine.start()
        assertTrue(q.pending().all { it.isManifest })

        device.requests.clear()
        val again = SyncFixtures.queue(store, full = true, board = wifiLedger)
        assertTrue(again.pending().all { it.isManifest })
        val engine2 = WalletSyncEngine(SyncFixtures.bytesOf(store),
            object : WalletSyncEngine.Listener {})
        engine2.setQueue(again)
        engine2.useTransport(transport)
        engine2.start()
        // Not one request: every asset is confirmed, and the list is refused before
        // the wire. The card would have refused an overwrite anyway, which is exactly
        // the failure a delta-less sync would hit on the second run.
        assertTrue(device.requests.isEmpty())
    }

    @Test
    fun a_title_never_reaches_the_card_over_wifi() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val q = SyncFixtures.queue(store, full = true, board = wifiLedger)
        q.queueAll()
        val e = WalletSyncEngine(SyncFixtures.bytesOf(store),
            object : WalletSyncEngine.Listener {}, persist = { store.saveSyncState(it) })
        e.setQueue(q)
        e.useTransport(transport)
        e.start()

        val wallet = store.load()
        store.addItem(wallet.items[0].copy(title = "Passport (renewed)"))
        device.requests.clear()

        val delta = SyncFixtures.queue(store, full = true, board = wifiLedger)
        val e2 = WalletSyncEngine(SyncFixtures.bytesOf(store),
            object : WalletSyncEngine.Listener {}, persist = { store.saveSyncState(it) })
        e2.setQueue(delta)
        e2.useTransport(transport)
        e2.start()

        // A rename touches no image, and the list it does touch cannot go this way.
        assertEquals(0, device.requests.count { it.startsWith("POST /upload") })
        assertTrue(card("wallet").walk().filter { it.isFile }
            .none { String(it.readBytes(), Charsets.ISO_8859_1).contains("Passport") })
    }

    private fun assertArrayEquals_(a: ByteArray, b: ByteArray) {
        assertEquals(a.size, b.size)
        for (i in a.indices) if (a[i] != b[i]) throw AssertionError("byte $i differs")
    }
    // --- the card's manifest kind ------------------------------------------

    private fun cardWallet(): File =
        File(device.cardRoot, "explorink/wallet").also { it.mkdirs() }

    @Test
    fun an_empty_card_reports_no_wallet() {
        cardWallet()
        assertEquals(ManifestKind.NONE, transport.probeCardManifest())
    }

    @Test
    fun the_probe_names_which_manifest_the_card_holds() {
        val dir = cardWallet()
        File(dir, WalletFormat.MANIFEST_CLEAR_NAME).writeText("{}")
        assertEquals(ManifestKind.CLEARTEXT, transport.probeCardManifest())

        File(dir, WalletFormat.MANIFEST_ENC_NAME).writeBytes(ByteArray(64))
        assertEquals(ManifestKind.BOTH, transport.probeCardManifest())

        File(dir, WalletFormat.MANIFEST_CLEAR_NAME).delete()
        assertEquals(ManifestKind.ENCRYPTED, transport.probeCardManifest())
    }

    /**
     * The 2026-08-19 failure, end to end through the real transport: a cleartext phone
     * against a card holding `manifest.enc`. Before the probe existed this ran to a
     * clean finish and the rider saw the old wallet (`docs/wallet-plan.md` 7l).
     */
    @Test
    fun a_cleartext_phone_against_an_encrypted_card_is_a_reported_conflict() {
        File(cardWallet(), WalletFormat.MANIFEST_ENC_NAME).writeBytes(ByteArray(64))
        val card = transport.probeCardManifest()
        val conflict = WalletManifestConflict.of(ManifestKind.CLEARTEXT, card)
        assertTrue(conflict != null && conflict.invisible)
    }

    /**
     * A host that does not answer must come back `UNKNOWN`, never `NONE`. "No manifest"
     * and "I could not ask" look identical through a missing hash, and reporting the
     * second as the first is a false all-clear.
     */
    @Test
    fun a_dead_host_reports_unknown_rather_than_an_empty_card() {
        val dead = WalletWifiTransport("127.0.0.1", 1)
        assertEquals(ManifestKind.UNKNOWN, dead.probeCardManifest())
    }

}
