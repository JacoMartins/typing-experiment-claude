package dev.trechos.settings.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import dev.trechos.Prefs
import dev.trechos.TrechosKeyboardService
import icons.regular.Translate
import icons.regular.HandSwipeRight
import icons.regular.Timer
import icons.regular.Keyboard
import dev.trechos.settings.SettingsState
import dev.trechos.settings.ui.components.Header
import dev.trechos.settings.ui.components.KeyboardPreview
import dev.trechos.settings.ui.components.NavigationRow
import dev.trechos.settings.ui.components.OptionRow
import dev.trechos.settings.ui.components.ScreenComponent
import dev.trechos.settings.ui.components.SectionTitle
import dev.trechos.settings.ui.components.SliderRow
import dev.trechos.settings.ui.components.SwitchRow
import dev.trechos.settings.ui.theme.Spacing
import icons.PhIcons
import icons.regular.ArrowLineLeft
import icons.regular.ArrowLineRight
import icons.regular.ArrowsOut
import icons.regular.ArrowsVertical
import icons.regular.FrameCorners
import icons.regular.HandTap
import icons.regular.Palette
import icons.regular.Rows
import icons.regular.Vibrate
import kotlin.math.roundToInt

@Composable
fun KeyboardScreen(state: SettingsState, bottomPadding: Dp, modifier: Modifier = Modifier) {
    ScreenComponent(modifier) {
        Header("Teclado")

        Column(
            verticalArrangement = Arrangement.spacedBy(Spacing.xs),
            modifier = Modifier.verticalScroll(rememberScrollState())
        ) {
            KeyboardPreview(state.height, state.layout, state.floatWidth)

            SectionTitle("Tamanho")
            SliderRow(
                icon = PhIcons.Regular.ArrowsVertical,
                title = "Altura",
                value = state.height,
                range = 0.8f..1.3f,
                valueLabel = "${(state.height * 100).roundToInt()}%",
                onChange = { state.updateHeight((it * 20).roundToInt() / 20f) }   // passos de 5%
            )

            SectionTitle("Tema")
            for (t in dev.trechos.KeyboardTheme.ALL) {
                val desc = when (t.id) {
                    "amoled" -> "Preto puro com azul. Economiza bateria em telas AMOLED."
                    "grafite" -> "Cinza escuro, com teclas mais claras."
                    else -> "Fundo claro, para usar no sol."
                }
                OptionRow(PhIcons.Regular.Palette, t.name, desc, selected = state.theme == t.id) { state.updateTheme(t.id) }
            }

            SectionTitle("Posição")
            OptionRow(PhIcons.Regular.Rows, "Normal", "Ocupa a largura toda da tela.",
                selected = state.layout == Prefs.LAYOUT_NORMAL) { state.updateLayout(Prefs.LAYOUT_NORMAL) }
            OptionRow(PhIcons.Regular.ArrowLineLeft, "Uma mão, à esquerda", "Mais estreito e encostado à esquerda.",
                selected = state.layout == Prefs.LAYOUT_LEFT) { state.updateLayout(Prefs.LAYOUT_LEFT) }
            OptionRow(PhIcons.Regular.ArrowLineRight, "Uma mão, à direita", "Mais estreito e encostado à direita.",
                selected = state.layout == Prefs.LAYOUT_RIGHT) { state.updateLayout(Prefs.LAYOUT_RIGHT) }
            OptionRow(PhIcons.Regular.FrameCorners, "Flutuante", "Solto na tela: arraste pela alça. Ideal para tablet.",
                selected = state.layout == Prefs.LAYOUT_FLOATING) { state.updateLayout(Prefs.LAYOUT_FLOATING) }
            if (state.layout == Prefs.LAYOUT_FLOATING) {
                SliderRow(
                    icon = PhIcons.Regular.ArrowsOut,
                    title = "Largura",
                    value = state.floatWidth,
                    range = 0.45f..1f,
                    valueLabel = "${(state.floatWidth * 100).roundToInt()}%",
                    onChange = { state.updateFloatWidth((it * 20).roundToInt() / 20f) }
                )
            }

            SectionTitle("Modo híbrido")
            SliderRow(
                icon = PhIcons.Regular.Keyboard,
                title = "Letras antes da grade",
                value = state.hybridLetters.toFloat(),
                range = 2f..5f,
                valueLabel = "${state.hybridLetters}",
                onChange = { state.updateHybridLetters(it.roundToInt()) }
            )
            SwitchRow(
                PhIcons.Regular.HandTap, "Sugestão automática",
                "Com as letras azuladas, um toque rápido já escreve o trecho mais provável. " +
                    "Desligado, o toque escreve a letra e a grade abre para você escolher.",
                checked = state.autoToken, onChange = state::updateAutoToken
            )

            SectionTitle("Frases (modelo no aparelho)")
            val importar = androidx.activity.compose.rememberLauncherForActivityResult(
                androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
            ) { uri -> if (uri != null) state.importPhraseModel(uri) }
            SwitchRow(
                PhIcons.Regular.Rows, "Sugestão de frases",
                "Uma faixa acima das palavras completa a frase. Toque: escreve a próxima palavra. " +
                    "Arraste para a direita: a frase inteira. O botão 1/3 troca a sugestão.",
                checked = state.phrases, onChange = state::updatePhrases
            )
            NavigationRow(PhIcons.Regular.Keyboard, "Modelo de frases", state.phraseStatus) {
                importar.launch(arrayOf("*/*"))
            }

            SectionTitle("Gestos")
            SwitchRow(
                PhIcons.Regular.HandSwipeRight, "Swipe de palavras",
                "Deslize pelas letras; passe pelo espaço sem levantar o dedo para emendar a próxima palavra.",
                checked = state.swipe, onChange = state::updateSwipe
            )
            SwitchRow(
                PhIcons.Regular.HandSwipeRight, "Swipe abreviado",
                "Pode pular as vogais: deslize \"prcs\" para preciso, \"qnd\" para quando, \"vc\" para você. " +
                    "A palavra inteira continua funcionando.",
                checked = state.swipeAbbr, onChange = state::updateSwipeAbbr
            )
            SliderRow(
                icon = PhIcons.Regular.Timer,
                title = "Pausa que escolhe (modo Traço)",
                value = state.dwellMs.coerceIn(100, 600).toFloat(),
                range = 100f..600f,
                valueLabel = "${state.dwellMs.coerceIn(100, 600)} ms",
                onChange = { state.updateDwellMs(((it / 10).roundToInt() * 10)) }
            )

            SectionTitle("Idiomas")
            Text(
                "Cada idioma tem o próprio vocabulário. Segure o espaço por 1 segundo para trocar.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.mdLg, vertical = Spacing.xs)
            )
            for ((code, name) in TrechosKeyboardService.LANGUAGE_NAMES) {
                SwitchRow(
                    PhIcons.Regular.Translate, name,
                    checked = code in state.languages,
                    onChange = { state.toggleLanguage(code) }
                )
            }

            SectionTitle("Toque")
            SwitchRow(PhIcons.Regular.Vibrate, "Vibrar ao tocar", checked = state.haptic, onChange = state::updateHaptic)
            SwitchRow(PhIcons.Regular.HandTap, "Prévia da tecla", "Mostra a letra grande acima do dedo.",
                checked = state.preview, onChange = state::updatePreview)

            SectionTitle("Experimentos")
            val ctx = androidx.compose.ui.platform.LocalContext.current
            NavigationRow(PhIcons.Regular.FrameCorners, "Teste do olhar",
                "Experimental: escolher entre 3 alvos só olhando (usa a câmera só nessa tela)") {
                ctx.startActivity(android.content.Intent(ctx, dev.trechos.OlharActivity::class.java))
            }
            SwitchRow(
                PhIcons.Regular.Rows, "Escolher frase com o olhar",
                if (state.gazeCalibrated) "Com o teclado aberto, olhar para a esquerda, o centro ou a direita escolhe " +
                    "a 1ª, 2ª ou 3ª frase da faixa; uma piscada longa escreve a frase. Usa a câmera frontal só " +
                    "enquanto o teclado está aberto (nunca em senhas); nada é salvo."
                else "Calibre antes no Teste do olhar (acima).",
                checked = state.gaze && state.gazeCalibrated, onChange = state::updateGaze
            )

            // espaço da pílula DENTRO da rolagem (como o contentPadding da IconsScreen do OneDepth):
            // assim o último item consegue subir acima da barra de navegação
            Spacer(Modifier.height(Spacing.md + bottomPadding))
        }
    }
}
