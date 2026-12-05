package com.skepterforge.skepterlink.ancs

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
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import com.skepterforge.skepterlink.store.LinkStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * ANCS Notification Consumer — the riskiest piece of Skepter Link.
 *
 * Roles (Apple ANCS Specification v1.0):
 *  - iPhone = Notification Provider (GATT server). It publishes ANCS.
 *  - This OPPO = Notification Consumer. It ADVERTISES over BLE with the ANCS
 *    service solicitation, the iPhone sees it in Settings -> Bluetooth, the
 *    user pairs once and taps "Share Notifications". This phone then acts as
 *    a GATT CLIENT to the bonded iPhone: subscribes to Notification Source,
 *    requests attributes via Control Point, reads Data Source, and reposts
 *    each notification as a local Android notification.
 *  - Bonding (encrypted pairing) is MANDATORY before any characteristic works.
 *
 * HONESTY: this cannot be proven on the build VM (no BLE device, no working
 * emulator). It is implemented per the spec, compiles, and the Diagnostics
 * screen in the app reports every step so Adan's phone is the proof tool.
 * Reported as UNTESTED-ON-DEVICE until a real iPhone pairing happens.
 *
 * Known platform limit: Android has no public API for the BLE "Service
 * Solicitation" AD type (0x15). We advertise the ANCS UUID in the service
 * UUID list (AD type 0x03/0x06), which is the approach used by the existing
 * Android ANCS projects (NotifyBridge, PalmaMirror, Dream Fit) and is what
 * iOS looks for. If iOS does not list the phone, the Diagnostics screen
 * shows the advertiser result and the pairing step is where to look first.
 */
object AncsUuids {
    val ANCS: UUID = UUID.fromString("7905F431-B5CE-4E99-A40F-4B1E122D00D0")
    val NOTIFICATION_SOURCE: UUID = UUID.fromString("9FBF120D-6302-42D6-92C9-478A4434F7DB")
    val CONTROL_POINT: UUID = UUID.fromString("69D1D8F3-45E1-49A8-9821-9BBDFDAAD9D9")
    val DATA_SOURCE: UUID = UUID.fromString("22EAC6E9-24D6-4BB5-BE44-B36ACE7C7BFB")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
}

data class AncsStatus(
    val bluetoothOn: Boolean = false,
    val multipleAdvertisementSupported: Boolean = false,
    val advertiserAvailable: Boolean = false,
    val advertising: Boolean = false,
    val advertiseResult: String = "not started",
    val bondedIphone: String? = null,
    val gattState: String = "not connected",
    val subscribed: Boolean = false,
    val lastEvent: String = "none yet",
    val eventsReceived: Int = 0,
)

class AncsManager(private val context: Context, private val store: LinkStore) {

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = bluetoothManager.adapter

    private var advertiser: BluetoothLeAdvertiser? = null
    private var gatt: BluetoothGatt? = null
    private var notificationSource: BluetoothGattCharacteristic? = null
    private var controlPoint: BluetoothGattCharacteristic? = null
    private var dataSource: BluetoothGattCharacteristic? = null

    private val _status = MutableStateFlow(AncsStatus())
    val status: StateFlow<AncsStatus> = _status.asStateFlow()

    /** Callback invoked when a full notification (title/body/actions) is parsed. */
    var onNotification: ((appId: String, title: String, body: String, positive: String?, negative: String?) -> Unit)? = null

    private fun update(fn: (AncsStatus) -> AncsStatus) { _status.value = fn(_status.value) }

    private fun log(line: String) {
        store.logAncs(line)
        update { it.copy(lastEvent = line) }
    }

    fun isMultipleAdvertisementSupported(): Boolean =
        adapter?.isMultipleAdvertisementSupported == true

    fun bondedIphone(): BluetoothDevice? =
        adapter?.bondedDevices?.firstOrNull {
            (it.name ?: "").contains("iPhone", ignoreCase = true)
        }

