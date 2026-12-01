package org.explorink.gpsbridge.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What is held back from a transfer, and what that does to the states.
 *
 * A grey A4 photograph is 2.8 MB and took the maintainer half an hour over Bluetooth
 * (2026-08-19). Two of those megabytes were avoidable:
 *
 *  - the 2bpp grey form is **never planned**, because the device draws grey from the
 *    baked plane set and reads that form only for a host preview. 1.6 MB of the 2.8 MB.
 *  - the 1:1 level is **deferred**: planned and counted, but not sent until the rider
 *    asks. 713 kB more.
 *
 * The difference between the two matters and is the point of this file. Not planning
 * something says "the device does not need it". Deferring says "not yet" and must never
 * let an item claim it is fully synced.
 */
class WalletSyncDeferralTest {

    private fun greyItem(): Pair<WalletStore, WalletItem> {
        val store = SyncFixtures.store()
        val item = SyncFixtures.addItem(store, "Photo", grey = true)
        return Pair(store, item)
    }

    @Test
    fun the_one_to_one_level_is_not_sent_until_it_is_asked_for() {
        val (store, item) = greyItem()
        val q = SyncFixtures.queue(store)
        q.queue(item.id)

        val pending = q.pending()
        assertTrue("pending must hold something", pending.isNotEmpty())
        assertTrue("no 1:1 asset may be pending by default",
            pending.none { it.cls == SyncClass.ONE_TO_ONE })
        assertTrue("the plan still contains the 1:1 level",
            q.plan.any { it.cls == SyncClass.ONE_TO_ONE })

        q.requestFullQuality(item.id)
        assertTrue("asking for it makes it pending",
            q.pending().any { it.cls == SyncClass.ONE_TO_ONE })
    }

    @Test
    fun an_item_whose_one_to_one_never_went_is_usable_and_never_fully_synced() {
        val (store, item) = greyItem()
        val q = SyncFixtures.queue(store)
        q.queue(item.id)
        // Send everything the queue offers, which is every level except 1:1.
        while (true) {
            val a = q.takeNext() ?: break
            q.confirm(a, "test", 1L)
            q.release()
        }
        val st = q.statusOf(item.id)
        assertTrue("it has to be readable on the device", st.usable)
        assertEquals(SyncState.USABLE_ON_DEVICE, st.state)
        assertFalse("and it must not claim to be complete", st.state.isFullySynced)
        assertTrue("the count says what is missing: ${st.confirmedAssets}/${st.assets}",
            st.confirmedAssets < st.assets)
    }

    @Test
    fun asking_for_full_quality_and_finishing_it_reaches_fully_synced() {
        val (store, item) = greyItem()
        val q = SyncFixtures.queue(store)
        q.queue(item.id)
        q.requestFullQuality(item.id)
        while (true) {
            val a = q.takeNext() ?: break
            q.confirm(a, "test", 1L)
            q.release()
        }
        assertEquals(SyncState.FULLY_SYNCED, q.statusOf(item.id).state)
    }

    @Test
    fun the_deferred_bytes_are_reported_so_a_button_can_say_the_price() {
        val (store, item) = greyItem()
        val q = SyncFixtures.queue(store)
        q.queue(item.id)
        val deferred = q.deferredBytes(item.id)
        // Deferred means the 1:1 level and, on a grey document, the zoom grey
        // (SyncClass.GREY_ZOOM, T-196): both wait for "Send full quality".
        val oneToOne = q.plan.filter { it.itemId == item.id && it.cls.deferred }
            .sumOf { it.bytes.toLong() }
        assertEquals(oneToOne, deferred)
        assertTrue("a grey document defers real bytes: $deferred", deferred > 0L)

        // And what is already confirmed is not offered again.
        val first = q.plan.first { it.itemId == item.id && it.cls == SyncClass.ONE_TO_ONE }
        q.confirm(first, "test", 1L)
        assertEquals(oneToOne - first.bytes, q.deferredBytes(item.id))
    }

