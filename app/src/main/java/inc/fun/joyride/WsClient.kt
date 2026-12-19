package inc.`fun`.joyride

import android.util.Base64
import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

/**
 * Chhota WebSocket client (RFC 6455) — koi nayi dependency nahi, taaki
 * release/R8 me koi jhanjhat na ho. Client frames masked, server frames
 * unmasked, fragmentation + ping/pong + close handle hota hai.
 * Saare callback background thread par aate hain.
 */
class WsClient(
    private val url: String,
    private val onOpen: () -> Unit,
    private val onMessage: (String) -> Unit,
    private val onClosed: (String) -> Unit,
) {
    @Volatile private var socket: Socket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var closed = false
    private val sendLock = Any()
    private val random = SecureRandom()

    fun connect() {
        thread(name = "joyride-ws") {
            try {
                val uri = URI(url)
                val host = uri.host
                val port = if (uri.port > 0) uri.port else 443
                val path = (uri.rawPath ?: "/") +
                    (uri.rawQuery?.let { "?$it" } ?: "")
                val s = SSLSocketFactory.getDefault().createSocket(host, port)
                s.soTimeout = 0
                socket = s
                val input = BufferedInputStream(s.getInputStream())
                val output = s.getOutputStream()
                out = output
                val key = Base64.encodeToString(ByteArray(16).also { random.nextBytes(it) },
                    Base64.NO_WRAP)
                val handshake = "GET $path HTTP/1.1\r\n" +
                    "Host: $host\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n"
                output.write(handshake.toByteArray(Charsets.US_ASCII)); output.flush()
                val status = readHttpHeaders(input)
                if (!status.contains("101")) {
                    fail("Live connect fail: ${status.take(120)}")
                    return@thread
                }
                onOpen()
                readLoop(input)
                if (!closed) fail("Live connection closed")
            } catch (e: Exception) {
                if (!closed) fail("Live connection error: ${e.message?.take(140)}")
            }
        }
    }

    private fun readHttpHeaders(input: InputStream): String {
        val buf = ByteArrayOutputStream()
        var matched = 0
        val end = byteArrayOf(13, 10, 13, 10)
        while (buf.size() < 16384) {
            val b = input.read()
            if (b < 0) break
            buf.write(b)
            matched = if (b.toByte() == end[matched]) matched + 1 else 0
            if (matched == 4) break
        }
        return buf.toString("US-ASCII").lineSequence().firstOrNull().orEmpty()
    }

    private fun readLoop(input: InputStream) {
        val fragments = ByteArrayOutputStream()
        while (!closed) {
            val b0 = input.read(); if (b0 < 0) return
            val b1 = input.read(); if (b1 < 0) return
            val fin = b0 and 0x80 != 0
            val opcode = b0 and 0x0F
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) len = (readByte(input) shl 8 or readByte(input)).toLong()
            else if (len == 127L) {
                len = 0
                repeat(8) { len = len shl 8 or readByte(input).toLong() }
            }
            if (b1 and 0x80 != 0) repeat(4) { readByte(input) } // server mask (hona nahi chahiye)
            if (len > 32L * 1024 * 1024) return
            val payload = ByteArray(len.toInt())
            var read = 0
            while (read < payload.size) {
                val n = input.read(payload, read, payload.size - read)
                if (n < 0) return
                read += n
            }
            when (opcode) {
                0, 1, 2 -> {
                    fragments.write(payload)
                    if (fin) {
                        val msg = fragments.toString("UTF-8")
                        fragments.reset()
                        if (msg.isNotBlank()) onMessage(msg)
                    }
                }
                8 -> { // close
                    val reason = if (payload.size > 2)
                        String(payload, 2, payload.size - 2, Charsets.UTF_8) else ""
                    val code = if (payload.size >= 2)
                        (payload[0].toInt() and 0xFF shl 8) or (payload[1].toInt() and 0xFF) else 0
                    if (!closed) fail("Live closed ($code) $reason".trim().take(180))
                    return
                }
                9 -> sendFrame(0xA, payload) // ping -> pong
                else -> Unit
            }
        }
    }

    private fun readByte(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw java.io.EOFException("socket closed")
        return b
    }

    fun send(text: String): Boolean = sendFrame(1, text.toByteArray(Charsets.UTF_8))

    private fun sendFrame(opcode: Int, payload: ByteArray): Boolean {
        val output = out ?: return false
        if (closed) return false
        return try {
            synchronized(sendLock) {
                val mask = ByteArray(4).also { random.nextBytes(it) }
                val header = ByteArrayOutputStream()
                header.write(0x80 or opcode)
                when {
                    payload.size < 126 -> header.write(0x80 or payload.size)
                    payload.size <= 0xFFFF -> {
                        header.write(0x80 or 126)
                        header.write(payload.size shr 8); header.write(payload.size)
                    }
                    else -> {
                        header.write(0x80 or 127)
                        for (i in 7 downTo 0) header.write((payload.size.toLong() shr (8 * i)).toInt())
                    }
                }
                header.write(mask)
                output.write(header.toByteArray())
                val masked = ByteArray(payload.size) { i ->
                    (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
                output.write(masked); output.flush()
            }
            true
        } catch (e: Exception) {
            Log.w("Joyride", "ws send failed", e); false
        }
    }

    private fun fail(reason: String) {
        if (closed) return
        closed = true
        runCatching { socket?.close() }
        onClosed(reason)
    }

    fun close() {
        if (closed) return
        runCatching { sendFrame(8, ByteArray(0)) }
        closed = true
        runCatching { socket?.close() }
    }
}
