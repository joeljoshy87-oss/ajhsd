package com.gocart.camlib

import android.content.Context
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * UDP LAN/Hotspot discovery helper for advertising and discovering `GoCart Cam2 Host` instances.
 */
object LanBeacon {
    const val DEFAULT_BEACON_PORT = 8889
    const val BEACON_PREFIX = CameraFrameUtils.BEACON_PREFIX

    private val IGNORED_IFACE_PREFIXES = listOf(
        "rmnet", "ccmni", "pdp", "clat", "tun", "tap", "ppp", "dummy", "v4-", "lo"
    )
    private val PREFERRED_IFACE_PREFIXES = listOf(
        "wlan", "ap", "swlan", "eth", "rndis", "usb"
    )

    fun formatBeaconPayload(streamUrl: String): String = "$BEACON_PREFIX${streamUrl.trim()}"

    /**
     * Returns non-loopback, non-cellular RFC1918 IPv4 addresses on local LAN/Wi-Fi/Hotspot
     * interfaces, prioritizing `wlan`/`ap`/`eth`/`usb` interfaces first.
     */
    fun resolveLanIpv4Addresses(): List<String> {
        val preferred = mutableListOf<String>()
        val fallback = mutableListOf<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name?.lowercase().orEmpty()
                if (IGNORED_IFACE_PREFIXES.any { name.startsWith(it) }) continue

                val isPreferred = PREFERRED_IFACE_PREFIXES.any { name.startsWith(it) }
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr !is Inet4Address) continue
                    if (addr.isLoopbackAddress || addr.isLinkLocalAddress ||
                        addr.isMulticastAddress || addr.isAnyLocalAddress
                    ) continue
                    if (!addr.isSiteLocalAddress) continue
                    val hostAddr = addr.hostAddress ?: continue
                    if (isPreferred) preferred.add(hostAddr) else fallback.add(hostAddr)
                }
            }
        } catch (_: Exception) {
            // Return whatever was gathered safely.
        }
        return (preferred + fallback).distinct()
    }

    /**
     * Resolves UDP destination targets for beacons: Hotspot DHCP gateway IP, directed subnet
     * broadcast addresses, and `"255.255.255.255"`.
     */
    @Suppress("DEPRECATION")
    fun resolveBroadcastTargets(context: Context): List<String> {
        val targets = LinkedHashSet<String>()

        try {
            val wifiManager =
                context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val dhcp = wifiManager?.dhcpInfo
            if (dhcp != null) {
                if (dhcp.gateway != 0) {
                    targets.add(intToIpv4(dhcp.gateway))
                }
                if (dhcp.ipAddress != 0 && dhcp.netmask != 0) {
                    val directedBroadcast = (dhcp.ipAddress and dhcp.netmask) or dhcp.netmask.inv()
                    targets.add(intToIpv4(directedBroadcast))
                }
            }
        } catch (_: Exception) {
            // Wi-Fi service unavailable or restricted; interface scan still runs below.
        }

        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            if (ifaces != null) {
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    val name = iface.name?.lowercase().orEmpty()
                    if (IGNORED_IFACE_PREFIXES.any { name.startsWith(it) }) continue

                    for (ifaceAddr in iface.interfaceAddresses) {
                        val addr = ifaceAddr.address
                        if (addr !is Inet4Address || !addr.isSiteLocalAddress) continue
                        val bcast = ifaceAddr.broadcast?.hostAddress
                        if (!bcast.isNullOrBlank() && bcast != "0.0.0.0") {
                            targets.add(bcast)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Fallback to global broadcast below.
        }

        targets.add("255.255.255.255")
        return targets.toList()
    }

    private fun intToIpv4(ipLittleEndian: Int): String =
        "${ipLittleEndian and 0xFF}." +
            "${(ipLittleEndian ushr 8) and 0xFF}." +
            "${(ipLittleEndian ushr 16) and 0xFF}." +
            "${(ipLittleEndian ushr 24) and 0xFF}"

    /**
     * Periodically broadcasts `GOCART_CAM2 <url>` UDP beacons over [port] while running.
     */
    class BeaconBroadcaster(
        private val context: Context,
        private val port: Int = DEFAULT_BEACON_PORT,
        private val getStreamUrl: () -> String?,
        private val onLog: (String) -> Unit = {}
    ) {
        private val running = AtomicBoolean(false)

        @Volatile
        private var thread: Thread? = null

        @Volatile
        private var socket: DatagramSocket? = null

        fun start() {
            if (!running.compareAndSet(false, true)) return
            val worker = Thread({
                var localSocket: DatagramSocket? = null
                try {
                    localSocket = DatagramSocket().apply {
                        broadcast = true
                        reuseAddress = true
                    }
                    socket = localSocket
                    while (running.get()) {
                        val url = getStreamUrl()?.trim()?.takeIf { it.isNotEmpty() }
                        if (url != null) {
                            val payload = formatBeaconPayload(url).toByteArray(Charsets.UTF_8)
                            val targets = resolveBroadcastTargets(context)
                            for (target in targets) {
                                if (!running.get()) break
                                try {
                                    val addr = InetAddress.getByName(target)
                                    val packet = DatagramPacket(payload, payload.size, addr, port)
                                    localSocket.send(packet)
                                } catch (_: Exception) {
                                    // Best-effort per target; other targets (e.g. gateway IP) still succeed.
                                }
                            }
                        }
                        try {
                            Thread.sleep(BEACON_INTERVAL_MS)
                        } catch (_: InterruptedException) {
                            if (!running.get()) break
                        }
                    }
                } catch (exc: Exception) {
                    if (running.get()) {
                        onLog("[BeaconTX] Stopped with error: ${exc.message}")
                    }
                } finally {
                    try {
                        localSocket?.close()
                    } catch (_: Exception) {
                    }
                    socket = null
                }
            }, "gocart-beacon-tx").apply { isDaemon = true }
            thread = worker
            worker.start()
        }

        fun stop() {
            if (!running.compareAndSet(true, false)) return
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            val t = thread
            thread = null
            t?.interrupt()
            try {
                t?.join(500)
            } catch (_: InterruptedException) {
            }
        }
    }

    /**
     * Listens for `GOCART_CAM2 http://...` UDP beacons on [port] while open.
     */
    class BeaconListener(
        private val port: Int = DEFAULT_BEACON_PORT,
        private val onDiscovered: (url: String, senderIp: String) -> Unit,
        private val onLog: (String) -> Unit = {}
    ) {
        private val running = AtomicBoolean(false)

        @Volatile
        private var thread: Thread? = null

        @Volatile
        private var socket: DatagramSocket? = null

        fun start() {
            if (!running.compareAndSet(false, true)) return
            val worker = Thread({
                var localSocket: DatagramSocket? = null
                try {
                    localSocket = DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        soTimeout = 1000
                        bind(InetSocketAddress(port))
                    }
                    socket = localSocket
                    val buf = ByteArray(1024)
                    while (running.get()) {
                        val packet = DatagramPacket(buf, buf.size)
                        try {
                            localSocket.receive(packet)
                            val raw = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                            val url = CameraFrameUtils.parseCam2BeaconPayload(raw)
                            if (url != null) {
                                val senderIp = packet.address?.hostAddress.orEmpty()
                                onDiscovered(url, senderIp)
                            }
                        } catch (_: SocketTimeoutException) {
                            // Loop to recheck running flag.
                        }
                    }
                } catch (exc: Exception) {
                    if (running.get()) {
                        onLog("[BeaconRX] Listener error on :$port: ${exc.message}")
                    }
                } finally {
                    try {
                        localSocket?.close()
                    } catch (_: Exception) {
                    }
                    socket = null
                }
            }, "gocart-beacon-rx").apply { isDaemon = true }
            thread = worker
            worker.start()
        }

        fun stop() {
            if (!running.compareAndSet(true, false)) return
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            val t = thread
            thread = null
            t?.interrupt()
            try {
                t?.join(500)
            } catch (_: InterruptedException) {
            }
        }
    }

    private const val BEACON_INTERVAL_MS = 1200L
}
