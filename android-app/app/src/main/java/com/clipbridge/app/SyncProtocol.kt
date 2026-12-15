package com.clipbridge.app

import org.json.JSONObject
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class PeerInfo(
    val peerKey: String,
    val deviceId: String,
    val name: String,
    val channel: String,
    val address: String,
    val tcpPort: Int,
    val lastSeenMs: Long
)

object SyncProtocol {
    const val MAX_FRAME_SIZE = 10 * 1024 * 1024

    fun sign(secretKey: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secretKey.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val digest = mac.doFinal(data.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        return MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }

    fun buildClipFrame(config: SyncConfig, text: String): ByteArray {
        val obj = JSONObject().apply {
            put("v", 2)
            put("type", "clip")
            put("device_id", config.deviceId)
            put("name", config.deviceName)
            put("text", text)
            put("ts", System.currentTimeMillis())
            put("sig", sign(config.secretKey, text))
        }
        return encodeFrame(obj)
    }

    fun buildHelloFrame(config: SyncConfig): ByteArray {
        val obj = JSONObject().apply {
            put("v", 2)
            put("type", "hello")
            put("device_id", config.deviceId)
            put("name", config.deviceName)
            put("sig", sign(config.secretKey, "CLIPBRIDGE_HELLO|${config.deviceId}"))
        }
        return encodeFrame(obj)
    }

    fun encodeFrame(obj: JSONObject): ByteArray {
        val body = obj.toString().toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(4 + body.size).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(body.size)
        buf.put(body)
        return buf.array()
    }

    fun writeFrame(out: OutputStream, frame: ByteArray) {
        out.write(frame)
        out.flush()
    }

    fun readFrame(input: InputStream): JSONObject? {
        val dis = DataInputStream(input)
        val length = dis.readInt()
        if (length <= 0 || length > MAX_FRAME_SIZE) return null
        val body = ByteArray(length)
        dis.readFully(body)
        return JSONObject(String(body, Charsets.UTF_8))
    }
}
