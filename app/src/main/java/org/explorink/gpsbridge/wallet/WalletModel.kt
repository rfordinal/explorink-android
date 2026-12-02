package org.explorink.gpsbridge.wallet

/**
 * The wallet data model and its `manifest.json` form.
 *
 * The app's store IS a wallet tree in the documented format
 * (`docs/wallet-format.md` section 8) -- same manifest, same shards, same asset
 * ids. One format instead of two: the sync phase (P6) pushes what is already on
 * disk, and the parity test can compare this writer's manifest against
 * `tools/walletgen.py`'s as text.
 *
 * Anything the format does not carry -- sync state, the source Uris an item was
 * imported from -- lives in a separate app-private `state.json`
 * ([WalletLocalState]), so `manifest.json` stays exactly what the generator
 * would have written.
 */

/** One asset entry in a level: one prepared screen. */
data class WalletAsset(
    val assetId: String,
    val type: Int,
    val col: Int,
    val row: Int,
    val rawLen: Int,
    val sha256: String,
    /** Sidecar size, or **null on an encrypted tree**, which writes no sidecar. */
    val rleLen: Int?,
) {
    fun toJson(): LinkedHashMap<String, Any?> = linkedMapOf(
        "assetId" to assetId,
        "type" to type,
        "col" to col,
        "row" to row,
        "rawLen" to rawLen,
        "sha256" to sha256,
        "rleLen" to rleLen,
    )

    companion object {
        fun fromJson(o: Map<String, Any?>) = WalletAsset(
            assetId = Json.asString(o["assetId"]),
            type = Json.asInt(o["type"]),
            col = Json.asInt(o["col"]),
            row = Json.asInt(o["row"]),
            rawLen = Json.asInt(o["rawLen"]),
            sha256 = Json.asString(o["sha256"]),
            rleLen = Json.asIntOrNull(o["rleLen"]),
        )
    }
}

/**
 * Design B: one whole-page asset per level, so the device can blit an arbitrary
 * window instead of stepping whole screens. `windowStepX/Y` is the pan increment
 * and `focalX/Y` the window the level opens at (`docs/wallet-format.md` section 9).
 */
data class WalletPageImage(
    val assetId: String,
    /**
     * 1 for the dithered page image, and stated rather than implied: the firmware reads
     * every image-like entry through one struct, and `greyPageImage` beside it is the
     * same shape at 2 (`docs/wallet-format.md` section 13).
     */
    val bitDepth: Int = WalletFormat.BIT_DEPTH_1BPP,
    val nativeWidth: Int,
    val nativeHeight: Int,
    val rowBytes: Int,
    val rawLen: Int,
    val sha256: String,
    /** Null on an encrypted tree: no sidecar is written. */
    val rleLen: Int?,
    val windowStepX: Int,
    val windowStepY: Int,
    val focalX: Int,
    val focalY: Int,
) {
    fun toJson(): LinkedHashMap<String, Any?> = linkedMapOf(
        "assetId" to assetId,
        "bitDepth" to bitDepth,
        "nativeWidth" to nativeWidth,
        "nativeHeight" to nativeHeight,
        "rowBytes" to rowBytes,
        "rawLen" to rawLen,
        "sha256" to sha256,
        "rleLen" to rleLen,
        "windowStepX" to windowStepX,
        "windowStepY" to windowStepY,
        "focalX" to focalX,
        "focalY" to focalY,
    )

    companion object {
        fun fromJson(o: Map<String, Any?>) = WalletPageImage(
            assetId = Json.asString(o["assetId"]),
            bitDepth = Json.asInt(o["bitDepth"]),
            nativeWidth = Json.asInt(o["nativeWidth"]),
            nativeHeight = Json.asInt(o["nativeHeight"]),
            rowBytes = Json.asInt(o["rowBytes"]),
            rawLen = Json.asInt(o["rawLen"]),
            sha256 = Json.asString(o["sha256"]),
            rleLen = Json.asIntOrNull(o["rleLen"]),
            windowStepX = Json.asInt(o["windowStepX"]),
            windowStepY = Json.asInt(o["windowStepY"]),
            focalX = Json.asInt(o["focalX"]),
            focalY = Json.asInt(o["focalY"]),
        )
    }
}

