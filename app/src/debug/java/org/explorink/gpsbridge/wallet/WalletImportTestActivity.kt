package org.explorink.gpsbridge.wallet

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.TextView
import java.io.File

/**
 * Imports every image in `files/import-test/` as its own document, through the
 * same [WalletImporter.importImages] the share sheet and the gallery picker use.
 * Debug builds only (`src/debug`), for the T-2124 hardware pass: fifty documents
 * through the gallery picker is fifty dialogs, and the point of the pass is the
 * device holding fifty, not the picker.
 *
 * ```
 * adb push sheet.png /data/local/tmp/
 * adb shell run-as org.explorink.gpsbridge mkdir -p files/import-test
 * adb shell run-as org.explorink.gpsbridge cp /data/local/tmp/sheet.png files/import-test/
 * adb shell "am start -S -n org.explorink.gpsbridge/.wallet.WalletImportTestActivity \
 *     --es panel t5s3 --ez grey true --es tone photo"
 * adb exec-out run-as org.explorink.gpsbridge cat files/import-test/result.txt
 * ```
 *
 * Extras: `panel` (x4, x3, t5s3; default: none, which is the importer's "no
 * board has said"), `grey` (default false), `tone` (document, photo), `delete`
 * (default true: an image is removed once imported, so a second run does not
 * import it twice). Titles are the file names. One line per image in
 * `result.txt`: `ok <title> <item id>` or `failed <title> <reason>`.
 */
class WalletImportTestActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val view = TextView(this)
        setContentView(view)
        val panelName = intent.getStringExtra("panel")
        val grey = intent.getBooleanExtra("grey", false)
        val tone = if (intent.getStringExtra("tone") == "photo") WalletPipeline.Tone.PHOTO
        else WalletPipeline.Tone.DOCUMENT
        val delete = intent.getBooleanExtra("delete", true)
        val dir = File(filesDir, "import-test")
        val result = File(dir, "result.txt")
        Thread {
            val lines = StringBuilder()
            val images = (dir.listFiles() ?: emptyArray())
                .filter { it.isFile && it.name.substringAfterLast('.').lowercase() in setOf("png", "jpg", "jpeg") }
                .sortedBy { it.name }
            val store = WalletImporter.store(this)
            val panel = panelName?.let { Panels.byName(it) }
            for (img in images) {
                val title = img.nameWithoutExtension
                val outcome = WalletImporter.importImages(this, store, listOf(Uri.fromFile(img)), title,
                    grey = grey, tone = tone, boardPanel = panel)
                val line = when (outcome) {
                    is WalletImporter.Outcome.Ok -> "ok $title ${outcome.item.id}"
                    is WalletImporter.Outcome.Failed -> "failed $title ${outcome.message}"
                    else -> "failed $title ${outcome.javaClass.simpleName}"
                }
                Log.i(TAG, line)
                lines.append(line).append('\n')
                if (delete && outcome is WalletImporter.Outcome.Ok) img.delete()
                runOnUiThread { view.text = lines.toString() }
            }
            lines.append("done ${images.size}\n")
            result.writeText(lines.toString())
            runOnUiThread { view.text = lines.toString() }
        }.start()
    }

    companion object {
        private const val TAG = "WalletImportTest"
    }
}
