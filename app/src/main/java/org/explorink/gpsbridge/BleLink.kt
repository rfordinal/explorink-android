package org.explorink.gpsbridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import java.util.UUID

/**
 * BLE central for the ExplorInk X4's map service: position out, console and tile
 * transfers both ways.
 *
 * No pairing, no bonding, no encryption -- the firmware advertises the service
 * with no security (see `BlePositionServer.h`), and the channel is 0.5-1 m of
 * air inside a handlebar bag.
 *
 * Five characteristics, all on the one connection (`docs/ble-map-transfer-protocol.md`):
 *
 *  - `...0002` position, write only. 21 bytes per fix.
 *  - `...0003` command console, write out and **indicate in**. The device sends
 *    `NEED_TILES <n>` here unprompted when the rider asks for missing tiles.
 *  - `...0004` transfer frames, write only.
 *  - `...0005` transfer status, indicate in: `RDY`/`OK`/`ERR`.
 *  - `...0006` this app's own version, write only, once per connection.
 *
 * All but the position characteristic are optional at discovery: an older
 * firmware build has only that one, and the bridge must still work against it.
 *
 * The device also publishes the Bluetooth SIG Device Information Service
 * (`0x180A`) with its firmware revision and model number -- a separate service,
 * read here as the other half of the version handshake
 * (`docs/ble-version-handshake.md`).
 *
 * ## One GATT operation at a time
 *
 * Android runs exactly one GATT operation per connection and reports it on a
 * callback; issuing a second before the first completes loses it silently. With
 * position writes, console writes, transfer chunks, CCCD writes and the MTU
 * exchange all in play, that is no longer something a single "is a write
 * pending" flag can express, so every operation goes through one queue
 * ([opQueue], a [GattOpQueue]) and the completion callback pumps the next.
 *
 * This class keeps the enqueue call sites, the actual BLE calls and the GATT
 * callbacks; the queue keeps the ordering, the timeouts and the completion
 * matching. Nothing else here completes an op -- every callback forwards into
 * the queue. `docs/ble-gatt-op-queue.md` has the tombstone rule and why a
 * timeout must not pump.
 *
 * A transfer does not starve the position channel: the fetcher sends its next
 * chunk only from the previous chunk's callback, so a position write waits at
 * most one chunk.
 *
 * Everything public runs on the main thread; GATT callbacks arrive on binder
 * threads and are immediately reposted to the main looper, so there is one
 * owner of all state.
 */
