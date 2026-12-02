package dev.trechos.predict

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin

/**
 * Glifos: cada palavra frequente tem um traço fixo (como na taquigrafia), igual para todo mundo
 * que usa o mesmo pacote de idioma, para dar para aprender, ensinar e comparar.
 *
 * Dois conjuntos:
 *  - [GlyphSet.HAND] (teste B): ~33 traços simples desenhados à mão, um por palavra frequente.
 *    Os traços mais simples ficam com as palavras mais usadas; quando dá, lembram a letra.
 *  - [GlyphSet.QWERTY] (teste A): a forma que o swipe da palavra faz sobre o QWERTY, desenhada
 *    em qualquer lugar da tela preta. Não há nada novo para decorar.
 *
 * O reconhecimento é por comparação de forma: o traço é reamostrado em [N] pontos, centrado e
 * escalado; a distância média até cada modelo diz o quanto bate. Não precisa de modelo neural.
 * Vários traços seguidos formam uma frase, decodificada inteira com as probabilidades de
 * palavra seguida de palavra ([decodePhrase]).
 */
object Glyphs {
    const val N = 40

    /** Traço que apaga a última palavra (risco para a esquerda). */
    const val DELETE = "⌫"

    enum class GlyphSet { HAND, QWERTY }

    class Template(
        val word: String,
        /** Nome do traço (para a cola), ex.: "V", "↓". Vazio no conjunto QWERTY. */
        val shape: String,
        /** Pontos do traço ideal, normalizados (para desenhar a cola e o fantasma). */
        val pts: List<FloatArray>,
        /** Tamanho do traço em larguras de teclado (só no conjunto QWERTY); 0 = ignora tamanho. */
        val size: Float = 0f,
    )

    // ------------------------------------------------------------ formas (caixa 1x1, y para baixo)

    private fun p(vararg xy: Float): List<FloatArray> = xy.toList().chunked(2).map { floatArrayOf(it[0], it[1]) }

    /** Arco: centro, raio, ângulos em graus (0 = direita, 90 = baixo, como na tela). */
    private fun arc(cx: Float, cy: Float, r: Float, from: Float, to: Float, steps: Int = 16): List<FloatArray> =
        (0..steps).map { i ->
            val a = (from + (to - from) * i / steps) * PI.toFloat() / 180f
            floatArrayOf(cx + r * cos(a), cy + r * sin(a))
        }

    private operator fun List<FloatArray>.plus(o: List<FloatArray>): List<FloatArray> = ArrayList(this).apply { addAll(o) }

    val SHAPES: Map<String, List<FloatArray>> = linkedMapOf(
        "→" to p(0f, 0f, 1f, 0f),
        "↓" to p(0f, 0f, 0f, 1f),
        "↑" to p(0f, 1f, 0f, 0f),
        "↘" to p(0f, 0f, 1f, 1f),
        "↗" to p(0f, 1f, 1f, 0f),
        "↙" to p(1f, 0f, 0f, 1f),
        "↖" to p(1f, 1f, 0f, 0f),
        "V" to p(0f, 0f, 0.5f, 1f, 1f, 0f),
        "Λ" to p(0f, 1f, 0.5f, 0f, 1f, 1f),
        "<" to p(1f, 0f, 0f, 0.5f, 1f, 1f),
        ">" to p(0f, 0f, 1f, 0.5f, 0f, 1f),
        "L" to p(0f, 0f, 0f, 1f, 1f, 1f),
        "Γ" to p(0f, 1f, 0f, 0f, 1f, 0f),
        "7" to p(0f, 0f, 1f, 0f, 1f, 1f),
        "J" to p(1f, 0f, 1f, 1f, 0f, 1f),
        "O" to (0..24).map { i -> val t = 2 * PI * i / 24; floatArrayOf((0.5 - 0.5 * sin(t)).toFloat(), (0.5 - 0.5 * cos(t)).toFloat()) },
        "Z" to p(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f),
        "N" to p(0f, 1f, 0f, 0f, 1f, 1f, 1f, 0f),
        "M" to p(0f, 1f, 0f, 0f, 0.5f, 0.6f, 1f, 0f, 1f, 1f),
        "W" to p(0f, 0f, 0.25f, 1f, 0.5f, 0.4f, 0.75f, 1f, 1f, 0f),
        "✓" to p(0f, 0.55f, 0.3f, 1f, 1f, 0f),
        "Δ" to p(0.5f, 0f, 1f, 1f, 0f, 1f, 0.5f, 0f),
        "□" to p(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f, 0f, 0f),
        "S" to arc(0.5f, 0.25f, 0.25f, -20f, -270f) + arc(0.5f, 0.75f, 0.25f, -90f, 160f),
        "~" to (0..20).map { i -> val x = i / 20f; floatArrayOf(x, (0.5 - 0.4 * sin(2 * PI * x)).toFloat()) },
        "Σ" to p(1f, 0f, 0f, 0f, 0.5f, 0.5f, 0f, 1f, 1f, 1f),
        "ℯ" to p(0f, 0.6f, 1f, 0.6f) + arc(0.5f, 0.6f, 0.5f, 0f, -320f),
        "C" to arc(0.5f, 0.5f, 0.5f, -45f, -315f),
        "Ↄ" to arc(0.5f, 0.5f, 0.5f, -135f, 135f),
        "D" to p(0f, 0f, 0f, 1f) + arc(0f, 0.5f, 0.5f, 90f, -90f),
        "P" to p(0f, 1f, 0f, 0f) + arc(0f, 0.25f, 0.25f, -90f, 90f),
        "∞" to arc(0.25f, 0.5f, 0.25f, 0f, 360f) + arc(0.75f, 0.5f, 0.25f, 180f, -180f),
        "3" to arc(0.5f, 0.25f, 0.25f, -160f, 90f) + arc(0.5f, 0.75f, 0.25f, -90f, 160f),
        DELETE to p(1f, 0f, 0f, 0f),
    )

