package dev.trechos.predict

import java.text.Normalizer
import kotlin.math.hypot
import kotlin.math.ln

/**
 * Motor de previsão sem dependências do Android.
 *
 * Combina três fontes:
 *  - memória pessoal ([UserStore]): o que VOCÊ escreveu depois das mesmas
 *    3, 2 ou 1 palavras anteriores (backoff), com peso maior para o recente;
 *  - vocabulário geral (listas de frequência + bigramas de um corpus pequeno);
 *  - n-gramas de caracteres: cobre palavras que não estão no vocabulário.
 * Por cima, um cache da conversa dá um bônus às palavras já usadas no texto atual.
 *
 * Tudo é calculado como probabilidade de PALAVRAS; os trechos (tokens) da grade
 * saem daí, somando a probabilidade das palavras que começam com cada trecho.
 *
 * Cada idioma tem o SEU Predictor (vocabulário e modelo de letras separados);
 * a memória pessoal ([userStore]) é compartilhada entre eles.
 */
class Predictor(val language: String = "pt") {

    private class Node {
        var total = 0f
        val next = HashMap<Char, Float>(8)
    }

    private val maxCtx = 4
    private val charNodes = HashMap<String, Node>(200_000)

    /** Memória pessoal. Sem ela, o motor usa só o vocabulário geral. */
    var userStore: UserStore? = null

    /**
     * Palavras do documento que está sendo editado (texto antes E depois do cursor),
     * com quantas vezes aparecem. Só fica em memória; nunca é salvo.
     */
    @Volatile var documentWords: Map<String, Int> = emptyMap()
        set(v) {
            if (v === field) return   // mesmo documento: nada a recalcular
            field = v
            // prepara UMA vez (não a cada tecla): forma sem acento, ordenado por frequência
            docEntries = v.entries.sortedByDescending { it.value }.map { DocWord(it.key, strip(it.key), it.value) }
        }

    private class DocWord(val word: String, val stripped: String, val count: Int)
    @Volatile private var docEntries: List<DocWord> = emptyList()

    private val freq = HashMap<String, Float>(60_000)
    /** Palavras que só existem porque o usuário as escreveu (fora do vocabulário geral). */
    private val userOnly = HashSet<String>()
    private val bigrams = HashMap<String, HashMap<String, Float>>()

    // Índices reconstruídos sob demanda quando entram palavras novas.
    private var dirty = true
    private var byStripped: Array<String> = emptyArray()   // ordenado por forma sem acento
    private var strippedKeys: Array<String> = emptyArray()
    private var topWords: List<String> = emptyList()

    // ------------------------------------------------------------------ treino

    /** Linhas no formato "palavra<TAB>contagem". */
    fun loadWordList(lines: Sequence<String>, weight: Float) {
        for (line in lines) {
            val tab = line.indexOf('\t')
            if (tab <= 0) continue
            val w = line.substring(0, tab).lowercase()
            val c = line.substring(tab + 1).trim().toFloatOrNull() ?: continue
            addWord(w, c * weight)
        }
    }

    /** Texto corrido: alimenta bigramas, vocabulário e modelo de caracteres. */
    fun learnText(text: String, weight: Float) {
        for (sentence in text.split('.', '!', '?', '\n')) {
            var prev = START
            for (w in WORD.findAll(sentence.lowercase())) {
                learnPair(prev, w.value, weight)
                prev = w.value
            }
        }
    }

    /** Registra uma palavra escrita depois de [prev] (ou de [START]). */
    fun learnPair(prev: String, word: String, weight: Float) {
        val w = word.lowercase()
        if (w.isEmpty() || !w.all { it.isLetter() }) return
        addWord(w, weight * WORD_WEIGHT)
        val m = bigrams.getOrPut(prev.lowercase()) { HashMap() }
        m[w] = (m[w] ?: 0f) + weight
        // contexto entre palavras para o modelo de caracteres
        if (prev != START) trainChars(" ${prev.takeLast(maxCtx)} $w ", weight * WORD_WEIGHT, from = prev.takeLast(maxCtx).length + 2)
    }

    /**
     * Aprende com o texto que acabou de ganhar um separador (espaço, pontuação):
     * a última palavra concluída e as até 3 palavras antes dela.
     */
    fun learnCompleted(text: String, weight: Float) {
        val t = text.lowercase()
        // exatamente um separador depois da palavra (evita aprender duas vezes com "  ")
        if (t.length < 2 || t.last().isLetter() || !t[t.length - 2].isLetter()) return
        val ctx = parse(t.substring(0, t.length - 1))
        val word = ctx.prefix
        if (word.isEmpty()) return
        if (!freq.containsKey(word)) {
            // Palavra nova. Erro de digitação de uma palavra conhecida ("impressao", "intimacap")
            // nunca entra; o resto só entra depois de aparecer de novo (erros raramente se repetem).
            if (looksLikeTypo(word)) return
            val store = userStore
            if (store != null) {
                store.learnExact(pendingKey(language), word)
                if (store.count(pendingKey(language), word) < PROMOTE_AT) return
            }
            userOnly.add(word)
        }
        addWord(word, weight * WORD_WEIGHT)
        userStore?.learn(ctx.history, word)
        // vocabulário pessoal POR IDIOMA: na próxima carga, a palavra volta só para este idioma
        userStore?.learnExact(vocabKey(language), word)
    }

    /** Coloca no vocabulário uma palavra da memória pessoal (na carga do teclado). */
    fun addUserWord(word: String, count: Float, weight: Float) {
        if (word.isEmpty() || !word.all { it.isLetter() }) return
        if (!freq.containsKey(word)) userOnly.add(word)
        addWord(word, count * weight * WORD_WEIGHT)
    }