class BleLink(
    private val context: Context,
    private val listener: Listener,
) {

    companion object {
        private const val TAG = "BleLink"

        // There is deliberately no DEVICE_NAME default here any more. It was
        // "XteinkX4Map", the plain X4's advertised name, and every `?:
        // DEVICE_NAME` in the app turned "this peer did not say" into "this is
        // an X4" -- on screen, in the notification and in the ride log. A
        // constant that exists only to be a fallback gets used as one, so it is
        // gone rather than discouraged (T-163). [KNOWN_DEVICE_NAMES] below
        // still lists that name, where it means a board, not a default.

        /**
         * Every name the firmware can advertise, one per board
         * (`BlePositionServer.cpp`, `bleDeviceNameForActiveBoard()`). An X4, an
         * X3 and a LilyGo T5S3 each advertise their own name instead of all
         * claiming to be an X4, so this is an allow-list rather than one exact
         * string -- adding a board on the firmware side means adding its name
         * here in the same change.
         */
        val KNOWN_DEVICE_NAMES: Set<String> = setOf(
            "XteinkX4Map",
            "XteinkX3Map",
            "XteinkX4ProMap",
            "LilyGoT5S3Map",
            "ExplorInkMap", // fallback name for a board the firmware doesn't recognise
        )
        /**
         * How long the peer may say nothing before this side asks whether it is
         * still there ([armLiveness]).
         *
         * One minute is chosen against the only traffic a parked phone
         * generates: [SendPolicy.KEEPALIVE_INTERVAL_MS] is an hour, so without
         * a probe the app can hold a dead link for an hour before a write fails
         * on it -- measured as four minutes of "connected to Galaxy S10" with
         * the peripheral already force-stopped, and nothing in the log (T-540).
         * A probe costs one ATT read request, which is cheaper than the ACL it
         * is checking.
         */
        const val LIVENESS_PROBE_MS = 60_000L

        /**
         * Probes the peer may fail before the link counts as dead.
         *
         * Two, not one: a refusal with a real ATT error is a definite answer
         * from a live stack, so a single one can be a transient -- the peer
         * mid-reboot of its own GATT table, say.
         *
         * **A probe that gets no answer reaches this counter too**, which an
         * earlier version of this comment denied. [GattOpQueue.onTimeout] calls
         * the op's `done(false, "timeout")` at `WRITE_TIMEOUT_MS` *before* it
         * arms the dead timer, so a silent peer lands here at 3 s with
         * `error == "timeout"`. It cannot reach two that way, though: the
         * timeout leaves a tombstone, `busy` stays true, and every later tick
         * yields -- so the no-answer case is finished by
         * [GattOpQueue.STACK_DEAD_TIMEOUT_MS] calling [handleLinkDead] at 30 s,
         * and this counter is reached only by outright refusals. Detection of a
         * peer whose process died is therefore about **90 s**: 60 s of silence,
         * 3 s to time the probe out, 27 s more before the stack is called dead.
         * Caught in review (Opus).
         */
        const val MAX_PROBE_FAILURES = 2

        /**
         * How soon to look again when a probe was skipped or refused, rather
         * than waiting out a whole [LIVENESS_PROBE_MS].
         *
         * A skipped probe (the queue was busy) must not mean a link that is
         * busy at every tick is never checked; a refused one is the case the
         * whole mechanism exists for, and making its second opinion wait a
         * full interval puts detection back where T-540 found it.
         */
        const val PROBE_RETRY_MS = 5_000L

        val SERVICE_UUID: UUID = UUID.fromString("5a1e6d00-73a4-4f1e-9b8f-2c6e1a8f0001")
        val POSITION_CHAR_UUID: UUID = UUID.fromString("5a1e6d00-73a4-4f1e-9b8f-2c6e1a8f0002")
        val COMMAND_CHAR_UUID: UUID = UUID.fromString("5a1e6d00-73a4-4f1e-9b8f-2c6e1a8f0003")
        val TRANSFER_CHAR_UUID: UUID = UUID.fromString("5a1e6d00-73a4-4f1e-9b8f-2c6e1a8f0004")
        val TRANSFER_STATUS_CHAR_UUID: UUID = UUID.fromString("5a1e6d00-73a4-4f1e-9b8f-2c6e1a8f0005")

        /**
         * The client half of the version handshake: this app writes what it is,
         * once per connection. Write-only, nothing is read back.
         *
         * Custom because the device half below is the Bluetooth SIG's standard
         * service, which describes a peripheral and is read-only by definition --
         * the SIG has no characteristic for "the central says what it is".
         */
        val CLIENT_INFO_CHAR_UUID: UUID = UUID.fromString("5a1e6d00-73a4-4f1e-9b8f-2c6e1a8f0006")

        /**
         * Device Information Service, Bluetooth SIG 0x180A, and the two
         * characteristics of it the device answers.
         *
         * A separate service from [SERVICE_UUID], and deliberately not advertised
         * by the device -- discovered after connecting like any other. A firmware
         * older than this handshake has neither, so both reads are skipped
         * silently: a missing one costs a version string in the ride log, not the
         * connection.
         */
        val DEVICE_INFO_SERVICE_UUID: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
        val FIRMWARE_REVISION_CHAR_UUID: UUID = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb")
        val MODEL_NUMBER_CHAR_UUID: UUID = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")

        /**
         * What this app writes to [CLIENT_INFO_CHAR_UUID].
         *
         * Platform word plus version, because the device logs it where "1.4.2"
         * alone would not say whose 1.4.2. Capped at the 31 characters the
         * firmware stores (`kClientVersionBytes` is 32, terminator included),
         * which truncates rather than refusing anything longer -- the cap is
         * here so the truncation point is this app's choice, not a surprise.
         */
        fun clientInfoPayload(): ByteArray =
            "android ${BuildConfig.VERSION_NAME}".take(31).toByteArray(Charsets.US_ASCII)

        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /**
         * MTU asked for once the service is found. A tile is kilobytes and the
         * default 23-byte MTU leaves 15 payload bytes per write, measured at
         * 0.2 KB/s against the X4 (`tools/blepush.py`). 517 is the ATT maximum;
         * the stack and the device negotiate it down to whatever they support,
         * and [mtu] holds the answer.
         */
        private const val DESIRED_MTU = 517

        /** Delay before a reconnect or rescan after a drop. */
        private const val RECONNECT_DELAY_MS = 1500L

        /**
         * How long a direct reconnect to a known address is given before we fall
         * back to scanning. `autoConnect = true` never reports failure -- the
         * stack just keeps waiting -- so the only way out is a timeout.
         */
        private const val RECONNECT_TIMEOUT_MS = 25_000L

        /** A fresh connect after a scan hit should be quick or not at all. */
        private const val CONNECT_TIMEOUT_MS = 12_000L

        /** Direct reconnects tried before falling back to a scan. */
        private const val MAX_DIRECT_RECONNECTS = 3

        /**
         * How long a scan runs at `SCAN_MODE_LOW_LATENCY` before dropping to
         * `SCAN_MODE_LOW_POWER`.
         *
         * Low latency means a continuous radio, and it is worth it for the seconds
         * right after the rider opens the map on the device -- that is the case the
         * whole wake path exists for and it should feel instant. Beyond that the
         * scan is a search for a device that is probably off, and a 100% duty cycle
         * for it is the single most expensive thing this app can do. Low power is
         * roughly a tenth of the radio time, so a device that starts advertising is
         * found within seconds instead of instantly -- the right trade once the
         * first window has passed.
         *
         * Unverified: no on-phone battery measurement of either mode yet. The duty
         * cycles are Android's documented scan windows, not something measured
         * here. Open -- a run with the app scanning for an hour in each mode,
         * against Battery Historian, would settle the real cost.
         */
        private const val SCAN_FAST_MS = 20_000L

        /**
         * Cap on [commandBuffer]/[statusBuffer], the per-channel line
         * assemblers in [handleIndication]. A real protocol line is well under
         * 300 B (`docs/ble-map-transfer-protocol.md`); 4096 is generous headroom
         * with no risk of cutting off a legitimate multi-block listing line,
         * while still bounding a peer that never sends the terminating `\n` --
         * without a cap that buffer grows once per indication for the rest of
         * the connection.
         */
        const val LINE_BUFFER_CAP = 4096

        /** How long a scan result keeps [discoveredRecently] true, same order
            as [SCAN_FAST_MS] -- long enough to survive the gap to the next
            batch, short enough that a board that left the room stops being
            reported as found. */
        private const val DISCOVERY_WINDOW_MS = 20_000L
    }

    enum class State {
        IDLE,
        NO_PERMISSION,
        BLUETOOTH_OFF,
        SCANNING,
        CONNECTING,
        CONNECTED,
        DISCONNECTED,
        FAILED,
    }

    interface Listener {
        fun onBleState(state: State, detail: String?)
        fun onBleEvent(kind: String, message: String?, extras: Map<String, Any?>?)

        /** One line indicated on the command characteristic (`...0003`). */
        fun onCommandLine(line: String) {}

        /** One line indicated on the transfer status characteristic (`...0005`). */
        fun onTransferStatus(line: String) {}
    }

    private val main = Handler(Looper.getMainLooper())

    private val adapter: BluetoothAdapter? by lazy {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    }

    /**
     * The MAC address of the one board this phone is paired with, or null
     * while unpaired. Set from the CompanionDeviceManager association
     * ([CompanionWake.pairedAddress]).
     *
     * When set, it is the only device this link will look at or talk to. That
     * matters because two boards of the *same* model advertise the same name
     * and the same service UUID ([KNOWN_DEVICE_NAMES] above is one name per
     * model, not one name total -- confirmed on hardware 2026-11-08, an X3
     * and an X4 Pro side by side showed up as "XteinkX3Map" and
     * "XteinkX4ProMap", distinct), so the name/UUID filters below cannot tell
     * two of the same model apart. Pairing removes the guess.
     *
     * **What null actually does, which this comment used to get wrong.** It
     * claimed the app "connects to whichever advertises first, a coin flip".
     * It does not: [handleScanResult] returns without connecting while
     * [pinnedAddress] is null, surfacing a `discovered` event for Home's
     * "something is advertising - tap to pick it" and leaving the choice to
     * the rider's system picker. The stale sentence was read as fact by two
     * independent reviewers and by the author of T-170, and the claim reached
     * a TODO entry before anybody opened [handleScanResult]. Corrected
     * 2026-11-14.
     *
     * The one path that **does** connect with no pin is [reconnectDirect], and
     * that is the product rule rather than a gap: one owner, one reader, and
     * the link comes back silently every time with no prompt and no tap
     * (maintainer, 2026-11-14 -- `docs/ble-app-wake.md`, "One owner, one
     * reader, and no questions on the way back"). It filters nothing because
     * a scan is throttled to nothing with the screen off, so the cautious
     * option is the one that leaves the rider with a dead link.
     *
     * The safety sits upstream of it: [lastAddress] only ever holds a board
     * this phone has itself connected to, a pin overrides it, and
     * [clearRememberedAddress] drops it on an unpair. A reader this phone was
     * never paired to cannot get into it.
     */
    var pinnedAddress: String? = null
        set(value) {
            field = value?.uppercase()
        }

    /**
     * When a matching device was last seen while unpaired. [handleScanResult]
     * sets this instead of connecting -- two boards of the same model share a
     * name and UUID (see [pinnedAddress]'s doc), so this can only say
     * *something* answered, never *which one* when more than one of that
     * model is in range. [discoveredRecently] is how Home's device plate
     * turns that into "something is advertising - tap to pick it" instead of
     * silently connecting to a stranger's device or staying mute.
     */
    @Volatile
    private var lastDiscoveredAtMs: Long = 0L

    fun discoveredRecently(withinMs: Long = DISCOVERY_WINDOW_MS): Boolean =
        pinnedAddress == null &&
            lastDiscoveredAtMs != 0L &&
            System.currentTimeMillis() - lastDiscoveredAtMs < withinMs

    private var scanning = false

    /** The `ScanSettings` mode the running scan was started with, for [scanDownshift]. */
    private var scanMode = ScanSettings.SCAN_MODE_LOW_LATENCY

    /**
     * Scan failures in a row with no successful start between them. Feeds
     * [ScanRetryPolicy]'s backoff in [scheduleScanRetry]; reset to 0 the moment
     * [startScan] actually starts a scan.
     */
    private var scanFailureStreak = 0
    private var gatt: BluetoothGatt? = null
    private var posChar: BluetoothGattCharacteristic? = null
    private var cmdChar: BluetoothGattCharacteristic? = null
    private var transferChar: BluetoothGattCharacteristic? = null
    private var statusChar: BluetoothGattCharacteristic? = null
    private var clientInfoChar: BluetoothGattCharacteristic? = null

    /**
     * A readable characteristic kept aside purely to ask the peer whether it is
     * still there -- see [armLiveness]. The Device Information Service's model
     * number, because it is read-only, tiny, answered by the peer's own GATT
     * server, and already read once per connection anyway.
     */
    private var probeChar: BluetoothGattCharacteristic? = null

    /** Uptime of the last thing the peer answered or sent. See [peerAnswered]. */
    private var lastPeerReplyMs = 0L

    /** Consecutive liveness probes the peer refused. See [armLiveness]. */
    private var probeFailures = 0

    /** The repeating liveness check, kept so teardown can stop it. */
    private var livenessTick: Runnable? = null

    /**
     * The firmware revision the connected device reported (DIS 0x2A26), or null
     * when it did not.
     *
     * **Null is "did not say", never "old firmware is fine to assume things
     * about".** A build older than this handshake carries no Device Information
     * Service at all, and so does anything else that happens to speak our
     * service. Same rule as [DeviceInfo.Screen.UNSTATED]: an absence is not a
     * value to act on.
     *
     * Cleared on teardown, because it belongs to one connection.
     */
    var deviceFirmwareVersion: String? = null
        private set

    /** The device's model number (DIS 0x2A24), e.g. `Xteink X4 Pro`. Null as above. */
    var deviceModel: String? = null
        private set
    private var wantRunning = false

    /**
     * The link's negotiated ATT MTU, or the 23-byte default until the device
     * agrees to more. [maxChunkPayload] is what callers actually want.
     */
    var mtu: Int = 23
        private set

    /** Payload bytes that fit in one transfer chunk on this link. */
    fun maxChunkPayload(): Int = TransferFrames.maxChunkPayload(mtu)

    /**
     * Asks the stack for a fast connection interval while a tile sync runs, and
     * gives it back the moment the sync ends.
     *
     * Measured on the first real fetch: 450 kB over nine tiles took 183 s, a
     * steady 2.4 kB/s. The link negotiated a 256-byte MTU, so a chunk carries
     * 248 bytes -- but the connection interval was 50 ms and a chunk is
     * write-with-response, which costs one interval out and one back. That is
     * the whole ceiling: 248 B per 100 ms. At the ~15 ms this asks for, the same
     * transfer is roughly three times quicker.
     *
     * **Scoped to the sync on purpose.** A high-priority connection holds the
     * radio at a fast interval continuously, which is battery a rider is
     * spending for nothing once the tiles have landed. Position packets go out
     * every few seconds at most and do not care about interval at all.
     *
     * Android usually ignores a peripheral's own request for faster parameters,
     * so this has to come from the central -- there is no device-side substitute
     * (`firmware/explorink/docs/optimization/03-ble-link.md`).
     */
    /**
     * What was last asked for, so asking again is free.
     *
     * Each `requestConnectionPriority` starts an L2CAP parameter negotiation that takes
     * hundreds of milliseconds to land, so asking per file made the link spend a
     * measurable part of every transfer still at the balanced interval
     * (`docs/BUGS.md` BUG-002). Null means nothing has been asked on this connection.
     */
    private var priorityHigh: Boolean? = null

    @SuppressLint("MissingPermission")
    fun requestHighPriority(high: Boolean) {
        val g = gatt ?: return
        if (!hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) return
        if (priorityHigh == high) return
        priorityHigh = high
        val priority = if (high) {
            BluetoothGatt.CONNECTION_PRIORITY_HIGH
        } else {
            BluetoothGatt.CONNECTION_PRIORITY_BALANCED
        }
        val ok = try {
            g.requestConnectionPriority(priority)
        } catch (t: Throwable) {
            Log.w(TAG, "requestConnectionPriority", t)
            false
        }
        // Logged either way: the stack may refuse, and the real interval only
        // shows up in the device's own onConnect log.
        listener.onBleEvent(
            "conn_priority",
            (if (high) "high" else "balanced") + (if (ok) "" else " (refused)"),
            null,
        )
    }

    /** True once both indicate channels are subscribed -- a fetch needs them. */
    var tileChannelReady: Boolean = false
        private set

    /**
     * Indications arrive as whole `\n`-terminated lines today, but nothing in
     * GATT guarantees one line per indication, so each channel keeps a small
     * assembler. A partial line at a disconnect is dropped with the buffer.
     */
    private val commandBuffer = StringBuilder()
    private val statusBuffer = StringBuilder()

    /**
     * Address of the device we last talked to. A direct reconnect to it beats a
     * rescan: it works with the screen off and costs no scan duty cycle.
     */
    private var lastAddress: String? = null
    private var directReconnects = 0
    private var connectTimeout: Runnable? = null

    /**
     * The delayed [start] armed by [scheduleReconnect], [retry], or
     * [scheduleScanRetry], kept so it can be cancelled.
     *
     * It has to be cancellable, not fire-and-forget: [onAdapterOff] and [stop]
     * tear the link down while a reconnect or scan-retry delay may already be
     * running, and a `start()` that lands after the teardown would re-arm scans
     * and connects against an adapter that is gone, or after the rider asked
     * the link to stop. One field for every caller -- the later one replaces
     * the earlier, which is what was wanted anyway (two pending starts only
     * ever meant the second one no-opped).
     */
    private var pendingStart: Runnable? = null

    var state: State = State.IDLE
        private set

    var connectedName: String? = null
        private set

    var connectedAddress: String? = null
        private set

    /** RSSI at the last scan hit, not a live reading during an active
        connection (that needs GATT.readRemoteRssi() polling, not added
        here). Good enough for a "connected - -58 dBm" line, not for a
        signal-bars animation. */
    var lastRssi: Int? = null
        private set

    /**
     * Delayed work for [opQueue], on the same main looper as everything else
     * here.
     */
    private val opScheduler = object : GattOpQueue.Scheduler {
        override fun postDelayed(delayMs: Long, action: () -> Unit): GattOpQueue.Scheduler.Cancellable {
            val r = Runnable { action() }
            main.postDelayed(r, delayMs)
            return object : GattOpQueue.Scheduler.Cancellable {
                override fun cancel() {
                    main.removeCallbacks(r)
                }
            }
        }
    }

    /**
     * The one GATT operation queue. Owns the ordering, the per-op timeouts and
     * the completion matching; this class only issues the BLE calls it asks for
     * ([executeOp]) and forwards the callbacks into it.
     */
    private val opQueue = GattOpQueue(
        scheduler = opScheduler,
        clock = { SystemClock.uptimeMillis() },
        execute = { op -> executeOp(op) },
        onEvent = { kind, message -> listener.onBleEvent(kind, message, null) },
        onLinkDead = { reason -> handleLinkDead(reason) },
    )

    val isConnected: Boolean
        get() = state == State.CONNECTED && posChar != null

    // --- lifecycle ------------------------------------------------------

    /**
     * [mode] is the `ScanSettings` mode used *if* this call ends up scanning
     * (a known address takes [reconnectDirect] instead, which does not scan
     * at all unless it falls through). Defaults to `SCAN_MODE_LOW_LATENCY`:
     * every plain `start()` call site -- the rider pressing Start, the app
     * being woken by the X4's companion advertisement, Bluetooth coming back
     * on -- wants the fast window, because each of those is the "device is
     * probably right there, right now" case the fast scan exists for.
     * Automatic rescans (a dropped link, a failed scan) pass
     * `SCAN_MODE_LOW_POWER` explicitly through [scheduleStart]; see its call
     * sites for why.
     */
    fun start(mode: Int = ScanSettings.SCAN_MODE_LOW_LATENCY) {
        wantRunning = true
        if (!hasPermissions()) {
            setState(State.NO_PERMISSION, "grant Bluetooth + location, then Retry")
            return
        }
        val a = adapter
        if (a == null) {
            setState(State.FAILED, "no Bluetooth adapter on this phone")
            return
        }
        if (!a.isEnabled) {
            setState(State.BLUETOOTH_OFF, "turn Bluetooth on, then Retry")
            return
        }
        if (isConnected) return
        if (state == State.CONNECTING) return
        // A known address is worth a direct connect before a scan: BLE scanning
        // is throttled to nothing while the screen is off, so after the device
        // drops the link mid-ride a rescan would never find it again.
        if (lastAddress != null && directReconnects < MAX_DIRECT_RECONNECTS) {
            reconnectDirect(mode)
        } else {
            startScan(mode)
        }
    }

    /**
     * Forgets the address remembered for a direct reconnect.
     *
     * Needed when the rider unpairs: [lastAddress] is a device this phone was
     * talking to a moment ago, and [reconnectDirect] does no filtering, so without
     * this an unpair would be followed by a direct connect straight back to the
     * device just forgotten -- which is the opposite of unpairing to pick another
     * one.
     */
    fun clearRememberedAddress() {
        lastAddress = null
        directReconnects = 0
        // So "Device found" re-earns its own fresh "discovered" event after an
        // unpair, instead of silently inheriting a sighting from before it.
        lastDiscoveredAtMs = 0L
    }

    /** Manual retry from the UI: tear everything down and start clean. */
    fun retry() {
        teardown()
        directReconnects = 0
        // User-initiated: the rider is looking at the screen right now, so the
        // fast window is worth it the same way a fresh start() is.
        scheduleStart(200, ScanSettings.SCAN_MODE_LOW_LATENCY)
    }

    fun stop() {
        wantRunning = false
        // A scan-failure retry (scheduleScanRetry) or a reconnect
        // (scheduleReconnect) may be armed; stop() means "no more automatic
        // starts", so the pending one must not survive it.
        cancelPendingStart()
        teardown()
        setState(State.IDLE, null)
    }

    private fun teardown() {
        stopScan()
        cancelConnectTimeout()
        val g = gatt
        gatt = null
        posChar = null
        cmdChar = null
        transferChar = null
        statusChar = null
        clientInfoChar = null
        probeChar = null
        cancelLiveness()
        // Both belong to the connection that stated them, same as the MTU below.
        // The next device may be a different board running a different build,
        // and a stale pair here would be read as its answer.
        deviceFirmwareVersion = null
        deviceModel = null
        tileChannelReady = false
        // A new connection starts at the stack's own default, so what this one was
        // asked for does not carry over.
        priorityHigh = null
        mtu = 23
        commandBuffer.setLength(0)
        statusBuffer.setLength(0)
        connectedName = null
        connectedAddress = null
        // Otherwise a direct reconnect (no scan) shows the stale dBm from
        // whenever the device was last found, which can be hours old and
        // read as a live signal number. Caught by Opus review, 2026-11-07.
        lastRssi = null
        // Not just tidying: start() bails out early while state == CONNECTING,
        // so a caller that tears down a stuck connect and then calls start()
        // again (retry, connect timeout) needs this cleared first -- else the
        // link sits in CONNECTING forever with no scan and no reconnect.
        state = State.IDLE
        if (g != null && hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
            try {
                g.disconnect()
                g.close()
            } catch (t: Throwable) {
                Log.w(TAG, "gatt teardown", t)
            }
        }
        // Last, like onAdapterOff: a done-callback runs arbitrary caller code
        // (the fetcher's abort + skip), and that code must find the link
        // already down -- state IDLE, gatt null -- instead of enqueueing onto
        // a gatt that is closing. enqueueWrite() then refuses it at once with
        // "not connected" before it ever reaches the op queue.
        failAllOps("torn down")
    }

    /**
     * The adapter just went off (airplane mode, the rider's toggle, a stack
     * restart). Tears the link down without touching the Bluetooth API.
     *
     * Needed because Android does not reliably deliver
     * `onConnectionStateChange(DISCONNECTED)` when the adapter dies: [state] would
     * stay CONNECTED or SCANNING and [gatt] would stay set and never be closed.
     * The next [start] -- the one the adapter's STATE_ON broadcast makes -- then
     * returns immediately on that stale state (`isConnected`, or
     * `state == CONNECTING`), and the bridge stays dead for the rest of the ride
     * until the rider finds the Retry button. Verified by reading the code, not
     * measured on a phone.
     *
     * Deliberately not [teardown]: that one calls `stopScan` and
     * `gatt.disconnect()`, both calls into a stack that is gone. The scan
     * registration is already invalidated by the OS, so it is dropped by clearing
     * the flag; `gatt.close()` is the one call still worth making, because it is
     * what releases the client interface, and it is guarded.
     *
     * Main thread only, like everything else public here.
     */
    fun onAdapterOff() {
        // Every delayed runnable that would touch the adapter, by its token.
        cancelConnectTimeout()
        cancelPendingStart()
        main.removeCallbacks(scanDownshift)
        // The scan is gone with the adapter; stopScan() would be a BT call into a
        // dead stack.
        scanning = false
        val g = gatt
        gatt = null
        posChar = null
        cmdChar = null
        transferChar = null
        statusChar = null
        clientInfoChar = null
        probeChar = null
        cancelLiveness()
        // Both belong to the connection that stated them, same as the MTU below.
        // The next device may be a different board running a different build,
        // and a stale pair here would be read as its answer.
        deviceFirmwareVersion = null
        deviceModel = null
        tileChannelReady = false
        // A new connection starts at the stack's own default, so what this one was
        // asked for does not carry over.
        priorityHigh = null
        mtu = 23
        commandBuffer.setLength(0)
        statusBuffer.setLength(0)
        connectedName = null
        connectedAddress = null
        // Otherwise a direct reconnect (no scan) shows the stale dBm from
        // whenever the device was last found, which can be hours old and
        // read as a live signal number. Caught by Opus review, 2026-11-07.
        lastRssi = null
        // Before failing the ops, so a done-callback that tries to enqueue is
        // refused on a clean state instead of writing onto a dead gatt. The
        // listener hears about it below, once there is nothing left in flight.
        state = State.BLUETOOTH_OFF
        // lastAddress is kept on purpose: it is what makes the reconnect after
        // STATE_ON a direct connect instead of a scan.
        directReconnects = 0
        // A failure streak from before the adapter went off says nothing
        // about the adapter that just came back.
        scanFailureStreak = 0
        if (g != null) {
            try {
                g.close()
            } catch (t: Throwable) {
                Log.w(TAG, "close on adapter off", t)
            }
        }
        // Last: their done-callbacks run arbitrary caller code (the fetcher aborts
        // and skips), and that code must find the link already down.
        failAllOps("Bluetooth off")
        // Own kind, not "bluetooth_off": that one is the receiver's log of the
        // broadcast, this is the teardown that followed it.
        listener.onBleEvent("adapter_off", "link torn down", null)
        setState(State.BLUETOOTH_OFF, "turn Bluetooth on")
    }

    // --- scanning -------------------------------------------------------

    // No mode-less wrapper: every call site below states LOW_LATENCY or
    // LOW_POWER explicitly (T6.5) instead of picking up a default silently.
    @SuppressLint("MissingPermission")
    private fun startScan(mode: Int) {
        if (scanning) return
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            setState(State.FAILED, "BLE scanner unavailable")
            return
        }
        // Filters are mandatory in practice, not an optimisation: since Android
        // 8.1 an unfiltered scan returns nothing at all while the screen is off,
        // which is exactly the case that matters here -- phone locked in a bag,
        // device drops the link, app has to find it again. Two filters, OR'd:
        // by name, and by advertised service UUID for a device that leaves its
        // name out of the advertisement.
        // A paired X4 is filtered by address instead: exact, offloadable to the
        // controller, and it cannot match the X4 in the next room.
        val pinned = pinnedAddress
        val filters = if (pinned != null) {
            listOf(ScanFilter.Builder().setDeviceAddress(pinned).build())
        } else {
            // ScanFilter matches one exact name each, so every known name gets
            // its own filter; the controller ORs the whole list, same as it
            // already ORs name against service UUID below.
            KNOWN_DEVICE_NAMES.map { ScanFilter.Builder().setDeviceName(it).build() } +
                ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
        }
        val settings = ScanSettings.Builder()
            .setScanMode(mode)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        try {
            scanner.startScan(filters, settings, scanCallback)
            scanning = true
            scanMode = mode
            // A scan that actually started means whatever tripped the last
            // failure (if any) is gone -- the next failure, if there is one,
            // starts its own backoff from scratch.
            scanFailureStreak = 0
            if (mode == ScanSettings.SCAN_MODE_LOW_LATENCY) {
                main.removeCallbacks(scanDownshift)
                main.postDelayed(scanDownshift, SCAN_FAST_MS)
            }
            setState(State.SCANNING, if (pinned != null) "looking for $pinned" else "looking for map device")
            listener.onBleEvent("scan_start", if (mode == ScanSettings.SCAN_MODE_LOW_LATENCY) "fast" else "low power", null)
        } catch (t: Throwable) {
            Log.e(TAG, "startScan", t)
            setState(State.FAILED, "scan could not start: ${t.javaClass.simpleName}")
        }
    }

    /**
     * Restarts the running scan in low power once the fast window is spent.
     *
     * A restart, not a setting change: Android has no way to re-tune a scan in
     * place, so the only path is stop then start with new [ScanSettings].
     */
    private val scanDownshift = Runnable {
        if (!scanning || scanMode != ScanSettings.SCAN_MODE_LOW_LATENCY) return@Runnable
        stopScan()
        startScan(ScanSettings.SCAN_MODE_LOW_POWER)
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        if (!scanning) return
        scanning = false
        main.removeCallbacks(scanDownshift)
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (t: Throwable) {
            Log.w(TAG, "stopScan", t)
        }
        listener.onBleEvent("scan_stop", null, null)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            main.post { handleScanResult(result) }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            main.post { results.forEach { handleScanResult(it) } }
        }

        override fun onScanFailed(errorCode: Int) {
            main.post {
                scanning = false
                setState(State.FAILED, "scan failed, code $errorCode -- press Retry")
                listener.onBleEvent("scan_failed", "code $errorCode", null)
                scheduleScanRetry(errorCode)
            }
        }
    }

    /**
     * A scan failure self-heals instead of waiting for a manual Retry.
     * [state] is already FAILED above -- the rider sees the truth -- but this
     * also arms a delayed [start] through the same [scheduleStart]/
     * [pendingStart] slot [scheduleReconnect] uses, so [stop] and
     * [onAdapterOff] cancel it exactly the way they cancel a pending
     * reconnect.
     *
     * [ScanRetryPolicy] has the delay arithmetic and the reasoning (35 s for
     * code 6, so the retry cannot itself land inside the 30 s window that
     * tripped it). [scanFailureStreak] feeds its backoff and resets in
     * [startScan] on any scan that actually starts.
     *
     * This is an automatic rescan, not a user-initiated one, so it schedules
     * `SCAN_MODE_LOW_POWER` (T6.5) -- a link that just tripped a scan failure
     * and is about to retry unattended has no reason to burn a 20 s full-duty
     * window doing it again.
     */
    private fun scheduleScanRetry(errorCode: Int) {
        if (!wantRunning) return
        val delay = ScanRetryPolicy.delayMs(errorCode, scanFailureStreak)
        scanFailureStreak++
        scheduleStart(delay, ScanSettings.SCAN_MODE_LOW_POWER)
    }

    @SuppressLint("MissingPermission")
    private fun handleScanResult(result: ScanResult) {
        if (!wantRunning || state == State.CONNECTING || state == State.CONNECTED) return
        val rec = result.scanRecord
        val advName = rec?.deviceName
        val gattName = try {
            result.device.name
        } catch (t: Throwable) {
            null
        }
        // Checked here as well as in the scan filter: a filter is a request to the
        // controller and a batch result can carry more than was asked for, and this
        // is the one decision where the wrong device means sending a stranger's
        // position to a stranger's map.
        val pinned = pinnedAddress
        if (pinned != null && !result.device.address.equals(pinned, ignoreCase = true)) return

        val byName = advName in KNOWN_DEVICE_NAMES || gattName in KNOWN_DEVICE_NAMES
        val byUuid = rec?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
        if (pinned == null && !byName && !byUuid) return

        if (pinned == null) {
            // Unpaired: surface it (Home's "Device found - tap to connect")
            // instead of connecting on its own. This cannot say *which*
            // board answered -- see pinnedAddress's doc -- only that one
            // did, so the rider still has to pick it through the system
            // picker, same as "Connect a device" always required.
            if (lastDiscoveredAtMs == 0L) {
                listener.onBleEvent(
                    "discovered",
                    advName ?: gattName ?: "unnamed device",
                    mapOf("address" to result.device.address, "rssi" to result.rssi),
                )
            }
            lastDiscoveredAtMs = System.currentTimeMillis()
            return
        }

        stopScan()
        val device = result.device
        // Null when the peer named itself neither way, and left null on
        // purpose: this used to fall back to `DEVICE_NAME`, which is one
        // model's advertised name, so an unnamed -- or differently named --
        // board was reported to the whole app as a plain X4. Home decides what
        // to show for "no name" (MainActivity.readerName); down here the honest
        // answer is that nothing said (T-163).
        connectedName = advName ?: gattName
        connectedAddress = device.address
        lastAddress = device.address
        lastRssi = result.rssi
        setState(State.CONNECTING, "${connectedName ?: "unnamed device"} (${device.address})")
        listener.onBleEvent(
            "found",
            connectedName,
            mapOf("address" to device.address, "rssi" to result.rssi),
        )
        connect(device, autoConnect = false)
    }

    // --- connection -----------------------------------------------------

    /**
     * Reconnects to [lastAddress] without scanning. `autoConnect = true` hands
     * the waiting to the Bluetooth stack, which keeps trying at a low duty cycle
     * and does it with the screen off -- the case a scan cannot cover.
     *
     * [mode] only matters for the two fallbacks below that give up on the
     * direct connect and scan instead -- it is [start]'s mode, carried through
     * so a fallback out of an automatic [start] scans at LOW_POWER too, not
     * silently at LOW_LATENCY.
     */
    @SuppressLint("MissingPermission")
    private fun reconnectDirect(mode: Int) {
        // Pairing wins over history: an address remembered from before the rider
        // paired can be the other X4, and a direct connect does no filtering.
        pinnedAddress?.let { if (lastAddress != it) lastAddress = it }
        val addr = lastAddress ?: return startScan(mode)
        val a = adapter ?: return
        val device = try {
            a.getRemoteDevice(addr)
        } catch (t: Throwable) {
            Log.w(TAG, "getRemoteDevice", t)
            lastAddress = null
            return startScan(mode)
        }
        directReconnects++
        connectedAddress = addr
        setState(State.CONNECTING, "reconnecting to $addr (try $directReconnects)")
        listener.onBleEvent(
            "reconnect_direct",
            addr,
            mapOf("attempt" to directReconnects),
        )
        connect(device, autoConnect = true)
    }

    @SuppressLint("MissingPermission")
    private fun connect(device: BluetoothDevice, autoConnect: Boolean) {
        try {
            gatt = device.connectGatt(
                context,
                autoConnect,
                gattCallback,
                BluetoothDevice.TRANSPORT_LE,
            )
            if (gatt == null) {
                setState(State.FAILED, "connectGatt returned null")
                scheduleReconnect()
                return
            }
            armConnectTimeout(
                if (autoConnect) RECONNECT_TIMEOUT_MS else CONNECT_TIMEOUT_MS
            )
        } catch (t: Throwable) {
            Log.e(TAG, "connectGatt", t)
            setState(State.FAILED, "connect threw ${t.javaClass.simpleName}")
            scheduleReconnect()
        }
    }

    /**
     * A connect that never completes has to be abandoned, or the link sits in
     * CONNECTING for the rest of the ride.
     */
    private fun armConnectTimeout(ms: Long) {
        cancelConnectTimeout()
        val r = Runnable {
            if (isConnected) return@Runnable
            listener.onBleEvent("connect_timeout", "after ${ms / 1000}s", null)
            teardown()
            if (!wantRunning) return@Runnable
            // Direct reconnect had its chances; fall back to a filtered scan.
            // Automatic (a connect-timeout rescan, T6.5) -- LOW_POWER, not the
            // fast window a fresh start() would get.
            if (directReconnects >= MAX_DIRECT_RECONNECTS) {
                setState(State.DISCONNECTED, "reconnect gave up, scanning")
                startScan(ScanSettings.SCAN_MODE_LOW_POWER)
            } else {
                scheduleReconnect()
            }
        }
        connectTimeout = r
        main.postDelayed(r, ms)
    }

    private fun cancelConnectTimeout() {
        connectTimeout?.let { main.removeCallbacks(it) }
        connectTimeout = null
    }

    private val gattCallback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        // A direct reconnect never scans, so there is no
                        // advertisement to take a name from and [connectedName]
                        // is still null here -- which is every connect to a
                        // pinned address, i.e. the normal case once a reader is
                        // paired. The stack's own cached name for the peer is
                        // the only name available on this path, and without it
                        // Home has nothing to call the reader even while the
                        // link is up (T-163, seen on the S10 2026-11-14: the
                        // plate dialog said "Your reader" over a live link).
                        if (connectedName == null) {
                            connectedName = try {
                                g.device?.name?.takeIf { it.isNotBlank() }
                            } catch (t: Throwable) {
                                null
                            }
                        }
                        listener.onBleEvent(
                            "connected",
                            connectedName,
                            mapOf("address" to connectedAddress, "gatt_status" to status),
                        )
                        try {
                            g.discoverServices()
                        } catch (t: Throwable) {
                            Log.e(TAG, "discoverServices", t)
                            setState(State.FAILED, "service discovery threw")
                        }
                    }

                    BluetoothProfile.STATE_DISCONNECTED -> {
                        posChar = null
                        cmdChar = null
                        transferChar = null
                        statusChar = null
                        clientInfoChar = null
                        // Both, and before failAllOps below. Without them an
                        // ordinary disconnect fails the in-flight liveness read,
                        // which counts as a refusal and can reach
                        // MAX_PROBE_FAILURES -- firing handleLinkDead
                        // re-entrantly inside the disconnect handler, writing
                        // link_dead *before* disconnected and scheduling two
                        // reconnects. And a probeChar left over here belongs to
                        // a gatt that is about to be closed; the next
                        // connection's tick can fire before exchangeVersions
                        // replaces it, reading a stale characteristic off a dead
                        // handle and calling a healthy link dead. Caught in
                        // review (Opus).
                        probeChar = null
                        cancelLiveness()
                        deviceFirmwareVersion = null
                        deviceModel = null
                        tileChannelReady = false
                        mtu = 23
                        commandBuffer.setLength(0)
                        statusBuffer.setLength(0)
                        try {
                            g.close()
                        } catch (t: Throwable) {
                            Log.w(TAG, "close", t)
                        }
                        if (gatt === g) gatt = null
                        priorityHigh = null
                        // Raw field first, like onAdapterOff (:447): failAllOps
                        // below runs the fetcher's abort/skip done-callbacks, and
                        // enqueueWrite()'s own "not connected" check must see the
                        // link already down, not a stale CONNECTED lagging behind
                        // the op queue's own linkUp guard.
                        state = if (wantRunning) State.DISCONNECTED else State.IDLE
                        // Last, like onAdapterOff and teardown(): a done-callback
                        // runs arbitrary caller code (the fetcher's abort + skip),
                        // and that code must find the link already down instead
                        // of enqueueing onto a gatt that is closing.
                        failAllOps("disconnected")
                        listener.onBleEvent(
                            "disconnected",
                            "gatt status $status",
                            mapOf("gatt_status" to status),
                        )
                        if (wantRunning) {
                            setState(State.DISCONNECTED, "lost link, reconnecting")
                            scheduleReconnect()
                        } else {
                            setState(State.IDLE, null)
                        }
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    setState(State.FAILED, "service discovery failed, status $status")
                    listener.onBleEvent("discovery_failed", "status $status", null)
                    return@post
                }
                val svc = g.getService(SERVICE_UUID)
                if (svc == null) {
                    setState(State.FAILED, "device has no map service")
                    listener.onBleEvent("service_missing", SERVICE_UUID.toString(), null)
                    return@post
                }
                val ch = svc.getCharacteristic(POSITION_CHAR_UUID)
                if (ch == null) {
                    setState(State.FAILED, "device has no position characteristic")
                    listener.onBleEvent("characteristic_missing", POSITION_CHAR_UUID.toString(), null)
                    return@post
                }
                posChar = ch
                // Optional: an older firmware build has only the position
                // characteristic, and the bridge's whole job -- forwarding
                // fixes -- still works against it. A missing one costs the tile
                // feature, not the connection.
                cmdChar = svc.getCharacteristic(COMMAND_CHAR_UUID)
                transferChar = svc.getCharacteristic(TRANSFER_CHAR_UUID)
                statusChar = svc.getCharacteristic(TRANSFER_STATUS_CHAR_UUID)
                clientInfoChar = svc.getCharacteristic(CLIENT_INFO_CHAR_UUID)
                cancelConnectTimeout()
                directReconnects = 0
                lastAddress = connectedAddress ?: lastAddress
                // The queue is closed from every teardown onwards and takes no
                // operations until here: a write issued on a gatt that is about
                // to be closed gets no callback and costs a timeout.
                opQueue.open()
                // The state line already carries the name, so the detail is
                // just the address.
                setState(State.CONNECTED, connectedAddress)
                listener.onBleEvent("ready", "position characteristic found", null)
                // From here on this side has something to lose by not noticing
                // the peer leave -- see armLiveness (T-540). Armed before the
                // subscriptions rather than after, because the handshake that
                // follows them is itself peer traffic and will reset the timer.
                armLiveness()
                // Queues the subscriptions, and the version handshake behind
                // them -- see subscribeTileChannels for why the handshake
                // cannot be enqueued from here.
                subscribeTileChannels(g)
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            val copy = value.copyOf()
            main.post { handleIndication(characteristic.uuid, copy) }
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            val copy = value.copyOf()
            main.post { handleRead(characteristic, copy, status) }
        }

        // The pre-Android-13 form, same split as onCharacteristicChanged above
        // and not optional for the same reason: minSdk is 31.
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            val copy = characteristic.value?.copyOf() ?: ByteArray(0)
            main.post {
                if (status == BluetoothGatt.GATT_SUCCESS) peerAnswered()
                handleRead(characteristic, copy, status)
            }
        }

        // The pre-Android-13 form, where the value lives on the characteristic
        // instead of arriving as a parameter. Not optional: minSdk is 31, and on
        // Android 12 this is the only one the framework calls.
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            val copy = characteristic.value?.copyOf() ?: return
            main.post {
                peerAnswered()
                handleIndication(characteristic.uuid, copy)
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            main.post {
                val ok = status == BluetoothGatt.GATT_SUCCESS
                if (ok) peerAnswered()
                opQueue.onDescriptorComplete(
                    descriptor,
                    ok,
                    if (ok) null else "descriptor status $status",
                )
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            main.post {
                val ok = status == BluetoothGatt.GATT_SUCCESS
                if (ok) {
                    peerAnswered()
                    // Recorded before the op is completed: completing it pumps
                    // the next operation, and a transfer frame sizes itself off
                    // [mtu].
                    mtu = newMtu
                    listener.onBleEvent(
                        "mtu",
                        "$newMtu bytes, ${maxChunkPayload()} per chunk",
                        mapOf("mtu" to newMtu),
                    )
                } else {
                    Log.w(TAG, "MTU request failed, status $status; staying at $mtu")
                }
                opQueue.onMtuComplete(ok, if (ok) null else "mtu status $status")
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            main.post {
                // Matching is the queue's job: the same callback carries
                // position writes, console lines and transfer chunks, and the
                // characteristic alone does not identify the op (every transfer
                // frame shares one).
                val ok = status == BluetoothGatt.GATT_SUCCESS
                if (ok) peerAnswered()
                opQueue.onWriteComplete(
                    characteristic,
                    ok,
                    if (ok) null else "gatt status $status",
                )
            }
        }

        // No `override`: this is a hidden framework callback (not part of the
        // public BluetoothGattCallback surface on every SDK this app compiles
        // against), dispatched by the stack purely by method signature. It
        // fires whenever the connection interval/latency/timeout actually
        // change -- the one place that turns "we asked for HIGH" into "we are
        // at N units", settling whether [requestHighPriority] was honoured.
        // `interval` is in 1.25 ms units (BLE core spec); `latency` is a
        // connection-event count; `timeout` is in 10 ms units.
        fun onConnectionUpdated(gatt: BluetoothGatt, interval: Int, latency: Int, timeout: Int, status: Int) {
            main.post {
                listener.onBleEvent(
                    "conn_params",
                    "interval=$interval latency=$latency timeout=$timeout status=$status",
                    null,
                )
            }
        }
    }

    // --- indicate channels ----------------------------------------------

    /**
     * Subscribes to the command and transfer-status characteristics.
     *
     * Indications, not notifications: the device sends multi-line replies faster
     * than the connection interval drains them, and an unacknowledged
     * notification can have its tail dropped by the controller with no error --
     * measured on real hardware, see `BlePositionServer::sendCommandReply()`.
     *
     * The device refuses to start a transfer with nobody subscribed to the
     * status channel (`ERR status not subscribed`), so this has to be done up
     * front, not when the first tile is asked for.
     */
    @SuppressLint("MissingPermission")
    private fun subscribeTileChannels(g: BluetoothGatt) {
        val command = cmdChar
        val status = statusChar
        if (command == null || status == null || transferChar == null) {
            listener.onBleEvent("tiles_unavailable", "firmware has no transfer channel", null)
            // No version handshake either, deliberately: a build with no
            // transfer channel predates both of these characteristics by years,
            // so there would be nothing to read and nothing to write to.
            return
        }

        var pending = 2
        var failures = 0
        val each = { ok: Boolean, error: String? ->
            if (!ok) {
                failures++
                Log.w(TAG, "subscribe failed: $error")
            }
            pending--
            if (pending == 0) {
                tileChannelReady = failures == 0
                if (tileChannelReady) {
                    listener.onBleEvent("tiles_ready", "command + status subscribed", null)
                    // After subscribing, not before: the MTU only affects chunk
                    // size, and a fetch cannot start until the subscriptions are
                    // in place anyway. Queued, not called: it takes the stack's
                    // busy flag like any other operation.
                    enqueueBiggerMtu()
                } else {
                    listener.onBleEvent("tiles_unavailable", "$failures subscribe(s) failed", null)
                }
                // Here and not in onServicesDiscovered, which is where it reads
                // like it belongs. The MTU op is enqueued *from this callback*
                // (above), so anything queued back in onServicesDiscovered goes
                // out ahead of it -- which put the client-info write on a link
                // still at MTU 23 and split it across an ATT long write, the
                // one path this ordering exists to avoid. Enqueued here it
                // lands behind the MTU op, and behind both subscriptions, which
                // is also the right priority: the tile channels are what the
                // rider is waiting for and the handshake is diagnostics.
                //
                // **Caught here, and the catch is the point.** This runs inside
                // the subscription's own completion callback, so an exception
                // escaping it would take out the path that brings the link up
                // -- and the version handshake is an add-on that no older
                // firmware answers at all. It must never be able to cost a
                // connection. Nothing in it is expected to throw; that is
                // exactly why a surprise here would be the kind nobody is
                // watching for.
                try {
                    exchangeVersions(g)
                } catch (t: Throwable) {
                    Log.w(TAG, "version handshake skipped", t)
                }
            }
        }

        enableIndications(g, command, each)
        enableIndications(g, status, each)
    }

    @SuppressLint("MissingPermission")
    private fun enableIndications(
        g: BluetoothGatt,
        ch: BluetoothGattCharacteristic,
        done: (Boolean, String?) -> Unit,
    ) {
        if (!hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
            done(false, "BLUETOOTH_CONNECT not granted")
            return
        }
        val cccd = ch.getDescriptor(CCCD_UUID)
        if (cccd == null) {
            done(false, "no CCCD on ${ch.uuid}")
            return
        }
        // Both halves are needed: the local flag routes incoming packets to the
        // callback, the CCCD write tells the device to send them at all.
        val localOk = try {
            g.setCharacteristicNotification(ch, true)
        } catch (t: Throwable) {
            Log.w(TAG, "setCharacteristicNotification", t)
            false
        }
        if (!localOk) {
            done(false, "setCharacteristicNotification refused")
            return
        }
        opQueue.enqueue(
            GattOpQueue.Op.descriptor(
                label = "subscribe ${ch.uuid}",
                d = cccd,
                bytes = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE,
                done = done,
            )
        )
    }

    /**
     * Queues the MTU exchange, rather than calling `requestMtu` straight from the
     * second CCCD write's completion.
     *
     * `requestMtu` takes the stack's busy flag exactly like a write does. Called
     * from a completion callback it was issued *before* the queue pumped the next
     * op, so that op went into a busy stack and came back refused -- and the one
     * op most likely to be there is the fetcher's `missing` ask, because the
     * device fires `NEED_TILES` the moment the command channel is subscribed
     * (`docs/ble-map-transfer-protocol.md`). The fetch died with "could not ask
     * for the list", or the MTU exchange itself was the refused one and the link
     * stayed at MTU 23 -- 15 payload bytes per write -- for the whole connection.
     *
     * Queued, a command write enqueued by a mid-subscription `NEED_TILES` simply
     * waits its turn.
     */
    private fun enqueueBiggerMtu() {
        if (!hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) return
        opQueue.enqueue(
            GattOpQueue.Op.mtu("mtu $DESIRED_MTU") { ok, error ->
                // Not fatal: MTU 23 is slow, not broken. But it is the whole
                // explanation for a 0.2 kB/s transfer, so it goes in the ride log
                // rather than only into logcat.
                if (!ok) {
                    Log.w(TAG, "MTU request failed ($error); staying at $mtu")
                    listener.onBleEvent(
                        "mtu_failed",
                        "${error ?: "refused"}, staying at $mtu",
                        mapOf("mtu" to mtu),
                    )
                }
            }
        )
    }

    /**
     * The version handshake, both directions, once per connection.
     *
     * Reads the device's firmware revision and model number off the Bluetooth
     * SIG Device Information Service, and writes what this app is to the
     * device's client-info characteristic. Neither half is required for
     * anything: a firmware older than the handshake has neither characteristic,
     * and the bridge's whole job -- forwarding fixes and moving tiles -- works
     * against it unchanged.
     *
     * Everything goes through the queue, so these ops simply wait behind the
     * subscriptions and the MTU exchange rather than racing them.
     */
    @SuppressLint("MissingPermission")
    private fun exchangeVersions(g: BluetoothGatt) {
        val dis = g.getService(DEVICE_INFO_SERVICE_UUID)
        // Kept for the liveness probe (T-540, [armLiveness]). Model number
        // first, firmware revision as the fallback -- either one proves the
        // peer's GATT server is still answering, which is the whole question.
        probeChar = dis?.getCharacteristic(MODEL_NUMBER_CHAR_UUID)
            ?: dis?.getCharacteristic(FIRMWARE_REVISION_CHAR_UUID)
        if (probeChar == null) {
            listener.onBleEvent(
                "liveness_unavailable",
                "no readable device-information characteristic; a peer that dies " +
                    "without dropping the link cannot be detected on this firmware",
                null,
            )
        }
        val reads = listOfNotNull(
            dis?.getCharacteristic(FIRMWARE_REVISION_CHAR_UUID)?.let { "firmware revision" to it },
            dis?.getCharacteristic(MODEL_NUMBER_CHAR_UUID)?.let { "model number" to it },
        )
        if (reads.isEmpty()) {
            listener.onBleEvent(
                "device_info_absent",
                "no device information service; firmware predates the version handshake",
                null,
            )
        }
        reads.forEachIndexed { i, (label, ch) ->
            val isLast = i == reads.lastIndex
            enqueueRead(label, ch) { ok, error ->
                if (!ok) Log.w(TAG, "$label read failed: ${error ?: "unknown"}")
                // One event for the pair rather than one each, fired off the
                // last read so both values are in it. A failed read leaves its
                // half null, which is what null means here -- "did not say".
                //
                // Not fired when nothing was read at all. The queue fails every
                // outstanding op on teardown, so without this a link dropped
                // mid-handshake writes "unknown model, firmware unstated" into
                // the ride log -- which reads as the device having answered
                // badly rather than as a connection that went away.
                if (isLast && (deviceFirmwareVersion != null || deviceModel != null)) {
                    listener.onBleEvent(
                        "device_version",
                        "${deviceModel ?: "unknown model"}, firmware ${deviceFirmwareVersion ?: "unstated"}",
                        mapOf(
                            "firmware" to deviceFirmwareVersion,
                            "model" to deviceModel,
                        ),
                    )
                }
            }
        }

        val ch = clientInfoChar
        if (ch == null) {
            // Log only. Normally this is the same old firmware the branch above
            // already reported, but the two are independent on the device side:
            // a failed Device Information Service creation is not fatal there
            // (`BlePositionServer::begin`), so either half can be missing on
            // its own and neither absence is worth a ride-log line of its own.
            Log.i(TAG, "device has no client info characteristic; not sending app version")
            return
        }
        enqueueWrite("client info", ch, clientInfoPayload()) { ok, error ->
            if (!ok) Log.w(TAG, "client info write failed: ${error ?: "unknown"}")
        }
    }

    /**
     * Queues one characteristic read. Same contract as [enqueueWrite]: never
     * queues on a link that is not connected.
     *
     * The value does not come back through [done] -- it arrives on
     * `onCharacteristicRead` and is stored there. [done] says only whether the
     * read happened.
     */
    private fun enqueueRead(
        label: String,
        ch: BluetoothGattCharacteristic,
        done: (Boolean, String?) -> Unit,
    ): Boolean {
        if (state != State.CONNECTED || gatt == null) {
            done(false, "not connected")
            return false
        }
        if (!hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
            done(false, "BLUETOOTH_CONNECT not granted")
            return false
        }
        opQueue.enqueue(GattOpQueue.Op.read(label = label, ch = ch, done = done))
        return true
    }

    /**
     * One completed characteristic read.
     *
     * The value is stored here rather than handed to the op's `done`, because
     * the queue's completion contract carries only success and a reason -- and
     * a read's payload belongs to the characteristic it came from, which is
     * exactly what this switch keys on. Same shape as [handleIndication].
     *
     * The queue is told last, on purpose: completing the op pumps the next one,
     * and the value must be in place before anything reacts to the read being
     * done.
     */
    private fun handleRead(ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        val ok = status == BluetoothGatt.GATT_SUCCESS
        // try/finally, not try/catch: the queue must be told the op finished
        // whatever happens above it. Skip that and the slot stays occupied, the
        // stack stays busy, and every later operation -- position fixes, tile
        // frames -- queues behind a read that will never complete, until the
        // dead-link timer tears the connection down. Storing a diagnostic
        // string must not be able to do that.
        try {
            if (ok) {
                when (ch.uuid) {
                    FIRMWARE_REVISION_CHAR_UUID -> deviceFirmwareVersion = deviceInfoText(value)
                    MODEL_NUMBER_CHAR_UUID -> deviceModel = deviceInfoText(value)
                }
            }
        } finally {
            opQueue.onReadComplete(ch, ok, if (ok) null else "read status $status")
        }
    }

    /**
     * One Device Information Service string, as text.
     *
     * Bounded and stripped of anything unprintable before it can reach a log
     * line or the ride log. The device at the other end is ours, but nothing
     * about this link proves that -- there is no pairing and no bonding
     * (`firmware/explorink/docs/ble-advertising.md`), so the bytes are whatever
     * the peer sent. Same treatment the firmware gives the string this app
     * writes to it, for the same reason.
     */
    private fun deviceInfoText(value: ByteArray): String? {
        val text = String(value, Charsets.UTF_8)
            .take(64)
            .filter { it.code in 0x20..0x7E }
            .trim()
        return text.ifEmpty { null }
    }

    /**
     * Splits an indication's bytes into whole lines and hands them to the
     * listener. Each channel keeps its own assembler: a line split across two
     * indications must not be spliced onto the other channel's half-line.
     *
     * The actual append-and-split-and-cap logic is [appendIndicationBytes], a
     * top-level function taking the buffer as a parameter -- pulled out so it
     * is unit-testable without a live [BleLink] (`BleLineAssemblerTest.kt`).
     */
    private fun handleIndication(uuid: UUID, data: ByteArray) {
        val buffer = when (uuid) {
            COMMAND_CHAR_UUID -> commandBuffer
            TRANSFER_STATUS_CHAR_UUID -> statusBuffer
            else -> return
        }
        val channel = if (uuid == COMMAND_CHAR_UUID) "command" else "status"
        val lines = appendIndicationBytes(buffer, data) {
            Log.w(TAG, "$channel channel line buffer over ${LINE_BUFFER_CAP}B with no newline; dropping it")
            listener.onBleEvent(
                "line_buffer_overflow",
                "$channel channel: no newline seen within $LINE_BUFFER_CAP bytes, buffer dropped",
                mapOf("channel" to channel),
            )
        }
        for (line in lines) {
            if (uuid == COMMAND_CHAR_UUID) listener.onCommandLine(line) else listener.onTransferStatus(line)
        }
    }

    /** Called after a disconnect or a dead link -- automatic, so LOW_POWER. */
    private fun scheduleReconnect() {
        if (!wantRunning) return
        scheduleStart(RECONNECT_DELAY_MS, ScanSettings.SCAN_MODE_LOW_POWER)
    }

    /**
     * Arms a delayed [start], replacing any delayed start already pending.
     *
     * [scheduleReconnect], [retry] and [scheduleScanRetry] all arm through
     * this one [pendingStart] slot, but they do not want the same scan mode:
     * [retry] is the rider pressing Retry (LOW_LATENCY), the other two are
     * unattended (LOW_POWER). [mode] is captured into the runnable's closure
     * at schedule time rather than stored on a shared field, so the slot stays
     * single-purpose (one delayed start, cancellable, replaced by the next
     * caller) without also having to be a mode field that the wrong caller
     * could leave set for the next one.
     */
    private fun scheduleStart(delayMs: Long, mode: Int) {
        cancelPendingStart()
        val r = Runnable {
            pendingStart = null
            if (wantRunning && !isConnected) start(mode)
        }
        pendingStart = r
        main.postDelayed(r, delayMs)
    }

    private fun cancelPendingStart() {
        pendingStart?.let { main.removeCallbacks(it) }
        pendingStart = null
    }

    // --- writing --------------------------------------------------------

    /**
     * Writes one 21-byte position packet. [done] is called exactly once, on the
     * main thread. Returns false if the write could not even be queued, in which
     * case [done] has already been called.
     *
     * A position write in flight is not queued behind again: the queue would
     * fill with fixes that are stale by the time they go out, and the newest
     * position is the only one worth sending. Everything else -- a console line,
     * a transfer chunk -- does queue.
     */
    fun write(bytes: ByteArray, done: (Boolean, String?) -> Unit): Boolean {
        val ch = posChar
        if (ch == null) {
            done(false, "not connected")
            return false
        }
        if (opQueue.hasPendingFor(ch)) {
            done(false, "previous write still in flight")
            return false
        }
        return enqueueWrite("position", ch, bytes, done)
    }

    /** Writes one ASCII console line to `...0003`. The newline is added here. */
    fun writeCommand(line: String, done: (Boolean, String?) -> Unit): Boolean {
        val ch = cmdChar
        if (ch == null) {
            done(false, "no command characteristic")
            return false
        }
        return enqueueWrite("cmd", ch, (line + "\n").toByteArray(Charsets.US_ASCII), done)
    }

    /** Writes one binary transfer frame to `...0004`. */
    fun writeTransferFrame(frame: ByteArray, done: (Boolean, String?) -> Unit): Boolean {
        val ch = transferChar
        if (ch == null) {
            done(false, "no transfer characteristic")
            return false
        }
        return enqueueWrite("frame", ch, frame, done)
    }

    /**
     * Queues one characteristic write. Never queues on a link that is not
     * connected: [done] is called at once with the failure instead, so a caller
     * cannot end up waiting on a write that will never be issued.
     */
    private fun enqueueWrite(
        label: String,
        ch: BluetoothGattCharacteristic,
        bytes: ByteArray,
        done: (Boolean, String?) -> Unit,
    ): Boolean {
        if (state != State.CONNECTED || gatt == null) {
            done(false, "not connected")
            return false
        }
        if (!hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
            done(false, "BLUETOOTH_CONNECT not granted")
            return false
        }
        opQueue.enqueue(
            GattOpQueue.Op.write(
                label = label,
                ch = ch,
                bytes = bytes,
                // A transfer frame's ATT response is SD-bound by design, so it
                // gets its own, longer budget.
                timeoutMs = GattOpQueue.writeTimeoutFor(ch, transferChar),
                done = done,
            )
        )
        return true
    }

    // --- issuing what the queue asks for --------------------------------

    /**
     * [GattOpQueue]'s `execute`: the one place a GATT operation is actually
     * issued. Returns false when the stack would not take it -- the queue then
     * completes the op with a failure, and nothing here does.
     */
    @SuppressLint("MissingPermission")
    private fun executeOp(op: GattOpQueue.Op): Boolean {
        val g = gatt ?: return false
        return try {
            when (op.kind) {
                GattOpQueue.Kind.DESCRIPTOR -> writeDescriptor(g, op)
                GattOpQueue.Kind.WRITE -> writeCharacteristic(g, op)
                GattOpQueue.Kind.READ -> {
                    val ch = op.characteristic
                    ch != null && g.readCharacteristic(ch)
                }
                // Also takes the stack's busy flag, which is why it is queued
                // rather than called straight from a completion callback.
                GattOpQueue.Kind.MTU -> g.requestMtu(DESIRED_MTU)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "executeOp ${op.label}", t)
            false
        }
    }

    /**
     * The stack stopped answering: an operation got no callback at all inside
     * the ATT transaction timeout ([GattOpQueue.STACK_DEAD_TIMEOUT_MS]).
     *
     * Treated exactly like a disconnect, because that is what it is -- the link
     * is gone whether or not Android says so. Pumping more operations into it
     * would only produce refusals.
     */
    // --- liveness (T-540) ---------------------------------------------------

    /**
     * Records that the peer is demonstrably alive right now.
     *
     * Called from every GATT callback that only a live peer can produce -- a
     * completed read, write, descriptor write or MTU exchange, and any
     * indication. [armLiveness] probes only when this has gone quiet, so an
     * app that is already talking to the device never pays for a probe.
     */
    private fun peerAnswered() {
        lastPeerReplyMs = SystemClock.uptimeMillis()
        probeFailures = 0
    }

    /**
     * Starts asking, once a minute, whether the peer is still answering.
     *
     * **Why this exists at all.** A peripheral whose process dies does not drop
     * the ACL: both Bluetooth stacks keep the connection open, and
     * `BluetoothGattServer.cancelConnection` from the peripheral cannot tear it
     * down while the central holds it. So nothing at the link layer ever says
     * the peer is gone -- no supervision timeout, because the radio link is
     * genuinely still up. Only an operation against the peer's *attribute
     * table* can tell, which is why the probe is a GATT read and not
     * `readRemoteRssi()`: RSSI is answered by the local controller off the
     * still-live ACL and would report a dead peer as healthy.
     *
     * **Why a timer and not better error handling.** Measured 2026-08-23: the
     * app's recovery path already works end to end -- `disconnected: gatt
     * status 135`, `reconnect_direct`, rescan, reconnect -- it is simply never
     * triggered, because a parked phone issues no GATT operation for up to
     * [SendPolicy.KEEPALIVE_INTERVAL_MS] (an hour) and there is nothing to
     * fail. The missing piece was the detection, not the recovery, so this adds
     * the one thing that was absent: traffic.
     *
     * Skipped while the queue has work of its own -- that work is a better
     * liveness test than the probe, and queueing behind a tile transfer would
     * time the probe out for reasons that have nothing to do with the peer.
     */
    private fun armLiveness() {
        cancelLiveness()
        peerAnswered()
        val tick = object : Runnable {
            override fun run() {
                if (state != State.CONNECTED) return
                val idle = SystemClock.uptimeMillis() - lastPeerReplyMs
                // Re-armed against the last thing the peer said, not on a fixed
                // grid. A fixed grid doubles the real period: a successful probe
                // *is* the peer answering, so it resets [lastPeerReplyMs], and
                // the next tick one interval later then finds the link idle for
                // one interval minus the probe's own duration and skips. Parked
                // on an S10 that produced probes two minutes apart from a
                // one-minute constant (measured 2026-11-14), which would have
                // put detection back at the four minutes T-540 exists to fix.
                if (idle < LIVENESS_PROBE_MS) {
                    main.postDelayed(this, LIVENESS_PROBE_MS - idle)
                    return
                }
                val ch = probeChar
                if (ch == null) {
                    // Permanent for this connection, not transient: firmware
                    // with no Device Information Service has nothing readable to
                    // probe, and [exchangeVersions] has already said so once
                    // with `liveness_unavailable`. Stop, rather than wake every
                    // PROBE_RETRY_MS for the life of the link doing nothing --
                    // the tick is re-armed by the next connect.
                    return
                }
                if (opQueue.busy) {
                    // Real traffic is a better liveness test than a probe, so
                    // yielding to it costs nothing -- but look again soon rather
                    // than in a whole interval, or a link that is busy at every
                    // tick is never checked at all.
                    main.postDelayed(this, PROBE_RETRY_MS)
                    return
                }
                main.postDelayed(this, LIVENESS_PROBE_MS)
                // Logged, not evented: one line a minute would bury the plate's
                // own event log, but a probe that silently never fires would
                // also pass every test for it. `adb logcat -s BleLink` is where
                // a tester counts them (manual-test-checklist.md, 3.7).
                Log.i(TAG, "liveness probe")
                enqueueRead("liveness", ch) { ok, error ->
                    if (ok) return@enqueueRead
                    probeFailures++
                    Log.w(TAG, "liveness probe $probeFailures failed: ${error ?: "unknown"}")
                    if (probeFailures >= MAX_PROBE_FAILURES) {
                        handleLinkDead("the device stopped answering (${error ?: "probe failed"})")
                        return@enqueueRead
                    }
                    // A refused probe did not update [lastPeerReplyMs], so the
                    // second one is owed now rather than an interval away --
                    // the whole point is that a dead peer is noticed in about a
                    // minute and a half, not in four (see [MAX_PROBE_FAILURES]
                    // for where the 90 s comes from). Only outright refusals
                    // get here fast; a silent peer is finished by the queue's
                    // own dead timer instead.
                    livenessTick?.let {
                        main.removeCallbacks(it)
                        main.postDelayed(it, PROBE_RETRY_MS)
                    }
                }
            }
        }
        livenessTick = tick
        main.postDelayed(tick, LIVENESS_PROBE_MS)
    }

    private fun cancelLiveness() {
        livenessTick?.let { main.removeCallbacks(it) }
        livenessTick = null
        probeFailures = 0
    }

    private fun handleLinkDead(reason: String) {
        listener.onBleEvent("link_dead", reason, null)
        teardown()
        if (!wantRunning) return
        setState(State.DISCONNECTED, "link stopped answering, reconnecting")
        scheduleReconnect()
    }

    @SuppressLint("MissingPermission")
    private fun writeCharacteristic(g: BluetoothGatt, op: GattOpQueue.Op): Boolean {
        val ch = op.characteristic ?: return false
        // WRITE_TYPE_DEFAULT (a write request, acknowledged) because every
        // firmware characteristic here declares plain WRITE, not WRITE_NR -- and
        // on the transfer channel that acknowledgement is the flow control: the
        // device answers it only once the bytes are on the SD card.
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val rc = g.writeCharacteristic(ch, op.bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            if (rc != BluetoothStatusCodes.SUCCESS) {
                // Logged here because the queue's failure reason is generic and
                // the return code is the only thing that says *why* the stack
                // refused (busy, not connected, no permission).
                Log.w(TAG, "${op.label} refused, rc $rc")
                false
            } else {
                true
            }
        } else {
            @Suppress("DEPRECATION")
            run {
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                ch.value = op.bytes
                g.writeCharacteristic(ch)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeDescriptor(g: BluetoothGatt, op: GattOpQueue.Op): Boolean {
        val d = op.descriptor ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val rc = g.writeDescriptor(d, op.bytes)
            if (rc != BluetoothStatusCodes.SUCCESS) {
                Log.w(TAG, "${op.label} refused, rc $rc")
                false
            } else {
                true
            }
        } else {
            @Suppress("DEPRECATION")
            run {
                d.value = op.bytes
                g.writeDescriptor(d)
            }
        }
    }

    /**
     * Fails everything outstanding and closes the queue. Called from teardown, so
     * a caller waiting on a write always hears an outcome instead of hanging on a
     * dead link.
     *
     * Still the last thing [onAdapterOff] does, and now [teardown] and the
     * `STATE_DISCONNECTED` branch of the GATT callback do too, for the same
     * reason: the done-callbacks run caller code that enqueues, and with state
     * and refs already cleared it is refused right there in `enqueueWrite`,
     * before it ever reaches the queue's own `linkUp` guard.
     */
    private fun failAllOps(reason: String) {
        opQueue.failAll(reason)
    }

    // --- permissions ----------------------------------------------------

    private fun hasPermission(p: String): Boolean =
        context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    fun hasPermissions(): Boolean =
        hasPermission(Manifest.permission.BLUETOOTH_SCAN) &&
            hasPermission(Manifest.permission.BLUETOOTH_CONNECT)

    private fun setState(s: State, detail: String?) {
        state = s
        listener.onBleState(s, detail)
    }
}

/**
 * Appends [data] onto a per-channel line assembler [buffer] and drains every
 * whole line currently sitting in it, trimmed, blank lines dropped -- the
 * same behaviour [BleLink.handleIndication] had inline before this was
 * pulled out (`BleLink.kt`, around `handleIndication`).
 *
 * Pulled out to a top-level function, taking the buffer as a parameter, so it
 * is unit-testable with no live [BleLink] -- same pattern as
 * `foregroundTypeMask` in `BridgeService.kt`.
 *
 * [BleLink.LINE_BUFFER_CAP] bounds [buffer]: a peer that keeps writing with no
 * `\n` would otherwise grow it for as long as the connection lives. When an
 * append leaves [buffer] over the cap with still no complete line in it,
 * there is nothing salvageable -- the whole buffer is dropped and
 * [overflowed] fires once for that append, instead of a line.
 */
fun appendIndicationBytes(
    buffer: StringBuilder,
    data: ByteArray,
    overflowed: () -> Unit,
): List<String> {
    buffer.append(String(data, Charsets.US_ASCII))
    val lines = ArrayList<String>()
    while (true) {
        val nl = buffer.indexOf("\n")
        if (nl < 0) break
        val line = buffer.substring(0, nl).trim()
        buffer.delete(0, nl + 1)
        if (line.isNotEmpty()) lines.add(line)
    }
    if (buffer.length > BleLink.LINE_BUFFER_CAP) {
        buffer.setLength(0)
        overflowed()
    }
    return lines
}