/**
 * The 2bpp whole page (`assetType 6`) and the baked plane set (`assetType 7`) of
 * one level, emitted only for a document the rider marked grey
 * (`docs/wallet-format.md` section 13).
 *
 * Held as the raw manifest map rather than two more data classes: neither entry
 * has a field the phone reads back, both are written once and pushed, and the
 * firmware parses them through one struct whose key names are the contract. A
 * typed mirror would be a second place for those names to drift, and drifting
 * key names are exactly the bug that made grey silently decline on hardware
 * (`docs/wallet-plan.md` 7j).
 */
data class WalletGreyEntry(val fields: LinkedHashMap<String, Any?>) {
    val assetId: String get() = Json.asString(fields["assetId"])
    val rawLen: Int get() = Json.asInt(fields["rawLen"])
    val sha256: String get() = Json.asString(fields["sha256"])
    val rleLen: Int? get() = Json.asIntOrNull(fields["rleLen"])

    fun toJson(): LinkedHashMap<String, Any?> = fields

    companion object {
        fun fromJson(o: Map<String, Any?>) = WalletGreyEntry(LinkedHashMap(o))
    }
}

/** One zoom level of one page: its tile grid, its tiles, its page image. */
data class WalletLevel(
    val cols: Int,
    val rows: Int,
    val defaultTileX: Int,
    val defaultTileY: Int,
    val assets: List<WalletAsset>,
    val pageImage: WalletPageImage?,
    /** `assetType 6`, the whole page at 2bpp. Only on a grey document. */
    val greyPageImage: WalletGreyEntry? = null,
    /** `assetType 7`, one screen with all three planes baked. Only on a grey document. */
    val greyPlanes: WalletGreyEntry? = null,
) {
    fun toJson(): LinkedHashMap<String, Any?> {
        val out = linkedMapOf<String, Any?>(
            "cols" to cols,
            "rows" to rows,
            "defaultTileX" to defaultTileX,
            "defaultTileY" to defaultTileY,
            "assets" to assets.map { it.toJson() },
        )
        if (pageImage != null) out["pageImage"] = pageImage.toJson()
        // Same order the generator writes them in: pageImage, greyPageImage,
        // greyPlanes (`tools/walletgen.py`, write_grey_assets).
        if (greyPageImage != null) out["greyPageImage"] = greyPageImage.toJson()
        if (greyPlanes != null) out["greyPlanes"] = greyPlanes.toJson()
        return out
    }

    companion object {
        fun fromJson(o: Map<String, Any?>) = WalletLevel(
            cols = Json.asInt(o["cols"]),
            rows = Json.asInt(o["rows"]),
            defaultTileX = Json.asInt(o["defaultTileX"]),
            defaultTileY = Json.asInt(o["defaultTileY"]),
            assets = Json.asList(o["assets"]).map { WalletAsset.fromJson(Json.asMap(it)) },
            pageImage = o["pageImage"]?.let { WalletPageImage.fromJson(Json.asMap(it)) },
            greyPageImage = o["greyPageImage"]?.let { WalletGreyEntry.fromJson(Json.asMap(it)) },
            greyPlanes = o["greyPlanes"]?.let { WalletGreyEntry.fromJson(Json.asMap(it)) },
        )
    }
}

/**
 * A machine-readable code on a page. Written by phase P5 on this side; the model
 * exists now so the manifest needs no format bump later, and so an imported
 * `manifest.json` that already has codes (from `walletgen.py --code`) survives a
 * round trip through the app.
 *
 * `verified` means one thing only: the code was decoded back out of the STORED
 * asset bytes and matched, payload and symbology (`docs/wallet-format.md`
 * section 10). Nothing else may set it.
 */