    /**
     * Quanto [words], escritas depois de [textBefore], combinam com o que VOCÊ costuma escrever
     * (memória pessoal: as mesmas palavras depois das mesmas 3, 2 ou 1 anteriores). 0 = nada a ver.
     * Usado para reordenar as frases do modelo. Sem acento e sem pontuação na comparação.
     */
    fun personalFit(textBefore: String, words: List<String>): Float {
        val store = userStore ?: return 0f
        val h = parse(textBefore).history.toMutableList()
        var score = 0f
        for ((i, raw) in words.take(4).withIndex()) {
            val w = raw.lowercase().filter { it.isLetter() }
            if (w.isEmpty()) continue
            val sw = strip(w)
            var best = 0f
            for (k in minOf(UserStore.MAX_ORDER, h.size) downTo 1) {
                val c = store.followers(h.takeLast(k).joinToString(" "), 200)
                    .entries.filter { strip(it.key) == sw }.sumOf { it.value.toDouble() }.toFloat()
                if (c > 0f) { best = c * k; break }   // contexto mais longo vale mais
            }
            score += ln(1f + best) / (1 + i)          // as primeiras palavras pesam mais
            h.add(w)
        }
        return score
    }

    /** A palavra está no vocabulário (geral ou já aprendida). */
    fun isKnown(word: String) = freq.containsKey(word)

    /**
     * Parece um erro de digitação de uma palavra do vocabulário GERAL: a mesma palavra sem
     * (ou com outro) acento, ou a 1 erro dela: tecla vizinha, letras invertidas, letra a mais
     * ou a menos. Só faz sentido para palavras que não estão no vocabulário geral.
     */
    fun looksLikeTypo(word: String): Boolean {
        rebuildIfDirty()
        val s = strip(word.lowercase())
        if (isBaseStripped(s, except = word)) return true
        if (s.length < 4) return false
        val variants = LinkedHashSet<String>()
        for (i in s.indices) {
            NEIGHBORS[s[i]]?.forEach { c -> variants.add(s.substring(0, i) + c + s.substring(i + 1)) }
            if (i < s.length - 1) variants.add(s.substring(0, i) + s[i + 1] + s[i] + s.substring(i + 2))
            variants.add(s.removeRange(i, i + 1))
        }
        for (i in 1 until s.length) for (c in 'a'..'z') variants.add(s.substring(0, i) + c + s.substring(i))
        variants.remove(s)
        return variants.any { it.length >= 3 && isBaseStripped(it, except = null) }
    }

    private fun isBaseStripped(stripped: String, except: String?): Boolean {
        var i = lowerBound(strippedKeys, stripped)
        while (i < strippedKeys.size && strippedKeys[i] == stripped) {
            val w = byStripped[i]
            if (w != except && w !in userOnly) return true
            i++
        }
        return false
    }

    private fun addWord(w: String, c: Float) {
        if (w.isEmpty()) return
        val old = freq[w]
        if (old == null) dirty = true
        freq[w] = (old ?: 0f) + c
        trainChars(" $w ", c, from = 1)
    }

    private fun trainChars(seq: String, c: Float, from: Int) {
        for (i in from until seq.length) {
            val ch = seq[i]
            for (k in 0..maxCtx) {
                if (i - k < 0) break
                val ctx = seq.substring(i - k, i)
                val n = charNodes.getOrPut(ctx) { Node() }
                n.total += c
                n.next[ch] = (n.next[ch] ?: 0f) + c
            }
        }
    }

    // --------------------------------------------------------------- consulta

    /**
     * O que o motor enxerga do texto:
     *  - [prefix]: o pedaço da palavra que está sendo escrita;
     *  - [history]: as até 3 palavras anteriores na mesma frase ([START] marca o começo da frase);
     *  - [cache]: quantas vezes cada palavra já apareceu no texto atual.
     */
    data class Context(
        val prev: String,
        val prefix: String,
        val history: List<String> = listOf(prev),
        val cache: Map<String, Int> = emptyMap(),
    )

    fun parse(textBefore: String): Context {
        val t = textBefore.lowercase()
        var i = t.length
        while (i > 0 && t[i - 1].isLetter()) i--
        val prefix = t.substring(i)
        val body = t.substring(0, i)

        // janela fixa: só as 3 últimas palavras da frase atual
        val sentence = body.substring(body.indexOfLast { it in ".!?\n" } + 1)
        val words = WORD.findAll(sentence.takeLast(200)).map { it.value }.toList()
        var history = words.takeLast(UserStore.MAX_ORDER)
        if (words.size < UserStore.MAX_ORDER) history = (listOf(START) + history).takeLast(UserStore.MAX_ORDER)

        // cache da conversa: palavras usadas no texto recente
        val cache = WORD.findAll(body.takeLast(CACHE_CHARS)).map { it.value }.toList()
            .takeLast(CACHE_WORDS).groupingBy { it }.eachCount()

        return Context(history.lastOrNull() ?: START, prefix, history, cache)
    }

    /**
     * [fixes]: para tokens que vêm de uma palavra acentuada que você digitou sem acento,
     * como o começo já digitado deve ficar ("informaca" -> "informaçã"). Ao escolher o token,
     * o teclado corrige o começo e acrescenta o token.
     */
    data class Prediction(val pieces: List<String>, val letters: List<String>, val fixes: Map<String, String> = emptyMap())

