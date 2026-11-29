package com.linkme.androidbridge.core.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import com.linkme.androidbridge.core.crypto.PairingCrypto
import com.linkme.androidbridge.core.protocol.FrameEncoder
import com.linkme.androidbridge.core.protocol.PairCommitPayload
import com.linkme.androidbridge.core.protocol.PairHelloPayload
import com.linkme.androidbridge.core.protocol.PairingCommitMac
import com.linkme.androidbridge.core.protocol.WireFrame
import com.linkme.androidbridge.core.protocol.WireMessageType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** A Mac advertising the Link-Me pairing service, as seen by this phone. */
data class NearbyPairingPeer(
    val address: String,
    val name: String,
    val rssi: Int
)

/**
 * Pairing state machine for the phone side of the Bluetooth handshake.
 *
 * The phone is the GATT client: it scans for the Mac's `414D0001` peripheral, opens the
 * link, asks for the Mac's ephemeral PAIR_HELLO (which carries the session nonce), derives
 * the 6-digit SAS locally, and only sends PAIR_COMMIT once the user types the code the Mac
 * is displaying. That proves physical presence without a QR camera or a TCP port guess.
 */
sealed class PairingLinkState {
    data object Idle : PairingLinkState()
    data object Scanning : PairingLinkState()
    data class Connecting(val peerName: String) : PairingLinkState()
    data class AwaitingCode(
        val deviceId: String,
        val deviceName: String,
        val certSha256: String,
        val sasCode: String,
        val mismatch: Boolean = false
    ) : PairingLinkState()
    data class Committing(val peerName: String) : PairingLinkState()
    data class Paired(
        val deviceId: String,
        val deviceName: String,
        val certSha256: String,
        val sharedBleSecret: ByteArray,
        val sessionKey: ByteArray
    ) : PairingLinkState()
    data class Failed(val message: String) : PairingLinkState()
}

