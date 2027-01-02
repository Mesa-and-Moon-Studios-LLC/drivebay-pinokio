package com.lordstryfe.drivebay.remote

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class ViewPoint(val x: Float, val y: Float)

data class FramePoint(val x: Int, val y: Int)

/**
 * Maps a touch on the zoomed desktop view to a framebuffer pixel.
 * scale 1 fits the desktop in the view. pan is in view pixels.
 */
object TouchMapper {
    fun fitScale(viewW: Float, viewH: Float, fbW: Int, fbH: Int): Float {
        if (viewW <= 0f || viewH <= 0f || fbW <= 0 || fbH <= 0) return 1f
        return min(viewW / fbW, viewH / fbH)
    }

    fun toFramebuffer(
        viewX: Float,
        viewY: Float,
        viewW: Float,
        viewH: Float,
        fbW: Int,
        fbH: Int,
        zoom: Float,
        panX: Float,
        panY: Float,
    ): FramePoint? {
        if (fbW <= 0 || fbH <= 0) return null
        val scale = fitScale(viewW, viewH, fbW, fbH) * zoom.coerceAtLeast(1f)
        if (scale <= 0f) return null
        val drawW = fbW * scale
        val drawH = fbH * scale
        val left = (viewW - drawW) / 2f + panX
        val top = (viewH - drawH) / 2f + panY
        val x = ((viewX - left) / scale).roundToInt()
        val y = ((viewY - top) / scale).roundToInt()
        if (x < 0 || y < 0 || x >= fbW || y >= fbH) return null
        return FramePoint(x, y)
    }

    fun clampPan(
        panX: Float,
        panY: Float,
        viewW: Float,
        viewH: Float,
        fbW: Int,
        fbH: Int,
        zoom: Float,
    ): ViewPoint {
        val scale = fitScale(viewW, viewH, fbW, fbH) * zoom.coerceAtLeast(1f)
        val drawW = fbW * scale
        val drawH = fbH * scale
        val maxX = max(0f, (drawW - viewW) / 2f)
        val maxY = max(0f, (drawH - viewH) / 2f)
        return ViewPoint(panX.coerceIn(-maxX, maxX), panY.coerceIn(-maxY, maxY))
    }

    fun wheelButtons(deltaY: Float): Int {
        return when {
            deltaY > 8f -> 8
            deltaY < -8f -> 16
            else -> 0
        }
    }
}