    /**
     * Trechos para a grade (2+ caracteres; os que fecham palavra terminam em espaço)
     * e as letras soltas mais prováveis, para a barra de letras.
     */
    fun predict(textBefore: String, nPieces: Int = 18, alphabet: String = "abcdefghijklmnopqrstuvwxyz"): Prediction {
        val mixed = mixedDistribution(textBefore)
        val multi = mixed.filterKeys { it.length >= 2 || it == " " }
        val pieces = rank(if (multi.isEmpty()) mixed else multi, nPieces)

        // Letras complementam a grade: quanto da chance de cada letra os trechos
        // visíveis (primeira página) já cobrem? A faixa prioriza o que sobra.
        // Letras sem chance nenhuma vão para o fim, na ordem da frequência geral.
        val visible = pieces.take(9)
        val base = charNodes[""]
        val letters = alphabet.map { it.toString() }.map { l ->
            val p = mixed[l] ?: 0f
            val covered = visible
                .filter { t -> t.startsWith(l) && visible.none { u -> u != t && t.startsWith(u) } }
                .sumOf { t -> (mixed[t] ?: 0f).toDouble() }.toFloat()
            val general = base?.let { (it.next[l[0]] ?: 0f) / it.total } ?: 0f
            l to (p - 0.8f * minOf(covered, p) + 1e-4f * general)
        }.sortedByDescending { it.second }.map { it.first }
        return Prediction(pieces, letters, pieces.mapNotNull { pc -> fixes[pc]?.let { pc to it } }.toMap())
    }

    /**
     * Aprende com a escolha de um token (ou letra) na grade: "neste ponto da palavra,
     * você escolheu este pedaço". Da próxima vez, esse pedaço sobe na grade.
     */
    fun learnPiece(textBefore: String, piece: String) {
        val p = piece.lowercase()
        if (p.isEmpty()) return
        userStore?.learnExact(pieceKey(parse(textBefore)), p)
    }

    /**
     * Aprende com um ERRO: o token foi escolhido e apagado logo em seguida (o "apaga e volta").
     * Neste mesmo ponto da palavra, ele perde força nas próximas vezes; quanto mais vezes
     * isso acontecer, mais ele cai.
     */
    fun learnRejection(textBefore: String, piece: String) {
        val p = piece.lowercase()
        if (p.isEmpty()) return
        userStore?.learnExact(REJECT_MARK + pieceKey(parse(textBefore)), p)
    }

    /** No começo da palavra, a escolha depende da palavra anterior; no meio, do pedaço já escrito. */
    private fun pieceKey(ctx: Context) =
        if (ctx.prefix.isEmpty()) "$PIECE_MARK${ctx.prev}|" else "$PIECE_MARK|${ctx.prefix}"

    /** Até [n] trechos prováveis para continuar o texto (em minúsculas). */
    fun pieces(textBefore: String, n: Int = 18): List<String> = rank(mixedDistribution(textBefore), n)

    // correções de acento da última previsão (só usado na fila de segundo plano)
    private val fixes = HashMap<String, String>()

    private fun mixedDistribution(textBefore: String): Map<String, Float> {
        val ctx = parse(textBefore)
        fixes.clear()
        val pw = wordPieceDistribution(ctx, recordFixes = true)
        val pc = charPieceDistribution(normalize(textBefore).takeLast(maxCtx))

        val alpha = if (pw.isEmpty()) 0f else 0.8f
        val mixed = HashMap<String, Float>()
        for ((s, p) in pw) mixed[s] = alpha * p
        for ((s, p) in pc) mixed[s] = (mixed[s] ?: 0f) + (1 - alpha) * p

        // Escolhas que você fez neste ponto (ganham peso) MENOS as que você apagou logo depois:
        // uma escolha desfeita não é preferência. O que sobra de rejeição vira penalidade.
        val rejected = userStore?.followers(REJECT_MARK + pieceKey(ctx), 60).orEmpty()
        val chosen = userStore?.followers(pieceKey(ctx), 60).orEmpty()
            .mapValues { (s, c) -> c - (rejected[s] ?: 0f) }
            .filterValues { it > 0f }
        val total = chosen.values.sum()
        if (total > 0f) {
            val beta = total / (total + 2f) * 0.5f
            for (k in mixed.keys.toList()) mixed[k] = (1 - beta) * mixed[k]!!
            for ((s, c) in chosen) mixed[s] = (mixed[s] ?: 0f) + beta * c / total
        }
        for ((s, c) in rejected) mixed[s]?.let { mixed[s] = it / (1f + REJECT_STRENGTH * c) }
        return mixed
    }

    private fun rank(mixed: Map<String, Float>, n: Int): List<String> {
        val ranked = mixed.entries
            .filter { it.value > 0f }
            .sortedByDescending { it.value * gain(it.key) }

        val chosen = ArrayList<String>(n)
        for ((s, p) in ranked) {
            // Se um trecho mais longo já escolhido cobre quase toda a massa deste, ele é redundante.
            val redundant = chosen.any { it.length > s.length && it.startsWith(s) && (mixed[it] ?: 0f) > 0.55f * p }
            if (redundant) continue
            chosen.add(s)
            if (chosen.size >= n) break
        }
        return chosen
    }

