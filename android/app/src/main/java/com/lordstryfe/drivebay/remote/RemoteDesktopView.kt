package com.lordstryfe.drivebay.remote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs

class RemoteDesktopView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    var onPointer: ((x: Int, y: Int, buttons: Int) -> Unit)? = null
    private var frame: Bitmap? = null
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var lastTwoY = 0f
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var dragging = false

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoom = (zoom * detector.scaleFactor).coerceIn(1f, 4f)
            clampPan()
            invalidate()
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            click(e.x, e.y, 1)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            click(e.x, e.y, 4)
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (e2.pointerCount >= 2) return false
            if (zoom > 1.05f && !dragging) {
                panX -= distanceX
                panY -= distanceY
                clampPan()
                invalidate()
                return true
            }
            val point = map(e2.x, e2.y) ?: return true
            dragging = true
            onPointer?.invoke(point.x, point.y, 1)
            return true
        }
    })

    fun showFrame(bitmap: Bitmap) {
        frame = bitmap
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bitmap = frame ?: return
        val scale = TouchMapper.fitScale(width.toFloat(), height.toFloat(), bitmap.width, bitmap.height) * zoom
        val drawW = bitmap.width * scale
        val drawH = bitmap.height * scale
        val left = (width - drawW) / 2f + panX
        val top = (height - drawH) / 2f + panY
        canvas.save()
        canvas.translate(left, top)
        canvas.scale(scale, scale)
        canvas.drawBitmap(bitmap, 0f, 0f, paint)
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaler.onTouchEvent(event)
        if (event.pointerCount >= 2 && !scaler.isInProgress) {
            val y = (event.getY(0) + event.getY(1)) / 2f
            if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                val delta = lastTwoY - y
                val buttons = TouchMapper.wheelButtons(delta)
                if (buttons != 0) {
                    val point = map(event.x, event.y)
                    if (point != null) {
                        onPointer?.invoke(point.x, point.y, buttons)
                        onPointer?.invoke(point.x, point.y, 0)
                    }
                    lastTwoY = y
                }
            } else {
                lastTwoY = y
            }
            return true
        }
        gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            if (dragging) {
                val point = map(event.x, event.y)
                if (point != null) onPointer?.invoke(point.x, point.y, 0)
            }
            dragging = false
        } else if (event.actionMasked == MotionEvent.ACTION_MOVE && event.pointerCount == 1 && zoom <= 1.05f) {
            val point = map(event.x, event.y)
            if (point != null) onPointer?.invoke(point.x, point.y, if (dragging) 1 else 0)
        }
        return true
    }

    private fun click(x: Float, y: Float, buttons: Int) {
        val point = map(x, y) ?: return
        onPointer?.invoke(point.x, point.y, buttons)
        onPointer?.invoke(point.x, point.y, 0)
    }

    private fun map(x: Float, y: Float): FramePoint? {
        val bitmap = frame ?: return null
        return TouchMapper.toFramebuffer(x, y, width.toFloat(), height.toFloat(), bitmap.width, bitmap.height, zoom, panX, panY)
    }

    private fun clampPan() {
        val bitmap = frame ?: return
        val next = TouchMapper.clampPan(panX, panY, width.toFloat(), height.toFloat(), bitmap.width, bitmap.height, zoom)
        panX = next.x
        panY = next.y
        if (abs(zoom - 1f) < 0.02f) {
            zoom = 1f
            panX = 0f
            panY = 0f
        }
    }
}
