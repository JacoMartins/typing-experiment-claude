package dev.trechos

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable

/**
 * Fundo com "aro de luz": a luz vem de cima. O contorno é forte no topo, some no meio das
 * laterais e volta como um brilho pequeno embaixo ([rimBottom], mais fraco que [rimTop]).
 *
 * [topRadius]/[bottomRadius]: cantos de cima e de baixo. [fade]: altura (px) em que a luz de
 * cima some; o brilho de baixo ocupa o mesmo tanto a partir da base.
 */
class RimDrawable(
    private val fill: Int,
    private val rimTop: Int,
    private val rimBottom: Int,
    private val strokePx: Float,
    private val topRadius: Float,
    private val bottomRadius: Float,
    private val fade: Float,
) : Drawable() {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = strokePx }
    private val path = Path()
    private val rect = RectF()

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        super.onBoundsChange(bounds)
        val half = strokePx / 2f
        rect.set(bounds.left + half, bounds.top + half, bounds.right - half, bounds.bottom - half)
        val t = topRadius
        val b = bottomRadius
        path.reset()
        path.addRoundRect(rect, floatArrayOf(t, t, t, t, b, b, b, b), Path.Direction.CW)
        rimPaint.shader = rimShader(rect.top, rect.bottom, fade, rimTop, rimBottom)
    }

    override fun draw(canvas: Canvas) {
        canvas.drawPath(path, fillPaint)
        canvas.drawPath(path, rimPaint)
    }

    override fun setAlpha(alpha: Int) { fillPaint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { fillPaint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        /** Luz de cima até [fade], nada no meio, brilho menor nos últimos [fade] de baixo. */
        fun rimShader(top: Float, bottom: Float, fade: Float, rimTop: Int, rimBottom: Int): Shader {
            val h = (bottom - top).coerceAtLeast(1f)
            val f = (fade / h).coerceIn(0.05f, 0.5f)
            val clear = rimTop and 0x00FFFFFF
            return LinearGradient(0f, top, 0f, bottom,
                intArrayOf(rimTop, clear, clear, rimBottom), floatArrayOf(0f, f, 1f - f, 1f), Shader.TileMode.CLAMP)
        }
    }

    override fun getOutline(outline: android.graphics.Outline) {
        // contorno para clipToOutline/sombra (só cantos iguais são suportados de forma simples)
        if (topRadius == bottomRadius) outline.setRoundRect(bounds, topRadius) else super.getOutline(outline)
    }
}
