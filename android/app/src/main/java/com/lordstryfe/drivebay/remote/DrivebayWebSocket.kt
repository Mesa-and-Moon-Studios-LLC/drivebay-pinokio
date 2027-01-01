package com.lordstryfe.drivebay.remote

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.SSLSocketFactory

/**
 * Minimal WebSocket client for the Drivebay RFB tunnel.
 * Client frames are masked. No extra library.
 */
class DrivebayWebSocket(
    private val url: String,
    private val cookie: String,
    private val userAgent: String,
    private val origin: String,
) {
    private val random = SecureRandom()
    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    fun connect() {
        val uri = URI(url)
        val secure = uri.scheme.equals("wss", ignoreCase = true)
        val port = if (uri.port != -1) uri.port else if (secure) 443 else 80
        val raw = if (secure) {
            (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket()
        } else {
            Socket()
        }
        raw.connect(InetSocketAddress(uri.host, port), 8000)
        raw.soTimeout = 0
        socket = raw
        input = raw.getInputStream()
        output = raw.getOutputStream()

        val keyBytes = ByteArray(16)
        random.nextBytes(keyBytes)
        val key = Base64.getEncoder().encodeToString(keyBytes)
        val path = (uri.rawPath ?: "/") + if (uri.rawQuery.isNullOrBlank()) "" else "?${uri.rawQuery}"
        val request = buildString {
            append("GET $path HTTP/1.1\r\n")
            append("Host: ${uri.host}${if (uri.port != -1) ":${uri.port}" else ""}\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: $key\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            append("Origin: $origin\r\n")
            append("User-Agent: $userAgent\r\n")
            if (cookie.isNotBlank()) append("Cookie: $cookie\r\n")
            append("\r\n")
        }
        output!!.write(request.toByteArray(Charsets.US_ASCII))
        output!!.flush()

        val header = readHttpHeader(input!!)
        if (!header.startsWith("HTTP/1.1 101")) {
            val body = header.substringAfter("\r\n\r\n", header)
            throw IllegalStateException(body.ifBlank { "Remote desktop tunnel was refused." }.trim())
        }
        val accept = header.lineSequence()
            .firstOrNull { it.startsWith("Sec-WebSocket-Accept:", ignoreCase = true) }
            ?.substringAfter(":")
            ?.trim()
        val expected = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
        )
        if (accept != expected) throw IllegalStateException("Remote desktop tunnel handshake failed.")
    }

    fun sendBinary(payload: ByteArray) {
        val out = output ?: throw IllegalStateException("Tunnel is closed.")
        val mask = ByteArray(4)
        random.nextBytes(mask)
        val header = ByteArrayOutputStream()
        header.write(0x82)
        when {
            payload.size < 126 -> header.write(0x80 or payload.size)
            payload.size < 65536 -> {
                header.write(0x80 or 126)
                header.write((payload.size shr 8) and 0xff)
                header.write(payload.size and 0xff)
            }
            else -> {
                header.write(0x80 or 127)
                repeat(4) { header.write(0) }
                header.write((payload.size shr 24) and 0xff)
                header.write((payload.size shr 16) and 0xff)
                header.write((payload.size shr 8) and 0xff)
                header.write(payload.size and 0xff)
            }
        }
        header.write(mask)
        val masked = ByteArray(payload.size) { i -> (payload[i].toInt() xor mask[i % 4].toInt()).toByte() }
        synchronized(out) {
            out.write(header.toByteArray())
            out.write(masked)
            out.flush()
        }
    }

    fun readBinary(): ByteArray? {
        val input = input ?: return null
        val assembled = ByteArrayOutputStream()
        while (true) {
            val b0 = input.read()
            if (b0 < 0) return if (assembled.size() == 0) null else assembled.toByteArray()
            val b1 = input.read()
            if (b1 < 0) return null
            val opcode = b0 and 0x0f
            val masked = (b1 and 0x80) != 0
            var len = b1 and 0x7f
            if (len == 126) {
                len = (readByte(input) shl 8) or readByte(input)
            } else if (len == 127) {
                repeat(4) { readByte(input) }
                len = (readByte(input) shl 24) or (readByte(input) shl 16) or (readByte(input) shl 8) or readByte(input)
            }
            val mask = if (masked) ByteArray(4) { readByte(input).toByte() } else null
            val payload = ByteArray(len) { i ->
                val value = readByte(input)
                if (mask != null) (value xor (mask[i % 4].toInt() and 0xff)).toByte() else value.toByte()
            }
            when (opcode) {
                0x8 -> return null
                0x9 -> sendPong(payload)
                0xA -> Unit
                0x1, 0x2, 0x0 -> {
                    assembled.write(payload)
                    if ((b0 and 0x80) != 0) return assembled.toByteArray()
                }
            }
        }
    }

    fun close() {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        input = null
        output = null
    }

    private fun sendPong(payload: ByteArray) {
        val out = output ?: return
        val mask = ByteArray(4)
        random.nextBytes(mask)
        val header = ByteArrayOutputStream()
        header.write(0x8A)
        header.write(0x80 or payload.size)
        header.write(mask)
        val masked = ByteArray(payload.size) { i -> (payload[i].toInt() xor mask[i % 4].toInt()).toByte() }
        synchronized(out) {
            out.write(header.toByteArray())
            out.write(masked)
            out.flush()
        }
    }

    private fun readByte(input: InputStream): Int {
        val value = input.read()
        if (value < 0) throw IllegalStateException("Remote desktop tunnel closed.")
        return value
    }

    private fun readHttpHeader(input: InputStream): String {
        val buf = ByteArrayOutputStream()
        var match = 0
        val end = byteArrayOf(13, 10, 13, 10)
        while (true) {
            val value = input.read()
            if (value < 0) break
            buf.write(value)
            match = if (value.toByte() == end[match]) match + 1 else if (value == 13) 1 else 0
            if (match == 4) break
            if (buf.size() > 8192) break
        }
        return buf.toString(Charsets.US_ASCII.name())
    }
}
