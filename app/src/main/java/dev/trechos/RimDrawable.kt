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
 * Fundo com o contorno "angular" do app de configurações (AngularBorder.kt): luz de cima
 * ([key]) que desce suave pelas laterais e um reflexo menor embaixo ([bounce]).
 * A cor de [rim] dá o tom da luz e o alfa dela, a força.
 *
 * [topRadius]/[bottomRadius]: cantos de cima e de baixo. [fade]: altura (px) até onde a luz
 * de cima chega; o reflexo de baixo ocupa o mesmo tanto a partir da base.
 */
class RimDrawable(
    private val fill: Int,
    private val rim: Int,
    private val key: Float,
    private val bounce: Float,
    private val strokePx: Float,
    private val topRadius: Float,
    private val bottomRadius: Float,
    private val fade: Float,
) : Drawable() {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = strokePx }
    private val path = Path()        // contorno: recuado meio traço, para a linha caber inteira
    private val fillPath = Path()    // fundo: até a borda exata, sem deixar fresta do app aparecer
    private val rect = RectF()
    private val fillRect = RectF()

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        super.onBoundsChange(bounds)
        val half = strokePx / 2f
        rect.set(bounds.left + half, bounds.top + half, bounds.right - half, bounds.bottom - half)
        val t = topRadius
        val b = bottomRadius
        path.reset()
        path.addRoundRect(rect, floatArrayOf(t, t, t, t, b, b, b, b), Path.Direction.CW)
        fillRect.set(bounds)
        fillPath.reset()
        fillPath.addRoundRect(fillRect, floatArrayOf(t, t, t, t, b, b, b, b), Path.Direction.CW)
        rimPaint.shader = coneShader(rect.centerX(), rect.centerY(), rect.width(), rect.height(),
            rim, key, bounce, TOP_SPREAD, BOTTOM_SPREAD)
    }

    override fun draw(canvas: Canvas) {
        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(path, rimPaint)
    }

    override fun setAlpha(alpha: Int) { fillPaint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { fillPaint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        private const val STEPS = 32
        /** Quanto da volta (0..1, do topo até embaixo) a luz de cima e o reflexo de baixo cobrem. */
        const val TOP_SPREAD = 0.3f
        const val BOTTOM_SPREAD = 0.45f
        private const val CONE_STEPS = 128

        /**
         * Gradiente angular (cônico) uniforme: gira em volta do centro, mas o ângulo é medido
         * como se a forma fosse quadrada. Assim a luz cai nos mesmos pontos (meio do topo,
         * cantos, laterais) em qualquer tamanho: vírgula, espaço, Enter largo ou o painel.
         */
        fun coneShader(cx: Float, cy: Float, w: Float, h: Float, rim: Int, key: Float, bounce: Float,
                       topSpread: Float, bottomSpread: Float): Shader {
            val k = h / w.coerceAtLeast(1f)
            val strength = (rim ushr 24) / 255f
            val rgb = rim and 0x00FFFFFF
            val colors = IntArray(CONE_STEPS + 1)
            val stops = FloatArray(CONE_STEPS + 1)
            for (i in 0..CONE_STEPS) {
                val t = i / CONE_STEPS.toFloat()
                // SweepGradient começa às 3 horas e gira no sentido horário (y para baixo)
                val a = t * 2.0 * Math.PI
                val dx = Math.cos(a) * k   // achata o x: a forma vira "quadrada"
                val dy = Math.sin(a)
                // 0 no topo (dy = -1), 1 embaixo
                val d = (Math.atan2(Math.abs(dx), -dy) / Math.PI).toFloat()
                val alpha = maxOf(key * glow(d / topSpread), bounce * glow((1f - d) / bottomSpread)) * strength
                colors[i] = ((alpha * 255f).toInt().coerceIn(0, 255) shl 24) or rgb
                stops[i] = t
            }
            return android.graphics.SweepGradient(cx, cy, colors, stops)
        }
        private const val SOFTNESS = 0.65f

        // 1 em x = 0, caindo suave (cosseno) até 0 em x >= 1, como o glow() do AngularBorder
        private fun glow(x: Float): Float =
            if (x >= 1f) 0f else Math.pow((0.5 + 0.5 * Math.cos(Math.PI * x)), SOFTNESS.toDouble()).toFloat()

        /**
         * Degradê vertical da luz angular: em cada altura t, o maior entre a luz de cima
         * (key · glow(t/spread)) e o reflexo de baixo (bounce · glow((1-t)/spread)).
         */
        fun angularShader(top: Float, bottom: Float, fade: Float, rim: Int, key: Float, bounce: Float): Shader {
            val h = (bottom - top).coerceAtLeast(1f)
            val spread = (fade / h).coerceIn(0.05f, 1f)
            val strength = (rim ushr 24) / 255f
            val rgb = rim and 0x00FFFFFF
            val colors = IntArray(STEPS + 1)
            val stops = FloatArray(STEPS + 1)
            for (i in 0..STEPS) {
                val t = i / STEPS.toFloat()
                val a = maxOf(key * glow(t / spread), bounce * glow((1f - t) / spread)) * strength
                colors[i] = ((a * 255f).toInt().coerceIn(0, 255) shl 24) or rgb
                stops[i] = t
            }
            return LinearGradient(0f, top, 0f, bottom, colors, stops, Shader.TileMode.CLAMP)
        }
    }

    override fun getOutline(outline: android.graphics.Outline) {
        // contorno para clipToOutline/sombra (só cantos iguais são suportados de forma simples)
        if (topRadius == bottomRadius) outline.setRoundRect(bounds, topRadius) else super.getOutline(outline)
    }
}
