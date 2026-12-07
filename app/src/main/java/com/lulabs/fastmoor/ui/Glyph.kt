package com.lulabs.fastmoor.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * Hand-drawn line icons on a 24-unit grid (2-unit round strokes), so the app needs no icon library or XML vectors.
 * [color] is the stroke/fill colour; [second] is used for knock-outs (e.g. the tick inside a filled circle).
 */
class Glyph(val kind: Kind, var color: Int, var second: Int = 0, private val sizePx: Int = -1) : Drawable() {
    enum class Kind {
        PLUS, CLOSE, BACK, UP, DOWN, CHEVRON_RIGHT, DELETE, PLAY, COPY, REFRESH, CHECK, SEARCH,
        BOLT, PULSE, LIST, SLIDERS, HOME, WARN, DOT, CIRCLE, CHECK_CIRCLE, INFO
    }

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()
    private val rect = RectF()

    override fun getIntrinsicWidth() = sizePx
    override fun getIntrinsicHeight() = sizePx

    override fun draw(canvas: Canvas) {
        val b = bounds
        val s = minOf(b.width(), b.height()) / 24f
        canvas.save()
        canvas.translate(b.left + (b.width() - 24f * s) / 2f, b.top + (b.height() - 24f * s) / 2f)
        canvas.scale(s, s)
        currentCanvas = canvas
        stroke.color = color; stroke.strokeWidth = 2f; stroke.alpha = alphaMul(color)
        fill.color = color; fill.alpha = alphaMul(color)
        path.reset()
        when (kind) {
            Kind.PLUS -> { line(12f, 5f, 12f, 19f); line(5f, 12f, 19f, 12f) }
            Kind.CLOSE -> { line(6f, 6f, 18f, 18f); line(18f, 6f, 6f, 18f) }
            Kind.BACK -> { line(19f, 12f, 5f, 12f); poly(11f, 6f, 5f, 12f, 11f, 18f) }
            Kind.UP -> poly(6f, 15f, 12f, 9f, 18f, 15f)
            Kind.DOWN -> poly(6f, 9f, 12f, 15f, 18f, 9f)
            Kind.CHEVRON_RIGHT -> poly(9f, 6f, 15f, 12f, 9f, 18f)
            Kind.DELETE -> {
                line(4f, 7f, 20f, 7f); line(10f, 4f, 14f, 4f)
                poly(6f, 7f, 7f, 20f, 17f, 20f, 18f, 7f)
                line(10f, 11f, 10f, 16f); line(14f, 11f, 14f, 16f)
            }
            Kind.PLAY -> {
                path.moveTo(8f, 5f); path.lineTo(19f, 12f); path.lineTo(8f, 19f); path.close()
                canvas.drawPath(path, fill); stroke.strokeWidth = 1.5f; canvas.drawPath(path, stroke)
            }
            Kind.COPY -> {
                rect.set(9f, 9f, 20f, 20f); canvas.drawRoundRect(rect, 2f, 2f, stroke)
                path.moveTo(5f, 15f); path.lineTo(5f, 6f); path.quadTo(5f, 4f, 7f, 4f); path.lineTo(15f, 4f)
                canvas.drawPath(path, stroke)
            }
            Kind.REFRESH -> {
                rect.set(5f, 5f, 19f, 19f)
                path.addArc(rect, 30f, 300f); canvas.drawPath(path, stroke)
                poly(13.8f, 8.5f, 18.1f, 8.5f, 18.1f, 4.2f)
            }
            Kind.CHECK -> poly(5f, 12.5f, 10f, 17.5f, 19f, 7f)
            Kind.SEARCH -> { canvas.drawCircle(11f, 11f, 6f, stroke); line(15.5f, 15.5f, 20f, 20f) }
            Kind.BOLT -> {
                path.moveTo(13f, 3f); path.lineTo(5f, 13.5f); path.lineTo(11.5f, 13.5f); path.lineTo(10.5f, 21f)
                path.lineTo(19f, 10f); path.lineTo(12.5f, 10f); path.close(); canvas.drawPath(path, stroke)
            }
            Kind.PULSE -> poly(3f, 12f, 7f, 12f, 9.5f, 6f, 14f, 18f, 16.5f, 12f, 21f, 12f)
            Kind.LIST -> {
                line(9f, 6f, 20f, 6f); line(9f, 12f, 20f, 12f); line(9f, 18f, 20f, 18f)
                canvas.drawCircle(4.8f, 6f, 1.4f, fill); canvas.drawCircle(4.8f, 12f, 1.4f, fill); canvas.drawCircle(4.8f, 18f, 1.4f, fill)
            }
            Kind.SLIDERS -> {
                line(4f, 7f, 6.6f, 7f); line(11.4f, 7f, 20f, 7f); canvas.drawCircle(9f, 7f, 2.4f, stroke)
                line(4f, 17f, 12.6f, 17f); line(17.4f, 17f, 20f, 17f); canvas.drawCircle(15f, 17f, 2.4f, stroke)
            }
            Kind.HOME -> { poly(4f, 10.5f, 12f, 4f, 20f, 10.5f); poly(6f, 9f, 6f, 20f, 18f, 20f, 18f, 9f); line(10f, 20f, 10f, 15f); line(10f, 15f, 14f, 15f); line(14f, 15f, 14f, 20f) }
            Kind.WARN -> {
                path.moveTo(12f, 4f); path.lineTo(21f, 19.5f); path.lineTo(3f, 19.5f); path.close(); canvas.drawPath(path, stroke)
                line(12f, 10f, 12f, 14f); canvas.drawCircle(12f, 16.9f, 1.2f, fill)
            }
            Kind.DOT -> canvas.drawCircle(12f, 12f, 5f, fill)
            Kind.CIRCLE -> canvas.drawCircle(12f, 12f, 8.5f, stroke)
            Kind.CHECK_CIRCLE -> {
                canvas.drawCircle(12f, 12f, 9.5f, fill)
                stroke.color = second; stroke.alpha = alphaMul(second); stroke.strokeWidth = 2.2f
                poly(7.5f, 12.3f, 10.6f, 15.3f, 16.5f, 9f)
            }
            Kind.INFO -> { canvas.drawCircle(12f, 12f, 9f, stroke); line(12f, 11f, 12f, 16.5f); canvas.drawCircle(12f, 7.8f, 1.2f, fill) }
        }
        canvas.restore()
        currentCanvas = null
    }

    private var alphaVal = 255
    private fun alphaMul(c: Int) = ((c ushr 24) * alphaVal) / 255

    private val tmp = Path()
    private fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
        tmp.reset(); tmp.moveTo(x1, y1); tmp.lineTo(x2, y2); currentCanvas?.drawPath(tmp, stroke)
    }

    private fun poly(vararg xy: Float) {
        tmp.reset(); tmp.moveTo(xy[0], xy[1])
        var i = 2
        while (i + 1 < xy.size) { tmp.lineTo(xy[i], xy[i + 1]); i += 2 }
        currentCanvas?.drawPath(tmp, stroke)
    }

    // draw() sets this so the small helpers can draw without threading the canvas through every call.
    private var currentCanvas: Canvas? = null

    override fun setAlpha(alpha: Int) { alphaVal = alpha; invalidateSelf() }
    override fun getAlpha(): Int = alphaVal
    override fun setColorFilter(colorFilter: ColorFilter?) { stroke.colorFilter = colorFilter; fill.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
