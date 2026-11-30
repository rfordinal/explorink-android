package org.explorink.gpsbridge.wallet

import java.io.File

/**
 * What each board last said its panel is, keyed by BLE address (T-185).
 *
 * **Why it is remembered at all.** The board says its panel in two places only:
 * `INFO panel=` from the map and tile sync consoles, and `ERR wrong panel
 * <field>` when it refuses a wallet asset. Neither arrives at import time -- the
 * board is often not connected then -- and the first never arrives in the
 * connection that sends documents, because the wallet screen runs no `info`
 * console (`docs/sync-channel.md`, "Where the channel lives"). A live,
 * per-connection value cannot gate a sync or an import, so the last answer is
 * kept.
 *
 * **What it is not.** Not an inventory of boards, not a cache to reason about,
 * and never written from a model name, a firmware version or a guess. The only
 * two writers are [fromInfo] and [fromRefusal], each taking the board's own
 * words. Every new answer overwrites the old one. No record is state 3: the app
 * behaves exactly as before T-185.
 *
 * **Not secret**: a BLE address and a screen size, the same number a screenshot
 * gives. A plain JSON file beside the pairing table, which uses the same key.
 *
 * Pure `java.io`, so it runs in a laptop unit test and lifts to a second client.
 */
class BoardPanels(dir: File) {

    private val file = File(dir, FILE_NAME)

    /** The board's last answer, or null when it never gave one. */
    fun panelOf(address: String?): PanelProfile? {
        if (address == null) return null
        return Panels.fromField(read()[address.uppercase()])
    }

    /** From an `INFO panel=` value. False, and nothing written, when it does not parse. */
    fun fromInfo(address: String?, field: String?): Boolean =
        store(address, Panels.fromField(field))

    /** From a refusal reason. False, and nothing written, for any other reason. */
    fun fromRefusal(address: String?, reason: String?): Boolean =
        store(address, Panels.fromRefusal(reason))

    private fun store(address: String?, panel: PanelProfile?): Boolean {
        if (address.isNullOrBlank() || panel == null) return false
        val key = address.uppercase()
        val field = fieldOf(panel)
        val all = read().toMutableMap()
        if (all[key] == field) return true
        all[key] = field
        file.parentFile?.mkdirs()
        val doc = linkedMapOf<String, Any?>("version" to 1, "boards" to all)
        WalletStore.writeAtomic(file, (Json.write(doc) + "\n").toByteArray())
        return true
    }

    /**
     * One bad entry costs that entry, not the file, and an unreadable file is moved
     * aside rather than written over -- the same rule as the pairing table.
     */
    private fun read(): Map<String, String> {
        if (!file.isFile) return emptyMap()
        val boards = try {
            Json.asMap(Json.asMap(Json.parse(file.readText()))["boards"])
        } catch (e: Exception) {
            file.renameTo(File(file.path + ".corrupt"))
            return emptyMap()
        }
        val out = LinkedHashMap<String, String>()
        for ((k, v) in boards) {
            val s = v as? String ?: continue
            out[k.uppercase()] = s
        }
        return out
    }

    companion object {
        const val FILE_NAME = "board-panels.json"

        /** The device's own field format, so the file reads like the wire. */
        fun fieldOf(p: PanelProfile): String =
            "${p.name},${p.width},${p.height},${p.rowBytes},${p.assetBytes}"
    }
}