    @Test
    fun the_deferred_level_is_the_biggest_thing_in_the_plan() {
        // The arithmetic that produced the change, as a check rather than as prose.
        // Stated per class rather than as a fraction, because the fraction depends on
        // the paper: this fixture is A5, so its 1:1 grid is 3x3 and the queue offers
        // 535 kB of 972 kB, while a real A4 photograph is a 4x4 grid and the split is
        // far harder. What holds on any paper is which class is the bulk.
        val (store, item) = greyItem()
        val q = SyncFixtures.queue(store)
        q.queue(item.id)

        val byClass = q.plan.groupBy { it.cls }
            .mapValues { e -> e.value.sumOf { it.bytes.toLong() } }
        // On a grey document the 2bpp zoom grey (twice its 1bpp page per level) is now
        // the single biggest class, and it is deferred with 1:1 (T-196): the bulk is
        // still what waits for "Send full quality".
        assertTrue("the deferred classes are the bulk of a document: $byClass",
            byClass.maxByOrNull { it.value }!!.key.deferred)

        val offered = q.pending().sumOf { it.bytes.toLong() }
        val whole = q.plan.sumOf { it.bytes.toLong() }
        assertTrue("offered $offered of $whole", offered < whole)
        assertEquals("what is held back is exactly the deferred classes",
            whole - offered, q.deferredBytes(item.id))
    }

    @Test
    fun the_choice_survives_a_restart_because_it_is_persisted() {
        val (store, item) = greyItem()
        val q = SyncFixtures.queue(store)
        q.queue(item.id)
        q.requestFullQuality(item.id)
        store.saveSyncState(q)

        val again = SyncFixtures.queue(store)
        assertTrue("the request has to come back with the state",
            again.pending().any { it.cls == SyncClass.ONE_TO_ONE })
        assertTrue(item.id in store.loadState().fullQuality)

        store.setFullQuality(item.id, false)
        assertFalse(item.id in store.loadState().fullQuality)
    }

    @Test
    fun a_document_that_is_not_grey_defers_its_own_one_to_one_too() {
        // Nothing here is about grey: the 1:1 level is the bulk of a 1bpp document as
        // well (572 kB of 806 kB on an A4 page).
        val store = SyncFixtures.store()
        val item = SyncFixtures.addItem(store, "Scan")
        val q = SyncFixtures.queue(store)
        q.queue(item.id)
        assertTrue(q.pending().none { it.cls == SyncClass.ONE_TO_ONE })
        assertTrue(q.deferredBytes(item.id) > 0L)
    }

    @Test
    fun held_on_phone_names_a_sent_item_whose_full_resolution_never_went() {
        val (store, item) = greyItem()
        val q = SyncFixtures.queue(store)
        assertTrue("nothing sent, nothing held", q.heldOnPhone().isEmpty())
        q.queue(item.id)
        while (true) {
            val a = q.takeNext() ?: break
            q.confirm(a, "test", 1L)
            q.release()
        }
        val held = q.heldOnPhone()
        assertEquals(setOf(item.id), held.keys)
        assertEquals(q.deferredBytes(item.id), held[item.id])
        assertTrue("held bytes are real bytes", held.getValue(item.id) > 0L)

        // Asked for: no longer held, it is pending. Sent: gone from both.
        q.requestFullQuality(item.id)
        assertTrue(q.heldOnPhone().isEmpty())
        while (true) {
            val a = q.takeNext() ?: break
            q.confirm(a, "test", 1L)
            q.release()
        }
        assertTrue(q.heldOnPhone().isEmpty())
        assertEquals(0L, q.deferredBytes(item.id))
    }

