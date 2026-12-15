package dev.trechos

import android.graphics.Color

/**
 * Cores do teclado. Um tema por nome (preferência [Prefs.THEME]); o padrão é o AMOLED:
 * fundo preto puro (pixels apagados na tela OLED), teclas nos cinzas "mist" e o azul
 * #3D5AFE como cor principal, os mesmos do app do Canyon no celular.
 */
data class KeyboardTheme(
    val id: String,
    val name: String,
    val light: Boolean,
    /** Fundo do teclado e da barra de sugestões. */
    val bg: Int,
    /** Tecla de letra, e tecla de função (shift, apagar, 123). */
    val key: Int,
    val fn: Int,
    /** Tecla apertada; botão sem fundo apertado. */
    val pressed: Int,
    val pressedFlat: Int,
    /** Tokens da grade, e apertados. */
    val cell: Int,
    val cellPressed: Int,
    val preview: Int,
    val menu: Int,
    val chip: Int,
    /** Cor principal (Enter de ação, abas escolhidas) e apertada. */
    val primary: Int,
    val primaryPressed: Int,
    /** Letras "armadas" do híbrido (o próximo toque abre a grade). */
    val armed: Int,
    /** Ícones e textos de destaque sobre o fundo. */
    val accent: Int,
    val fg: Int,
    val hintFg: Int,
    val divider: Int,
    /** Aro de luz das teclas e do painel: forte em cima, some no meio, brilho menor embaixo. */
    val rimTop: Int,
    val rimBottom: Int,
) {
    companion object {
        private fun c(hex: String) = Color.parseColor(hex)

        val AMOLED = KeyboardTheme(
            id = "amoled", name = "AMOLED", light = false,
            bg = c("#000000"),
            key = c("#2A2D30"), fn = c("#1B1E20"),
            pressed = c("#474C50"), pressedFlat = c("#1B1E20"),
            cell = c("#1C2547"), cellPressed = c("#30406B"),
            preview = c("#22292B"), menu = c("#161B1D"), chip = c("#1C2547"),
            primary = c("#3D5AFE"), primaryPressed = c("#3049D8"),
            armed = c("#1C2547"),
            accent = c("#8C9EFF"), fg = c("#FFFFFF"), hintFg = c("#A3A6AA"), divider = c("#2A2D30"),
            rimTop = c("#30FFFFFF"), rimBottom = c("#10FFFFFF"),
        )

        val GRAFITE = KeyboardTheme(
            id = "grafite", name = "Grafite", light = false,
            bg = c("#2A2A2C"),
            key = c("#4A4A4D"), fn = c("#3A3A3C"),
            pressed = c("#6A6A6E"), pressedFlat = c("#38383B"),
            cell = c("#2B4166"), cellPressed = c("#3D5A8A"),
            preview = c("#5A5A5E"), menu = c("#363638"), chip = c("#26324A"),
            primary = c("#0A84FF"), primaryPressed = c("#3D9BFF"),
            armed = c("#33415A"),
            accent = c("#7FB6FF"), fg = c("#F2F2F4"), hintFg = c("#B8B8BE"), divider = c("#48484B"),
            rimTop = c("#3AFFFFFF"), rimBottom = c("#12FFFFFF"),
        )

        val CLARO = KeyboardTheme(
            id = "claro", name = "Claro", light = true,
            bg = c("#D4D6DC"),
            key = c("#FFFFFF"), fn = c("#ADB2BC"),
            pressed = c("#C8CBD2"), pressedFlat = c("#C4C7CE"),
            cell = c("#DCE1FF"), cellPressed = c("#B9C3FF"),
            preview = c("#FFFFFF"), menu = c("#F4F4F6"), chip = c("#DCE1FF"),
            primary = c("#3D5AFE"), primaryPressed = c("#3049D8"),
            armed = c("#C9D2FA"),
            accent = c("#304FFE"), fg = c("#17171A"), hintFg = c("#5C5C62"), divider = c("#B9BCC4"),
            rimTop = c("#FFFFFFFF"), rimBottom = c("#66FFFFFF"),
        )

        val ALL = listOf(AMOLED, GRAFITE, CLARO)

        fun byId(id: String?): KeyboardTheme = ALL.firstOrNull { it.id == id } ?: AMOLED
    }
}
