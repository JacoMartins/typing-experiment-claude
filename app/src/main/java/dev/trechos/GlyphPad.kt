package dev.trechos

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import dev.trechos.predict.Glyphs
import kotlin.math.hypot

/**
 * Tela preta do modo Glifos: você desenha um traço por palavra.
 *  - Ao fundo, a "cola": os glifos do idioma (conjunto à mão) ou as letras do QWERTY (conjunto
 *    de formas), bem apagados, para aprender olhando.
 *  - A tinta dos traços da frase atual fica visível até a frase fechar.
 *  - Depois de cada traço aparece, por um instante, o glifo ideal reconhecido (o "fantasma") e a
 *    palavra, para corrigir a mão.
 * Toque sem arrastar = [onTap]; traço = [onStroke] com os pontos em pixels desta View.
 */
class GlyphPad(context: Context, private val accent: Int) : View(context) {
    var onStroke: ((List<FloatArray>) -> Unit)? = null
    var onTap: (() -> Unit)? = null

    /** Glifos da cola (conjunto à mão). */
    var cheat: List<Glyphs.Template> = emptyList()
        set(v) { field = v; invalidate() }

    /** Conjunto de formas do QWERTY: a cola vira as letras do teclado, apagadas. */
    var qwertyGuide = false
        set(v) { field = v; invalidate() }

    var showCheat = true
        set(v) { field = v; invalidate() }

    var hint = ""
        set(v) { field = v; invalidate() }