    /** Palavra → traço, por idioma. O apagar ([DELETE]) é igual em todos. */
    val HAND_SETS: Map<String, List<Pair<String, String>>> = mapOf(
        "pt" to listOf(
            "e" to "→", "eu" to "↓", "isso" to "↑", "que" to "↘", "mais" to "↗", "é" to "↙", "tá" to "↖",
            "você" to "V", "a" to "Λ", "me" to "<", "vai" to ">",
            "do" to "L", "da" to "Γ", "tem" to "7", "já" to "J",
            "o" to "O", "em" to "Z", "não" to "N", "mas" to "M", "bem" to "W", "sim" to "✓", "tudo" to "Δ",
            "no" to "□", "se" to "S", "na" to "~", "um" to "Σ", "uma" to "ℯ", "com" to "C", "te" to "Ↄ",
            "de" to "D", "para" to "P", "por" to "∞", "só" to "3",
        ),
        "en" to listOf(
            "the" to "→", "i" to "↓", "it" to "↑", "and" to "↘", "but" to "↗", "in" to "↙", "that" to "↖",
            "you" to "V", "a" to "Λ", "are" to "<", "have" to ">",
            "at" to "L", "for" to "Γ", "to" to "7", "just" to "J",
            "of" to "O", "so" to "Z", "not" to "N", "my" to "M", "with" to "W", "yes" to "✓", "this" to "Δ",
            "no" to "□", "is" to "S", "was" to "~", "up" to "Σ", "on" to "ℯ", "can" to "C", "me" to "Ↄ",
            "be" to "D", "if" to "P", "do" to "∞", "we" to "3",
        ),
        "es" to listOf(
            "y" to "→", "yo" to "↓", "eso" to "↑", "que" to "↘", "más" to "↗", "es" to "↙", "la" to "↖",
            "vos" to "V", "a" to "Λ", "me" to "<", "va" to ">",
            "el" to "L", "lo" to "Γ", "te" to "7", "ya" to "J",
            "o" to "O", "en" to "Z", "no" to "N", "muy" to "M", "bien" to "W", "sí" to "✓", "todo" to "Δ",
            "los" to "□", "se" to "S", "las" to "~", "un" to "Σ", "una" to "ℯ", "con" to "C", "tu" to "Ↄ",
            "de" to "D", "para" to "P", "por" to "∞", "su" to "3",
        ),
    )

    /** Palavras de uma letra de cada idioma (no conjunto QWERTY elas ficam em teclas). */
    val SINGLE_LETTER = mapOf("pt" to listOf("a", "e", "o", "é"), "en" to listOf("a", "I"), "es" to listOf("a", "y", "o"))

