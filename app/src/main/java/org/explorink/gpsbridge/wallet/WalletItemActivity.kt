package org.explorink.gpsbridge.wallet

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.widget.EditText
import android.widget.ImageButton
import android.widget.Toast
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import org.explorink.gpsbridge.R

/**
 * One item: what was rendered for it, and the only place it can be deleted.
 *
 * It shows the numbers a rider or a maintainer actually needs to trust the
 * import -- pages, the tile grid per zoom level, the page-image geometry, asset
 * ids, bytes -- because nothing on the device can show them: the panel is a
 * read-only viewer (brief section 21) and its screen is 480 px wide.
 *
 * No thumbnail. Rendering a preview would mean keeping a colour copy of a
 * personal document around, and the assets themselves are 1bpp panel-native
 * bytes -- unrotating one for a preview is device work, not phone work. A later
 * phase can add it from the FIT asset if it turns out to be wanted.
 */
class WalletItemActivity : Activity() {

    companion object {
        const val EXTRA_ITEM_ID = "itemId"
    }

    private val store: WalletStore by lazy { WalletImporter.store(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_wallet_item)
        findViewById<ImageButton>(R.id.btnItemBack).setOnClickListener { finish() }
        // Technical details start closed; the chevron turns down when open, the
        // spec's disclosure affordance.
        findViewById<View>(R.id.itemTechToggle).setOnClickListener {
            val body = findViewById<TextView>(R.id.tvItemBody)
            val open = body.visibility != View.VISIBLE
            body.visibility = if (open) View.VISIBLE else View.GONE
            findViewById<ImageView>(R.id.ivItemTechChevron).rotation = if (open) 90f else 0f
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        loadedWallet = null
        render()
        main.removeCallbacks(tick)
        tick.run()
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(tick)
    }

    private var loadedWallet: Wallet? = null

    private val main = Handler(Looper.getMainLooper())

    /** 1 Hz while a sync runs, and not a beat otherwise. Same as WalletActivity. */
    private val tick = object : Runnable {
        override fun run() {
            if (WalletSyncSession.queue != null) {
                render()
                main.postDelayed(this, 1000L)
            }
        }
    }

    private fun render() {
        val itemId = intent.getStringExtra(EXTRA_ITEM_ID)
        // Cached between ticks: this screen also redraws at 1 Hz while a sync runs, and
        // store.load() decrypts and parses the whole manifest on the main thread, which
        // is where the BLE transport's callbacks land too.
        val wallet = loadedWallet ?: store.load().also { loadedWallet = it }
        val item = itemId?.let { wallet.item(it) }
        val tvTitle = findViewById<TextView>(R.id.tvItemTitle)
        val tvStatus = findViewById<TextView>(R.id.tvItemStatus)
        val btnDelete = findViewById<Button>(R.id.btnItemDelete)

        if (item == null) {
            tvTitle.setText(R.string.item_gone_title)
            tvStatus.setText(R.string.item_gone_body)
            findViewById<LinearLayout>(R.id.itemCodes).removeAllViews()
            for (id in intArrayOf(R.id.btnItemSend, R.id.btnItemUnqueue, R.id.btnItemFull,
                    R.id.btnItemGrey, R.id.btnItemRename, R.id.btnItemUp, R.id.btnItemDown)) {
                findViewById<Button>(id).isEnabled = false
            }
            btnDelete.isEnabled = false
            return
        }

        tvTitle.text = item.title
        val st = syncStatus(item.id)
        findViewById<TextView>(R.id.tvItemMeta).text = WalletBadge.meta(this, item)
        WalletBadge.apply(findViewById(R.id.tvItemBadge), st)
        tvStatus.text = statusText(item, st)
        findViewById<TextView>(R.id.tvItemBody).text = describe(item, st)
        renderProgress(st)
        renderSend(item, st)
        renderGrey(item)
        renderFullQuality(item, st)
        renderRename(item)
        renderMove(wallet, item)
        renderCodes(item)
        btnDelete.isEnabled = true
        btnDelete.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.wallet_delete_title, item.title))
                .setMessage(getString(R.string.item_delete_message))
                .setPositiveButton(R.string.wallet_delete_yes) { _, _ ->
                    if (edited { store.deleteItem(item.id) }) finish()
                }
                .setNegativeButton(R.string.wallet_delete_no, null)
                .show()
        }
    }

    /**
     * Where the document stands, as a sentence a rider reads. One sentence per
     * [SyncState], plus the two facts the badge cannot carry: full resolution held
     * back on purpose, and the wallet index still owed (importing anything rewrites
     * it, and the device reads the index, so a document whose own pages are all on
     * the card is still not findable until it goes).
     */
    private fun statusText(item: WalletItem, st: WalletSyncQueue.ItemStatus): String {
        val sb = StringBuilder(getString(when (st.state) {
            SyncState.LOCAL_ONLY -> R.string.item_status_local
            SyncState.QUEUED -> R.string.item_status_queued
            SyncState.SYNCING -> R.string.item_status_syncing
            SyncState.USABLE_ON_DEVICE -> R.string.item_status_usable
            SyncState.FULL_QUALITY_SYNCING -> R.string.item_status_improving
            SyncState.FULLY_SYNCED -> R.string.item_status_done
            SyncState.ERROR ->
                if (st.usable) R.string.item_status_error_usable else R.string.item_status_error
        }))
        if (st.state == SyncState.USABLE_ON_DEVICE && item.id !in store.loadState().fullQuality) {
            // A grey document also holds its zoom grey back (SyncClass.GREY_ZOOM), and
            // without it the device turns the photo black and white the moment the
            // rider zooms in: said here, never left for the rider to discover (T-196).
            sb.append(' ').append(getString(
                if (item.grey && store.hasGreyAssets(item)) R.string.item_status_full_held_grey
                else R.string.item_status_full_held))
        }
        if (!st.manifestConfirmed && st.assets > 0 && st.confirmedAssets == st.assets) {
            sb.append(' ').append(getString(R.string.item_status_index_pending))
        }
        return sb.toString()
    }

    /** Determinate progress, only while this document is actually being sent. */
    private fun renderProgress(st: WalletSyncQueue.ItemStatus) {
        val box = findViewById<View>(R.id.itemProgress)
        val sending = st.state == SyncState.SYNCING || st.state == SyncState.FULL_QUALITY_SYNCING
        box.visibility = if (sending) View.VISIBLE else View.GONE
        if (!sending) return
        val bar = findViewById<ProgressBar>(R.id.barItemSync)
        bar.max = 1000
        bar.progress = (st.fraction * 1000).toInt()
        findViewById<TextView>(R.id.tvItemProgress).text = getString(R.string.item_progress,
            bytes((st.confirmedBytes + st.inFlightBytes).coerceAtMost(st.totalBytes)),
            bytes(st.totalBytes))
    }

    /**
     * The one primary: put this document on the device. It queues the document and
     * opens Sync, because sending is a transport choice the rider makes there. Once
     * queued, a secondary takes it back out; once fully on the device, neither shows.
     */
    private fun renderSend(item: WalletItem, st: WalletSyncQueue.ItemStatus) {
        val queued = item.id in (WalletSyncSession.queue?.queuedItems ?: store.loadState().queued)
        val send = findViewById<Button>(R.id.btnItemSend)
        val unqueue = findViewById<Button>(R.id.btnItemUnqueue)
        send.visibility = if (!queued && !st.state.isFullySynced) View.VISIBLE else View.GONE
        unqueue.visibility = if (queued && !st.state.isFullySynced) View.VISIBLE else View.GONE
        send.isEnabled = true
        unqueue.isEnabled = true
        send.setOnClickListener {
            store.setQueued(item.id, true)
            startActivity(Intent(this, WalletSyncActivity::class.java))
        }
        unqueue.setOnClickListener {
            store.setQueued(item.id, false)
            render()
        }
    }

    /**
     * Reorder, here rather than on the list row: it rewrites the manifest and
     * nothing else, so the wallet index is pending again afterwards (brief section
     * 40) and the status sentence says so.
     */
    private fun renderMove(wallet: Wallet, item: WalletItem) {
        val at = wallet.items.indexOfFirst { it.id == item.id }
        val up = findViewById<Button>(R.id.btnItemUp)
        val down = findViewById<Button>(R.id.btnItemDown)
        // Invisible, not disabled: a disabled quiet button draws the disabled outline,
        // which turned "Move up" on the first document into the loudest control in the
        // row (seen on the S10). INVISIBLE keeps the other two where they were.
        up.visibility = if (at > 0) View.VISIBLE else View.INVISIBLE
        down.visibility = if (at >= 0 && at < wallet.items.size - 1) View.VISIBLE else View.INVISIBLE
        up.setOnClickListener { move(item.id, -1) }
        down.setOnClickListener { move(item.id, 1) }
    }

    private fun move(itemId: String, delta: Int) {
        edited { store.moveItem(itemId, delta) }
        loadedWallet = null
        render()
    }

    /**
     * One button per machine-readable code, because a code is the one asset a
     * rider will want to LOOK at before the device has it: it either scans or it
     * does not. Tapping opens it full screen ([WalletCodeActivity]).
     *
     * An unverified code says so on its own button. `verified` means the stored
     * asset decoded back (`docs/wallet-format.md` section 10) and nothing else, so
     * a false here is the difference between "a picture of a code" and "a code".
     */
    private fun renderCodes(item: WalletItem) {
        val box = findViewById<LinearLayout>(R.id.itemCodes)
        box.removeAllViews()
        for (page in item.pages) {
            for (code in page.codes) {
                box.addView(Button(this, null, 0, R.style.AppButton).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = (8 * resources.displayMetrics.density).toInt()
                    }
                    text = getString(
                        if (code.verified) R.string.item_code_button
                        else R.string.item_code_button_unverified,
                        WalletBadge.symbology(code.symbology))
                    setOnClickListener {
                        startActivity(Intent(this@WalletItemActivity, WalletCodeActivity::class.java)
                            .putExtra(WalletCodeActivity.EXTRA_ITEM_ID, item.id)
                            .putExtra(WalletCodeActivity.EXTRA_CODE_ID, code.id))
                    }
                })
            }
        }
    }

    /**
     * The item's state, derived from the ledger the same way the list and the sync
     * screen derive it -- one derivation, so the three screens cannot disagree.
     *
     * Synchronous here, unlike the list: one item screen is one plan build, and the
     * rider has just tapped a row.
     */
    /**
     * Where this document stands. The **running** sync is preferred over a queue rebuilt
     * from disk: only the live one knows about bytes on the wire, and the rebuilt one
     * shows a transfer in progress as a frozen count.
     */
    private fun syncStatus(itemId: String): WalletSyncQueue.ItemStatus {
        WalletSyncSession.queue?.let { return it.statusOf(itemId) }
        // No bridge on this screen, so the board last synced (WalletLocalState.boardFor).
        return store.syncQueue(store.loadState().lastBoard).statusOf(itemId)
    }

    /**
     * The per-document grey toggle (`docs/wallet-plan.md` 7k).
     *
     * Flipping the flag rewrites **the manifest and nothing else**, so the whole
     * cost of the change is one small upload -- brief section 40's own example. The
     * grey assets stay on the card either way; an absent or false flag simply stops
     * the device using them.
     *
     * Turning grey **on** needs those assets to exist, and they are built at import
     * from the source pages, which the phone does not keep. So a 1bpp document says
     * what to do instead rather than offering a button that would silently mark a
     * document grey with no planes to draw -- which on the device is a page of
     * present-but-zero geometry and a silently declined grey path, the exact bug
     * that cost a hardware session.
     */
    /**
     * The full-resolution request.
     *
     * The 1:1 level is 713 kB of a 2.8 MB grey A4 document and it is read only when the
     * rider zooms all the way in, so it is held back until asked for. The button says
     * what it costs, because over Bluetooth that is two minutes and the rider is the one
     * who waits.
     */
    /**
     * Rename, because the name a document was imported under is a filename, not a name.
     *
     * `20260819_083639` says nothing at a petrol stop; "Boarding pass" does. It costs one
     * manifest upload and touches no image data ([WalletStore.rename]), so it is cheap
     * enough to do on a whim -- but it does make the card stale until the next sync, and
     * the row says so afterwards.
     */
    private fun renderRename(item: WalletItem) {
        val btn = findViewById<Button>(R.id.btnItemRename)
        btn.setText(R.string.item_rename)
        btn.setOnClickListener {
            val input = EditText(this).apply {
                setText(item.title)
                setSelection(text.length)
            }
            AlertDialog.Builder(this)
                .setTitle(R.string.item_rename_title)
                .setMessage(getString(R.string.item_rename_message, WalletFormat.TITLE_MAX_BYTES))
                .setView(input)
                .setPositiveButton(R.string.item_rename_title) { _, _ ->
                    val wanted = input.text.toString()
                    val before = item.title
                    var renamed: Wallet? = null
                    if (!edited { renamed = store.rename(item.id, wanted) }) return@setPositiveButton
                    val after = renamed!!.items.firstOrNull { it.id == item.id }?.title
                    loadedWallet = null
                    render()
                    if (after == before) {
                        Toast.makeText(this, R.string.item_rename_not_renamed,
                            Toast.LENGTH_SHORT).show()
                    } else if (after != wanted.trim()) {
                        // Said out loud rather than silently: the rider typed something
                        // longer than the field holds.
                        Toast.makeText(this, getString(R.string.item_rename_cut, after), Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun renderFullQuality(item: WalletItem, sync: WalletSyncQueue.ItemStatus) {
        val btn = findViewById<Button>(R.id.btnItemFull)
        val state = store.loadState()
        val asked = item.id in state.fullQuality
        val pending = WalletSyncSession.queue?.deferredBytes(item.id)
            ?: store.syncQueue(state.lastBoard).deferredBytes(item.id)
        btn.text = when {
            asked && pending > 0L -> getString(R.string.item_full_asked_pending, bytes(pending))
            asked -> getString(R.string.item_full_asked)
            pending == 0L -> getString(R.string.item_full_already)
            else -> getString(R.string.item_full_send, bytes(pending))
        }
        btn.isEnabled = !asked && pending > 0L
        btn.setOnClickListener {
            store.setFullQuality(item.id, true)
            render()
        }
    }

    private fun bytes(n: Long): String = WalletBadge.bytes(n)

    /**
     * Run one wallet edit. False, with the rider told why, when the store refused it
     * because a page or a list entry would not fit the device's 8 KB list files
     * ([WalletStore.write]); the tree and the state are as they were.
     */
    private fun edited(edit: () -> Unit): Boolean = try {
        edit()
        true
    } catch (e: WalletV3.TooBig) {
        Toast.makeText(this, R.string.wallet_too_big, Toast.LENGTH_LONG).show()
        false
    }

    private fun renderGrey(item: WalletItem) {
        val btn = findViewById<Button>(R.id.btnItemGrey)
        val has = store.hasGreyAssets(item)
        btn.isEnabled = has
        btn.text = when {
            !has -> getString(R.string.item_grey_not_built)
            item.grey -> getString(R.string.item_grey_on)
            else -> getString(R.string.item_grey_off)
        }
        btn.setOnClickListener {
            edited { store.setGrey(item.id, !item.grey) }
            render()
        }
    }

    private fun describe(item: WalletItem, sync: WalletSyncQueue.ItemStatus): String {
        val sb = StringBuilder()
        sb.append("id          ").append(item.id).append('\n')
        sb.append("created     ").append(item.createdAt).append('\n')
        sb.append("order       ").append(item.sortOrder).append('\n')
        sb.append("sync        ").append(sync.state.label())
            .append("  ").append(sync.confirmedAssets).append('/').append(sync.assets)
            .append(" assets confirmed by the device")
        if (sync.failedAssets > 0) sb.append(", ").append(sync.failedAssets).append(" failed")
        sb.append('\n')
        sb.append("grey        ").append(if (item.grey) "yes" else "no").append('\n')
        sb.append("pages       ").append(item.pageCount).append('\n')
        sb.append("assets      ").append(item.assetCount).append('\n')
        sb.append("raw bytes   ").append(item.rawBytes).append('\n')
        for (page in item.pages) {
            sb.append('\n').append("page ").append(page.id)
                .append("  paper ").append(page.paper).append('\n')
            for (name in WalletFormat.LEVELS) {
                val level = page.levels[name] ?: continue
                sb.append("  ").append(name.padEnd(11))
                    .append(level.cols).append('x').append(level.rows)
                    .append(" tiles, focal (").append(level.defaultTileX)
                    .append(',').append(level.defaultTileY).append(')')
                    .append(", ").append(level.assets.size).append(" assets\n")
                val pi = level.pageImage
                if (pi != null) {
                    sb.append("             page image ")
                        .append(pi.nativeWidth).append('x').append(pi.nativeHeight)
                        .append(", ").append(pi.rowBytes).append(" B/row, step ")
                        .append(pi.windowStepX).append('/').append(pi.windowStepY)
                        .append(", focal ").append(pi.focalX).append('/').append(pi.focalY)
                        .append('\n')
                    sb.append("             ").append(pi.assetId)
                        .append("  ").append(pi.rawLen).append(" B raw, ")
                        .append(pi.rleLen).append(" B rle\n")
                }
                // A grey document's two extra assets per level. Shown because "grey
                // yes" alone does not say whether the planes are actually there, and
                // a missing plane set is a silently declined grey path on the device.
                level.greyPageImage?.let {
                    sb.append("             grey page ").append(it.assetId)
                        .append("  2bpp, ").append(it.rawLen).append(" B raw, ")
                        .append(it.rleLen).append(" B rle\n")
                }
                level.greyPlanes?.let {
                    sb.append("             grey planes ").append(it.assetId)
                        .append("  ").append(Json.asInt(it.fields["planeBandCount"]))
                        .append(" bands of ").append(Json.asInt(it.fields["planeBandRows"]))
                        .append(" rows, ").append(it.rawLen).append(" B raw, ")
                        .append(it.rleLen).append(" B rle, baked at ")
                        .append(Json.asInt(it.fields["originX"])).append('/')
                        .append(Json.asInt(it.fields["originY"])).append('\n')
                }
            }
            if (page.codes.isEmpty()) {
                sb.append("  codes       none found on this page\n")
            } else {
                for (c in page.codes) {
                    sb.append("  code ").append(c.id).append(' ').append(c.symbology)
                        .append(' ').append(c.orientation)
                        .append(", ").append(c.moduleSize).append(" px/module, qz ")
                        .append(c.quietZone).append(", ").append(c.codeWidthPx).append('x')
                        .append(c.codeHeightPx).append(" px, ")
                        .append(c.payload.length).append(" chars")
                        .append(if (c.verified) ", verified" else ", NOT VERIFIED")
                        .append('\n')
                    sb.append("             ").append(c.assetId).append('\n')
                }
            }
        }
        sb.append("\ntree        ").append(store.treeDir.absolutePath).append('\n')
        return sb.toString()
    }
}
