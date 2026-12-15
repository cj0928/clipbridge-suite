package com.clipbridge.app

import android.content.Context
import android.net.wifi.WifiManager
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
 * 局域网对等发现与多设备广播（支持 MulticastLock、点对点单播回包及跳过虚拟网卡）。
 */
class WifiTransport(
    private val context: Context,
    private val config: SyncConfig,
    private val onPayloadReceived: (JSONObject, String) -> Unit,
    private val onLog: (String) -> Unit,
    private val onPeersChanged: () -> Unit
) {
    private val running = AtomicBoolean(false)
    private val peers = ConcurrentHashMap<String, PeerInfo>()
    private var serverSocket: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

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
        runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wm?.createMulticastLock("ClipBridgeWifiLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        Thread(::udpReceiveLoop, "ClipBridge-UDP-Recv").start()
        Thread(::tcpServerLoop, "ClipBridge-TCP").start()
        onLog("[Wi-Fi] 已启动监听 UDP:${config.udpPort} / TCP:${config.tcpPort}")
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        runCatching { udpSocket?.close() }
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
        peers.clear()
        onPeersChanged()
    }

    fun broadcastFrame(frame: ByteArray): Set<String> {
        val reachedIds = mutableSetOf<String>()
        if (!config.enableWifi) return reachedIds

        for (peer in getActivePeers()) {
            try {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress(peer.address, peer.tcpPort), 2000)
                    SyncProtocol.writeFrame(sock.getOutputStream(), frame)
                }
                reachedIds.add(peer.deviceId)
                onLog("[推送->Wi-Fi] -> ${peer.name} (${peer.address})")
            } catch (e: Exception) {
                onLog("[Wi-Fi 推送失败] ${peer.name} (${peer.address}:${peer.tcpPort}): ${e.message}")
            }
        }
        return reachedIds
    }

    private fun buildHelloBytes(isReply: Boolean): ByteArray {
        return JSONObject().apply {
            put("magic", "CLIPBRIDGE_HELLO")
            put("v", 2)
            put("device_id", config.deviceId)
            put("name", config.deviceName)
            put("tcp_port", config.tcpPort)
            put("reply", isReply)
            put("sig", SyncProtocol.sign(config.secretKey, "HELLO|${config.deviceId}"))
        }.toString().toByteArray(Charsets.UTF_8)
    }

    private fun isSkippedInterfaceName(name: String): Boolean {
        val lower = name.lowercase()
        val prefixes = listOf("rmnet", "ccmni", "dummy", "tun", "tap", "ppp", "wg", "tailscale", "clash", "v4-", "clat")
        return prefixes.any { lower.startsWith(it) }
    }

    private fun getLocalNetworks(): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val seen = mutableSetOf<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return out
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                if (isSkippedInterfaceName(iface.name)) continue
                for (ia in iface.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val raw = addr.address
                        val b0 = raw[0].toInt() and 0xFF
                        val b1 = raw[1].toInt() and 0xFF
                        if (b0 == 198 && (b1 == 18 || b1 == 19)) continue // 跳过代理 Fake-IP 网段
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

    private fun udpBroadcastLoop(sock: DatagramSocket) {
        while (running.get() && !sock.isClosed) {
            try {
                val nets = getLocalNetworks()
                val hello = buildHelloBytes(isReply = false)
                for ((_, bcastIp) in nets) {
                    setOf(bcastIp, "255.255.255.255").forEach { target ->
                        runCatching {
                            val pkt = DatagramPacket(hello, hello.size, InetAddress.getByName(target), config.udpPort)
                            sock.send(pkt)
                        }
                    }
                }
                getActivePeers()
                Thread.sleep(3000)
            } catch (_: Exception) {
            }
        }
    }

    private fun udpReceiveLoop() {
        try {
            val sock = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 3000
                bind(InetSocketAddress(config.udpPort))
            }
            udpSocket = sock
            Thread({ udpBroadcastLoop(sock) }, "ClipBridge-UDP-Send").start()

            val recvBuf = ByteArray(1536)
            while (running.get()) {
                try {
                    val packet = DatagramPacket(recvBuf, recvBuf.size)
                    sock.receive(packet)
                    val remoteIp = packet.address.hostAddress ?: continue

                    val json = JSONObject(String(packet.data, 0, packet.length, Charsets.UTF_8))
                    if (json.optString("magic") != "CLIPBRIDGE_HELLO") continue

                    val remoteId = json.optString("device_id", "")
                    if (remoteId.isEmpty() || remoteId == config.deviceId) continue

                    val sig = json.optString("sig", "")
                    val valid =
                        SyncProtocol.constantTimeEquals(sig, SyncProtocol.sign(config.secretKey, "HELLO|$remoteId")) ||
                        SyncProtocol.constantTimeEquals(sig, SyncProtocol.sign(config.secretKey, "$remoteId|$remoteIp")) ||
                        SyncProtocol.constantTimeEquals(sig, SyncProtocol.sign(config.secretKey, remoteIp))
                    if (!valid) continue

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

                    if (!json.optBoolean("reply", false)) {
                        runCatching {
                            val reply = buildHelloBytes(isReply = true)
                            sock.send(DatagramPacket(reply, reply.size, packet.address, config.udpPort))
                        }
                    }
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            if (running.get()) onLog("[Wi-Fi UDP 异常] ${e.message}")
        }
    }

    private fun tcpServerLoop() {
        try {
            val srv = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(config.tcpPort))
            }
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