class PairingGattClient(
    private val context: Context,
    private val identityDeviceId: String,
    private val identityCertSha256: String,
    private val localDeviceName: String
) {
    companion object {
        const val CONNECT_TIMEOUT_MS = 20_000L
        private const val SCAN_STALE_MS = 12_000L
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val writeExecutor = Executors.newSingleThreadExecutor()
    private val reassembler = BluetoothPacketReassembler()
    private val nearbyByAddress = ConcurrentHashMap<String, NearbyPairingPeer>()
    private val lastSeenMs = ConcurrentHashMap<String, Long>()

    private val _nearby = MutableStateFlow<List<NearbyPairingPeer>>(emptyList())
    val nearby: StateFlow<List<NearbyPairingPeer>> = _nearby.asStateFlow()

    private val _state = MutableStateFlow<PairingLinkState>(PairingLinkState.Idle)
    val state: StateFlow<PairingLinkState> = _state.asStateFlow()

    private var session: PairingCrypto? = null
    private var scanCallback: ScanCallback? = null
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var negotiatedMtu: Int = 23
    private var connectTimeout: ScheduledFuture<*>? = null
    private var codeTimeout: ScheduledFuture<*>? = null
    private var pruneFuture: ScheduledFuture<*>? = null
    private var pendingCommit: PairCommitPayload? = null
    private var macDeviceId: String = ""
    private var macDeviceName: String = ""
    private var macCertSha256: String = ""
    private var derivedSharedSecret: ByteArray? = null
    private var derivedSessionKey: ByteArray? = null
    private var sasCode: String = ""

    @Volatile private var isConnected = false
    @Volatile private var cccdReady = false
    @Volatile private var servicesReady = false
    @Volatile private var servicesRequested = false
    @Volatile private var writeLatch: CountDownLatch? = null
    @Volatile private var writeStatus: Int = BluetoothGatt.GATT_FAILURE

    // ---------------------------------------------------------------- discovery

    @SuppressLint("MissingPermission")
    fun startDiscovery() {
        if (!hasBluetoothPermissions()) {
            _state.value = PairingLinkState.Failed("Bluetooth permission is required to find nearby Macs")
            return
        }
        val scanner = context.getSystemService(BluetoothManager::class.java)
            ?.adapter?.bluetoothLeScanner
        if (scanner == null) {
            _state.value = PairingLinkState.Failed("Bluetooth is off or unavailable")
            return
        }
        stopDiscovery()
        nearbyByAddress.clear()
        lastSeenMs.clear()
        _nearby.value = emptyList()
        _state.value = PairingLinkState.Scanning

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val advertisesService = result.scanRecord?.serviceUuids
                    ?.any { it.uuid == BlePeripheralManager.SERVICE_UUID } == true
                if (!advertisesService) return
                val advertisedName = result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
                val label = advertisedName ?: "Nearby Mac"
                if (advertisedName != null && advertisedName == localDeviceName) return
                nearbyByAddress[result.device.address] = NearbyPairingPeer(
                    address = result.device.address,
                    name = label,
                    rssi = result.rssi
                )
                lastSeenMs[result.device.address] = System.currentTimeMillis()
                _nearby.value = nearbyByAddress.values.sortedByDescending { it.rssi }
            }

            override fun onScanFailed(errorCode: Int) {
                _state.value = PairingLinkState.Failed("Bluetooth scan failed (code $errorCode)")
            }
        }
        scanCallback = callback
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(BlePeripheralManager.SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        runCatching { scanner.startScan(listOf(filter), settings, callback) }

        // Drop entries that stopped advertising so the list matches what is in range now.
        pruneFuture?.cancel(false)
        pruneFuture = scheduler.scheduleAtFixedRate(
            {
                if (_state.value is PairingLinkState.Scanning) {
                    val cutoff = System.currentTimeMillis() - SCAN_STALE_MS
                    val stale = lastSeenMs.filterValues { it < cutoff }.keys
                    if (stale.isNotEmpty()) {
                        stale.forEach { key ->
                            nearbyByAddress.remove(key)
                            lastSeenMs.remove(key)
                        }
                        _nearby.value = nearbyByAddress.values.sortedByDescending { it.rssi }
                    }
                }
            },
            SCAN_STALE_MS / 2,
            SCAN_STALE_MS / 2,
            TimeUnit.MILLISECONDS
        )
    }

    @SuppressLint("MissingPermission")
    fun stopDiscovery() {
        scanCallback?.let { cb ->
            runCatching {
                context.getSystemService(BluetoothManager::class.java)
                    ?.adapter?.bluetoothLeScanner?.stopScan(cb)
            }
        }
        scanCallback = null
    }

    // ---------------------------------------------------------------- handshake

    @SuppressLint("MissingPermission")
    fun connectTo(peer: NearbyPairingPeer) {
        if (!hasBluetoothPermissions()) {
            _state.value = PairingLinkState.Failed("Bluetooth permission is required to pair")
            return
        }
        stopDiscovery()
        closeGatt()
        macDeviceId = ""
        macDeviceName = peer.name
        macCertSha256 = ""
        sasCode = ""
        derivedSharedSecret = null
        derivedSessionKey = null
        pendingCommit = null
        isConnected = false
        cccdReady = false
        servicesReady = false
        servicesRequested = false
        negotiatedMtu = 23
        reassembler.reset()
        session = PairingCrypto()
        _state.value = PairingLinkState.Connecting(peer.name)

        val device: BluetoothDevice = runCatching {
            context.getSystemService(BluetoothManager::class.java)!!.adapter.getRemoteDevice(peer.address)
        }.getOrNull() ?: run {
            _state.value = PairingLinkState.Failed("Could not open ${peer.name} — move closer and retry")
            return
        }
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)

        connectTimeout?.cancel(false)
        connectTimeout = scheduler.schedule(
            {
                if (!servicesReady) {
                    fail("Timed out contacting ${peer.name} — keep both devices awake and retry")
                }
            },
            CONNECT_TIMEOUT_MS,
            TimeUnit.MILLISECONDS
        )
    }

    /** Clears the "wrong code" flag while the user retypes, without dropping the link. */
    fun clearMismatch() {
        val current = _state.value as? PairingLinkState.AwaitingCode ?: return
        if (current.mismatch) {
            _state.value = current.copy(mismatch = false)
        }
    }

    /** Called with what the user typed on the phone. Only a correct code releases PAIR_COMMIT. */
    fun submitCode(typed: String) {
        val expected = sasCode
        val commit = pendingCommit
        if (expected.isEmpty() || commit == null) return
        val normalized = typed.filter { it.isDigit() }
        if (normalized != expected) {
            val current = _state.value as? PairingLinkState.AwaitingCode
            _state.value = current?.copy(mismatch = true)
                ?: PairingLinkState.Failed("That code does not match the one on your Mac")
            return
        }
        val peerName = macDeviceName
        _state.value = PairingLinkState.Committing(peerName)
        sendFrame(
            WireFrame(
                WireMessageType.PAIR_COMMIT,
                2L,
                json.encodeToString(PairCommitPayload.serializer(), commit).toByteArray(Charsets.UTF_8)
            )
        )
        codeTimeout?.cancel(false)
        codeTimeout = scheduler.schedule(
            {
                if (_state.value is PairingLinkState.Committing) {
                    fail("Your Mac did not confirm the pairing — check it is still on the pairing screen")
                }
            },
            25_000L,
            TimeUnit.MILLISECONDS
        )
    }

    fun reset() {
        connectTimeout?.cancel(false)
        codeTimeout?.cancel(false)
        pruneFuture?.cancel(false)
        closeGatt()
        _state.value = if (scanCallback != null) PairingLinkState.Scanning else PairingLinkState.Idle
    }

    fun close() {
        connectTimeout?.cancel(false)
        codeTimeout?.cancel(false)
        pruneFuture?.cancel(false)
        stopDiscovery()
        closeGatt()
        scheduler.shutdownNow()
        writeExecutor.shutdownNow()
        _state.value = PairingLinkState.Idle
    }

    private fun fail(message: String) {
        connectTimeout?.cancel(false)
        codeTimeout?.cancel(false)
        closeGatt()
        _state.value = PairingLinkState.Failed(message)
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        writeChar = null
        notifyChar = null
        isConnected = false
        cccdReady = false
        servicesReady = false
        servicesRequested = false
        writeLatch?.countDown()
        writeLatch = null
    }

    private fun hasBluetoothPermissions(): Boolean {
        val scan = ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_SCAN)
        val connect = ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_CONNECT)
        return scan == PackageManager.PERMISSION_GRANTED && connect == PackageManager.PERMISSION_GRANTED
    }

    // ---------------------------------------------------------------- GATT client

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                isConnected = true
                if (!runCatching { gatt.requestMtu(517) }.getOrDefault(false)) {
                    startServiceDiscovery(gatt)
                } else {
                    // Some stacks never answer requestMtu; discovery must not depend on it.
                    scheduler.schedule(
                        { if (!servicesRequested) startServiceDiscovery(gatt) },
                        1500L,
                        TimeUnit.MILLISECONDS
                    )
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                isConnected = false
                when (_state.value) {
                    is PairingLinkState.Connecting,
                    is PairingLinkState.AwaitingCode,
                    is PairingLinkState.Committing ->
                        fail("Bluetooth link to the Mac dropped — retry to reconnect")
                    else -> Unit
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            negotiatedMtu = mtu.coerceIn(23, 517)
            startServiceDiscovery(gatt)
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("Could not read the Mac's pairing service (status $status)")
                return
            }
            val service = gatt.getService(BlePeripheralManager.SERVICE_UUID) ?: run {
                fail("This Mac is not running Link-Me's pairing service")
                return
            }
            writeChar = service.getCharacteristic(BlePeripheralManager.CONTROL_WRITE_CHAR_UUID)
            notifyChar = service.getCharacteristic(BlePeripheralManager.CONTROL_NOTIFY_CHAR_UUID)
            val notifier = notifyChar
            if (writeChar == null || notifier == null) {
                fail("This Mac's pairing service is incomplete — update the Mac app")
                return
            }
            gatt.setCharacteristicNotification(notifier, true)
            val cccd = notifier.getDescriptor(CCCD_UUID)
            if (cccd == null) {
                fail("This Mac's pairing service is missing notifications — update the Mac app")
                return
            }
            val queued = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == 0
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(cccd)
            }
            if (!queued) {
                fail("Could not enable pairing notifications on this Mac")
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("The Mac rejected the pairing notification channel (status $status)")
                return
            }
            cccdReady = true
            servicesReady = true
            connectTimeout?.cancel(false)
            sendPairHello()
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            ingest(value)
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            characteristic.value?.let { ingest(it) }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            writeStatus = status
            writeLatch?.countDown()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startServiceDiscovery(gatt: BluetoothGatt) {
        if (servicesRequested) return
        servicesRequested = true
        if (!runCatching { gatt.discoverServices() }.getOrDefault(false)) {
            fail("Could not query the Mac's pairing service")
        }
    }

    private fun sendPairHello() {
        val crypto = session ?: return
        val hello = PairHelloPayload(
            deviceId = identityDeviceId,
            deviceName = localDeviceName,
            platform = "android",
            ephemeralPublicKey = crypto.publicKeyBase64Url,
            spkiSha256 = identityCertSha256,
            protocolVersion = 3
        )
        sendFrame(
            WireFrame(
                WireMessageType.PAIR_HELLO,
                1L,
                json.encodeToString(PairHelloPayload.serializer(), hello).toByteArray(Charsets.UTF_8)
            )
        )
    }

    private fun ingest(raw: ByteArray) {
        if (raw.isEmpty()) return
        if (raw[0] == BluetoothPacketCodec.ACK_TAG) return
        val envelope = if (raw[0] == BluetoothPacketCodec.DATA_TAG) {
            reassembler.ingest(raw).completeEnvelope ?: return
        } else {
            raw
        }
        val frame = runCatching { WireFrame.decode(envelope) }.getOrNull() ?: return
        when (frame.messageType) {
            WireMessageType.PAIR_HELLO -> handleMacHello(frame.payload.decodeToString())
            WireMessageType.PAIR_ACK -> handlePairAck(frame.payload.decodeToString())
            else -> Unit
        }
    }

    private fun handleMacHello(payload: String) {
        val hello = runCatching { json.decodeFromString<PairHelloPayload>(payload) }.getOrNull() ?: return
        val nonce = hello.nonce?.takeIf { it.length == 32 } ?: return
        val crypto = session ?: return
        val derived = runCatching { crypto.deriveSecrets(hello.ephemeralPublicKey, hexToBytes(nonce)) }
            .getOrElse {
                fail("Could not verify the Mac's pairing key — move closer and retry")
                return
            }
        macDeviceId = hello.deviceId
        macDeviceName = hello.deviceName.ifBlank { macDeviceName }
        macCertSha256 = hello.spkiSha256.lowercase()
        if (macCertSha256.length != 64) {
            fail("This Mac sent an incomplete certificate pin — update the Mac app")
            return
        }
        sasCode = derived.sasCode
        derivedSharedSecret = derived.sharedBleSecret
        derivedSessionKey = derived.sessionKey
        pendingCommit = PairCommitPayload(
            deviceId = identityDeviceId,
            deviceName = localDeviceName,
            platform = "android",
            ephemeralPublicKey = crypto.publicKeyBase64Url,
            spkiSha256 = identityCertSha256,
            sasMacHex = PairingCommitMac.computeHex(
                sharedBleSecret = derived.sharedBleSecret,
                deviceId = identityDeviceId,
                spkiSha256 = identityCertSha256,
                ephemeralPublicKey = crypto.publicKeyBase64Url
            ),
            batteryLevel = 0,
            isCharging = false,
            pairToken = hello.pairToken ?: nonce.take(16).lowercase()
        )
        _state.value = PairingLinkState.AwaitingCode(
            deviceId = macDeviceId,
            deviceName = macDeviceName,
            certSha256 = macCertSha256,
            sasCode = sasCode
        )
    }

    private fun handlePairAck(payload: String) {
        val ack = runCatching { json.decodeFromString<com.linkme.androidbridge.core.protocol.PairAckPayload>(payload) }
            .getOrNull() ?: return
        if (!ack.accepted) {
            fail("Your Mac rejected the pairing request")
            return
        }
        val secret = derivedSharedSecret ?: return
        val sessionKey = derivedSessionKey ?: return
        connectTimeout?.cancel(false)
        codeTimeout?.cancel(false)
        closeGatt()
        _state.value = PairingLinkState.Paired(
            deviceId = macDeviceId,
            deviceName = ack.deviceName.ifBlank { macDeviceName },
            certSha256 = macCertSha256,
            sharedBleSecret = secret,
            sessionKey = sessionKey
        )
    }

    private fun sendFrame(frame: WireFrame) {
        val client = gatt
        val char = writeChar
        val envelope = FrameEncoder.encode(frame)
        if (client == null || char == null || !cccdReady) {
            fail("The Bluetooth link to the Mac is not ready — retry")
            return
        }
        val packets = BluetoothPacketCodec.packetize(envelope, 1L, negotiatedMtu)
        writeExecutor.submit {
            for (packet in packets) {
                if (!writePacket(client, char, packet)) {
                    fail("Bluetooth write to the Mac failed — retry")
                    return@submit
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun writePacket(
        client: BluetoothGatt,
        char: BluetoothGattCharacteristic,
        packet: ByteArray
    ): Boolean {
        val latch = CountDownLatch(1)
        writeStatus = BluetoothGatt.GATT_FAILURE
        writeLatch = latch
        val queued = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            client.writeCharacteristic(char, packet, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == 0
        } else {
            @Suppress("DEPRECATION")
            char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            char.value = packet
            @Suppress("DEPRECATION")
            client.writeCharacteristic(char)
        }
        if (!queued) {
            writeLatch = null
            return false
        }
        val completed = runCatching { latch.await(3000L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        writeLatch = null
        return completed && writeStatus == BluetoothGatt.GATT_SUCCESS
    }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { idx -> hex.substring(idx * 2, idx * 2 + 2).toInt(16).toByte() }
}
