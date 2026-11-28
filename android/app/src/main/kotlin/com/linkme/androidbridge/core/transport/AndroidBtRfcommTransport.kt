package com.linkme.androidbridge.core.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import com.linkme.androidbridge.core.protocol.FrameDecoder
import com.linkme.androidbridge.core.protocol.WireFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale
import java.util.UUID

/**
 * Continuous Bluetooth Classic RFCOMM stream socket transport for Android.
 *
 * Real-device fixes for Samsung/Galaxy hardware:
 *  - Bluetooth MAC addresses are normalised (`aa-bb-cc...` → `AA:BB:CC...`) and validated with
 *    [BluetoothAdapter.checkBluetoothAddress] before [BluetoothAdapter.getRemoteDevice], which
 *    otherwise throws IllegalArgumentException on QR codes with hyphenated addresses.
 *  - Active discovery is cancelled immediately before dialling: inbound BluetoothSocket.connect()
 *    calls fail or time out while a discovery scan is running.
 *  - The dial ladder is insecure SPP → secure SPP → reflective insecure channel 1 → reflective
 *    channel 1, so a Mac that publishes its listener on a fallback channel still links.
 */
class AndroidBtRfcommTransport(
    private val scope: CoroutineScope,
    private val bluetoothAdapter: BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()
) {
    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        const val SERVICE_NAME = "LinkMeBridge"

        private val ADDRESS_PATTERN = Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$")

        /** Normalises hyphenated / lowercase / raw-hex MACs into `AA:BB:CC:DD:EE:FF`. */
        fun normalizeAddress(raw: String?): String? {
            var candidate = raw?.trim()?.replace("-", ":")?.replace(" ", "")?.uppercase(Locale.US) ?: return null
            if (!candidate.contains(":") && candidate.length == 12 && candidate.all { it.isDigit() || it in 'A'..'F' }) {
                candidate = candidate.chunked(2).joinToString(":")
            }
            if (!ADDRESS_PATTERN.matches(candidate)) return null
            if (candidate == "00:00:00:00:00:00") return null
            return candidate
        }

        fun isValidAddress(raw: String?): Boolean =
            normalizeAddress(raw)?.let { BluetoothAdapter.checkBluetoothAddress(it) } == true
    }

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val _serverStatus = MutableStateFlow("Idle")
    val serverStatus: StateFlow<String> = _serverStatus.asStateFlow()

    @Volatile
    private var activeSocket: BluetoothSocket? = null

    @Volatile
    private var serverSocket: BluetoothServerSocket? = null

    private var serverJob: Job? = null
    private var readJob: Job? = null
    private val connectMutex = Mutex()

    var onFrameReceived: ((WireFrame) -> Unit)? = null
    var onConnected: (() -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null
    var onDiagnostic: ((String) -> Unit)? = null

    val isAvailable: Boolean
        get() = bluetoothAdapter?.let { adapter -> runCatching { adapter.isEnabled }.getOrDefault(false) } == true

    @get:SuppressLint("MissingPermission")
    val localAdapterAddress: String?
        get() = runCatching { bluetoothAdapter?.address }.getOrNull()?.let { normalizeAddress(it) ?: it }

    @SuppressLint("MissingPermission")
    fun startListening() {
        if (!isAvailable) {
            _serverStatus.value = "Bluetooth off / unavailable"
            return
        }
        serverJob?.cancel()
        serverJob = scope.launch(Dispatchers.IO) {
            try {
                runCatching { serverSocket?.close() }
                val server = bluetoothAdapter?.listenUsingInsecureRfcommWithServiceRecord(SERVICE_NAME, SPP_UUID)
                serverSocket = server
                _serverStatus.value = "Listening (SPP $SERVICE_NAME)"
                onDiagnostic?.invoke("RFCOMM: Server listening as $SERVICE_NAME on ${localAdapterAddress ?: "local adapter"}")

                while (isActive) {
                    val socket = try {
                        server?.accept()
                    } catch (e: IOException) {
                        onDiagnostic?.invoke("RFCOMM: accept() ended: ${e.javaClass.simpleName}: ${e.message}")
                        break
                    } ?: break

                    onDiagnostic?.invoke("RFCOMM: Incoming socket accepted from ${socket.remoteDevice?.address}")
                    attachSocket(socket)
                }
            } catch (e: Exception) {
                _serverStatus.value = "Listen error: ${e.message}"
                onDiagnostic?.invoke("RFCOMM: Server listen error ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun connect(macAddress: String, timeoutMs: Long = 10_000L): Boolean = withContext(Dispatchers.IO) {
        connectMutex.withLock {
            if (!isAvailable) {
                onDiagnostic?.invoke("RFCOMM: Bluetooth adapter unavailable or disabled")
                return@withLock false
            }
            val normalized = normalizeAddress(macAddress)
            if (normalized == null || !BluetoothAdapter.checkBluetoothAddress(normalized)) {
                onDiagnostic?.invoke("RFCOMM: Rejected invalid Bluetooth address \"$macAddress\"")
                return@withLock false
            }
            val device: BluetoothDevice = try {
                bluetoothAdapter!!.getRemoteDevice(normalized)
            } catch (e: Exception) {
                onDiagnostic?.invoke("RFCOMM: getRemoteDevice($normalized) failed: ${e.message}")
                return@withLock false
            }

            // Active discovery makes BluetoothSocket.connect() fail or hang on Samsung devices.
            runCatching { bluetoothAdapter?.cancelDiscovery() }
            onDiagnostic?.invoke("RFCOMM: Dialling $normalized (discovery cancelled)")

            var lastError: Throwable? = null
            val attempts: List<Pair<String, () -> BluetoothSocket>> = listOf(
                "insecure SPP" to { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
                "secure SPP" to { device.createRfcommSocketToServiceRecord(SPP_UUID) },
                "reflection insecure ch1" to {
                    val method = device.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
                    method.invoke(device, 1) as BluetoothSocket
                },
                "reflection secure ch1" to {
                    val method = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                    method.invoke(device, 1) as BluetoothSocket
                }
            )

            for ((label, factory) in attempts) {
                var socket: BluetoothSocket? = null
                try {
                    socket = factory()
                    socket.connect()
                    onDiagnostic?.invoke("RFCOMM: Connected to $normalized via $label")
                    attachSocket(socket)
                    return@withLock true
                } catch (e: Exception) {
                    lastError = e
                    onDiagnostic?.invoke(
                        "RFCOMM: $label failed (${e.javaClass.simpleName}: ${e.message ?: "no message"})"
                    )
                    runCatching { socket?.close() }
                }
            }

            onDiagnostic?.invoke(
                "RFCOMM: All RFCOMM attempts to $normalized failed " +
                    "(${lastError?.javaClass?.simpleName}: ${lastError?.message ?: "unknown"}) — " +
                    "check the Mac is bonded, awake, and its SDP listener is up"
            )
            false
        }
    }

    @Synchronized
    private fun attachSocket(socket: BluetoothSocket) {
        runCatching { activeSocket?.close() }
        activeSocket = socket
        _isConnected.value = true
        onConnected?.invoke()

        readJob?.cancel()
        readJob = scope.launch(Dispatchers.IO) {
            val decoder = FrameDecoder()
            val buffer = ByteArray(8192)
            try {
                val input = socket.inputStream
                while (isActive) {
                    val bytesRead = input.read(buffer)
                    if (bytesRead == -1) break
                    decoder.append(buffer.copyOf(bytesRead))
                    while (true) {
                        val frame = try {
                            decoder.nextFrame()
                        } catch (e: Exception) {
                            onDiagnostic?.invoke("RFCOMM: Frame decode error: ${e.message}")
                            null
                        } ?: break
                        onFrameReceived?.invoke(frame)
                    }
                }
            } catch (e: IOException) {
                onDiagnostic?.invoke("RFCOMM: Socket read ended (${e.javaClass.simpleName}: ${e.message})")
            } finally {
                onSocketDisconnected()
            }
        }
    }

    @Synchronized
    fun sendFrame(frame: WireFrame): Boolean {
        val socket = activeSocket ?: return false
        if (!runCatching { socket.isConnected }.getOrDefault(false)) return false
        return try {
            val bytes = frame.encode()
            val output = socket.outputStream
            output.write(bytes)
            output.flush()
            true
        } catch (e: Exception) {
            onDiagnostic?.invoke("RFCOMM: sendFrame error (${e.javaClass.simpleName}: ${e.message})")
            false
        }
    }

    @Synchronized
    private fun onSocketDisconnected() {
        if (_isConnected.value) {
            _isConnected.value = false
            runCatching { activeSocket?.close() }
            activeSocket = null
            onDiagnostic?.invoke("RFCOMM: Disconnected")
            onDisconnected?.invoke()
        }
    }

    @Synchronized
    fun stop() {
        serverJob?.cancel()
        readJob?.cancel()
        runCatching { serverSocket?.close() }
        runCatching { activeSocket?.close() }
        serverSocket = null
        activeSocket = null
        _isConnected.value = false
        _serverStatus.value = "Stopped"
    }
}
