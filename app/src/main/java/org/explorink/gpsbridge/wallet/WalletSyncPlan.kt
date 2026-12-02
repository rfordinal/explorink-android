package org.explorink.gpsbridge.wallet

import java.io.File

/**
 * What a wallet needs to have on the card, in the order it is worth sending.
 *
 * This file is the queue's input and it knows nothing about transports. It turns
 * a [Wallet] plus a tree of files into a flat, ordered list of [SyncAsset]s --
 * the manifest v3 files first (`docs/wallet-format.md` section 8), then one per
 * asset file -- and the order is brief sections 26 and 39: **priority by user
 * value, never FIFO.**
 *
 * Pure JVM, no Android, so the whole ordering and the delta computation run in
 * `./gradlew test`.
 */

/**
 * Priority classes, in send order. An item must become *usable* -- listed,
 * titled, code scannable, page readable at FIT -- long before it is complete,
 * which is what the classes below buy, in this order (brief section 26).
 */
enum class SyncClass(val label: String) {
    /**
     * The manifest v3 files: list pages, chunks, then the root
     * (`docs/wallet-format.md` section 8). Without them the device does not know
     * the item exists.
     */
    MANIFEST("manifest"),

    /** The FIT level: its tiles, its page image, its grey assets. One screen a page. */
    FIT("fit"),

    /**
     * Machine-readable codes that are **verified** -- decoded back out of the
     * stored bytes (`docs/wallet-format.md` section 10). Brief section 39's own
     * example: the QR matters far more to the rider than the bottom-right tile.
     */
    CODE("code"),

    /** The DETAIL level, 2x2 screens a page. */
    DETAIL("detail"),

    /**
     * The whole-page 2bpp grey (`greyPageImage`, assetType 6) of the DETAIL level:
     * what keeps a photo grey once the rider zooms in and pans, which the one-screen
     * plane set cannot (T-196). Deferred -- sent when the rider asks for full
     * quality -- because a 2bpp page is twice its 1bpp page. Ahead of ONE_TO_ONE:
     * about 100 kB that makes the first zoom grey, before megabytes of 1:1. The
     * 1:1 level's own 2bpp rides in ONE_TO_ONE, after that level's tiles.
     */
    GREY_ZOOM("grey zoom"),

    /** The 1:1 level, up to 4x4 screens a page, and its 2bpp grey. The bulk, and the least urgent. */
    ONE_TO_ONE("1:1"),

    /**
     * A code whose stored bytes did **not** decode back. Sent last and never
     * counted towards "usable": brief section 11 says an unverified code must not
     * be presented as trusted, so it may not be what makes a document look ready.
     */
    UNVERIFIED_CODE("unverified code"),
    ;

    /** Held on the phone until the rider asks for full quality (`WalletSyncQueue.full`). */
    val deferred: Boolean get() = this == ONE_TO_ONE || this == GREY_ZOOM
}

/**
 * One file to put on the card.
 *
 * [sha256] is the hash of the **whole file** -- 32-byte header included -- not the
 * manifest's `sha256`, which covers the payload alone. Both transports confirm the
 * whole file (`/api/hash` streams it off the card; BLE CRC32s it), so the whole
 * file is what the ledger has to compare.
 */
data class SyncAsset(
    /** Asset id, or [ROOT_KEY], or `l/<id>` / `m/<id>` for a list page / chunk. */
    val key: String,
    val itemId: String?,
    val pageId: String?,
    val cls: SyncClass,
    /** Path relative to `/explorink` on the card, which is what a BLE begin frame wants. */
    val relPath: String,
    val bytes: Int,
    val sha256: String,
    /** Tiebreak inside a class: item order, then page, then distance from the focal tile. */
    val order: Long,
    /**
     * The bytes themselves, for a manifest v3 file. Made from the model at plan
     * time ([WalletV3.split]) and held in RAM only: they are plaintext and carry
     * every title, so they never touch the phone's disk (`docs/tasks/T-2124.md`,
     * "Phone sync"). Null for an asset, which is read from the tree.
     */
    val inline: ByteArray? = null,
) {
    /** Any manifest v3 file: the root, a list page or a chunk. */
    val isManifest: Boolean get() = isRoot || isListOrChunk
    val isRoot: Boolean get() = key == ROOT_KEY
    val isListOrChunk: Boolean get() = isListOrChunkKey(key)

    // A data class compares arrays by reference. The sha256 already names the
    // bytes, so equality ignores [inline] on purpose.
    override fun equals(other: Any?): Boolean = other is SyncAsset &&
        key == other.key && itemId == other.itemId && pageId == other.pageId &&
        cls == other.cls && relPath == other.relPath && bytes == other.bytes &&
        sha256 == other.sha256 && order == other.order

    override fun hashCode(): Int = (key.hashCode() * 31 + sha256.hashCode()) * 31 + order.hashCode()

    companion object {
        /**
         * The root, `wallet/index.json`. It is what makes the device list anything:
         * a confirmed root means the device checked every list page and chunk it
         * reaches before installing it (firmware `WalletManifestInstall.cpp`).
         */
        const val ROOT_KEY = "root"

        /** Kept as a name for "the file that makes an item listed". It is the root now. */
        const val MANIFEST_KEY = ROOT_KEY

        const val LIST_PREFIX = "l/"
        const val CHUNK_PREFIX = "m/"

        fun isListOrChunkKey(key: String): Boolean =
            key.startsWith(LIST_PREFIX) || key.startsWith(CHUNK_PREFIX)
    }
}

