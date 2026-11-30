package org.explorink.gpsbridge.wallet

/**
 * Which panel a wallet is built for, and whether the board it would go to has
 * that panel (T-185).
 *
 * **Pure.** No Android, no BLE, no clock: the three-state rule is the whole
 * design here, and a rule only a phone can exercise is a rule nobody checks. A
 * second client lifts this file unchanged.
 *
 * ## Three states, not two
 *
 * Same rule as T-180 and `docs/ble-version-handshake.md`, "Both halves are
 * optional, and an absence is not a value":
 *
 *  1. the board named a panel -> build for it;
 *  2. the board named a panel the wallet is not built for -> say so, and send
 *     nothing that will be refused;
 *  3. the board has not said -> behave exactly as before T-185 (an empty wallet
 *     is built for `x4`, a non-empty one for its own panel) and let the device's
 *     own refusal be the message. Silence never blocks the rider.
 *
 * ## Why a mismatch has no automatic fix
 *
 * The asset IS the framebuffer: rotated and 1bpp-dithered at its final size, so
 * it cannot be rescaled on either side (`docs/wallet-format.md`, sections 1 and
 * 2). And the app keeps no source pages (`WalletStore.kt`, a share-target Uri is
 * not persistable), so it cannot re-render either. The only remedy is the rider
 * importing the pages again for the other device.
 */
object WalletPanelChoice {

    /** What the import should do. */
    sealed class Import {
        /** Build for [panel]. [fromBoard] false is state 3: nobody said, default kept. */
        data class Build(val panel: PanelProfile, val fromBoard: Boolean) : Import()

        /**
         * State 2 at import. The wallet holds documents for [wallet]; the board is
         * [board]. One wallet is one panel, so a new document cannot join it as
         * either panel without the device refusing one of the two halves.
         */
        data class Mismatch(val wallet: PanelProfile, val board: PanelProfile) : Import()
    }

    /**
     * The import decision. [board] is what [boardPanel] answered: the connected
     * board's live answer, else the record for the board this wallet goes to, else
     * null.
     */
    fun forImport(wallet: Wallet, board: PanelProfile?): Import {
        val empty = wallet.items.isEmpty()
        if (board == null) {
            return Import.Build(if (empty) Panels.default else wallet.panel, fromBoard = false)
        }
        if (empty) return Import.Build(board, fromBoard = true)
        if (wallet.panel.sameGeometry(board)) return Import.Build(wallet.panel, fromBoard = true)
        return Import.Mismatch(wallet.panel, board)
    }

    /**
     * State 2 for a wallet that already exists: the pair to name on the wallet
     * screen, or null when there is nothing to say -- an empty wallet, a board
     * that has not answered, or a board with the wallet's own panel.
     */
    fun mismatch(wallet: Wallet, board: PanelProfile?): Import.Mismatch? {
        if (board == null || wallet.items.isEmpty()) return null
        if (wallet.panel.sameGeometry(board)) return null
        return Import.Mismatch(wallet.panel, board)
    }

    /**
     * Which board's panel counts, in the maintainer's order (T-185, 2026-11-30):
     *
     *  1. the board connected right now -- [live] is its answer on this link, and
     *     [record] its last answer on an earlier one;
     *  2. else the board this wallet is paired to, when there is exactly one;
     *  3. else nobody, which is state 3.
     *
     * With two paired boards and neither connected, "the board this wallet goes
     * to" is a guess, so it is not made.
     */
    fun boardPanel(
        connectedAddress: String?,
        live: PanelProfile?,
        pairedAddresses: Collection<String>,
        record: (String) -> PanelProfile?,
    ): PanelProfile? {
        if (connectedAddress != null) {
            return live ?: record(connectedAddress)
        }
        val only = pairedAddresses.singleOrNull() ?: return null
        return record(only)
    }
}
