package org.explorink.gpsbridge.wallet

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import org.explorink.gpsbridge.BridgeService
import org.explorink.gpsbridge.MainThread
import org.explorink.gpsbridge.R
import org.explorink.gpsbridge.wallet.sync.PairingCode
import org.explorink.gpsbridge.wallet.sync.SyncChannelException
import org.explorink.gpsbridge.wallet.sync.SyncPairings

/**
 * The Wallet Sync screen (brief section 56): what is pending, on which transport,
 * how far it has got, and what remains.
 *
 * Two transports, one queue. Pressing the other one mid-sync **continues** -- the
 * asset in flight was never confirmed, so it is simply the next pending asset on
 * the new pipe (brief section 30). Nothing restarts.
 *
 * Wi-Fi first, on purpose: 199-236 kB/s measured against BLE's 8-9, so a whole A4
 * page is ~4.3 s there and ~2 minutes here. The BLE button says "continue" rather
 * than "sync" for the same reason -- it is the background trickle, not the way to
 * move a wallet.
 *
 * Two things the screen will not do:
 *
 *  - **No progress bar percentage on BLE that it cannot stand behind.** The
 *    estimate is a phrase, never a countdown (brief section 38: the time "nesmie
 *    vytvárať falošnú presnosť").
 *  - **No item shown as synced without a device confirmation.** Every state on this
 *    screen comes out of the ledger, and the ledger only grows when the device says
 *    what it holds.
 */
class WalletSyncActivity : Activity(), WalletSyncController.Listener {

    companion object {
        /**
         * Slowest useful redraw. Four a second is plenty for a person and cheap for the
         * wire; per chunk was 253 B/s of throughput (see `loadedWallet`).
         */
        private const val RENDER_MIN_MS = 250L

        private const val REQ_PAIR_CAMERA = 41
        private const val REQ_PAIR_IMAGE = 42

        private const val TAG = "WalletSync"
        private const val PREF = "wallet_sync"
        private const val PREF_HOST = "host"
        private const val LOG_LINES = 200
    }

    private lateinit var tvHead: TextView
    private lateinit var tvPending: TextView
    private lateinit var tvRemains: TextView
    private lateinit var tvProgress: TextView
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    private lateinit var barTotal: ProgressBar
    private lateinit var progressBox: View
    private lateinit var tvEta: TextView
    private lateinit var barAsset: ProgressBar
    private lateinit var tvLog: TextView
    private lateinit var etHost: EditText
    private lateinit var logScroll: ScrollView

    private val store: WalletStore by lazy { WalletImporter.store(this) }
    private lateinit var controller: WalletSyncController

