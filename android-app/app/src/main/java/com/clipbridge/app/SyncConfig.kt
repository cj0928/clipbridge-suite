package com.clipbridge.app

import android.content.Context
import android.os.Build
import java.util.UUID

class SyncConfig(context: Context) {
    private val prefs = context.getSharedPreferences("clipbridge_v2_prefs", Context.MODE_PRIVATE)

    val deviceId: String
        get() {
            var id = prefs.getString("device_id", null)
            if (id.isNullOrBlank()) {
                id = UUID.randomUUID().toString().replace("-", "")
                prefs.edit().putString("device_id", id).apply()
            }
            return id
        }

    var deviceName: String
        get() = prefs.getString("device_name", Build.MODEL) ?: Build.MODEL
        set(value) = prefs.edit().putString("device_name", value.ifBlank { Build.MODEL }).apply()

    var secretKey: String
        get() = prefs.getString("secret_key", "MyClipBridgeSecret2026") ?: "MyClipBridgeSecret2026"
        set(value) = prefs.edit().putString("secret_key", value.ifBlank { "MyClipBridgeSecret2026" }).apply()

    var udpPort: Int
        get() = prefs.getInt("udp_port", 52888)
        set(value) = prefs.edit().putInt("udp_port", value).apply()

    var tcpPort: Int
        get() = prefs.getInt("tcp_port", 52889)
        set(value) = prefs.edit().putInt("tcp_port", value).apply()

    var enableWifi: Boolean
        get() = prefs.getBoolean("enable_wifi", true)
        set(value) = prefs.edit().putBoolean("enable_wifi", value).apply()

    var enableBluetooth: Boolean
        get() = prefs.getBoolean("enable_bluetooth", true)
        set(value) = prefs.edit().putBoolean("enable_bluetooth", value).apply()

    var autoBoot: Boolean
        get() = prefs.getBoolean("auto_boot", true)
        set(value) = prefs.edit().putBoolean("auto_boot", value).apply()

    var bluetoothPeerMacs: Set<String>
        get() = prefs.getStringSet("bt_peer_macs", emptySet())?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet("bt_peer_macs", value.toSet()).apply()
}
