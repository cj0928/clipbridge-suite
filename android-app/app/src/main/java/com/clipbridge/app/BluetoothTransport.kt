package com.clipbridge.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 原生蓝牙 SPP (RFCOMM) 多设备直连层：
 * - 服务端持续监听标准 SPP UUID（支持 Win10 原生蓝牙直连与其他安卓手机连入）；
 * - 客户端自动连接用户勾选的多个已配对设备（电脑或手机），断线自动重连。
 */
class BluetoothTransport(
    private val context: Context,
    private val config: SyncConfig,
    private val onPayloadReceived: (JSONObject, String) -> Unit,
    private val onLog: (String) -> Unit,
    private val onPeersChanged: () -> Unit
) {
    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }

    private class BtSession(
        val mac: String,
        var deviceId: String,
        var deviceName: String,
        val socket: BluetoothSocket
    ) {
        val writeLock = Any()

        fun sendFrame(frame: ByteArray): Boolean {
            synchronized(writeLock) {
                return try {
                    if (!socket.isConnected) return false
                    SyncProtocol.writeFrame(socket.outputStream, frame)
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }

        fun close() {
            runCatching { socket.close() }
        }
    }

    private val running = AtomicBoolean(false)
    private val sessions = ConcurrentHashMap<String, BtSession>()
    @Volatile
    private var serverSocket: BluetoothServerSocket? = null

    fun hasBluetoothPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    fun getConnectedPeers(): List<PeerInfo> {
        return sessions.values.map { s ->
            PeerInfo(
                peerKey = "bt:${s.mac}",
                deviceId = s.deviceId,
                name = s.deviceName,
                channel = "蓝牙 SPP",
                address = s.mac,
                tcpPort = 0,
                lastSeenMs = System.currentTimeMillis()
            )
        }.sortedBy { it.name }
    }

    private fun getAdapter(): BluetoothAdapter? {
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return mgr?.adapter
    }

    fun start() {
        if (!config.enableBluetooth || !running.compareAndSet(false, true)) return
        if (!hasBluetoothPermission()) {
            onLog("[蓝牙] 尚未授予蓝牙权限，暂跳过蓝牙通道。")
            return
        }
        Thread(::serverAcceptLoop, "ClipBridge-BT-Server").start()
        Thread(::clientReconnectLoop, "ClipBridge-BT-Client").start()
        onLog("[蓝牙] 原生 SPP 多设备服务已启动")
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        for ((k, s) in sessions) {
            sessions.remove(k)?.close()
        }
        onPeersChanged()
    }

    fun broadcastFrame(frame: ByteArray, skipDeviceIds: Set<String>) {
        if (!config.enableBluetooth || sessions.isEmpty()) return
        for ((mac, session) in sessions) {
            if (session.deviceId in skipDeviceIds) continue
            if (session.sendFrame(frame)) {
                onLog("[推送->蓝牙] -> ${session.deviceName} ($mac)")
            } else {
                sessions.remove(mac)?.close()
                onPeersChanged()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun serverAcceptLoop() {
        while (running.get()) {
            try {
                val adapter = getAdapter()
                if (adapter == null || !adapter.isEnabled || !hasBluetoothPermission()) {
                    Thread.sleep(4000)
                    continue
                }
                val srv = adapter.listenUsingRfcommWithServiceRecord("ClipBridge", SPP_UUID)
                serverSocket = srv
                while (running.get()) {
                    val incoming = srv.accept()
                    val mac = incoming.remoteDevice?.address ?: "UNKNOWN"
                    val name = incoming.remoteDevice?.name ?: mac
                    Thread({ handleSession(mac, name, incoming) }, "ClipBridge-BT-In-$mac").start()
                }
            } catch (_: Exception) {
                Thread.sleep(4000)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun clientReconnectLoop() {
        while (running.get()) {
            try {
                val adapter = getAdapter()
                val targets = config.bluetoothPeerMacs
                if (targets.isEmpty() || adapter == null || !adapter.isEnabled || !hasBluetoothPermission()) {
                    Thread.sleep(5000)
                    continue
                }

                for (mac in targets) {
                    if (!running.get()) break
                    if (sessions.containsKey(mac)) continue
                    try {
                        val dev = adapter.getRemoteDevice(mac)
                        val sock = dev.createRfcommSocketToServiceRecord(SPP_UUID)
                        sock.connect()
                        val name = dev.name ?: mac
                        Thread({ handleSession(mac, name, sock) }, "ClipBridge-BT-Out-$mac").start()
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            }
            Thread.sleep(6000)
        }
    }

    private fun handleSession(mac: String, initialName: String, sock: BluetoothSocket) {
        val session = BtSession(mac, "bt_$mac", initialName, sock)
        sessions.put(mac, session)?.close()
        onLog("[蓝牙已连接] $initialName ($mac)")
        onPeersChanged()

        // 握手发送本机设备 ID 与名称
        session.sendFrame(SyncProtocol.buildHelloFrame(config))

        try {
            val input = sock.inputStream
            while (running.get() && sock.isConnected) {
                val payload = SyncProtocol.readFrame(input) ?: break
                val remoteId = payload.optString("device_id", "")
                val remoteName = payload.optString("name", "")
                var metaChanged = false
                if (remoteId.isNotEmpty() && session.deviceId != remoteId) {
                    session.deviceId = remoteId
                    metaChanged = true
                }
                if (remoteName.isNotEmpty() && session.deviceName != remoteName) {
                    session.deviceName = remoteName
                    metaChanged = true
                }
                if (metaChanged) onPeersChanged()
                onPayloadReceived(payload, "蓝牙 (${session.deviceName})")
            }
        } catch (_: Exception) {
        } finally {
            if (sessions.remove(mac, session)) {
                session.close()
                onLog("[蓝牙已断开] ${session.deviceName} ($mac)")
                onPeersChanged()
            } else {
                session.close()
            }
        }
    }
}
