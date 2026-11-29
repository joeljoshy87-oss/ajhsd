package com.gocart.relay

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
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Receives ESP32/ESP8266 scale, IMU, IR-hand, and barcode telemetry over Wi-Fi
 * (UDP / TCP / HTTP) or Bluetooth (Classic SPP RFCOMM / BLE GATT Nordic UART).
 *
 * Non-fatal by design: if ESP hardware is powered off or not yet programmed,
 * background listeners keep waiting/reconnecting without interrupting video relay.
 */
class EspTransportManager(
    private val context: Context,
    private val endpoint: EspEndpointSpec,
    private val onLine: (String) -> Unit,
    private val onStatus: (state: String, message: String) -> Unit
) {
    private val running = AtomicBoolean(false)

    @Volatile
    private var workerThread: Thread? = null

    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    private var activeUdpSocket: DatagramSocket? = null

    @Volatile
    private var activeBtSocket: BluetoothSocket? = null

    @Volatile
    private var activeGatt: BluetoothGatt? = null

    fun start() {
        if (endpoint.mode == EspTransportMode.NONE || endpoint.mode == EspTransportMode.WEBSOCKET) {
            return
        }
        if (!running.compareAndSet(false, true)) return

        val thread = Thread(
            {
                when (endpoint.mode) {
                    EspTransportMode.UDP -> runUdpLoop()
                    EspTransportMode.TCP -> runTcpLoop()
                    EspTransportMode.HTTP -> runHttpPollLoop()
                    EspTransportMode.BLUETOOTH_CLASSIC -> runBtClassicLoop()
                    EspTransportMode.BLUETOOTH_BLE -> runBleLoop()
                    EspTransportMode.NONE, EspTransportMode.WEBSOCKET -> Unit
                }
            },
            "GoCart-ESP-${endpoint.mode.name}"
        ).apply {
            isDaemon = true
            start()
        }
        workerThread = thread
    }

    fun stop() {
        running.set(false)
        closeActiveHandles()
        workerThread?.interrupt()
        workerThread = null
    }

    private fun closeActiveHandles() {
        try {
            activeUdpSocket?.close()
        } catch (_: Throwable) {
        } finally {
            activeUdpSocket = null
        }
        try {
            activeSocket?.close()
        } catch (_: Throwable) {
        } finally {
            activeSocket = null
        }
        try {
            activeBtSocket?.close()
        } catch (_: Throwable) {
        } finally {
            activeBtSocket = null
        }
        try {
            activeGatt?.disconnect()
            activeGatt?.close()
        } catch (_: Throwable) {
        } finally {
            activeGatt = null
        }
    }

    private fun sleepWithStop(delayMs: Long) {
        val deadline = System.currentTimeMillis() + delayMs
        while (running.get() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(minOf(200L, maxOf(10L, deadline - System.currentTimeMillis())))
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun runUdpLoop() {
        val buf = ByteArray(4096)
        var backoffMs = 1000L
        while (running.get()) {
            var udp: DatagramSocket? = null
            try {
                udp = DatagramSocket(null).apply {
                    reuseAddress = true
                    soTimeout = 1000
                    bind(InetSocketAddress(endpoint.port))
                }
                activeUdpSocket = udp
                backoffMs = 1000L
                onStatus("listening", "[ESP] Listening UDP :${endpoint.port}")

                var receivedFirst = false
                while (running.get()) {
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        udp.receive(packet)
                        val payload = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                        if (!receivedFirst) {
                            receivedFirst = true
                            onStatus("connected", "[ESP] UDP receiving from ${packet.address.hostAddress}")
                        }
                        payload.lineSequence()
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .forEach(onLine)
                    } catch (_: java.net.SocketTimeoutException) {
                        // Idle timeout lets loop inspect running flag cleanly.
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    onStatus("reconnecting", "[ESP] UDP error (${t.message}); retry in ${backoffMs / 1000}s")
                }
            } finally {
                activeUdpSocket = null
                try {
                    udp?.close()
                } catch (_: Throwable) {
                }
            }
            if (running.get()) {
                sleepWithStop(backoffMs)
                backoffMs = minOf(5000L, backoffMs + 1000L)
            }
        }
    }

    private fun runTcpLoop() {
        var backoffMs = 1000L
        while (running.get()) {
            var sock: Socket? = null
            try {
                onStatus("connecting", "[ESP] Connecting TCP ${endpoint.host}:${endpoint.port} ...")
                sock = Socket().apply {
                    soTimeout = 5000
                    connect(InetSocketAddress(endpoint.host, endpoint.port), 3500)
                }
                activeSocket = sock
                backoffMs = 1000L
                onStatus("connected", "[ESP] TCP connected (${endpoint.host}:${endpoint.port})")

                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                while (running.get()) {
                    val line = try {
                        reader.readLine()
                    } catch (_: java.net.SocketTimeoutException) {
                        continue
                    } ?: break
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        onLine(trimmed)
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    onStatus("reconnecting", "[ESP] TCP waiting (${t.message}); retry in ${backoffMs / 1000}s")
                }
            } finally {
                activeSocket = null
                try {
                    sock?.close()
                } catch (_: Throwable) {
                }
            }
            if (running.get()) {
                sleepWithStop(backoffMs)
                backoffMs = minOf(5000L, backoffMs + 1000L)
            }
        }
    }

    private fun runHttpPollLoop() {
        var connected = false
        var backoffMs = 1000L
        while (running.get()) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(endpoint.normalizedUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 2000
                    readTimeout = 2000
                    requestMethod = "GET"
                }
                val code = conn.responseCode
                if (code in 200..299) {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
                    if (!connected) {
                        connected = true
                        backoffMs = 1000L
                        onStatus("connected", "[ESP] HTTP polling ${endpoint.normalizedUrl}")
                    }
                    if (body.startsWith("{") && body.endsWith("}")) {
                        onLine(body)
                    } else {
                        body.lineSequence()
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .forEach(onLine)
                    }
                    sleepWithStop(150L)
                    continue
                }
                throw IllegalStateException("HTTP $code")
            } catch (t: Throwable) {
                connected = false
                if (running.get()) {
                    onStatus("reconnecting", "[ESP] HTTP waiting (${t.message}); retry in ${backoffMs / 1000}s")
                    sleepWithStop(backoffMs)
                    backoffMs = minOf(5000L, backoffMs + 1000L)
                }
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun runBtClassicLoop() {
        val adapter = getBluetoothAdapter(context)
        if (adapter == null || !adapter.isEnabled) {
            onStatus("error", "[ESP] Bluetooth adapter disabled or unavailable.")
            return
        }
        if (!hasBluetoothConnectPermission(context)) {
            onStatus("error", "[ESP] Missing BLUETOOTH_CONNECT permission for bt://${endpoint.btAddress}.")
            return
        }

        var backoffMs = 1500L
        while (running.get()) {
            var btSock: BluetoothSocket? = null
            try {
                onStatus("connecting", "[ESP] Connecting BT Classic ${endpoint.btAddress} ...")
                try {
                    adapter.cancelDiscovery()
                } catch (_: SecurityException) {
                }
                val device = adapter.getRemoteDevice(endpoint.btAddress)
                btSock = device.createRfcommSocketToServiceRecord(SPP_UUID)
                activeBtSocket = btSock
                btSock.connect()

                backoffMs = 1500L
                onStatus("connected", "[ESP] BT SPP connected (${endpoint.btAddress})")
                val reader = BufferedReader(InputStreamReader(btSock.inputStream, Charsets.UTF_8))
                while (running.get()) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        onLine(trimmed)
                    }
                }
            } catch (se: SecurityException) {
                onStatus("error", "[ESP] Bluetooth permission denied: ${se.message}")
                break
            } catch (t: Throwable) {
                if (running.get()) {
                    onStatus("reconnecting", "[ESP] BT SPP waiting (${t.message}); retry in ${backoffMs / 1000}s")
                }
            } finally {
                activeBtSocket = null
                try {
                    btSock?.close()
                } catch (_: Throwable) {
                }
            }
            if (running.get()) {
                sleepWithStop(backoffMs)
                backoffMs = minOf(5000L, backoffMs + 1000L)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun runBleLoop() {
        val adapter = getBluetoothAdapter(context)
        if (adapter == null || !adapter.isEnabled) {
            onStatus("error", "[ESP] Bluetooth adapter disabled or unavailable.")
            return
        }
        if (!hasBluetoothConnectPermission(context)) {
            onStatus("error", "[ESP] Missing BLUETOOTH_CONNECT permission for ble://${endpoint.btAddress}.")
            return
        }

        var backoffMs = 1500L
        while (running.get()) {
            val doneLatch = CountDownLatch(1)
            val rxBuffer = StringBuilder()
            var gatt: BluetoothGatt? = null

            val callback = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    if (!running.get()) {
                        doneLatch.countDown()
                        return
                    }
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        onStatus("connecting", "[ESP] BLE connected; requesting MTU 128...")
                        try {
                            if (!g.requestMtu(128)) {
                                onStatus("connecting", "[ESP] BLE MTU request unsupported; discovering services...")
                                if (!g.discoverServices()) {
                                    onStatus("reconnecting", "[ESP] BLE service discovery failed to start")
                                    doneLatch.countDown()
                                }
                            }
                        } catch (_: SecurityException) {
                            doneLatch.countDown()
                        }
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        onStatus("reconnecting", "[ESP] BLE disconnected (status=$status)")
                        doneLatch.countDown()
                    }
                }

                override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                    if (!running.get()) {
                        doneLatch.countDown()
                        return
                    }
                    val mtuLabel = if (status == BluetoothGatt.GATT_SUCCESS) {
                        "MTU=$mtu"
                    } else {
                        "MTU=$mtu (status=$status)"
                    }
                    onStatus("connecting", "[ESP] BLE $mtuLabel; discovering services...")
                    try {
                        if (!g.discoverServices()) {
                            onStatus("reconnecting", "[ESP] BLE service discovery failed to start")
                            doneLatch.countDown()
                        }
                    } catch (_: SecurityException) {
                        doneLatch.countDown()
                    }
                }

                override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        onStatus("reconnecting", "[ESP] BLE service discovery failed ($status)")
                        doneLatch.countDown()
                        return
                    }
                    val targetChar = findBleNotifyCharacteristic(g)
                    if (targetChar == null) {
                        onStatus("error", "[ESP] BLE device has no NOTIFY characteristic (NUS or custom).")
                        doneLatch.countDown()
                        return
                    }
                    backoffMs = 1500L
                    try {
                        g.setCharacteristicNotification(targetChar, true)
                        val cccd = targetChar.getDescriptor(CCCD_UUID)
                        if (cccd != null) {
                            val enableVal = if (
                                (targetChar.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                            ) {
                                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            } else {
                                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                g.writeDescriptor(cccd, enableVal)
                            } else {
                                @Suppress("DEPRECATION")
                                run {
                                    cccd.value = enableVal
                                    g.writeDescriptor(cccd)
                                }
                            }
                        }
                        onStatus("connected", "[ESP] BLE streaming (${targetChar.uuid})")
                    } catch (t: Throwable) {
                        onStatus("reconnecting", "[ESP] BLE notify subscribe failed: ${t.message}")
                        doneLatch.countDown()
                    }
                }

                override fun onCharacteristicChanged(
                    g: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray
                ) {
                    handleBleBytes(value, rxBuffer)
                }

                @Deprecated("Deprecated in API 33")
                override fun onCharacteristicChanged(
                    g: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic
                ) {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        @Suppress("DEPRECATION")
                        val value = characteristic.value ?: return
                        handleBleBytes(value, rxBuffer)
                    }
                }
            }

            try {
                onStatus("connecting", "[ESP] Connecting BLE ${endpoint.btAddress} ...")
                val device = adapter.getRemoteDevice(endpoint.btAddress)
                gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                activeGatt = gatt
                while (running.get() && !doneLatch.await(500, TimeUnit.MILLISECONDS)) {
                    // Wait cleanly until disconnect or service stop.
                }
            } catch (se: SecurityException) {
                onStatus("error", "[ESP] BLE permission denied: ${se.message}")
                break
            } catch (t: Throwable) {
                if (running.get()) {
                    onStatus("reconnecting", "[ESP] BLE error (${t.message}); retry in ${backoffMs / 1000}s")
                }
            } finally {
                activeGatt = null
                try {
                    gatt?.disconnect()
                    gatt?.close()
                } catch (_: Throwable) {
                }
            }

            if (running.get()) {
                sleepWithStop(backoffMs)
                backoffMs = minOf(5000L, backoffMs + 1000L)
            }
        }
    }

    private fun handleBleBytes(value: ByteArray, rxBuffer: StringBuilder) {
        val chunk = String(value, Charsets.UTF_8)
        if (chunk.isEmpty()) return
        synchronized(rxBuffer) {
            rxBuffer.append(chunk)
            if (rxBuffer.length > 4096) {
                rxBuffer.delete(0, rxBuffer.length - 2048)
                val nextNl = rxBuffer.indexOf("\n")
                if (nextNl >= 0) {
                    rxBuffer.delete(0, nextNl + 1)
                } else {
                    rxBuffer.setLength(0)
                }
            }
            extractCompleteMessages(rxBuffer).forEach(onLine)
        }
    }

    private fun findBleNotifyCharacteristic(gatt: BluetoothGatt): BluetoothGattCharacteristic? {
        val nus = gatt.getService(NUS_SERVICE_UUID)?.getCharacteristic(NUS_TX_CHAR_UUID)
        if (nus != null) return nus

        for (service in gatt.services) {
            if (service.uuid == GAP_SERVICE_UUID || service.uuid == GATT_SERVICE_UUID) continue
            for (ch in service.characteristics) {
                val props = ch.properties
                if ((props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ||
                    (props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                ) {
                    return ch
                }
            }
        }
        return null
    }

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        val NUS_SERVICE_UUID: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val NUS_TX_CHAR_UUID: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
        private val GAP_SERVICE_UUID: UUID = UUID.fromString("00001800-0000-1000-8000-00805F9B34FB")
        private val GATT_SERVICE_UUID: UUID = UUID.fromString("00001801-0000-1000-8000-00805F9B34FB")

        fun getBluetoothAdapter(context: Context): BluetoothAdapter? {
            val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            return mgr?.adapter
        }

        fun hasBluetoothConnectPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        }

        fun hasBluetoothScanPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_SCAN
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACCESS_FINE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED
            }
        }

        /**
         * Extracts complete `\n`-delimited messages from a streaming BLE/chunked buffer.
         * Partial fragments without a trailing `\n` remain buffered until completed so
         * multi-chunk JSON packets (MTU 23 or 128) are never emitted torn.
         */
        fun extractCompleteMessages(buffer: StringBuilder): List<String> {
            val out = mutableListOf<String>()
            while (true) {
                val nlIdx = buffer.indexOf("\n")
                if (nlIdx < 0) break
                val line = buffer.substring(0, nlIdx).trim()
                buffer.delete(0, nlIdx + 1)
                if (line.isNotEmpty()) {
                    out.add(line)
                }
            }
            return out
        }
    }
}