data class MachineReadableCode(
    val id: String,
    val symbology: String,
    val payload: String,
    val verified: Boolean,
    val assetId: String,
    val orientation: String,
    val presentation: Int,
    val moduleSize: Int,
    val quietZone: Int,
    val codeWidthPx: Int,
    val codeHeightPx: Int,
    val sha256: String,
    /** Null on an encrypted tree: no sidecar is written. */
    val rleLen: Int?,
) {
    fun toJson(): LinkedHashMap<String, Any?> = linkedMapOf(
        "id" to id,
        "symbology" to symbology,
        "payload" to payload,
        "verified" to verified,
        "assetId" to assetId,
        "orientation" to orientation,
        "presentation" to presentation,
        "moduleSize" to moduleSize,
        "quietZone" to quietZone,
        "codeWidthPx" to codeWidthPx,
        "codeHeightPx" to codeHeightPx,
        "sha256" to sha256,
        "rleLen" to rleLen,
    )

    companion object {
        fun fromJson(o: Map<String, Any?>) = MachineReadableCode(
            id = Json.asString(o["id"]),
            symbology = Json.asString(o["symbology"]),
            payload = Json.asString(o["payload"]),
            verified = o["verified"] == true,
            assetId = Json.asString(o["assetId"]),
            orientation = Json.asString(o["orientation"]),
            presentation = Json.asInt(o["presentation"]),
            moduleSize = Json.asInt(o["moduleSize"]),
            quietZone = Json.asInt(o["quietZone"]),
            codeWidthPx = Json.asInt(o["codeWidthPx"]),
            codeHeightPx = Json.asInt(o["codeHeightPx"]),
            sha256 = Json.asString(o["sha256"]),
            rleLen = Json.asIntOrNull(o["rleLen"]),
        )
    }
}

/** One page of one item: three zoom levels plus its codes. */
data class WalletPage(
    val id: String,
    val paper: String,
    val levels: Map<String, WalletLevel>,
    val codes: List<MachineReadableCode>,
) {
    fun toJson(): LinkedHashMap<String, Any?> {
        val lv = LinkedHashMap<String, Any?>()
        // Fixed order, so the manifest is byte-comparable against the generator's.
        for (name in WalletFormat.LEVELS) levels[name]?.let { lv[name] = it.toJson() }
        return linkedMapOf(
            "id" to id,
            "paper" to paper,
            "levels" to lv,
            "codes" to codes.map { it.toJson() },
        )
    }

    companion object {
        fun fromJson(o: Map<String, Any?>): WalletPage {
            val levels = LinkedHashMap<String, WalletLevel>()
            for ((k, v) in Json.asMap(o["levels"])) {
                levels[k] = WalletLevel.fromJson(Json.asMap(v))
            }
            return WalletPage(
                id = Json.asString(o["id"]),
                paper = Json.asString(o["paper"]),
                levels = levels,
                codes = Json.asList(o["codes"] ?: emptyList<Any?>())
                    .map { MachineReadableCode.fromJson(Json.asMap(it)) },
            )
        }
    }
}