    /**
     * Até [n] palavras completas para a palavra atual (ou a próxima).
     * Com 3+ letras digitadas, também considera que você pode ter errado UMA letra
     * (vizinha no teclado, letra a mais, a menos ou duas invertidas): a palavra
     * corrigida entra como sugestão, sem nunca corrigir sozinha.
     */
    fun completions(textBefore: String, n: Int = 3): List<String> {
        val ctx = parse(textBefore)
        val exact = wordCandidates(ctx, accentInsensitive = true)
            .filter { it.key != ctx.prefix }
            .entries.sortedByDescending { it.value }.map { it.key }
        if (ctx.prefix.length < 3) return exact.take(n)

        val fuzzy = fuzzyCandidates(strip(ctx.prefix)).filter { it !in exact && it != ctx.prefix }
        if (fuzzy.isEmpty()) return exact.take(n)
        // uma correção só passa à frente de uma palavra "exata" se for MUITO mais comum que ela
        fun raw(w: String) = freq[w] ?: 0f
        val merged = ArrayList<String>(n)
        var ei = 0
        var fi = 0
        while (merged.size < n && (ei < exact.size || fi < fuzzy.size)) {
            val e = exact.getOrNull(ei)
            val f = fuzzy.getOrNull(fi)
            val takeFuzzy = e == null || (f != null && raw(f) * FUZZY_PENALTY > raw(e))
            if (takeFuzzy && f != null) { merged.add(f); fi++ } else if (e != null) { merged.add(e); ei++ } else break
        }
        return merged
    }

    /**
     * Palavras (com frequência) cujo começo tem o mesmo tamanho de [typed] e difere dele por
     * uma tecla vizinha ou por duas letras invertidas: o erro de toque mais comum.
     */
    private fun sameLengthTypos(typed: String): Map<String, Float> {
        rebuildIfDirty()
        val variants = LinkedHashSet<String>()
        for (i in typed.indices) {
            NEIGHBORS[typed[i]]?.forEach { c -> variants.add(typed.substring(0, i) + c + typed.substring(i + 1)) }
            if (i < typed.length - 1) variants.add(typed.substring(0, i) + typed[i + 1] + typed[i] + typed.substring(i + 2))
        }
        variants.remove(typed)
        val out = HashMap<String, Float>()
        for (v in variants) {
            var i = lowerBound(strippedKeys, v)
            var scanned = 0
            while (i < strippedKeys.size && strippedKeys[i].startsWith(v) && scanned < FUZZY_SCAN) {
                val w = byStripped[i]
                out[w] = freq[w] ?: 0f
                i++; scanned++
            }
        }
        return out.filterValues { it > 0f }
    }

    /** Palavras cujo começo está a 1 erro de digitação de [typed] (sem acento), das mais comuns. */
    private fun fuzzyCandidates(typed: String): List<String> {
        rebuildIfDirty()
        val variants = LinkedHashSet<String>()
        for (i in typed.indices) {
            // letra trocada por uma vizinha no teclado
            NEIGHBORS[typed[i]]?.forEach { c -> variants.add(typed.substring(0, i) + c + typed.substring(i + 1)) }
            // letra a mais (apaga uma)
            if (typed.length > 3) variants.add(typed.removeRange(i, i + 1))
            // duas letras invertidas
            if (i < typed.length - 1) variants.add(typed.substring(0, i) + typed[i + 1] + typed[i] + typed.substring(i + 2))
        }
        // letra faltando (insere uma letra no meio; no fim seria só continuar a palavra)
        for (i in 1 until typed.length) for (c in 'a'..'z') variants.add(typed.substring(0, i) + c + typed.substring(i))
        variants.remove(typed)

        val best = HashMap<String, Float>()
        for (v in variants) {
            var i = lowerBound(strippedKeys, v)
            var scanned = 0
            while (i < strippedKeys.size && strippedKeys[i].startsWith(v) && scanned < FUZZY_SCAN) {
                val w = byStripped[i]
                val f = freq[w] ?: 0f
                if (f > (best[w] ?: 0f)) best[w] = f
                i++; scanned++
            }
        }
        return best.entries.sortedByDescending { it.value }.take(3).map { it.key }
    }

    // ------------------------------------------------------------ internos

    private fun gain(s: String): Float = if (s == " ") 2f else lengthGain(s.length)

    private fun lengthGain(len: Int): Float = when (len) {
        1 -> 1f
        2 -> 2f
        3 -> 2.8f
        4 -> 3.4f
        in 5..7 -> 3.8f
        else -> 4.6f   // palavra inteira longa: economiza muitos toques
    }

    // ------------------------------------------------------- gesto (swipe de palavras)

    /**
     * Caminho de uma palavra para o decodificador de gestos: as letras que o dedo percorre.
     * [abbr] = forma abreviada (o "esqueleto": primeira letra + consoantes, ou abreviação de chat).
     */
    private class GestureEntry(val word: String, val letters: String, val abbr: Boolean)

    /** Caminhos indexados por (primeira letra, última letra) do traço, para o decodificador de gestos. */
    private var byEnds: Map<String, List<GestureEntry>> = emptyMap()

    /**
     * Swipe abreviado: além da palavra inteira, aceita o esqueleto dela ("prcs" → preciso,
     * "cmptdr" → computador) e abreviações comuns de chat ("vc", "pq", "tbm"). O modelo de
     * linguagem decide entre as palavras que têm o mesmo esqueleto.
     */
    @Volatile var abbreviations = true

