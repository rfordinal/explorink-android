package org.explorink.gpsbridge.wallet

import android.content.Context
import android.widget.TextView
import org.explorink.gpsbridge.R

/**
 * The list-row badge and meta line for one document, shared by the wallet list
 * and the document screen so the two can never word a state differently.
 *
 * Texts and treatments are Outline "Dizajn systém", "Riadok zoznamu": seven
 * badges for seven [SyncState]s, because the one a flattening would merge is
 * load-bearing (`USABLE_ON_DEVICE` is "the rider can read it", only
 * `FULLY_SYNCED` may say "On device"). The drawables are the ones the Map areas
 * zone badge already uses (TileQueueActivity.renderZoneBadge), so a wallet
 * badge and a zone badge in the same state look the same.
 */
object WalletBadge {

    fun apply(badge: TextView, st: WalletSyncQueue.ItemStatus?) {
        val c = badge.context
        val (bg, text, color) = when (st?.state) {
            null -> Triple(R.drawable.bg_device_plate_idle, "...", R.color.ui_graphite)
            SyncState.LOCAL_ONLY ->
                Triple(R.drawable.bg_device_plate_idle, c.getString(R.string.badge_local_only), R.color.ui_graphite)
            SyncState.QUEUED ->
                Triple(R.drawable.bg_device_plate_idle, c.getString(R.string.badge_queued), R.color.ui_graphite)
            SyncState.SYNCING ->
                Triple(R.drawable.bg_badge_progress,
                    c.getString(R.string.badge_sending, (st.fraction * 100).toInt()), R.color.ui_ink)
            SyncState.USABLE_ON_DEVICE ->
                Triple(R.drawable.bg_badge_progress, c.getString(R.string.badge_usable), R.color.ui_ink)
            SyncState.FULL_QUALITY_SYNCING ->
                Triple(R.drawable.bg_badge_progress, c.getString(R.string.badge_improving), R.color.ui_ink)
            SyncState.FULLY_SYNCED ->
                Triple(R.drawable.bg_badge_done, c.getString(R.string.badge_on_device), R.color.ui_on_ink)
            SyncState.ERROR ->
                Triple(R.drawable.bg_device_plate_halt, c.getString(R.string.badge_needs_you), R.color.ui_ink)
        }
        badge.setBackgroundResource(bg)
        badge.text = text
        badge.setTextColor(c.getColor(color))
    }

    /** "2 pages - 806 kB", plus "grey" for a grey document. Numbers only, mono. */
    fun meta(c: Context, item: WalletItem): String {
        val pages = c.resources.getQuantityString(R.plurals.wallet_pages, item.pageCount, item.pageCount)
        val base = c.getString(R.string.wallet_row_meta, pages, bytes(item.rawBytes))
        return if (item.grey) c.getString(R.string.wallet_row_meta_grey, base) else base
    }

    /** A symbology as a person writes it: "QR", "PDF417", "AZTEC", not "qr". */
    fun symbology(raw: String): String = raw.uppercase(java.util.Locale.ROOT)

    /** kB and MB, never a raw byte count: this is a line a person reads. */
    fun bytes(n: Long): String = when {
        n >= 1024L * 1024 -> "%.1f MB".format(n / (1024.0 * 1024.0))
        n >= 1024 -> "%d kB".format(n / 1024)
        else -> "$n B"
    }
}