    private val dp = resources.displayMetrics.density
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent; style = Paint.Style.STROKE; strokeWidth = 4.5f * dp
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val oldInk = Paint(ink).apply { alpha = 90 }
    private val ghostPaint = Paint(ink).apply { color = Color.WHITE; strokeWidth = 2.5f * dp }
    private val ghostText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 20f * dp; textAlign = Paint.Align.CENTER; isFakeBoldText = true }
    private val cheatStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5A6478"); style = Paint.Style.STROKE; strokeWidth = 2f * dp
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val cheatDot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#7FA8FF"); alpha = 150 }
    private val cheatText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#7E8494"); textSize = 11f * dp; textAlign = Paint.Align.CENTER }
    private val guideText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#3A4152"); textSize = 22f * dp; textAlign = Paint.Align.CENTER }
    private val hintText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#80848F"); textSize = 13f * dp; textAlign = Paint.Align.CENTER }

    private val current = ArrayList<FloatArray>()
    private val currentPath = Path()
    private val phraseInk = ArrayList<Path>()
    /** Caixa de cada traço da frase (mesma ordem de [phraseInk]) e a palavra lida nele. */
    private val boxes = ArrayList<RectF>()
    private val labels = ArrayList<String>()
    private val labelText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12f * dp; textAlign = Paint.Align.CENTER }
    private var downAt = 0L

    private var ghost: List<FloatArray>? = null
    private var ghostBox = RectF()
    private var ghostWord = ""
    private var ghostAt = 0L

    fun clearInk() { phraseInk.clear(); boxes.clear(); labels.clear(); invalidate() }

    /** Remove a tinta do último traço (quando a palavra é apagada). */
    fun dropLastInk() { phraseInk.removeLastOrNull(); boxes.removeLastOrNull(); labels.removeLastOrNull(); invalidate() }

    /** Palavra lida no último traço, escrita embaixo dele. */
    fun setLastLabel(word: String) {
        if (labels.isEmpty()) return
        labels[labels.lastIndex] = word
        invalidate()
    }

    /** Palavra lida em cada traço (na ordem em que foram desenhados), escrita embaixo dele. */
    fun setLabels(words: List<String>) {
        labels.clear()
        labels.addAll(words.take(boxes.size))
        while (labels.size < boxes.size) labels.add("")
        invalidate()
    }

    /** Mostra o glifo ideal reconhecido sobre onde o traço foi feito. */
    fun showGhost(template: Glyphs.Template?, stroke: List<FloatArray>, word: String) {
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (q in stroke) { minX = minOf(minX, q[0]); maxX = maxOf(maxX, q[0]); minY = minOf(minY, q[1]); maxY = maxOf(maxY, q[1]) }
        ghostBox = RectF(minX, minY, maxX, maxY)
        ghost = template?.pts
        ghostWord = word
        ghostAt = SystemClock.uptimeMillis()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val w = width.toFloat()
        val h = height.toFloat()
        if (showCheat) {
            if (qwertyGuide) drawQwertyGuide(canvas, w, h) else drawCheat(canvas, w, h)
        }
        if (hint.isNotEmpty() && phraseInk.isEmpty() && current.isEmpty()) {
            canvas.drawText(hint, w / 2, h - 10f * dp, hintText)
        }
        for (p in phraseInk) canvas.drawPath(p, oldInk)
        labelText.color = accent
        for (i in boxes.indices) {
            val l = labels.getOrNull(i) ?: continue
            if (l.isEmpty()) continue
            val b = boxes[i]
            canvas.drawText(l, b.centerX(), minOf(b.bottom + 14f * dp, height - 4f * dp), labelText)
        }
        if (current.isNotEmpty()) canvas.drawPath(currentPath, ink)
        drawGhost(canvas)
    }

    private fun drawCheat(canvas: Canvas, w: Float, h: Float) {
        val items = cheat.filter { it.word != Glyphs.DELETE } + cheat.filter { it.word == Glyphs.DELETE }
        if (items.isEmpty()) return
        val cols = 9
        val rows = (items.size + cols - 1) / cols
        val cw = w / cols
        val ch = h / rows
        items.forEachIndexed { i, t ->
            val cx = (i % cols) * cw
            val cy = (i / cols) * ch
            val box = RectF(cx + cw * 0.28f, cy + ch * 0.12f, cx + cw * 0.72f, cy + ch * 0.62f)
            drawShape(canvas, t.pts, box, cheatStroke, cheatDot)
            canvas.drawText(if (t.word == Glyphs.DELETE) "apagar" else t.word, cx + cw / 2, cy + ch * 0.9f, cheatText)
        }
    }

    private fun drawQwertyGuide(canvas: Canvas, w: Float, h: Float) {
        val keyW = w / 10f
        val rowH = h / 3.4f
        val top = (h - rowH * 3) / 2
        for ((c, pos) in Glyphs.QWERTY_KEYS) {
            canvas.drawText(c.toString(), pos[0] * keyW, top + pos[1] * rowH + guideText.textSize / 3, guideText)
        }
    }

    /** Desenha pontos normalizados dentro de [box], mantendo a proporção; marca o começo. */
    private fun drawShape(canvas: Canvas, pts: List<FloatArray>, box: RectF, paint: Paint, startDot: Paint?) {
        if (pts.isEmpty()) return
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (q in pts) { minX = minOf(minX, q[0]); maxX = maxOf(maxX, q[0]); minY = minOf(minY, q[1]); maxY = maxOf(maxY, q[1]) }
        val s = minOf(box.width(), box.height()) / maxOf(maxX - minX, maxY - minY, 1e-3f)
        val ox = box.centerX() - (minX + maxX) / 2 * s
        val oy = box.centerY() - (minY + maxY) / 2 * s
        val path = Path()
        pts.forEachIndexed { i, q -> if (i == 0) path.moveTo(ox + q[0] * s, oy + q[1] * s) else path.lineTo(ox + q[0] * s, oy + q[1] * s) }
        canvas.drawPath(path, paint)
        startDot?.let { canvas.drawCircle(ox + pts[0][0] * s, oy + pts[0][1] * s, paint.strokeWidth * 1.6f, it) }
    }

    private fun drawGhost(canvas: Canvas) {
        if (ghostWord.isEmpty()) return
        val age = SystemClock.uptimeMillis() - ghostAt
        if (age > GHOST_MS) { ghostWord = ""; return }
        val a = ((1f - age.toFloat() / GHOST_MS) * 255).toInt().coerceIn(0, 255)
        ghostPaint.alpha = a / 2
        ghostText.alpha = a
        val box = RectF(ghostBox)
        if (box.width() < 30 * dp) box.inset(-(30 * dp - box.width()) / 2, 0f)
        if (box.height() < 30 * dp) box.inset(0f, -(30 * dp - box.height()) / 2)
        ghost?.let { drawShape(canvas, it, box, ghostPaint, null) }
        canvas.drawText(ghostWord, box.centerX(), (box.top - 8 * dp).coerceAtLeast(ghostText.textSize), ghostText)
        postInvalidateOnAnimation()
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val x = ev.x
        val y = ev.y
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                current.clear(); current.add(floatArrayOf(x, y))
                currentPath.reset(); currentPath.moveTo(x, y)
                downAt = SystemClock.uptimeMillis()
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until ev.historySize) addPoint(ev.getHistoricalX(i), ev.getHistoricalY(i))
                addPoint(x, y)
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                addPoint(x, y)
                var travel = 0f
                for (q in current) travel = maxOf(travel, hypot(q[0] - current[0][0], q[1] - current[0][1]))
                val pts = ArrayList(current)
                current.clear()
                if (travel < 12 * dp && SystemClock.uptimeMillis() - downAt < 350) {
                    currentPath.reset()
                    invalidate()
                    onTap?.invoke()
                } else {
                    phraseInk.add(Path(currentPath))
                    boxes.add(boxOf(pts))
                    labels.add("")
                    // só os últimos glifos ficam na tela (os mais antigos somem)
                    while (phraseInk.size > MAX_INK) { phraseInk.removeAt(0); boxes.removeAt(0); labels.removeAt(0) }
                    currentPath.reset()
                    invalidate()
                    onStroke?.invoke(pts)
                }
            }
            MotionEvent.ACTION_CANCEL -> { current.clear(); currentPath.reset(); invalidate() }
        }
        return true
    }

    private fun boxOf(p: List<FloatArray>): RectF {
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (q in p) { minX = minOf(minX, q[0]); maxX = maxOf(maxX, q[0]); minY = minOf(minY, q[1]); maxY = maxOf(maxY, q[1]) }
        return RectF(minX, minY, maxX, maxY)
    }

    private fun addPoint(x: Float, y: Float) {
        val last = current.lastOrNull()
        if (last != null && hypot(x - last[0], y - last[1]) < 1.5f * dp) return
        current.add(floatArrayOf(x, y))
        currentPath.lineTo(x, y)
    }

    companion object {
        private const val GHOST_MS = 900L
        private const val MAX_INK = 8
    }
}
