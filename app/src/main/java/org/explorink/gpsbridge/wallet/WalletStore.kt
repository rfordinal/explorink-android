package org.explorink.gpsbridge.wallet

import java.io.File

/**
 * The phone-side wallet on disk.
 *
 * Persistence is a **JSON manifest plus a files directory, written atomically**
 * (temp file, then rename). No Room, no SQLite. Three reasons, in order:
 *
 *  - the manifest already IS the sync unit (`walletVersion` is monotone and the
 *    device compares it), so a database would be a second source of truth that
 *    has to be projected back into the very JSON the device reads;
 *  - the assets are big opaque blobs (48 KB a screen, ~1 MB an A4 page) and
 *    belong in files whatever the metadata store is;
 *  - the app has one dependency and no database (`android/README.md`), and a
 *    wallet of a few dozen items is a few hundred kB of JSON -- Room would buy
 *    migrations and queries nothing here needs.
 *
 * Layout:
 *
 *     <root>/state.json      app-private: sync state, source names
 *     <root>/wallet.key      the wrapped wallet key K, if this wallet is encrypted
 *     <root>/tree/           a wallet tree, exactly docs/wallet-format.md
 *       manifest.json        cleartext tree
 *       manifest.enc         encrypted tree (EWM1 v2), plus one manifest.bak
 *       <2 hex>/<16 hex>.dat
 *       <2 hex>/<16 hex>.rle cleartext trees only -- ciphertext does not compress
 *
 * `tree/` holds nothing of ours, so it can be pushed to the device (or pulled off
 * with `adb pull`) and diffed against a `tools/walletgen.py` run byte for byte.
 * That separation is what makes the parity claim checkable on a real device.
 *
 * Plain `java.io`, no Android types, so the whole store runs in a laptop unit test.
 */
