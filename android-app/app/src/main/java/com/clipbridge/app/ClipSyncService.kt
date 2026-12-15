package com.clipbridge.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class ClipSyncService : Service() {

    companion object {
        const val CHANNEL_ID = "clipbridge_sync_channel_v2"
        const val NOTIFY_ID = 2001
        const val ACTION_PUSH_TEXT = "com.clipbridge.app.ACTION_PUSH_TEXT"
        const val ACTION_RELOAD = "com.clipbridge.app.ACTION_RELOAD"
        const val EXTRA_TEXT = "extra_text"
        const val ACTION_STATE_CHANGED = "com.clipbridge.app.STATE_CHANGED"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var latestSummary: String = "服务未启动"
            private set

        val livePeers = CopyOnWriteArrayList<PeerInfo>()
        val recentLogs = CopyOnWriteArrayList<String>()

        fun appendLogStatic(msg: String) {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            recentLogs.add("[$ts] $msg")
            while (recentLogs.size > 40) {
                recentLogs.removeAt(0)
            }
        }
    }

    private lateinit var config: SyncConfig
    private lateinit var clipboardManager: ClipboardManager
    private var wifiTransport: WifiTransport? = null
    private var bluetoothTransport: BluetoothTransport? = null

    private val running = AtomicBoolean(false)
    private val clipLock = Any()
    @Volatile
    private var lastHash: String = ""

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        val text = ClipboardHelper.readText(this)
        if (!text.isNullOrEmpty()) {
            dispatchLocalClipboard(text, force = false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        config = SyncConfig(this)
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PUSH_TEXT -> {
                val manualText = intent.getStringExtra(EXTRA_TEXT)
                if (!manualText.isNullOrEmpty()) {
                    if (!running.get()) startEngine()
                    dispatchLocalClipboard(manualText, force = true)
                }
                return START_STICKY
            }
            ACTION_RELOAD -> {
                stopTransports()
                startTransports()
                refreshState()
                return START_STICKY
            }
        }

        if (running.compareAndSet(false, true)) {
            startEngine()
        } else {
            refreshState()
        }
        return START_STICKY
    }

    private fun startEngine() {
        isRunning = true
        running.set(true)

        val btPermOk = BluetoothTransport(this, config, { _, _ -> }, {}, {}).hasBluetoothPermission()
        val notification = buildNotification("正在启动 Wi-Fi 与蓝牙双模同步...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            var fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            if (btPermOk) {
                fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            startForeground(NOTIFY_ID, notification, fgsType)
        } else {
            startForeground(NOTIFY_ID, notification)
        }

        ClipboardHelper.readText(this)?.let {
            synchronized(clipLock) { lastHash = SyncProtocol.sha256(it) }
        }
        clipboardManager.addPrimaryClipChangedListener(clipListener)

        startTransports()
        val mode = if (ModuleStatus.isLSPosedActive()) "LSPosed 后台全自动" else "通用兼容模式"
        log("ClipBridge 服务已启动 ($mode)")
        refreshState()
    }

    private fun startTransports() {
        wifiTransport = WifiTransport(
            context = this,
            config = config,
            onPayloadReceived = ::handleIncomingPayload,
            onLog = ::log,
            onPeersChanged = ::refreshState
        ).also { it.start() }

        bluetoothTransport = BluetoothTransport(
            context = this,
            config = config,
            onPayloadReceived = ::handleIncomingPayload,
            onLog = ::log,
            onPeersChanged = ::refreshState
        ).also { it.start() }
    }

    private fun stopTransports() {
        wifiTransport?.stop()
        bluetoothTransport?.stop()
        wifiTransport = null
        bluetoothTransport = null
    }

    override fun onDestroy() {
        running.set(false)
        isRunning = false
        runCatching { clipboardManager.removePrimaryClipChangedListener(clipListener) }
        stopTransports()
        livePeers.clear()
        latestSummary = "服务已停止"
        log("ClipBridge 服务已停止")
        broadcastStateChanged()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun dispatchLocalClipboard(text: String, force: Boolean) {
        val h = SyncProtocol.sha256(text)
        synchronized(clipLock) {
            if (!force && h == lastHash) return
            lastHash = h
        }
        Thread {
            val frame = SyncProtocol.buildClipFrame(config, text)
            val reachedViaWifi = wifiTransport?.broadcastFrame(frame) ?: emptySet()
            bluetoothTransport?.broadcastFrame(frame, reachedViaWifi)
            if (reachedViaWifi.isEmpty() && (bluetoothTransport?.getConnectedPeers()?.isEmpty() != false)) {
                log("[推送跳过] 当前无在线 Wi-Fi 或蓝牙设备")
            }
        }.start()
    }

    private fun handleIncomingPayload(payload: JSONObject, source: String) {
        val type = payload.optString("type", "clip")
        if (type == "hello") {
            log("[$source] 握手成功: ${payload.optString("name", "对端设备")}")
            return
        }
        if (type != "clip") return

        val originId = payload.optString("device_id", "")
        if (originId.isNotEmpty() && originId == config.deviceId) return

        val text = payload.optString("text", "")
        val sig = payload.optString("sig", "")
        if (text.isEmpty()) return
        if (!SyncProtocol.constantTimeEquals(sig, SyncProtocol.sign(config.secretKey, text))) {
            log("[$source] 签名校验失败，请检查两端密钥是否一致")
            return
        }

        val h = SyncProtocol.sha256(text)
        synchronized(clipLock) {
            if (h == lastHash) return
            lastHash = h
        }
        ClipboardHelper.writeText(this, text)
        val preview = text.replace("\n", " ").take(32)
        log("[收到<-$source] (${text.length} 字) $preview")
        updateNotification("已从 $source 同步 (${text.length} 字)")
    }

    private fun log(msg: String) {
        appendLogStatic(msg)
        broadcastStateChanged()
    }

    private fun refreshState() {
        val merged = mutableListOf<PeerInfo>()
        wifiTransport?.getActivePeers()?.let { merged.addAll(it) }
        bluetoothTransport?.getConnectedPeers()?.let { merged.addAll(it) }
        livePeers.clear()
        livePeers.addAll(merged)

        val modeTag = if (ModuleStatus.isLSPosedActive()) "LSPosed全自动" else "通用兼容"
        val summary = "[$modeTag] 在线设备: ${merged.size} 台"
        latestSummary = summary
        if (isRunning) {
            updateNotification(summary)
        }
        broadcastStateChanged()
    }

    private fun broadcastStateChanged() {
        sendBroadcast(Intent(ACTION_STATE_CHANGED).apply { setPackage(packageName) })
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "ClipBridge 双模剪贴板同步",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(content: String): Notification {
        val openMainIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val pushIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, ClipboardPushActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_clip_sync)
            .setContentTitle("ClipBridge 跨设备剪贴板")
            .setContentText(content)
            .setContentIntent(openMainIntent)
            .addAction(R.drawable.ic_clip_sync, "推送剪贴板", pushIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(content: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFY_ID, buildNotification(content))
    }
}
