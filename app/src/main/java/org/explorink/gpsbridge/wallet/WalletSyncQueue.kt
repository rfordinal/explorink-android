package org.explorink.gpsbridge.wallet

/**
 * The one queue both transports drive (brief section 30).
 *
 * BLE, Wi-Fi and any later transport must **not** have three independent sync
 * systems: there is one ordered list of pending assets and one ledger of what the
 * device confirmed. A rider who starts on BLE, walks away, and comes back on
 * Wi-Fi continues at the next pending asset -- that is the whole point of the
 * abstraction, and it is a property of this class, not of either transport.
 *
 * Everything here is pure: no I/O, no Android, no threads. [WalletSyncEngine]
 * owns the loop and the transport; this owns the answer to "what next, and where
 * does each item stand". That split is what makes every state transition
 * testable on the laptop.
 */
class WalletSyncQueue(
    /** Everything the card should hold, already in priority order. */
    val plan: List<SyncAsset>,
    confirmed: Map<String, ConfirmedAsset> = emptyMap(),
    errors: Map<String, String> = emptyMap(),
    /** Item ids the rider asked to sync. Intent, not progress. */
    queued: Set<String> = emptySet(),
    /**
     * Item ids the rider asked for at **full resolution**.
     *
     * The 1:1 level is the bulk of a document (713 kB of a 2.8 MB grey A4 page) and it
     * is only read when the rider zooms all the way in, so it is **deferred** by
     * default: not sent, but still in the plan and still counted. That is the honest
     * shape -- an item whose 1:1 has not gone reads `usable on device -- 12/19 assets`
     * and can never claim `fully synced`, which is what a state is for.
     */
    fullQuality: Set<String> = emptySet(),
    /**
     * The board this ledger is about: its BLE address, uppercase, the key
     * `BoardPanels` uses -- or null when no board is known. A confirmation is a
     * fact about one card, so [confirmed] must be that board's own
     * ([WalletLocalState.ledgerOf]); the queue only carries the key back to the
     * store ([WalletStore.saveSyncState]).
     */
    val board: String? = null,
    /**
     * Asset keys some Wi-Fi run wrote to a card ([WalletLocalState.wifiWritten]):
     * the phone's own `EWA1`, which no device draws. Read only by
     * [forgetUnsealed], to tell which file explains a reported bin.
     */
    val wifiWritten: Set<String> = emptySet(),
) {

    private val ledger = LinkedHashMap(confirmed)
    private val failures = LinkedHashMap(errors)
    private val wanted = LinkedHashSet(queued)
    private val full = LinkedHashSet(fullQuality)

    /** Bytes of the asset currently going over, for progress only. */
    private val sent = HashMap<String, Int>()

    /** The asset a transport is working on right now, or null. */
    var inFlight: String? = null
        private set

    /**
     * Send the root again this session, whatever the ledger says. A session flag
     * and never a dropped ledger entry: the ledger is persisted after every
     * confirmation, so dropping the root there made a session that died before the
     * root landed leave every document reading ERROR or not usable on the phone
     * while the device still listed them (T-2124 app review, 4). Sending reads
     * this; [statusOf], [totals] and the store read the ledger.
     */
    private var rootDue = false

    /**
     * This run's transport cannot carry the wallet list ([WalletTransport.carriesList]
     * false: Wi-Fi). Manifest-class files are then not wanted at all -- not sent,
     * not failed, and not counted as left to do -- so the run moves the assets and
     * ends clean, and the list waits for Bluetooth (T-2124 app review, 2). Set by
     * the engine from the transport it is given.
     */
    var assetsOnly: Boolean = false

    val confirmed: Map<String, ConfirmedAsset> get() = ledger
    val errors: Map<String, String> get() = failures
    val queuedItems: Set<String> get() = wanted
    val fullQualityItems: Set<String> get() = full

    // --- what the rider asked for -----------------------------------------

    fun queue(itemId: String) {
        wanted.add(itemId)
    }

    fun queueAll() {
        for (a in plan) a.itemId?.let { wanted.add(it) }
    }

    fun unqueue(itemId: String) {
        wanted.remove(itemId)
    }

    /**
     * The manifest files ride along with any queued item and are never queued on
     * their own.
     *
     * They are also the reason a title change costs a small upload and nothing else
     * (brief section 40): the list page and the root holding that title get new
     * bytes, and every image asset's hash does not.
     */
    private fun isWanted(a: SyncAsset): Boolean {
        if (a.isManifest) return !assetsOnly && wanted.isNotEmpty()
        if (a.itemId !in wanted) return false
        // Deferred, not excluded: see `fullQuality`.
        if (a.cls.deferred && a.itemId !in full) return false
        return true
    }

    /** Ask for this item's 1:1 level as well. */
    fun requestFullQuality(itemId: String) {
        full.add(itemId)
        wanted.add(itemId)
    }

    /** Stop offering to send this item's 1:1 level. Nothing already sent is undone. */
    fun deferFullQuality(itemId: String) {
        full.remove(itemId)
    }

    /**
     * Full resolution this phone is still holding back, per item, for the items the
     * rider sent. The sync screen says this out loud when everything else is done:
     * "everything queued is on the device" was true and still let a rider believe a
     * document went whole, when its 1:1 level had never been asked for and the
     * device's zoom ended on "not on the card" (T-2123, board A, 2026-11-30).
     * An item already asked for at full resolution is not held, it is pending.
     */
    fun heldOnPhone(): Map<String, Long> {
        val out = LinkedHashMap<String, Long>()
        for (a in plan) {
            val id = a.itemId ?: continue
            if (!a.cls.deferred || id !in wanted || id in full || isConfirmed(a)) continue
            out[id] = (out[id] ?: 0L) + a.bytes.toLong()
        }
        return out
    }

    /** Bytes this item is holding back until the rider asks for full resolution. */
    fun deferredBytes(itemId: String): Long =
        plan.filter { it.itemId == itemId && it.cls.deferred && !isConfirmed(it) }
            .sumOf { it.bytes.toLong() }

    // --- the ledger --------------------------------------------------------

    fun isConfirmed(a: SyncAsset): Boolean =
        ledger[a.key]?.let { it.sha256 == a.sha256 && it.transport != UNSEALED_MARK } ?: false

    /** Still to go out in this session: unconfirmed, or the root while [rootDue]. */
    private fun needsSend(a: SyncAsset): Boolean = !isConfirmed(a) || (a.isRoot && rootDue)

    /**
     * Record that the **device said** it holds these bytes. The only way an asset
     * ever counts as on the card (brief section 28).
     *
     * [sha256] is the caller's own hash of the file it sent; a transport may only
     * call this after the device's own verdict agreed -- `OK <bytes> <crc32hex>` on
     * BLE, `/api/hash` on Wi-Fi. A 200 from `/upload` is not a verdict.
     */
    fun confirm(a: SyncAsset, transport: String, atMs: Long) {
        ledger[a.key] = ConfirmedAsset(a.sha256, a.bytes, transport, atMs)
        if (a.isRoot) rootDue = false
        failures.remove(a.key)
        sent.remove(a.key)
        if (inFlight == a.key) inFlight = null
    }

    fun fail(key: String, reason: String) {
        failures[key] = reason
        sent.remove(key)
        if (inFlight == key) inFlight = null
    }

    fun clearErrors() {
        failures.clear()
    }

    /**
     * Send the root again in this session, even though this board's ledger holds it.
     * The ledger itself is not touched ([rootDue]).
     *
     * Called at the start of every session ([WalletSyncEngine.start]). The root is
     * the one file the device checks against the card before installing it: every
     * list page and chunk it reaches must be there, or the answer is
     * `ERR missing <id>` and the old list stays (`docs/tasks/T-2124.md`, "Phone
     * sync"). A card can lose a file behind this phone's back -- another phone, a
     * card swap, a wipe -- and sending the root is what asks. It is a few hundred
     * bytes.
     */
    fun resendRoot() {
        rootDue = true
    }

    /** True while the root is due again in this session ([resendRoot]). */
    val rootResendPending: Boolean get() = rootDue

    /**
     * The device said the root reaches a file the card lacks. This board's
     * ledger is wrong about some list page or chunk and the answer names only
     * one, so every one of them is forgotten and resent, and the root's failure
     * is cleared so it goes after them in the same pass.
     */
    fun forgetListsAndChunks() {
        ledger.keys.removeAll { SyncAsset.isListOrChunkKey(it) }
        failures.keys.removeAll { SyncAsset.isListOrChunkKey(it) }
        failures.remove(SyncAsset.ROOT_KEY)
    }

    /**
     * The device said, in its answer to the root, which bins of asset ids it holds
     * a file for that it will not draw (firmware `WalletUnsealed.h`): the phone's
     * own `EWA1` written past the sealer over Wi-Fi, a card in a reader, a file cut
     * short. Every confirmation of an asset in a set bin is dropped, so those
     * assets go again in this pass -- the root goes first, the assets after it.
     *
     * Without this nothing ever takes an asset back out of the ledger, and a board
     * whose card stopped holding what it sealed reads "Sent." while the panel
     * says "Not sealed here. Send it again", for ever (X3, 2026-12-02, T-2124).
     *
     * A bin is coarse on purpose: 128 bins fit one 63-character status line
     * whatever the card holds. A good asset that shares a bin with a bad one goes
     * once more, gets sealed again, and the next session's filter no longer has
     * the bin.
     *
     * **The queue is not touched.** Only what the rider still wants is resent; an
     * item they unqueued (`WalletItemActivity`, "cancel this send") stays
     * unqueued, and re-queueing it here undid that choice (T-2124 review, app 1).
     *
     * **Converging.** A bin stays set for as long as a file the device names is
     * bad, and a file this phone does not send -- a deferred 1:1 level, an
     * unqueued document -- stays bad (T-2124 review: firmware 1, app 2). Dropping
     * the good wanted assets of that bin in every session would resend them for
     * ever. So a confirmation of an asset this phone will not send is not
     * dropped but **marked** ([UNSEALED_MARK]): it no longer counts as delivered,
     * and it records that this board's card holds a bad file in that bin. The next
     * report that sets the bin finds the mark and leaves the bin's Bluetooth-sealed
     * assets alone. Two sessions, then quiet. A real bad wanted file that shares a
     * bin with a marked one is masked until the marked document is sent or
     * removed; the mark goes when the asset is confirmed again.
     *
     * Returns how many confirmations were dropped or marked. A malformed filter
     * changes nothing.
     */
    fun forgetUnsealed(filterHex: String): Int {
        val bits = parseUnsealedFilter(filterHex) ?: return 0
        val inBins = plan.filter { !it.isManifest && unsealedBin(it.key).let { b -> b >= 0 && bits.test(b) } }
        // Bins an earlier report already pinned on a file this phone will not send
        // (see "Converging" above), read before this report marks anything.
        // Or by a file this phone wrote over Wi-Fi and will not send over
        // Bluetooth: it never had a board confirmation to mark (Wi-Fi credits
        // WIFI:<host>), so the mark alone missed exactly the X3's cause (T-2124
        // review round 2). Only while this board holds no confirmation of it:
        // one sealed over Bluetooth since is not that file any more.
        val explained = inBins.filter {
            ledger[it.key]?.transport == UNSEALED_MARK ||
                (!isWanted(it) && it.key in wifiWritten && ledger[it.key] == null)
        }.mapTo(HashSet()) { unsealedBin(it.key) }
        var dropped = 0
        for (a in inBins) {
            val e = ledger[a.key] ?: continue
            if (e.transport == UNSEALED_MARK) continue
            when {
                // On the card, maybe the bad file, and not something this phone
                // sends: remembered, and no longer counted as delivered.
                !isWanted(a) -> ledger[a.key] = e.copy(transport = UNSEALED_MARK)
                // The bin is already explained by a file the phone will not send;
                // this one was sealed over Bluetooth and is left alone.
                unsealedBin(a.key) in explained -> continue
                else -> ledger.remove(a.key)
            }
            dropped++
        }
        return dropped
    }

    /**
     * True when the device refused a manifest file for its size or its memory.
     * Sending again does not fix either, so the screen says what does (remove a
     * document) instead of "N parts did not arrive".
     */
    fun listRefused(): Boolean = plan.any { it.isManifest && isListRefusal(failures[it.key]) }

    // --- what to send next -------------------------------------------------

    /**
     * Pending assets, in priority order: wanted, not confirmed. Recomputed rather
     * than cached, because the plan is rebuilt whenever the wallet changes and a
     * cached queue would be a second source of truth about the same files.
     */
    fun pending(): List<SyncAsset> = plan.filter { isWanted(it) && needsSend(it) }

    /**
     * The next asset to send: the first pending one that has not already failed in
     * this run. A failed asset is skipped rather than retried in a tight loop --
     * [WalletSyncEngine] decides when a retry is worth it.
     *
     * The root waits while any wanted list page or chunk is still to go, failed
     * ones included. Sent past a failed chunk, the device answers
     * `ERR missing <id>`, and that answer drops every list and chunk confirmation
     * and resends them all: 16 manifest sends instead of 9 for 12 documents with
     * one transient chunk failure (T-2124 app review, 3). Held back, the next pass
     * retries the chunk, then the root.
     */
    fun next(): SyncAsset? {
        val listsDue = plan.any { it.isListOrChunk && isWanted(it) && needsSend(it) }
        return plan.firstOrNull {
            isWanted(it) && needsSend(it) && it.key !in failures && !(it.isRoot && listsDue)
        }
    }

    fun takeNext(): SyncAsset? {
        val a = next() ?: return null
        inFlight = a.key
        return a
    }

    fun release() {
        inFlight = null
    }

    fun progress(key: String, bytes: Int) {
        sent[key] = bytes
    }

    fun sentBytes(key: String): Int = sent[key] ?: 0

    // --- states that never lie ---------------------------------------------

    /**
     * Where one item stands. Brief section 27's seven states, derived -- never
     * stored.
     *
     * Read the order of the branches as the priority of what the rider must not be
     * misled about:
     *
     *  1. every asset confirmed -> [SyncState.FULLY_SYNCED]. The only state that
     *     may be shown as "synced", and it needs a confirmation for every file.
     *  2. anything of this item failed -> [SyncState.ERROR]. A failure the rider
     *     cannot see is the thing that lies, so it outranks "usable". The count of
     *     what still works is carried beside it in [ItemStatus], not folded in.
     *  3. manifest + FIT + verified codes confirmed -> usable. With a transfer
     *     running that is [SyncState.FULL_QUALITY_SYNCING], without one
     *     [SyncState.USABLE_ON_DEVICE].
     *  4. a transfer running -> [SyncState.SYNCING]; queued -> [SyncState.QUEUED];
     *     otherwise [SyncState.LOCAL_ONLY].
     */
    fun statusOf(itemId: String): ItemStatus {
        val mine = plan.filter { it.itemId == itemId }
        // The root alone decides "listed": the device installs a root only after it
        // has checked every list page and chunk that root reaches is on the card
        // (firmware `WalletManifestInstall.cpp`), so a confirmed root implies the
        // rest. A root that is absent from the plan means an empty plan.
        val manifest = plan.firstOrNull { it.isRoot }
        val manifestOk = manifest == null || isConfirmed(manifest)

        var confirmedCount = 0
        var confirmedBytes = 0L
        var totalBytes = 0L
        var failedCount = 0
        var usableTotal = 0
        var usableConfirmed = 0
        for (a in mine) {
            totalBytes += a.bytes
            if (isConfirmed(a)) {
                confirmedCount++
                confirmedBytes += a.bytes
            } else if (a.key in failures) {
                failedCount++
            }
            if (a.cls == SyncClass.FIT || a.cls == SyncClass.CODE) {
                usableTotal++
                if (isConfirmed(a)) usableConfirmed++
            }
        }
        if (itemId in wanted && plan.any { it.isManifest && it.key in failures }) failedCount++

        val allOk = manifestOk && mine.isNotEmpty() && confirmedCount == mine.size
        val usable = manifestOk && usableConfirmed == usableTotal && usableTotal > 0
        val running = inFlight != null &&
            (plan.firstOrNull { it.key == inFlight }?.itemId == itemId ||
                ((inFlight == SyncAsset.ROOT_KEY || SyncAsset.isListOrChunkKey(inFlight!!)) &&
                    itemId in wanted))

        val state = when {
            allOk -> SyncState.FULLY_SYNCED
            failedCount > 0 -> SyncState.ERROR
            usable && running -> SyncState.FULL_QUALITY_SYNCING
            usable -> SyncState.USABLE_ON_DEVICE
            running -> SyncState.SYNCING
            itemId in wanted -> SyncState.QUEUED
            else -> SyncState.LOCAL_ONLY
        }
        return ItemStatus(
            itemId = itemId,
            state = state,
            assets = mine.size,
            confirmedAssets = confirmedCount,
            failedAssets = failedCount,
            totalBytes = totalBytes,
            confirmedBytes = confirmedBytes,
            usable = usable,
            manifestConfirmed = manifestOk,
            inFlightBytes = inFlightBytesOf(itemId),
        )
    }

    /**
     * Bytes already handed to the transport for the asset in flight, when that asset
     * belongs to [itemId].
     *
     * The manifest is charged to **no item**: it belongs to the whole wallet, and
     * counting its bytes against every queued item at once would show progress on
     * documents nothing is being sent for.
     */
    private fun inFlightBytesOf(itemId: String): Long {
        val key = inFlight ?: return 0L
        val a = plan.firstOrNull { it.key == key } ?: return 0L
        if (a.itemId != itemId) return 0L
        // Never past the asset's own size: a transport reporting more than it was
        // given would push a bar past 100 percent.
        return sentBytes(key).coerceAtMost(a.bytes).toLong()
    }

    /** Whole-wallet numbers for the sync screen (brief sections 38 and 56). */
    fun totals(): Totals {
        var pendingAssets = 0
        var pendingBytes = 0L
        var confirmedAssets = 0
        var confirmedBytes = 0L
        var totalBytes = 0L
        for (a in plan) {
            totalBytes += a.bytes
            when {
                isConfirmed(a) -> {
                    confirmedAssets++
                    confirmedBytes += a.bytes
                }
                isWanted(a) -> {
                    pendingAssets++
                    pendingBytes += a.bytes
                }
            }
        }
        return Totals(
            pendingAssets = pendingAssets,
            pendingBytes = pendingBytes,
            confirmedAssets = confirmedAssets,
            confirmedBytes = confirmedBytes,
            totalAssets = plan.size,
            totalBytes = totalBytes,
            failedAssets = failures.size,
            inFlightBytes = inFlight?.let { key ->
                plan.firstOrNull { it.key == key }
                    ?.let { sentBytes(key).coerceAtMost(it.bytes).toLong() }
            } ?: 0L,
        )
    }

    /** Pending bytes per class, so the screen can say what is left and why. */
    fun pendingByClass(): Map<SyncClass, Long> {
        val out = LinkedHashMap<SyncClass, Long>()
        for (a in pending()) out[a.cls] = (out[a.cls] ?: 0L) + a.bytes
        return out
    }

    data class ItemStatus(
        val itemId: String,
        val state: SyncState,
        val assets: Int,
        val confirmedAssets: Int,
        val failedAssets: Int,
        val totalBytes: Long,
        val confirmedBytes: Long,
        /** Root, FIT and every verified code confirmed. */
        val usable: Boolean,
        /**
         * True when the wallet's root as the phone would send it now has been confirmed.
         *
         * It is a **wallet-wide** fact carried on every item because it decides each
         * item's state: importing any document rewrites the manifest, so a document
         * whose own pages are all on the card still cannot be called synced until the
         * new index is there too -- the device reads the manifest, and an old index
         * does not list the new document.
         */
        val manifestConfirmed: Boolean = true,
        /**
         * Bytes of this item's own asset that are on the wire **right now**, not yet
         * confirmed. Zero unless an asset of this item is in flight.
         *
         * It exists so a progress bar moves during a big asset instead of standing
         * still for a minute and then jumping: confirmed bytes alone step by whole
         * assets, and one 1:1 page image is over a megabyte.
         */
        val inFlightBytes: Long = 0L,
    ) {
        /**
         * How far this item is, 0..1, counting bytes on the wire as progress.
         *
         * **Confirmed bytes and in-flight bytes are not the same promise** and this
         * blurs them on purpose, for one purpose only: movement. Never derive
         * "is it on the device" from this -- that is [SyncState.FULLY_SYNCED], which
         * needs a confirmation per asset. An empty item is 0, never 1.
         */
        val fraction: Float
            get() = if (totalBytes <= 0L) 0f
            else ((confirmedBytes + inFlightBytes).toFloat() / totalBytes).coerceIn(0f, 1f)
    }

    data class Totals(
        val pendingAssets: Int,
        val pendingBytes: Long,
        val confirmedAssets: Int,
        val confirmedBytes: Long,
        val totalAssets: Int,
        val totalBytes: Long,
        val failedAssets: Int,
        /** Bytes on the wire right now. Same meaning as [ItemStatus.inFlightBytes]. */
        val inFlightBytes: Long = 0L,
    ) {
        /** Whole-wallet progress, 0..1, in-flight bytes included. See [ItemStatus.fraction]. */
        val fraction: Float
            get() = if (totalBytes <= 0L) 0f
            else ((confirmedBytes + inFlightBytes).toFloat() / totalBytes).coerceIn(0f, 1f)
    }

    companion object {
        /**
         * `ERR manifest too big` or `ERR oom` (firmware `WalletManifestIngest.h`,
         * `manifestIngestReason`). The edit-time budget ([WalletStore]) should make
         * the first impossible; `oom` is a board with too little heap for one 8 KB
         * file, which sending again in the same state does not fix either.
         */
        fun isListRefusal(reason: String?): Boolean {
            if (reason == null) return false
            val r = reason.removePrefix("ERR ").trim()
            return r == "manifest too big" || r == "oom"
        }

        /** `ERR missing <16 hex>`: the root reaches a file the card does not hold. */
        fun isMissingRefusal(reason: String?): Boolean =
            reason != null && MISSING.matches(reason.removePrefix("ERR ").trim())

        private val MISSING = Regex("missing [0-9a-f]{16}")

        /**
         * The ledger key for a Wi-Fi run to [host]: `WIFI:<host>`, never a board.
         *
         * Every board answers on the same default host, and `/api/status` names no
         * Bluetooth address, so nothing tells the phone which board's access point
         * it is on. Crediting the connected or the one paired board (round 1 of the
         * T-2124 app review) credited board A for assets sent to board B whenever
         * the phone sat on B's network, and A then listed documents whose pages it
         * never got: the device's root check covers list pages and chunks, not
         * assets (round 2, 2). The cost of the safe key: the next Bluetooth sync to
         * that board sends those assets again. A board identity in `/api/status`
         * would let the run credit the right ledger; that is an open item.
         */
        fun wifiBoard(host: String): String = WIFI_BOARD_PREFIX + host

        /**
         * The transport of a ledger entry that is **not** a confirmation: the
         * device reported this asset's bin unsealed and this phone does not send
         * the asset ([forgetUnsealed], "Converging"). Kept so the next report of the
         * same bin is explained; never counted as delivered ([isConfirmed]).
         */
        const val UNSEALED_MARK = "unsealed"

        /** Ledger key prefix of a Wi-Fi run that knows no board. */
        const val WIFI_BOARD_PREFIX = "WIFI:"

        /**
         * The filter bin of an asset id: its first byte, low seven bits. The same
         * number the firmware computes (`WalletUnsealed.h`, `unsealedBin`); -1 for a
         * key that is not a 16-hex asset id (the root, a list page, a chunk).
         */
        fun unsealedBin(key: String): Int {
            if (!ASSET_ID.matches(key)) return -1
            return key.substring(0, 2).toInt(16) and 0x7F
        }

        /** 32 hex digits, byte by byte, bin `b` at bit `b & 7` of byte `b >> 3`. */
        fun parseUnsealedFilter(hex: String): UnsealedBins? {
            val hex = hex.lowercase()
            if (!FILTER.matches(hex)) return null
            return UnsealedBins(ByteArray(16) { i -> hex.substring(2 * i, 2 * i + 2).toInt(16).toByte() })
        }

        /** The filter off a root verdict, `OK <bytes> <crc> unsealed <32 hex>`, or null. */
        fun unsealedOf(detail: String): String? {
            val parts = detail.trim().split(WHITESPACE)
            val i = parts.indexOf("unsealed")
            if (i < 0) return null
            return parts.getOrNull(i + 1)?.lowercase()?.takeIf { FILTER.matches(it) }
        }

        private val WHITESPACE = Regex("\\s+")

        private val ASSET_ID = Regex("[0-9a-fA-F]{16}")
        private val FILTER = Regex("[0-9a-f]{32}")
    }
}

/** The 128 bins a root verdict names. See [WalletSyncQueue.forgetUnsealed]. */
class UnsealedBins(private val bytes: ByteArray) {
    fun test(bin: Int): Boolean =
        bin in 0..127 && (bytes[bin shr 3].toInt() and (1 shl (bin and 7))) != 0
}