/** One document: a title, an order, and its pages. */
data class WalletItem(
    val id: String,
    val title: String,
    val createdAt: String,
    val sortOrder: Int,
    val pages: List<WalletPage>,
    /**
     * Four-level grey for THIS document (`docs/wallet-plan.md` 7k, decided on the
     * panel 2026-08-18). Not a card-wide mode and not a build flag: a scan or a
     * photo earns the tone, a page of text the rider pans around does not, because
     * every grey frame costs about 2 s more than 1bpp (3.8-4.1 s against 1.8-2.0 s,
     * board A, 2026-12-01; `Grey.kt` has the detail).
     *
     * A grey document carries `greyPageImage` and `greyPlanes` per level beside the
     * 1bpp assets; nothing is removed, so the device can still draw it 1bpp.
     */
    val grey: Boolean = false,
    /**
     * How this document's tones were rendered: `"document"` (nearest grey level) or
     * `"photo"` (error diffusion into the four levels).
     *
     * Recorded so a re-import can be offered with the same choice, and so a rider who
     * asks "why does this look like a dither" gets an answer. **The device ignores it**
     * -- it draws the assets it is given -- which is why it is a string here rather
     * than a format field with a number.
     */
    val tone: String = "document",
) {
    val pageCount: Int get() = pages.size
    val codeCount: Int get() = pages.sumOf { it.codes.size }
    val assetCount: Int get() = pages.sumOf { p ->
        p.levels.values.sumOf {
            it.assets.size + (if (it.pageImage != null) 1 else 0) +
                (if (it.greyPageImage != null) 1 else 0) + (if (it.greyPlanes != null) 1 else 0)
        } + p.codes.size
    }
    val rawBytes: Long get() = pages.sumOf { p ->
        p.levels.values.sumOf { l ->
            l.assets.sumOf { it.rawLen.toLong() } + (l.pageImage?.rawLen?.toLong() ?: 0L) +
                (l.greyPageImage?.rawLen?.toLong() ?: 0L) + (l.greyPlanes?.rawLen?.toLong() ?: 0L)
        }
    }

    /**
     * `grey` is written **always**, true or false, because that is what
     * `tools/walletgen.py` writes and the manifest is compared as text.
     *
     * A reader must still treat an **absent** flag as "no grey": a card written before
     * grey existed must not start rendering grey frames because a later firmware
     * learned how (`docs/wallet-format.md` section 13). Writing it every time and
     * reading a missing one as false are both true at once, and the parser below does
     * the second.
     */
    fun toJson(): LinkedHashMap<String, Any?> = linkedMapOf(
        "id" to id,
        "title" to title,
        "createdAt" to createdAt,
        "sortOrder" to sortOrder,
        "grey" to grey,
        "tone" to tone,
        "pages" to pages.map { it.toJson() },
    )

    companion object {
        fun fromJson(o: Map<String, Any?>) = WalletItem(
            id = Json.asString(o["id"]),
            title = Json.asString(o["title"]),
            createdAt = Json.asString(o["createdAt"]),
            sortOrder = Json.asInt(o["sortOrder"]),
            pages = Json.asList(o["pages"]).map { WalletPage.fromJson(Json.asMap(it)) },
            grey = o["grey"] == true,
            // Absent means a document written before tone existed, and every one of
            // those was rendered the document way.
            tone = (o["tone"] as? String) ?: "document",
        )
    }
}

/**
 * A whole wallet: one panel, a monotone version, and the items.
 *
 * `walletVersion` increments on **every** write to the tree (brief section 54).
 * It is the sync unit: the device compares it, not a timestamp.
 */