/**
 * The ordered list of everything a wallet tree should have on the card.
 *
 * Building it reads and hashes every file, which is the honest cost of "the
 * hashes decide" (below). Measured on the laptop JVM: a 1.05 MB one-page wallet
 * takes ~15 ms, so a 50-item wallet is well under a second. Run it off the UI
 * thread anyway -- [WalletSyncEngine] does.
 */
object WalletSyncPlan {

    /** Where the wallet tree lives on the card, relative to `/explorink`. */
    const val CARD_DIR = "wallet"

    /**
     * Rank of a 1:1 page's 2bpp grey inside ONE_TO_ONE: after every tile of the
     * level (a tile ranks distance * 1000 + index, under 10,000 on a 4x4 grid) and
     * below the 900,000 that would spill into the next page's order field.
     */
    private const val ZOOM_GREY_AFTER_TILES = 800_000L

    /**
     * Every file of [wallet], ordered by [SyncClass] then by [SyncAsset.order].
     *
     * Ordering is **class first, item second**, on purpose: with three documents
     * queued, every one of them becomes usable before any one of them gets its 1:1
     * tiles. The other way round -- item first -- would leave document three
     * completely absent while document one spent two minutes on tiles nobody has
     * asked to read yet.
     */
    fun build(wallet: Wallet, treeDir: File): List<SyncAsset> {
        val out = ArrayList<SyncAsset>()

        // The manifest v3 files, made from the model and not read off the disk:
        // the phone's own manifest at rest stays one file under its own key, and
        // the device takes only these three names (`docs/wallet-format.md`
        // section 11). Throws [WalletV3.TooBig] -- every write path already ran
        // the same split and refused the edit (`WalletStore.write`), so this
        // fires only for a wallet written by an older build.
        out.addAll(manifestAssets(WalletV3.split(wallet)))

        for ((itemIndex, item) in wallet.items.withIndex()) {
            for ((pageIndex, page) in item.pages.withIndex()) {
                for (levelName in WalletFormat.LEVELS) {
                    val level = page.levels[levelName] ?: continue
                    val cls = classOfLevel(levelName)
                    for (a in level.assets) {
                        // Brief section 39: "FIT -> central/detail tile -> other
                        // tiles". Distance from the level's own focal tile is that
                        // rule as arithmetic, so a 4x4 page sends the middle of the
                        // text before the corners.
                        val dist = Math.abs(a.col - level.defaultTileX) +
                            Math.abs(a.row - level.defaultTileY)
                        out.add(asset(item, page, itemIndex, pageIndex, cls, a.assetId,
                            treeDir, rank = dist.toLong() * 1000 + (a.row * level.cols + a.col)))
                    }
                    // The page image is what the viewer actually opens (design B),
                    // so it ranks ahead of the tiles of the same level.
                    level.pageImage?.let {
                        out.add(asset(item, page, itemIndex, pageIndex, cls, it.assetId,
                            treeDir, rank = -3))
                    }
                    // Grey: the plane set is the screen the viewer opens at, so it
                    // outranks the whole-page 2bpp copy.
                    // Only at FIT: the plane set is one screen, and the device draws it
                    // only where it is the same picture as the page image. At DETAIL
                    // and 1:1 it would be 190 kB a level nothing opens (T-196). And
                    // only for a document shown in grey: in FIT it also holds up
                    // "usable on device" for a picture the device will not draw
                    // (review, 2026-12-01).
                    if (levelName == "fit" && item.grey) {
                        level.greyPlanes?.let {
                            out.add(asset(item, page, itemIndex, pageIndex, cls, it.assetId,
                                treeDir, rank = -2))
                        }
                    }
                    // The 2bpp grey form (`greyPageImage`, assetType 6): the device
                    // windows it like the 1bpp page image, so it is what keeps a photo
                    // grey at DETAIL and 1:1, where the one-screen plane set cannot pan
                    // (T-196, firmware docs/wallet-viewer.md). Not at FIT: there the
                    // plane set is the same picture and the device prefers it.
                    // Only for a document shown in grey: the device draws no grey for
                    // one the rider switched to black and white, so these would be
                    // megabytes of "full quality" nothing opens (review, 2026-12-01).
                    // Deferred, because on a grey A4 these were 1.6 MB of 2.8 MB and a
                    // photo once took half an hour over BLE (2026-08-19). DETAIL's goes
                    // in GREY_ZOOM, ahead of every 1:1 tile; 1:1's goes in ONE_TO_ONE
                    // after that level's own tiles and page image, because the device
                    // skips a level with no 1bpp page image, so its grey alone would
                    // be bytes on the card nothing can show yet.
                    if (levelName != "fit" && item.grey) {
                        level.greyPageImage?.let {
                            val zoomCls = if (levelName == "detail") SyncClass.GREY_ZOOM else SyncClass.ONE_TO_ONE
                            out.add(asset(item, page, itemIndex, pageIndex, zoomCls, it.assetId,
                                treeDir, rank = if (zoomCls == SyncClass.GREY_ZOOM) 0L else ZOOM_GREY_AFTER_TILES))
                        }
                    }
                }
                for ((codeIndex, code) in page.codes.withIndex()) {
                    val cls = if (code.verified) SyncClass.CODE else SyncClass.UNVERIFIED_CODE
                    out.add(asset(item, page, itemIndex, pageIndex, cls, code.assetId,
                        treeDir, rank = codeIndex.toLong()))
                }
            }
        }

        out.sortWith(compareBy({ it.cls.ordinal }, { it.order }, { it.key }))
        return out
    }

