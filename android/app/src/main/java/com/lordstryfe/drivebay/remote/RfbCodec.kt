package com.lordstryfe.drivebay.remote

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** RFB 3.8 helpers for Drivebay's raw localhost server. First-party, no third-party VNC library. */
object RfbCodec {
    const val VERSION = "RFB 003.008\n"

    fun pointerEvent(x: Int, y: Int, buttons: Int): ByteArray {
        val buf = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
        buf.put(5)
        buf.put(buttons.toByte())
        buf.putShort(x.toShort())
        buf.putShort(y.toShort())
        return buf.array()
    }

    fun keyEvent(keysym: Int, down: Boolean): ByteArray {
        val buf = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        buf.put(4)
        buf.put(if (down) 1 else 0)
        buf.putShort(0)
        buf.putInt(keysym)
        return buf.array()
    }

    fun updateRequest(width: Int, height: Int, incremental: Boolean): ByteArray {
        val buf = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
        buf.put(3)
        buf.put(if (incremental) 1 else 0)
        buf.putShort(0)
        buf.putShort(0)
        buf.putShort(width.toShort())
        buf.putShort(height.toShort())
        return buf.array()
    }

    fun setRawEncoding(): ByteArray {
        val buf = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        buf.put(2)
        buf.put(0)
        buf.putShort(1)
        buf.putInt(0)
        return buf.array()
    }

    fun keysymForChar(ch: Char): Int {
        return when (ch) {
            '\n' -> 0xff0d
            '\t' -> 0xff09
            '\b' -> 0xff08
            else -> ch.code
        }
    }

    fun bgraToArgb(pixels: ByteArray, width: Int, height: Int): IntArray {
        val out = IntArray(width * height)
        var i = 0
        var p = 0
        while (i < out.size && p + 3 < pixels.size) {
            val b = pixels[p].toInt() and 0xff
            val g = pixels[p + 1].toInt() and 0xff
            val r = pixels[p + 2].toInt() and 0xff
            out[i] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
            i += 1
            p += 4
        }
        return out
    }
}
