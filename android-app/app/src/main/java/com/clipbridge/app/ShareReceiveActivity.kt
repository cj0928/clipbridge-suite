package com.clipbridge.app

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class ShareReceiveActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!sharedText.isNullOrEmpty()) {
                val svcIntent = Intent(this, ClipSyncService::class.java).apply {
                    action = ClipSyncService.ACTION_PUSH_TEXT
                    putExtra(ClipSyncService.EXTRA_TEXT, sharedText)
                }
                ContextCompat.startForegroundService(this, svcIntent)
                Toast.makeText(this, "已分享推送", Toast.LENGTH_SHORT).show()
            }
        }
        finish()
    }
}
