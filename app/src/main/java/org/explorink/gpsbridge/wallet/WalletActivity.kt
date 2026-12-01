package org.explorink.gpsbridge.wallet

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import org.explorink.gpsbridge.BridgeService
import org.explorink.gpsbridge.MainThread
import org.explorink.gpsbridge.R

/**
 * The wallet: a list of items, and the two ways documents get in.
 *
 * Plain framework views, built by hand, no RecyclerView and no AppCompat -- same
 * as the rest of this app (`android/README.md`, "Deliberately minimal").
 *
 * This activity is also the **share target**: it is registered for
 * `ACTION_SEND` and `ACTION_SEND_MULTIPLE` of any image MIME type, so a photo can go
 * straight from the camera roll, a scanner app or a chat into the wallet
 * (brief section 3). Sharing several pictures at once makes ONE multi-page item.
 *
 * Deletion and reordering live here, on the phone, because the device is
 * deliberately read-only (brief section 21): there is no path on the panel that
 * removes or renames anything.
 */
class WalletActivity : Activity() {

    companion object {
        private const val TAG = "WalletActivity"
        private const val REQ_PICK = 11

        /** Same 1 Hz as the pins screen (PinsActivity.UI_TICK_MS), same reason. */
        private const val UI_TICK_MS = 1000L
    }

    private lateinit var tvHead: TextView
    private lateinit var emptyBlock: View
    private lateinit var content: View
    private lateinit var tvBusy: TextView
    private lateinit var btnImport: Button
    private lateinit var btnImportEmpty: Button
    private lateinit var list: LinearLayout
    private lateinit var panelNotice: View
    private lateinit var tvPanelNotice: TextView

