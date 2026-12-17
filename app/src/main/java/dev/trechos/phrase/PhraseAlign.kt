package dev.trechos.phrase

import java.text.Normalizer

/**
 * Encaixa as frases do modelo no que já foi digitado.
 *
 * O modelo devolve a frase INTEIRA ("Tô quase chegando, uns 10 min."); a faixa mostra só o que
 * falta. Cada palavra digitada precisa bater com uma palavra da frase, na ordem: igual, começo
 * dela (a palavra em andamento) ou abreviação ("vc" → "você": mesmas letras, na ordem). O modelo
 * pode pôr palavras no meio ("acho tinhamos" → "Acho QUE tínhamos"); frases que mudam o que você
 * escreveu são descartadas.
 */
object PhraseAlign {

    /**
     * [words]: a frase do modelo, palavra por palavra. [firstNew]: índice da primeira palavra que
     * você ainda não escreveu. [completes]: essa primeira palavra completa a que você está
     * digitando (e substitui o pedaço já escrito).
     */
    data class Suggestion(val words: List<String>, val firstNew: Int, val completes: Boolean) {
        val newWords get() = words.drop(firstNew)
    }

    private val SENTENCE_END = Regex("[.!?…\\n]")
    private val MARKS = Regex("\\p{Mn}+")
    private val WORD = Regex("[\\p{L}\\p{N}']+")

    fun strip(s: String) = MARKS.replace(Normalizer.normalize(s, Normalizer.Form.NFD), "")
    fun norm(w: String) = strip(w).lowercase().filter { it.isLetterOrDigit() }

    /** O pedaço da frase atual (depois do último ponto) que está antes do cursor. */
    fun currentSentence(before: String): String {
        val cut = before.lastIndexOf(SENTENCE_END.findAll(before).lastOrNull()?.value ?: "\u0000")
        return if (cut >= 0) before.substring(cut + 1).trimStart() else before.trimStart()
    }

    /** A entrada do modelo, no formato do treino: palavras sem acento e em minúsculas. */
    fun modelInput(sentence: String, context: String, bar: List<String> = emptyList(), contextWords: Int = 12): String {
        val words = WORD.findAll(strip(sentence).lowercase()).map { it.value }.toList().takeLast(16)
        val ctx = context.split(Regex("\\s+")).filter { it.isNotEmpty() }.takeLast(contextWords).joinToString(" ")
        // as palavras da barra (n-gramas): só para modelos treinados com elas (recursos.txt com "barra")
        val b = bar.map { norm(it) }.filter { it.isNotEmpty() }.distinct().take(3)
        val barPart = if (b.isEmpty()) "" else " | barra: ${b.joinToString(" ")}"
        return "frase: ${words.joinToString(" ")}$barPart | contexto: $ctx"
    }

    private fun matches(typed: String, cand: String, partial: Boolean): Boolean {
        if (typed.isEmpty()) return true
        if (cand == typed) return true
        if (partial && cand.startsWith(typed)) return true
        // abreviação ("prcs" → "preciso", "vc" → "você"): só consoantes, a mesma primeira letra
        // e as letras digitadas aparecem em ordem. Com vogal é palavra mesmo ("to" não vira "tenho").
        if (typed.length >= 2 && typed.none { it in "aeiou" } && cand.length > typed.length && cand[0] == typed[0]) {
            var j = 0
            for (ch in cand) if (j < typed.length && ch == typed[j]) j++
            if (j == typed.length) return true
        }
        return false
    }

    /** Encaixa [candidate] na frase digitada [sentence]; null se não encaixar ou não acrescentar nada. */
    fun align(sentence: String, candidate: String): Suggestion? {
        val typed = sentence.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val partial = typed.isNotEmpty() && sentence.isNotEmpty() && !sentence.last().isWhitespace()
        val cand = candidate.split(' ').filter { it.isNotEmpty() }
        if (cand.isEmpty()) return null
        var j = 0
        var lastMatch = -1
        for ((i, t) in typed.withIndex()) {
            val tn = norm(t)
            if (tn.isEmpty()) continue   // pontuação solta
            val isLast = i == typed.lastIndex
            // até 2 palavras inseridas pelo modelo antes da que bate
            var k = j
            var found = -1
            while (k < cand.size && k <= j + 2) {
                if (matches(tn, norm(cand[k]), isLast && partial)) { found = k; break }
                k++
            }
            if (found < 0) return null
            lastMatch = found
            j = found + 1
        }
        if (partial && lastMatch >= 0) {
            val tn = norm(typed.last())
            val cn = norm(cand[lastMatch])
            // completa ("qu" → "quase") ou expande a abreviação ("hj" → "hoje")
            if (cn != tn) return Suggestion(cand, lastMatch, completes = true)
            // a palavra digitada já está completa: falta só o que vem depois
        }
        val first = lastMatch + 1
        if (first >= cand.size) return null
        return Suggestion(cand, first, completes = false)
    }

    /**
     * As sugestões que valem mostrar: encaixadas e diferentes entre si de verdade
     * (frases que só mudam a pontuação no fim contam como iguais).
     */
    fun suggestions(sentence: String, candidates: List<String>, max: Int = 3): List<Suggestion> {
        val seen = HashSet<String>()
        val out = ArrayList<Suggestion>()
        for (c in candidates) {
            val s = align(sentence, c) ?: continue
            val key = s.newWords.joinToString(" ") { norm(it) }.trim()
            if (key.isEmpty() || !seen.add(key)) continue
            out.add(s)
            if (out.size >= max) break
        }
        return out
    }
}
