package dev.trechos.settings.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.trechos.Telemetry
import dev.trechos.settings.SettingsState
import dev.trechos.settings.ui.components.Header
import dev.trechos.settings.ui.components.NavigationRow
import dev.trechos.settings.ui.components.ScreenComponent
import dev.trechos.settings.ui.components.SectionTitle
import dev.trechos.settings.ui.theme.Spacing
import icons.PhIcons
import icons.regular.Copy
import icons.regular.ShareNetwork
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import icons.regular.Trash
import java.util.Locale

private val MODE_NAMES = mapOf("QWERTY" to "QWERTY", "TRECHOS" to "Grade", "HIBRIDO" to "Híbrido", "FLUXO" to "Fluxo", "TRACO" to "Traço", "GLIFO" to "Glifos")
private val SOURCE_NAMES = mapOf(
    Telemetry.LETTER to "Letras do QWERTY", Telemetry.STRIP to "Faixa de letras", Telemetry.TOKEN to "Tokens da grade",
    Telemetry.FLOW to "Tokens do Traço", "fluxo" to "Tokens do Fluxo (antigo)", Telemetry.WORD to "Palavras da barra", Telemetry.PHRASE to "Faixa de frases", Telemetry.SWIPE to "Swipe de palavras",
    Telemetry.ACCENT to "Acentos e símbolos", Telemetry.SPACE to "Espaço", Telemetry.PUNCT to "Pontuação",
    Telemetry.BACKSPACE to "Apagar", Telemetry.GLYPH to "Glifos desenhados",
)

private fun fmt(v: Double, digits: Int = 1) = String.format(Locale("pt", "BR"), "%.${digits}f", v)

/**
 * Métricas de digitação: velocidade por modo e, principalmente, quanto tempo cada tipo
 * de ação custa ("tempo antes" = tempo de decisão) e quantos caracteres ela rende.
 */
