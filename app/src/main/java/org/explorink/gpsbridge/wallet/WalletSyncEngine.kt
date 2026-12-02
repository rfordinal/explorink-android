package org.explorink.gpsbridge.wallet

/**
 * Drives one [WalletTransport] over one [WalletSyncQueue] (brief section 51).
 *
 * The engine owns the loop, the retries and the persistence hook. It does not own
 * the wire and it does not own the priorities: the queue decides what is next, a
 * transport moves bytes, and the engine's whole job is "send the next pending
 * asset, and only believe the device".
 *
 * Callback driven and single-threaded on purpose -- the same shape as
 * `TileFetcher`, for the same reason: every transport callback arrives on the
 * thread the caller pumps from, so there is no lock anywhere and the state machine
 * can be unit tested by hand-driving a fake transport.
 *
 * Switching transport mid-sync **continues** (brief section 30). The proof is
 * structural, not a special case: the in-flight asset was never confirmed, so it
 * is simply pending again, and the next [pump] hands it to whichever transport is
 * installed. Nothing is reset and nothing restarts from the beginning.
 */
class WalletSyncEngine(
    private val bytes: AssetBytes,
    private val listener: Listener,
    /** Called after every ledger change so the caller can persist `state.json`. */
    private val persist: (WalletSyncQueue) -> Unit = {},
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    companion object {
        /**
         * Passes over the queue before giving up.
         *
         * Three, not "retry forever": a wallet sync is a foreground thing the rider
         * is watching, and an asset that failed twice is failing for a reason the
         * next attempt will hit too. Ending with a visible ERROR beats a spinner.
         */
        const val MAX_PASSES = 3
    }

    /** Where the file bytes come from. A seam so the engine needs no filesystem. */
    interface AssetBytes {
        /** The asset's file, or null when it is gone from the tree. */
        fun read(a: SyncAsset): ByteArray?
    }

    interface Listener {
        fun onSyncStarted(transport: String, pendingAssets: Int, pendingBytes: Long) {}

        /**
         * The card holds a manifest of the other kind, so this sync would not do what
         * the rider thinks. Reported before a single byte moves, and the run does not
         * start unless the rider says so.
         */
        fun onManifestConflict(conflict: ManifestConflict) {}

        /** One asset's progress. [sent] is bytes the wire took, not bytes confirmed. */
        fun onAssetProgress(a: SyncAsset, sent: Int, total: Int) {}

        /** The device confirmed this asset. The only place "on device" begins. */
        fun onAssetConfirmed(a: SyncAsset, transport: String, detail: String) {}

        fun onAssetFailed(a: SyncAsset, reason: String) {}

        /**
         * The device refused an asset as built for another panel (T-185). [reason]
         * is its words, which since T-185 carry its panel
         * (`ERR wrong panel t5s3,960,540,120,64800`); the run has already stopped.
         */
        fun onWrongPanel(reason: String) {}

        /** Nothing left to do, or stopped. [reason] is for the log and the screen. */
        fun onSyncFinished(confirmed: Int, failed: Int, remaining: Int, reason: String) {}

        /** Anything the screen should redraw on. */
        fun onQueueChanged() {}
    }

    /** How fast this run is going, for the screens. Reset on every start. */
    val rate = WalletSyncRate(clock)

    var queue: WalletSyncQueue = WalletSyncQueue(emptyList())
        private set

    var transport: WalletTransport? = null
        private set

    var running: Boolean = false
        private set

    /**
     * Which manifest this phone's wallet is written as. Set from the wallet whenever
     * the plan is rebuilt.
     */
    var localManifest: ManifestKind = ManifestKind.CLEARTEXT

    /**
     * Which manifest the **card** holds, as last probed. [ManifestKind.UNKNOWN] until
     * somebody asks a transport that can answer -- BLE never can.
     *
     * Deliberately a plain field set from outside: probing is a blocking round trip and
     * the engine owns no I/O and no threads (`docs/android-wallet.md`, "iOS notes").
     */
    var cardManifest: ManifestKind = ManifestKind.UNKNOWN

    /**
     * The rider chose to sync onto a card that disagrees. Set only by an explicit
     * [start] with `ignoreManifestConflict`, and cleared by every plan change so one
     * decision never covers a later, different conflict.
     */
    private var conflictAccepted = false

    /**
     * The disagreement, or null. **The whole state, in one place**: a cleartext sync
     * onto a card holding `manifest.enc` lands, verifies, and stays invisible
     * (`docs/wallet-plan.md` 7l), so this is as much a part of "where the sync stands"
     * as the pending count is.
     */
    val manifestConflict: ManifestConflict?
        get() = WalletManifestConflict.of(localManifest, cardManifest)

    /** Assets confirmed and assets failed in this run, for the finish line. */
    private var confirmedThisRun = 0
    private var failedThisRun = 0
    private var pass = 1

    /**
     * `ERR missing` heals this run has done. One is enough: after it every list page
     * and chunk has been resent and the device said OK to each, so a second
     * `missing` is a card that loses files, and resending in a loop would hide that.
     */
    private var healedThisRun = 0

    /** Guards a callback that arrives after a stop or a transport switch. */
    private var generation = 0

    fun setQueue(q: WalletSyncQueue) {
        // Mid-run, the new queue inherits what the run needs: the transport's
        // "assets only", and a root resend still owed this session (a "Queue all"
        // swaps the queue under a running engine). Between runs the caller's plan
        // decides both: a stopped Wi-Fi transport stays installed here, and copying
        // its "assets only" onto a Bluetooth plan made that plan read "nothing
        // pending" (T-2124 app review round 2, 1 and 5).
        if (running) {
            transport?.let { q.assetsOnly = !it.carriesList }
            if (queue.rootResendPending) q.resendRoot()
        }
        queue = q
        // A new plan may be a different wallet: an acceptance of the old conflict is
        // not consent to this one.
        conflictAccepted = false
        listener.onQueueChanged()
    }

    /**
     * Install a transport. Safe mid-sync: whatever is in flight is cancelled, and
     * because it was never confirmed the queue still lists it as pending.
     */
    fun useTransport(t: WalletTransport?) {
        if (t === transport) return
        generation++
        transport?.cancel()
        queue.release()
        transport = t
        if (t != null) queue.assetsOnly = !t.carriesList
        if (running) {
            // Keep the pass count: a switch is not a fresh start, it is the same run
            // on a different pipe.
            pump()
        }
    }

    /**
     * Begin a run.
     *
     * [ignoreManifestConflict] is the rider's answer to [manifestConflict], and it has
     * to be passed explicitly every time: a sync that would land and stay invisible is
     * a decision, not a default. Without it the run **does not start** and the reason
     * says why -- which is the whole difference from 2026-08-19, when 25 files went over
     * in six and a half minutes and changed nothing the rider could see.
     */
    fun start(ignoreManifestConflict: Boolean = false) {
        if (running) return
        val t = transport
        if (t == null || !t.isReady()) {
            listener.onSyncFinished(0, 0, queue.pending().size,
                if (t == null) "no transport" else "${t.label} not ready")
            return
        }
        if (ignoreManifestConflict) conflictAccepted = true
        val conflict = manifestConflict
        if (conflict != null) {
            listener.onManifestConflict(conflict)
            if (!conflictAccepted) {
                listener.onSyncFinished(0, 0, queue.pending().size,
                    "manifest conflict: ${conflict.message}")
                return
            }
        }
        running = true
        confirmedThisRun = 0
        failedThisRun = 0
        pass = 1
        healedThisRun = 0
        // A run measures itself. Nothing carries over from the last one: the interval,
        // the screen state and the distance may all be different.
        rate.start()
        queue.clearErrors()
        // Every session sends the root, so the device's own check of the card runs
        // every time (WalletSyncQueue.resendRoot). A transport that cannot carry the
        // list sends assets only, and the root stays due for the next Bluetooth run.
        queue.assetsOnly = !t.carriesList
        queue.resendRoot()
        val totals = queue.totals()
        listener.onSyncStarted(t.name, totals.pendingAssets, totals.pendingBytes)
        pump()
    }

    fun stop(reason: String = "stopped") {
        if (!running) return
        generation++
        running = false
        transport?.cancel()
        queue.release()
        transport?.releaseFastLink()
        listener.onSyncFinished(confirmedThisRun, failedThisRun, queue.pending().size, reason)
        listener.onQueueChanged()
    }

    // --- the loop ----------------------------------------------------------

    /** Reentrancy guard, so a synchronous transport loops instead of recursing. */
    private var pumping = false
    private var pumpAgain = false

    /**
     * Send the next pending asset. A trampoline, not recursion.
     *
     * A transport whose callbacks come back on the caller's thread -- a test double,
     * a future USB pipe, the Wi-Fi transport with a direct executor -- would
     * otherwise nest one frame per asset for the whole wallet. Correct behaviour must
     * not depend on the transport being asynchronous.
     */
    private fun pump() {
        if (pumping) {
            pumpAgain = true
            return
        }
        pumping = true
        try {
            do {
                pumpAgain = false
                pumpOne()
            } while (pumpAgain)
        } finally {
            pumping = false
        }
    }

    private fun pumpOne() {
        if (!running) return
        val t = transport
        if (t == null) {
            finish("no transport")
            return
        }
        if (!t.isReady()) {
            finish("${t.label} went away")
            return
        }

        val a = queue.takeNext()
        if (a == null) {
            // Nothing sendable. Either everything landed, or what is left already
            // failed this pass -- in which case one more pass is worth it, because
            // the usual cause is a link that came back.
            val stuck = queue.pending().isNotEmpty()
            if (stuck && pass < MAX_PASSES) {
                pass++
                queue.clearErrors()
                pump()
                return
            }
            finish(if (stuck) "gave up after $pass passes" else "everything confirmed")
            return
        }

        val data = bytes.read(a)
        if (data == null) {
            // The file is gone: the wallet changed under the run. Not an error to
            // retry -- the plan is stale and the caller has to rebuild it.
            queue.fail(a.key, "file missing")
            failedThisRun++
            listener.onAssetFailed(a, "file missing")
            listener.onQueueChanged()
            pump()
            return
        }
        if (data.size != a.bytes) {
            queue.fail(a.key, "size changed: ${data.size} on disk, plan says ${a.bytes}")
            failedThisRun++
            listener.onAssetFailed(a, "size changed")
            listener.onQueueChanged()
            pump()
            return
        }

        val gen = generation
        t.send(SendJob(a.relPath, data, a.sha256), object : SendCallback {
            override fun onProgress(sentBytes: Int) {
                if (gen != generation) return
                queue.progress(a.key, sentBytes)
                listener.onAssetProgress(a, sentBytes, a.bytes)
            }

            override fun onConfirmed(detail: String) {
                if (gen != generation) return
                queue.confirm(a, t.name, clock())
                // The root's verdict can say the card holds files this board's
                // ledger calls delivered and the device will not draw. Dropped
                // before the persist, so a kill here does not keep the lie.
                if (a.isRoot) {
                    WalletSyncQueue.unsealedOf(detail)?.let { queue.forgetUnsealed(it) }
                }
                rate.confirmed(a.bytes)
                confirmedThisRun++
                persist(queue)
                listener.onAssetConfirmed(a, t.name, detail)
                listener.onQueueChanged()
                pump()
            }

            override fun onFailed(reason: String, retryable: Boolean) {
                if (gen != generation) return
                if (a.isRoot && WalletSyncQueue.isMissingRefusal(reason) && healedThisRun == 0) {
                    // The card lacks a file this board's ledger says it holds. The
                    // device kept its old list; forget every list page and chunk and
                    // send them again, then the root, in this same pass -- the queue
                    // puts them all ahead of the assets (docs/tasks/T-2124.md, "Phone
                    // sync"). Not counted as a failure: nothing is wrong yet.
                    healedThisRun++
                    queue.fail(a.key, reason)
                    queue.forgetListsAndChunks()
                    persist(queue)
                    listener.onAssetFailed(a, reason)
                    listener.onQueueChanged()
                    pump()
                    return
                }
                queue.fail(a.key, reason)
                failedThisRun++
                persist(queue)
                listener.onAssetFailed(a, reason)
                listener.onQueueChanged()
                // One panel per wallet, so the device refuses every asset after this
                // one too. Stopping here is the rule "do not send assets that are
                // going to be refused" (T-185), applied to the one answer that
                // arrives inside the wallet connection.
                if (Panels.isWrongPanel(reason)) {
                    listener.onWrongPanel(reason)
                    finish("${t.label}: $reason")
                    return
                }
                if (!retryable) {
                    finish("${t.label}: $reason")
                    return
                }
                pump()
            }
        })
    }

    private fun finish(reason: String) {
        running = false
        queue.release()
        // The queue is done, so the radio can slow down. Held for the whole queue and
        // not per asset: see WalletTransport.releaseFastLink.
        transport?.releaseFastLink()
        listener.onSyncFinished(confirmedThisRun, failedThisRun, queue.pending().size, reason)
        listener.onQueueChanged()
    }
}
