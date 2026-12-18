package dev.trechos.phrase

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/**
 * O modelo de frases (T5 pequeno, exportado em ONNX pelo caderno) rodando no aparelho.
 * Recebe "frase: <o que você digitou> | contexto: <a mensagem que você responde>" e devolve
 * algumas frases completas prováveis (busca em feixe). Tudo local; nada sai do celular.
 *
 * Não é seguro para várias threads: use sempre da mesma fila.
 */
class PhraseModel(dir: File) : Closeable {
    private val env = OrtEnvironment.getEnvironment()
    private val opts = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(2)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
    }
    private val encoder = env.createSession(File(dir, "encoder_model.onnx").path, opts)
    private val decoder = env.createSession(File(dir, "decoder_model.onnx").path, opts)
    val sp = SentencePiece.load(File(dir, "vocab.tsv"))
    private val features = File(dir, FEATURES).let { f -> if (f.isFile) f.readLines().map { it.trim() }.toSet() else emptySet() }
    /** Treinado com as palavras da barra na entrada ("| barra: a b c")? */
    val usesBar = "barra" in features
    /** Treinado com as últimas mensagens da conversa ("a / b / c") como contexto, em vez de só a última? */
    val usesConversation = "conversa" in features

    class Encoded(val hidden: FloatArray, val len: Int, val dim: Int)

    fun encode(ids: IntArray): Encoded {
        val n = ids.size
        OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(n) { ids[it].toLong() }), longArrayOf(1, n.toLong())).use { inp ->
            OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(n) { 1L }), longArrayOf(1, n.toLong())).use { mask ->
                encoder.run(mapOf("input_ids" to inp, "attention_mask" to mask)).use { r ->
                    val t = r[0] as OnnxTensor
                    val shape = t.info.shape
                    val buf = t.floatBuffer
                    val arr = FloatArray(buf.remaining()); buf.get(arr)
                    return Encoded(arr, n, shape[2].toInt())
                }
            }
        }
    }

    /** Logits da ÚLTIMA posição de cada sequência (todas do mesmo tamanho). */
    fun nextLogits(enc: Encoded, seqs: List<IntArray>): Array<FloatArray> {
        val b = seqs.size
        val t = seqs[0].size
        val ids = LongArray(b * t) { seqs[it / t][it % t].toLong() }
        val hidden = FloatArray(b * enc.hidden.size)
        for (i in 0 until b) System.arraycopy(enc.hidden, 0, hidden, i * enc.hidden.size, enc.hidden.size)
        OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(b.toLong(), t.toLong())).use { inp ->
            OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(b * enc.len) { 1L }), longArrayOf(b.toLong(), enc.len.toLong())).use { mask ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(hidden), longArrayOf(b.toLong(), enc.len.toLong(), enc.dim.toLong())).use { hs ->
                    decoder.run(mapOf("input_ids" to inp, "encoder_attention_mask" to mask, "encoder_hidden_states" to hs),
                        setOf("logits")).use { r ->
                        val lt = r[0] as OnnxTensor
                        val v = lt.info.shape[2].toInt()
                        val buf = lt.floatBuffer
                        return Array(b) { i ->
                            val out = FloatArray(v)
                            buf.position(((i * t) + (t - 1)) * v)
                            buf.get(out)
                            out
                        }
                    }
                }
            }
        }
    }

    class Hyp(val ids: IntArray, val score: Float, val words: Int = 0)

    /** Pedaços que começam palavra ("▁casa") e marcadores: para contar palavras sem decodificar. */
    private val startsWord = BooleanArray(sp.size) { sp.piece(it).startsWith("▁") || it >= sp.spSize }

    /**
     * Busca em feixe. Devolve até [returns] frases, da mais provável para a menos.
     * [stop] é consultado a cada passo: se virar true (o usuário já digitou outra coisa), para.
     * [minWords]: a frase não pode terminar antes de ter tantas palavras (o fim fica proibido até lá).
     */
    fun generate(input: String, beams: Int = 4, returns: Int = 4, maxNew: Int = 16, minWords: Int = 0,
                 stop: () -> Boolean = { false }): List<String> {
        val enc = encode(sp.encode(input))
        var live = listOf(Hyp(intArrayOf(SentencePiece.PAD), 0f))
        val done = ArrayList<Pair<Hyp, Float>>()
        fun norm(h: Hyp) = h.score / (h.ids.size - 1).coerceAtLeast(1).toFloat().pow(LENGTH_PENALTY)
        for (step in 0 until maxNew) {
            if (stop()) return emptyList()
            val logits = nextLogits(enc, live.map { it.ids })
            val cands = ArrayList<Hyp>()
            for ((bi, h) in live.withIndex()) {
                val lp = logSoftmax(logits[bi], sp.size)
                if (h.words < minWords) lp[SentencePiece.EOS] = Float.NEGATIVE_INFINITY
                // os 2×beams melhores tokens desta hipótese
                val top = topK(lp, beams * 2)
                for (tok in top) {
                    if (lp[tok] == Float.NEGATIVE_INFINITY) continue
                    cands.add(Hyp(h.ids + tok, h.score + lp[tok], h.words + if (startsWord[tok]) 1 else 0))
                }
            }
            cands.sortByDescending { it.score }
            val next = ArrayList<Hyp>()
            for (c in cands) {
                if (c.ids.last() == SentencePiece.EOS) { if (done.size < beams * 3) done.add(c to norm(c)) }
                else if (next.size < beams) next.add(c)
                if (next.size >= beams) break
            }
            live = next
            if (live.isEmpty()) break
            // para quando nenhuma hipótese viva consegue mais passar as terminadas
            if (done.size >= returns) {
                val worst = done.map { it.second }.sortedDescending()[returns - 1]
                if (norm(live[0]) < worst) break
            }
        }
        for (h in live) done.add(h to norm(h))
        return done.sortedByDescending { it.second }
            .map { sp.decode(it.first.ids) }
            .filter { it.isNotBlank() }
            .distinct()
            .take(returns)
    }

    private fun logSoftmax(x: FloatArray, valid: Int): FloatArray {
        var max = Float.NEGATIVE_INFINITY
        for (i in 0 until valid) if (x[i] > max) max = x[i]
        var sum = 0.0
        for (i in 0 until valid) sum += exp((x[i] - max).toDouble())
        val lse = max + ln(sum).toFloat()
        val out = FloatArray(x.size) { Float.NEGATIVE_INFINITY }
        for (i in 0 until valid) out[i] = x[i] - lse
        // nunca gerar <pad> nem <unk>
        out[SentencePiece.PAD] = Float.NEGATIVE_INFINITY
        out[SentencePiece.UNK] = Float.NEGATIVE_INFINITY
        return out
    }

    private fun topK(x: FloatArray, k: Int): IntArray {
        val idx = IntArray(k) { -1 }
        val v = FloatArray(k) { Float.NEGATIVE_INFINITY }
        for (i in x.indices) {
            val s = x[i]
            if (s <= v[k - 1]) continue
            var j = k - 1
            while (j > 0 && v[j - 1] < s) { v[j] = v[j - 1]; idx[j] = idx[j - 1]; j-- }
            v[j] = s; idx[j] = i
        }
        return idx.filter { it >= 0 }.toIntArray()
    }

    override fun close() {
        try { encoder.close() } catch (_: Exception) {}
        try { decoder.close() } catch (_: Exception) {}
        try { opts.close() } catch (_: Exception) {}
    }

    companion object {
        const val LENGTH_PENALTY = 1.0f
        val FILES = listOf("encoder_model.onnx", "decoder_model.onnx", "vocab.tsv")
        /** Opcional: o que o modelo sabe usar além do básico (uma palavra por linha, ex.: "barra"). */
        const val FEATURES = "recursos.txt"
        fun isInstalled(dir: File) = FILES.all { File(dir, it).isFile }
    }
}
