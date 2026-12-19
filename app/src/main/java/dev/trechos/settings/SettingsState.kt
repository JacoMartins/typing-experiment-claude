package dev.trechos.settings

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.trechos.ChatContext
import dev.trechos.ClipStore
import dev.trechos.CrashLog
import dev.trechos.Telemetry
import dev.trechos.Prefs
import dev.trechos.SqliteUserStore
import dev.trechos.TrechosKeyboardService
import java.io.File

/**
 * Estado da tela de configurações. Cada mudança é gravada nas preferências
 * na hora; o teclado escuta essas preferências e se ajusta sozinho.
 */
class SettingsState(private val context: Context) {
    companion object {
        /** Ações que contam como correção (apagar, trocar a leitura de um glifo). */
        val CORRECTIONS = setOf(Telemetry.BACKSPACE, Telemetry.GLYPH_UNDO, Telemetry.GLYPH_ALT)
    }

    private val prefs = Prefs.of(context)

    var height by mutableFloatStateOf(prefs.getFloat(Prefs.HEIGHT, 1f))
        private set
    var layout by mutableStateOf(prefs.getString(Prefs.LAYOUT, Prefs.LAYOUT_NORMAL) ?: Prefs.LAYOUT_NORMAL)
        private set
    var floatWidth by mutableFloatStateOf(prefs.getFloat(Prefs.FLOAT_WIDTH, 0.75f))
        private set
    var haptic by mutableStateOf(prefs.getBoolean(Prefs.HAPTIC, true))
        private set
    var preview by mutableStateOf(prefs.getBoolean(Prefs.PREVIEW, true))
        private set
    var learn by mutableStateOf(prefs.getBoolean(Prefs.LEARN, true))
        private set

    var hybridLetters by mutableIntStateOf(prefs.getInt(Prefs.HYBRID_LETTERS, 4))
        private set

    fun updateHybridLetters(v: Int) { hybridLetters = v; prefs.edit().putInt(Prefs.HYBRID_LETTERS, v).apply() }

    /** Tema do teclado e deste app (KeyboardTheme.id). */
    var theme by mutableStateOf(prefs.getString(Prefs.THEME, dev.trechos.KeyboardTheme.AMOLED.id) ?: dev.trechos.KeyboardTheme.AMOLED.id)
        private set
    fun updateTheme(v: String) { theme = v; prefs.edit().putString(Prefs.THEME, v).apply() }

    var autoToken by mutableStateOf(prefs.getBoolean(Prefs.AUTO_TOKEN, true))
        private set
    fun updateAutoToken(v: Boolean) { autoToken = v; prefs.edit().putBoolean(Prefs.AUTO_TOKEN, v).apply() }

    var swipeAbbr by mutableStateOf(prefs.getBoolean(Prefs.SWIPE_ABBR, true))
        private set
    fun updateSwipeAbbr(v: Boolean) { swipeAbbr = v; prefs.edit().putBoolean(Prefs.SWIPE_ABBR, v).apply() }

    var swipe by mutableStateOf(prefs.getBoolean(Prefs.SWIPE, true))
        private set
    fun updateSwipe(v: Boolean) { swipe = v; prefs.edit().putBoolean(Prefs.SWIPE, v).apply() }

    var dwellMs by mutableIntStateOf(prefs.getInt(Prefs.DWELL_MS, 220))
        private set
    fun updateDwellMs(v: Int) { dwellMs = v; prefs.edit().putInt(Prefs.DWELL_MS, v).apply() }

    /** Idiomas ativados; segurar o espaço alterna entre eles. */
    var languages by mutableStateOf(
        (prefs.getString(Prefs.LANGUAGES, "pt,en") ?: "pt,en").split(',').filter { it.isNotBlank() }
    )
        private set

    /** Liga/desliga um idioma (sempre sobra pelo menos um). */
    fun toggleLanguage(code: String) {
        val next = if (code in languages) languages - code else languages + code
        if (next.isEmpty()) return
        // mantém a ordem fixa da lista de idiomas
        languages = TrechosKeyboardService.LANGUAGE_FILES.keys.filter { it in next }
        prefs.edit().putString(Prefs.LANGUAGES, languages.joinToString(",")).apply()
    }