    /**
     * The running service, if any, for the connected board's address and its live
     * panel answer (T-185). Bound without `BIND_AUTO_CREATE`: opening the wallet
     * must not start a BLE service, and with none running the per-board record is
     * the answer.
     */
    private var bridge: BridgeService? = null
    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            bridge = (binder as? BridgeService.LocalBinder)?.service
            board = boardPanel()
            render()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bridge = null
            board = boardPanel()
            render()
        }
    }

    /**
     * [boardPanel] as of the last resume or service change. [render] runs at 1 Hz
     * during a sync and must not read two files a tick; the import reads it fresh.
     */
    private var board: PanelProfile? = null
    private val boardPanels: BoardPanels by lazy { WalletImporter.boardPanels(this) }
    private val pairings by lazy { WalletImporter.syncPairings(this) }

    /**
     * The board this wallet goes to, in the maintainer's order: the connected one,
     * else the only paired one, else nobody (state 3). [WalletPanelChoice.boardPanel].
     */
    private fun boardPanel(): PanelProfile? = WalletPanelChoice.boardPanel(
        connectedAddress = bridge?.connectedDeviceAddress(),
        live = bridge?.livePanel,
        pairedAddresses = pairings.devices().keys,
        record = boardPanels::panelOf,
    )

    /**
     * Redraw while a sync is running. 1 Hz, the same cadence the pins screen uses, and
     * for the same reason: the numbers move continuously and a screen that only
     * redraws on resume cannot tell a working transfer from a stalled one.
     *
     * It runs **only** while [WalletSyncSession] reports a sync, so an idle wallet
     * costs nothing.
     */
    private val main = Handler(Looper.getMainLooper())

    private val tick = object : Runnable {
        override fun run() {
            if (WalletSyncSession.queue != null) {
                render()
                main.postDelayed(this, UI_TICK_MS)
            }
        }
    }

    private val store: WalletStore by lazy { WalletImporter.store(this) }
    private var busy = false

    /**
     * The manifest as last read. Cached because [render] runs at 1 Hz while a sync is
     * running, and reading it means decrypting and parsing the whole thing -- on the
     * main thread, which is also where the BLE transport's callbacks land.
     *
     * Cleared whenever the tree can have changed: an import, a delete, a reorder, a
     * grey flip, and on every resume.
     */
    private var loadedWallet: Wallet? = null

    /**
     * The sync queue, for the per-item states. Null until the worker has hashed the
     * tree -- and the states read "..." until then rather than guessing, because a
     * guessed state is exactly what brief section 27 forbids.
     */
    private var queue: WalletSyncQueue? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_wallet)
        tvHead = findViewById(R.id.tvWalletHead)
        emptyBlock = findViewById(R.id.walletEmpty)
        content = findViewById(R.id.walletContent)
        tvBusy = findViewById(R.id.tvWalletBusy)
        btnImport = findViewById(R.id.btnWalletImport)
        btnImportEmpty = findViewById(R.id.btnWalletImportEmpty)
        list = findViewById(R.id.walletList)
        panelNotice = findViewById(R.id.walletPanelNotice)
        tvPanelNotice = findViewById(R.id.tvWalletPanelNotice)
        bindService(Intent(this, BridgeService::class.java), conn, 0)
        findViewById<ImageButton>(R.id.btnWalletBack).setOnClickListener { finish() }
        btnImport.setOnClickListener { pickImages() }
        btnImportEmpty.setOnClickListener { pickImages() }
        findViewById<Button>(R.id.btnWalletSync).setOnClickListener {
            startActivity(Intent(this, WalletSyncActivity::class.java))
        }
        handleShare(intent)
        render()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            handleShare(intent)
        }
    }

    override fun onResume() {
        super.onResume()
        loadedWallet = null
        board = boardPanel()
        render()
        refreshStates()
        main.removeCallbacks(tick)
        tick.run()
    }

    override fun onDestroy() {
        try {
            unbindService(conn)
        } catch (e: IllegalArgumentException) {
            // Never bound; nothing to undo.
        }
        super.onDestroy()
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(tick)
    }

    /**
     * Rebuild the plan off the UI thread. Reading and hashing the whole tree is the
     * honest cost of "the hashes decide" -- ~15 ms for a one-page wallet on a laptop
     * JVM, and it is why this is not done inside `render()`.
     */
    private fun refreshStates() {
        loadedWallet = null
        Thread({
            // The connected board's states, else the last one synced: the ledger is
            // per board (WalletLocalState.boardFor).
            val connected = bridge?.connectedDeviceAddress()
            val q = store.syncQueue(store.loadState().boardFor(connected))
            MainThread.post {
                queue = q
                render()
            }
        }, "wallet-states").start()
    }

    // --- import ------------------------------------------------------------

    /**
     * `ACTION_OPEN_DOCUMENT` and not `ACTION_PICK`: it needs no storage
     * permission, it grants a persistable read on exactly the files the rider
     * chose, and it multi-selects. `EXTRA_ALLOW_MULTIPLE` is what the brief's
     * "several pages of one document" needs.
     */
    private fun pickImages() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try {
            startActivityForResult(intent, REQ_PICK)
        } catch (t: Throwable) {
            Toast.makeText(this, getString(R.string.wallet_no_picker), Toast.LENGTH_LONG).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
        } else {
            data.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) return
        askTitleThenImport(uris)
    }

    /**
     * A share intent, single or multiple.
     *
     * Three places a sender can put the pictures, and all three are read:
     *
     *  - `EXTRA_STREAM`, one Uri or a list. What every gallery and chat app uses.
     *  - `ClipData`. A share that grants read access **must** carry the Uris here
     *    too, because `FLAG_GRANT_READ_URI_PERMISSION` applies to the data Uri and
     *    to ClipData and **not** to extras. `ShareCompat` and `Intent.setData` fill
     *    it in automatically; an app that builds the Intent by hand may leave
     *    `EXTRA_STREAM` ungranted, and then reading the extra fails with a
     *    SecurityException while the ClipData copy works.
     *  - the data Uri, for a sender that puts a single picture there.
     *
     * Learned on the emulator: `adb shell am start -a SEND --eu
     * android.intent.extra.STREAM <uri> --grant-read-uri-permission` produces
     * exactly that ungranted case, and reading only the extra throws
     * "has no access to content://...". Handling all three is what a share target
     * has to do anyway.
     *
     * The typed `getParcelableExtra(name, Class)` overloads need API 33 and this
     * app's `minSdk` is 31, so the deprecated ones are the only ones that work on
     * every supported phone. Suppressed deliberately, not overlooked.
     */
    @Suppress("DEPRECATION")
    private fun handleShare(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) {
            return
        }
        val uris = LinkedHashSet<Uri>()
        // Read the extra untyped and check what it actually is: a sender may put a
        // single Uri under EXTRA_STREAM on a SEND_MULTIPLE intent or the other way
        // round, and `getParcelableExtra<Uri>` on a list throws a
        // ClassCastException rather than returning null.
        when (val raw = intent.extras?.get(Intent.EXTRA_STREAM)) {
            is Uri -> uris.add(raw)
            is List<*> -> for (v in raw) if (v is Uri) uris.add(v)
        }
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
        }
        intent.data?.let { uris.add(it) }

        // Consume it, so a rotation or a return from the picker does not import the
        // same pictures twice.
        intent.action = Intent.ACTION_MAIN
        intent.removeExtra(Intent.EXTRA_STREAM)
        intent.clipData = null
        intent.data = null
        if (uris.isNotEmpty()) askTitleThenImport(uris.toList())
    }

    private fun askTitleThenImport(uris: List<Uri>) {
        if (busy) {
            Toast.makeText(this, getString(R.string.wallet_import_running), Toast.LENGTH_SHORT).show()
            return
        }
        // Camera EXIF on the first page pre-ticks "photograph", because a photo wants
        // error diffusion and a scan does not. Read off the UI thread: it opens the Uri.
        Thread({
            val camera = try {
                ImageImport.load(this, uris.first()).fromCamera
            } catch (t: Throwable) {
                false
            }
            MainThread.post { showImportDialog(uris, camera) }
        }, "wallet-exif").start()
    }

    private fun showImportDialog(uris: List<Uri>, cameraSource: Boolean) {
        val suggested = try {
            WalletImporter.titleFrom(ImageImport.displayName(this, uris.first()))
        } catch (t: Throwable) {
            getString(R.string.wallet_default_title)
        }
        val input = EditText(this).apply {
            setText(suggested)
            setSelection(text.length)
        }
        // Grey is chosen HERE and not later, because the grey assets are built from
        // the source pages and the phone does not keep them: a share-target Uri is
        // not persistable, so there is nothing to re-render from once the dialog is
        // gone. The item screen can still turn the flag off and back on afterwards,
        // which costs one manifest upload and no image data.
        val grey = CheckBox(this).apply {
            text = getString(R.string.wallet_grey_box)
            textSize = 13f
            // A camera file is a photograph, and a photograph wants grey: pre-tick both,
            // as one preset the rider can undo rather than two boxes to discover.
            isChecked = cameraSource
        }
        // Enabled always, and ticking it ticks grey, because the tone only reaches the
        // GREY levels -- the 1bpp path is dithered either way. It used to be disabled
        // until grey was ticked while still being pre-ticked and still being read, so a
        // rider could import with "photograph" showing and get a plain 1bpp document.
        // That happened on the maintainer's own photos, 2026-08-19.
        val photo = CheckBox(this).apply {
            text = getString(R.string.wallet_photo_box)
            textSize = 13f
            isChecked = cameraSource
        }
        photo.setOnCheckedChangeListener { _, checked ->
            if (checked) grey.isChecked = true
        }
        grey.setOnCheckedChangeListener { _, checked ->
            if (!checked) photo.isChecked = false
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val dp = resources.displayMetrics.density
            setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), 0)
            addView(input)
            addView(grey)
            addView(photo)
        }
        AlertDialog.Builder(this)
            .setTitle(if (uris.size == 1) getString(R.string.wallet_import_one)
                else getString(R.string.wallet_import_many, uris.size))
            .setMessage(getString(R.string.wallet_import_message, uris.size))
            .setView(box)
            .setPositiveButton(R.string.wallet_import_ok) { _, _ ->
                runImport(uris, input.text.toString().trim(),
                    grey = grey.isChecked || photo.isChecked,
                    tone = if (photo.isChecked) WalletPipeline.Tone.PHOTO
                    else WalletPipeline.Tone.DOCUMENT)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun runImport(
        uris: List<Uri>,
        title: String,
        grey: Boolean,
        tone: WalletPipeline.Tone = WalletPipeline.Tone.DOCUMENT,
    ) {
        busy = true
        btnImport.isEnabled = false
        btnImportEmpty.isEnabled = false
        tvBusy.visibility = View.VISIBLE
        tvBusy.text = getString(R.string.wallet_rendering_pages, uris.size)
        // Read on this thread, before the worker starts: the dither is decided here
        // and cannot be undone (T-185).
        val board = boardPanel()
        Thread({
            val outcome = WalletImporter.importImages(this, store, uris, title, grey, tone, board) { p ->
                MainThread.post {
                    tvBusy.text = getString(R.string.wallet_import_progress,
                        p.page, p.pages, p.asset, p.assets)
                }
            }
            MainThread.post {
                busy = false
                btnImport.isEnabled = true
                btnImportEmpty.isEnabled = true
                tvBusy.visibility = View.GONE
                when (outcome) {
                    is WalletImporter.Outcome.Ok -> {
                        val i = outcome.item
                        Toast.makeText(this,
                            getString(R.string.wallet_import_done, i.title),
                            Toast.LENGTH_LONG).show()
                        render()
                        openItem(i.id)
                    }
                    is WalletImporter.Outcome.PanelMismatch -> {
                        val m = outcome.mismatch
                        AlertDialog.Builder(this)
                            .setTitle(R.string.wallet_panel_mismatch_title)
                            .setMessage(getString(R.string.wallet_panel_mismatch_import,
                                m.wallet.sizeLabel, m.board.sizeLabel))
                            .setPositiveButton(R.string.ok, null)
                            .show()
                    }
                    is WalletImporter.Outcome.Failed -> {
                        Log.w(TAG, "import failed: ${outcome.message}")
                        AlertDialog.Builder(this)
                            .setTitle(R.string.wallet_import_failed)
                            .setMessage(outcome.message)
                            .setPositiveButton(R.string.ok, null)
                            .show()
                    }
                }
            }
        }, "wallet-import").start()
    }

    // --- list --------------------------------------------------------------

    /**
     * One row's mutable parts, kept so a tick can change numbers without rebuilding the
     * view.
     *
     * Rebuilding the list every second is what made scrolling stutter and what starved
     * the BLE transport: `removeAllViews()` plus seven fresh views per document, on the
     * main thread, where the transport's own callbacks also land (measured 2026-08-19 --
     * 8.3 kB/s fell to 1.2 kB/s with a list open over a running sync).
     */
    private class Row(
        val view: View,
        val label: TextView,
        val detail: TextView,
        val bar: ProgressBar,
        val badge: TextView,
    )

    private val rows = LinkedHashMap<String, Row>()

    private fun render() {
        val wallet = loadedWallet ?: store.load().also { loadedWallet = it }
        // The running sync wins over this screen's own snapshot. Both are the same
        // class over the same plan; only the live one knows about bytes on the wire,
        // and reading the stale one during a transfer is what made this screen look
        // frozen.
        val q = WalletSyncSession.queue ?: queue
        val empty = wallet.items.isEmpty()
        emptyBlock.visibility = if (empty) View.VISIBLE else View.GONE
        content.visibility = if (empty) View.GONE else View.VISIBLE
        tvHead.text = headline(wallet, q)
        // T-185, state 2. Shown, never resolved for the rider: no source page is
        // kept, so the only remedy is importing the pages again for this device.
        val m = WalletPanelChoice.mismatch(wallet, board)
        panelNotice.visibility = if (m != null) View.VISIBLE else View.GONE
        if (m != null) {
            tvPanelNotice.text = getString(R.string.wallet_panel_mismatch_body,
                m.wallet.sizeLabel, m.board.sizeLabel)
        }

        // Rebuild only when the set of documents or their order changed. A tick is the
        // common case and it touches text and one bar per row.
        val ids = wallet.items.map { it.id }
        if (ids != rows.keys.toList()) {
            rows.clear()
            list.removeAllViews()
            val inflater = LayoutInflater.from(this)
            for (item in wallet.items) {
                val v = inflater.inflate(R.layout.wallet_row, list, false)
                val r = Row(v,
                    v.findViewById(R.id.tvWalletRowLabel),
                    v.findViewById(R.id.tvWalletRowDetail),
                    v.findViewById(R.id.barWalletRow),
                    v.findViewById(R.id.tvWalletRowBadge))
                v.setOnClickListener { openItem(item.id) }
                rows[item.id] = r
                list.addView(v)
                update(r, item, q)
            }
        } else {
            for (item in wallet.items) rows[item.id]?.let { update(it, item, q) }
        }
    }

    /**
     * One sentence of where the wallet stands. The numbers a maintainer compares
     * (assets confirmed, wallet version, panel) moved to the Sync screen's
     * Technical details: a rider asks "is it on the device", not "7 of 10".
     */
    private fun headline(wallet: Wallet, q: WalletSyncQueue?): String {
        val n = wallet.items.size
        val docs = resources.getQuantityString(R.plurals.wallet_documents, n, n)
        if (q == null) return getString(R.string.wallet_head_reading, docs)
        val t = q.totals()
        return when {
            WalletSyncSession.queue != null && t.pendingBytes > 0 ->
                getString(R.string.wallet_head_sending, docs, bytes(t.pendingBytes))
            t.failedAssets > 0 -> getString(R.string.wallet_head_failed, docs)
            t.pendingBytes > 0 -> getString(R.string.wallet_head_pending, docs, bytes(t.pendingBytes))
            else -> getString(R.string.wallet_head_done, docs)
        }
    }

    /** The parts of a row that change: name (a rename), meta, badge and the bar. */
    private fun update(r: Row, item: WalletItem, q: WalletSyncQueue?) {
        val st = q?.statusOf(item.id)
        r.label.text = item.title
        r.detail.text = WalletBadge.meta(this, item)
        WalletBadge.apply(r.badge, st)
        // Bytes, not assets, so a 1.17 MB page image does not look like a stall. Only
        // while the document is actually being sent: the spec keeps bars out of
        // resting rows, and an empty bar next to "Not on device" reads as "sending,
        // 0 percent".
        val sending = st != null &&
            (st.state == SyncState.SYNCING || st.state == SyncState.FULL_QUALITY_SYNCING)
        r.bar.visibility = if (sending) View.VISIBLE else View.GONE
        if (sending && st != null) r.bar.progress = (st.fraction * 1000).toInt()
    }

    private fun openItem(itemId: String) {
        startActivity(Intent(this, WalletItemActivity::class.java)
            .putExtra(WalletItemActivity.EXTRA_ITEM_ID, itemId))
    }

    private fun bytes(n: Long): String = when {
        n >= 1024L * 1024 -> "%.1f MB".format(n / (1024.0 * 1024.0))
        n >= 1024 -> "%d kB".format(n / 1024)
        else -> "$n B"
    }
}
