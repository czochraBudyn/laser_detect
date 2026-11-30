package com.patterndetect

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.view.View
import android.widget.FrameLayout

/** Draws hit markers (normalized 0..1 coords) and a status text over the camera preview. */
class OverlayView(context: Context) : View(context) {

    val hits = ArrayList<PointF>()
    var status: String = ""

    private val density = resources.displayMetrics.density

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        color = Color.rgb(0, 230, 255)
    }
    private val lastRing = Paint(ring).apply {
        color = Color.YELLOW
        strokeWidth = 3.5f * density
    }
    private val center = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0, 230, 255) }
    private val lastCenter = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.YELLOW }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12f * density
        setShadowLayer(3f, 0f, 0f, Color.BLACK)
    }
    private val statusText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * density
        typeface = android.graphics.Typeface.MONOSPACE
    }
    private val statusBg = Paint().apply { color = Color.argb(150, 0, 0, 0) }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = 14f * density

        for ((idx, p) in hits.withIndex()) {
            val last = idx == hits.lastIndex
            val cx = p.x * w
            val cy = p.y * h
            canvas.drawCircle(cx, cy, if (last) r * 1.4f else r, if (last) lastRing else ring)
            canvas.drawCircle(cx, cy, 2.5f * density, if (last) lastCenter else center)
            canvas.drawText("${idx + 1}", cx + r, cy - r, label)
        }

        if (status.isNotEmpty()) {
            val lines = status.split('\n')
            val lh = statusText.textSize * 1.25f
            val pad = 6f * density
            val tw = lines.maxOf { statusText.measureText(it) }
            canvas.drawRect(0f, 0f, tw + 2 * pad, lines.size * lh + 2 * pad, statusBg)
            for ((i, line) in lines.withIndex()) {
                canvas.drawText(line, pad, pad + (i + 1) * lh - lh * 0.25f, statusText)
            }
        }
    }
}

/** FrameLayout that keeps a fixed aspect ratio (width / height), fitting inside its parent. */
class AspectFrame(context: Context, private val ratio: Float) : FrameLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        var w = MeasureSpec.getSize(widthMeasureSpec)
        var h = MeasureSpec.getSize(heightMeasureSpec)
        if (w > 0 && h > 0) {
            if (w.toFloat() / h > ratio) w = (h * ratio).toInt() else h = (w / ratio).toInt()
        }
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
        )
    }
}