    /**
     * Decodifica um gesto de palavra (swipe), no estilo SHARK/ShapeWriter (Zhai & Kristensson):
     *  1. o traço do dedo é reamostrado em [GESTURE_POINTS] pontos igualmente espaçados;
     *  2. cada palavra candidata vira um "traço ideal" ligando os centros das suas teclas;
     *  3. a distância média entre os dois traços (em larguras de tecla) diz o quanto o
     *     desenho bate com a palavra (canal de localização);
     *  4. a probabilidade do modelo (contexto, memória pessoal, documento) desempata.
     * Só entram palavras cuja primeira/última letra estão perto do começo/fim do traço.
     *
     * [path]: pontos do traço; [keys]: centro de cada tecla (mesmas coordenadas); [keyW]: largura de tecla.
     */
    fun decodeGesture(path: List<FloatArray>, keys: Map<Char, FloatArray>, keyW: Float, textBefore: String, n: Int = 4): List<String> {
        rebuildIfDirty()
        if (path.size < 2 || keys.isEmpty()) return emptyList()
        val user = resample(path, GESTURE_POINTS)
        val userLen = pathLength(path)
        fun near(p: FloatArray, r: Float) = keys.filter { (_, c) -> hypot(c[0] - p[0], c[1] - p[1]) <= r * keyW }.keys
        val starts = near(path.first(), 1.3f)
        val ends = near(path.last(), 1.3f)
        if (starts.isEmpty() || ends.isEmpty()) return emptyList()

        // prior do modelo de linguagem para a próxima palavra (sem prefixo)
        val ctx = parse(textBefore).copy(prefix = "")
        val lm = wordCandidates(ctx, accentInsensitive = true)
        val totalFreq = freq.values.sum().coerceAtLeast(1f)

        val scored = ArrayList<Pair<String, Double>>()
        for (a in starts) for (b in ends) {
            for (e in byEnds["$a$b"] ?: continue) {
                if (e.abbr && !abbreviations) continue
                val w = e.word
                val letters = e.letters
                val tpl = ArrayList<FloatArray>(letters.length)
                var ok = true
                for (ch in letters) {
                    val c = keys[ch] ?: run { ok = false; null } ?: break
                    if (tpl.isEmpty() || tpl.last() !== c) tpl.add(c)   // letras repetidas ("ss") = um ponto
                }
                if (!ok || tpl.isEmpty()) continue
                if (tpl.size == 1) tpl.add(tpl[0])
                val tplLen = pathLength(tpl)
                // comprimentos muito diferentes: não é essa palavra
                if (tplLen > 0f && (userLen / tplLen < 0.45f || userLen / tplLen > 2.6f)) continue
                val t = resample(tpl, GESTURE_POINTS)
                var d = 0f
                for (i in 0 until GESTURE_POINTS) d += hypot(t[i][0] - user[i][0], t[i][1] - user[i][1])
                val dist = d / GESTURE_POINTS / keyW
                val prior = lm[w] ?: (0.3f * (freq[w] ?: 0f) / totalFreq)
                val score = -(dist * dist) / (2 * GESTURE_SIGMA * GESTURE_SIGMA) + GESTURE_LM_WEIGHT * ln(prior.toDouble() + 1e-12) -
                    (if (e.abbr) ABBR_PENALTY else 0.0)
                scored.add(w to score)
            }
        }
        // a mesma palavra pode vir pelo caminho inteiro e pelo abreviado: fica a melhor leitura
        return scored.sortedByDescending { it.second }.map { it.first }.distinct().take(n)
    }

    private fun pathLength(p: List<FloatArray>): Float {
        var len = 0f
        for (i in 1 until p.size) len += hypot(p[i][0] - p[i - 1][0], p[i][1] - p[i - 1][1])
        return len
    }

