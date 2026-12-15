package com.clipbridge.app

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * 透明 1 帧活动：供未 Root / 未激活 LSPosed 的手机通过通知栏按钮或控制中心磁贴一键读取并推送剪贴板。
 */
class ClipboardPushActivity : AppCompatActivity() {
    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !handled) {
            handled = true
            val text = ClipboardHelper.readText(this)
            if (!text.isNullOrEmpty()) {
                val intent = Intent(this, ClipSyncService::class.java).apply {
                    action = ClipSyncService.ACTION_PUSH_TEXT
                    putExtra(ClipSyncService.EXTRA_TEXT, text)
                }
                ContextCompat.startForegroundService(this, intent)
                Toast.makeText(this, "已推送 (${text.length} 字)", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show()
            }
            finish()
        }
    }
}