    /** Aba pedida por quem abriu a tela (ex.: o atalho de métricas do teclado). */
    var requestedTab by mutableStateOf<String?>(null)

    /** Aumenta sempre que a tela volta ao primeiro plano (para reler o status do teclado). */
    var resumeTick by mutableIntStateOf(0)

    fun updateHeight(v: Float) { height = v; prefs.edit().putFloat(Prefs.HEIGHT, v).apply() }
    fun updateLayout(v: String) { layout = v; prefs.edit().putString(Prefs.LAYOUT, v).apply() }
    fun updateFloatWidth(v: Float) { floatWidth = v; prefs.edit().putFloat(Prefs.FLOAT_WIDTH, v).apply() }
    fun updateHaptic(v: Boolean) { haptic = v; prefs.edit().putBoolean(Prefs.HAPTIC, v).apply() }
    fun updatePreview(v: Boolean) { preview = v; prefs.edit().putBoolean(Prefs.PREVIEW, v).apply() }
    fun updateLearn(v: Boolean) { learn = v; prefs.edit().putBoolean(Prefs.LEARN, v).apply() }

    // ---- modelo de frases
    var phrases by mutableStateOf(prefs.getBoolean(Prefs.PHRASES, true))
        private set
    fun updatePhrases(v: Boolean) { phrases = v; prefs.edit().putBoolean(Prefs.PHRASES, v).apply() }

    /** Experimento: escolher a frase da faixa com o olhar (precisa da calibração do Teste do olhar). */
    var gaze by mutableStateOf(prefs.getBoolean(dev.trechos.gaze.GazeCore.PREF_ON, false))
    fun updateGaze(v: Boolean) { gaze = v; prefs.edit().putBoolean(dev.trechos.gaze.GazeCore.PREF_ON, v).apply() }
    /** Relido quando a tela volta (a calibração é feita na tela de teste). */
    val gazeCalibrated get() = resumeTick >= 0 && dev.trechos.gaze.GazeCore.loadCalibration(prefs) != null

    private fun phraseDir() = File(context.filesDir, "frases")

    /** "Instalado (117 MB)" / "Nenhum modelo importado" / andamento da importação. */
    var phraseStatus by mutableStateOf(phraseStatusNow())
        private set

    private fun phraseStatusNow(): String =
        if (dev.trechos.phrase.PhraseModel.isInstalled(phraseDir())) {
            val mb = phraseDir().listFiles().orEmpty().sumOf { it.length() } / 1_000_000
            "Instalado ($mb MB). Toque para trocar por outro."
        } else "Nenhum modelo. Toque para importar o trechos-modelo-pt.zip."

