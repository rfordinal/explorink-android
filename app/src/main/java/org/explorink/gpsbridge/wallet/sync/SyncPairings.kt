package org.explorink.gpsbridge.wallet.sync

import org.explorink.gpsbridge.wallet.Json
import org.explorink.gpsbridge.wallet.WalletKeyStore
import java.io.File

/**
 * This phone's half of a pairing: its own static X25519 key, and the static public
 * key of every device that scanned it in.
 *
 * **The private key goes through a [WalletKeyStore]**, which on Android is the same
 * Keystore-wrapped vault the wallet key lives in (`docs/android-wallet.md` 16.2),
 * under its own alias and its own file. A hardware key that runs X25519 itself
 * would be better and is [open]: the firmware's `sync-channel.md` asks whether
 * Keystore can hold one at `minSdk 31`, and the answer was not settled here.
 *
 * **The device table is not secret** -- public keys and BLE addresses -- so it is
 * a plain JSON file beside the vault. It is still integrity-relevant: a swapped
 * key makes this phone talk to another device, which then fails the handshake,
 * because only the real device holds the matching private key. So a corrupted
 * table costs a re-pairing, never a leak.
 *
 * Pure: `java.io` and this app's own interfaces only.
 */
class SyncPairings(dir: File, private val keys: WalletKeyStore) {

    private val file = File(dir, FILE_NAME)

    /** This phone's static private key, created on first use. */
    fun phonePrivate(): ByteArray {
        file.parentFile?.mkdirs()
        return keys.loadOrCreateKey()
    }

    fun phonePublic(): ByteArray = X25519.publicKey(phonePrivate())

    /** Address (upper case) to the device's static public key. */
    fun devices(): Map<String, ByteArray> {
        if (!file.isFile) return emptyMap()
        return try {
            val o = Json.asMap(Json.parse(file.readText()))
            Json.asMap(o["devices"]).entries.associate { (k, v) ->
                k.uppercase() to hexToBytes(Json.asString(v))
            }.filterValues { it.size == 32 }
        } catch (e: Exception) {
            emptyMap()
        }
    }

    /**
     * The key to OPEN a session with the device at [address]. Falls back to the only
     * paired device when the address is unknown, as `tools/syncchannel.py` does:
     * a board can advertise under a different address after a re-flash, and the
     * handshake still proves which device answered.
     */
    fun deviceKey(address: String?): ByteArray? {
        val all = devices()
        if (address != null) all[address.uppercase()]?.let { return it }
        return if (all.size == 1) all.values.first() else null
    }

    fun remember(address: String, devicePublic: ByteArray) {
        val all = devices().toMutableMap()
        all[address.uppercase()] = devicePublic
        write(all)
    }

    fun forget(address: String) {
        val all = devices().toMutableMap()
        all.remove(address.uppercase())
        write(all)
    }

    private fun write(all: Map<String, ByteArray>) {
        file.parentFile?.mkdirs()
        val doc = linkedMapOf<String, Any?>(
            "version" to 1,
            "devices" to all.entries.associate { it.key to bytesToHex(it.value) },
        )
        val tmp = File(file.path + ".tmp")
        tmp.writeText(Json.write(doc) + "\n")
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    companion object {
        const val FILE_NAME = "sync-devices.json"

        fun bytesToHex(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }

        fun hexToBytes(s: String): ByteArray =
            ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }
}
