package com.example.ble_beacon

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.UUID

/**
 * One-shot BLE client that finds the dongle (by its config service UUID),
 * connects, pairs it with this phone's beacon key if needed, and writes the
 * passwords / RSSI thresholds, then disconnects. All GATT operations are
 * sequential (BLE allows one outstanding op).
 *
 * With several dongles in their config window nearby (an office), it connects
 * only to the one advertising "button held" — the one its owner is holding.
 *
 * Progress is reported via [listener] on the main thread.
 */
@SuppressLint("MissingPermission") // caller guarantees BLUETOOTH_SCAN/CONNECT granted
class ConfigClient(
    private val context: Context,
    // Called (main thread) when the dongle's identity isn't one we've paired with
    // before: the UI confirms with the user, then calls decide(true) to pin + go on,
    // or decide(false) to abort. Default rejects (used by the DFU path, which
    // doesn't read the identity).
    private val onUnknownIdentity: (fingerprint: String, decide: (Boolean) -> Unit) -> Unit =
        { _, decide -> decide(false) },
    private val listener: (status: String, done: Boolean, success: Boolean) -> Unit,
) {
    private val tag = "ConfigClient"
    private val main = Handler(Looper.getMainLooper())

    // The dongle's pinned identity public key for this connection (settings path).
    private var dongleIdentity: ByteArray? = null

    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null
    private var device: BluetoothDevice? = null
    private var finished = false

    // Set by armDfu(): check the dongle's board, arm DFU, then hand the device
    // to [onDfuArmed] for the SMP upload.
    private var dfuBoard: String? = null
    private var onDfuArmed: ((BluetoothDevice) -> Unit)? = null

    // Queue of (characteristic UUID -> value) to write in order. A [sealId]
    // item is a secret: encrypted with the session just before sending.
    private class WriteItem(
        val uuid: UUID,
        val value: ByteArray,
        val sealId: Int? = null,
    )
    private val writeQueue = ArrayDeque<WriteItem>()

    // Encrypted session for this connection (settings path only).
    private var session: ConfigSession? = null

    // Set when this save also pairs the dongle with this phone's beacon key.
    private var pairing = false

    // A dongle whose button ISN'T held was seen (someone else's, or not held yet).
    private var sawUnheldDongle = false

    private val scanTimeout = Runnable {
        if (gatt == null && !finished) {
            stopScan()
            finish(
                if (sawUnheldDongle) {
                    "Found a dongle, but its button isn't held. Hold the button, " +
                        "then try again."
                } else {
                    "Dongle not found. Is it powered and in its config window?"
                },
                false,
            )
        }
    }

    // Covers the whole operation (connect / MTU / discovery / writes), not just
    // the scan — otherwise a stalled connection leaves the UI stuck forever.
    private val overallTimeout = Runnable {
        if (!finished) {
            finish(
                "Timed out talking to the dongle. Power-cycle it (settings are " +
                    "only accepted during its 1-minute config window) and try again.",
                false,
            )
        }
    }

    // Calibration (fw 1.6.0+): set by send(calibrate = true).
    private var blueForCal = 0
    private var onCalibrated: ((Int) -> Unit)? = null
    private var calPolls = 0
    private var calNote = ""

    /**
     * Push the credentials (held on the phone, biometric-sealed; see
     * CredentialStore) and thresholds to the dongle, which keeps them in RAM only
     * and so needs them again after every power-cycle. Empty optional fields
     * (logins 2–4, TOTP) simply aren't written, leaving the (blank-at-boot)
     * dongle with none; [clearOptional] instead sends explicit empty writes to
     * clear them all.
     *
     * [calibrate]: before the thresholds, have the dongle measure this phone's
     * beacon where it sits now and set Green from that ([onCalibrated] gets
     * the new value; on failure the given [green] is kept).
     */
    fun send(
        creds: CredentialStore.Creds, clearOptional: Boolean,
        green: Int, blue: Int,
        calibrate: Boolean = false, onCalibrated: ((Int) -> Unit)? = null,
    ) {
        dfuBoard = null
        writeQueue.clear()
        fun secret(uuid: UUID, id: Int, s: String) {
            if (s.isNotEmpty()) writeQueue.add(WriteItem(uuid, s.toByteArray(Charsets.UTF_8), sealId = id))
        }
        fun clear(uuid: UUID, id: Int) = writeQueue.add(WriteItem(uuid, ByteArray(0), sealId = id))

        // Calibration goes first: after the session + beacon key (added in front
        // of it later), before anything else, so the thresholds can use it.
        if (calibrate) {
            this.blueForCal = blue
            this.onCalibrated = onCalibrated
            writeQueue.add(WriteItem(Config.CALIBRATE_UUID, byteArrayOf(0x01)))
        }
        secret(Config.PASSWORD_UUID, ConfigSession.ID_PASSWORD, creds.password)
        if (clearOptional) {
            clear(Config.PASSWORD2_UUID, ConfigSession.ID_PASSWORD2)
            clear(Config.USERNAME2_UUID, ConfigSession.ID_USERNAME2)
            clear(Config.PASSWORD3_UUID, ConfigSession.ID_PASSWORD3)
            clear(Config.USERNAME3_UUID, ConfigSession.ID_USERNAME3)
            clear(Config.PASSWORD4_UUID, ConfigSession.ID_PASSWORD4)
            clear(Config.USERNAME4_UUID, ConfigSession.ID_USERNAME4)
            clear(Config.TOTP_KEY_UUID, ConfigSession.ID_TOTP_KEY)
        } else {
            secret(Config.PASSWORD2_UUID, ConfigSession.ID_PASSWORD2, creds.password2)
            secret(Config.USERNAME2_UUID, ConfigSession.ID_USERNAME2, creds.username2)
            secret(Config.PASSWORD3_UUID, ConfigSession.ID_PASSWORD3, creds.password3)
            secret(Config.USERNAME3_UUID, ConfigSession.ID_USERNAME3, creds.username3)
            secret(Config.PASSWORD4_UUID, ConfigSession.ID_PASSWORD4, creds.password4)
            secret(Config.USERNAME4_UUID, ConfigSession.ID_USERNAME4, creds.username4)
            Totp.decodeBase32(creds.totpSecret)?.let {
                writeQueue.add(WriteItem(Config.TOTP_KEY_UUID, it, sealId = ConfigSession.ID_TOTP_KEY))
            }
        }
        // The dongle's clock for TOTP (it has no clock of its own).
        val now = System.currentTimeMillis() / 1000
        writeQueue.add(WriteItem(Config.TIME_UUID, ByteArray(4) { i -> (now shr (8 * i)).toByte() }))
        writeQueue.add(WriteItem(Config.GREEN_THRESHOLD_UUID, byteArrayOf(green.toByte())))
        writeQueue.add(WriteItem(Config.BLUE_THRESHOLD_UUID, byteArrayOf(blue.toByte())))
        beginScan()
    }

    /**
     * Connect to the dongle, check it is the [expectedBoard] PCB, and arm a
     * firmware update (unlocks SMP on the dongle for this phone). Like config
     * writes, the dongle only accepts it during its boot config window while
     * its button is physically held. On success the connection is closed and
     * [onArmed] gets the device so the SMP client can reconnect to it.
     */
    fun armDfu(expectedBoard: String, onArmed: (BluetoothDevice) -> Unit) {
        dfuBoard = expectedBoard
        onDfuArmed = onArmed
        writeQueue.clear()
        writeQueue.add(WriteItem(Config.DFU_ARM_UUID, byteArrayOf(0x01)))
        beginScan()
    }

    private fun beginScan() {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = manager.adapter
        if (adapter == null || !adapter.isEnabled) {
            finish("Bluetooth is off.", false)
            return
        }
        scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            finish("BLE scanning not available.", false)
            return
        }

        report("Scanning for dongle…")
        // Scan WITHOUT a hardware filter and match in software: Samsung devices
        // are unreliable at offloading 128-bit service-UUID scan filters.
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner?.startScan(null, settings, scanCallback)
        main.postDelayed(scanTimeout, 12_000)
        // Calibration adds a ~4 s measurement.
        main.postDelayed(overallTimeout, if (onCalibrated != null) 45_000 else 30_000)
    }

    private fun isDongle(result: ScanResult): Boolean {
        val rec = result.scanRecord
        val byUuid = rec?.serviceUuids?.any { it.uuid == Config.SERVICE_UUID } == true
        val byName = rec?.deviceName == Config.DONGLE_NAME
        return byUuid || byName
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            if (gatt != null || finished) return
            if (!isDongle(result)) return
            val held = BeaconCrypto.dongleButtonHeld(
                result.scanRecord?.getManufacturerSpecificData(BeaconCrypto.COMPANY_ID)
            )
            // Only ever connect to a dongle advertising "button held".
            when (held) {
                true -> connect(device)
                false -> sawUnheldDongle = true
                null -> {}   // no held flag in the advert: not our dongle
            }
        }

        override fun onScanFailed(errorCode: Int) {
            finish("BLE scan failed ($errorCode).", false)
        }
    }

    private fun connect(device: BluetoothDevice) {
        Log.i(tag, "Found dongle ${device.address}, connecting")
        stopScan()
        report("Connecting…")
        this.device = device
        gatt = device.connectGatt(context, false, gattCallback)
    }

    private fun stopScan() {
        main.removeCallbacks(scanTimeout)
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        scanner = null
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                report("Connected, negotiating…")
                g.requestMtu(247)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (!finished) {
                    finish("Disconnected before finishing (status $status).", false)
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            report("Discovering services…")
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val service = g.getService(Config.SERVICE_UUID)
            if (service == null) {
                finish("Config service not found on dongle.", false)
                return
            }
            if (dfuBoard != null) {
                // Firmware update: first make sure the image matches this PCB.
                val boardCh = service.getCharacteristic(Config.BOARD_UUID)
                if (boardCh == null) {
                    finish(
                        "This dongle's firmware can't be updated over BLE yet. " +
                            "Install the MCUboot firmware once over USB/J-Link first.",
                        false,
                    )
                    return
                }
                report("Checking dongle type…")
                if (!g.readCharacteristic(boardCh)) {
                    finish("Failed to read the dongle type.", false)
                }
                return
            }
            // Settings: first check whether the dongle already has our key. The
            // app targets current firmware only; the session/identity reads below
            // fail cleanly if a characteristic is somehow absent.
            val keyIdCh = service.getCharacteristic(Config.KEY_ID_UUID)
            if (keyIdCh == null) {
                finish("Dongle config service incomplete. Update the dongle firmware.", false)
                return
            }
            report("Checking pairing…")
            if (!g.readCharacteristic(keyIdCh)) {
                finish("Failed to read the dongle's pairing.", false)
            }
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            onRead(characteristic.uuid, value, status)
        }

        @Deprecated("Used below Android 13")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                onRead(characteristic.uuid, characteristic.value ?: ByteArray(0), status)
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                // Firmware returns an ATT error (e.g. 0x08) unless the dongle's
                // button is physically held down during the whole save.
                val hint = if (dfuBoard != null) {
                    "Hold the dongle button while starting the update."
                } else {
                    "Hold the dongle button while saving."
                }
                finish("Write rejected (ATT 0x%02x). %s".format(status, hint), false)
                return
            }
            if (characteristic.uuid == Config.CALIBRATE_UUID) {
                // The dongle is measuring now: poll its result.
                report("Calibrating — keep the phone where it normally sits…")
                calPolls = 0
                main.postDelayed({ readCalibration() }, 1000)
                return
            }
            writeNext()
        }
    }

    private fun onRead(uuid: UUID, value: ByteArray, status: Int) {
        when (uuid) {
            Config.BOARD_UUID -> onBoardRead(value, status)
            Config.KEY_ID_UUID -> onKeyIdRead(value, status)
            Config.IDENTITY_UUID -> onIdentityRead(value, status)
            Config.SESSION_UUID -> onSessionRead(value, status)
            Config.CALIBRATE_UUID -> onCalibrationRead(value, status)
        }
    }

    private fun readCalibration() {
        val g = gatt ?: return
        if (finished) return
        val ch = g.getService(Config.SERVICE_UUID)?.getCharacteristic(Config.CALIBRATE_UUID)
        if (ch == null || !g.readCharacteristic(ch)) {
            calibrationDone(null, "Couldn't read the calibration result")
        }
    }

    // status 1 = still measuring, 2 = done (avg RSSI, sample count), 3 = failed.
    private fun onCalibrationRead(value: ByteArray, status: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS || value.size < 3) {
            calibrationDone(null, "Calibration read failed")
            return
        }
        when (value[0].toInt()) {
            1 -> if (++calPolls < 10) {
                main.postDelayed({ readCalibration() }, 700)
            } else {
                calibrationDone(null, "Calibration timed out")
            }
            2 -> calibrationDone(value[1].toInt(), null)   // signed dBm
            else -> calibrationDone(
                null, "The dongle didn't hear this phone's beacon — is the beacon on?")
        }
    }

    // Replace the queued Green write with the calibrated value (if usable) and
    // carry on with the rest of the settings either way.
    private fun calibrationDone(avg: Int?, err: String?) {
        if (avg != null) {
            val green = (avg - Config.CAL_MARGIN_DB).coerceIn(-120, 0)
            if (green > blueForCal) {
                val i = writeQueue.indexOfFirst { it.uuid == Config.GREEN_THRESHOLD_UUID }
                if (i >= 0) writeQueue[i] = WriteItem(Config.GREEN_THRESHOLD_UUID, byteArrayOf(green.toByte()))
                calNote = " Green set to $green dBm (measured $avg)."
                val cb = onCalibrated
                main.post { cb?.invoke(green) }
            } else {
                calNote = " Calibration measured $avg dBm, too close to Blue ($blueForCal); " +
                    "Green left unchanged."
            }
        } else {
            calNote = " $err; Green left unchanged."
        }
        report("Writing settings…")
        writeNext()
    }

    // Send our beacon key only if the dongle doesn't hold it already. Then read
    // the dongle's identity to authenticate it before the encrypted session.
    private fun onKeyIdRead(value: ByteArray, status: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS) {
            finish("Failed to read the dongle's pairing (status $status).", false)
            return
        }
        val key = BeaconKey.get(context)
        if (!value.contentEquals(BeaconCrypto.keyId(key))) {
            pairing = true
            writeQueue.addFirst(WriteItem(Config.BEACON_KEY_UUID, key, sealId = ConfigSession.ID_BEACON_KEY))
        }
        val g = gatt ?: return
        val ch = g.getService(Config.SERVICE_UUID)?.getCharacteristic(Config.IDENTITY_UUID)
        report("Checking dongle identity…")
        if (ch == null || !g.readCharacteristic(ch)) {
            finish("Failed to read the dongle identity.", false)
        }
    }

    // The dongle's persistent identity: if we've paired with it before, proceed;
    // otherwise ask the UI to confirm (trust-on-first-use) before pinning it.
    private fun onIdentityRead(value: ByteArray, status: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS || value.size != ConfigSession.PUB_LEN) {
            finish("Failed to read the dongle identity (status $status).", false)
            return
        }
        val idHex = BeaconCrypto.hex(value)
        if (Config.isTrustedIdentity(context, idHex)) {
            dongleIdentity = value
            proceedToSession()
        } else {
            main.post {
                onUnknownIdentity(idHex.take(8)) { approved ->
                    if (approved) {
                        Config.addTrustedIdentity(context, idHex)
                        dongleIdentity = value
                        proceedToSession()
                    } else {
                        finish("Pairing cancelled — this dongle isn't paired to this phone.", false)
                    }
                }
            }
        }
    }

    private fun proceedToSession() {
        val g = gatt ?: return
        val ch = g.getService(Config.SERVICE_UUID)?.getCharacteristic(Config.SESSION_UUID)
        report("Securing the connection…")
        if (ch == null || !g.readCharacteristic(ch)) {
            finish("Failed to start the encrypted session.", false)
        }
    }

    // The dongle's ephemeral ECDH key: derive the session (bound to the pinned
    // identity), send ours first, then the (sealed) settings.
    private fun onSessionRead(value: ByteArray, status: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS) {
            finish("Failed to read the dongle's session key (status $status).", false)
            return
        }
        val identity = dongleIdentity ?: run {
            finish("Internal error: dongle identity missing.", false)
            return
        }
        val s = runCatching { ConfigSession.start(value, identity) }.getOrElse {
            finish("The dongle sent an invalid session key. Replug it and try again.", false)
            return
        }
        session = s
        writeQueue.addFirst(WriteItem(Config.SESSION_UUID, s.phonePublicKey))
        report("Writing settings…")
        writeNext()
    }

    private fun onBoardRead(value: ByteArray, status: Int) {
        val expected = dfuBoard ?: return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            finish("Failed to read the dongle type (status $status).", false)
            return
        }
        val actual = String(value, Charsets.UTF_8)
        if (actual != expected) {
            val name = Pcb.entries.firstOrNull { it.board == actual }?.label ?: "\"$actual\""
            finish("Wrong firmware: this dongle is the $name. Pick that one instead.", false)
            return
        }
        report("Arming firmware update…")
        writeNext()
    }

    private fun writeNext() {
        val g = gatt ?: return
        val item = writeQueue.removeFirstOrNull()
        if (item == null) {
            if (dfuBoard != null) {
                finish("Update armed — you can release the button.", true)
            } else if (pairing) {
                finish(
                    "Saved, and the dongle is now paired with this phone's beacon. " +
                        "It blinks green 3× once stored.$calNote",
                    true,
                )
            } else {
                finish("Saved to dongle. It blinks green 3× once stored.$calNote", true)
            }
            return
        }
        val service = g.getService(Config.SERVICE_UUID)
        val ch = service?.getCharacteristic(item.uuid)
        if (ch == null) {
            finish("Characteristic ${item.uuid} missing.", false)
            return
        }

        val value = item.sealId?.let { id ->
            val s = session ?: run {
                finish("No encrypted session; not sending secrets.", false)
                return
            }
            s.seal(id, item.value)
        } ?: item.value

        val ok: Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(
                ch, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                ch.value = value
                g.writeCharacteristic(ch)
            }
        }
        if (!ok) {
            finish("Failed to start write for ${item.uuid}.", false)
        }
    }

    private fun report(status: String) {
        main.post { listener(status, false, false) }
    }

    private fun finish(status: String, success: Boolean) {
        if (finished) return
        finished = true
        main.removeCallbacks(overallTimeout)
        stopScan()
        val g = gatt
        gatt = null
        main.post {
            try {
                g?.disconnect()
                g?.close()
            } catch (_: Exception) {
            }
            listener(status, true, success)
            val armed = onDfuArmed
            val dev = device
            if (success && armed != null && dev != null) {
                // Give the dongle a moment to see the disconnect and resume
                // advertising for the SMP client.
                main.postDelayed({ armed(dev) }, 800)
            }
        }
    }
}