data class Wallet(
    val formatVersion: Int,
    val walletVersion: Int,
    val panelName: String,
    val items: List<WalletItem>,
    /**
     * The `crypto` block: `{scheme, assets, manifest}` on an encrypted tree, **null**
     * on a cleartext one. The key is always written -- `"crypto": null` -- because
     * that is what `tools/walletgen.py` writes and the manifest is compared as text.
     *
     * Held as the raw map rather than a typed mirror so a manifest written by a newer
     * scheme survives a round trip through this app instead of being silently
     * rewritten as ours.
     */
    val crypto: Map<String, Any?>? = null,
    /**
     * The panel's geometry when the name alone cannot give it: a panel this app
     * does not know by name, built from the numbers the device sent (T-185). Read
     * back from the manifest's own `panel` object, which always carries the
     * numbers. Null means "the name is a known one", which is every wallet built
     * before T-185.
     */
    val panelSpec: PanelProfile? = null,
) {
    val panel: PanelProfile get() = panelSpec ?: Panels.byName(panelName)

    /**
     * Which manifest file this wallet is written as. **Not a cosmetic difference**:
     * the device prefers `manifest.enc` whenever one exists, so a cleartext wallet
     * synced onto a card holding an encrypted one is invisible
     * (`docs/wallet-plan.md` 7l, [WalletManifestConflict]).
     */
    val manifestKind: ManifestKind
        get() = if (crypto != null) ManifestKind.ENCRYPTED else ManifestKind.CLEARTEXT

    val manifestFileName: String
        get() = if (crypto != null) WalletFormat.MANIFEST_ENC_NAME
        else WalletFormat.MANIFEST_CLEAR_NAME

    fun item(id: String): WalletItem? = items.firstOrNull { it.id == id }

    /** Every asset id in the wallet, in manifest order. */
    fun assetIds(): List<String> {
        val out = ArrayList<String>()
        for (item in items) for (page in item.pages) {
            for (name in WalletFormat.LEVELS) {
                val level = page.levels[name] ?: continue
                for (a in level.assets) out.add(a.assetId)
                level.pageImage?.let { out.add(it.assetId) }
                level.greyPageImage?.let { out.add(it.assetId) }
                level.greyPlanes?.let { out.add(it.assetId) }
            }
            for (c in page.codes) out.add(c.assetId)
        }
        return out
    }

    /** The `manifest.json` text, exactly as `tools/walletgen.py` writes it. */
    fun toManifestJson(): String {
        val p = panel
        val tree = linkedMapOf<String, Any?>(
            "formatVersion" to formatVersion,
            "walletVersion" to walletVersion,
            "panel" to linkedMapOf<String, Any?>(
                "name" to p.name,
                "width" to p.width,
                "height" to p.height,
                "rowBytes" to p.rowBytes,
                "assetBytes" to p.assetBytes,
            ),
            "crypto" to crypto,
            "items" to items.map { it.toJson() },
        )
        return Json.write(tree) + "\n"
    }

    companion object {
        fun empty(panelName: String = Panels.DEFAULT_NAME, encrypted: Boolean = false) = Wallet(
            formatVersion = WalletFormat.MANIFEST_FORMAT_VERSION,
            walletVersion = 0,
            panelName = panelName,
            items = emptyList(),
            crypto = if (encrypted) WalletCrypto.descriptor() else null,
        )

        fun fromManifestJson(text: String): Wallet {
            val o = Json.asMap(Json.parse(text))
            val fv = Json.asInt(o["formatVersion"])
            if (fv != WalletFormat.MANIFEST_FORMAT_VERSION) {
                throw IllegalArgumentException(
                    "manifest formatVersion $fv, expected ${WalletFormat.MANIFEST_FORMAT_VERSION}")
            }
            val po = Json.asMap(o["panel"])
            val name = Json.asString(po["name"])
            // The manifest's own numbers win, as they do for a board's answer: it is
            // the only record of what its assets were dithered for. A known name
            // with its own numbers resolves to the known profile and needs no spec,
            // which keeps every pre-T-185 manifest byte-identical; a known name with
            // other numbers must not read back as the known panel (T-185 review).
            val w = Json.asIntOrNull(po["width"])
            val h = Json.asIntOrNull(po["height"])
            // An unknown name with no numbers names no panel at all: refused here, at
            // the parse, as before -- not later in the `panel` getter.
            require(Panels.known(name) != null || (w != null && h != null)) {
                "manifest panel '$name' has no width/height"
            }
            val resolved = if (w != null && h != null) Panels.resolve(name, w, h) else null
            val spec = if (resolved == null || resolved === Panels.known(name)) null else resolved
            return Wallet(
                formatVersion = fv,
                walletVersion = Json.asInt(o["walletVersion"]),
                panelName = name,
                items = Json.asList(o["items"]).map { WalletItem.fromJson(Json.asMap(it)) },
                crypto = o["crypto"]?.let { Json.asMap(it) },
                panelSpec = spec,
            )
        }
    }
}

/**
 * Where an item stands with respect to the device. Brief section 27, verbatim
 * list.
 *
 * The rule the brief cares about most is negative: **the app must not lie.** So
 * none of these is stored as a fact about an item. They are DERIVED from the
 * confirmation ledger ([WalletLocalState.confirmed]) by
 * [WalletSyncStatus.of], and a confirmation only exists after the device said
 * what it holds -- `OK <bytes> <crc32hex>` on BLE, `/api/hash` on Wi-Fi. There
 * is no field anywhere that can say [FULLY_SYNCED] without one, which is what
 * makes the "unreachable state" tests possible at all.
 *
 * The five-value enum P4 shipped (PHONE_ONLY / QUEUED / SYNCING / ON_DEVICE /
 * FAILED) was a guess at this list, written before the brief was readable here.
 * Old `state.json` files are migrated on read.
 */
enum class SyncState {
    /** Rendered on the phone, nothing confirmed on the card, not queued. */
    LOCAL_ONLY,

    /** In the queue, nothing of it confirmed yet, no transfer running. */
    QUEUED,

    /** A transfer is running and the item is not usable on the device yet. */
    SYNCING,

