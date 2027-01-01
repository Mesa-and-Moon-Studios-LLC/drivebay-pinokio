package com.lordstryfe.drivebay.remote

import android.graphics.Bitmap
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

class RfbSession(
    private val socket: DrivebayWebSocket,
    private val onFrame: (Bitmap) -> Unit,
    private val onClosed: (String?) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private var width = 0
    private var height = 0
    private var pending = ByteArray(0)
    private var thread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({
            try {
                handshake()
                while (running.get()) {
                    socket.sendBinary(RfbCodec.updateRequest(width, height, incremental = false))
                    readUpdate()
                }
            } catch (err: Exception) {
                if (running.get()) onClosed(err.message)
            } finally {
                running.set(false)
                socket.close()
            }
        }, "drivebay-rfb").also { it.start() }
    }

    fun stop() {
        running.set(false)
        socket.close()
        thread?.interrupt()
    }

    fun pointer(x: Int, y: Int, buttons: Int) {
        if (!running.get()) return
        try {
            socket.sendBinary(RfbCodec.pointerEvent(x, y, buttons))
        } catch (_: Exception) {
        }
    }

    fun key(keysym: Int, down: Boolean) {
        if (!running.get()) return
        try {
            socket.sendBinary(RfbCodec.keyEvent(keysym, down))
        } catch (_: Exception) {
        }
    }

    private fun handshake() {
        val version = readExact(12)
        if (!String(version, Charsets.US_ASCII).startsWith("RFB 003.")) {
            throw IllegalStateException("The PC did not start a remote desktop session.")
        }
        socket.sendBinary(RfbCodec.VERSION.toByteArray(Charsets.US_ASCII))
        val count = readExact(1)[0].toInt() and 0xff
        if (count == 0) throw IllegalStateException("The PC refused remote desktop.")
        val types = readExact(count)
        if (types.none { (it.toInt() and 0xff) == 1 }) {
            throw IllegalStateException("The PC refused remote desktop.")
        }
        socket.sendBinary(byteArrayOf(1))
        val result = ByteBuffer.wrap(readExact(4)).order(ByteOrder.BIG_ENDIAN).int
        if (result != 0) throw IllegalStateException("The PC refused remote desktop.")
        socket.sendBinary(byteArrayOf(1))
        val init = readExact(24)
        val buf = ByteBuffer.wrap(init).order(ByteOrder.BIG_ENDIAN)
        width = buf.short.toInt() and 0xffff
        height = buf.short.toInt() and 0xffff
        val nameLen = ByteBuffer.wrap(init, 20, 4).order(ByteOrder.BIG_ENDIAN).int
        if (nameLen > 0) readExact(nameLen)
        if (width < 2 || height < 2) throw IllegalStateException("The PC sent an empty desktop.")
        socket.sendBinary(RfbCodec.setRawEncoding())
    }

    private fun readUpdate() {
        val type = readExact(1)[0].toInt() and 0xff
        if (type != 0) throw IllegalStateException("Unsupported remote desktop update.")
        readExact(1)
        val rects = ByteBuffer.wrap(readExact(2)).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xffff
        var bitmap: Bitmap? = null
        repeat(rects) {
            val head = ByteBuffer.wrap(readExact(12)).order(ByteOrder.BIG_ENDIAN)
            val x = head.short.toInt() and 0xffff
            val y = head.short.toInt() and 0xffff
            val w = head.short.toInt() and 0xffff
            val h = head.short.toInt() and 0xffff
            val encoding = head.int
            if (encoding != 0) throw IllegalStateException("Unsupported remote desktop encoding.")
            val pixels = readExact(w * h * 4)
            if (bitmap == null) bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val argb = RfbCodec.bgraToArgb(pixels, w, h)
            bitmap!!.setPixels(argb, 0, w, x, y, w, h)
        }
        bitmap?.let(onFrame)
    }

    private fun readExact(size: Int): ByteArray {
        while (pending.size < size) {
            val chunk = socket.readBinary() ?: throw IllegalStateException("Remote desktop disconnected.")
            pending += chunk
        }
        val out = pending.copyOfRange(0, size)
        pending = pending.copyOfRange(size, pending.size)
        return out
    }
}
