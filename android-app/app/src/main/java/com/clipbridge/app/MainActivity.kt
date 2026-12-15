package com.clipbridge.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var config: SyncConfig
    private lateinit var tvModuleBadge: TextView
    private lateinit var tvStatus: TextView
    private lateinit var etDeviceName: EditText
    private lateinit var etSecretKey: EditText
    private lateinit var swWifi: Switch
    private lateinit var swBluetooth: Switch
    private lateinit var swAutoBoot: Switch
    private lateinit var tvSelectedBt: TextView
    private lateinit var tvPeers: TextView
    private lateinit var tvLogs: TextView

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshUi()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updateSelectedBtSummary()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        config = SyncConfig(this)
        tvModuleBadge = findViewById(R.id.tvModuleBadge)
        tvStatus = findViewById(R.id.tvStatus)
        etDeviceName = findViewById(R.id.etDeviceName)
        etSecretKey = findViewById(R.id.etSecretKey)
        swWifi = findViewById(R.id.swWifi)
        swBluetooth = findViewById(R.id.swBluetooth)
        swAutoBoot = findViewById(R.id.swAutoBoot)
        tvSelectedBt = findViewById(R.id.tvSelectedBt)
        tvPeers = findViewById(R.id.tvPeers)
        tvLogs = findViewById(R.id.tvLogs)

        etDeviceName.setText(config.deviceName)
        etSecretKey.setText(config.secretKey)
        swWifi.isChecked = config.enableWifi
        swBluetooth.isChecked = config.enableBluetooth
        swAutoBoot.isChecked = config.autoBoot

        updateModuleBadge()
        updateSelectedBtSummary()

        findViewById<Button>(R.id.btnSelectBtPeers).setOnClickListener {
            requestNeededPermissions()
            showBluetoothDevicePicker()
        }

        findViewById<Button>(R.id.btnStartService).setOnClickListener {
            saveSettings()
            requestNeededPermissions()
            val action = if (ClipSyncService.isRunning) ClipSyncService.ACTION_RELOAD else null
            val intent = Intent(this, ClipSyncService::class.java).apply {
                if (action != null) this.action = action
            }
            ContextCompat.startForegroundService(this, intent)
            Toast.makeText(this, "已应用配置并启动服务", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnStopService).setOnClickListener {
            stopService(Intent(this, ClipSyncService::class.java))
            refreshUi()
        }

        findViewById<Button>(R.id.btnPushNow).setOnClickListener {
            saveSettings()
            val text = ClipboardHelper.readText(this)
            if (text.isNullOrEmpty()) {
                Toast.makeText(this, "当前剪贴板为空", Toast.LENGTH_SHORT).show()
            } else {
                val intent = Intent(this, ClipSyncService::class.java).apply {
                    action = ClipSyncService.ACTION_PUSH_TEXT
                    putExtra(ClipSyncService.EXTRA_TEXT, text)
                }
                ContextCompat.startForegroundService(this, intent)
                Toast.makeText(this, "正在推送 (${text.length} 字)", Toast.LENGTH_SHORT).show()
            }
        }

        requestNeededPermissions()
        refreshUi()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(ClipSyncService.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(stateReceiver, filter)
        }
        refreshUi()
    }

    override fun onStop() {
        super.onStop()
        runCatching { unregisterReceiver(stateReceiver) }
    }

    private fun updateModuleBadge() {
        if (ModuleStatus.isLSPosedActive()) {
            tvModuleBadge.text = "LSPosed 模块已激活：后台剪贴板事件监听已放行（零轮询无感同步）"
            tvModuleBadge.setBackgroundColor(Color.parseColor("#E6F4EA"))
            tvModuleBadge.setTextColor(Color.parseColor("#137333"))
        } else {
            tvModuleBadge.text = "通用兼容模式（未检测到 LSPosed 激活）\n• 电脑/其他手机 -> 本机：全自动写入\n• 本机 -> 其他设备：请用通知栏按钮、控制中心磁贴或分享菜单；已装 LSPosed 请勾选“系统框架”与“ClipBridge”后重启"
            tvModuleBadge.setBackgroundColor(Color.parseColor("#FEF7E0"))
            tvModuleBadge.setTextColor(Color.parseColor("#B06000"))
        }
    }

    private fun saveSettings() {
        config.deviceName = etDeviceName.text.toString().trim()
        config.secretKey = etSecretKey.text.toString().trim()
        config.enableWifi = swWifi.isChecked
        config.enableBluetooth = swBluetooth.isChecked
        config.autoBoot = swAutoBoot.isChecked
    }

    private fun refreshUi() {
        tvStatus.text = "服务状态：${ClipSyncService.latestSummary}"
        val peers = ClipSyncService.livePeers
        tvPeers.text = if (peers.isEmpty()) {
            "暂无在线设备（请确保同 Wi-Fi 或蓝牙已配对且密钥一致）"
        } else {
            peers.joinToString("\n") { "• ${it.name}  [${it.channel}]  (${it.address})" }
        }
        val logs = ClipSyncService.recentLogs
        tvLogs.text = if (logs.isEmpty()) "等待事件..." else logs.takeLast(12).joinToString("\n")
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.BLUETOOTH_SCAN)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (perms.isNotEmpty()) {
            permissionLauncher.launch(perms.toTypedArray())
        }
    }

    @SuppressLint("MissingPermission")
    private fun showBluetoothDevicePicker() {
        val hasPerm = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            Toast.makeText(this, "请先授予蓝牙连接权限", Toast.LENGTH_SHORT).show()
            return
        }

        val mgr = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val bonded = mgr?.adapter?.bondedDevices?.sortedBy { it.name ?: it.address }.orEmpty()
        if (bonded.isEmpty()) {
            Toast.makeText(this, "未找到已配对蓝牙设备，请先在系统蓝牙中与电脑或其他手机配对", Toast.LENGTH_LONG).show()
            return
        }

        val labels = bonded.map { "${it.name ?: "未知设备"} (${it.address})" }.toTypedArray()
        val macs = bonded.map { it.address }
        val current = config.bluetoothPeerMacs
        val checked = BooleanArray(macs.size) { i -> macs[i] in current }

        AlertDialog.Builder(this)
            .setTitle("选择自动蓝牙直连的设备")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("确定") { _, _ ->
                val selected = macs.filterIndexed { i, _ -> checked[i] }.toSet()
                config.bluetoothPeerMacs = selected
                updateSelectedBtSummary()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun updateSelectedBtSummary() {
        val selected = config.bluetoothPeerMacs
        if (selected.isEmpty()) {
            tvSelectedBt.text = "已选主动连接蓝牙：无（仍会自动接受其他设备蓝牙连入）"
            return
        }
        tvSelectedBt.text = "已选主动连接蓝牙：${selected.joinToString(", ")}"
    }
}
