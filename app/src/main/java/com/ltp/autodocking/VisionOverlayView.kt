package com.ltp.autodocking

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * Draws the detected House (green), nested Lightning Bolt (Action Blue #2997FF),
 * center guide crosshair, and target offset line directly over the 640x480 camera preview.
 */
class VisionOverlayView(context: Context) : View(context) {
    private val housePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#30D158")
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val boltPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2997FF")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF453A")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }

    @Volatile
    private var detection: HouseBoltDetection? = null
    private var frameW = 640f
    private var frameH = 480f

    fun updateDetection(det: HouseBoltDetection?, w: Int = 640, h: Int = 480) {
        detection = det
        frameW = w.toFloat()
        frameH = h.toFloat()
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return

        // Subtle vertical center alignment guide
        canvas.drawLine(vw * 0.5f, vh * 0.28f, vw * 0.5f, vh * 0.85f, guidePaint)

        val d = detection ?: return
        val sx = vw / frameW
        val sy = vh / frameH

        canvas.drawRect(
            RectF(d.left * sx, d.top * sy, d.right * sx, d.bottom * sy),
            housePaint
        )
        canvas.drawRect(
            RectF(d.boltLeft * sx, d.boltTop * sy, d.boltRight * sx, d.boltBottom * sy),
            boltPaint
        )
        val cx = d.cx * sx
        val cy = d.cy * sy
        canvas.drawLine(cx - 12f, cy, cx + 12f, cy, crossPaint)
        canvas.drawLine(cx, cy - 12f, cx, cy + 12f, crossPaint)
    }
}