class WalletStore(
    val root: File,
    val panelName: String = Panels.DEFAULT_NAME,
    /**
     * Where the wallet key K lives. [WalletKeyStore.None] means this phone writes a
     * **cleartext** tree, which the device then hides behind any `manifest.enc`
     * already on the card (`docs/wallet-plan.md` 7l).
     */
    val keys: WalletKeyStore = WalletKeyStore.None,
) {

    val treeDir: File get() = File(root, "tree")
    private val clearManifest: File get() = File(treeDir, WalletFormat.MANIFEST_CLEAR_NAME)
    private val encManifest: File get() = File(treeDir, WalletFormat.MANIFEST_ENC_NAME)
    private val bakManifest: File get() = File(treeDir, WalletFormat.MANIFEST_BAK_NAME)
    private val stateFile: File get() = File(root, "state.json")

    // --- encryption --------------------------------------------------------

    /** True when this store writes an encrypted tree: a key exists. */
    val encrypted: Boolean get() = keys.hasKey()

    /**
     * Encryption is **on by default** (brief section 16: no cleartext documents at
     * rest). Call this before writing an item; it creates the key on a wallet that has
     * no items yet and does nothing otherwise.
     *
     * It deliberately does **not** convert an existing cleartext wallet. Flipping the
     * flag would change every asset id (the recipe is crypto-scoped) while the assets
     * on disk stayed cleartext under their old ids, so the tree would be half of each.
     * Converting means re-importing, which needs source pages this app does not keep.
     * Returns true when the wallet will be written encrypted.
     */
    fun applyDefaultEncryption(): Boolean {
        if (keys === WalletKeyStore.None) return false
        return enableEncryption()
    }

    /** Which manifest the local tree actually carries right now. */
    fun treeKind(): ManifestKind = ManifestKind.of(clearManifest.isFile, encManifest.isFile)

    /** The manifest file this store writes. */
    val manifestFile: File get() = if (encrypted) encManifest else clearManifest

    /**
     * The cipher every asset goes through. One place, so nothing above can write half
     * an encrypted tree.
     */
    fun cipher(): AssetCipher =
        if (encrypted) Aes256CtrCipher(requireKey()) else AssetCipher.None

    /**
     * Opens this phone's stored files into what the sync channel sends: the device
     * seals what arrives and refuses an asset that is already encrypted
     * ([PlainOutbound], T-174).
     */
    fun plainOutbound(): PlainOutbound = PlainOutbound(cipher())

    private fun requireKey(): ByteArray = keys.loadKey()
        ?: throw IllegalStateException("this wallet is encrypted but its key is gone")

    /**
     * Turn encryption on for a wallet that has no items yet.
     *
     * **Refused once the tree holds an item**, and that is not laziness: the asset id
     * recipe is crypto-scoped (`docs/wallet-plan.md` 7f), so every asset would need a
     * new id and new ciphertext -- a full re-render from the source pages, which this
     * app does not keep (a share-target `Uri` is not persistable). The caller shows
     * that as "re-import these documents".
     */
    fun enableEncryption(): Boolean {
        if (encrypted) return true
        if (load().items.isNotEmpty()) return false
        keys.createKey()
        return true
    }

    // --- reading -----------------------------------------------------------

    /**
     * The wallet on disk, or an empty one. Never throws on a missing tree.
     *
     * It reads **the manifest this store writes**, not "whichever exists": an encrypted
     * store reads `manifest.enc` and a cleartext one reads `manifest.json`. Falling back
     * to the other kind would read a manifest whose assets this store cannot decrypt
     * (or can, but under different ids -- the recipe is crypto-scoped), and half a tree
     * is worse than none.
     *
     * The kinds cannot cross by accident: a key is only ever created for a wallet with
     * no items ([applyDefaultEncryption]), so a cleartext wallet never grows a key
     * underneath itself.
     *
     * On the **card** the rule is the other way round -- `manifest.enc` wins whenever it
     * exists, because that is what the firmware does. That asymmetry is the whole reason
     * [WalletManifestConflict] exists.
     */
    fun load(): Wallet {
        if (encrypted) {
            if (!encManifest.isFile) return Wallet.empty(panelName, encrypted = true)
            val plain = WalletCrypto.decryptManifest(requireKey(), encManifest.readBytes())
            return Wallet.fromManifestJson(plain.toString(Charsets.UTF_8))
        }
        if (!clearManifest.isFile) return Wallet.empty(panelName)
        return Wallet.fromManifestJson(clearManifest.readText(Charsets.UTF_8))
    }

    fun loadState(): WalletLocalState {
        if (!stateFile.isFile) return WalletLocalState()
        return try {
            WalletLocalState.fromJson(stateFile.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            // A damaged state file must never hide the wallet: the manifest is the
            // real data and every item falls back to "phone only".
            WalletLocalState()
        }
    }

    /**
     * The sync queue for [board], built from the tree and that board's own ledger.
     *
     * One place for every screen that shows states, so none of them reads another
     * board's confirmations. A wallet whose manifest files cannot be made
     * ([WalletV3.TooBig] -- only one written by an older build, since [write]
     * refuses it) gets an empty plan rather than a crash: nothing reads as on the
     * device, which is the truth, and the sync screen says why.
     */
    fun syncQueue(board: String?): WalletSyncQueue {
        val state = loadState()
        val key = board?.let { WalletLocalState.boardKey(it) }
        val ledger = state.ledgerOf(key)
        val plan = try {
            WalletSyncPlan.build(load(), treeDir)
        } catch (e: WalletV3.TooBig) {
            emptyList()
        }
        val wifi = if (key == null || key.startsWith(WalletSyncQueue.WIFI_BOARD_PREFIX)) emptySet()
            else state.wifiWritten()
        return WalletSyncQueue(plan, ledger.confirmed, ledger.errors, state.queued,
            state.fullQuality, key, wifi)
    }

    fun assetFile(assetId: String, ext: String): File =
        File(File(treeDir, WalletFormat.shardOf(assetId)), "$assetId.$ext")

    /** A sink that writes into this store's tree. */
    fun sink(): AssetSink = FileAssetSink(treeDir)

    /**
     * A sink for a new item's assets that stays outside the tree until [addItem]
     * takes the item. An import writes here, never through [sink].
     *
     * Why: an asset id names a place (`panel|scope|item|page|type|index|version`,
     * [WalletFormat.assetId]), not its bytes. A re-import under the same item id
     * writes the same file names as the document it replaces. Written straight into
     * the tree, a refused import ([WalletV3.TooBig]) had already overwritten the old
     * document's assets, and the old manifest still pointed at them (T-2124 app
     * review, 1). Staged, a refusal leaves every file in the tree untouched.
     *
     * One directory per import, `staging/<uuid>`. Two imports can run at once (a
     * rotation or a share intent starts a second Activity, and its own `busy` flag
     * knows nothing of the first), and a shared directory let the second wipe the
     * first's files mid-commit (T-2124 app review round 2, 3). A directory an
     * earlier killed import left behind is swept once it is an hour old: no live
     * import takes that long, and a younger one may still be running.
     */
    fun stagingSink(): StagingAssetSink {
        val parent = File(root, "staging")
        val cutoff = System.currentTimeMillis() - STALE_STAGING_MS
        parent.listFiles()?.forEach { if (it.lastModified() < cutoff) it.deleteRecursively() }
        return StagingAssetSink(File(parent, java.util.UUID.randomUUID().toString()))
    }

    /** A pipeline configured for this store: the right panel and the right cipher. */
    fun pipeline(
        grey: Boolean = false,
        tiles: Boolean = false,
        tone: WalletPipeline.Tone = WalletPipeline.Tone.DOCUMENT,
        /**
         * The panel to dither for. Decided at import ([WalletPanelChoice]) because
         * the assets cannot be re-rendered later: no source pages are kept.
         */
        panel: PanelProfile = Panels.byName(panelName),
    ): WalletPipeline =
        WalletPipeline(panel, pageImage = true, tiles = tiles,
            grey = grey, tone = tone, cipher = cipher())

    // --- writing -----------------------------------------------------------

    /**
     * Add (or replace) an item and bump `walletVersion`.
     *
     * Replace, not refuse, when the id is already there: an item id is
     * `sha256(title | source names)`, so re-importing the same pictures under the
     * same title is the same document. The laptop generator refuses instead
     * (`--append` is a one-shot command); an app that refused would leave the rider
     * with no way to redo a failed import. The replaced item keeps its position.
     */
    fun addItem(
        item: WalletItem,
        sourceNames: List<String> = emptyList(),
        /**
         * The panel [item] was rendered for. Null keeps whatever the wallet has
         * (every caller before T-185). An empty wallet takes it; a wallet that
         * already holds documents must already be this panel, or nothing is
         * written -- see [resequence].
         */
        panel: PanelProfile? = null,
        /**
         * Where [item]'s assets were written, when they were staged
         * ([stagingSink]). Null means they are already in the tree (tests, and any
         * caller that wrote through [sink]).
         */
        staged: StagingAssetSink? = null,
    ): Wallet = synchronized(WRITE_LOCK) {
        // Load, change, write, garbage pass: every mutator holds the one lock.
        // Two interleaved lost a document, and a delete's garbage pass built
        // before an import wrote deleted the import's fresh assets.
        val current = load()
        val items = ArrayList(current.items)
        val at = items.indexOfFirst { it.id == item.id }
        // A replaced document is the only one there, so the wallet is free to change
        // panel under it: nothing else was dithered for the old one.
        val base = if (at >= 0 && items.size == 1) current.copy(items = emptyList()) else current
        if (at >= 0) items[at] = item.copy(sortOrder = at) else items.add(item)
        val next: Wallet
        val files: WalletV3.Files
        try {
            next = resequence(base, items, panel)
            // Checked before any staged asset reaches the tree, so a refusal leaves
            // the document it would replace byte-identical (T-2124 app review, 1).
            files = WalletV3.split(next)
            // From here until write() the tree holds the new bytes under the old
            // manifest. A kill in that window shows the re-imported document's new
            // pages under its old entry until the next import or garbage pass;
            // nothing is lost and no other document is touched (round 2, 4).
            staged?.commitInto(treeDir)
        } catch (e: WalletV3.TooBig) {
            // Assets written straight into the tree by a caller that did not stage
            // are referenced by nothing now, so they go.
            collectGarbage(current)
            throw e
        } finally {
            staged?.discard()
        }
        write(next, files)
        val state = loadState()
        val sources = LinkedHashMap(state.sourceNames)
        if (sourceNames.isNotEmpty()) sources[item.id] = sourceNames
        // Nothing is reset here, on purpose. A re-render keeps the same asset ids
        // (the recipe has no content in it) and produces different BYTES, and the
        // ledger keys a confirmation to its sha256 -- so every changed asset is
        // pending again by arithmetic, and every unchanged one stays confirmed.
        // That is delta sync (brief section 40) falling out instead of being
        // computed, and it is why there is no per-item state to invalidate.
        writeState(state.copy(sourceNames = sources))
        collectGarbage(next)
        return next
    }

    /** Delete an item, its assets and its state. Bumps `walletVersion`. */
    fun deleteItem(itemId: String): Wallet = synchronized(WRITE_LOCK) {
        val current = load()
        val items = current.items.filter { it.id != itemId }
        if (items.size == current.items.size) return current
        val next = resequence(current, items)
        write(next)
        val state = loadState()
        // The item's confirmations go with it: those asset ids are gone from the
        // manifest, and a ledger entry for a file nobody references is just a leak
        // that grows every time a document is replaced.
        val gone = current.item(itemId)?.let { item ->
            Wallet(current.formatVersion, current.walletVersion, current.panelName,
                listOf(item), panelSpec = current.panelSpec).assetIds().toSet()
        } ?: emptySet()
        writeState(state.filterLedgers { it !in gone }.copy(
            queued = state.queued - itemId,
            fullQuality = state.fullQuality - itemId,
            sourceNames = state.sourceNames.filterKeys { it != itemId }))
        collectGarbage(next)
        return next
    }

    /**
     * Move an item by [delta] places. Deletion and reordering live on the phone
     * because the device is deliberately read-only (brief section 21).
     */
    fun moveItem(itemId: String, delta: Int): Wallet = synchronized(WRITE_LOCK) {
        val current = load()
        val items = ArrayList(current.items)
        val at = items.indexOfFirst { it.id == itemId }
        if (at < 0) return current
        val to = at + delta
        if (to < 0 || to >= items.size) return current
        val moved = items.removeAt(at)
        items.add(to, moved)
        val next = resequence(current, items)
        write(next)
        return next
    }

    /** Ask for (or stop asking for) this item's 1:1 level. */
    fun setFullQuality(itemId: String, full: Boolean) {
        val cur = loadState()
        writeState(cur.copy(
            queued = if (full) cur.queued + itemId else cur.queued,
            fullQuality = if (full) cur.fullQuality + itemId else cur.fullQuality - itemId))
    }

    /**
     * Persist the queue's ledger, under the queue's own board. Called after every
     * device confirmation.
     *
     * List pages and chunks the plan no longer has are dropped: their names are
     * content hashes, so every edit retires some, and a ledger entry for a name
     * no wallet will ever send again is a leak.
     */
    fun saveSyncState(queue: WalletSyncQueue) {
        val cur = loadState()
        val live = queue.plan.mapTo(HashSet()) { it.key }
        // An empty plan is a wallet that cannot split (WalletV3.TooBig), not a
        // wallet with no list files: pruning against it would wipe every list and
        // chunk confirmation this board has (T-2124 app review, 5). The real
        // pruning, for every board, happens in [write].
        fun keep(k: String) = !SyncAsset.isListOrChunkKey(k) || live.isEmpty() || k in live
        val withIntent = cur.copy(
            queued = LinkedHashSet(queue.queuedItems),
            fullQuality = LinkedHashSet(queue.fullQualityItems))
        writeState(withIntent.withLedger(queue.board, BoardLedger(
            LinkedHashMap(queue.confirmed.filterKeys(::keep)),
            LinkedHashMap(queue.errors.filterKeys(::keep)))))
    }

    fun setQueued(itemId: String, queued: Boolean) {
        val cur = loadState()
        writeState(cur.copy(
            queued = if (queued) cur.queued + itemId else cur.queued - itemId))
    }

    fun queueAll() {
        val cur = loadState()
        writeState(cur.copy(queued = load().items.map { it.id }.toSet()))
    }

    /**
     * Flip a document's `grey` flag. Bumps `walletVersion`.
     *
     * This is the cheap half of the per-document grey toggle: turning grey off
     * leaves the grey assets on the card and only stops the device using them
     * (an absent or false flag means no grey), so the whole change is **the
     * manifest** -- one small file, brief section 40's own example of a metadata
     * change that must not re-upload image data.
     *
     * Turning grey **on** for a document that has no grey assets is refused: the
     * assets are built from the source pages at import time and the phone does not
     * keep the originals (a share-target Uri is not persistable). The caller shows
     * that as "re-import this document as grey".
     */
    /**
     * Rename a document. **The manifest and nothing else.**
     *
     * Safe because the item id is *stored*, not derived: `WalletFormat.itemIdFor` runs
     * once at import (`WalletImporter`), and every asset id is built from that stored id.
     * So a rename leaves every asset and every confirmation alone, and the only file that
     * changes is the manifest -- brief section 40's own example of a metadata change that
     * must not re-upload image data.
     *
     * Returns the wallet unchanged when the id is unknown, when the name is blank, or
     * when it is the name the document already has: a write would bump `walletVersion`
     * and make the card stale for nothing.
     */
    fun rename(itemId: String, title: String): Wallet = synchronized(WRITE_LOCK) {
        val current = load()
        val at = current.items.indexOfFirst { it.id == itemId }
        if (at < 0) return current
        val clean = clampTitle(title)
        if (clean.isEmpty() || clean == current.items[at].title) return current
        val items = ArrayList(current.items)
        items[at] = items[at].copy(title = clean)
        val next = resequence(current, items)
        write(next)
        return next
    }

    /**
     * Trim, and cut to [WalletFormat.TITLE_MAX_BYTES] on a codepoint boundary.
     *
     * The cap is not arbitrary and not about this file: the binary index that replaces
     * the JSON manifest stores the title in a fixed 48-byte field
     * (`docs/wallet-index-v2.md`). Capping now means a name that fits today still fits
     * after that format lands, instead of being silently shortened then.
     */
    private fun clampTitle(raw: String): String {
        val t = raw.trim()
        var bytes = t.toByteArray(Charsets.UTF_8)
        if (bytes.size <= WalletFormat.TITLE_MAX_BYTES) return t
        var end = t.length
        while (end > 0) {
            end--
            if (Character.isLowSurrogate(t[end])) continue
            val cut = t.substring(0, end).trim()
            if (cut.toByteArray(Charsets.UTF_8).size <= WalletFormat.TITLE_MAX_BYTES) return cut
        }
        return ""
    }

    fun setGrey(itemId: String, grey: Boolean): Wallet = synchronized(WRITE_LOCK) {
        val current = load()
        val at = current.items.indexOfFirst { it.id == itemId }
        if (at < 0) return current
        val item = current.items[at]
        if (item.grey == grey) return current
        if (grey && !hasGreyAssets(item)) return current
        val items = ArrayList(current.items)
        items[at] = item.copy(grey = grey)
        val next = resequence(current, items)
        write(next)
        return next
    }

    /** Does this item carry the two grey assets on every level of every page? */
    fun hasGreyAssets(item: WalletItem): Boolean = item.pages.isNotEmpty() &&
        item.pages.all { p ->
            p.levels.isNotEmpty() &&
                p.levels.values.all { it.greyPlanes != null && it.greyPageImage != null }
        }

    /**
     * `sortOrder` is the item's index at write time, and `walletVersion` increments
     * on **every** write to the tree, monotone (brief section 54).
     */
    private fun resequence(current: Wallet, items: List<WalletItem>, panel: PanelProfile? = null): Wallet {
        // **One panel per wallet** (`docs/wallet-format.md`, section 1). An empty
        // wallet takes the panel it is handed; a wallet with documents keeps its own,
        // and a document dithered for another one is refused here rather than written
        // beside them -- the manifest would then name one panel and hold assets for
        // two, and the device would refuse half the wallet with no way to tell which.
        // The screens check first (WalletPanelChoice); this is the floor under them.
        val takeNew = panel != null && current.items.isEmpty()
        if (panel != null && !takeNew && !current.panel.sameGeometry(panel)) {
            throw IllegalStateException("this wallet is built for a ${current.panel.sizeLabel} " +
                "screen, not ${panel.sizeLabel}")
        }
        val name = if (takeNew) panel!!.name else current.panelName.ifEmpty { panelName }
        val spec = if (takeNew) panel!!.takeIf { Panels.known(it.name) !== it } else current.panelSpec
        return Wallet(
            formatVersion = WalletFormat.MANIFEST_FORMAT_VERSION,
            walletVersion = current.walletVersion + 1,
            panelName = name,
            items = items.mapIndexed { i, it -> it.copy(sortOrder = i) },
            crypto = if (encrypted) WalletCrypto.descriptor() else null,
            panelSpec = spec,
        )
    }

    /**
     * Write the manifest. Atomic either way. Refused, with nothing written, when the
     * wallet would not fit the device's manifest v3 files.
     *
     * An encrypted tree keeps **one backup** of the previous good `manifest.enc`
     * (`manifest.bak`, brief section 32's cheap half) and carries **no** cleartext
     * copy -- a stale `manifest.json` left beside it is exactly the file that makes a
     * later cleartext sync look like it worked. So it is deleted here, on our own
     * phone. Nothing is ever deleted from the **card**: that is the rider's call
     * ([WalletManifestConflict]).
     */
    private fun write(wallet: Wallet, files: WalletV3.Files = WalletV3.split(wallet)) {
        // The device reads its list one file of at most 8 KB at a time, and one
        // page or one list entry cannot be split across two. So the budget is
        // enforced here, where content changes, and never first discovered by the
        // device mid-sync (`docs/tasks/T-2124.md`, "Size budget is enforced where
        // content changes"). Throws [WalletV3.TooBig] before a byte is written; the
        // caller tells the rider. Every edit goes through here: import, delete,
        // reorder, rename, grey. The default argument is that check.
        treeDir.mkdirs()
        val plain = wallet.toManifestJson().toByteArray(Charsets.UTF_8)
        if (!encrypted) {
            writeAtomic(clearManifest, plain)
        } else {
            if (encManifest.isFile) encManifest.copyTo(bakManifest, overwrite = true)
            writeAtomic(encManifest,
                WalletCrypto.encryptManifest(requireKey(), plain, wallet.walletVersion))
            if (clearManifest.isFile) clearManifest.delete()
        }
        pruneListLedgers(files)
    }

    /**
     * Drop every board's confirmations of list pages and chunks the wallet no
     * longer has. Their names are content hashes, so every edit retires some.
     *
     * Here, where the content changes, and for **every** board: pruning only when a
     * board synced left the other boards' ledgers growing, and pruning against a
     * sync plan wiped them all when the plan was empty (T-2124 app review, 5).
     * [files] comes from a split that succeeded, so a wallet that cannot split
     * never reaches this.
     */
    private fun pruneListLedgers(files: WalletV3.Files) {
        val live = HashSet<String>()
        for ((id, _) in files.lists) live.add(SyncAsset.LIST_PREFIX + id)
        for ((id, _) in files.chunks) live.add(SyncAsset.CHUNK_PREFIX + id)
        val cur = loadState()
        val next = cur.filterLedgers { !SyncAsset.isListOrChunkKey(it) || it in live }
        if (next != cur) writeState(next)
    }

    private fun writeState(state: WalletLocalState) {
        root.mkdirs()
        writeAtomic(stateFile, state.toJson().toByteArray(Charsets.UTF_8))
    }

    /**
     * Delete asset files no item references any more, then prune empty shards. Run
     * after every removal: an orphaned 48 KB screen is invisible and permanent
     * otherwise.
     */
    private fun collectGarbage(wallet: Wallet) {
        val live = wallet.assetIds().toHashSet()
        val shards = treeDir.listFiles() ?: return
        for (shard in shards) {
            if (!shard.isDirectory || shard.name.length != 2) continue
            val files = shard.listFiles() ?: continue
            for (f in files) {
                val id = f.name.substringBeforeLast('.')
                if (id !in live) f.delete()
            }
            if ((shard.listFiles()?.size ?: 0) == 0) shard.delete()
        }
    }

    companion object {
        /** One per process: every store over the same files shares it. */
        private val WRITE_LOCK = Any()

        /** A staging directory older than this belongs to no live import. */
        private const val STALE_STAGING_MS = 60L * 60 * 1000

        /**
         * Atomic write: a `.part` file, flushed to the platter, then renamed over
         * the target. A kill in the middle leaves either the old file or the new
         * one, never half of the manifest.
         */
        fun writeAtomic(target: File, bytes: ByteArray) {
            target.parentFile?.mkdirs()
            val part = File(target.parentFile, target.name + ".part")
            java.io.FileOutputStream(part).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (!part.renameTo(target)) {
                // Windows-style rename-over-existing failure; on Android and Linux
                // rename(2) replaces, so this is the belt to the braces.
                target.delete()
                if (!part.renameTo(target)) throw java.io.IOException("cannot replace $target")
            }
        }
    }
}

/**
 * Writes assets into a wallet tree: `<shard>/<assetId>.dat`, and `.rle` only when the
 * cipher produced one. A stale sidecar from a previous cleartext build of the same id
 * is removed rather than left to rot beside ciphertext.
 */
class FileAssetSink(private val treeDir: File) : AssetSink {
    override fun write(assetId: String, dat: ByteArray, rle: ByteArray?) {
        val shard = File(treeDir, WalletFormat.shardOf(assetId))
        shard.mkdirs()
        WalletStore.writeAtomic(File(shard, "$assetId.dat"), dat)
        val side = File(shard, "$assetId.rle")
        if (rle != null) WalletStore.writeAtomic(side, rle) else side.delete()
    }
}

/**
 * Writes assets into a staging directory laid out like a tree, then moves them
 * into the real tree once the store has accepted the item ([WalletStore.stagingSink]).
 */
class StagingAssetSink(private val dir: File) : AssetSink {
    private val inner = FileAssetSink(dir)

    /** Asset id to "wrote a sidecar", so [commitInto] can drop a stale one. */
    private val written = LinkedHashMap<String, Boolean>()

    override fun write(assetId: String, dat: ByteArray, rle: ByteArray?) {
        inner.write(assetId, dat, rle)
        // The stale sweep reads this directory's time, and files land in shard
        // subdirectories, which do not move it: a long import must look alive.
        dir.setLastModified(System.currentTimeMillis())
        written[assetId] = rle != null
    }

    /**
     * Move every staged file into [treeDir]. A rename inside one filesystem, so
     * each file is replaced whole. A cleartext sidecar left in the tree under an id
     * now written without one goes, the same rule [FileAssetSink] keeps.
     */
    fun commitInto(treeDir: File) {
        for ((id, hasRle) in written) {
            val shard = WalletFormat.shardOf(id)
            val to = File(treeDir, shard)
            to.mkdirs()
            move(File(File(dir, shard), "$id.dat"), File(to, "$id.dat"))
            val side = File(to, "$id.rle")
            if (hasRle) move(File(File(dir, shard), "$id.rle"), side) else side.delete()
        }
        written.clear()
    }

    /** Throw away whatever was staged and not committed. */
    fun discard() {
        written.clear()
        dir.deleteRecursively()
    }

    private fun move(from: File, to: File) {
        // A staged file that is not there must not cost the tree's copy.
        if (!from.isFile) throw java.io.IOException("staged file gone: $from")
        if (from.renameTo(to)) return
        to.delete()
        if (!from.renameTo(to)) throw java.io.IOException("cannot move $from to $to")
    }
}

/** Keeps every asset in memory. For tests and for a dry run. */
class MemoryAssetSink : AssetSink {
    val dat = LinkedHashMap<String, ByteArray>()
    val rle = LinkedHashMap<String, ByteArray>()
    override fun write(assetId: String, dat: ByteArray, rle: ByteArray?) {
        this.dat[assetId] = dat
        if (rle != null) this.rle[assetId] = rle else this.rle.remove(assetId)
    }
}