    /**
     * Importa o zip exportado pelo caderno (pode vir do Drive, até sem ".zip" no nome).
     * Só os arquivos que o teclado usa são extraídos; o modelo antigo só sai se o novo estiver completo.
     */
    fun importPhraseModel(uri: android.net.Uri) {
        phraseStatus = "Importando…"
        Thread {
            val msg = try {
                val tmp = File(context.filesDir, "frases.novo")
                tmp.deleteRecursively(); tmp.mkdirs()
                context.contentResolver.openInputStream(uri)!!.use { input ->
                    java.util.zip.ZipInputStream(input.buffered()).use { z ->
                        while (true) {
                            val e = z.nextEntry ?: break
                            val name = e.name.substringAfterLast('/')
                            if (!e.isDirectory && (name in dev.trechos.phrase.PhraseModel.FILES || name == dev.trechos.phrase.PhraseModel.FEATURES)) {
                                File(tmp, name).outputStream().use { z.copyTo(it) }
                            }
                        }
                    }
                }
                if (!dev.trechos.phrase.PhraseModel.isInstalled(tmp)) {
                    tmp.deleteRecursively()
                    "Esse arquivo não tem o modelo (faltam ${dev.trechos.phrase.PhraseModel.FILES.filter { !File(tmp, it).isFile }.joinToString()})."
                } else {
                    // confere se o modelo abre antes de trocar
                    dev.trechos.phrase.PhraseModel(tmp).use { it.generate("frase: oi | contexto: ", beams = 1, returns = 1, maxNew = 2) }
                    phraseDir().deleteRecursively()
                    tmp.renameTo(phraseDir())
                    prefs.edit().putLong(Prefs.PHRASE_MODEL, System.currentTimeMillis()).apply()
                    null
                }
            } catch (t: Throwable) {
                CrashLog.record(context, t)
                "Não deu para importar: ${t.message ?: t.javaClass.simpleName}"
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post { phraseStatus = msg ?: phraseStatusNow() }
        }.start()
    }

    // ---- contexto das conversas (notificações)
    var chatContext by mutableStateOf(prefs.getBoolean(Prefs.CHAT_CONTEXT, true))
        private set
    var chatApps by mutableStateOf(prefs.getStringSet(Prefs.CHAT_APPS, ChatContext.DEFAULT_APPS)?.toSet() ?: ChatContext.DEFAULT_APPS)
        private set

    fun updateChatContext(v: Boolean) {
        chatContext = v
        prefs.edit().putBoolean(Prefs.CHAT_CONTEXT, v).apply()
        if (!v) ChatContext.clear()
    }

    fun toggleChatApp(pkg: String, on: Boolean) {
        chatApps = if (on) chatApps + pkg else chatApps - pkg
        prefs.edit().putStringSet(Prefs.CHAT_APPS, chatApps).apply()
    }

    /** O Android deu ao Trechos acesso às notificações? */
    fun hasNotificationAccess(): Boolean =
        androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

    fun openNotificationAccess() {
        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** "Fulano (WhatsApp), há 3 min": mostra que a leitura funciona, sem mostrar a mensagem. */
    fun lastContextSummary(): String? {
        val c = ChatContext.newest() ?: return null
        val min = ((System.currentTimeMillis() - c.at) / 60_000).toInt()
        val app = ChatContext.APPS[c.pkg] ?: c.pkg
        return "Última conversa lida: ${c.title} ($app), " + if (min < 1) "agora há pouco" else "há $min min"
    }

    /** O teclado está ativado nas configurações do Android? */
    fun isEnabled(): Boolean {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        return imm.enabledInputMethodList.any { it.packageName == context.packageName }
    }

    /** O teclado é o que está em uso agora? */
    fun isSelected(): Boolean =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.startsWith(context.packageName) == true

    fun openEnableSettings() {
        context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun openPicker() {
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
    }

    /** Apaga a memória pessoal (banco + histórico antigo); o teclado recarrega sozinho. */
    fun clearLearning() {
        File(context.filesDir, TrechosKeyboardService.HISTORY).delete()
        context.deleteDatabase(SqliteUserStore.DB_NAME)
        prefs.edit().putLong(Prefs.RESET, System.currentTimeMillis()).apply()
    }

    /** Relatório do último fechamento inesperado, se houver. */
    var crashReport by mutableStateOf(CrashLog.read(context))
        private set

    fun refreshCrash() { crashReport = CrashLog.read(context) }

    fun copyCrashReport() {
        val report = crashReport ?: return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("Relatório de erro do Trechos", report))
    }

    fun dismissCrash() { CrashLog.clear(context); crashReport = null }

    /** Resumo das métricas: período 0 = hoje, 1 = últimos 7 dias, 2 = tudo. */
    fun metrics(period: Int): List<Telemetry.Row> = try {
        val cal = java.util.Calendar.getInstance()
        if (period == 1) cal.add(java.util.Calendar.DAY_OF_YEAR, -6)
        val since = if (period == 2) "0000-00-00"
            else java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(cal.time)
        Telemetry(context).use { it.summary(since) }
    } catch (_: Exception) { emptyList() }

    private fun sinceDay(period: Int): String {
        val cal = java.util.Calendar.getInstance()
        if (period == 1) cal.add(java.util.Calendar.DAY_OF_YEAR, -6)
        return if (period == 2) "0000-00-00"
            else java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(cal.time)
    }

    /** Curva de aprendizado de cada modo (velocidade a cada 100 palavras). */
    fun curves(): Map<String, Telemetry.Curve> = try {
        Telemetry(context).use { it.curves() }
    } catch (_: Exception) { emptyMap() }

    /** Resumo legível das métricas (sem nenhum texto digitado), para compartilhar. */
    fun metricsSummary(period: Int): String {
        val rows = metrics(period)
        val names = mapOf("QWERTY" to "QWERTY", "TRECHOS" to "Grade", "HIBRIDO" to "Híbrido", "TRACO" to "Traço", "GLIFO" to "Glifos")
        val sb = StringBuilder("Métricas do Trechos (" + listOf("hoje", "últimos 7 dias", "tudo")[period] + ")\n")
        for ((mode, list) in rows.groupBy { it.mode }) {
            val chars = list.filter { it.chars > 0 }.sumOf { it.chars }
            val corr = list.filter { it.source in CORRECTIONS }.sumOf { it.count }
            val ms = list.sumOf { it.gapSum }
            if (ms <= 0) continue
            val ppm = (chars / 5.0) / (ms / 60_000.0)
            sb.append("• ${names[mode] ?: mode}: %.1f ppm, %d letras, %.1f%% correções, %.1f min\n"
                .format(java.util.Locale("pt", "BR"), ppm, chars, if (chars > 0) 100.0 * corr / chars else 0.0, ms / 60_000.0))
        }
        val glyphs = rows.filter { it.source == Telemetry.GLYPH }.sumOf { it.count }
        if (glyphs > 0) {
            val wrong = rows.filter { it.source == Telemetry.GLYPH_ALT || it.source == Telemetry.GLYPH_UNDO }.sumOf { it.count }
            sb.append("• Glifos: %d desenhados, %.0f%% lidos certo\n".format(java.util.Locale("pt", "BR"), glyphs, 100.0 * (glyphs - wrong).coerceAtLeast(0) / glyphs))
        }
        val curves = curves()
        for ((mode, c) in curves) if (c.blocks.size >= 2) {
            sb.append("• Curva de ${names[mode] ?: mode} (a cada 100 palavras): " +
                c.blocks.takeLast(12).joinToString(" → ") { "%.0f".format(it.ppm) } + " ppm\n")
        }
        sb.append("(ppm = palavras por minuto, contando 5 letras por palavra; nenhum texto digitado é incluído)")
        return sb.toString()
    }

    /** Abre o compartilhar do Android com o resumo em texto e o CSV completo em anexo. */
    fun shareMetrics(period: Int) {
        val summary = metricsSummary(period)
        val intent = Intent(Intent.ACTION_SEND).apply {
            putExtra(Intent.EXTRA_SUBJECT, "Métricas do Trechos")
            putExtra(Intent.EXTRA_TEXT, summary)
            type = "text/plain"
        }
        try {
            val dir = File(context.cacheDir, "metricas").apply { mkdirs() }
            val file = File(dir, "trechos-metricas.csv")
            file.writeText(Telemetry(context).use { it.csv() })
            val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".arquivos", file)
            intent.type = "text/csv"
            intent.putExtra(Intent.EXTRA_STREAM, uri)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) { /* sem anexo: vai só o resumo */ }
        context.startActivity(Intent.createChooser(intent, "Compartilhar métricas").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun copyMetricsCsv() {
        val csv = try { Telemetry(context).use { it.csv() } } catch (_: Exception) { return }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("Métricas do Trechos", csv))
    }

    /** O teclado mantém o banco aberto: ele mesmo zera ao receber este sinal. */
    fun clearMetrics() {
        prefs.edit().putLong(Prefs.METRICS_RESET, System.currentTimeMillis()).apply()
        try { Telemetry(context).use { it.writableDatabase.delete("ev", null, null) } } catch (_: Exception) {}
    }

    fun clearClipboard() {
        File(context.filesDir, ClipStore.FILE).delete()
        prefs.edit().putLong(Prefs.CLIP_RESET, System.currentTimeMillis()).apply()
    }
}
