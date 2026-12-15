package com.clipbridge.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object ClipboardHelper {
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun readTextOnMain(context: Context): String? {
        return try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip
            if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(context)?.toString()?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun readText(context: Context): String? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return readTextOnMain(context)
        }
        var result: String? = null
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                result = readTextOnMain(context)
            } finally {
                latch.countDown()
            }
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
        return result
    }

    fun writeText(context: Context, text: String) {
        val task = Runnable {
            try {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("ClipBridge", text))
            } catch (_: Exception) {
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run()
        } else {
            mainHandler.post(task)
        }
    }
}