    private var bridge: BridgeService? = null
    private var bleTransport: WalletBleTransport? = null
    private val lines = ArrayList<String>()

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            bridge = (binder as? BridgeService.LocalBinder)?.service
            // The states on this screen are the connected board's own, not the last
            // one synced (WalletLocalState.ledgerOf).
            val address = bridge?.connectedDeviceAddress()?.let { WalletLocalState.boardKey(it) }
            if (address != null && address != controller.engine.queue.board &&
                !controller.engine.running) {
                controller.rebuildPlan(address)
            }
            render()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bridge = null
            render()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_wallet_sync)
        tvHead = findViewById(R.id.tvSyncHead)
        tvPending = findViewById(R.id.tvSyncPending)
        tvRemains = findViewById(R.id.tvSyncRemains)
        tvProgress = findViewById(R.id.tvSyncProgress)
        barTotal = findViewById(R.id.barSyncTotal)
        progressBox = findViewById(R.id.syncProgress)
        tvEta = findViewById(R.id.tvSyncEta)
        barAsset = findViewById(R.id.barSyncAsset)
        tvLog = findViewById(R.id.tvSyncLog)
        etHost = findViewById(R.id.etSyncHost)
        logScroll = findViewById(R.id.syncLogScroll)

        findViewById<android.widget.ImageButton>(R.id.btnSyncBack).setOnClickListener { finish() }
        findViewById<View>(R.id.syncTechToggle).setOnClickListener {
            val tech = findViewById<View>(R.id.syncTech)
            val open = tech.visibility != View.VISIBLE
            tech.visibility = if (open) View.VISIBLE else View.GONE
            findViewById<android.widget.ImageView>(R.id.ivSyncTechChevron).rotation =
                if (open) 90f else 0f
        }

        etHost.setText(getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString(PREF_HOST, WalletWifiTransport.DEFAULT_HOST))

        controller = WalletSyncController(store, this)

        findViewById<Button>(R.id.btnSyncWifi).setOnClickListener { startWifi() }
        findViewById<Button>(R.id.btnSyncBle).setOnClickListener { startBle() }
        findViewById<Button>(R.id.btnSyncStop).setOnClickListener {
            controller.engine.stop("stopped by the rider")
        }
        findViewById<Button>(R.id.btnSyncPairScan).setOnClickListener { pairByCamera() }
        findViewById<Button>(R.id.btnSyncPairImage).setOnClickListener { pairFromImage() }
        findViewById<Button>(R.id.btnSyncQueueAll).setOnClickListener {
            store.queueAll()
            controller.rebuildPlan()
        }

        bindService(Intent(this, BridgeService::class.java), conn, Context.BIND_AUTO_CREATE)
        controller.rebuildPlan()
    }

    override fun onDestroy() {
        super.onDestroy()
        // A sync session dies with its screen. A pairing in flight does not: the
        // device may already have stored this phone, and the answer is what
        // writes the phone's half (pairWith).
        bridge?.walletSyncLinkOrNull()?.let { if (!it.pairing) it.close("screen closed") }
        bridge?.attachWalletTransport(null)
        controller.shutdown()
        try {
            unbindService(conn)
        } catch (t: IllegalArgumentException) {
            // Never bound. Nothing to undo.
        }
    }

    // --- starting a transport ----------------------------------------------

    private fun startWifi() {
        val host = etHost.text.toString().trim().ifEmpty { WalletWifiTransport.DEFAULT_HOST }
        getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(PREF_HOST, host).apply()
        if (panelMismatchBlocks(null)) return
        if (controller.engine.running) {
            // A switch mid-run continues the same run on the same queue (brief
            // section 30); rebuilding it here would swap the queue under the engine.
            startWith(controller.wifiTransport(host), "wifi host=$host")
            return
        }
        // Credited to the board the phone is bound to, so the next Bluetooth sync
        // does not send these assets again; WIFI:<host> only when no board is known
        // (WalletSyncQueue.wifiBoard, T-2124 app review, 2). Assets only: the list
        // cannot go over /upload, so the rider is told it still needs Bluetooth.
        val board = WalletSyncQueue.wifiBoard(bridge?.connectedDeviceAddress(),
            pairings.devices().keys, host)
        controller.rebuildPlan(board, session = true, assetsOnly = true) {
            // Same guard as the BLE path: the screen may be gone by the time the
            // plan is built (T-2124 app review, 6).
            if (isDestroyed) return@rebuildPlan
            val q = controller.engine.queue
            if (q.pending().isEmpty()) {
                // Assets all there but the list not confirmed: that is the
                // Bluetooth half, not "nothing to do".
                val listLeft = q.plan.any { it.isManifest && !q.isConfirmed(it) }
                note(getString(if (listLeft) R.string.sync_n_wifi_assets_only
                               else R.string.sync_n_nothing_pending))
                return@rebuildPlan
            }
            note(getString(R.string.sync_n_wifi_assets_only))
            val t = controller.wifiTransport(host)
            startWith(t, "wifi host=$host (assets only; the list goes over Bluetooth)")
        }
    }

    /** This phone's sync-channel key and the devices it is paired with (T-174). */
    private val pairings: SyncPairings by lazy { WalletImporter.syncPairings(this) }

    /**
     * A BLE sync is a **sealed** sync since T-174: the device takes wallet files only
     * inside a Noise session with a phone it paired by QR, and only after the rider
     * selects Receive documents on its wallet list (T-2097). So: look up the device's
     * key, OPEN, and only then hand the engine a transport whose every frame is
     * sealed and whose every file is opened to plaintext first ([PlainOutbound]).
     *
     * The plain BLE path is gone rather than kept as a fallback: the device answers
     * a wallet file outside a session with `ERR not paired`, and the channel has no
     * unencrypted mode by design (firmware `docs/sync-channel.md`, "The wire is a
     * format, so it versions").
     */
    private fun startBle() {
        val b = bridge
        if (b == null) {
            note(getString(R.string.sync_n_no_bridge))
            return
        }
        // One transfer channel, and a status line does not say which transfer it is
        // for. So the two senders take turns rather than racing.
        b.walletSyncBlocker()?.let {
            note(it)
            return
        }
        // A second press while one sync runs must not start another: the link
        // refuses it too, but saying so here keeps the running one's screen intact.
        if (controller.engine.running || b.walletSyncLinkOrNull()?.active == true) {
            note(getString(R.string.sync_n_running))
            return
        }
        val address = b.connectedDeviceAddress()
        if (address == null) {
            note(getString(R.string.sync_n_not_connected))
            return
        }
        // The queue must be this board's before anything is decided from it: the
        // ledger is per board (WalletLocalState.ledgerOf).
        controller.rebuildPlan(WalletLocalState.boardKey(address), session = true) {
            if (!isDestroyed) startBleTo(b, address)
        }
    }

    private fun startBleTo(b: BridgeService, address: String) {
        if (controller.engine.queue.pending().isEmpty()) {
            note(getString(R.string.sync_n_nothing_pending))
            return
        }
        if (controller.engine.running || b.walletSyncLinkOrNull()?.active == true) {
            note(getString(R.string.sync_n_running))
            return
        }
        if (panelMismatchBlocks(b)) return
        val deviceKey = pairings.deviceKey(address)
        if (deviceKey == null) {
            note(getString(R.string.sync_n_not_paired, address))
            return
        }
        val link = b.walletSyncLink(controller.mainScheduler)
        val t = controller.sealedBleTransport(link)
        bleTransport = t
        link.lineListener = { t.onStatusLine(it) }
        b.attachWalletTransport(t)
        append("sync channel: OPEN to $address")
        val phoneKey = pairings.phonePrivate()
        link.open(phoneKey, deviceKey) { err ->
            MainThread.post {
                if (isDestroyed) return@post
                if (err != null) {
                    append("sync channel: $err")
                    note(explain(err))
                    return@post
                }
                append("sync channel: session open")
                startWith(t, "ble sealed chunk=${link.sealedSink.maxChunkPayload()} B")
            }
        }
        // The handshake keeps its own copy (NoiseInitiator); this unwrapped one is
        // not needed past the call.
        phoneKey.fill(0)
    }

    private val boardPanels: BoardPanels by lazy { WalletImporter.boardPanels(this) }

    /**
     * T-185, state 2: the board has said a panel this wallet is not built for, so
     * every asset would be refused. Nothing is opened or sent; the rider is told
     * both sizes and the only remedy. State 3 (nobody said) returns false and the
     * sync runs as before, with the device's own refusal as the message.
     */
    private fun panelMismatchBlocks(b: BridgeService?): Boolean {
        val wallet = loadedWallet ?: store.load().also { loadedWallet = it }
        val board = WalletPanelChoice.boardPanel(
            connectedAddress = b?.connectedDeviceAddress(),
            live = b?.livePanel,
            pairedAddresses = pairings.devices().keys,
            record = boardPanels::panelOf,
        )
        val m = WalletPanelChoice.mismatch(wallet, board) ?: return false
        append("panel mismatch: wallet ${m.wallet} board ${m.board}")
        panelNotice(getString(R.string.wallet_panel_mismatch_sync, m.wallet.sizeLabel, m.board.sizeLabel))
        return true
    }

    /** A device refusal, in words the rider can act on. Exact text stays in the log. */
    private fun explain(err: String): String = when {
        err.contains("not accepted") -> "select Receive documents on the device's wallet list first"
        err.contains("not paired") -> "the device does not know this phone -- pair again"
        err.contains("no pairing code") -> "the pairing code is spent or expired -- open Pair a phone again"
        err.contains("wrong pairing code") -> "pairing failed: wrong or old code, or a different device"
        err.contains("sealed frames only") -> "the device expects a sealed sync -- update the app"
        err.contains("wallet busy") -> "close the document open on the device first"
        else -> err
    }

    // --- pairing (T-174) ----------------------------------------------------

    /**
     * Pair by photographing the QR on the device's **Pair a phone** screen.
     *
     * **The system camera, not a camera library and not the CAMERA permission.**
     * `ACTION_IMAGE_CAPTURE` hands the shot to whichever camera app the phone has
     * and writes it to a file we name; the app itself never opens the camera, so it
     * declares no permission and adds no dependency, and the decoder is the zxing
     * this app already ships ([CodeReader]). Cheaper than a live scanner and enough
     * for a code that sits still on a panel. The cost is one extra tap (the shutter)
     * and that a phone with no camera app cannot pair -- the device side decided
     * that a camera is required and no typed-code fallback exists (firmware
     * `docs/sync-channel.md`, decision 7).
     *
     * **The photo is a secret** for the 90 s the code lives: it is written to this
     * app's cache, decoded, and deleted before the handshake starts.
     */
    private fun pairByCamera() {
        if (!readyToPair()) return
        val dir = java.io.File(cacheDir, "pairing").apply { mkdirs() }
        val shot = java.io.File(dir, "code.jpg")
        shot.delete()
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.logs", shot)
        val intent = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
            .putExtra(android.provider.MediaStore.EXTRA_OUTPUT, uri)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivityForResult(intent, REQ_PAIR_CAMERA)
        } catch (e: android.content.ActivityNotFoundException) {
            note(getString(R.string.sync_n_no_camera))
        }
    }

    /** Same, from a picture already on the phone: a photo taken another way, or a screenshot. */
    private fun pairFromImage() {
        if (!readyToPair()) return
        val intent = Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
            .addCategory(Intent.CATEGORY_OPENABLE)
        startActivityForResult(intent, REQ_PAIR_IMAGE)
    }

    private fun readyToPair(): Boolean {
        val b = bridge
        if (b == null || b.connectedDeviceAddress() == null) {
            note(getString(R.string.sync_n_connect_first))
            return false
        }
        return true
    }

    @Deprecated("android.app.Activity's own result path; this screen is not a ComponentActivity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PAIR_CAMERA && requestCode != REQ_PAIR_IMAGE) return
        val shot = java.io.File(java.io.File(cacheDir, "pairing"), "code.jpg")
        if (resultCode != RESULT_OK) {
            shot.delete()
            return
        }
        val uri = if (requestCode == REQ_PAIR_CAMERA) android.net.Uri.fromFile(shot) else data?.data
        if (uri == null) return
        append("pairing: reading the code")
        Thread {
            val text = try {
                CodeReader.detect(ImageImport.load(this, uri).gray)
                    .map { it.payload }.firstOrNull { it.startsWith("EXPLORINK") }
            } catch (e: Throwable) {
                // Throwable, not Exception: a very large picked image can run the
                // decoder out of memory, and that must read as "no code", not
                // crash the app.
                null
            } finally {
                shot.delete()
            }
            MainThread.post { pairWith(text) }
        }.start()
    }

    private fun pairWith(text: String?) {
        if (text == null) {
            note(getString(R.string.sync_n_no_code))
            return
        }
        val code = try {
            PairingCode.parse(text)
        } catch (e: SyncChannelException) {
            note(e.message ?: getString(R.string.sync_n_not_pairing_code))
            return
        }
        val b = bridge
        val address = b?.connectedDeviceAddress()
        if (b == null || address == null) {
            note(getString(R.string.sync_n_disconnected))
            return
        }
        b.walletSyncBlocker()?.let {
            note(it)
            return
        }
        val link = b.walletSyncLink(controller.mainScheduler)
        if (controller.engine.running || link.active) {
            note(getString(R.string.sync_n_pair_busy))
            return
        }
        append("pairing: PAIR to $address")
        val phoneKey = pairings.phonePrivate()
        link.pair(phoneKey, code) { err ->
            // Remembered first and whether or not this screen still exists: once
            // the device answered `OK paired` it has stored this phone, and a
            // phone that forgets its half would be told "not paired" next time.
            // This runs inside the BLE status callback, so a failed write (disk
            // full) must become an answer, never an exception out of it.
            val stored = if (err != null) err else try {
                pairings.remember(address, code.devicePublic)
                null
            } catch (e: Exception) {
                "paired on the device, but this phone could not save it: ${e.message}"
            }
            MainThread.post {
                if (isDestroyed) return@post
                if (stored != null) {
                    append("pairing: $stored")
                    note(explain(stored))
                    return@post
                }
                if (err != null) {
                    append("pairing: $err")
                    note(explain(err))
                    return@post
                }
                append("pairing: OK paired with $address")
                note(getString(R.string.sync_n_paired))
            }
        }
        // The handshake copied both secrets. The code is single use anyway.
        phoneKey.fill(0)
        code.psk.fill(0)
    }

    /**
     * Probe the card, then start -- or stop and ask.
     *
     * The rider has to press sync **twice** when the card holds the other kind of
     * manifest, and that is the point: the first press reports what would happen, the
     * second is consent. Before this existed, a cleartext sync onto an encrypted card
     * ran to completion, verified every byte, and changed nothing the rider could see
     * (`docs/wallet-plan.md` 7l).
     *
     * BLE cannot read the card, so it comes back `UNKNOWN` and syncs straight away.
     * That gap is real and is written down rather than papered over.
     */
    private fun startWith(t: WalletTransport, banner: String) {
        append(banner)
        controller.engine.useTransport(t)
        controller.probeCardManifest(t) { conflict ->
            if (conflict != null && !conflictAccepted) {
                conflictAccepted = true
                append("CONFLICT: ${conflict.message}")
                append(conflict.remedy)
                note(getString(R.string.sync_n_conflict, conflict.card.label))
                render()
                return@probeCardManifest
            }
            controller.engine.start(ignoreManifestConflict = conflictAccepted)
            conflictAccepted = false
        }
    }

    /** The rider was shown the conflict and pressing sync again means "do it". */
    private var conflictAccepted = false

    /**
     * A panel mismatch, as a dialog and not a toast (T-185). A toast shows two lines
     * and the sentence that matters -- both sizes and the only remedy -- is longer;
     * on the S10, 2026-11-30, it was cut after "a 800 x 480 scree...".
     */
    private fun panelNotice(text: String) {
        append(text)
        if (isFinishing || isDestroyed) return
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.wallet_panel_mismatch_title)
            .setMessage(text)
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    private fun note(text: String) {
        append(text)
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    // --- controller callbacks (all on the main thread) ----------------------

    override fun onPlanReady(queue: WalletSyncQueue) {
        // A new plan can be a different wallet, so an accepted conflict does not carry.
        conflictAccepted = false
        loadedWallet = null
        render()
    }

    override fun onManifestConflict(conflict: ManifestConflict) {
        render()
    }

    /**
     * The board refused an asset for its panel and the run stopped. Since T-185 the
     * refusal names the board's panel: remember it for this board, so the next
     * import builds for it and the wallet screen can say what is wrong.
     */
    override fun onWrongPanel(reason: String) {
        // Only a BLE refusal is the BLE-connected board's own answer. A Wi-Fi
        // sync can be talking to another board than the one on the radio, and
        // recording its panel under that address would be a guess (T-185 review).
        if (controller.engine.transport?.name == "ble") bridge?.noteWalletRefusal(reason)
        val board = Panels.fromRefusal(reason)
        val wallet = loadedWallet ?: store.load()
        panelNotice(if (board != null) getString(R.string.wallet_panel_refused, board.sizeLabel, wallet.panel.sizeLabel)
            else getString(R.string.wallet_panel_refused_bare))
    }

    override fun onChanged() {
        renderThrottled()
    }

    override fun onLine(line: String) {
        Log.i(TAG, line)
        append(line)
    }

    override fun onFinished(confirmed: Int, failed: Int, remaining: Int, reason: String) {
        // The sync is over, so its session is: the keys are wiped here. The device
        // holds its half until the link drops or the wallet locks -- there is no
        // end-of-sync marker on the wire yet (T-2097).
        bridge?.walletSyncLinkOrNull()?.let { if (!it.pairing) it.close("sync finished") }
        loadedWallet = null
        render()
    }

    // --- drawing ------------------------------------------------------------

    /**
     * The manifest as last read, and the redraw's own clock.
     *
     * `render()` used to call `store.load()` every time, and `onAssetProgress` fires it
     * **once per chunk** -- 248 bytes. On an encrypted wallet a load is a 26 kB read, an
     * AES-GCM decrypt and a JSON parse, so the screen spent about 900 ms between chunks
     * and the transfer ran at 253 B/s while the link itself was at a 15 ms interval.
     * Measured 2026-08-21 from the Bluetooth stack's own log: one 253-byte write a second,
     * every one of them GATT_SUCCESS.
     *
     * Same defect as the wallet list had earlier the same day, and worse here: per chunk
     * rather than per second.
     */
    private var loadedWallet: Wallet? = null
    private var lastRenderAtMs = 0L
    private var renderQueued = false

    /**
     * Redraw at most every [RENDER_MIN_MS], and never on the chunk callback's own stack.
     *
     * A progress callback arrives per chunk; a screen that repaints per chunk is a tax on
     * the wire, because both share this thread.
     */
    private fun renderThrottled() {
        val now = System.currentTimeMillis()
        val since = now - lastRenderAtMs
        if (since >= RENDER_MIN_MS) {
            lastRenderAtMs = now
            render()
            return
        }
        if (renderQueued) return
        renderQueued = true
        main.postDelayed({
            renderQueued = false
            lastRenderAtMs = System.currentTimeMillis()
            render()
        }, RENDER_MIN_MS - since)
    }

    private fun render() {
        val q = controller.engine.queue
        val t = controller.engine.transport
        val totals = q.totals()
        val wallet = loadedWallet ?: store.load().also { loadedWallet = it }

        // The session is published by WalletSyncController, not here: a sync started
        // from the debug activity has no instance of this screen at all.

        val link = bridge?.snapshot()?.bleState?.name ?: getString(R.string.sync_no_service)
        // The card's own manifest kind is part of where the sync stands, not a
        // footnote: a mismatch means a completed sync the rider cannot see.
        tvHead.text = getString(R.string.sync_head,
            link,
            bridge?.snapshot()?.deviceName?.let { getString(R.string.sync_head_name, it) } ?: "",
            wallet.walletVersion, wallet.items.size, wallet.panelName,
            wallet.manifestKind.label,
            t?.label ?: getString(R.string.sync_transport_none),
            if (controller.engine.running) getString(R.string.sync_head_syncing) else "",
            controller.engine.cardManifest.label,
            controller.engine.manifestConflict?.let {
                getString(if (it.invisible) R.string.sync_head_invisible
                          else R.string.sync_head_mismatch)
            } ?: "") +
            // The confirmed count and the per-class split are a maintainer's numbers,
            // so they sit here under Technical details, not in the remains line.
            "\n" + getString(R.string.sync_remains, totals.pendingAssets, totals.totalAssets) +
            getString(R.string.sync_remains_confirmed, totals.confirmedAssets) +
            (if (totals.failedAssets > 0) getString(R.string.sync_remains_failed, totals.failedAssets) else "") +
            (q.pendingByClass().entries.takeIf { it.isNotEmpty() }?.joinToString(", ") {
                "${it.key.label} ${bytes(it.value)}"
            }?.let { "\n" + getString(R.string.sync_remains_class, it) } ?: "")

        // A failed part is said on the surface, not only in the drawer: it is the
        // one state here the rider has to act on (send again).
        tvPending.text = when {
            // A list file refused for size or memory is not "did not arrive": sending
            // again cannot fix it, removing a document can (T-2124).
            q.listRefused() -> getString(R.string.sync_list_refused)
            q.plan.isEmpty() && wallet.items.isNotEmpty() -> getString(R.string.wallet_too_big)
            totals.failedAssets > 0 ->
                getString(R.string.sync_pending_failed, bytes(totals.pendingBytes), totals.failedAssets)
            totals.pendingBytes == 0L -> q.heldOnPhone().let { held ->
                // "Everything is on the device" is only the whole truth when no
                // full resolution is held back; otherwise the rider is told what
                // stayed here and where to send it from (T-2123).
                if (held.isEmpty()) getString(R.string.sync_everything_sent)
                else resources.getQuantityString(R.plurals.sync_sent_full_held, held.size,
                    held.size, bytes(held.values.sum()))
            }
            else -> getString(R.string.sync_pending, bytes(totals.pendingBytes))
        }
        // Measured first, constant second. The constant said "roughly a minute or two"
        // for a job the arithmetic put at forty (`WalletSyncSession.etaText`), so the
        // constant is now only the answer before this run has measured anything, and it
        // says so.
        val measured = WalletSyncSession.etaText(totals.pendingBytes)
        val eta = measured
            ?: t?.estimateText(totals.pendingBytes)?.let { getString(R.string.sync_eta_estimate, it) }
            ?: ""
        // One unit for the bar and its caption: bytes, over what is on the device plus
        // what is queued for it. totals.fraction is not used here: its denominator
        // also counts full resolution nobody asked for, so it sat at 28 percent
        // with one part left (S10, 2026-11-30).
        val running = controller.engine.running
        progressBox.visibility = if (running) View.VISIBLE else View.GONE
        val scope = totals.confirmedBytes + totals.pendingBytes
        val done = (totals.confirmedBytes + totals.inFlightBytes).coerceAtMost(scope)
        tvRemains.text = getString(R.string.item_progress, bytes(done), bytes(scope))
        barTotal.max = 1000
        barTotal.progress = if (scope <= 0L) 0 else ((done * 1000) / scope).toInt()
        tvEta.visibility = if (running && eta.isNotEmpty()) View.VISIBLE else View.GONE
        tvEta.text = getString(R.string.sync_remains_eta, t?.label, eta)
        val inFlight = q.inFlight
        val inFlightAsset = inFlight?.let { key -> q.plan.firstOrNull { it.key == key } }
        // The asset bar is indeterminate for nothing in flight rather than empty: an
        // empty bar reads as "0 percent of something", and between two assets there is
        // no something.
        barAsset.visibility = if (inFlightAsset == null) View.INVISIBLE else View.VISIBLE
        if (inFlightAsset != null) {
            barAsset.max = 1000
            val sent = q.sentBytes(inFlight!!).coerceAtMost(inFlightAsset.bytes)
            barAsset.progress =
                if (inFlightAsset.bytes <= 0) 0
                else ((sent.toLong() * 1000) / inFlightAsset.bytes).toInt()
        }
        tvProgress.text = if (inFlight == null) {
            // Running with nothing in flight is the gap between two assets, which a
            // redraw can genuinely land in. Saying "waiting for the transport" there
            // would blame the wire for the app's own handover.
            if (controller.engine.running) getString(R.string.sync_next_asset)
            else getString(R.string.sync_idle)
        } else {
            val a = q.plan.firstOrNull { it.key == inFlight }
            val sent = q.sentBytes(inFlight)
            getString(R.string.sync_sending, bytes(sent.toLong()), bytes((a?.bytes ?: 0).toLong()))
        }

        // Per-item states, so the screen and the list can never disagree: both read
        // the same derivation.
        val sb = StringBuilder()
        for (item in wallet.items) {
            val st = q.statusOf(item.id)
            sb.append(getString(R.string.sync_item_line,
                item.title.take(16), st.state.label(), st.confirmedAssets, st.assets,
                if (st.failedAssets > 0) getString(R.string.sync_item_failed, st.failedAssets)
                else "")).append('\n')
        }
        sb.append('\n')
        sb.append(lines.joinToString("\n"))
        tvLog.text = sb.toString()
    }

    private fun append(line: String) {
        lines.add(line)
        while (lines.size > LOG_LINES) lines.removeAt(0)
        MainThread.post {
            render()
            // Follow the log only while Technical details is open; with it closed,
            // jumping the page to the bottom on every line would pull the rider away
            // from the buttons.
            if (findViewById<View>(R.id.syncTech).visibility == View.VISIBLE) {
                logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }

    private fun bytes(n: Long): String = when {
        n >= 1024L * 1024 -> "%.1f MB".format(n / (1024.0 * 1024.0))
        n >= 1024 -> "%d kB".format(n / 1024)
        else -> "$n B"
    }
}