    fun handTemplates(language: String): List<Template> {
        val set = HAND_SETS[language] ?: HAND_SETS.getValue("pt")
        return (set + (DELETE to DELETE)).map { (w, s) -> Template(w, s, normalize(SHAPES.getValue(s))) }
    }

    // ------------------------------------------------------------ conjunto QWERTY (forma do swipe)

    private val QWERTY_ROWS = listOf("qwertyuiop" to 0f, "asdfghjkl" to 0.5f, "zxcvbnm" to 1.5f)

    /** Centro de cada tecla em larguras de tecla (o teclado tem 10 de largura). */
    val QWERTY_KEYS: Map<Char, FloatArray> = buildMap {
        QWERTY_ROWS.forEachIndexed { row, (letters, off) ->
            letters.forEachIndexed { i, c -> put(c, floatArrayOf(off + i + 0.5f, row + 0.5f)) }
        }
    }

    /**
     * Modelos da forma de cada palavra sobre o QWERTY (palavras de 2+ letras).
     * Palavras de uma letra só ("a", "e", "o") viram ponto: ficam em teclas próprias ([SINGLE_LETTER]).
     */
    fun qwertyTemplates(words: List<String>): List<Template> {
        val out = ArrayList<Template>()
        val seen = HashSet<String>()
        for (w in words) {
            val letters = Predictor.strip(w)
            if (letters.length < 2 || !seen.add(w)) continue
            val path = ArrayList<FloatArray>()
            var ok = true
            for (c in letters) {
                val k = QWERTY_KEYS[c] ?: run { ok = false; null } ?: break
                if (path.isEmpty() || path.last() !== k) path.add(k)
            }
            if (!ok || path.size < 2) continue
            out.add(Template(w, "", normalize(path), sizeOf(path) / 10f))
        }
        out.add(Template(DELETE, DELETE, normalize(SHAPES.getValue(DELETE))))
        return out
    }

    // ------------------------------------------------------------ reconhecimento

    fun sizeOf(p: List<FloatArray>): Float {
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (q in p) { minX = minOf(minX, q[0]); maxX = maxOf(maxX, q[0]); minY = minOf(minY, q[1]); maxY = maxOf(maxY, q[1]) }
        return max(maxX - minX, maxY - minY)
    }

    private fun pathLength(p: List<FloatArray>): Float {
        var len = 0f
        for (i in 1 until p.size) len += hypot(p[i][0] - p[i - 1][0], p[i][1] - p[i - 1][1])
        return len
    }

    private fun resample(p: List<FloatArray>, n: Int): List<FloatArray> {
        val total = pathLength(p)
        if (total <= 0f) return List(n) { p[0] }
        val step = total / (n - 1)
        val out = ArrayList<FloatArray>(n)
        out.add(p[0])
        var acc = 0f
        var prev = p[0]
        var i = 1
        while (i < p.size && out.size < n) {
            val cur = p[i]
            val seg = hypot(cur[0] - prev[0], cur[1] - prev[1])
            if (acc + seg >= step && seg > 0f) {
                val t = (step - acc) / seg
                val q = floatArrayOf(prev[0] + t * (cur[0] - prev[0]), prev[1] + t * (cur[1] - prev[1]))
                out.add(q); prev = q; acc = 0f
            } else { acc += seg; prev = cur; i++ }
        }
        while (out.size < n) out.add(p.last())
        return out
    }

    /** Reamostra, centra no centroide e escala para o maior lado valer 1 (mantém a proporção). */
    fun normalize(p: List<FloatArray>): List<FloatArray> {
        val r = resample(p, N)
        var cx = 0f; var cy = 0f
        for (q in r) { cx += q[0]; cy += q[1] }
        cx /= r.size; cy /= r.size
        val s = sizeOf(r).coerceAtLeast(1e-6f)
        return r.map { floatArrayOf((it[0] - cx) / s, (it[1] - cy) / s) }
    }

    fun distance(a: List<FloatArray>, b: List<FloatArray>): Float {
        var d = 0f
        for (i in 0 until N) d += hypot(a[i][0] - b[i][0], a[i][1] - b[i][1])
        return d / N
    }

    /** Um candidato para um traço: a palavra e o quanto a forma bate (log, maior = melhor). */
    class Cand(val word: String, val shapeScore: Double, val template: Template)