    /**
     * Manifest, every FIT asset and every **verified** code confirmed. The rider
     * can find the document, read it at FIT and show a code -- brief section 27's
     * "Ready on device". Detail and 1:1 are still missing.
     */
    USABLE_ON_DEVICE,

    /** Usable, and the rest of its assets are going over now. */
    FULL_QUALITY_SYNCING,

    /** Every asset of the item confirmed. The only state that may say "synced". */
    FULLY_SYNCED,

    /** An asset of this item failed and has not been retried. */
    ERROR;

    fun label(): String = when (this) {
        LOCAL_ONLY -> "local only"
        QUEUED -> "queued"
        SYNCING -> "syncing"
        USABLE_ON_DEVICE -> "usable on device"
        FULL_QUALITY_SYNCING -> "full quality syncing"
        FULLY_SYNCED -> "fully synced"
        ERROR -> "error"
    }

    /** True only for the one state that means every byte is on the card. */
    val isFullySynced: Boolean get() = this == FULLY_SYNCED

    /** True when the rider can actually use the document off the panel. */
    val isUsable: Boolean
        get() = this == USABLE_ON_DEVICE || this == FULL_QUALITY_SYNCING || this == FULLY_SYNCED
}

/**
 * One asset the **device confirmed it holds**, and the only reason any item is
 * ever shown as synced.
 *
 * Keyed by asset id, but the [sha256] is what decides: a re-rendered page keeps
 * its asset id (the id recipe has no content in it) and gets new bytes, so
 * comparing the manifest's hash against this one is what makes delta sync fall
 * out instead of being computed (`docs/android-wallet.md` section 14).
 */
data class ConfirmedAsset(
    val sha256: String,
    val bytes: Int,
    /** "ble" or "wifi" -- which transport's confirmation this was. */
    val transport: String,
    val atMs: Long,
) {
    fun toJson(): LinkedHashMap<String, Any?> = linkedMapOf(
        "sha256" to sha256,
        "bytes" to bytes,
        "transport" to transport,
        "atMs" to atMs,
    )

    companion object {
        fun fromJson(o: Map<String, Any?>) = ConfirmedAsset(
            sha256 = Json.asString(o["sha256"]),
            bytes = Json.asInt(o["bytes"]),
            transport = Json.asString(o["transport"]),
            atMs = Json.asLong(o["atMs"]),
        )
    }
}

/**
 * What one board said it holds, and what it last refused. A confirmation is a
 * fact about one card, so it is kept per board (T-2124): before this, a ledger
 * filled against board A made board B's documents read "usable on device" while
 * B held none of them.
 */
data class BoardLedger(
    val confirmed: Map<String, ConfirmedAsset> = emptyMap(),
    /** Asset key to last failure reason. Cleared when that asset lands. */
    val errors: Map<String, String> = emptyMap(),
)

/**
 * App-private state the wallet format does not carry. Kept in `state.json`
 * beside the manifest so `manifest.json` stays byte-identical to a generator run.
 *
 * None of these is an item state:
 *
 *  - [boards] -- the ledger, per board (BLE address, uppercase: the key
 *    `BoardPanels` and the pairing table use). What each device said it holds.
 *    Survives a kill, which is what makes resume work across app restarts
 *    (brief section 29).
 *  - [lastBoard] -- the board of the last sync, so a screen with no board
 *    connected still shows where the documents stood on the one they went to.
 *  - [queued] -- item ids the rider asked to sync. Intent, not progress.
 *  - [sourceNames] -- the picked images' display names, for the item id recipe.
 */