    @Test
    fun zoom_grey_is_planned_deferred_and_sent_with_full_quality() {
        // With tiles, on A4: a 4x4 1:1 grid, so "after every 1:1 tile" is checked
        // against tiles ranked up to about 6,000 and not only against the page image.
        val store = SyncFixtures.store()
        val item = SyncFixtures.addItem(store, "Photo", grey = true, paper = "a4", tiles = true)
        val levels = store.load().items.first { it.id == item.id }.pages.first().levels
        val detailGrey = levels.getValue("detail").greyPageImage!!.assetId
        val fullGrey = levels.getValue("one_to_one").greyPageImage!!.assetId
        val q = SyncFixtures.queue(store)
        val byKey = q.plan.filter { it.itemId == item.id }.associateBy { it.key }
        // DETAIL's 2bpp rides in GREY_ZOOM, ahead of every 1:1 asset; 1:1's rides in
        // ONE_TO_ONE after that level's tiles and page image -- the device skips a
        // level with no 1bpp page image, so its grey alone could not be shown.
        assertEquals(SyncClass.GREY_ZOOM, byKey.getValue(detailGrey).cls)
        assertEquals(SyncClass.ONE_TO_ONE, byKey.getValue(fullGrey).cls)
        val order = q.plan.map { it.key }
        val oneToOne = levels.getValue("one_to_one")
        val fullOneBpp = oneToOne.assets.map { it.assetId } + listOfNotNull(oneToOne.pageImage?.assetId)
        assertEquals(16, oneToOne.assets.size)
        assertTrue("DETAIL grey before any 1:1 asset",
            fullOneBpp.all { order.indexOf(detailGrey) < order.indexOf(it) })
        assertTrue("1:1 grey after every 1:1 tile and its page image",
            fullOneBpp.all { order.indexOf(fullGrey) > order.indexOf(it) })

        q.queue(item.id)
        assertTrue("zoom grey is not pending by default",
            q.pending().none { it.key == detailGrey || it.key == fullGrey })
        // Counted independently of SyncClass.deferred: the 1:1 level's assets plus
        // both 2bpp pages, and nothing else.
        val expectedHeld = (fullOneBpp + detailGrey + fullGrey).sumOf { byKey.getValue(it).bytes.toLong() }
        assertEquals(expectedHeld, q.heldOnPhone().getValue(item.id))
        q.requestFullQuality(item.id)
        val pendingKeys = q.pending().map { it.key }
        assertTrue(detailGrey in pendingKeys && fullGrey in pendingKeys)
    }

    @Test
    fun a_grey_document_shown_in_black_and_white_plans_no_grey_at_all() {
        // The device draws no grey for it, so the 2bpp pages would be "full quality"
        // nothing opens (review, 2026-12-01).
        val (store, item) = greyItem()
        val levels = store.load().items.first { it.id == item.id }.pages.first().levels
        val greyIds = listOf("detail", "one_to_one").mapNotNull { levels.getValue(it).greyPageImage?.assetId } +
            listOfNotNull(levels.getValue("fit").greyPlanes?.assetId)
        assertEquals(3, greyIds.size)
        store.setGrey(item.id, false)
        assertFalse(store.load().items.first { it.id == item.id }.grey)
        val planned = SyncFixtures.queue(store).plan.map { it.key }.toSet()
        assertTrue(greyIds.none { it in planned })
    }

    @Test
    fun grey_planes_are_planned_only_at_fit() {
        // The one-screen plane set is drawn only where it is the same picture as the
        // page image; at DETAIL and 1:1 nothing opens it (T-196).
        val (store, item) = greyItem()
        val wallet = store.load()
        val levels = wallet.items.first { it.id == item.id }.pages.first().levels
        val planeIds = levels.mapValues { it.value.greyPlanes?.assetId }
        val planned = SyncFixtures.queue(store).plan.map { it.key }.toSet()
        // The fixture builds planes at every level, so the two refusals below are
        // real checks rather than a null passing them.
        assertTrue(planeIds.values.all { it != null })
        assertTrue(planeIds["fit"] in planned)
        assertTrue(planeIds["detail"] !in planned)
        assertTrue(planeIds["one_to_one"] !in planned)
    }

    @Test
    fun a_document_without_grey_plans_no_zoom_grey() {
        val store = SyncFixtures.store()
        val item = SyncFixtures.addItem(store, "Ticket")
        val q = SyncFixtures.queue(store)
        assertTrue(q.plan.none { it.itemId == item.id && it.cls == SyncClass.GREY_ZOOM })
    }
}