@Composable
fun MetricsScreen(state: SettingsState, bottomPadding: Dp, modifier: Modifier = Modifier) {
    var period by remember { mutableIntStateOf(1) }   // 0 hoje, 1 7 dias, 2 tudo
    var reload by remember { mutableIntStateOf(0) }
    var confirm by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    val rows = remember(period, reload, state.resumeTick) { state.metrics(period) }
    // a curva olha todo o histórico, qualquer que seja o período
    val curves = remember(reload, state.resumeTick) { state.curves() }

    ScreenComponent(modifier) {
        Header("Métricas")
        Column(
            verticalArrangement = Arrangement.spacedBy(Spacing.xs),
            modifier = Modifier.verticalScroll(rememberScrollState())
        ) {
            Text(
                "Medido só neste celular, sem guardar o que você escreve: o tipo de cada ação, " +
                    "quantas letras ela rendeu e o tempo desde a ação anterior.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.mdLg, vertical = Spacing.xs)
            )
            Row(Modifier.padding(horizontal = Spacing.md), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                listOf("Hoje", "7 dias", "Tudo").forEachIndexed { i, label ->
                    FilterChip(selected = period == i, onClick = { period = i }, label = { Text(label) })
                }
            }

            if (rows.isEmpty()) {
                Text(
                    "Ainda não há dados neste período. Digite um pouco com o Trechos e volte aqui.",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(Spacing.mdLg)
                )
            } else {
                SectionTitle("Qual modo está rendendo mais")
                Text(
                    "Palavras por minuto enquanto você está digitando (pausas longas não contam). " +
                        "Correções = apagar ou trocar uma palavra lida errado.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.mdLg, vertical = Spacing.xs)
                )
                ModeComparison(rows)

                val glyphs = rows.filter { it.source == Telemetry.GLYPH }.sumOf { it.count }
                if (glyphs > 0) {
                    val wrong = rows.filter { it.source == Telemetry.GLYPH_ALT || it.source == Telemetry.GLYPH_UNDO }.sumOf { it.count }
                    val ok = 100.0 * (glyphs - wrong).coerceAtLeast(0) / glyphs
                    SectionTitle("Glifos")
                    StatCard(
                        big = "${fmt(ok, 0)}%",
                        title = "dos glifos lidos certo",
                        detail = "$glyphs desenhados · ${rows.filter { it.source == Telemetry.GLYPH_ALT }.sumOf { it.count }} trocados na barra · " +
                            "${rows.filter { it.source == Telemetry.GLYPH_UNDO }.sumOf { it.count }} apagados"
                    )
                }

                if (curves.isNotEmpty()) {
                    SectionTitle("Curva de aprendizado")
                    Text(
                        "Cada barra são 100 palavras escritas naquele modo, em ordem. Compara modos com " +
                            "tempos de treino diferentes: o que importa é se a barra sobe e até onde.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = Spacing.mdLg, vertical = Spacing.xs)
                    )
                    for ((mode, c) in curves) CurveCard(MODE_NAMES[mode] ?: mode, c)
                }

                SectionTitle("Velocidade por modo")
                for ((mode, list) in rows.groupBy { it.mode }) ModeCard(MODE_NAMES[mode] ?: mode, list)

                SectionTitle("Quanto cada ação custa")
                Text(
                    "\"Tempo antes\" é quanto você leva para decidir e tocar. Se um token rende 3 letras mas " +
                        "custa mais que 3 toques de letra, a grade não está compensando.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.mdLg, vertical = Spacing.xs)
                )
                val bySource = rows.groupBy { it.source }.mapValues { (_, l) ->
                    Telemetry.Row("", l[0].source, l.sumOf { it.count }, l.sumOf { it.chars },
                        l.sumOf { it.gapSum }, l.sumOf { it.gapCount })
                }
                val totalChars = bySource.values.filter { it.chars > 0 }.sumOf { it.chars }.coerceAtLeast(1)
                for (r in bySource.values.sortedByDescending { it.chars }) {
                    if (r.source == Telemetry.BACKSPACE) continue
                    val avgGap = if (r.gapCount > 0) r.gapSum.toDouble() / r.gapCount / 1000.0 else 0.0
                    val perAction = r.chars.toDouble() / r.count
                    val cps = if (avgGap > 0) perAction / avgGap else 0.0
                    SourceRow(
                        name = SOURCE_NAMES[r.source] ?: r.source,
                        share = 100.0 * r.chars / totalChars,
                        detail = "${fmt(perAction)} letras por ação · ${fmt(avgGap, 2)} s antes · ${fmt(cps)} letras/s"
                    )
                }
            }

            SectionTitle("Dados")
            NavigationRow(PhIcons.Regular.ShareNetwork, "Compartilhar métricas",
                "Resumo em texto + planilha CSV. Só números e tempos, nunca o que você escreveu.") { state.shareMetrics(period) }
            NavigationRow(PhIcons.Regular.Copy, if (copied) "Copiado" else "Copiar tudo como CSV",
                "Para analisar numa planilha (uma linha por ação).") { state.copyMetricsCsv(); copied = true }
            NavigationRow(PhIcons.Regular.Trash, "Zerar métricas", "Começa uma medição nova.") { confirm = true }
            Spacer(Modifier.height(Spacing.md + bottomPadding))
        }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Zerar as métricas?") },
            text = { Text("Todas as medições de digitação serão apagadas.") },
            confirmButton = { TextButton(onClick = { state.clearMetrics(); confirm = false; reload++ }) { Text("Zerar") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancelar") } }
        )
    }
}

@Composable
private fun ModeCard(name: String, rows: List<Telemetry.Row>) {
    val chars = rows.filter { it.chars > 0 }.sumOf { it.chars }
    val deletes = rows.filter { it.source in SettingsState.CORRECTIONS }.sumOf { it.count }
    val activeMs = rows.sumOf { it.gapSum }
    val wpm = if (activeMs > 0) (chars / 5.0) / (activeMs / 60_000.0) else 0.0
    val corr = if (chars > 0) 100.0 * deletes / chars else 0.0
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.md)
            .clip(RoundedCornerShape(28.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(Spacing.mdLg)
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(name, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.weight(1f))
            Text("${fmt(wpm)} ppm", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
        }
        Text(
            "$chars letras · ${fmt(corr)}% de correções · ${fmt(activeMs / 60_000.0)} min digitando",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun SourceRow(name: String, share: Double, detail: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.mdLg, vertical = Spacing.sm)) {
        Row {
            Text(name, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.weight(1f))
            Text("${fmt(share, 0)}% do texto", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        }
        Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun ppm(chars: Int, ms: Long) = if (ms > 0) (chars / 5.0) / (ms / 60_000.0) else 0.0

/** Barras horizontais: ppm de cada modo, do mais rápido para o mais lento. */
@Composable
private fun ModeComparison(rows: List<Telemetry.Row>) {
    data class M(val name: String, val ppm: Double, val corr: Double, val minutes: Double)
    val ms = rows.groupBy { it.mode }.map { (mode, l) ->
        val chars = l.filter { it.chars > 0 }.sumOf { it.chars }
        val active = l.sumOf { it.gapSum }
        val corr = l.filter { it.source in SettingsState.CORRECTIONS }.sumOf { it.count }
        M(MODE_NAMES[mode] ?: mode, ppm(chars, active), if (chars > 0) 100.0 * corr / chars else 0.0, active / 60_000.0)
    }.filter { it.minutes > 0 }.sortedByDescending { it.ppm }
    val max = ms.maxOfOrNull { it.ppm }?.coerceAtLeast(1.0) ?: return
    val barColor = MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    Column(
        Modifier.fillMaxWidth().padding(horizontal = Spacing.md).clip(RoundedCornerShape(28.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer).padding(Spacing.mdLg),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        for (m in ms) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(m.name, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.weight(1f))
                Text("${fmt(m.ppm)} ppm", style = MaterialTheme.typography.bodyLarge)
            }
            Canvas(Modifier.fillMaxWidth().height(10.dp)) {
                val r = CornerRadius(size.height / 2, size.height / 2)
                drawRoundRect(track, cornerRadius = r)
                drawRoundRect(barColor, size = Size((size.width * (m.ppm / max)).toFloat().coerceAtLeast(size.height), size.height), cornerRadius = r)
            }
            Text(
                "${fmt(m.corr)}% de correções · ${fmt(m.minutes)} min" + if (m.minutes < 2) " · pouco dado ainda" else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** Número grande com explicação (ex.: acerto dos glifos). */
@Composable
private fun StatCard(big: String, title: String, detail: String) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = Spacing.md).clip(RoundedCornerShape(28.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer).padding(Spacing.mdLg)
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(big, style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.primary)
            Text("  $title", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(bottom = 4.dp))
        }
        Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Média de ppm e correções de um trecho de blocos. */
private fun mean(bs: List<Telemetry.Block>) =
    Telemetry.Block(bs.sumOf { it.ppm } / bs.size, bs.sumOf { it.correctionPct } / bs.size)

/**
 * Barras verticais finas com o histórico inteiro de um modo: até 40 barras, cada uma a média
 * de blocos seguidos de 100 palavras quando há mais de 40 blocos.
 */
@Composable
private fun CurveCard(name: String, curve: Telemetry.Curve) {
    val all = curve.blocks
    val per = maxOf(1, (all.size + 39) / 40)
    val blocks = all.chunked(per).map(::mean)
    val barColor = MaterialTheme.colorScheme.primary
    val axis = MaterialTheme.colorScheme.outlineVariant
    Column(
        Modifier.fillMaxWidth().padding(horizontal = Spacing.md).clip(RoundedCornerShape(28.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer).padding(Spacing.mdLg)
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(name, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.weight(1f))
            Text(
                "${curve.blocks.size * Telemetry.BLOCK_WORDS + curve.wordsInProgress} palavras",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (blocks.isEmpty()) {
            Text(
                "Faltam ${Telemetry.BLOCK_WORDS - curve.wordsInProgress} palavras para o primeiro ponto.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@Column
        }
        val max = blocks.maxOf { it.ppm }.coerceAtLeast(1.0)
        Spacer(Modifier.height(Spacing.sm))
        Canvas(Modifier.fillMaxWidth().height(64.dp)) {
            val slot = size.width / maxOf(blocks.size, 8)
            val barW = (slot - 2.dp.toPx()).coerceAtMost(14.dp.toPx())
            drawLine(axis, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 1.dp.toPx())
            blocks.forEachIndexed { i, b ->
                val h = (size.height * (b.ppm / max)).toFloat().coerceAtLeast(2.dp.toPx())
                val x = slot * i + (slot - barW) / 2
                drawRoundRect(barColor, topLeft = Offset(x, size.height - h), size = Size(barW, h), cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()))
            }
        }
        // começo e agora: média de até 5 blocos (500 palavras) em cada ponta, menos sujeita a um bloco ruim
        val n = minOf(5, maxOf(1, all.size / 2))
        val first = mean(all.take(n))
        val last = mean(all.takeLast(n))
        val span = if (per > 1) "cada barra = ${per * Telemetry.BLOCK_WORDS} palavras\n" else ""
        Text(
            span + "primeiras ${n * Telemetry.BLOCK_WORDS}: ${fmt(first.ppm)} ppm, ${fmt(first.correctionPct)}% corr. · " +
                "últimas ${n * Telemetry.BLOCK_WORDS}: ${fmt(last.ppm)} ppm, ${fmt(last.correctionPct)}% corr.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
