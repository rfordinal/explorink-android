package org.explorink.gpsbridge.wallet

/**
 * What goes on the wire for a sealed sync: **plaintext**, whatever this phone
 * stores.
 *
 * Since T-2095/T-2096 the device makes its own K and seals what arrives: an asset
 * whose header already says "encrypted" is refused (`IngestStatus::Encrypted`,
 * firmware `WalletAssetIngest.h`). This phone still writes its own tree encrypted
 * under its own K (`Aes256CtrCipher`). So a send through the channel opens each
 * asset first: it keeps its 32-byte header, with `flags` bits 0 and 1 cleared, and
 * its body becomes the plaintext bitmap. CTR, so the length does not change and
 * the header's `sha256_prefix` (which always covered the plaintext) still holds.
 *
 * **The list of documents is not converted here any more.** Since T-2124 it goes
 * out as manifest v3 files made from the model at plan time ([WalletV3],
 * [WalletSyncPlan.manifestAssets]), already plaintext and never on disk, so they
 * pass through like a cleartext asset. The phone's own `manifest.enc` is never
 * sent: the device refuses `wallet/manifest.json` now.
 *
 * The confidentiality on the air is the channel's job, not this file's: every byte
 * of it goes inside a Noise transport message.
 *
 * **This is the minimum T-174 needs, not T-173.** The phone still holds K and still
 * stores ciphertext; T-173 is the task that drops K and moves at-rest protection to
 * a non-exportable Keystore key. Asset ids stay the ones this phone made (an
 * encrypted tree's ids are "enc"-scoped); the device stores a file under the name
 * it is sent and does not re-derive ids.
 *
 * Pure: no Android import.
 */
class PlainOutbound(
    private val cipher: AssetCipher,
) {

    /** The job as it should cross the channel. */
    fun convert(job: SendJob): SendJob {
        val path = job.relPath
        if (!path.endsWith(".dat") || job.bytes.size < WalletFormat.ASSET_HEADER_LEN) return job
        val header = job.bytes.copyOfRange(0, WalletFormat.ASSET_HEADER_LEN)
        val flags = WalletFormat.flagsOfHeader(header)
        if (flags and WalletFormat.FLAG_ENCRYPTED == 0) return job
        val assetId = path.substringAfterLast('/').removeSuffix(".dat")
        val body = job.bytes.copyOfRange(WalletFormat.ASSET_HEADER_LEN, job.bytes.size)
        val plain = cipher.open(assetId, header, body)
        val outHeader = header.copyOf()
        outHeader[FLAGS_OFFSET] =
            (flags and (WalletFormat.FLAG_ENCRYPTED or WalletFormat.FLAG_CONTENT_IV).inv()).toByte()
        val out = outHeader + plain
        return SendJob(path, out, WalletFormat.sha256Hex(out))
    }

    companion object {
        /** `flags` is byte 20 of the asset header (`WalletFormat.buildAssetHeader`). */
        const val FLAGS_OFFSET = 20
    }
}