    /**
     * Compara um traço com os modelos. [sizeInKeyboards]: tamanho do traço em larguras do teclado
     * (só usado no conjunto QWERTY, onde "as" e "ag" têm a mesma forma e só o tamanho difere).
     */
    fun recognize(stroke: List<FloatArray>, templates: List<Template>, sizeInKeyboards: Float, n: Int = 6): List<Cand> {
        if (stroke.size < 2) return emptyList()
        val u = normalize(stroke)
        val out = ArrayList<Cand>(templates.size)
        for (t in templates) {
            val d = distance(u, t.pts)
            var s = -(d * d) / (2 * SIGMA * SIGMA).toDouble()
            if (t.size > 0f && sizeInKeyboards > 0f) {
                val r = ln((sizeInKeyboards / t.size).toDouble())
                s -= r * r / (2 * SIZE_SIGMA * SIZE_SIGMA)
            }
            out.add(Cand(t.word, s, t))
        }
        out.sortByDescending { it.shapeScore }
        return out.take(n)
    }

    /**
     * Decodifica a frase inteira: cada traço tem seus candidatos; a probabilidade de cada palavra
     * depois das anteriores ([prior]) ajuda a desempatar e pode corrigir palavras já mostradas
     * ("eu acho quem" → "eu acho que"). Devolve a melhor sequência e as alternativas da posição
     * [focus] (por padrão a última), mantendo as outras palavras como estão.
     */
    fun decodePhrase(
        strokes: List<List<Cand>>,
        prior: (previous: List<String>, words: Collection<String>) -> Map<String, Float>,
        beam: Int = 6,
        focus: Int = strokes.lastIndex,
    ): Pair<List<String>, List<String>> {
        data class Hyp(val words: List<String>, val score: Double)
        var hyps = listOf(Hyp(emptyList(), 0.0))
        for (cands in strokes) {
            val next = ArrayList<Hyp>()
            for (h in hyps) {
                val pr = prior(h.words, cands.map { it.word })
                for (c in cands) {
                    val p = (pr[c.word] ?: 0f).coerceAtLeast(PRIOR_FLOOR)
                    next.add(Hyp(h.words + c.word, h.score + c.shapeScore + LM_WEIGHT * ln(p.toDouble())))
                }
            }
            next.sortByDescending { it.score }
            hyps = next.distinctBy { it.words }.take(beam)
        }
        val best = hyps.first().words
        val alts = strokes.getOrNull(focus)?.let { cands ->
            val pr = prior(best.take(focus), cands.map { it.word })
            cands.sortedByDescending { it.shapeScore + LM_WEIGHT * ln((pr[it.word] ?: 0f).coerceAtLeast(PRIOR_FLOOR).toDouble()) }
                .map { it.word }.distinct()
        } ?: emptyList()
        return best to alts
    }

    /**
     * Ordem de leitura dos traços, como numa página: da esquerda para a direita e, em linhas
     * de baixo, de novo da esquerda. Cada caixa é (centroX, centroY, altura). Devolve os índices
     * na ordem de leitura.
     */
    fun readingOrder(boxes: List<FloatArray>): List<Int> {
        class Line(var cy: Float, var h: Float, val items: ArrayList<Int>)
        val lines = ArrayList<Line>()
        for ((i, b) in boxes.withIndex()) {
            val line = lines.minByOrNull { abs(it.cy - b[1]) }
            if (line != null && abs(line.cy - b[1]) < max(line.h, b[2]) * 0.6f) {
                line.items.add(i)
                line.cy = (line.cy * (line.items.size - 1) + b[1]) / line.items.size
                line.h = max(line.h, b[2])
            } else lines.add(Line(b[1], b[2], arrayListOf(i)))
        }
        return lines.sortedBy { it.cy }.flatMap { l -> l.items.sortedBy { boxes[it][0] } }
    }

    /** Desvio do traço para a forma (em unidades do traço normalizado). */
    const val SIGMA = 0.09f
    private const val SIZE_SIGMA = 0.45
    private const val LM_WEIGHT = 0.35
    private const val PRIOR_FLOOR = 1e-4f

    /** Para testes: desvio entre dois traços (0 = iguais). */
    fun shapeDistance(a: List<FloatArray>, b: List<FloatArray>): Float = distance(normalize(a), normalize(b))
}
