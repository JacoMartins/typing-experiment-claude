package dev.trechos

import android.content.Context
import android.content.SharedPreferences

/** Preferências compartilhadas entre o teclado (serviço) e a tela de configurações. */
object Prefs {
    const val FILE = "trechos"

    const val MODE = "modo"
    const val RESET = "reset"
    const val CLIP_RESET = "clip_reset"
    const val LEARN = "aprender"
    const val HAPTIC = "vibrar"
    const val PREVIEW = "previa"

    /** Idiomas ativados (ex.: "pt,en") e o idioma em uso agora. */
    const val LANGUAGES = "idiomas"
    const val LANGUAGE = "idioma"

    /** Modo híbrido: quantas letras no QWERTY antes de a grade aparecer (2 a 5). */
    const val HYBRID_LETTERS = "hibrido_letras"

    /** Swipe de palavras no QWERTY ligado. */
    const val SWIPE = "swipe"

    /** Swipe abreviado: aceita o esqueleto da palavra ("prcs" → preciso) e abreviações de chat. */
    const val SWIPE_ABBR = "swipe_abreviado"

    /** Modo Fluxo: tempo parado sobre uma célula para escrever o token (ms). */
    const val DWELL_MS = "fluxo_permanencia"

    /** Sinal da tela de configurações para o teclado zerar as métricas. */
    const val METRICS_RESET = "metricas_reset"

    /** Altura do teclado: 0.8 a 1.3 (1.0 = padrão). */
    const val HEIGHT = "altura"

    /** Posição: [LAYOUT_NORMAL], [LAYOUT_LEFT], [LAYOUT_RIGHT] ou [LAYOUT_FLOATING]. */
    const val LAYOUT = "posicao"
    const val LAYOUT_NORMAL = "normal"
    const val LAYOUT_LEFT = "esquerda"
    const val LAYOUT_RIGHT = "direita"
    const val LAYOUT_FLOATING = "flutuante"

    /** Modo flutuante: largura (fração da tela) e posição salva (px; -1 = padrão). */
    const val FLOAT_WIDTH = "flutuante_largura"
    const val FLOAT_X = "flutuante_x"
    const val FLOAT_Y = "flutuante_y"

    /** Largura do teclado no modo de uma mão (fração da tela). */
    const val ONE_HAND_WIDTH = 0.82f

    /** Híbrido: toque rápido com as letras azuladas escreve o token mais provável (sem arrastar). */
    const val AUTO_TOKEN = "hibrido_token_automatico"

    /** Contexto das conversas (notificações dos apps de mensagem) ligado e de quais apps. */
    const val CHAT_CONTEXT = "contexto_conversas"
    const val CHAT_APPS = "contexto_apps"

    /** Faixa de frases do modelo ligada, e quando o modelo foi importado (o teclado recarrega). */
    const val PHRASES = "frases_modelo"
    const val PHRASE_MODEL = "frases_modelo_importado"

    /** Faxina única das palavras aprendidas por engano já foi feita (+ idioma, ex.: "vocab_limpo_pt"). */
    const val VOCAB_CLEANED = "vocab_limpo_"

    /** Tema do teclado e do app ([KeyboardTheme.id]); o padrão é o AMOLED. */
    const val THEME = "tema"

    /** Últimos emojis usados (separados por espaço, o mais recente primeiro). */
    const val RECENT_EMOJIS = "emojis_recentes"

    /** Preferências que mudam o layout do teclado (exigem recriar a View). */
    val LAYOUT_KEYS = setOf(HEIGHT, LAYOUT, FLOAT_WIDTH, PREVIEW, THEME, PHRASES, PHRASE_MODEL)

    fun of(context: Context): SharedPreferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
