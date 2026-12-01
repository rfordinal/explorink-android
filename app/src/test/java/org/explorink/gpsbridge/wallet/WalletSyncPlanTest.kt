package org.explorink.gpsbridge.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The plan: priority by user value, not FIFO (brief sections 26 and 39), and one
 * [SyncAsset] per file on disk with the hash of the **whole file**.
 */
class WalletSyncPlanTest {

    @Test
    fun the_manifest_comes_first_and_ones_and_ones_come_last() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val plan = WalletSyncPlan.build(store.load(), store.treeDir)

        assertTrue(plan.isNotEmpty())
        // The manifest v3 files lead, list pages and chunks first and the root last
        // of them: the device checks the root's files are on the card (T-2124).
        val manifest = plan.takeWhile { it.isManifest }
        assertTrue(manifest.size >= 3)
        assertEquals(SyncAsset.ROOT_KEY, manifest.last().key)
        assertTrue(manifest.dropLast(1).all { it.isListOrChunk })
        assertTrue(plan.drop(manifest.size).none { it.isManifest })
        assertEquals(SyncClass.ONE_TO_ONE, plan.last().cls)

        // The class order IS the order, for the whole plan.
        val ordinals = plan.map { it.cls.ordinal }
        assertEquals(ordinals.sorted(), ordinals)
    }

    @Test
    fun a_verified_code_outranks_detail_and_an_unverified_one_goes_last() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Boarding pass", codes = listOf(
            WalletPipeline.CodeRequest(Symbology.QR, "TEST12345")))
        val plan = WalletSyncPlan.build(store.load(), store.treeDir)
        val codeAt = plan.indexOfFirst { it.cls == SyncClass.CODE }
        val fitAt = plan.indexOfFirst { it.cls == SyncClass.FIT }
        val detailAt = plan.indexOfFirst { it.cls == SyncClass.DETAIL }
        assertTrue("a code must exist", codeAt >= 0)
        assertTrue("fit before code", fitAt < codeAt)
        assertTrue("code before detail", codeAt < detailAt)

        // The class is decided by `verified`, and `verified` means the STORED bytes
        // decoded back. Flip it and the same asset drops to the very end.
        val wallet = store.load()
        val flipped = wallet.copy(items = wallet.items.map { item ->
            item.copy(pages = item.pages.map { p ->
                p.copy(codes = p.codes.map { it.copy(verified = false) })
            })
        })
        val plan2 = WalletSyncPlan.build(flipped, store.treeDir)
        assertEquals(SyncClass.UNVERIFIED_CODE, plan2.last().cls)
    }

    @Test
    fun the_page_image_outranks_the_tiles_of_its_own_level() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport", tiles = true)
        val plan = WalletSyncPlan.build(store.load(), store.treeDir)
        val wallet = store.load()
        val pi = wallet.items[0].pages[0].levels.getValue("one_to_one").pageImage!!
        val oneToOne = plan.filter { it.cls == SyncClass.ONE_TO_ONE }
        assertEquals(pi.assetId, oneToOne.first().key)
    }

    @Test
    fun tiles_go_out_from_the_focal_tile_not_left_to_right() {
        val store = SyncFixtures.store()
        // Tiles are opt-in now, and this test is about the order they go out in.
        SyncFixtures.addItem(store, "Passport", paper = "a4", tiles = true)
        val wallet = store.load()
        val level = wallet.items[0].pages[0].levels.getValue("one_to_one")
        assertEquals(4, level.cols)
        val plan = WalletSyncPlan.build(wallet, store.treeDir)
        val order = plan.filter { it.cls == SyncClass.ONE_TO_ONE && it.key != level.pageImage?.assetId }
            .map { a -> level.assets.first { it.assetId == a.key } }

        // Brief section 39: "FIT -> central/detail tile -> other tiles". The focal
        // tile of a 4x4 grid is (1,1), and it must be the first tile out -- not (0,0).
        assertEquals(Pair(level.defaultTileX, level.defaultTileY),
            Pair(order.first().col, order.first().row))
        val distances = order.map {
            Math.abs(it.col - level.defaultTileX) + Math.abs(it.row - level.defaultTileY)
        }
        assertEquals(distances.sorted(), distances)
        assertNotEquals(Pair(0, 0), Pair(order.first().col, order.first().row))
    }

    @Test
    fun every_class_becomes_usable_before_any_item_gets_its_bulk() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "One")
        SyncFixtures.addItem(store, "Two")
        val plan = WalletSyncPlan.build(store.load(), store.treeDir)
        val items = store.load().items.map { it.id }
        assertEquals(2, items.size)

        // Both items' FIT assets precede either item's 1:1 assets. The other order --
        // item first, class second -- would leave document two entirely absent while
        // document one spent two minutes on tiles nobody asked to read.
        val lastFit = plan.indexOfLast { it.cls == SyncClass.FIT }
        val firstBulk = plan.indexOfFirst { it.cls == SyncClass.ONE_TO_ONE }
        assertTrue(lastFit < firstBulk)
        assertEquals(items.toSet(),
            plan.filter { it.cls == SyncClass.FIT }.mapNotNull { it.itemId }.toSet())
    }

    @Test
    fun the_hash_is_of_the_whole_file_not_of_the_manifests_payload_hash() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport", tiles = true)
        val wallet = store.load()
        val plan = WalletSyncPlan.build(wallet, store.treeDir)
        val fit = wallet.items[0].pages[0].levels.getValue("fit").assets[0]
        val planned = plan.first { it.key == fit.assetId }

        val file = store.assetFile(fit.assetId, "dat").readBytes()
        assertEquals(file.size, planned.bytes)
        assertEquals(WalletFormat.sha256Hex(file), planned.sha256)
        // The manifest's own sha256 covers the PAYLOAD, which is 32 bytes shorter.
        // Both transports confirm the whole file, so the whole file is what the
        // ledger has to compare -- confusing the two would make every asset look
        // changed for ever.
        assertNotEquals(fit.sha256, planned.sha256)
        assertEquals(fit.rawLen + WalletFormat.ASSET_HEADER_LEN, planned.bytes)
    }

    @Test
    fun the_card_path_is_relative_to_the_card_root_and_shard_sharded() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val plan = WalletSyncPlan.build(store.load(), store.treeDir)
        val a = plan.first { !it.isManifest }
        assertEquals("wallet/${a.key.substring(0, 2)}/${a.key}.dat", a.relPath)
        assertEquals(null, a.inline)
        assertEquals("wallet/index.json", plan.first { it.isRoot }.relPath)
        for (m in plan.filter { it.isListOrChunk }) {
            assertEquals("wallet/${m.key}.json", m.relPath)
            // The name is the hash of the bytes: the device refuses anything else
            // (`ERR id mismatch`).
            assertEquals(m.key.substring(2), WalletV3.idOf(m.inline!!))
        }
        // The device's own path rules, so a doomed transfer is never begun.
        assertTrue(plan.all { org.explorink.gpsbridge.TransferFrames.isSafeRelPath("explorink/${it.relPath}") })
    }

    @Test
    fun only_dat_is_planned_never_the_rle_sidecar() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        val plan = WalletSyncPlan.build(store.load(), store.treeDir)
        assertTrue(plan.none { it.relPath.endsWith(".rle") })
        // The sidecars are on disk -- they are just not sent, because nothing on the
        // device knows the format and an encrypted tree ships none anyway.
        val a = plan.first { !it.isManifest }
        assertTrue(store.assetFile(a.key, "rle").isFile)
    }

    @Test
    fun a_missing_file_is_planned_as_zero_bytes_rather_than_skipped() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport", tiles = true)
        val wallet = store.load()
        val fit = wallet.items[0].pages[0].levels.getValue("fit").assets[0]
        assertTrue(store.assetFile(fit.assetId, "dat").delete())
        val plan = WalletSyncPlan.build(wallet, store.treeDir)
        val planned = plan.first { it.key == fit.assetId }
        // Still in the plan, so it is visibly pending and the engine reports "file
        // missing" instead of the wallet quietly looking complete.
        assertEquals(0, planned.bytes)
    }

    @Test
    fun a_grey_document_plans_the_planes_and_never_the_2bpp_copy() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Scan", grey = true)
        val wallet = store.load()
        val plan = WalletSyncPlan.build(wallet, store.treeDir)
        val fitLevel = wallet.items[0].pages[0].levels.getValue("fit")
        val planes = fitLevel.greyPlanes!!.assetId
        val greyPage = fitLevel.greyPageImage!!.assetId

        // The plane set is what makes a grey document readable, so it belongs to the
        // FIT phase.
        assertEquals(SyncClass.FIT, plan.first { it.key == planes }.cls)

        // FIT's 2bpp copy is **not planned**. At FIT the device draws grey from the
        // planes, which are the same picture; the 2bpp form is drawn only at DETAIL
        // and 1:1, where it is planned as deferred full quality (T-196,
        // WalletSyncDeferralTest).
        assertTrue("the FIT 2bpp grey copy must not be planned",
            plan.none { it.key == greyPage })
        // It is still on the phone: not planning it is a transfer decision, not a
        // deletion.
        assertTrue(store.assetFile(greyPage, "dat").isFile)
    }

    /**
     * The v3 files are made from the model, never read off the disk: the phone's
     * own manifest at rest is not what the device reads, and is not even needed
     * for the plan.
     */
    @Test
    fun the_manifest_files_come_from_the_model_not_the_disk() {
        val store = SyncFixtures.store()
        SyncFixtures.addItem(store, "Passport")
        // Hold the wallet in hand before removing its file, so the plan really is
        // asked about an item set whose manifest is gone rather than about an empty
        // wallet -- a store that has lost its manifest loads as empty and the
        // assertion would pass for the wrong reason.
        val wallet = store.load()
        assertTrue(File(store.treeDir, "manifest.json").delete())
        val plan = WalletSyncPlan.build(wallet, store.treeDir)
        val files = WalletV3.split(wallet)
        assertTrue(plan.first { it.isRoot }.inline!!.contentEquals(files.root))
        assertEquals(files.lists.size + files.chunks.size, plan.count { it.isListOrChunk })
        assertTrue(plan.filter { it.isManifest }.all { it.sha256 == WalletFormat.sha256Hex(it.inline!!) })
        assertTrue(plan.any { it.cls == SyncClass.FIT })
        // Nothing v3 was written to the phone's disk: they are plaintext titles.
        assertFalse(File(store.treeDir, "index.json").exists())
        assertFalse(File(store.treeDir, "l").exists())
        assertFalse(File(store.treeDir, "m").exists())
    }
}