    /**
     * List pages and chunks, then the root last. The root goes last because the
     * device checks that every file it reaches is already on the card and answers
     * `ERR missing <id>` otherwise (firmware `MapTransferReceiver.cpp`, the
     * `ManifestInstallStatus::Missing` branch). Sent first, it would be refused
     * on every fresh card.
     */
    fun manifestAssets(files: WalletV3.Files): List<SyncAsset> {
        val out = ArrayList<SyncAsset>()
        var n = 0L
        fun add(key: String, relPath: String, bytes: ByteArray) {
            if (out.any { it.key == key }) return
            out.add(SyncAsset(key = key, itemId = null, pageId = null, cls = SyncClass.MANIFEST,
                relPath = relPath, bytes = bytes.size, sha256 = WalletFormat.sha256Hex(bytes),
                order = n++, inline = bytes))
        }
        for ((id, b) in files.lists) add(SyncAsset.LIST_PREFIX + id, WalletV3.listRelPath(id), b)
        for ((id, b) in files.chunks) add(SyncAsset.CHUNK_PREFIX + id, WalletV3.chunkRelPath(id), b)
        add(SyncAsset.ROOT_KEY, WalletV3.ROOT_REL_PATH, files.root)
        return out
    }

    /** FIT / DETAIL / ONE_TO_ONE from the level name. One place. */
    fun classOfLevel(levelName: String): SyncClass = when (levelName) {
        "fit" -> SyncClass.FIT
        "detail" -> SyncClass.DETAIL
        "one_to_one" -> SyncClass.ONE_TO_ONE
        else -> throw IllegalArgumentException("unknown level '$levelName'")
    }

    /** `wallet/<2 hex>/<16 hex>.dat`, relative to `/explorink`. */
    fun relPathOf(assetId: String): String =
        "$CARD_DIR/${WalletFormat.shardOf(assetId)}/$assetId.dat"

    /**
     * Only `.dat` is sent, never the `.rle` sidecar.
     *
     * Plan 3.1 wanted the sidecar on the BLE wire with the device expanding it.
     * **Nothing on the device knows the sidecar format** -- `EWRL` and `.rle`
     * appear nowhere in the firmware (checked across `src/` and `lib/` on the
     * wallet firmware branch, 2026-08-19), so a sidecar pushed to the card would
     * just sit there. And an encrypted tree ships no sidecars at all, because
     * ciphertext does not compress (`docs/wallet-format.md` section 12). Raw bytes
     * it is; bulk belongs on Wi-Fi, where the whole page is seconds either way.
     */
    private fun asset(
        item: WalletItem,
        page: WalletPage,
        itemIndex: Int,
        pageIndex: Int,
        cls: SyncClass,
        assetId: String,
        treeDir: File,
        rank: Long,
    ): SyncAsset {
        val f = File(File(treeDir, WalletFormat.shardOf(assetId)), "$assetId.dat")
        val bytes = if (f.isFile) f.readBytes() else ByteArray(0)
        return SyncAsset(
            key = assetId,
            itemId = item.id,
            pageId = page.id,
            cls = cls,
            relPath = relPathOf(assetId),
            bytes = bytes.size,
            sha256 = WalletFormat.sha256Hex(bytes),
            // item, then page, then the class's own rank. 1e9 / 1e6 keeps the three
            // fields apart for any wallet a phone can hold.
            order = itemIndex.toLong() * 1_000_000_000L + pageIndex.toLong() * 1_000_000L +
                (rank + 100_000L),
        )
    }
}