data class WalletLocalState(
    val boards: Map<String, BoardLedger> = emptyMap(),
    val lastBoard: String? = null,
    val queued: Set<String> = emptySet(),
    /**
     * Items the rider asked for at full resolution. The 1:1 level is deferred by
     * default (`WalletSyncQueue.fullQuality`), and this is where that choice lives:
     * an intent, like [queued], not a fact about the card.
     */
    val fullQuality: Set<String> = emptySet(),
    val sourceNames: Map<String, List<String>> = emptyMap(),
) {
    /**
     * [board]'s ledger, empty for an unknown or null board -- never another board's.
     *
     * **A board's confirmation stops counting once Wi-Fi wrote the same file after
     * it** ([overwrittenByWifi]). Applied here, at the one door every reader of a
     * board's ledger goes through, so the queue, the screens and the next
     * [WalletStore.saveSyncState] all see the same answer and the dead entry is
     * gone from disk on the next save.
     */
    fun ledgerOf(board: String?): BoardLedger {
        val key = board?.let { boardKey(it) } ?: return BoardLedger()
        val l = boards[key] ?: return BoardLedger()
        if (key.startsWith(WalletSyncQueue.WIFI_BOARD_PREFIX)) return l
        val gone = overwrittenByWifi(l)
        if (gone.isEmpty()) return l
        return BoardLedger(l.confirmed.filterKeys { it !in gone }, l.errors)
    }

    /**
     * Every asset key a Wi-Fi run confirmed on some card: the phone's own `EWA1`
     * there. Read from the `WIFI:*` ledgers and from any board entry whose
     * transport is `wifi` (a Bluetooth run switched to Wi-Fi mid-way confirms into
     * the board's queue), so neither way of writing over Wi-Fi is missed (T-2124
     * review round 3).
     */
    fun wifiWritten(): Set<String> {
        val out = HashSet<String>()
        for ((k, l) in boards) {
            if (k.startsWith(WalletSyncQueue.WIFI_BOARD_PREFIX)) {
                out.addAll(l.confirmed.keys)
            } else {
                for ((a, c) in l.confirmed) if (c.transport == UNSEALED_TRANSPORT) out.add(a)
            }
        }
        return out
    }

    /**
     * The keys of [l] a Wi-Fi upload made untrue (T-2124, half (c)).
     *
     * `/upload` writes the phone's own `EWA1` bytes over whatever the card held,
     * and the device draws only what it sealed itself (T-2103's card rule). Wi-Fi
     * is credited to `WIFI:<host>`, never to a board, because nothing says which
     * board's network it was ([WalletSyncQueue.wifiBoard]) -- so the only safe
     * reading is that it overwrote that file on **every** board, and every board
     * confirmation older than it is dropped. A board that never saw that network
     * pays one resend of the file over Bluetooth; the board that did gets its
     * documents back. This is what the X3 needed on 2026-12-02: ten assets sealed
     * over BLE, overwritten over Wi-Fi a few minutes later, and the BLE sync after
     * that sent only the root.
     *
     * A confirmation whose own transport is `wifi` is dropped too: a Bluetooth
     * run switched to Wi-Fi mid-way confirms into the board's queue, and that file
     * is the phone's `EWA1` on that board just the same.
     *
     * Both rules rest on what the ledger already stores (transport and time), so a
     * ledger written by an app that predates them heals on its first read.
     */
    fun overwrittenByWifi(l: BoardLedger): Set<String> {
        val out = HashSet<String>()
        for ((k, c) in l.confirmed) {
            if (c.transport == UNSEALED_TRANSPORT) {
                out.add(k)
                continue
            }
            for ((other, ol) in boards) {
                if (!other.startsWith(WalletSyncQueue.WIFI_BOARD_PREFIX)) continue
                val w = ol.confirmed[k] ?: continue
                if (w.atMs >= c.atMs) {
                    out.add(k)
                    break
                }
            }
        }
        return out
    }

    /**
     * The board a screen should show states for: the connected one, else the one
     * last synced. Null when neither is known, and then nothing reads as on a card.
     */
    fun boardFor(connected: String?): String? = connected?.let { boardKey(it) } ?: lastBoard

    /** A copy with [board]'s ledger replaced. A null board changes nothing. */
    fun withLedger(board: String?, ledger: BoardLedger): WalletLocalState {
        if (board == null) return this
        val key = boardKey(board)
        val all = LinkedHashMap(boards)
        all[key] = ledger
        // A Wi-Fi ledger is no board (WalletSyncQueue.wifiBoard): a screen with no
        // board connected must not show its plan as the card's state.
        val last = if (key.startsWith(WalletSyncQueue.WIFI_BOARD_PREFIX)) lastBoard else key
        return copy(boards = all, lastBoard = last)
    }

    /** Every board's ledger with [keep] applied to its keys. */
    fun filterLedgers(keep: (String) -> Boolean): WalletLocalState =
        copy(boards = boards.mapValues { (_, l) ->
            BoardLedger(l.confirmed.filterKeys(keep), l.errors.filterKeys(keep))
        })

    fun toJson(): String {
        val all = LinkedHashMap<String, Any?>()
        for ((board, l) in boards) {
            val conf = LinkedHashMap<String, Any?>()
            for ((k, v) in l.confirmed) conf[k] = v.toJson()
            val errs = LinkedHashMap<String, Any?>()
            for ((k, v) in l.errors) errs[k] = v
            all[board] = linkedMapOf<String, Any?>("confirmed" to conf, "errors" to errs)
        }
        val sources = LinkedHashMap<String, Any?>()
        for ((k, v) in sourceNames) sources[k] = v
        return Json.write(linkedMapOf<String, Any?>(
            "version" to VERSION,
            "boards" to all,
            "lastBoard" to lastBoard,
            "queued" to queued.toList(),
            "fullQuality" to fullQuality.toList(),
            "sourceNames" to sources,
        )) + "\n"
    }

    companion object {
        /**
         * The transport whose confirmation does **not** mean the device sealed the
         * file: `/upload` writes past the sealer, the BLE channel feeds it
         * (`docs/wallet-format.md`, "The wallet goes over Bluetooth only").
         * Named rather than "anything but ble", so a test double or a later sealing
         * pipe is not dropped by default.
         */
        const val UNSEALED_TRANSPORT = "wifi"

        /** 3: the ledger is per board (T-2124). */
        const val VERSION = 3

        /** One spelling of a board, the one `BoardPanels` and `SyncPairings` use. */
        fun boardKey(address: String): String = address.uppercase()

        /**
         * Before version 3 the ledger was one map for every board, and there is no
         * telling which board a confirmation came from. So it is **dropped**: every
         * item falls back to "not on the device" and the wallet re-syncs once.
         * Forgetting a confirmation costs a transfer; inventing one shows "synced" for
         * bytes nobody checked. Cheap now because the wallet is unpublished
         * (`docs/tasks/T-2124.md`). The intents -- queued, full quality, source names --
         * are not about a card and are kept. A version-1 file's `syncState` was
         * dropped the same way.
         */
        fun fromJson(text: String): WalletLocalState {
            val o = Json.asMap(Json.parse(text))
            val version = (o["version"] as? Number)?.toInt() ?: 1
            val boards = LinkedHashMap<String, BoardLedger>()
            if (version >= VERSION) {
                for ((board, v) in Json.asMap(o["boards"] ?: emptyMap<String, Any?>())) {
                    val l = Json.asMap(v)
                    val conf = LinkedHashMap<String, ConfirmedAsset>()
                    for ((k, c) in Json.asMap(l["confirmed"] ?: emptyMap<String, Any?>())) {
                        conf[k] = ConfirmedAsset.fromJson(Json.asMap(c))
                    }
                    val errs = LinkedHashMap<String, String>()
                    for ((k, e) in Json.asMap(l["errors"] ?: emptyMap<String, Any?>())) {
                        errs[k] = Json.asString(e)
                    }
                    boards[boardKey(board)] = BoardLedger(conf, errs)
                }
            }
            val sources = LinkedHashMap<String, List<String>>()
            for ((k, v) in Json.asMap(o["sourceNames"] ?: emptyMap<String, Any?>())) {
                sources[k] = Json.asList(v).map { Json.asString(it) }
            }
            return WalletLocalState(
                boards = boards,
                lastBoard = if (version >= VERSION) (o["lastBoard"] as? String) else null,
                queued = Json.asList(o["queued"] ?: emptyList<Any?>())
                    .map { Json.asString(it) }.toSet(),
                // Absent on a file written before the 1:1 level became deferrable, and
                // an empty set is the right reading: nobody had asked for it yet.
                fullQuality = Json.asList(o["fullQuality"] ?: emptyList<Any?>())
                    .map { Json.asString(it) }.toSet(),
                sourceNames = sources,
            )
        }
    }
}
