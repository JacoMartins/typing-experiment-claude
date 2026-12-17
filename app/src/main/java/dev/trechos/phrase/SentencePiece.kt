package dev.trechos.phrase

import java.io.File
import java.text.Normalizer

/**
 * Tokenizador SentencePiece (unigram) do modelo de frases, sem dependências.
 *
 * Lê o `vocab.tsv` exportado pelo caderno: uma linha por id, "pedaço<TAB>pontuação".
 * Os ids depois dos pedaços do SentencePiece são extras (<extra_id_*>) e marcadores (<link>...).
 * Quebra o texto como o tokenizador do treino: NFKC, espaços viram "▁" no começo de cada
 * palavra, e cada palavra é dividida pela combinação de pedaços de maior pontuação (Viterbi).
 */
class SentencePiece(pieces: List<Pair<String, Float>>, val spSize: Int) {
    val size = pieces.size
    private val text = Array(size) { pieces[it].first }
    private val ids = HashMap<String, Int>(size * 2)
    private val scores = FloatArray(size) { pieces[it].second }
    private val maxLen: Int
    private val unkScore: Float

    init {
        var ml = 1
        var min = 0f
        for (i in 0 until spSize) {
            val p = text[i]
            if (i == PAD || i == EOS || i == UNK) continue
            ids.putIfAbsent(p, i)
            ml = maxOf(ml, p.codePointCount(0, p.length))
            min = minOf(min, scores[i])
        }
        maxLen = ml
        unkScore = min - 10f
    }

    fun piece(id: Int): String = if (id in 0 until size) text[id] else ""

    /** Ids do texto, terminando com </s> (como o tokenizador do treino). */
    fun encode(s: String): IntArray {
        val norm = Normalizer.normalize(s, Normalizer.Form.NFKC).trim().replace(Regex("\\s+"), " ")
        val out = ArrayList<Int>()
        if (norm.isNotEmpty()) for (word in norm.split(' ')) encodeWord("▁$word", out)
        out.add(EOS)
        return out.toIntArray()
    }

    private fun encodeWord(w: String, out: MutableList<Int>) {
        val cps = w.codePoints().toArray()
        val n = cps.size
        val best = FloatArray(n + 1) { Float.NEGATIVE_INFINITY }
        val from = IntArray(n + 1)
        val via = IntArray(n + 1)
        best[0] = 0f
        for (i in 0 until n) {
            if (best[i] == Float.NEGATIVE_INFINITY) continue
            val sb = StringBuilder()
            for (len in 1..minOf(maxLen, n - i)) {
                sb.appendCodePoint(cps[i + len - 1])
                val id = ids[sb.toString()] ?: continue
                val sc = best[i] + scores[id]
                if (sc > best[i + len]) { best[i + len] = sc; from[i + len] = i; via[i + len] = id }
            }
            // caractere que nenhum pedaço cobre: vira <unk>
            val sc = best[i] + unkScore
            if (sc > best[i + 1]) { best[i + 1] = sc; from[i + 1] = i; via[i + 1] = UNK }
        }
        val rev = ArrayList<Int>()
        var j = n
        while (j > 0) { rev.add(via[j]); j = from[j] }
        rev.reverse()
        for (id in rev) if (!(id == UNK && out.lastOrNull() == UNK)) out.add(id)   // <unk> seguidos viram um só
    }

    /** Texto dos ids, sem os especiais (<pad>, </s>, <unk>, <extra_id_*>). */
    fun decode(seq: IntArray): String {
        val sb = StringBuilder()
        for (id in seq) {
            if (id == PAD || id == EOS || id == UNK || id !in 0 until size) continue
            val p = text[id]
            if (id >= spSize) { if (p.startsWith("<extra_id_")) continue; sb.append(' ').append(p).append(' ') }
            else sb.append(p)
        }
        return sb.toString().replace('▁', ' ').replace(Regex(" +"), " ").trim()
    }

    companion object {
        const val PAD = 0
        const val EOS = 1
        const val UNK = 2

        fun load(f: File): SentencePiece {
            val list = ArrayList<Pair<String, Float>>(33_000)
            var spSize = -1
            f.bufferedReader().useLines { lines ->
                for (line in lines) {
                    // "pedaço<TAB>nota" ou, nos tokens extras, "token<TAB>0<TAB>extra"
                    val cols = line.split('\t')
                    val p = cols[0]
                    val sc = cols.getOrNull(1)?.toFloatOrNull() ?: 0f
                    // depois dos pedaços do SentencePiece vêm os <extra_id_*> e os marcadores (<link>...)
                    if (spSize < 0 && (p.startsWith("<extra_id_") || cols.getOrNull(2) == "extra")) spSize = list.size
                    list.add(p to sc)
                }
            }
            return SentencePiece(list, if (spSize < 0) list.size else spSize)
        }
    }
}
