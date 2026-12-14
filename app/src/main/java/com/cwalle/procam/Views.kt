package com.cwalle.procam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.AttributeSet
import android.view.TextureView
import android.view.View

class AutoFitTextureView @JvmOverloads constructor(c: Context, a: AttributeSet? = null) : TextureView(c, a) {
    private var rw = 0
    private var rh = 0

    fun setAspectRatio(w: Int, h: Int) {
        rw = w; rh = h
        requestLayout()
    }

    override fun onMeasure(ws: Int, hs: Int) {
        super.onMeasure(ws, hs)
        val w = MeasureSpec.getSize(ws)
        val h = MeasureSpec.getSize(hs)
        when {
            rw == 0 || rh == 0 -> setMeasuredDimension(w, h)
            w < h * rw / rh -> setMeasuredDimension(w, w * rh / rw)
            else -> setMeasuredDimension(h * rw / rh, h)
        }
    }
}

/** Focus reticle + capture flash drawn over the viewfinder. */
class OverlayView @JvmOverloads constructor(c: Context, a: AttributeSet? = null) : View(c, a) {
    private val d = resources.displayMetrics.density
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * d
        color = 0xFFFFD54F.toInt()
    }
    private val flashPaint = Paint().apply { color = 0xFFFFFFFF.toInt() }
    private var fx = 0f
    private var fy = 0f
    private var focusAt = 0L
    private var flashAt = 0L

    fun showFocus(x: Float, y: Float) {
        fx = x; fy = y
        focusAt = SystemClock.uptimeMillis()
        invalidate()
    }

    fun flash() {
        flashAt = SystemClock.uptimeMillis()
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val now = SystemClock.uptimeMillis()
        var animating = false
        val fAge = now - focusAt
        if (fAge < 1500) {
            val s = 36f * d * (1f + 0.25f * (1f - (fAge.coerceAtMost(250L) / 250f)))
            ring.alpha = if (fAge < 1000) 255 else (255 * (1500 - fAge) / 500).toInt()
            c.drawRect(fx - s, fy - s, fx + s, fy + s, ring)
            animating = true
        }
        val flAge = now - flashAt
        if (flAge < 160) {
            flashPaint.alpha = (200 * (160 - flAge) / 160).toInt()
            c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), flashPaint)
            animating = true
        }
        if (animating) postInvalidateOnAnimation()
    }
}
