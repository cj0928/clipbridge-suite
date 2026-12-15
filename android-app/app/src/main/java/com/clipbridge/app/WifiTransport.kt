package com.clipbridge.app

import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 局域网对等发现与多设备广播（支持 电脑 <-> 手机 以及 手机 <-> 手机 任意互传）。
 */
class WifiTransport(
    private val config: SyncConfig,
    private val onPayloadReceived: (JSONObject, String) -> Unit,
    private val onLog: (String) -> Unit,
    private val onPeersChanged: () -> Unit
) {
    private val running = AtomicBoolean(false)
    private val peers = ConcurrentHashMap<String, PeerInfo>()
    private var serverSocket: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null

    fun getActivePeers(): List<PeerInfo> {
        val cutoff = System.currentTimeMillis() - 30_000L
        var removed = false
        for ((k, v) in peers) {
            if (v.lastSeenMs < cutoff) {
                peers.remove(k)
                removed = true
            }
        }
        if (removed) onPeersChanged()
        return peers.values.sortedBy { it.name }
    }

    fun start() {
        if (!config.enableWifi || !running.compareAndSet(false, true)) return
        Thread(::udpDiscoveryLoop, "ClipBridge-UDP").start()
        Thread(::tcpServerLoop, "ClipBridge-TCP").start()
        onLog("[Wi-Fi] 已启动监听 UDP:${config.udpPort} / TCP:${config.tcpPort}")
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        runCatching { udpSocket?.close() }
        peers.clear()
        onPeersChanged()
    }

    fun broadcastFrame(frame: ByteArray): Set<String> {
        val reachedIds = mutableSetOf<String>()
        if (!config.enableWifi) return reachedIds

        for (peer in getActivePeers()) {
            try {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress(peer.address, peer.tcpPort), 1300)
                    SyncProtocol.writeFrame(sock.getOutputStream(), frame)
                }
                reachedIds.add(peer.deviceId)
                onLog("[推送->Wi-Fi] -> ${peer.name} (${peer.address})")
            } catch (_: Exception) {
            }
        }
        return reachedIds
    }

    private fun getLocalNetworks(): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val seen = mutableSetOf<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return out
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("dummy") || name.startsWith("tun")) {
                    continue
                }
                for (ia in iface.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (!seen.add(ip)) continue
                        val bcast = ia.broadcast?.hostAddress ?: (ip.substringBeforeLast(".") + ".255")
                        out.add(ip to bcast)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun udpDiscoveryLoop() {
        try {
            val sock = DatagramSocket(config.udpPort).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 2500
            }
            udpSocket = sock
            val recvBuf = ByteArray(1536)

            while (running.get()) {
                val nets = getLocalNetworks()
                val localIps = nets.map { it.first }.toSet()

                for ((localIp, bcastIp) in nets) {
                    val hello = JSONObject().apply {
                        put("magic", "CLIPBRIDGE_HELLO")
                        put("v", 2)
                        put("device_id", config.deviceId)
                        put("name", config.deviceName)
                        put("tcp_port", config.tcpPort)
                        put("sig", SyncProtocol.sign(config.secretKey, "${config.deviceId}|$localIp"))
                    }.toString().toByteArray(Charsets.UTF_8)

                    setOf(bcastIp, "255.255.255.255").forEach { target ->
                        runCatching {
                            val pkt = DatagramPacket(hello, hello.size, InetAddress.getByName(target), config.udpPort)
                            sock.send(pkt)
                        }
                    }
                }

                try {
                    val packet = DatagramPacket(recvBuf, recvBuf.size)
                    sock.receive(packet)
                    val remoteIp = packet.address.hostAddress ?: continue
                    if (remoteIp in localIps) continue

                    val json = JSONObject(String(packet.data, 0, packet.length, Charsets.UTF_8))
                    if (json.optString("magic") != "CLIPBRIDGE_HELLO") continue

                    val remoteId = json.optString("device_id", "")
                    if (remoteId.isEmpty() || remoteId == config.deviceId) continue

                    val sig = json.optString("sig", "")
                    val validV2 = SyncProtocol.constantTimeEquals(sig, SyncProtocol.sign(config.secretKey, "$remoteId|$remoteIp"))
                    val validV1 = SyncProtocol.constantTimeEquals(sig, SyncProtocol.sign(config.secretKey, remoteIp))
                    if (!validV2 && !validV1) continue

                    val remoteName = json.optString("name", remoteIp)
                    val tcpPort = json.optInt("tcp_port", config.tcpPort)
                    val peerKey = "wifi:$remoteId"
                    val isNew = !peers.containsKey(peerKey)

                    peers[peerKey] = PeerInfo(
                        peerKey = peerKey,
                        deviceId = remoteId,
                        name = remoteName,
                        channel = "Wi-Fi",
                        address = remoteIp,
                        tcpPort = tcpPort,
                        lastSeenMs = System.currentTimeMillis()
                    )
                    if (isNew) {
                        onLog("[Wi-Fi 发现] 设备上线: $remoteName ($remoteIp)")
                        onPeersChanged()
                    }
                } catch (_: Exception) {
                }

                getActivePeers()
            }
        } catch (e: Exception) {
            if (running.get()) onLog("[Wi-Fi UDP 异常] ${e.message}")
        }
    }

    private fun tcpServerLoop() {
        try {
            val srv = ServerSocket(config.tcpPort).apply { reuseAddress = true }
            serverSocket = srv
            while (running.get()) {
                val client = srv.accept()
                Thread {
                    client.use { sock ->
                        runCatching {
                            sock.soTimeout = 6000
                            val payload = SyncProtocol.readFrame(sock.getInputStream()) ?: return@use
                            val remoteIp = sock.inetAddress.hostAddress ?: "Wi-Fi"
                            val remoteId = payload.optString("device_id", "")
                            val remoteName = payload.optString("name", remoteIp)
                            if (remoteId.isNotEmpty() && remoteId != config.deviceId) {
                                val peerKey = "wifi:$remoteId"
                                val isNew = !peers.containsKey(peerKey)
                                peers[peerKey] = PeerInfo(
                                    peerKey = peerKey,
                                    deviceId = remoteId,
                                    name = remoteName,
                                    channel = "Wi-Fi",
                                    address = remoteIp,
                                    tcpPort = config.tcpPort,
                                    lastSeenMs = System.currentTimeMillis()
                                )
                                if (isNew) onPeersChanged()
                            }
                            onPayloadReceived(payload, "Wi-Fi ($remoteName)")
                        }
                    }
                }.start()
            }
        } catch (e: Exception) {
            if (running.get()) onLog("[Wi-Fi TCP 异常] ${e.message}")
        }
    }
}