    private fun hasBlePermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    /** Start advertising the ANCS solicitation. Returns a human-readable result. */
    @SuppressLint("MissingPermission")
    fun startAdvertising(): String {
        if (adapter == null) return "No Bluetooth adapter on this device."
        if (!adapter.isEnabled) return "Bluetooth is off. Turn Bluetooth on first."
        if (!hasBlePermission()) return "Missing BLUETOOTH_ADVERTISE / BLUETOOTH_CONNECT permission."
        update {
            it.copy(
                bluetoothOn = true,
                multipleAdvertisementSupported = isMultipleAdvertisementSupported(),
                advertiserAvailable = adapter.bluetoothLeAdvertiser != null,
            )
        }
        if (!isMultipleAdvertisementSupported()) {
            val msg = "WARNING: this device reports isMultipleAdvertisementSupported() = false. " +
                "Advertising may fail on this Bluetooth stack — test on the phone."
            log(msg)
        }
        advertiser = adapter.bluetoothLeAdvertiser
            ?: return "BluetoothLeAdvertiser is null — peripheral mode not supported."
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        // Service UUID list carries the ANCS UUID (see class doc on solicitation).
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .addServiceUuid(ParcelUuid(AncsUuids.ANCS))
            .build()
        advertiser?.startAdvertising(settings, data, object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                update { it.copy(advertising = true, advertiseResult = "started OK") }
                log("Advertiser started. iPhone: Settings -> Bluetooth, look for this phone, pair, tap Share Notifications.")
            }

            override fun onStartFailure(errorCode: Int) {
                val reason = when (errorCode) {
                    ADVERTISE_FAILED_ALREADY_STARTED -> "already started"
                    ADVERTISE_FAILED_DATA_TOO_LARGE -> "advertising data too large"
                    ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "advertising unsupported on this device"
                    ADVERTISE_FAILED_INTERNAL_ERROR -> "internal error"
                    ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "too many advertisers"
                    else -> "error $errorCode"
                }
                update { it.copy(advertising = false, advertiseResult = "FAILED: $reason") }
                log("Advertiser FAILED: $reason")
            }
        })
        return "Advertising start requested."
    }

    fun stopAdvertising() {
        try { advertiser?.stopAdvertising(object : AdvertiseCallback() {}) } catch (_: Exception) {}
        update { it.copy(advertising = false, advertiseResult = "stopped") }
        log("Advertiser stopped.")
    }

    /** Connect as GATT client to the bonded iPhone and subscribe to ANCS. */
    @SuppressLint("MissingPermission")
    fun connectToIphone() {
        val device = bondedIphone()
        if (device == null) {
            log("No bonded iPhone found. Pair first from iPhone Settings -> Bluetooth.")
            update { it.copy(gattState = "no bonded iPhone") }
            return
        }
        update { it.copy(bondedIphone = "${device.name} (${device.address})", gattState = "connecting") }
        log("Connecting GATT to ${device.name}...")
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, statusCode: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                update { it.copy(gattState = "connected, discovering services") }
                log("GATT connected to iPhone. Discovering services...")
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                update { it.copy(gattState = "disconnected", subscribed = false) }
                log("GATT disconnected.")
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, statusCode: Int) {
            val service = g.getService(AncsUuids.ANCS)
            if (service == null) {
                update { it.copy(gattState = "connected, ANCS service NOT found") }
                log("ANCS service not found on iPhone. Bonding may be incomplete — re-pair and accept Share Notifications.")
                return
            }
            notificationSource = service.getCharacteristic(AncsUuids.NOTIFICATION_SOURCE)
            controlPoint = service.getCharacteristic(AncsUuids.CONTROL_POINT)
            dataSource = service.getCharacteristic(AncsUuids.DATA_SOURCE)
            if (notificationSource == null || controlPoint == null || dataSource == null) {
                update { it.copy(gattState = "connected, ANCS characteristics missing") }
                log("ANCS service found but one or more characteristics are missing.")
                return
            }
            update { it.copy(gattState = "ANCS found, subscribing") }
            log("ANCS service found. Subscribing to Notification Source + Data Source...")
            subscribe(notificationSource!!)
            subscribe(dataSource!!)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, statusCode: Int) {
            if (descriptor.characteristic.uuid == AncsUuids.DATA_SOURCE) {
                update { it.copy(subscribed = true, gattState = "subscribed, waiting for notifications") }
                log("Subscribed to ANCS. Waiting for iPhone notifications.")
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            when (characteristic.uuid) {
                AncsUuids.NOTIFICATION_SOURCE -> handleNotificationSource(characteristic.value)
                AncsUuids.DATA_SOURCE -> handleDataSource(characteristic.value)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun subscribe(c: BluetoothGattCharacteristic) {
        gatt?.setCharacteristicNotification(c, true)
        val cccd = c.getDescriptor(AncsUuids.CCCD)
        if (cccd != null) {
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            gatt?.writeDescriptor(cccd)
        }
    }

    // --- ANCS protocol parsing (Apple ANCS Specification v1.0) ---

    /** Pending attribute responses keyed by notification UID. */
    private val pending = mutableMapOf<Int, MutableMap<Int, String>>()

    private fun handleNotificationSource(value: ByteArray) {
        if (value.size < 8) return
        val eventId = value[0].toInt() // 0 Added, 1 Modified, 2 Removed
        val categoryId = value[2].toInt()
        val uid = ByteBuffer.wrap(value, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val kind = when (eventId) { 0 -> "Added"; 1 -> "Modified"; else -> "Removed" }
        update { it.copy(eventsReceived = it.eventsReceived + 1) }
        log("ANCS event: $kind category=$categoryId uid=$uid")
        if (eventId == 2) return // Removed: nothing to fetch.
        requestAttributes(uid)
    }

    @SuppressLint("MissingPermission")
    private fun requestAttributes(uid: Int) {
        val cp = controlPoint ?: return
        // CommandID 0 = GetNotificationAttributes, then UID, then attribute IDs
        // 0 AppIdentifier, 1 Title, 2 Subtitle, 3 Message, 4 Date,
        // 5 PositiveActionLabel, 6 NegativeActionLabel.
        val cmd = byteArrayOf(
            0,
            uid.toByte(), (uid shr 8).toByte(), (uid shr 16).toByte(), (uid shr 24).toByte(),
            0, 1, 2, 3, 5, 6,
        )
        cp.value = cmd
        cp.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        gatt?.writeCharacteristic(cp)
    }

    private fun handleDataSource(value: ByteArray) {
        if (value.size < 5) return
        // CommandID 0 = GetNotificationAttributes response, then UID, then TLV list.
        if (value[0].toInt() != 0) return
        val uid = ByteBuffer.wrap(value, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
        var i = 5
        val attrs = pending.getOrPut(uid) { mutableMapOf() }
        while (i + 3 <= value.size) {
            val attrId = value[i].toInt()
            val len = ByteBuffer.wrap(value, i + 1, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            if (i + 3 + len > value.size) break
            val text = String(value, i + 3, len, Charsets.UTF_8)
            attrs[attrId] = text
            i += 3 + len
        }
        // Attribute 3 (Message) is last in our request, so a response carrying
        // it is treated as complete.
        if (attrs.containsKey(3) || attrs.containsKey(1)) {
            val appId = attrs[0] ?: "iPhone"
            val title = attrs[1] ?: ""
            val subtitle = attrs[2] ?: ""
            val body = listOf(subtitle, attrs[3] ?: "").filter { it.isNotBlank() }.joinToString("\n")
            val positive = attrs[5]
            val negative = attrs[6]
            pending.remove(uid)
            log("ANCS notification from $appId: $title")
            onNotification?.invoke(appId, title, body, positive, negative)
        }
    }

    fun disconnect() {
        try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) {}
        gatt = null
        update { it.copy(gattState = "not connected", subscribed = false) }
    }
}
