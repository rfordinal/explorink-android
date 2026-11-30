package org.explorink.gpsbridge.wallet

/**
 * One e-ink panel, physical (storage) and logical (reading) geometry.
 *
 * Port of `PanelProfile` in `tools/walletgen.py` and the only place in the app a
 * screen size is written down. `rowBytes` and `assetBytes` are derived, never
 * typed.
 *
 * The panel is physically landscape; portrait is a logical orientation only, so
 * the logical portrait tile is the physical size with the axes swapped
 * (`docs/wallet-format.md`, "Two geometries").
 */
class PanelProfile(val name: String, val width: Int, val height: Int) {

    /** 1bpp stride of one physical row. */
    val rowBytes: Int = (width + 7) / 8

    /** One whole screen, packed. 48,000 B on X4, 52,272 B on X3. */
    val assetBytes: Int = rowBytes * height

    /** Logical portrait tile width == physical height. */
    val tileW: Int = height

    /** Logical portrait tile height == physical width. */
    val tileH: Int = width

    /** Bytes in one RLE band: whole physical rows. */
    fun bandBytes(bandRows: Int): Int = bandRows * rowBytes

    /** Bands needed to cover the panel. The last one may be short (X3 is). */
    fun bandCount(bandRows: Int): Int = (height + bandRows - 1) / bandRows

    /**
     * Same pixels, whatever the label. What the device's own check compares
     * (`panelMatches()`, `WalletAsset.h`): it never reads the name.
     */
    fun sameGeometry(other: PanelProfile): Boolean =
        width == other.width && height == other.height

    /** "960 x 540". What the rider is shown: a size, never a model name. */
    val sizeLabel: String get() = "$width x $height"

    override fun toString(): String =
        "PanelProfile($name, ${width}x$height, $rowBytes B/row, $assetBytes B/asset)"
}

/**
 * Verified, read off the firmware SDK
 * (`freeink-sdk/libs/display/FreeInkDisplay/include/FreeInkDisplay.h:47-54`).
 * Adding a panel is one entry here; nothing else in the pipeline knows a screen
 * size. Kept in the same order and with the same numbers as `PANELS` in
 * `tools/walletgen.py`.
 */
object Panels {

    val X4 = PanelProfile("x4", 800, 480)
    val X3 = PanelProfile("x3", 792, 528)

    /**
     * LilyGo T5 S3 Pro, 960x540: 120 B/row, 64,800 B a screen. The same numbers
     * as `PANELS["t5s3"]` in `tools/walletgen.py` and `kPanelT5S3` in the
     * firmware's `WalletAsset.h`. Read off the device: its framebuffer is
     * 64,800 B and `CMD:SCREENSHOT` returns exactly that.
     */
    val T5S3 = PanelProfile("t5s3", 960, 540)

    const val DEFAULT_NAME = "x4"

    private val byName = linkedMapOf("x4" to X4, "x3" to X3, "t5s3" to T5S3)

    fun byName(name: String): PanelProfile =
        byName[name] ?: throw IllegalArgumentException(
            "unknown panel '$name'; known: ${byName.keys.sorted().joinToString(", ")}")

    fun known(name: String): PanelProfile? = byName[name]

    val default: PanelProfile get() = X4

    /**
     * The profile for a panel stated as a name and a size -- by a manifest, or by
     * the device.
     *
     * **The numbers win over the name.** A known name with its own numbers is that
     * profile; anything else is built from the numbers and keeps the name as a
     * label. Same rule the device answers by (T-185): the name is ours and may be
     * new to this app, the numbers are what the header check compares.
     */
    fun resolve(name: String, width: Int, height: Int): PanelProfile {
        val k = byName[name]
        if (k != null && k.width == width && k.height == height) return k
        return PanelProfile(name, width, height)
    }

    /** What a device may call its panel. `kPanelNameBufBytes` is 12 with the NUL. */
    private val NAME = Regex("^[a-z0-9_-]{1,11}$")

    /** No panel in the line is near this; a bigger number is a corrupt line. */
    private const val MAX_SIDE = 4096

    /**
     * `name,width,height,rowBytes,assetBytes` -- the field the device sends in
     * `INFO panel=` and in `ERR wrong panel <field>` (firmware `WalletAsset.h`,
     * `formatPanelField`).
     *
     * Null for anything that does not parse **or does not add up**: this app
     * derives `rowBytes` and `assetBytes` from the size, so a field whose own
     * numbers disagree with that derivation names a panel this pipeline cannot
     * build for, and building for it would only produce assets the device then
     * refuses. Null is the honest "has not said".
     */
    fun fromField(field: String?): PanelProfile? {
        if (field == null) return null
        val parts = field.trim().split(',')
        if (parts.size != 5) return null
        val name = parts[0]
        if (!NAME.matches(name)) return null
        val w = parts[1].toIntOrNull() ?: return null
        val h = parts[2].toIntOrNull() ?: return null
        val row = parts[3].toIntOrNull() ?: return null
        val bytes = parts[4].toLongOrNull() ?: return null
        if (w <= 0 || h <= 0 || w > MAX_SIDE || h > MAX_SIDE) return null
        val p = resolve(name, w, h)
        if (row != p.rowBytes || bytes != p.assetBytes.toLong()) return null
        return p
    }

    private const val WRONG_PANEL = "wrong panel"

    /**
     * The panel inside a wrong-panel refusal: `ERR wrong panel t5s3,960,540,120,64800`,
     * with or without the `ERR ` the transport keeps on its failure reasons.
     *
     * Null for a bare `wrong panel` (a firmware from before T-185, or a board whose
     * renderer answered zero) and for every other reason. The refusal is the only
     * place the phone hears the panel inside the wallet connection: the wallet
     * screen runs no `info` console (`docs/sync-channel.md`, "Where the channel
     * lives").
     */
    fun fromRefusal(reason: String?): PanelProfile? {
        if (reason == null) return null
        val r = reason.trim().removePrefix("ERR ").trim()
        if (!r.startsWith("$WRONG_PANEL ")) return null
        return fromField(r.removePrefix("$WRONG_PANEL ").trim())
    }

    /** True for any wrong-panel refusal, with or without the field. */
    fun isWrongPanel(reason: String?): Boolean {
        if (reason == null) return false
        val r = reason.trim().removePrefix("ERR ").trim()
        return r == WRONG_PANEL || r.startsWith("$WRONG_PANEL ")
    }
}
