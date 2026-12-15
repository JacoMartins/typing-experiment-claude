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
 * Fundo com "aro de luz": o contorno é mais claro em cima e some descendo pelas laterais,
 * como vidro iluminado de cima. Dá a borda suave e imersiva em vez de uma linha dura.
 *
 * [topRadius]/[bottomRadius]: cantos de cima e de baixo. [fade]: até onde (px, a partir do topo)
 * o aro vai de [rimTop] a [rimBottom].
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
        rimPaint.shader = LinearGradient(0f, rect.top, 0f, rect.top + fade, rimTop, rimBottom, Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        canvas.drawPath(path, fillPaint)
        canvas.drawPath(path, rimPaint)
    }

    override fun setAlpha(alpha: Int) { fillPaint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { fillPaint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun getOutline(outline: android.graphics.Outline) {
        // contorno para clipToOutline/sombra (só cantos iguais são suportados de forma simples)
        if (topRadius == bottomRadius) outline.setRoundRect(bounds, topRadius) else super.getOutline(outline)
    }
}