    /** Reamostra o traço em [n] pontos igualmente espaçados ao longo do caminho. */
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
                out.add(q)
                prev = q
                acc = 0f
            } else {
                acc += seg
                prev = cur
                i++
            }
        }
        while (out.size < n) out.add(p.last())
        return out
    }

    /**
     * Probabilidade de cada palavra de [words] vir logo depois de [textBefore]
     * (contexto, memória pessoal, documento), para os glifos desempatarem formas parecidas.
     */
    fun wordPriors(textBefore: String, words: Collection<String>): Map<String, Float> {
        rebuildIfDirty()
        val ctx = parse(textBefore).copy(prefix = "")
        val lm = wordCandidates(ctx, accentInsensitive = true)
        val totalFreq = freq.values.sum().coerceAtLeast(1f)
        return words.associateWith { w -> lm[w] ?: (0.3f * (freq[w] ?: 0f) / totalFreq) }
    }

    /** As [n] palavras mais frequentes do vocabulário (para os modelos de forma dos glifos). */
    fun topVocabulary(n: Int): List<String> {
        rebuildIfDirty()
        return freq.entries.sortedByDescending { it.value }.take(n).map { it.key }
    }

    /** Monta os índices de busca já na carga, para a primeira consulta não travar. */
    fun warmUp() = rebuildIfDirty()

    /**
     * P(palavra | prefixo, contexto) para as palavras candidatas.
     *
     * 1. Memória pessoal com backoff: procura o que você escreveu depois das últimas
     *    3 palavras; depois de 2; depois de 1. Os níveis mais específicos pesam mais.
     * 2. Vocabulário geral: frequência da palavra + bigramas do corpus.
     * 3. A confiança na memória pessoal cresce com quantas vezes o contexto já foi visto.
     * 4. Cache da conversa: pequeno bônus para palavras já usadas neste texto.
     */
    private fun wordCandidates(ctx: Context, accentInsensitive: Boolean): Map<String, Float> {
        rebuildIfDirty()
        val strippedPrefix = strip(ctx.prefix)
        fun matches(w: String) = ctx.prefix.isEmpty() ||
            (if (accentInsensitive) strip(w).startsWith(strippedPrefix) else w.startsWith(ctx.prefix))

        val cands = HashSet<String>()
        val follow = bigrams[ctx.prev]
        if (ctx.prefix.isEmpty()) {
            cands.addAll(topWords)
            follow?.keys?.let { cands.addAll(it) }
        } else {
            var i = lowerBound(strippedKeys, strippedPrefix)
            var count = 0
            while (i < strippedKeys.size && strippedKeys[i].startsWith(strippedPrefix) && count < 20_000) {
                val w = byStripped[i]
                if (matches(w)) cands.add(w)
                i++; count++
            }
        }

        // memória pessoal: um mapa por nível de contexto (3, 2, 1 palavras)
        val levels = ArrayList<Pair<Int, Map<String, Float>>>()
        userStore?.let { store ->
            for (k in ctx.history.size downTo 1) {
                val m = store.followers(ctx.history.takeLast(k).joinToString(" ")).filterKeys { matches(it) }
                if (m.isNotEmpty()) { levels.add(k to m); cands.addAll(m.keys) }
            }
        }
        // contexto do documento: o texto recente + o documento inteiro (nomes, termos do assunto).
        // Palavras da própria janela quase nunca se repetem logo em seguida: ficam sem bônus.
        // A comparação ignora acentos: "Aná" encontra "Anaxágoras".
        fun matchesLoose(w: String) = ctx.prefix.isEmpty() || strip(w).startsWith(strippedPrefix)
        val cache = HashMap<String, Int>()
        for ((w, c) in ctx.cache) if (matchesLoose(w)) cache[w] = c
        if (ctx.prefix.isEmpty()) {
            // começo de palavra: só as palavras mais frequentes do documento (barato)
            for (d in docEntries.take(DOC_WORDS_AT_START)) cache[d.word] = (cache[d.word] ?: 0) + d.count
        } else {
            for (d in docEntries) if (d.stripped.startsWith(strippedPrefix)) cache[d.word] = (cache[d.word] ?: 0) + d.count
        }
        cache.keys.retainAll { it != ctx.prefix && it !in ctx.history && it.length > ctx.prefix.length }
        cands.addAll(cache.keys)
        if (cands.isEmpty()) return emptyMap()

        // geral
        var uniSum = 0f
        var biSum = 0f
        for (w in cands) {
            uniSum += freq[w] ?: 0f
            biSum += follow?.get(w) ?: 0f
        }
        val lambda = if (biSum > 0f) 0.4f else 0f

        // pessoal: mistura os níveis, normalizando os pesos dos níveis que existem
        val levelWeight = levels.sumOf { ORDER_WEIGHT[it.first].toDouble() }.toFloat()
        val levelTotals = levels.map { (_, m) -> m.values.sum() }
        val confidence = levels.firstOrNull()?.let { (k, _) ->
            val total = levelTotals[0]
            total / (total + 1.5f) * (0.55f + 0.1f * k)
        } ?: 0f

        val cacheSum = cache.values.sum().toFloat()

        val out = HashMap<String, Float>(cands.size)
        for (w in cands) {
            val uni = if (uniSum > 0f) (freq[w] ?: 0f) / uniSum else 0f
            val bi = if (biSum > 0f) (follow?.get(w) ?: 0f) / biSum else 0f
            val general = lambda * bi + (1 - lambda) * uni
            var personal = 0f
            levels.forEachIndexed { idx, (k, m) ->
                personal += ORDER_WEIGHT[k] / levelWeight * ((m[w] ?: 0f) / levelTotals[idx])
            }
            var p = confidence * personal + (1 - confidence) * general
            // no meio de uma palavra, uma palavra do documento que bate com o começo é muito provável
            val cw = if (ctx.prefix.isEmpty()) CACHE_WEIGHT else CACHE_WEIGHT_PREFIX
            if (cacheSum > 0f) p = (1 - cw) * p + cw * (cache[w] ?: 0) / cacheSum
            out[w] = p
        }
        return out
    }

    /**
     * Distribuição dos tokens que continuam a palavra. A busca ignora acentos:
     * "informaca" também considera "informação". Quando o melhor caminho para um
     * token passa por uma palavra acentuada diferente do que foi digitado, guarda em
     * [fixes] como o começo deve ser corrigido.
     */
    private fun wordPieceDistribution(ctx: Context, recordFixes: Boolean = false): Map<String, Float> {
        val words = wordCandidates(ctx, accentInsensitive = true)
        val out = HashMap<String, Float>()
        val bestP = HashMap<String, Float>()
        val bestCanon = HashMap<String, String>()
        fun add(piece: String, p: Float, canon: String) {
            out[piece] = (out[piece] ?: 0f) + p
            if (recordFixes && p > (bestP[piece] ?: 0f)) { bestP[piece] = p; bestCanon[piece] = canon }
        }
        fun addWord(w: String, p: Float) {
            if (w.length < ctx.prefix.length) return
            val canon = w.substring(0, ctx.prefix.length)   // o começo como a palavra escreve
            val rest = w.substring(ctx.prefix.length)
            for (len in 1..minOf(MAX_PIECE, rest.length)) add(rest.substring(0, len), p, canon)
            // Um final curto de palavra entra inteiro ("aind" -> "ainda").
            if (rest.length in MAX_PIECE + 1..MAX_WHOLE) add(rest, p, canon)
            // E também com o espaço, como um token que fecha a palavra ("ção ").
            if (rest.isNotEmpty() && rest.length <= MAX_WHOLE) add("$rest ", p, canon)
            // Palavra longa inteira, só quando o modelo está confiante nela.
            if (rest.length > MAX_WHOLE && p >= WHOLE_WORD_MIN_P) add("$rest ", p, canon)
        }
        for ((w, p) in words) addWord(w, p)
        // Tecla errada: palavras cujo começo está a uma tecla vizinha (ou duas letras invertidas)
        // do que foi digitado também dão tokens, com peso menor. Escolher um deles corrige o
        // começo junto ("intinac" + "ão" -> "intimação"), e o apagar logo depois desfaz.
        if (recordFixes && ctx.prefix.length >= 3) {
            val exactSum = words.keys.sumOf { (freq[it] ?: 0f).toDouble() }.toFloat()
            val typos = sameLengthTypos(strip(ctx.prefix.lowercase())).filterKeys { it !in words }
            val typoSum = typos.values.sum()
            val st = strip(ctx.prefix.lowercase())
            val typedUnknown = strippedKeys.getOrNull(lowerBound(strippedKeys, st)) != st &&
                docEntries.none { it.stripped == st } && ctx.cache.keys.none { strip(it) == st }
            for ((w, f) in typos) {
                val q = TYPO_PENALTY * f / maxOf(exactSum + typoSum, 1e-9f)
                addWord(w, q)
                // a palavra já está inteira, só com a tecla errada ("porqie"): o espaço a corrige
                // Só quando o que foi digitado não é palavra conhecida nem está no documento
                // (nomes e termos do texto não viram outra coisa).
                if (w.length == ctx.prefix.length && typedUnknown) add(" ", q, w)
            }
        }
        // O prefixo já é uma palavra completa (mesmo sem acento: "nao" = "não"): o espaço vira
        // um token, sozinho ("␣") ou já puxando o começo da próxima palavra ("␣de", "␣a").
        // Uma letra solta só conta como palavra se for comum sozinha ("a", "e", "o", "é"...).
        val strippedPrefix = strip(ctx.prefix)
        val whole = words.entries
            .filter { it.key.length == ctx.prefix.length && strip(it.key) == strippedPrefix }
            .maxByOrNull { it.value }
        val endMass = whole?.value ?: 0f
        val canEnd = ctx.prefix.length >= 2 || ctx.prefix in SINGLE_LETTER_WORDS
        if (ctx.prefix.isNotEmpty() && endMass > 0f && canEnd) {
            val canon = whole!!.key
            add(" ", endMass, canon)
            val next = wordPieceDistribution(
                Context(canon, "", (ctx.history + canon).takeLast(UserStore.MAX_ORDER), ctx.cache)
            )
                .filterKeys { it.length >= 2 && !it.startsWith(" ") }
                .entries.sortedByDescending { it.value }.take(12)
            for ((piece, q) in next) add(" $piece", endMass * q, canon)
        }
        if (recordFixes) for ((piece, canon) in bestCanon) if (canon != ctx.prefix) fixes[piece] = canon
        return out
    }

    private fun charPieceDistribution(start: String): Map<String, Float> {
        val out = HashMap<String, Float>()
        var beams = listOf("" to 1f)
        repeat(MAX_PIECE) {
            val next = ArrayList<Pair<String, Float>>()
            for ((s, p) in beams) {
                val c = start + s
                val node = longestNode(c) ?: continue
                for (ch in node.next.keys) {
                    if (!ch.isLetter()) continue
                    next.add(s + ch to p * charProb(c, ch))
                }
            }
            beams = next.sortedByDescending { it.second }.take(BEAM)
            for ((s, p) in beams) out[s] = p
        }
        return out
    }

    private fun longestNode(c: String): Node? {
        for (k in minOf(maxCtx, c.length) downTo 1) {
            charNodes[c.takeLast(k)]?.let { return it }
        }
        return charNodes[""]
    }

    private fun charProb(c: String, ch: Char): Float {
        var p = 1f / 40f
        for (k in 0..minOf(maxCtx, c.length)) {
            val node = charNodes[c.takeLast(k)] ?: break
            p = 0.8f * ((node.next[ch] ?: 0f) / node.total) + 0.2f * p
        }
        return p
    }

    private fun rebuildIfDirty() {
        if (!dirty) return
        val words = freq.keys.toTypedArray()
        val keyed = words.map { strip(it) to it }.sortedBy { it.first }
        strippedKeys = Array(keyed.size) { keyed[it].first }
        byStripped = Array(keyed.size) { keyed[it].second }
        topWords = freq.entries.sortedByDescending { it.value }.take(TOP_WORDS).map { it.key }
        val ends = HashMap<String, ArrayList<GestureEntry>>()
        fun add(e: GestureEntry) = ends.getOrPut("${e.letters.first()}${e.letters.last()}") { ArrayList() }.add(e)
        for (w in freq.keys) {
            val st = strip(w)
            if (st.isEmpty() || !st.all { it in 'a'..'z' }) continue
            add(GestureEntry(w, st, false))
            val sk = skeleton(st)
            if (st.length >= 4 && sk.length >= 2 && sk != st) add(GestureEntry(w, sk, true))
        }
        for ((ab, w) in CHAT_ABBREVIATIONS[language] ?: emptyMap()) if (freq.containsKey(w)) add(GestureEntry(w, ab, true))
        byEnds = ends
        dirty = false
    }

    /** Primeira letra + consoantes do resto, sem letras repetidas seguidas ("preciso" → "prcs"). */
    private fun skeleton(st: String): String {
        val sb = StringBuilder().append(st[0])
        for (i in 1 until st.length) {
            val c = st[i]
            if (c in "aeiou") continue
            if (sb.last() != c) sb.append(c)
        }
        return sb.toString()
    }

    private fun lowerBound(arr: Array<String>, key: String): Int {
        var lo = 0
        var hi = arr.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (arr[mid] < key) lo = mid + 1 else hi = mid
        }
        return lo
    }

    companion object {
        const val START = "<s>"

        /** Contexto da memória pessoal que guarda o vocabulário de cada idioma. */
        fun vocabKey(language: String) = "@$language"

        /** Contexto das palavras novas que ainda não entraram no vocabulário (esperando repetir). */
        fun pendingKey(language: String) = "?$language"

        /** Contagem (já descontada pelo tempo) para uma palavra nova entrar: ~2 vezes. */
        const val PROMOTE_AT = 1.5f

        private val SINGLE_LETTER_WORDS = setOf("a", "e", "o", "é", "à", "i", "y", "u")
        /** Prefixo dos contextos de "token escolhido" na memória pessoal. */
        private const val PIECE_MARK = "§"
        /** Prefixo dos contextos de "token escolhido e apagado" (erro de previsão). */
        private const val REJECT_MARK = "¬"
        /** Cada rejeição divide a força do token por (1 + isto). */
        private const val REJECT_STRENGTH = 1.5f
        /** Peso de cada nível do backoff: 3 palavras de contexto valem mais que 1. */
        private val ORDER_WEIGHT = floatArrayOf(0f, 0.2f, 0.3f, 0.5f)
        private const val CACHE_WEIGHT = 0.07f
        private const val CACHE_WEIGHT_PREFIX = 0.3f
        private const val DOC_WORDS_AT_START = 200
        private const val CACHE_CHARS = 2000
        private const val CACHE_WORDS = 300
        private const val MAX_PIECE = 4
        private const val MAX_WHOLE = 6
        private const val GESTURE_POINTS = 32
        /** Tolerância do gesto (em larguras de tecla) e peso do modelo de linguagem na decisão. */
        private const val GESTURE_SIGMA = 0.42f
        private const val GESTURE_LM_WEIGHT = 0.55
        /** Custo de ler um traço como abreviação (a palavra desenhada inteira vem antes, se bater). */
        private const val ABBR_PENALTY = 1.0

        /** Abreviações de chat que o esqueleto não cobre (ou cobre mal). */
        private val CHAT_ABBREVIATIONS = mapOf(
            "pt" to mapOf(
                "vc" to "você", "vcs" to "vocês", "pq" to "porque", "tb" to "também", "tbm" to "também",
                "hj" to "hoje", "blz" to "beleza", "msg" to "mensagem", "qnd" to "quando", "qdo" to "quando",
                "cmg" to "comigo", "ctz" to "certeza", "td" to "tudo", "tds" to "todos", "mt" to "muito",
                "mto" to "muito", "nd" to "nada", "ngm" to "ninguém", "agr" to "agora", "dps" to "depois",
                "qq" to "qualquer", "obg" to "obrigado", "vdd" to "verdade", "cd" to "cadê", "fzr" to "fazer",
            ),
            "en" to mapOf(
                "ur" to "your", "pls" to "please", "plz" to "please", "thx" to "thanks", "bc" to "because",
                "tmrw" to "tomorrow", "msg" to "message", "ppl" to "people", "abt" to "about",
            ),
            "es" to mapOf(
                "xq" to "porque", "pq" to "porque", "tb" to "también", "msj" to "mensaje",
            ),
        )
        /** Probabilidade mínima para oferecer uma palavra longa inteira como token. */
        private const val WHOLE_WORD_MIN_P = 0.3f
        /** Uma correção precisa ser ~12x mais comum que a palavra exata para vir antes dela. */
        private const val FUZZY_PENALTY = 0.08f
        private const val FUZZY_SCAN = 400
        /** Peso dos tokens que vêm de uma tecla errada, perto dos tokens do que foi digitado. */
        private const val TYPO_PENALTY = 0.12f

        /** Vizinhas de cada letra no QWERTY (erros de digitação mais comuns). */
        private val NEIGHBORS: Map<Char, String> = run {
            val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
            val m = HashMap<Char, String>()
            for ((r, row) in rows.withIndex()) for ((c, ch) in row.withIndex()) {
                val sb = StringBuilder()
                row.getOrNull(c - 1)?.let { sb.append(it) }
                row.getOrNull(c + 1)?.let { sb.append(it) }
                rows.getOrNull(r - 1)?.let { up -> up.getOrNull(c)?.let { sb.append(it) }; up.getOrNull(c + 1)?.let { sb.append(it) } }
                rows.getOrNull(r + 1)?.let { dn -> dn.getOrNull(c)?.let { sb.append(it) }; dn.getOrNull(c - 1)?.let { sb.append(it) } }
                m[ch] = sb.toString()
            }
            m
        }
        private const val BEAM = 40
        private const val TOP_WORDS = 2000
        /** Quanto uma palavra escrita pelo usuário pesa no vocabulário (escala das listas de frequência). */
        private const val WORD_WEIGHT = 2000f
        private val WORD = Regex("\\p{L}+")
        private val MARKS = Regex("\\p{Mn}+")

        fun strip(s: String): String =
            MARKS.replace(Normalizer.normalize(s, Normalizer.Form.NFD), "")

        /** Minúsculas, só letras, qualquer outra coisa vira um espaço. */
        fun normalize(s: String): String {
            val sb = StringBuilder(s.length)
            for (ch in s.lowercase()) {
                if (ch.isLetter()) sb.append(ch)
                else if (sb.isNotEmpty() && sb[sb.length - 1] != ' ') sb.append(' ')
            }
            if (s.isEmpty() || !s.last().isLetter()) {
                if (sb.isEmpty() || sb[sb.length - 1] != ' ') sb.append(' ')
            }
            return sb.toString()
        }
    }
}
