package org.explorink.gpsbridge.wallet

import java.security.MessageDigest

/**
 * The wallet as manifest v3 files: a root, list pages and chunks
 * (`docs/wallet-format.md`, section 8; T-2124).
 *
 * The phone keeps its wallet as one model ([Wallet]) and one manifest at rest, as
 * before. What changed is what it **sends**: the device reads its list one file of
 * at most 8 KB at a time, so the list goes out as these files, made here in RAM at
 * plan time and never written to the phone's disk -- they are plaintext and hold
 * every title.
 *
 * **Byte for byte what `tools/walletgen.py` `split_manifest()` writes.** A list
 * page's or chunk's name is `sha256(its bytes)[0:8]`, so one byte of difference is
 * a different file name, and the parity fixtures stop matching. The rules, all of
 * them part of the format: compact JSON ([Json.writeCompact]); chunks packed next
 * fit in display order, a page never split; runs `[chunkId, firstPage, pageCount,
 * codeCount]`; list pages packed next fit; no `sortOrder`.
 *
 * Packing is from scratch every time. A stable placement that keeps unchanged
 * chunks' names across an edit is planned (`docs/tasks/T-2124.md`, "Chunk
 * packing", incremental) and not built: today a delete or reorder renames the
 * chunks after it, which costs bytes on the wire and nothing in correctness.
 */
object WalletV3 {

    /** Every board opens a sealed file of at most this many bytes. */
    const val SEALED_FILE_MAX = 8192
    private const val ENVELOPE_LEN = 26
    private const val TAG_LEN = 16
    /** The plaintext budget, derived -- never a second number (`WalletCrypto.h`). */
    const val PLAIN_FILE_MAX = SEALED_FILE_MAX - ENVELOPE_LEN - TAG_LEN

    const val FORMAT_VERSION = 3

    class Files(
        val root: ByteArray,
        /** In root order. */
        val lists: List<Pair<String, ByteArray>>,
        /** In packing order. */
        val chunks: List<Pair<String, ByteArray>>,
    )

    /** One record does not fit a file on its own: the edit that made it is refused. */
    class TooBig(val bytes: Int) :
        IllegalArgumentException("a manifest record is $bytes bytes, over the $PLAIN_FILE_MAX B budget")

    fun idOf(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).copyOf(8)
            .joinToString("") { "%02x".format(it) }

    private fun compact(v: Any?): ByteArray = Json.writeCompact(v).toByteArray(Charsets.US_ASCII)

    private fun <T> nextFit(records: List<T>, wrap: (List<T>) -> Any?): List<List<T>> {
        val out = ArrayList<List<T>>()
        var cur = ArrayList<T>()
        for (rec in records) {
            val trial = ArrayList(cur).apply { add(rec) }
            if (compact(wrap(trial)).size <= PLAIN_FILE_MAX) {
                cur = trial
                continue
            }
            if (cur.isEmpty()) throw TooBig(compact(wrap(listOf(rec))).size)
            out.add(cur)
            cur = arrayListOf(rec)
            val alone = compact(wrap(cur)).size
            if (alone > PLAIN_FILE_MAX) throw TooBig(alone)
        }
        if (cur.isNotEmpty()) out.add(cur)
        return out
    }

    private fun codesOf(page: Map<String, Any?>): Int = (page["codes"] as? List<*>)?.size ?: 0

    /** The wallet's v3 files. Throws [TooBig] when a page or an entry cannot fit. */
    fun split(wallet: Wallet): Files {
        val items = wallet.items.map { it.toJson() }

        val recs = ArrayList<LinkedHashMap<String, Any?>>()
        val owners = ArrayList<Pair<String, Int>>()
        for (item in items) {
            val id = item["id"] as String
            @Suppress("UNCHECKED_CAST")
            val pages = item["pages"] as List<Map<String, Any?>>
            for ((n, page) in pages.withIndex()) {
                val rec = linkedMapOf<String, Any?>("item" to id, "page" to n)
                rec.putAll(page)
                recs.add(rec)
                owners.add(id to n)
            }
        }
        val chunks = ArrayList<Pair<String, ByteArray>>()
        val where = HashMap<Pair<String, Int>, String>()
        var k = 0
        for (group in nextFit(recs) { linkedMapOf("pages" to it) }) {
            val blob = compact(linkedMapOf("pages" to group))
            val cid = idOf(blob)
            chunks.add(cid to blob)
            repeat(group.size) { where[owners[k++]] = cid }
        }

        val entries = ArrayList<LinkedHashMap<String, Any?>>()
        for (item in items) {
            val id = item["id"] as String
            @Suppress("UNCHECKED_CAST")
            val pages = item["pages"] as List<Map<String, Any?>>
            val runs = ArrayList<MutableList<Any?>>()
            for ((n, page) in pages.withIndex()) {
                val cid = where.getValue(id to n)
                val last = runs.lastOrNull()
                if (last != null && last[0] == cid) {
                    last[2] = (last[2] as Int) + 1
                    last[3] = (last[3] as Int) + codesOf(page)
                } else {
                    runs.add(mutableListOf(cid, n, 1, codesOf(page)))
                }
            }
            val entry = LinkedHashMap<String, Any?>()
            for ((key, value) in item) if (key != "pages" && key != "sortOrder") entry[key] = value
            entry["pageCount"] = pages.size
            entry["codeCount"] = pages.sumOf { codesOf(it) }
            entry["runs"] = runs
            entries.add(entry)
        }
        val lists = ArrayList<Pair<String, ByteArray>>()
        val rootLists = ArrayList<List<Any?>>()
        for (group in nextFit(entries) { linkedMapOf("items" to it) }) {
            val blob = compact(linkedMapOf("items" to group))
            val lid = idOf(blob)
            lists.add(lid to blob)
            rootLists.add(listOf(lid, group.size))
        }
        val p = wallet.panel
        val root = compact(linkedMapOf<String, Any?>(
            "formatVersion" to FORMAT_VERSION,
            "walletVersion" to wallet.walletVersion,
            "panel" to linkedMapOf<String, Any?>(
                "name" to p.name,
                "width" to p.width,
                "height" to p.height,
                "rowBytes" to p.rowBytes,
                "assetBytes" to p.assetBytes,
            ),
            "lists" to rootLists,
        ))
        if (root.size > PLAIN_FILE_MAX) throw TooBig(root.size)
        return Files(root, lists, chunks)
    }

    /** `wallet/index.json`, `wallet/l/<id>.json`, `wallet/m/<id>.json`. */
    const val ROOT_REL_PATH = "wallet/index.json"
    fun listRelPath(id: String) = "wallet/l/$id.json"
    fun chunkRelPath(id: String) = "wallet/m/$id.json"
}
